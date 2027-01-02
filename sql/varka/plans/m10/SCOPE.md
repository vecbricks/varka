# Varka Milestone 10 Scope: coverage

*Renumbered from milestone 9 on 25 November 2026, when milestone 9 became every timestamp in
every time zone, on the owner's choice, and got a task plan of its own (`m9/PLAN.md`). The house
rule moves the furthest-out catalogue forward, and this is that move: the file left milestone 9's
folder for this one with its reading note (`READING_LAYOUTS.md`) and the plans of the rows it
holds, the item numbers are unchanged, and every inbound reference was rewritten by
`dev/varka_catalogue_move.sh 9 10`, so every `item <n>` citation resolves (a citation by line
number does not follow a move). Read "milestone 9"
below as "this milestone" except where a sentence is dated, as the notes below already ask for
milestones 8, 7 and 6.*

**Items and rows milestone 9 takes.** The catalogue was read item by item against milestone 9's
goals on 25 November 2026 (`m9/PLAN.md` 2.11). It takes items 31 (the zoned `TIMESTAMP` and the
nanosecond types), 50 (only if SPARK-57853 merges before its close), 89 (bullet 7), 117, 120 (for
the runners' two widths), 121 (its part of 11 November), 123, 125, 126 and 132 (for the timestamp
surface); and, from the tables of items 39 and 138, the `make_ym_interval` rule of row 96 and
rows 590 and 642, whose plans stay in milestone 9's folder. Rows 30, 95 and 103, which milestone 8
took from item 39's table, are milestone 9's now too. `m9/PLAN.md` names each with
the number it has here. Everything else moved here, and nothing is withdrawn.

*Renumbered from milestone 8 on 14 October 2026, when milestone 8 became every numeric and
temporal type, on the owner's choice, and got a task plan of its own (`m8/PLAN.md`). The house
rule moves the furthest-out catalogue forward, and this is that move: the file left milestone 8's
folder for this one with its reading note (`READING_LAYOUTS.md`) and the plans of the two rows it
holds (`VARKA-64.md`, `VARKA-73.md`), the item numbers are unchanged, and every inbound reference
was rewritten by `dev/varka_catalogue_move.sh 8 9`, so every `item <n>` citation resolves. Read
"milestone 8" below as "this milestone" except where a sentence is dated, as the notes below
already ask for milestones 7 and 6.*

**Items and rows milestone 8 takes.** Items 1, 2, 31, 32, 33, 34, 35, 36, 54, 55, 89 (bullet 1,
and bullet 6 without its runtime bound, which the 128-bit lane pair of `m8/PLAN.md` 2.8 makes
unnecessary), 93 and
94; and, from the tables of items 15 and 39, rows 27, 28, 30, 39, 89, 95, 103, 104 and 157,
whose plans and designs stay where they are. `m8/PLAN.md` names each with the number it has
here. Its census (`m8/census.tsv`) also scopes, for this catalogue's later readers, which of
Spark's scalar expressions the thirteen types reach.

*Renumbered from milestone 7 on 2 October 2026, when milestone 7 became trust and
maintainability, on the owner's choice, and got a task plan of its own (`m7/PLAN.md`).
The house rule moves the furthest-out catalogue forward, and this is that move; the item numbers
are unchanged, so every `item <n>` citation resolves. Read "milestone 7" below as "this
milestone" except where a sentence is dated, as the note below already asks for "milestone 6".*

**Items and rows milestone 7 takes.** Items 48, 58, 59, 62, 63, 68, 69, 72, 74 (all but 74.2,
which is VARKA-236's), 76, 78, 79 and 80; and, from the tables of items 39 and 81, rows 81, 83,
86, 138, 180, 214 to 217, 222 and 224. `m7/PLAN.md` names each with the number it has
here.

*Renumbered from milestone 6 on 23 September 2026, when milestone 6 became the
compiler's foundation and got a task plan of its own (`m6/PLAN.md`).
The house rule is that the furthest-out scope catalogue moves forward when a
milestone's own plan becomes a task plan, and this is that move; the file keeps
its item numbers, so every `item <n>` citation resolves unchanged.*

**What this file now is.** The coverage spine it argues for - decimal lanes,
decimal arithmetic, aggregate wiring, grouped aggregation, string keys, and a
first end-to-end TPC-H q6 number - is milestone 7's, and section 5's ordering is
milestone 7's ordering. Nothing here is withdrawn.

***Read "milestone 6" below as "this milestone", except where a sentence is
dated.*** The text was written when this catalogue was milestone 6's and it is
not rewritten, because the project's rule is that a correction is added rather
than the record edited. A dated statement such as "moved here from milestone 5
on 21 September 2026" is a fact about the day it happened, and means the
milestone this file then was.

**Twelve items are not milestone 7's at all.** Items 8, 15 (VARKA-87), 38, 39
(VARKA-148), 40, 41, 42, 43, 44, 45, 46 and 49 were taken by
`m6/PLAN.md`, which names each with the number it has here.

*Renumbered from milestone 5 on 4 September 2026, when milestone 4 was
re-scoped to the date family and the emitter and the other lanes became a
milestone of their own (`m5/PLAN.md`). The text below still says
"milestone 4" where it argues about breadth; read "milestones 4 and 5".*

Milestone 3 is *reach* - make the fast path apply to real queries. Milestone 4
is the date family and the emitter under it, and milestone 5 the other lanes -
together, *breadth*, the wider vocabulary of types and expressions. Milestone 6
is **coverage**: pick named queries from benchmarks people actually cite, find
every feature standing between Varka and running them, and publish the number.

The distinction matters because breadth is measured in expressions and coverage
is measured in queries. A milestone can add nine expression families and still
accelerate zero benchmark queries, if the tenth thing every one of them needs is
missing. This file exists to find that tenth thing before milestone 4 is built
rather than after.

Section 1 is the survey milestone 4's section 5 asked for and could not assume.
It changes milestone 4's ordering, and section 2 says how - honestly, because
the project scores its predictions.

Task numbering continues the single sequence, and no task numbers are assigned
here: this milestone's plan takes the next free numbers when it is written
(milestone 4's plan reached 55, and milestone 5 carries 27-30, 39 and 49).
*On 15 September 2026 milestone 5 was re-scoped to 64-bit lanes and `TIME`, and
fourteen of its rows moved here as item 15; their numbers stay theirs.*

## 1. The survey

**Corpora.** TPC-DS (103 queries) and TPC-H (22 queries) are in this tree, with
their schemas, at `sql/core/src/test/resources/tpcds/`, `.../tpch/`,
`TPCDSSchema.scala` and `TPCHBase.scala` - so every count below is reproducible
from the repository. The New York taxi benchmark is **not** in this tree: its
four queries and the yellow-trip parquet schema are taken from the published
benchmark, and the numbers for it are structural claims about those queries, not
measurements made here. Treat the taxi rows as weaker evidence than the other
two, and confirm the schema against the actual files before building for it -
the public dataset's column types drift between years (`passenger_count` in
particular has shipped as both an integer and a double).

### 1.1 Columns, by declared type

| Type | TPC-DS | TPC-H | Combined | Share |
|---|---|---|---|---|
| `INT` | 189 | 4 | 193 | 39.7% |
| `CHAR(n)` / `VARCHAR(n)` / `STRING` | 145 | 29 | 174 | 35.8% |
| `DECIMAL(p,s)` | 80 | 9 | 89 | 18.3% |
| `BIGINT` | 0 | 15 | 15 | 3.1% |
| `DATE` | 11 | 4 | 15 | 3.1% |
| `DOUBLE` / `FLOAT` | 0 | 0 | 0 | 0% |
| `TIMESTAMP` | 0 | 0 | 0 | 0% |
| **Total** | **425** | **61** | **486** | |

`CHAR(n)` and `VARCHAR(n)` arrive as `StringType` unless
`spark.sql.preserveCharVarcharTypeInfo` is set, so they are one bucket for
Varka's purposes, with padding semantics on top.

Two readings, both uncomfortable:

* **`DateType` - the only type Varka has - is 3.1% of the columns in these two
  benchmarks.** Milestones 1 and 2 were right to start there (dates are int32
  and their semantics are small enough to prove), but the corpus has been saying
  since q1 that dates are where the *predicates* are, not where the data is.
* **There is not one `DOUBLE` or `FLOAT` column in either benchmark.** Milestone
  4's item 3 - float lanes, the largest expression count in that file - is worth
  exactly nothing to TPC-DS and TPC-H. It is worth a great deal to the taxi
  benchmark, whose measures are all doubles, which is precisely why a
  single-corpus survey would have got this wrong.

### 1.2 What the aggregates consume

Column references inside `sum`, `avg`, `min`, `max` and `stddev_samp`, resolved
against the schemas:

| Declared type of aggregated column | References |
|---|---|
| `DECIMAL(p,s)` | 247 |
| `INT` | 172 |
| unresolved (aliases, subquery outputs) | 48 |
| `STRING` | 4 |

The `INT` count is inflated: it includes condition columns inside
`sum(case when d_moy = 1 then ... end)`, and `d_moy` alone accounts for 48 of
them. The uninflated reading is that the money columns - `ss_ext_sales_price`,
`ws_ext_sales_price`, `ss_sales_price`, `ss_net_profit`, `l_extendedprice` -
are decimal, and they are what these benchmarks add up.

### 1.3 What the group-by keys are

| Declared type of GROUP BY key | References |
|---|---|
| `CHAR(n)` | 190 |
| `INT` | 157 |
| `VARCHAR(n)` | 71 |
| `DECIMAL(p,s)` | 18 |
| `STRING` | 14 |
| `BIGINT` | 8 |
| `DATE` | 4 |

Strings are 60% of grouping keys. Grouping is the string-heaviest thing these
benchmarks do, and it is not string *functions* - no `upper`, no `substr`, no
`LIKE` - it is equality and hashing over short, often fixed-width values.

### 1.4 Query structure

| | TPC-DS | TPC-H |
|---|---|---|
| Queries | 103 | 22 |
| Contain an aggregate | 100 | 22 |
| Contain `GROUP BY` | 86 | 16 |
| Contain a window function | 9 | 0 |
| Touch exactly one table (no join at all) | 2 (q9, q41) | 3 (q1, q4, q6) |
| Filter on `d_date` directly | 18 | n/a |
| Filter on `d_year` | 55 | n/a |

Expression frequencies across all 125 queries: `sum(` 361, `cast(` 92, `avg(`
84, `count(` 81, `coalesce(` 41, `substr(` 23, `rank(` 15, `concat(` 9,
`round(` 9, `abs(` 5, `year(` 3, `upper(` 2. Constructs: `CASE WHEN` 127,
`BETWEEN` 165, `IN (` 118, `UNION` 38, `HAVING` 18, `OVER (` 19. Interval
arithmetic appears 29 times and is entirely of the `date '1994-01-01' +
interval '1' year` form, which Catalyst constant-folds - it costs Varka nothing
and needs nothing.

**122 of 125 queries aggregate. 120 of 125 join.** That is the shape of the
problem: Varka rewrites `ProjectExec` today and milestone 3 adds `FilterExec`,
which between them own the *inside* of a scan-side pipeline. In a join-heavy,
aggregate-terminated query, that is a real but bounded slice - and it is
unmeasurable as a query-level number until an aggregate can also stay on the
fast path.

### 1.5 The New York taxi benchmark

The widely cited form is four single-table scan-and-aggregate queries over the
yellow-trip table: count by cab type; average total amount by passenger count;
count by passenger count and pickup year; and count by passenger count, pickup
year and rounded trip distance, ordered by year and count. Structurally:

* **All four are single-table.** No joins at all - the opposite of TPC-DS and
  TPC-H, and the reason this benchmark is the better first target even though it
  is the less famous one.
* **The measures are `DOUBLE`** (`total_amount`, `trip_distance`,
  `fare_amount`), which is where milestone 4's float lanes pay off.
* **The keys are numeric** (`passenger_count`, and `year(pickup_datetime)`),
  which sidesteps string grouping entirely.
* **`year()` over a `TIMESTAMP`**, not a `DATE` - so it needs milestone 4's
  int64 lanes (item 2) *and* its extraction family (item 6) at the same time,
  which neither item currently assumes.
* **`round()`** on a double, which milestone 4 explicitly excluded from item 3
  as scale-dependent.

### 1.6 A third corpus: Spark's own benchmarks

Spark ships 129 benchmark classes with committed results, which is a corpus in
its own right and a more direct one - a number in `sql/core/benchmarks/` is a
number a Spark reader already has a baseline for. Surveying it turned up one
structural obstacle and one clean win, both written up in item 8: nearly every
SQL benchmark is `spark.range(N).selectExpr(..).noop()`, a row source into a row
sink, so Varka engages with none of them as written; and `InExpressionBenchmark`
shows `IN` over dates running at 27.4 M rows/s falling to 8.3 as the list grows.
That second one turned out to belong to milestone 3 rather than here - see
section 2 - which leaves this milestone the string and decimal half of it.

### 1.7 How much of Spark's surface a benchmark actually needs

Spark's `FunctionRegistry` holds 511 registered names behind 464 distinct
expression classes. **Twenty-two of those names cover all 125 TPC-DS and TPC-H
queries**, counted by resolving every `identifier(` in the corpus against the
registry:

| Function | Uses | | Function | Uses |
|---|---|---|---|---|
| `sum` | 361 | | `concat` | 9 |
| `in` | 128 | | `round` | 9 |
| `and` | 107 | | `max` | 8 |
| `cast` | 92 | | `stddev_samp` | 8 |
| `avg` | 84 | | `abs` | 5 |
| `count` | 81 | | `min` | 4 |
| `or` | 46 | | `between` | 3 |
| `coalesce` | 41 | | `year` | 3 |
| `substr` | 23 | | `substring` | 3 |
| `exists` | 17 | | `upper` | 2 |
| `grouping` | 16 | | | |
| `rank` | 15 | | | |

The tail is the point. Once this milestone's items land, six of the twenty-two
are still missing - `substr`/`substring`, `concat` and `upper` (milestone 4's
item 8), `rank` (its item 10), and `round`, which its item 3 excluded as
scale-dependent. Four of the six are string functions, so milestone 4's item 8
is most of what stands between this milestone and the whole corpus surface, and
the census in 1.3 already says that item should be split: the *functions* are
this tail, while the string *keys* are 275 references and are item 3 here. Two
of the twenty-two are out of charter in any milestone: `exists` is subquery
machinery and `grouping` is a grouping-set expansion above the aggregate.
`coalesce` was the seventh until this census found it - it was in no milestone
at all, so it moved into milestone 3's VARKA-20 alongside `In`.

The same count answers the question people ask about Janino. Retiring it would
mean the other ~400 expression classes, the ~17 whole-stage operators Varka does
not own, and all seven of the code generators that live outside whole-stage
codegen entirely - `GenerateUnsafeProjection`, `GenerateOrdering`,
`GeneratePredicate`, `GenerateMutableProjection`, `GenerateSafeProjection`,
`GenerateUnsafeRowJoiner` and `GenerateColumnAccessor`. That last group is not
an expression problem at all: those generators exist to produce and compare
`UnsafeRow`, which Varka does not produce, so covering every expression in the
registry would retire none of them. Whether Varka ever wants to is milestone 3's
VARKA-22, and nothing in this file assumes an answer.

## 2. What the survey changes about milestones 3 and 4

Recorded as corrections, not quietly folded in:

* **Milestone 4's ordering was wrong about float lanes.** Its table puts item 3
  seventh with the note "the largest expression count"; the corpus says that
  count is zero for TPC-DS and TPC-H and material only for taxi. Item 3 should
  be re-argued as "the taxi benchmark's item", which raises it if taxi is the
  first target and lowers it otherwise.
* **Milestone 4 set decimals aside, and decimals are the answer.**
  `m4/PLAN.md` item 12 puts `DecimalType` out of scope: "not a lane
  type ... needs its own design pass rather than an item". The survey says it is
  the single most-aggregated type in both benchmarks. The judgement was right -
  it does need its own design pass - and section 3 below is that pass starting.
* **Milestone 4's item 6 calibration holds.** It predicted extraction is "one
  function wide" because TPC-DS pre-materialises calendar parts; the count is
  `year(` 3, `month(` 0, `quarter(` 0, `dayofweek(` 0. Correct. But taxi uses
  `year()` in two of four queries, over timestamps, so the function survives on
  a different corpus than the one that motivated it.
* **Milestone 4's item 8 was two items, and has been split.** It bundled
  string *functions* (`upper`, `substr`, `LIKE`) with keys, hashing and
  dictionaries. The survey says the functions are rare (`substr(` 23, `upper(`
  2, `LIKE` 8) and the *keys* are everywhere (275 references), so item 8 is now
  the functions and item 9 is the keys. The cheap equality-and-grouping subset
  of the keys is pulled forward into this milestone as item 3, since TPC-H q1
  cannot run without it.
* **Milestone 3's filter priority is confirmed** from a second direction: 165
  `BETWEEN` and 118 `IN (` across the corpus, with 55 TPC-DS queries filtering
  `d_year` and 18 filtering `d_date`.
* **`IN` was missing from every milestone, and has been moved into milestone
  3.** VARKA-20 took `cast(string AS DATE)` folding and the `BETWEEN` rewrite as
  its two cheap gating shapes; `In` is the third - 118 `IN (` sites, a lowering
  to `Compare(EQ)` joined by `Or` that needs nothing milestone 2 did not build,
  and a committed upstream baseline in `InExpressionBenchmark` showing 27.4
  M rows/s over dates falling to 8.3 at 500 literals. It is now part of VARKA-20,
  which also owes a literal-count cap: VARKA-10 measured 482 against 1616
  M rows/s on a two-chain shape and 168 against 526 at 64 literals, so a
  500-literal node is a shape milestone 2 never sized for. What stays in this
  milestone is the half that needs lane types Varka does not have - `IN` over
  strings (2.6 M rows/s at 200 literals) and over decimals (1.8), which ride
  items 3 and 1.
* **`Coalesce` was in no milestone either, and has also moved into VARKA-20.**
  Forty-one uses, the third most common non-aggregate function in the corpus
  after `cast`, and the cheapest thing named in any of these files: a `blend`
  per argument with the `or` of the arguments' masks as output validity, both of
  which the loop emits today. What it costs is one IR node - the first condition
  that reads an input's *validity* rather than comparing values - and the rule
  for what that means inside `And` and `Or`. `IsNull` and `IsNotNull` (11 and 10
  uses) come through the same door.

## 3. The targets

Five named queries, in the order they should fall. Each is stated with what it
needs that does not exist yet, so the milestone can be closed against queries
rather than against features.

### Target 1. TPC-H q6 - one table, one sum

    select sum(l_extendedprice * l_discount) as revenue
    from lineitem
    where l_shipdate >= date '1994-01-01'
      and l_shipdate < date '1994-01-01' + interval '1' year
      and l_discount between .06 - 0.01 and .06 + 0.01
      and l_quantity < 24

The whole query is a scan, a three-predicate filter and one aggregate. Needs:
milestone 3's filters (the date predicate and two decimal `BETWEEN`s), decimal
lanes (item 1), decimal multiply (item 2), and a `sum` reduction with the
aggregate wiring (items 4 and 5). Nothing else. This is the smallest complete
benchmark query in either corpus and it should be the milestone's first
committed number.

### Target 2. TPC-H q1 - grouped, with string keys

Same table, filtered on one date, grouped by `l_returnflag` and `l_linestatus`
(both single-character strings), with four decimal `sum`s, three `avg`s and a
`count(*)`. Adds: strings as group keys (item 3), grouped aggregation (item 4),
`avg` and `count(*)` (item 5). It is the standard "does your engine do
aggregation" query and it is the one to publish against.

### Target 3 and 4. TPC-DS q9 and q41 - the two single-table queries

q9 is fifteen scalar subqueries over `store_sales`, each an
`ss_quantity BETWEEN a AND b` filter with an `avg` over a decimal column - the
same shape fifteen times, which makes it a clean test of whether class reuse
(milestone 3's VARKA-18) actually holds across a query. q41 is a single-table
scan of `item` under a large disjunction of string equality predicates
(`i_category = 'Women' AND (i_color = 'powder' OR ...)`), with `DISTINCT` on
top. Together they are the string-predicate and repeated-shape cases that
neither TPC-H target exercises.

### Target 5. The taxi four

Single-table, double measures, numeric keys, `year()` over a timestamp and one
`round()`. The value of this target is that it is the only one of the five that
Varka could own *entirely* - filter, projection and aggregate, with no join in
the plan at all - so it is the honest place to publish a whole-query speedup
rather than an operator-level one.

## 4. Scope catalogue

### Item 1. Decimal as unscaled integer lanes, and the Arrow de-interleave

**Spark surface.** `DecimalType(p, s)` columns: 18.3% of benchmark columns and
the type of nearly every aggregated measure. Predicates over them come along for
the ride, and they are slow enough to be their own argument: Spark's
`InExpressionBenchmark` runs `IN` over 200 small decimals at 1.8 M rows/s, the
worst number in that benchmark, against 29.3 for the same list length over
`INT`.

**The representation, and the problem.** Spark stores a decimal with precision
<= 18 as an unscaled `long` (and TPC-DS's `DECIMAL(7,2)` fits an unscaled
`int`), which is exactly a lane type. Arrow does not: `ArrowUtils` maps every
`DecimalType` to `new ArrowType.Decimal(precision, scale, 8 * 16)`, so an
Arrow-backed decimal column is **128 bits per value regardless of precision**,
and a Varka kernel reading it sees pairs of longs where it wants one.

There is no vector gather over `MemorySegment` (milestone 4, item 11), so
"read every other long" has to be built out of what exists:

* **De-interleave by shuffle.** Load two consecutive `LongVector`s and
  `rearrange` them through a fixed even-lane `VectorShuffle` - or the two-vector
  `selectFrom` - to get one full-width vector of low words. Two loads and one
  cross-lane op per output vector. The shuffle is loop-invariant, so it hoists.
* **De-interleave by mask compression.** `compress` each loaded vector with an
  alternating mask and splice the halves. Cheaper where `compress`
  intrinsifies (AVX-512) and worse where it does not - the same portability
  caveat milestone 4's item 11 records.
* **The high words are not free.** For precision <= 18 they are sign extension
  by construction, but "by construction" means "if the writer respected the
  precision". One vector compare of the high word against `low >> 63` per lane
  group validates it, and a mismatch is a fall-back, not a wrong answer.

Which of the three costs least is a measurement, and it is the first thing this
milestone should measure - the entire decimal case rests on the de-interleave
being cheap relative to the arithmetic it enables.

**Vector API it needs**: `LongVector`, `VectorShuffle` with `rearrange` or the
two-vector `selectFrom`, and optionally `compress` - all currently unused, and
`rearrange`/`selectFrom` are milestone 4's item 9 territory pulled forward for a
non-string reason.

*Added 11 November 2026 by the owner's word, a note further out.* Above 18 digits milestone 8 builds
the 128-bit lane pair one operation at a time: the pair itself (row 359), sums and differences
(360), products (361 and 362), the division that cuts a scale (363) and the casts over it (364),
each with its own limb arithmetic and checks. A general multi-word integer lane - a value of k
64-bit limbs, with add, multiply, compare and the power-of-ten division written once over k - would
make the next decimal operation one more client of that lane rather than another network, and would
reach past 128 bits, where an exact product needs up to 253 (row 362). It is a direction, not a
design. **Done when** a plan compares such a lane with rows 359 to 364's forms on lines of code and
on `VarkaDecimalBaselineBenchmark`'s committed sections, or records why the per-operation form
stays.

### Item 2. Decimal arithmetic semantics

**Spark surface.** `+`, `-`, `*`, `/` over decimals, and the result-type rules
Catalyst applies to them.

**Design input.** Unscaled integer arithmetic is only correct once the scales
agree, and Spark's decimal type coercion changes the result precision and scale
on every operation: `DECIMAL(15,2) * DECIMAL(15,2)` is `DECIMAL(31,4)` before
`spark.sql.decimalOperations.allowPrecisionLoss` trims it. Three consequences:

* An operand rescale is a multiply by a power of ten - cheap, and constant per
  expression node, so it hoists like any other invariant.
* A product of two 18-digit values does not fit 64 bits. TPC-H q6's
  `l_extendedprice * l_discount` at `DECIMAL(10,0)` in this tree's schema fits;
  at the spec's `DECIMAL(15,2)` it does not. The safe rule for a first pass is a
  static precision bound - compile the kernel only when the *result* precision
  stays within the lane, and decline otherwise with a task-16 decline reason.
* Overflow returns null (or throws under ANSI), which is milestone 4's item 4
  machinery reused: detect, then either mask or fall back.

Division is the awkward one: it needs a wider intermediate by definition. It
should be out of the first pass, and named as out, because `avg` over decimals
divides - so `avg` either declines or computes the sum vectorised and the
division scalar, once per group.

### Item 3. String columns as predicates and as group keys

**Spark surface.** 275 group-by key references and the great majority of TPC-DS
filter predicates: `i_category = 'Women'`, `d_year = 2000` on the string side,
`IN` lists of short literals, and the disjunctions of q41. Milestone 3's VARKA-20
takes `In` over the lane types Varka already has; the string half stays here,
and Spark's `InExpressionBenchmark` prices it at 34.8 M rows/s over 5 string
literals falling to 2.6 over 200.

**Design input.** This is deliberately *not* milestone 4's item 8. No `substr`,
no `upper`, no `LIKE` - only equality against a literal, `IN` against a small
literal set, and hashing for grouping. That subset has properties the general
string case does not:

* The literals are known at compile time, so their length is known. An equality
  test against a short literal is a fixed-width compare, not a general memcmp.
* TPC-DS's columns are `CHAR(n)`, so the *values* are fixed-width too, once
  padding semantics are pinned down.
* Arrow's `Utf8` layout is offsets plus bytes; a fixed-width compare over
  variable-width storage still needs the offsets, so the first design question
  is whether to compare in the offset domain (length first, then bytes) or to
  hash unconditionally.
* Dictionary-encoded columns turn both cases into integer work - and
  dictionary-encoded is exactly what a Parquet reader produces for a
  low-cardinality `CHAR(n)`. The gather constraint from item 1 applies again.

**Vector API it needs**: `ByteVector`, `compare`, `anyTrue`/`allTrue`, and the
rotate and bit ops for hashing (`ROL`, `XOR`, `MUL`) - milestone 4's item 9
list, minus everything that needs variable-length control flow.

**A second consumer of the same load.** Milestone 4's item 8 now carries a
design for `cast(string AS DATE)` over the fixed `yyyy-MM-dd` form (from Daniel
Lemire's `sse_date.c`): a saturating-subtract shape mask, a SWAR digit combine
in long lanes, and the existing days-from-civil. Its one open question is how a
10-byte record reaches a long lane from offsets-plus-bytes storage - the same
question this item has to answer for a fixed-width `CHAR(n)` compare. Whatever
load this item settles on should be checked against that consumer before it is
called done, so the string family gets one load path rather than two.
*(1 January 2027: the design is in `m5/PLAN.md` item 8, and the cast is now rows B to D of
`m14/PLAN.md`. The load is row 820's, `m10/VARKA-820.md` 3.1. Item 66's decision on a column of text
as an output is row S there, and `date_format` of section 6 is row U.)*

### Item 4. Grouped aggregation

**Spark surface.** `HashAggregateExec` with grouping keys - 86 of 103 TPC-DS
queries and 16 of 22 TPC-H queries.

**Design input.** Milestone 4's item 7 stops deliberately at partial aggregation
*without* grouping keys, because that is the part that is a pure `reduceLanes`.
Grouping is a different machine: hash the key vector, probe a hash table,
scatter the accumulator update. Scatter is the operation the Vector API does not
have over `MemorySegment` (item 1's constraint, third appearance), which points
at the split the design notes already suggest for joins - vectorise the hash and
the key compare, keep the probe and the accumulator update scalar. That is worth
stating as the expected shape before anyone tries to vectorise the whole thing.

A cheaper intermediate exists and should be measured first: low-cardinality
grouping where the key set fits in a small dense array (TPC-H q1 has exactly
*six* groups) collapses to indexed accumulators with no hash table at all.

### Item 5. The aggregate operator wiring

**Spark surface.** `count(*)`, `count(col)`, `avg`, `stddev_samp` (8 uses), and
the `VarkaColumnarRule` change that lets an aggregate stay on the fast path at
all.

**Design input.** The expression-level work in item 4 is useless until the rule
rewrites an aggregate node, which is a bigger plan-shape change than milestone
3's filter: an aggregate has a partial and a final phase, and only the partial
one is columnar. `count(*)` is not a lane operation at all - it is a lane count
plus a validity `trueCount` - and `avg` is a `sum` and a `count` divided once
per group at the end. `stddev_samp` needs sum and sum-of-squares, which is free
once both exist.

*Corrected on 9 October 2026 (item 89, `m7/READING_POLARS.md` 8): Spark's variance and standard
deviation keep `(n, avg, m2)` as their partial buffer, with a Chan-style merge, and not a sum and a
sum of squares (`CentralMomentAgg.scala`). The final phase is Spark's, so a columnar partial emits
that triple; a sum of squares converted at the flush is a different number and cancels badly when
the mean squared is much larger than the variance.*

### Item 6. `CASE WHEN` inside `sum()`

**Spark surface.** 127 `CASE WHEN`s, and the specific shape milestone 3's survey
named and declined: `sum(case when <cond> then x else 0 end)` in TPC-DS q21 and
q40.

**Design input.** Varka already compiles `CaseWhen` (milestone 2) and will have
predication and masks; what is missing is that the consumer is an aggregate
rather than a projection. Once item 5 lands the wiring, this is aggregate-input
fusion: Varka computes the CASE columnar and hands the aggregate a vector. It is
listed separately because it is the highest-frequency single shape in the corpus
that needs no new lane type at all.

### Item 7. The scan gap - a dependency, not a deliverable

Every number this milestone can produce today comes from a table cached with
`ArrowCachedBatchSerializer`, because that is the only Arrow-backed batch source
Varka sees. TPC-DS, TPC-H and taxi are all Parquet. The Arrow-native Parquet
reader is the project owner's work (milestone 3, item 11), and until it exists
the honest framing of every benchmark result in this milestone is "on an
Arrow-cached copy of the benchmark table", stated in the docs, not buried.

*Read on 11 October 2026: `READING_LAYOUTS.md` sections 2 and 4 (FastLanes, BtrBlocks and ALP
on the cache's layout).*

What this milestone owes the dependency: the benchmark work (item 8) should
be written so the same query runs against both sources, so the day the reader
lands the numbers can be regenerated rather than redesigned.

One representation question belongs to the cache itself, recorded here beside
open question 1 (a Varka-side layout chosen at cache-write time): sorted or
near-sorted date and timestamp columns compress four to eight times under
frame-of-reference plus bit-packing (Lemire and Boytsov's SIMD-BP128, cited by
Stumpf and Povyshev, IJDMS 17(6), 2025, section 2.2.5), and the unpacking is
itself a lane loop. A kernel that unpacks such a column straight into its
lanes, rather than through a generic decoder into a `DateDayVector` first,
would spend less memory bandwidth on exactly the rows the parity benchmark
keeps showing as memory-bound. That is another physical form of a date column
for item 11's extractor to choose, and a change to `ArrowCachedBatchSerializer`
rather than to the emitter; it is not this milestone's, but the serializer
should not be shaped in a way that rules it out.

### Item 8. Benchmarks: extend Spark's, rather than only writing our own

**What is missing.** Every committed Varka number is the fork's own -
`VarkaEmitterParityBenchmark` at the buffer level, `VarkaCodegenBenchmark`,
`VarkaColdStartBenchmark` and `VarkaThroughputBenchmark` at the operator level.
None of them is a number a Spark reader already has a baseline for.

**What a survey of Spark's own corpus found.** Spark ships 129 benchmark
classes with committed results, and nearly every SQL one is
`spark.range(N).selectExpr(..).noop()` - a row source into a row sink, so Varka
never engages on any of them as written. `InMemoryColumnarBenchmark` is the only
one that caches, and it measures cache deserialization rather than expressions.

The terminal operator matters as much as the source. `.noop()` accepts
columnar batches in this fork (the milestone-1 columnar-write work; it is
what `VarkaThroughputBenchmark`'s columnar cases terminate in), so an
Arrow-cached variant that keeps `.noop()` measures the fused loop with a
columnar terminal. It is row terminals (`toRdd`) that measure the ~25 ns/row
read-back floor VARKA-19 settled. A Varka variant therefore needs a columnar
source; `.noop()` already serves as the columnar terminal. (Corrected in
VARKA-19: this note originally called `.noop()` a row consumer.)

With that fixed, three of Spark's benchmarks isolate the expression well enough
to be worth extending, and four are traps:

| Benchmark | Spark's committed number | Verdict |
|---|---|---|
| `InExpressionBenchmark` | 27.4 -> 8.3 M rows/s over dates, 5 to 500 literals | **Extend.** For milestone 3's VARKA-20 over dates, and for item 3 over strings; the baseline is already committed |
| `ExtractBenchmark` | baseline `cast to timestamp` 26.7 ns/row; `YEAR` 81.5, `WEEK` 110.8 | **Extend.** The extraction itself is 55-84 ns of real work |
| `AggregateBenchmark`, grouped cases | 14-21 M rows/s across linear, string, decimal and multiple keys | **Extend.** Items 5 and 6 |
| `AggregateBenchmark`, `agg w/o group` | 1352 M rows/s, 0.7 ns/row with whole-stage codegen | Skip. Already at bandwidth; nothing to demonstrate |
| `DateTimeBenchmark`, date arithmetic | `date_add` 72.8 ns/row against `cast to date` 73.7 | Skip. The operation Varka accelerates is free in that harness |
| `FilterPushdownBenchmark` | 2.4 M rows/s, 57 with pushdown | Skip. Measures the Parquet reader, which is item 8's gap |
| `InMemoryColumnarBenchmark` | 10.7 M rows/s | Skip. Measures cache deserialization |

The `DateTimeBenchmark` row is the one worth reading twice: the date arithmetic
Varka has shipped since milestone 1 costs nothing measurable there, because the
harness spends its time in `timestamp_seconds`, the cast and the range
generator. Choosing that benchmark to demonstrate `date_add` would produce a
1.0x and it would be the harness's fault, not the engine's.

**A caveat on the numbers above.** They come from Azure EPYC runners on JDK 17,
not this project's machine on JDK 25, so they are evidence about *shape* - which
cases have headroom - and not a baseline to compare a Varka run against. Each
extended benchmark regenerates its own pair locally, on the five-iteration
two-second-window methodology VARKA-14 fixed.

**Design input.** Extending an upstream benchmark beats inventing a harness: the
cases, the data generation and the result-file format already exist, and a
reader who knows Spark's numbers can read the fork's without learning anything
new. The shape to copy is the fork's own `VarkaThroughputBenchmark` - two
sessions, baseline and Varka, over Arrow-cached tables - applied as a variant of
the three benchmarks above. `TPCDSQueryBenchmark` gets the same treatment at
query level for the five targets in section 3, at a fixed scale factor.

Whatever the form, print the fallback log's decline reasons (VARKA-16) for any
case that does not fuse, so a coverage regression shows up as a decline reason
rather than as a silent 1.0x.

### Item 9. Considered and set aside

* **Joins** (120 of 125 queries): still out, for the reason milestone 4 gave -
  scalar probe over off-heap tables, SIMD only in radix partitioning - and
  because item 4 has to come first regardless.
* **Sorting, `ORDER BY`, `LIMIT`** (128 `ORDER BY`s): not Varka's operator.
  Worth noting only because it caps the whole-query speedup any of these
  targets can show - and because someone else measured it: Ishizaki's DAIS 2021
  prototype (`VISION.md` section 14) found a SIMD comb sort slower than scalar
  radix sort, 117 ms against 84 ms on a million pairs, with the exchange
  dominating regardless.
* **`ROLLUP` / `CUBE` / `grouping()`** (16 uses): a grouping-set expansion above
  the aggregate; out.
* **Scalar subqueries** (TPC-DS q9's fifteen): Catalyst's problem. The shape
  matters to this milestone only because it makes q9 a class-reuse test.
* **`DISTINCT`** (q41): an aggregate with no aggregate functions; it rides item
  4's machinery if it rides anything.
* **Interval arithmetic** (29 uses): all constant-folded by Catalyst before
  Varka sees a plan. Nothing to do - recorded so it is not re-costed.
* **Window functions** (9 TPC-DS queries, `rank(` 15): milestone 4's item 10.
  Nothing here changes its priority.

### Item 10. The calendar as a lookup table, sized to the era

**Where this came from.** Reading ClickHouse's `toYear` while milestone 4's
calendar family was being built. It is not a milestone 6 subject by topic - it
belongs to the calendar family - but milestone 4's catalogue has become a task
plan, and this is not a task yet, so it lands here per `sql/varka/AGENTS.md`.

**The idea.** ClickHouse's `DATE_LUT_SIZE` is `0x23AB1`: 146097, exactly one
Gregorian era, anchored at 1900 (`src/Common/DateLUTImpl.h`). Timestamps outside
the window go to cctz, but a *day number* outside it does not fall back:
`shiftIntoLUTRange` moves it by whole 400-year cycles into the table and adds
`400 * cycles` to the year, because 400 years is the calendar's *period*. A table
indexed by **day of era** makes that the only path - every `int32` day reduces
into it, and the year is `400 * (era - bias) + table[dayOfEra]`. Varka's prefix
already computes that index: `emitEra` is the first thing it emits. The table
would replace everything after it.

ClickHouse's entry is 16 bytes, but only six of them are calendar: `year` (two
bytes), `month`, `day_of_month`, `day_of_week` and `days_in_month`. The other ten
are the day's start in epoch seconds and two DST bytes, which a `DATE` table does
not need. Packed, the calendar part is 26 bits - year in era 9, month 4, day 5,
weekday 3, days in month 5 - so **the four-field table is the same 571 KB
`int[]` as the year-only one already measured**, and every field after the
first is a shift and a mask. One gather yields every field: the problem VARKA-32
solves with a shared prefix, solved with memory instead, and the version of this
idea worth measuring rather than the year-only one.

ClickHouse also keeps the **inverse**: `years_months_lut`, the table index of
the first day of every (year, month) in the era, 4800 entries. Days-from-civil
is one lookup plus `day - 1`, and at 19 KB the table lives in L1. Varka's
`emitDaysFromCivil` (VARKA-40) is arithmetic, under `add_months`, `make_date` and
`last_day`; with both tables `add_months` is a gather, the month arithmetic, a
second gather, and a clamp against the `days_in_month` bits the first gather
already returned.

**What is already measured** (`VarkaVectorApiProbeBenchmark`, milestone 4's item
9 and `SKILLS.md`). With the column in a `MemorySegment` the way a real kernel
has it, `year(d) = 1998` counted: an era-indexed year table reaches 2070.8 M
rows/s against the arithmetic's 1329.3, a **1.6x**, at 571 KB for the table and
about 10 KB touched by a seven-year query. The gather is reachable because the
table is on-heap and Varka owns it - the API limit that blocks item 9's
dictionary is about gathering *from* off-heap memory, which this is not.

**What has to be measured before it is a task**, and the reason this is a
catalogue entry rather than a plan:

* **The multi-field table**, which is the actual win. One gather yielding four
  fields from a packed 26-bit entry against VARKA-32's shared prefix at 797.7 M
  rows/s - the only comparison that matters, and the only one not yet run.
* **The inverse table under `add_months`.** Two gathers and about fifteen ops
  against the arithmetic round trip, which is the family's most expensive body.
  A 4800-entry table has no cache question to answer; the forward table is the
  one that does.
* **Cache behaviour under a real query**, not a probe. 571 KB of constant data
  competing with the scan is a different thing from 571 KB measured alone, and
  the seven-year figure flatters it: a `DATE` column with a wide range touches
  proportionally more.
* **Nulls, and the emitted shape.** The probe counts; a kernel writes a column
  and a validity word, and the gather's index spill has to live somewhere in the
  slot plan. Whether `GROUP_BUDGET` should weigh a gather at all is open. What a
  gather costs in instructions is not: on this CPU `IntVector.fromArray` with an
  index map compiles to one `vpgatherdd` plus a fixed five-op index check the
  API performs in Java (two compares, `korb`, `kortestb`, branch) and a `kxnorw`
  for the all-ones mask - seven instructions, no call (`SKILLS.md`, "Every
  operator the plans rely on"). A table no longer than the lane count needs none
  of that: `selectFrom` is a single `vpermd`, where `rearrange(ix.toShuffle())`
  spends four more on index wrapping.
* **128-bit.** The measured 1.6x is AVX-512; the scratch probe put the same
  shape at 1853.0 M rows/s at four lanes, which is a smaller margin over a
  smaller arithmetic cost, and a gather that loses at one width and wins at the
  other is a `VarkaEmitOptions` variant, not a default.
* **Whether it survives fusion with more than one thing.** Every number here is
  one calendar node and a compare. The milestone-4 measurements have twice
  reversed when the shape widened.

**Vector API it needs**: `IntVector.fromArray(species, int[], int, int[], int)` -
the index-map gather, currently unused by the emitter, which has no notion of a
constant table at all. That is the real cost of this item: the emitter would gain
a class of operand it does not have.

**Why it might still lose.** The arithmetic is branch-free, needs no memory, and
gets cheaper every time this family is optimised - VARKA-48 took four ops off the
year tail and the leap-flag rewrite took eighteen off `add_months`. A table's
cost is fixed and paid in cache. The honest position is that a 1.6x on one node
in one shape is a reason to measure the four-field case, not a reason to build
anything.

**The rest of ClickHouse's date code, read so it need not be read again**
(September 2026, `src/Functions` and `src/Common/DateLUTImpl.*`). Nothing else
transfers. `GregorianDate.cpp` is a January-based decomposition with plain
divisions and a month loop, behind Varka's arithmetic. `toYearWeek` is MySQL's
eight-mode `WEEK()` verbatim, and Spark has only ISO week; `toISOWeek` finds the
ISO year by the Thursday rule and then counts Mondays, which is dearer than the
`datealgo-rs` form VARKA-37 uses. `addMonths` clamps with
`min(day, daysInMonth)` behind a `day <= 28` branch, which in lanes is the
blend Varka already emits. `dateDiff` counts unit boundaries and `age` corrects
by a lexicographic compare of the remaining components; Spark's
`months_between` and `timestampdiff` define the units differently. No date file
contains explicit SIMD: the per-row table loop is left to the compiler, and the
lookup is a scalar load, so a Vector API gather here is not copying something
ClickHouse does. The one design worth remembering outside the table is
`formatDateTime`, which compiles the format string once into an instruction list
and, when every formatter is fixed width, fills the whole output column with a
template by doubling `memcpy` and lets the instructions patch bytes in place.
That is the shape for a `date_format` kernel, a string-output expression outside
this milestone (section 6).

### Item 11. Physical representation as a compiler decision

**Where this came from.** Three documents read on 5 September 2026: two concept
notes proposing a "time compiler" built from flat expression tables, equality
saturation over date identities, Arrow columns with the Vector API and
Class-File API emission; and the paper they sketch, egg (Willsey et al., POPL
2021), which specialises e-graphs to equality saturation with deferred
*rebuilding* (20.96x over whole runs, 87.85x on congruence maintenance in its
section 3.4) and *e-class analyses* (a semilattice fact per equivalence class,
readable by conditional rewrites, with extraction itself one such analysis).
Like item 10 this is not a milestone 6 subject by topic - it is a compiler
question - but it is not a task yet, so it lands here per `sql/varka/AGENTS.md`.

**What is already built.** Three of the pitched four stages are Varka: the
shape cache amortises compilation to once per shape, the kernels run over Arrow
buffers at both widths, and the emitter is the Class-File API. The compiler
also already carries the parts of a rewrite system as individual arms -
balanced `AND`/`OR` folds, `IN` dedup and sort, literal slots interned by value,
the identity `CAST` and `unix_date` unwraps, `date - INTERVAL n DAY` absorbed
into `SubDays`, `trunc(d, 'WEEK')` rewritten onto `next_day`, and two analyses,
`dayRange` (an interval domain with the hull as its join) and `inputBounds`.
That works because the rules are few and none conflict, so their order never
matters - exactly the condition under which equality saturation adds nothing
over a fixed pass.

**The idea, and why it is not about dates.** Against the date engine the
benefit is small and unmeasured: canonical shapes (fewer kernel classes),
identities Catalyst does not fold (`datediff(date_add(d, k), d) -> k`,
literal-offset chains, idempotent `last_day`), and one home for the ad hoc
arms. Against the engine Varka is meant to become - every Spark type and
expression, several Arrow encodings per type, and Varka's own layouts - the
question changes: *who decides, per expression, which physical form a value
lives in.* That is the e-graph's native problem: an e-class is every way to
obtain one logical value, its e-nodes become physical forms joined by
conversion nodes, and extraction chooses, over the whole projection, where to
convert and where to compute. Varka already solves that by hand in four
places:

| where | logical value | physical alternatives | who chooses today |
|---|---|---|---|
| `isArrowBacked` | a column | `DateDayVector`/`IntVector` accepted; every other encoding refused per batch | a hard-coded match - the refusal is a missing conversion |
| VARKA-59 | a weekday name | `VarCharVector` bytes, or an int32 code column derived per batch | the compiler, by a fixed rule |
| VARKA-32 | a date | int32 days, or the civil fields the shared prefix leaves live | the emitter's sharing rules and `GROUP_BUDGET` |
| item 1 | a `DECIMAL(p <= 18)` | Arrow's 128-bit pairs, or one long lane after a de-interleave | to be measured |

Four mechanisms are fine at four rows; not at the full type system times its
encodings times Varka's layouts. VARKA-58's measurement is the first cost of
guessing: two calendar outputs over one shift run at 0.58x of one of them
alone, the no-sharing ratio, because the shipped budget decides sharing rather
than a cost.

**A worked example, from the data side.** Warehouses store dates as decimal
integers - `20231027` in an `INT` column - as often as they store `DATE`, and
compute over them with integer arithmetic: `t div 10000` for the year,
`t div 100` for a month key, `t BETWEEN 20230101 AND 20230131` for a range
(Stumpf and Povyshev, IJDMS 17(6), December 2025, survey the pattern across
telecom, IoT and trading schemas; TPC-DS's `date_dim` surrogate keys are its
relative). To Varka today such a column is not a date at all. Under this item
it is the same logical value in a second physical form, `int32 yyyymmdd`
beside `int32 days`, with a conversion node each way - the digit split is
three magic multiplies, the recompose is VARKA-42's `make_date` - and the
cost asymmetry is the point: `year` is *cheaper* in the digit form (one
division) than after conversion (the prefix), while `date_add` and
`datediff` are cheaper after. Which form each expression computes in is the
extraction decision, and this is the first case where it is not obvious by
inspection. The literal-divisor `div` and `%` the digit form needs are noted
under VARKA-63 (`m4/PLAN.md` 2.30).

**A catalogue of the date's physical forms.** Each form is defined by which
operations it makes cheap, which is what an extractor trades on. Four
families, by where the form comes from.

*Forms the data arrives in - encodings to accept or convert away from.*

| form | what it is | cheap in this form | cost to reach `int32 days` |
|---|---|---|---|
| `int32 days` (Arrow `Date32`, Spark's own) | days since 1970-01-01 | `date_add`, `datediff`, compare, `dayofweek` | none: Varka's home form |
| `int64 millis` (Arrow `Date64`) | milliseconds at midnight | nothing extra | one magic division by 86400000, and a narrowing from a 64-bit lane to a 32-bit one |
| `int32 yyyymmdd` | decimal digits | `year`, `month`, month keys, range filters on literal bounds | three magic multiplies, then VARKA-42's `make_date` |
| ISO-8601 text `yyyy-MM-dd` | ten ASCII bytes in a `VarCharVector` | equality and range compare as bytes - lexicographic order is date order | a fixed-width digit parse at known offsets, no per-row `String`; VARKA-59's leaf is the template |
| dictionary / surrogate key | an int index into a small table of dates (TPC-DS's `d_date_sk` into `date_dim`; Arrow dictionary encoding) | grouping and equality - the key is the group id; any field the dictionary carries | a gather, which Varka has no vector form of (milestone 4, item 11) - so this form wants its fields computed once on the dictionary, not per row |
| INT96 (legacy Parquet) | Julian day plus nanoseconds | nothing | subtract 2440588 from the day half |
| Julian Day Number, Rata Die, Excel serial | other epochs | as epoch days | one add: "epoch days" is a family, not one form |

*Forms Varka already computes and keeps live across outputs.*

| form | where it exists today | cheap in this form |
|---|---|---|
| civil fields (era, year of era, March month, day of era) | the shared prefix's slots (VARKA-32) | `year`, `month`, `dayofmonth`, `quarter`, `dayofyear`, `last_day`, `add_months`, `trunc` |
| Thursday-shifted days | `ThursdayOf(d)` (VARKA-37) | `weekofyear`, `yearofweek` |
| `floorMod(d + 3, 7)` | `emitFloorMod7`'s scratch | `dayofweek`, `weekday`, `next_day` |
| a derived int32 code | VARKA-59's weekday leaf | any string-argument function, once parsed |

These are what VARKA-58's measurement is about: which of them to materialise
across outputs, and when.

*Forms that would make one operation cheap - candidates for new nodes.*

| form | cheap in this form | note |
|---|---|---|
| month number and day of month, `(year * 12 + month - 1, dom)` | `add_months` as an add plus a clamp, `months_between`, `trunc(MONTH)`, `last_day`, month-keyed grouping | the form the `add_months` kernel rebuilds every time (112 dense-loop calls); several month-arithmetic outputs would build it once |
| `(year, dayOfYear)` | `dayofyear`, `trunc(YEAR)`, year-relative windows | the January day of year is already a prefix tail (VARKA-34) |
| `(isoYear, isoWeek, isoWeekday)` | the week family in one decomposition | VARKA-37's shift is halfway there |
| day of era plus era | every civil field by one load from item 10's 146097-entry table | a conversion whose cost is a gather rather than arithmetic |
| packed bit fields, `year:16 / month:4 / day:5` | every field a shift and mask; compare order preserved | a better `yyyymmdd`: fields free, no decimal divisions; `date_add` impossible without unpacking |
| a `TIME` as `(seconds of day: int32, nanoseconds within the second: int32)` | `hour`, `minute`, `second` as int-lane magic divides by 3600 and 60 - the family VARKA-88's A/B measured at 3.7x the double route - over dividends the type bounds; `second_with_fraction`'s two halves already apart | *added 19 September 2026.* A `TIME` has no calendar, so its one expensive step is the long-lane division: three operations natively, fourteen under AVX2 (`VARKA-88.md` 9.2). The split moves it to the cheap lane once, and the extracts stop being mixed-width kernels, which is `VARKA-102.md` 2.5's question answered by changing the representation rather than by narrowing at the store or waiting for VARKA-28. The conversion is one `ConstDivide` by 10^9 and a multiply-subtract, and it is a true isomorphism on nanoseconds of day, so no guard rides it. The Arrow cache can hold the split as a second encoding of the column (VARKA-116 proved it carries `TIME`), which is the first row of this catalogue made concrete. Measured by VARKA-152 (`VarkaTimeBenchmark`, `VARKA-152.md` 6): under the emitter's existing int-lane division the split buys nothing, because that lowering divides in double lanes exactly as often per row as the long lane does; with a bounded single multiply it buys 4x to 13x in cache and the byte ratio out of it, and the split itself costs less than one long extract. So the representation and the bounded magic divide are one decision - the first case in this catalogue where a form is worth nothing without the lowering its bound licenses. `VARKA-102.md` 8 prices the three routes to the extracts and finds the split's win lives in the *stored* form: a split computed per batch costs about one extract, so it is the cache's encoding - this item's first concrete case - that pays, and the extracts ship first through a narrowing store |

*Forms defined by the batch rather than the value.*

| form | what it buys | note |
|---|---|---|
| frame of reference, `base + int16 offset` (or `int8`) | sixteen lanes per 256-bit vector instead of eight - a 2x lever on every memory-bound row | item 7's packed cache column seen from the kernel's side; widening back is one op |
| constant or run-length (Arrow run-end encoding) | one computation per run and a broadcast; a `year(d)` over a one-day partition is a scalar and a fill | date-partitioned fact tables deliver exactly these batches; Varka computes the same value 4096 times today |
| sorted run, monotonicity known | neighbour `datediff`, period boundaries and windowed features as scans rather than per-lane calendar work | a batch-level fact - an e-class analysis - rather than an encoding |
| null as a sentinel (`Int.MIN_VALUE`) instead of a validity bitmap | the dense body usable with nulls, at one compare per lane | the dense/masked split is already a two-form choice over the same data, made by a null count rather than by cost |

Not worth a node: `float64` days (Excel's real form), `LocalDate` objects (the
row engine's form, the thing being escaped), decimal-string BCD (a worse
`yyyymmdd`).

The families are arithmetic (the second and third tables), layout (the
fourth) and encoding (the first), and an extractor needs a cost for each
conversion and for each operation in each form. Three would pay before any
engine exists and can be measured on the existing benchmarks: the month-number
form under `add_months`-heavy projections, `int16` frame-of-reference offsets
for the lane-width doubling, and the run-length case for date-partitioned
scans. They are the natural first measurements for this item, ahead of the
corpus audit below.

**Design input - what to decide now, before any engine exists.**

* Make the physical form explicit on IR values rather than implied by the
  node type: a representation attribute, and conversion nodes as first-class
  IR. Then an e-graph later is a change of engine, not of language. The
  `DateDayVector`-only match in `isArrowBacked` is the first line to redesign.
  *28 November 2026:* the nanosecond timestamps are the first type measured this way
  (`m9/VARKA-662.md` 4.8 to 4.10): four representations, a measured cost an operation in
  each and a cost a conversion between each two
  (`m9/results/VARKA-662/nanos_representation_costs.tsv`), with what a cost model may and
  may not conclude from them (`m9/VARKA-662-PARTS.md` since 29 December 2026: whole loops
  and conversions, no derived cost), and each conversion an equality under a range condition in
  `proofs/nanos_representations.smt2`. No conversion node exists yet: row 699 adds one a
  conversion it builds.
  *1 January 2027:* the conversions are row 878 of milestone 10, as trees of existing nodes
  (`m9/VARKA-699.md` 3.5).
* Keep analyses semilattice-shaped (make, join, modify), as `dayRange` is;
  add nullability and encoding facts in the same shape.
* Keep the IR as immutable records with structural equality - they are
  already e-nodes; hashconsing is literal-slot interning generalised.
* Turn the register into a cost table keyed by operation, representation and
  width, fed from measurement. It is the extractor's input either way.

**A second source, read 19 September 2026: isomorphic specialization.**
Slesarenko, Filippov and Romanov, "First-class Isomorphic Specialization by
Staged Evaluation", WGP '14 (Gothenburg, 31 August 2014), ACM
978-1-4503-3042-8/14/08, pages 35-46; Shannon Laboratory, Huawei, Moscow.
Transcribed in `sql/varka/papers/slesarenko-2014-isomorphic-specialization.md`
on the owner's decision - the page carries ACM's copyright and permission
notice, under which the README's default is notes only - with the losses the
file's header lists.

What it proposes: in a staged, LMS-style Scala framework, the programmer
*declares* isomorphisms `Iso[From, To]` between an abstract type and a
core-language representation - `DenseVec[T]` as `Array[T]`, `SparseVec[T]` as
`(Array[Int], (Array[T], Int))`, their Figure 5 - and staged evaluation builds
a hash-consed DAG of the program. *Isomorphic specialization* is a rewrite
system over that DAG (Figures 17 and 18) that pushes the `to`/`from` views
along the edges, composing isos through pairs, sums, arrays and functions,
until only core-language nodes remain: abstraction overhead is gone, and the
representation was chosen at staging time, possibly from a data property such
as sparsity. Their evaluation is matrix-vector product at 10^4 x 10^4 over
four dense/sparse pairings and nine sparsity settings: the original versions run
in 167 to 53348 ms and the specialized, LMS-fused ones in 8 to 1134 ms (their
Tables 1 and 2), most of the gain being LMS's loop fusion, with the iso
machinery being what let every representation be tried "for free". Correctness is Conjecture 1, unproven; DAGs are acyclic only;
pairs and sums only.

What it means here. Nearly all of the mechanism is what this project already
is: the IR is immutable records with structural equality, the compiler is the
staging step, CSE and the shared prefix are their collapsing injection, the
emitter is the code generator. What the paper adds is a vocabulary and a
discipline for the design input above - representation as a first-class
object, one declared iso per (logical type, physical form), and
conversion-pushing rewrites that move a representation boundary toward the
leaves or the root so a query computes in one form and converts once - stated
as a formal system with worked rules. Three limits keep it a source and not a
design. It eliminates *abstraction* overhead, of which the kernels have none;
Varka's overhead is arithmetic, so the win is representation *choice*, and the
paper chooses by a hand-written predicate where this item's rule is measured
cost. Its rewriting runs to a fixed point with no notion of optimality, so it
decides how to eliminate views once a form is chosen, not which form to
choose - which is extraction's job, and egg's above. And an iso must be a true
isomorphism; the paper's own footnote concedes "a subset T of tau", and
`yyyymmdd` to days is an injection with invalid encodings, so every such
conversion needs this project's guard-and-decline machinery, which the paper
hands off. The `TIME` split above is the one form in the catalogue that is an
isomorphism outright.

**What must hold whatever is built.** Costs stay measured, never modelled -
the project's evidence (VARKA-52's guard costs its `fromLong`, VARKA-37's fold
runs at 0.41x of `year`, VARKA-58's sharing row) says op counts mispredict by
2x, so extraction by a static cost would pick worse than today's measured
defaults, and the A/B variants (`FloorMod7`, Neri-Schneider, the Julian map)
stay measured. Every rule proves Spark's semantics, nulls and ANSI included;
conversions add their own (item 1's high-word check). Extraction is
deterministic: a fixed point or a deterministic bound, never a wall-clock
timeout, because the pinned fixtures and shape hashes depend on it.

**What it needs first.** One script over the corpus with two columns: how
many expressions match a dozen candidate identities and how many shapes merge
under canonicalisation; and how many columns arrive in an encoding the
evaluator refuses today. The first sizes the algebraic benefit for dates,
which may well be small; the second says how soon the conversion machinery
pays, and that is the number the decision rests on.

**When.** Milestone 7, once there are several types with several ops each,
unless item 1 lands a second physical representation of a value earlier - at
which point the IR decisions above become due, and the engine question is
asked against real conversions rather than one. Candidate rules and their
semantic conditions are recorded in the analysis of 5 September 2026. The
engine itself - egg ported to Java 25 as a library in its own repository
under `github.com/vecbricks`, with the determinism Varka needs and without
proofs, parsing or the ILP extractor - is planned in `PLAN_EGRAPH_PORT.md`,
independent of this item and buildable before it; Varka takes it as a
pinned dependency when this item needs it. *3 October 2026: the owner named
it `jegg`, and the repository `github.com/vecbricks/jegg` exists with the
build, the licence and the plan, which now lives there as its `PLAN.md`;
`PLAN_EGRAPH_PORT.md` here is a pointer to it.*

**The trigger has already fired, in the emitter. Noted 27 September 2026, at the owner's
observation.** A date has two physical forms in Varka today: days since the epoch, the form
the IR knows (`ColumnRef` over a `DateDayVector`), and the civil year-month-day tuple, which
exists implicitly - every calendar node's lowering runs the civil-from-days decomposition and
`add_months` and its kin recompose through `days_from_civil`; the emitter shares the
decomposition as a group's prefix and recomputes it across groups (VARKA-198). The choice of
form is thus made per node kind by the lowering, not per expression. Making it explicit is
what the design inputs above ask for: a representation on IR values, `CivilFromDays` and
`DaysFromCivil` as conversion nodes, and the calendar family as tuple operations. The
identities that pay live between the two forms - `year(add_months(d, k))` is a conversion
round trip today and `(12 * y + m - 1 + k) div 12` in the tuple - and the prefix's forty ops
give a conversion a real price, so dates alone are a measurable first instance of the
extraction this item describes, with `VarkaSharedPrefixBenchmark` and the size ladder as the
yardstick. The other implicit forms the emitter chooses by option today - the four
decompositions of the prefix, the four forms of validity, the lane width and species, the
range proofs that pick a lowering, the per-operation lowerings of division, `trunc` and the
mod-7, and where shared work lives (a register slot, recomputation, or VARKA-198's scratch
buffer) - are the inventory the cost table would have to cover, the per-kernel policies
among them (validity, width, ISA) staying policies. Milestone 6 was declared full the same
day, so the IR decisions are a milestone 7 task, first in this item's order, and VARKA-198's
build should wait for them rather than fix the scratch buffer as a special case.

*Added 6 October 2026: item 85 records what jegg 0.1.0 did on the real IR, takes up this item's
"what it needs first" as its step 1, and names the steps that go deeper.*

*Added 7 November 2026, from the owner's question on the 359a plan: the 128-bit decimal is the
first case with measured data. Its physical forms are the de-interleaved pair (P), adjacent
lanes (A) and the scalar loop (S), measured at 128, 256 and 512 bits on two hosts
(`VARKA-359.md` 10.1). Today the choice is a fixed rule and a width rule: 359a builds P, and at two
long lanes on x86, where P and A are Java fallbacks, its filters decline and S is a row of its own
(`VARKA-359.md` 11.4 and 11.8 point 3). What an extraction would still need is missing: no
measurement of A against P at 128 bits on Arm, where P runs natively (11.4 says aarch64 at 128
bits fuses), and no cost for converting between the forms. That is the data to collect, not a
reason to start the engine inside 359a. The second candidate is the limb-product and carry
networks of rows 361 to 363, which row 506's printer lowers from composite nodes to primitive
ones: several equivalent integer forms compete there. The paragraph "what must hold whatever is
built" applies to both: costs measured, Spark's semantics proved for every rewrite, and a
deterministic extraction.*

### Item 12. Fork-only date functions on intermediates the kernels already hold

Recorded on 4 September 2026 while planning VARKA-37, at the owner's request.
A calendar kernel computes, per date, a set of values it then throws away
after one field is read: the era and year, the March-based day of year, the
month numerator, the day of month, the leap flag, the January day of year, the
weekday, the month start and, from VARKA-37, the Thursday of the ISO week. A
function whose whole cost is a few ops over those is nearly free to fuse. Spark
has no such functions today, so every one of these is fork-only SQL surface and
a product decision before it is a task; the ISO ones are the strongest, because
they answer a grouping question users answer with strings today.

| function | definition | on top of what | about |
|---|---|---|---|
| `yearweek(d)` | the ISO week key as one int, `yearofweek * 100 + weekofyear` | VARKA-37's Thursday prefix, shared by both fields | 2 ops |
| `days_in_month(d)` | the month's length | the closed-form month length of the `datealgo-rs` review plus the leap blend | 3-5 ops, against `day(last_day(d))` recomposing the date |
| `is_leap_year(d)` | the leap flag itself | `emitLeapFlag`'s four ops; boolean output, so milestone 5's boolean lanes first | 4 ops |
| `previous_day(d, 'MON')` | the mirror of `next_day` | the same mod 7 with one subtract the other way | as `next_day`, 15 ops |
| `months_diff(d1, d2)` | `(year1 - year2) * 12 + month1 - month2`, an int | two prefixes | 3 ops past them, against Spark's double-valued `months_between` |
| `iso_week_start(d)` | the Monday of the ISO week, `ThursdayOf(d) - 3` | VARKA-37's shift | 1 op; `trunc(d, 'WEEK')` already gives it |

Compositions users write for the same things now fuse further than this
section first assumed. `trunc(d, 'WEEK')` for the previous Monday and
`datediff(d, trunc(d, 'QUARTER'))` for the day of quarter were already one
kernel, and since VARKA-63 lowered int arithmetic the `+ 1` after that and the
`+ 2440588` that turns `unix_date(d)` into a Julian day number are in the same
kernel too. Only the first of them loses its ANSI check, though: `datediff` is
bounded by the date contract, while `unix_date(d)` is the date column relabelled
(VARKA-41 gives it no node of its own), and a column carries no bound - so that
one fuses with the check rather than without it. The `/ 7 + 1` of a week of month is still residual, because
integer division has no arm; that part waits, though for `div` rather than for
the arithmetic. This paragraph named milestone 5's VARKA-30 (ANSI integer
arithmetic) as what these were waiting for; VARKA-63 delivered the arithmetic
itself in milestone 4, and it is still why VARKA-57 gives
`extract(DAYOFWEEK_ISO)` a node of its own rather than lowering the
`Add(WeekDay, 1)` the analyzer desugars it to - the dedicated node is cheaper
than the general arm, not a substitute for it. So the functions in the table
are now a convenience and a shared-prefix saving rather than the only way to
get these as one kernel.

Two cautions. A string or double output leaves the int lane whatever the
arithmetic costs, so `dayname`, `monthname` and `date_format` fields wait for
the formatter (section 6) and `months_between` as Spark defines it for the
double lane. And the sharing rule cuts both ways: `weekofyear(d)` beside
`year(d)` in one projection decomposes twice, once over the Thursday and once
over the day, so a query mixing ISO and calendar fields pays two prefixes;
`yearweek` avoids that by living on the Thursday side alone, which is another
argument for it.

### Item 13. The row boundary: 22 ns of every 25 are not the kernel

*Recorded 7 September 2026, at the owner's request, from the reading of
`VarkaThroughputBenchmark`'s committed file that followed VARKA-70. Items 13
and 14 are the two places the survey of that file puts the next order of
magnitude; neither is a lane, an expression or a target, which is why they
are catalogue items here rather than tasks in milestone 5.*

**The number.** In `VarkaThroughputBenchmark-jdk25-results.txt` the row
consumer costs the same whatever the kernel computed: `chain depth 1` 25.1
ns/row, `chain depth 8` 25.0, `date_add` 25.2, `datediff` 26.2, `dayofweek`
26.6, and the Janino baseline for `date_add` 27.0. The columnar consumer
runs the same shapes at 2.4 to 6.9 ns/row, and the parity harness puts the
`date_add` kernel itself near 0.1 ns/row. VARKA-19 measured this floor,
named it (assemble-then-read, a flat ~25 ns/row), and recorded that
fusing row consumers stays on because the heavy shapes still win against
Janino's own 20 to 31 ns/row; it did not attack the floor, and said the
question reopens when there is a reason to. The reason is that after VARKA-70 the kernels are fast enough that a row consumer sees none of it.

**Where the 22 ns go.** `VarkaColumnarToRowExec` turns its fused batch
into rows the way the stock transition does when codegen is off: a
`ColumnarBatch.rowIterator()` whose row reads each field through an
`ArrowColumnVector` accessor, and an interpreted `UnsafeProjection` that
copies the row out. Per row that is one virtual accessor call per field,
Arrow's bounds checks behind each, and one row write; per batch, nothing is
amortised. The node is deliberately not `CodegenSupport` - its own doc says
"correctness first, codegen support is a follow-up" - so whole-stage
codegen splits at it, and the parent stage, which would otherwise read the
vectors directly into its own variables, starts from rows instead. Spark's
own `ColumnarToRowExec` is `CodegenSupport` and pays neither the iterator
nor the projection; that its baseline still reads 27 ns/row here says the
accessors and the `toRdd` boundary carry a good share of the cost too, which
is what the first step below measures rather than assumes.

**Two levers, in order.**

1. *Join whole-stage codegen.* Make the node `CodegenSupport` the way
   `ColumnarToRowExec` is, producing the fused outputs as the parent's input
   variables straight from the kernel's vectors - the follow-up the node's
   doc already names. For a codegen consumer, an aggregate or a `noop`
   sink, no row is materialised at all; the fused columns are read once,
   by the consumer, at the accessor's cost and nothing else. The mixed
   projection's merge-at-row (VARKA-12) becomes the residual expressions
   evaluated inside the same generated loop, which is where Janino puts
   them anyway. Correctness is the reason it was deferred: the node
   carries the whole fused projection, and a codegen parent that reads a
   vector after the evaluator released the batch reads freed memory, so the
   batch lifetime has to follow the generated loop, not the iterator.
2. *A bulk row writer for the consumers that stay rows.* Exchanges, sorts
   and `toRdd` need `UnsafeRow`s. Every Varka output is fixed width, so
   for a projection of fixed-width columns the row layout is fixed too - a
   null word and eight bytes per field - and a whole batch's rows can be
   written as one contiguous buffer by a column-to-row transpose that reads
   the Arrow buffers directly, never through an accessor, with one reused
   `UnsafeRow` pointed at successive offsets. That runs at memory bandwidth,
   1 to 2 ns/row for three fields, against 22.

**The admission check.** A JMH pair on one 10000-row two-column batch:
the read-back as the node does it today, Spark's codegen read-back from the
same `ArrowColumnVector`s, and the transpose from the raw buffers. It
splits the 22 ns into accessor, projection and iterator shares and says
which lever pays first; registered expectation, transpose under 3 ns/row
and codegen read-back under 8. Then the throughput file's `row consumer`
section is the gate: `chain depth 1, row consumer` from 25.1 ns/row to
under 8, and `residual-heavy projection, row consumer` (50.5) no worse.

**What it changes upstream of here.** VARKA-19's acceptance rests on the
floor; with the floor at a third of Janino's cost the cheap chains stop
losing at 0.8x and the rule's open cost-model question closes without a
cost model. Item 5's aggregate wiring is the other way to remove the row
boundary for the targets in section 3, and the two are complementary: item
5 for the queries whose consumer Varka owns, this item for every other.

*31 December 2026:* the admission check is done, in `../m9/VARKA-680-ROWS.md`, on four CPU models:
the copy of the row is about 15 ns of the 34 to 45 and the chain of iterators most of the rest.
Lever 2 is row 871 of milestone 9. Lever 1 is part R2 of its row 872, built only if the gate still
finds a loss under a generated consumer after row 871; part R3, which looks for it, is built first. The expectation above missed for
`date_add` on the Xeon 8370C: the block writer adds about 11 ns a row to the columns, not under 3, and
the generated read under `max` about 12, not under 8.

### Item 14. The columnar floor: 2.5 ns/row around a 0.1 ns/row kernel

*Recorded 7 September 2026 with item 13.*

**The number.** Same file, columnar consumer: `chain depth 1` 2.5 ns/row,
`chain depth 2` 2.5, `chain depth 4` 2.5, `chain depth 8` 2.4 - a kernel
eight times the work costs nothing more end to end. `date_add` over the
two-column `varka_dates` fixture reads 6.9, `date_sub` 5.4, the VARKA-56
control 5.0, `datediff` 3.6. Against a kernel the parity harness measures
in tenths of a nanosecond, about 95% of the columnar path's time is spent
around the kernel, and it moves with the fixture's column count more than
with the expression.

**What the code does per batch.** Three fixed costs are visible without a
profile, none of them measured on its own:

* Every scan re-decodes its cached batch. `ArrowCachedBatch` holds the
  IPC bytes on the heap; `deserializeToRoot` reads them back through
  `MessageSerializer` into freshly allocated off-heap buffers and
  `VectorLoader.load`s a new root - a copy of every selected column, per
  batch, per scan, with `spark.sql.execution.arrow.cache.prefetch.enabled`
  off by default so it sits on the critical path. Spark's own
  `InMemoryColumnarBenchmark` measures exactly this at 10.7 M rows/s for
  the stock cache (item 8's table).
* Every output vector is allocated fresh: `allocateVector` calls
  `allocateNew(len)` per output per batch, and the driver zeroes the
  validity again for any output the bitmap pass does not serve.
* The batch is 10000 rows, `spark.sql.inMemoryColumnarStorage.batchSize`'s
  default, chosen for the row cache's memory profile. At that size a
  one-microsecond kernel runs beside allocator calls, iterator hops and
  the decode above, and the kernel's share cannot be large whatever it
  computes.

**The admission check is a profile, not an argument.** An async-profiler
flame graph of the columnar `chain depth 1` row, and the same row at batch
sizes 10000, 65536 and 262144, on an idle machine, committed as a results
file beside the throughput one. It attributes the 2.5 ns among decode,
allocation, the sink and the kernel, and the sweep says how much of it is
per-batch rather than per-row. Registered expectation: decode is the
largest share and the sweep halves the floor by 65536 rows.

**The levers the profile chooses between.** Retain decoded batches - keep
the off-heap Arrow buffers rather than the IPC bytes for a hot cached
relation, which is an accounting change in the cache's memory manager and
turns the per-scan copy into a pointer; pool the output vectors per task,
which VARKA-70's whole-bitmap pass makes safe for served roots because the
pass overwrites the validity it would otherwise have to zero; turn prefetch
on by default if the profile shows decode on the critical path; and give
the Arrow cache its own batch size rather than the row cache's. Item 7's
frame-of-reference form of a date column belongs to the same decision:
what a batch costs to *arrive* is now the number, not what the kernel does
with it once it has.

**What it changes upstream of here.** Every columnar relative in the
throughput file - the 5x to 8x against Janino the README quotes - is
bounded by this floor, not by the kernels; the parity harness's numbers are
the kernels' own and stay as they are. The targets in section 3 run on
Arrow-cached copies (item 7), so this floor is in every number this
milestone will publish.

### Item 15. Moved from milestone 5 on 15 September 2026

Milestone 5 was re-scoped that day to one lane - the long lane - and the types
that share it (`bigint`, `TIME`, day-time intervals - and, until 17 September,
the timestamps, which then moved to item 31), ending in a public message about
`TIME`. Fourteen open rows had no bearing on that and
moved here, on the 4 and 11 September precedents: text and task numbers
unchanged, each design section still where it was in `m5/PLAN.md`
with a note under its heading, so every citation resolves. None is ordered
against this milestone's spine (section 5); each re-enters with its own
argument, and the reason it left is the start of that argument.

| task | what it is | `m5/PLAN.md` | why it left milestone 5 |
| ---: | :--- | :--- | :--- |
| 25 | ILP: the unroll factor as a plan decision | 2.24 | int32 tuning, and its harness has to be re-established before it measures anything |
| 27 | Boolean outputs | 2.1 | a projection output the `TIME` message does not need; the borderline call - a `TIME` benchmark row wanting `SELECT t1 < t2 AS flag` argues it back |
| 49 | Exact civil-from-days in long lanes | 2.6 | date-algorithm precision; uses the long lane but serves dates |
| 64 | Statistics-directed guard selection | 2.28 | int32 guard tuning; also what VARKA-104's `div`/`%` over unbounded `bigint` would need, so it may be the first back |
| 65 | Joffe's `fast32` civil-from-days | 2.7 | a calendar algorithm for the int32 date path |
| 66 | Second-level chrono fragments | 2.8 | a calendar refactor for the int32 date path |
| 72 | Output order for prefix affinity | 2.25 | calendar-prefix tuning |
| 73 | A stopping rule for the guard walk | 2.26 | int32 guard-walk tuning; its admission check is done and recorded there |
| 74 | The validity-word algebra's missing axioms | 2.9 | an optimisation of the existing validity pass |
| 75 | Zero-copy validity for leaf words | 2.10 | an optimisation whose bound moved below its own decline line |
| 80 | String-column compaction keeping the Arrow layout | 2.27 | strings, sized for this milestone's item 3 |
| 82 | The mask-to-long disposal in a checked kernel | 2.12 | a micro-optimisation of the int32 checked path |
| 87 | The epilogue is the one method no budget bounds | 2.18 | kept for a future fix at the owner's request; milestone 5's section 6 says when it would come back |
| 98 | Two filter rows under 1.0x because the consumer counts | 2.33 | the read-back floor - this milestone's item 13, which is where it now belongs |

*30 September 2026, for VARKA-72, from VARKA-200's admission check (`VARKA-200.md` 2):* the
case it names, measured. The fields of two dates interleaved take a loop method per output under
every partition that keeps the order - 24 methods for 24 fields, each loading its prefix -
because adjacent outputs share nothing and two fields with loaded prefixes are 26 ops, over the
group budget's 16, with no reuse to open the wider bound; the fields of twelve dates take 12
methods listed by date and 48 listed by field. The exact partition of VARKA-200 cannot help
there; only the order can.

*30 September 2026, for VARKA-72, from VARKA-190 step 2 (`VARKA-190.md` 11.5):* the same
problem one level up. Several kernels per projection (`severalKernels`, on by default) serve a
projection past `MAX_INPUTS` columns, and they cut it in projection order: the first kernel takes
entries until its sixty-four columns are taken, and a later entry that reads another column is
left to a later kernel, formed the same way. That ignores what entries share - a column two
kernels both read is read twice per batch, and a subtree both compute is computed twice. The
better cut clusters the entries by the columns and subtrees they share before filling the
kernels, which each entry's column bitset and the IR's interned DAG already expose, so one
clustering could serve this task's order and the kernels' cut alike. It needs no e-graph: an
e-graph chooses among equivalent forms of an expression (item 11), where this partitions a
fixed one.

*4 November 2026, from row 343's part 343a3b (`m8/VARKA-343.md` 2.2.1, its open point 2, recorded by
the owner's word):* the kernels of a projection are cut by width as well. Roots of one width share a
kernel - `INT` with `FLOAT`, `LONG` with `DOUBLE` - but a 32-bit root beside a 64-bit one still
takes a kernel of its own (`lanesShare`), so `SELECT i + 1, x * 2.0D` runs two loops a batch.
The cut is the drive: each root's tree chooses its own (`VarkaKernelPlan.emissionLane`), so a root
with no 64-bit node never joins a 64-bit kernel, though the store of a 32-bit value from the low
half of a 64-bit species exists (`VarkaBodyEmitter.emitLowHalfStore`, for the 32-bit roots of a
kernel that converts between widths). Joining them chooses one drive across the roots; the cut
above would then weigh the shared columns against the 64-bit kernel's half-width 32-bit work.

*3 November 2026, for VARKA-25, from a reading of the loops JIT engine (github.com/4ekmah/loops,
Apache-2.0):* its linear-scan allocator computes each vector register's live interval, so it has
the peak live count for free; Varka has none. The planner version of `m5/PLAN.md` 2.24 (and row
25's done-when) rests on "the live-temporary count the emitter already computes", to decline
unrolling a shape whose live set fills the register file. No such count exists: `VarkaEmitCost`
predicts bytes and call sites, `VarkaEmitBudget` caps ops and holds fixed local-slot counts per
lowering (`CHRONO_PREFIX_SLOTS`), not a count for the DAG, and `Slots` tracks live validity words.
`VarkaEmitBudget`'s javadoc concedes that "a lowering with more live values per op could still
spill", and VARKA-32 measured what a spill costs (equal vector op counts, 74 xmm spill moves
against 4, 165 against 236 M rows/s; `skills/the-jit.md`). Unrolling by K multiplies the live
values, so the rule matters most where x86 has 16 vector registers: an AVX2 host such as the EPYC
7763 runners. A 128-bit run on an AVX-512 host still has 32 (`x86.ad`'s `vectorx_reg` takes the
EVEX class whenever the CPU has AVX512F), so the laptop shows a 16-register file only under
`-XX:UseAVX=2`. When VARKA-25 returns, its admission check first counts the vector values live at
once per loop method from the built class (`max_stack` undercounts, since shared nodes sit in
locals, and the vector-typed locals overcount, so both are read) and compares them with the spill
moves C2 emits on a 16-register file; `dev/varka_emit.sh --asm` reads only `loopDense0` today, so
the probe is extended to every loop method first. If a count separates the methods that spill
from those that do not, the planner predicts it from the IR in `VarkaEmitCost` and the unroll and
grouping rules read it; if none does, 2.24's rule is restated without it. No loops code is taken.

*3 November 2026, for VARKA-25, from `m8/READING_LLVM_LV.md` 2 (a):* LLVM's loop vectorizer has
the count the note above finds missing. `calculateRegisterUsage` opens an interval at each value's
definition and closes it at its last use, in emission order, and keeps the peak per register class.
For Varka the classes are vectors, `VectorMask`s and validity longs, the dense and masked bodies
are counted apart, a calendar or division node counts at its `*_TMP_COUNT`, and invariants count
once, not per unrolled part: 2.24's broadcast confounder, a broadcast pinned in a local being an
invariant and one emitted per use not. The rule then reads
`K = min(2, bit_floor((R - invariants - 1) / max(1, live - 1)))`, R being 16 or 32 by host and 2
the measured cap. Every unroll number so far had 32 registers (the narrow run used
`-XX:MaxVectorSize=16`), so the admission check is measured on an AVX2 host or under
`-XX:UseAVX=2`. LLVM would interleave the 8-op chain and not the 20-op one, the reverse of what
Varka measured; the hypothesis is C2's `LoopUnrollLimit` (item 26, "Unrolling, from the source"),
which unrolls the small body itself, so the JIT log of the two benchmark loops is read before K is
gated on it. At K = 2 the remainder is one unmasked K = 1 iteration for a full group left over,
then the one masked iteration of today.


### Item 16. Borrowed from PolarDB-X's vectorized executor

Recorded on 16 September 2026, from a survey of PolarDB-X SQL
(`github.com/polardb/polardbx-sql`, module `polardbx-executor`) made at the
owner's request while milestone 5's first PRs waited on CI. PolarDB-X solved the
same problem with the opposite toolkit: it targets Java 8, so it has no Vector
API and every kernel is a plain loop shaped for C2's auto-vectorizer; the kernels
are generated at build time by FreeMarker into one class per operator, type pair
and column-or-constant shape (`src/main/codegen/templates/*.ftl`), with a
registry that lets a hand-written kernel displace a generated one; columnar data
is ORC, decoded lazily; nulls are a `boolean[]` per block rather than a bitmap;
and its vectorized tests are YAML-driven type matrices with hand-written expected
values - no differential against the row engine, no fuzzer, no committed
benchmarks. On emission, null handling and testing Varka keeps its own answers.
Four mechanisms are worth this milestone's attention, ranked, each with the file
that shows it. A fifth, the packed MySQL datetime layout whose `EXTRACT(YEAR)` is
a shift and a division (`polardbx-common/.../time/core/TimeStorage.java`,
`vectorized/ExtractVectorizedExpression.java`), is deliberately not on the list:
Varka's sources are Spark's physical types, epoch days and nanoseconds of day,
so the decomposition PolarDB-X avoids is the conversion Varka would have to pay
to reach that layout; it belongs in the design notes of the Arrow datasource, if
that ever chooses its own storage layout, and nowhere else.

1. **Per-node fallback through a derived input.** PolarDB-X falls back per
   expression node: a function with no vectorized kernel becomes a row loop
   writing one intermediate slot of the chunk while its siblings stay vectorized
   (`vectorized/BuiltInFunctionVectorizedExpression.java`; the tree is built by
   `vectorized/build/Rex2VectorizedExpressionVisitor.java`, slots by
   `addOutput()`). Varka falls back per projection entry and per batch. The hook
   already exists: VARKA-59's derived inputs compute a column per batch ahead of
   the kernel. A declined subtree could become a derived input evaluated by
   Spark's row path, and the rest of the expression stays fused, which shrinks
   the ghost fallback's blast radius from the whole entry to one node. The first
   Varka task here is a measurement: what a declined subtree costs today against
   the same entry with the subtree derived.
2. **Overflow that widens instead of falling back.** Decimal subtraction runs
   the batch at 64 bits with a branchless accumulated flag,
   `overflow |= ((l ^ r) & (l ^ result)) < 0`, and only if it fired re-runs the
   batch at 128 bits (`vectorized/math/FastSubDecimalColDecimalColVectorizedExpression.java`,
   `doDecimal64SameScaleSubTo128`; `DecimalBlock` carries a runtime state that
   picks the narrow form when both inputs allow it). Varka accumulates a
   checked-arithmetic mask the same way and, on overflow, declines the batch to
   rows. Once VARKA-29's long lanes exist, an int32 batch that overflows can
   re-run at 64-bit lanes in the same kernel class rather than leave it. Depends
   on 29 and on VARKA-28's lane-width conversion; not before.
3. **Selection narrowing across `AND` and `CASE`.** The right arm is evaluated
   only over the rows the left arm selected, by swapping a temporary selection
   onto the chunk and restoring it (`vectorized/logical/FastAndLongColLongColVectorizedExpression.java`,
   generalised as `VectorizedExpressionUtils.conditionalEval` and used by
   `CaseVectorizedExpression` and `CoalesceVectorizedExpression`). Varka
   evaluates both arms under masks and blends, which VARKA-62 measured at 7.0x for
   `CASE WHEN`; for a cheap arm the blend wins. For an expensive arm behind a
   selective predicate - a calendar decomposition of thirty ops - compress,
   evaluate, expand may win, and the Vector API's `compress` and `expand` make it
   expressible. A build-both-and-measure task, per the house rule, over the
   `CASE` shapes the surface already times.
4. **An adaptive dense-versus-selection choice per batch.** The lazy evaluator
   picks among no selection, a full selection vector, partial selection and
   evaluate-dense-then-intersect from the measured cardinality against a ratio
   (`operator/scan/impl/DefaultLazyEvaluator.java`, `EvaluationStrategy.get`).
   Varka's columnar filter always compacts into a fresh dense batch. For a filter
   that keeps most rows, passing the mask and evaluating dense is cheaper than
   compaction; for a selective one, compaction is right. Measurable on the
   filter shapes in the surface, and it touches only the filter node.

Two more are on the record for later milestones rather than this one:
dictionary pre-evaluation of constants - a constant mapped to a dictionary id
once, the batch compared as ints, a constant absent from the dictionary making
the whole batch false (`vectorized/compare/EQVarcharColCharConstVectorizedExpression.java`)
- which fits Varka the day it reads dictionary-encoded Arrow strings; and lazy
blocks with the surviving selection handed back to still-undecoded projection
columns (`operator/scan/impl/AbstractScanWork.java`, `rebuildProject`), which is
a reader-boundary shape for the Arrow datasource.


*Added 16 September 2026.* Item 24 records Comet's working form of the per-node
fallback above: Spark's own generated code for one expression, compiled into a
batch kernel over the Arrow columns and run inside the columnar pipeline.
Item 28 records Gluten's: a partial project that converts only the needed
input columns to rows, evaluates the unsupported expressions with Spark's
`UnsafeProjection`, and composes the result column back into the batch.

### Item 17. Compared against Apache Druid's vectorized engine

Recorded on 16 September 2026, from a survey of Apache Druid
(`github.com/apache/druid`, `processing/src/main/java/org/apache/druid/math/expr/vector`
and `segment/vector`) made at the owner's request the same day as Item 16.
Druid is a mirror more than a source: it made several of Varka's choices
independently and, in places, chose the option Varka measured and rejected. Its
vector engine decides vectorisability per query and segment, works over primitive
arrays with a `boolean[]` null vector beside them (or `null` when a batch has
none), gives every operator its own final class so call sites stay monomorphic,
and since 2024 carries an optional `jdk.incubator.vector` package
(`math/expr/vector/simd/`, off by default) in which each op is a class with a
`loopBound` main loop and a scalar tail that reuses the non-SIMD processor's
lambda. Its calendar functions (`timestamp_floor`, `timestamp_extract`,
`query/expression/TimestampFloorExprMacro.java`) call Joda per row. Its guarantee
that the two engines agree is `VectorExprResultConsistencyTest`: a corpus of
expression strings run both ways at vector sizes 3, 8, 17 and 67, with a random
and a sequential binding generator, comparing errors as well as values, and a
twelve-line subclass that re-runs the whole corpus with the Vector API flag on.

What Varka already has or has measured past: lengths that are not multiples of
any lane count (the fuzzer's and the emitter matrices' 1, 3, 7, 15, 17, 33, 65,
257); the flag flip, as the gate's `narrow` step; one lowering for the dense loop
and the masked epilogue rather than a shared scalar lambda; bitmaps rather than a
`boolean[]` shadow, which is the representation the validity-word work timed
against; duplicate column reads deduplicated at the kernel's input mapping; and
guards with a per-batch decline where Druid's SIMD rule excludes any op that can
throw mid-lane (`SimdSupportedBinaryOp.DIV`). VARKA-81's error entries are the
corpus shape Druid's consistency test confirms.

Two things are worth taking.

1. **Bucket short-circuit for time-ordered batches.** Druid never floors
   `__time` per row when grouping by granularity: because segments are
   time-sorted, `query/vector/VectorCursorGranularizer.java` walks bucket
   boundaries and splits the vector into ranges, and skips reading the time
   column when one bucket covers the whole interval. Varka has the ingredient
   without a sortedness assumption: the Arrow cache's per-batch column statistics,
   the ones the in-memory scan already prunes on. When a batch's minimum and
   maximum date fall in one month, `trunc(d, 'MONTH')`, `year(d)`, `month(d)` and
   `add_months(d, n)` over it are one decomposition and a broadcast, not one per
   lane. Time-series data is exactly the shape milestone 5's `TIME` work is about,
   so this is a candidate for the first task after it that has a benchmark row to
   show it on. The first step is the measurement: how often the surface's cached
   batches are single-bucket at day, month and year.
2. **Cost-ordered conjuncts with an early exit.** `query/filter/FilterBundle.java`
   sorts an `AND`'s children by `estimatedComputeCost()` and
   `segment/filter/AndFilter.java` stops as soon as the selection is empty.
   Varka's fused filter computes every conjunct's mask for every lane. Ordering
   conjuncts by a static cost from the value-range analysis, and leaving the rest
   of the batch once the running mask is all-false, is a bounded change in the
   emitter; it is the same question Item 16's selection narrowing asks of `AND`,
   and should be measured with it rather than separately.


### Item 18. Velox's expression evaluator, compared

Recorded on 16 September 2026, from a survey of `velox/expression` and
`velox/vector` at commit `484ef82`, made at the owner's request. Velox's calendar
functions were read earlier for a different question and the record of that is
`sql/varka/skills/calendar-algorithms.md`, "Velox is a semantics reference for
the calendar family, not a performance one"; this item is the evaluator, which
that read did not cover. As with Items 16 and 17, most of what it shows is this
engine's design arrived at independently, and the value is in the three things
it does that this engine does not.

**Arrived at twice.** `Expr::evalArgsDefaultNulls` narrows the row set word by
word as each argument's nulls become known (`rowBits[j] &= flatNulls[j] |
errorNulls[j]`, `Expr.cpp`), so a function body never sees a null row: the
validity-word algebra in lanes. ANSI arithmetic returns a status per row rather
than throwing (`velox/functions/sparksql/Arithmetic.h`, `CheckedAddFunction`),
which is the checked-arithmetic mask; `TRY` ORs an error bitmap into the result's
nulls (`TryExpr.cpp`, `nullOutErrors`), which is the `NULL` overflow mode; the
error bitmap itself allocates exception objects lazily and is one word scan when
empty (`EvalCtx.h`, `EvalErrors`). The flat-no-nulls path that skips every piece
of bookkeeping (`Expr::evalFlatNoNulls`) is the dense body.
`SimpleFunctionAdapter` turns one scalar signature into a family of loops chosen
per batch from facts - no nulls, all ASCII, all inputs flat or constant - and
says in a comment why the duplication is deliberate ("applying this check once
per batch instead of once per row"); this engine makes the same choice per shape
at emission and per batch on the null count. Constant folding before compilation
(`ExprCompiler.cpp`, `expression::optimize`) is the optimizer's job here.

**Where this engine is right to differ.** Velox raises an ANSI error per row;
here `FAIL` declines the batch to the row engine, because Spark's error carries
the offending row's values and its exact message, which the row engine produces
and a kernel would have to reconstruct. And Velox keeps rows that errored active
under `AND` so a later conjunct may short-circuit them to false
(`ConjunctExpr.cpp`, `extraActive`); Spark evaluates conjuncts in order and an
erroring left conjunct fails the query, so that rule does not transfer as
written. Item 19 records Trino's form of it, which does: reorder only terms
that cannot fail.

**Three things worth taking.**

1. **Dictionary peeling with cross-batch memoisation.** `Expr::peelEncodings`
   and `PeeledEncoding::peel` (`PeeledEncoding.cpp`) evaluate the whole expression
   once over a dictionary's values and re-wrap the result with the indices, when
   every non-constant input shares the same indices buffer; `Expr::evalWithMemo`
   then caches the evaluated dictionary across batches, keyed on the identity of
   the dictionary's base buffer, starting only when the same base is seen a second
   time (`baseOfDictionaryRepeats_`) so memory stays bounded, and excluding rows
   that errored. This is the general form of Item 16's sixth point, the
   constant-only trick, and it is the shape of the Arrow dictionary-encoded
   strings this engine declines today. It belongs with Item 3 and supersedes
   16.6: the fused loop runs over the dictionary, the indices are re-wrapped, and
   the second batch over the same dictionary costs nothing.
2. **The conjunct metric.** Where Items 16 and 17 speak of cost ordering, Velox
   orders by clocks per row eliminated - `timeClocks_ / (numIn_ - numOut_)`,
   `velox/common/base/SelectivityInfo.h` - accumulated across batches, with the
   sort run only when a scan finds an inversion (`maybeReorderInputs`). If
   selection narrowing across `AND` is ever built here, this measured metric
   replaces a static cost.
3. **Benchmark sets as differential tests.** `ExpressionBenchmarkBuilder::
   testBenchmarks()` evaluates every expression in a benchmark set and asserts it
   equals the first before anything is timed. This engine's surface driver
   asserts fusion and counts fallen-back batches, but writes both arms to the
   noop sink and never compares their answers; a checksum per arm, computed once
   outside the timed loop and required equal, would catch a fast wrong kernel
   that the differential suites happen not to cover. It is a small infrastructure
   task and should land before VARKA-118's final benchmarks; it is to be filed as
   a milestone 5 row beside VARKA-123 once #220 has merged, since both land on the
   same table lines.

**Noted for later.** The expression fuzzer wraps several input columns in one
shared dictionary and randomly deselects rows so that the peeling thresholds are
crossed (`ExpressionFuzzerVerifier.cpp`); that is the fuzzing the IR fuzzer will
need the day dictionaries arrive. Its three-way check - common path, a naive
per-row evaluator inside Velox, and an external engine through SQL - is what this
engine already has as the reference evaluator plus the row engine. Its shared
subexpression cache is keyed on the identity of the input vectors with a
partial-row top-up (`Expr::evaluateSharedSubexpr`), which an interpreter needs
and a fused loop with compile-time common subtrees does not.


### Item 19. Trino's expression evaluator, compared

Recorded on 16 September 2026, from a survey of `core/trino-main` (`sql/gen`,
`sql/gen/columnar`, `operator/project`, `simd`) and `core/trino-spi` at commit
`15587ef846a`, made at the owner's request. Trino was not in the record before
this. It is the JVM engine nearest to this one in situation - generated bytecode
over columnar blocks, a per-batch choice between null-aware and null-free loops,
a class per expression - and the survey found the same convergence as Items 16
to 18, plus two things worth taking and one correction to Item 18.

**Arrived at twice.** Trino's columnar filter path (`sql/gen/columnar`, added in
June 2023, commit `c4d6fe74448`) generates one class per filter with two entry
points, `filterPositionsRange` over a contiguous range and `filterPositionsList`
over a position list, and inside each an `if (block.mayHaveNull())` chooses a
null-checking loop or a bare one (`CallColumnarFilterGenerator`): the twin
bodies, chosen per batch, over a selection that is a range or an index list
(`SelectedPositions`), as in Item 16. Each filter class is compiled once per
expression and cached (`ColumnarFilterCompiler.filterCache`), and loaded in a
private class loader (`IsolatedClass`) so that one expression's profile does not
pollute another's, which is what this engine's shape-keyed classes do. Its
compaction of a nullable long column for the wire is this engine's
`SelectionVectorOps` line for line - a validity word turned into a
`VectorMask.fromLong`, `compress`, a store, advance by the bit count, a scalar
tail (`LongArrayBlockEncoding.compactLongsWithNullsVectorized`, December 2025);
and in July 2026 (commit `71781e97f6d`) Trino moved its nulls from a byte per
row to a bitmap, arriving at Arrow's validity layout from the other direction.
Its dictionary handling is Velox's (Item 18.1) with a plainer policy: a filter
over a dictionary runs once over the dictionary's values into a boolean mask
indexed by id and reuses the mask while the same dictionary object keeps
arriving (`DictionaryAwareColumnarFilter.selectedDictionaryMask`); a projection
processes the dictionary when it is no larger than the batch, or on the first
batch, or when the last dictionary was used for more positions than it had
values (`DictionaryAwarePageProjection`). The two policies together are enough
for Item 3.

**Where it stops, and this engine goes on.** Trino requires the Vector API
module at startup (`TrinoSystemRequirements.verifyVectorApiEnabled`) and uses it
in Parquet decoding and exchange serialisation, not in the evaluator: its filter
loops are scalar bytecode left to C2's auto-vectoriser, the bet Gandiva makes
with LLVM (`VISION.md`, section 14) and the one the AVX2 investigation showed
does not pay on the JVM. Its date and time functions run row by row over Joda's
`ISOChronology` (`DateTimeFunctions`), so there is no calendar kernel to learn
from. Its `TIME` is picoseconds since midnight in a long with twelve digits of
precision, its `time + interval` wraps modulo a day (`TimeOperators.add`) and its
casts between precisions round rather than truncate, wrapping to midnight
(`TimeOperators`, `round(...) % PICOSECONDS_PER_DAY`); when milestone 5's `TIME`
arithmetic lands, Trino's answers for wrap-around and precision change are one
more reference to hold the row engine's fixtures against, not an authority.

**Two things worth taking, and the correction.**

1. **Reordering guarded by "cannot fail".** `AndFilterEvaluator` runs the
   conjuncts in an order it learns: each term is scored by time taken per
   position it removed, `totalTime / (1 + filteredPositions)`, the order is
   re-sorted once about eight thousand positions have passed and only when a
   scan finds an inversion, and a term that has never run scores infinite so it
   is not promoted (`FilterReorderingProfiler`, November 2024, commit
   `7b36b0bbd8b`, whose TPC-H `AND` benchmark went about five times faster).
   That is Velox's metric (Item 18.2). What Trino adds is the rule that makes it
   legal under ordered semantics: `isReorderingSafe` allows it only when no term
   `mayFail` (`IrExpressions.mayFail` - function metadata declaring
   `neverFails`, division by a constant that is not zero, casts checked case by
   case), and under assertions the function manager wraps every `neverFails`
   implementation to throw if it ever does (`FunctionManager
   .reportIfNeverFailsViolated`). This is the correction to Item 18: reordering
   transfers to Spark for terms that cannot fail, and this engine already has
   the proof of "cannot fail" per node - `VarkaRangeAnalysis` (VARKA-84) decides
   whether a node's guard is armed at all. A fused conjunction over nodes whose
   guards are all `NONE` may be reordered by the measured metric; one with an
   armed guard keeps Spark's order, since a guard that trips declines the batch
   and the row engine must see the rows in the order that decides which error,
   if any, is raised.
2. **A capability gate on `compress`.** `BlockEncodingSimdSupport` reads the
   CPU's flags and enables the `compress` path only where the instruction is
   native - `avx512f` for ints and longs, `avx512vbmi2` for bytes and shorts,
   SVE on ARM - because the JDK gives no way to ask whether `compress` is
   intrinsic or emulated and the emulation is slower than the scalar loop it
   replaced; NEON-only machines, Graviton2 among them, get the scalar path. This
   engine's `SelectionVectorOps` says the same thing in its own comment and has
   no gate. Its "both widths" measurement (`VARKA-24.md`) was the 128-bit
   lane override on the Zen 5, which has native `VPCOMPRESSD` at 128 bits too,
   so the emulated path has never been measured here, and VARKA-62's runner
   census says most of the GitHub pool - the Zen 3 EPYC 7763 above all - reports
   no AVX-512 flags at all. The measurement is one benchmark run with the JIT
   held to AVX2 (`-XX:UseAVX=2` on the Zen 5 makes `compress` emulated), and the
   gate is a few lines beside the datapath probe VARKA-62 already has. It is to
   be filed as a milestone 5 row beside VARKA-123 and Item 18's checksum row once
   #220 has merged.
   Item 22 adds what HotSpot itself does: on a machine without AVX-512VL, C2
   still matches the vector compress node and lowers it to a permutation
   through a stub table (`x86.ad`, `vcompress_reg_avx`; `c2_MacroAssembler_x86
   .cpp`, `vector_compress_expand_avx2`), so the "emulation" is a permute
   sequence, not a Java loop, and the measurement decides whether it beats the
   scalar tail; and `Long.compress` becomes `PEXT` wherever `UseBMI2Instructions`
   is on, which HotSpot enables on every CPU that advertises BMI2 with no
   generation check (*not on JDK 25.0.5.1, where it is plain Java: `UPSTREAM.md` 11*), although
   Arrow's `CpuInfo::HasEfficientBmi2` trusts the instruction on Intel only. The gate has two instructions to consider, not one. ClickHouse's rule is the third data point (Item 23): its filter takes the
   compress-store path only on Ice Lake and later, where every width has the
   native instruction, and the plain copy-or-skip path everywhere else.

**Noted for later.** `PageProcessor` sizes projection batches by output bytes,
halving when a page exceeds sixteen megabytes and doubling below four, with a
retry on a too-large page; that is the batch policy variable-width outputs will
need when Item 3 produces strings. `InCodeGenerator` switches `IN` from a
`lookupswitch` to a hash set at eight values, a tipping point it measured
between five and ten for scalar code; this engine's `compileIn` sorts the
literals and compares, and the point where that chain loses to another
membership test in lanes is a measurement not yet made.


### Item 20. DuckDB's expression executor, compared

Recorded on 16 September 2026, from a survey of `src/execution/expression_executor`,
`src/execution/adaptive_filter.cpp`, `src/include/duckdb/common/vector_operations`,
`src/optimizer/rule`, `src/common/types/date.cpp` and
`extension/core_functions/scalar/date/date_part.cpp` at commit `d397c964cc`, made
at the owner's request. The record had one line on DuckDB before this, in
`m3/PLAN.md`: that its calendar decomposition is Hinnant's. DuckDB is
an interpreter over precompiled templates, not a compiler, and it uses no
explicit SIMD anywhere in its source; what it has to teach is in its optimizer
and in one policy.

**Arrived at twice.** Validity lives in 64-bit entries and a missing mask means
no nulls (`ValidityMask::CannotHaveNull` is a null pointer); every kernel loop
walks the entries and dispatches per entry - all valid, a bare loop; none
valid, skip; mixed, a per-bit check (`scalar_executor.hpp`). That is the
validity-word algebra with the dense and masked bodies chosen per sixty-four
rows rather than per batch. Comparisons are evaluated as selections into a true
and a false vector, specialised at compile time on whether nulls are possible,
which of the two sinks is wanted and which operand is constant, and a `!=` is
run as `=` with the sinks swapped (`BinarySelectAdapter`,
`ComparisonSelectComplement`). A filter's output is a slice - a dictionary over
the input, no copy (`PhysicalFilter`, `DataChunk::Slice`) - and every kernel
accepts flat, constant and dictionary input through one view
(`UnifiedVectorFormat`), which is Item 16's selection narrowing and Item 11's
several-representations stance together. `CASE` evaluates each `WHEN` only on
the rows still unresolved and each `THEN` only on the rows that matched
(`execute_case.cpp`). Its `IN` becomes a chain of `=` below six constants and a
hash join at or above (`IN_CLAUSE_REWRITE_THRESHOLD`), the scalar tipping point
Item 19 notes for Trino at eight.

**A third policy for conjunct order.** Velox (Item 18) and Trino (Item 19)
measure a metric per term. DuckDB's `AdaptiveFilter` measures nothing per term:
after a five-batch warm-up it runs twenty batches under the current order,
swaps one random adjacent pair - each pair with its own likelihood, starting at
one hundred - observes ten batches, keeps the swap if the mean time fell and
otherwise reverts it and halves that pair's likelihood, never below one. The
initial order is a static cost table (`ExpressionHeuristics`: arithmetic five,
`year` twenty, `LIKE` two hundred, an unknown function a thousand). A trial of
the whole order measures the order that actually ran, so it is not misled by
correlated terms the way a per-term metric taken under one order can be; it
pays for that with permanent exploration. And it has Trino's guard in the same
words: a term that `CanThrow()` disables permutation altogether. If selection
narrowing is ever built here, the choice between a metric and a trial is a
measurement on the surface benchmark, not an argument.

**Two things worth taking.**

1. **The monotone preimage.** `MonotonePreimageRule` (July 2026, commit
   `5e892bb9c0`) rewrites `f(col) OP c` into a range on `col` whenever `f` is a
   deterministic unary function declared monotone in its argument
   (`arg_properties.hpp`), by bisecting the column type's finite domain and
   probing `f` - no per-function inverse, and it bails if a probe errors or
   returns `NULL`. So `year(d) = 2021` becomes a `BETWEEN` on `d`: two compares
   in place of a decomposition, and a range a scan can prune on. Spark's
   optimizer has no such rule (`sql/catalyst/.../optimizer` names neither
   `Year` nor `DatePart` nor `TruncDate`), and this engine serves `year(d) =
   2021` today with the full per-lane year decomposition (`VARKA-37.md`).
   The rewrite is exact under Spark's semantics too - `year` of a non-null date
   never fails and the range compare is null-preserving in the same way - and
   the compiler can bisect `VarkaChrono` itself at compile time, for `year`,
   `date_trunc`, `unix_date` and the casts, without knowing an inverse. It is a
   candidate row: it belongs with the algebraic rewrites `PLAN_EGRAPH_PORT.md`
   plans, or as one Catalyst rule in the fork, and the surface benchmark's
   `year(d) = 2021` row is its measurement.
   Item 21 records DataFusion's form of the same rewrite, declared per function
   rather than found by bisection, and the ClickHouse origin both cite.
2. **Statistics flip the kernel, and the parts propagate.** `PropagateNumericStats`
   computes the result's bounds from the children's statistics and, when no
   overflow is possible, replaces the function's callback with the unchecked
   operator (`SetFunctionCallback(GetScalarIntegerFunction<BASEOP>)`,
   `arithmetic.cpp`); the date parts propagate too - `year` at the minimum and
   maximum date is exact (`PropagateDatePartStatistics`), and `month` is exact
   only when both endpoints fall in one year, else the fixed `[1, 12]`
   (`PropagatePartWithinParentStatistics`). Item 15 already holds this
   engine's version - the batch's own minimum and maximum as the source of a
   bound the compiler cannot prove, choosing the guard-free body - so this is
   not new; what DuckDB adds to Item 15 is the propagation rule through the
   calendar parts, which `VarkaRangeAnalysis` (VARKA-84) can apply as written,
   and the reminder that the flip is of the body, not of a check inside it.

**Noted for later.** `CASE` with an expensive arm: blending every arm across
all lanes is right while the arms are cheap, and DuckDB's narrowing to the
unresolved rows is right when an arm carries a decomposition and few rows reach
it; where the crossover is in lanes is a measurement. The per-entry dispatch
inside a batch - a bare body for an all-valid word, a skip for an all-null one
- is a finer grain than this engine's per-batch choice, one branch per
sixty-four rows; whether it pays on a mostly-null batch is likewise a
measurement, not a design. Its `year` extraction normalises into one
four-hundred-year cycle and interpolates from a cumulative-days table
(`Date::ExtractYearOffset`), a table lookup where this engine's `VarkaChrono`
is arithmetic; `calendar-algorithms.md` already settled that question for lanes.


### Item 21. DataFusion's expression layer, compared

Recorded on 16 September 2026, from a survey of `datafusion/expr-common`
(`interval_arithmetic.rs`), `datafusion/physical-expr` (`intervals/cp_solver.rs`,
`analysis.rs`, `expressions/binary.rs`, `expressions/case.rs`,
`physical_expr.rs`), `datafusion/optimizer/src/simplify_expressions` and
`datafusion/spark` at commit `606ae0f69`, made at the owner's request.
DataFusion was not in the record. It is an interpreter over Arrow arrays in
Rust, with no code generation and no explicit SIMD of its own (its kernels are
arrow-rs's), so what it has to teach is, as with DuckDB, in the analysis it
does before a kernel runs. It is also where Comet's Spark-compatible functions
now live (`datafusion/spark`), which makes it the nearest published attempt at
this engine's contract; Comet itself is not checked out and remains unread.

**Arrived at twice.** A value is an array or a scalar repeated
(`ColumnarValue`), and every kernel takes either on either side, which is the
literal slot. `AND` and `OR` short-circuit per batch on the left side's
bit-count - all false or all true returns without evaluating the right - and
when the side that cannot decide the operator is rare, no more than one fifth
of the rows, the right side is evaluated on the filtered batch and scattered
back (`check_short_circuit`, `pre_selection_scatter`, April 2025, commit
`4818966fa`): selection narrowing behind a measured threshold, Item 16 again.
`evaluate_selection` is the general form - filter the batch, evaluate, scatter,
and never evaluate a fallible expression on an empty batch - and `CASE` is
compiled into one of five shapes at construction (`EvalMethod`), one of which
evaluates a `THEN` over the whole batch only when it is a bare column, since
only that is known cheap and infallible (`is_cheap_and_infallible`). The
optimizer's `reorder_predicates` (June 2026) is Trino's and DuckDB's initial
order reduced to two classes, cheap and expensive, with `LIKE` and regular
expressions the only expensive operators; its `simplify_predicates` folds
`x > 5 AND x > 6`; its `unwrap_cast` says in its own doc that it is Spark's
`UnwrapCastInBinaryComparison`. The Spark crate picks a checked or a wrapping
kernel per call from `enable_ansi_mode` (`math/abs.rs`), and its `date_add`
wraps, as Spark's does.

**Three things worth taking.**

1. **Backward interval propagation.** `interval_arithmetic.rs` is a complete
   interval lattice over Arrow types - endpoints that overflow become unbounded,
   comparisons yield certainly-true, certainly-false or unknown, `and` and `or`
   compose those - and `cp_solver.rs` (March 2023, commit `3c1e4c0fd`) runs it
   in both directions over an expression graph: bottom-up to bound a node from
   its children, which is what `VarkaRangeAnalysis` (VARKA-84) does, and then
   top-down, from a known interval on a node to tighter intervals on its
   operands (`propagate_arithmetic`: for `x + y` in `[pL, pU]`, `x` narrows to
   `[pL, pU] - [yL, yU]`, intersected with its own `[xL, xU]`, and `y` likewise;
   `propagate_comparison` for the six operators), until a fixed point or an
   empty interval, which proves the expression unsatisfiable. This engine's
   analysis has only the first pass. The second is what lets a conjunct bound a
   sibling: under `d >= DATE'2020-01-01' AND d < DATE'2022-01-01' AND
   year(date_add(d, i)) = 2021`, the first two conjuncts, asserted true, narrow
   `d`, and the guard on the third can be decided with that narrower `d` rather
   than the column contract. It is a second traversal over the same `Range`
   lattice with the same saturating arithmetic, and `VarkaValueRange` already
   has the intersect it needs. It should be a task when a guard is found that
   only a sibling can retire.
2. **The preimage, declared.** DataFusion has the rewrite Item 20 takes from
   DuckDB, from January 2026 (commit `c2f3d6541`, `ScalarUDFImpl::preimage`,
   `udf_preimage.rs`), and it cites ClickHouse's VLDB 2024 paper as the origin -
   so the idea is in three engines, and ClickHouse's `getMonotonicityForRange`
   is the part of its evaluator the calendar read did not cover (it is covered
   in Item 23). The difference
   from DuckDB is the mechanism: a function *declares* its preimage - `date_part`
   returns `[year-01-01, (year+1)-01-01)` for `YEAR` and nothing else, `floor`
   returns `[c, c+1)` - as a half-open interval so `=` becomes `>= lo AND <
   hi` with no upper-bound adjustment, and the simplifier applies it to the six
   comparisons, to `IS [NOT] DISTINCT FROM` with the `NULL` case written out,
   and to `IN` lists of at most three literals as a disjunction of ranges
   (`THRESHOLD_INLINE_INLIST`). For this engine the two mechanisms compose:
   declare the preimage where `VarkaChrono` has a closed form (`year`,
   `date_trunc`, the month of a year), and bisect where it does not. The
   `IS NOT DISTINCT FROM` and `IN` cases are the ones a first version forgets.
3. **Selectivity from the same lattice.** `analysis.rs` runs the solver with
   the predicate asserted true over the columns' initial bounds and reads the
   selectivity off the ratio of the final to the initial interval widths
   (`cardinality_ratio`), which `FilterExec` uses for its statistics. It is
   free once the second pass exists, and it is a static estimate to check
   against, or to seed, whatever measured conjunct policy Items 18 to 20 end
   in.

**Noted for later.** The `PhysicalExpr` trait carries `evaluate_statistics` and
`propagate_statistics` over distributions - uniform, exponential, Gaussian,
Bernoulli, generic - in both directions like the intervals; more machinery than
a range guard needs, recorded so it is not rediscovered. Its `IN` builds a
static hash filter when the list is all constants and falls back to a chain of
`=` otherwise, the same two shapes as Trino's and DuckDB's with the threshold
left to the set size. The Spark crate's functions are a second reference
implementation of Spark's calendar semantics, in Rust over Arrow days, that the
differential could be run against if a case ever needs a third opinion
(`spark/src/function/datetime`: `add_months`, `date_add`, `date_diff`,
`date_trunc`, `last_day`, `next_day`, `trunc`, `weekday` and others).


### Item 22. Arrow's compute kernels, compared

Recorded on 16 September 2026, from a survey of `arrow/cpp/src/arrow/compute`
(`kernel.h`, `exec.cc`, `function.cc`, `expression.cc`,
`kernels/codegen_internal.h`, `kernels/vector_selection_filter_internal.cc`,
`kernels/scalar_if_else.cc`, `kernels/scalar_boolean.cc`,
`kernels/scalar_arithmetic.cc`, `kernels/scalar_temporal_unary.cc`),
`arrow/util/bit_block_counter.h`, `arrow/visit_data_inline.h` and
`arrow/util/cpu_info.h` at commit `b274238283`, made at the owner's request.
The earlier Arrow read was Gandiva only (`VISION.md`, section 14); this is the
library of precompiled kernels beside it, over the same buffers this engine
reads, so its choices are about the same bits.

**Arrived at twice, on the same buffers.** A kernel declares how its validity
is produced (`NullHandling`): `INTERSECTION`, the bitwise AND of the arguments'
bitmaps computed by the executor before the kernel runs, is the default and is
the validity-word algebra outside the loop; the executor's null propagator does
nothing when no argument has nulls and reuses the one bitmap without copying
when exactly one does and its offset is a multiple of eight (`exec.cc`,
"Null propagation implementation"). Kernels then run over the values through a
block visitor (`VisitBitBlocks`): an `OptionalBitBlockCounter` walks the
validity bitmap in blocks of 64 or 256 bits - or pretends every block is all
set when there is no bitmap, which is one code path for both cases - and the
visitor takes a bare loop for an all-set block, skips a none-set block and
checks bits only in a mixed one. That is DuckDB's entry dispatch (Item 20)
with a wider block and the missing-bitmap case folded in. `BinaryBitBlockCounter`
popcounts the AND, AND-NOT, OR or OR-NOT of two bitmaps a word at a time
without materialising the result, which is how the filter kernel counts "true
and not null" (`DropNullCounter`). The filter kernel itself is a block
dispatch: a filter block all set over data all valid copies the segment; all
set over some nulls copies values and validity; none set under `DROP` skips
the block "for this exceedingly common case in low-selectivity filters"; the
mixed block walks bits. `AND` and `OR` are Kleene three-valued, word by word
(`ComputeKleene`), and the file says in an assertion that the three-valued
path "is unnecessarily expensive for the non-null case", so it is taken only
when a side has nulls. Arithmetic comes in two functions, `add` and
`add_checked`, the checked one raising `Status::Invalid("overflow")` from a
per-element `AddWithOverflow`; the caller picks the function, which is this
engine's overflow mode chosen at compile time. `if_else` copies every value,
null slots included, unless the input is more than four fifths null, and only
then pays for bit-masked copying. `is_in` is a hash memo table always. Kernels
write into slices of one contiguous preallocation across execution chunks
(`can_write_into_slices`, `exec_chunksize`, default sixty-four thousand rows),
which is the batch as a cache-sized window over a larger output. Year, month
and the rest go through Hinnant's `year_month_day` per element
(`scalar_temporal_unary.cc`, `struct Year`) with a localiser for the zone; the
record already has that decomposition, and there is no calendar kernel here to
learn from.

**Where it stops.** Scalar kernels carry a `SimdLevel` so that a function may
hold several kernels of one signature and the dispatcher pick the best the CPU
supports (`function.cc`, `DispatchBest`) - and the only kernels that use it are
the aggregates (`aggregate_basic_avx2.cc`, `aggregate_basic_avx512.cc`); every
scalar kernel is plain C++ left to the compiler's auto-vectoriser over the
all-set blocks the visitor hands it. It is the fourth engine on that bet after
Gandiva, Trino and DuckDB, with the most honest structure for it: the visitor
guarantees the compiler a contiguous, branch-free loop whenever the data allow
one. `ARROW_USER_SIMD_LEVEL` caps the level from the environment, the
measurement lever the compress question (Item 19.2) needs and this engine has
as `-XX:UseAVX`.

**Two things worth taking, and a fact.**

1. **A proven comparison reuses the validity bitmap.** `SimplifyWithGuarantee`
   (`expression.cc`) simplifies a filter under a guarantee - a predicate known
   true, in Arrow's case a partition expression such as `x = 5` or `x > 3`
   (`Inequality`, `ExtractKnownFieldValues`) - and when a comparison on a
   nullable field is proved true by the guarantee it does not become the
   literal `true`: it becomes `true_unless_null(x)`, which "purely reuses the
   validity bitmap for the values buffer", because the comparison is still
   `NULL` where `x` is. This engine's range analysis (VARKA-84) proves
   comparisons true or false the same way, and Item 21's backward pass will
   prove more; when it does, the result of a proven compare is the operand's
   validity word, one load and no compare, and the proven-false case is the
   zero word. A proven `IN` is deliberately not simplified to `true` for the
   same null reason, which is the case a first version gets wrong.
2. **`PEXT` is not free everywhere.** `CpuInfo::HasEfficientBmi2` returns true
   only for Intel: "BMI2 (pext, pdep) is only efficient on Intel X86
   processors", and Arrow's AVX2 index-extraction paths (`compute/util.cc`,
   `bits_to_indexes`) fall back to scalar code elsewhere. This engine's
   compaction uses `Long.compress` on the validity bits, which HotSpot lowers
   to `PEXT` wherever BMI2 is advertised (*not on JDK 25.0.5.1: `UPSTREAM.md` 11; and since
   VARKA-870 at most once for 64 rows*); on AMD before Zen 3 that instruction
   is microcoded and slow, on Zen 3 and later it is fast, and Arrow's rule is
   older than that change. The gate Item 19.2 files should consider both
   instructions and read HotSpot's own match rules (recorded there) rather
   than a vendor name; Zen 5 is the development machine and Zen 3 the common
   runner, so neither pays today, and the measurement is for the machines the
   public post will be read on.

**Noted for later.** `FilterOptions::NullSelectionBehavior` names the choice a
filter makes for a `NULL` predicate - `DROP` or `EMIT_NULL` - as an option;
SQL is `DROP` and this engine has only that, rightly. The all-scalar shortcut
in `ExecuteScalarExpression` evaluates a batch of length one when every input
is a literal, which is constant folding at run time for a plan the optimizer
did not fold. `BitBlockCounter::NextFourWords` reads five words to produce a
256-bit block when the bitmap is unaligned, which is the same slack-past-the-end
requirement this engine's compaction places on its destination.


### Item 23. ClickHouse's evaluator, the part the calendar read left

Recorded on 16 September 2026, from a survey of `src/Functions/IFunction.h` and
`IFunction.cpp`, `src/Functions/FunctionsLogical.h`, `src/Columns/MaskOperations
.cpp`, `src/Columns/ColumnVector.cpp`, `src/Common/PODArray.h`,
`src/Interpreters/ExpressionActions.cpp`, `src/Interpreters/ExpressionJIT.cpp`,
`src/Interpreters/JIT`, `src/Analyzer/Passes/OptimizeDateOrDateTimeConverter
WithPreimagePass.*`, `src/Storages/MergeTree/KeyCondition.cpp` and
`src/Core/Settings.cpp` at commit `ab12a1449`, made at the owner's request.
Item 10 read ClickHouse's calendar - the date lookup table, `toYear`, "the
rest of ClickHouse's date code, read so it need not be read again" - and
nothing else of it is in the record; this item is the evaluator, and the
calendar is not reopened.

**Arrived at twice.** A function declares its contract as flags on `IFunction`
- `useDefaultImplementationForNulls`, `ForConstants`, `ForLowCardinalityColumns`,
`ForSparseColumns`, `isSuitableForConstantFolding`, `isDeterministic` - and a
generic layer honours them before `executeImpl` runs: nullable arguments are
replaced by their nested columns, the kernel runs over every row "with garbage
input for the null rows", and the result is wrapped with the OR of the
arguments' null maps (`IFunction.cpp`, `defaultImplementationForNulls`); a
single low-cardinality argument with constant companions runs the kernel over
the dictionary and keeps the indexes (`IFunction.cpp`, "single-dictionary fast
path"). That is Gandiva's classification, Velox's and Trino's dictionary rule
and this engine's validity algebra, stated once as function metadata. Nulls
are a byte per row (`ColumnNullable`, a `ColumnUInt8` null map), not a bitmap.
Every column is a `PaddedPODArray` with sixty-four bytes of slack after the
data and sixty-three before (`PODArray_fwd.h`, `Defines.h`), so a kernel may
read or write a whole register at the last element without a tail, and the
default block size is sixty-five thousand four hundred and nine rows so that a
block plus its padding is exactly sixty-four kibibytes. The filter over a
numeric column turns sixty-four mask bytes into one word with four
`movemask`s, copies the sixty-four values when the word is all ones, skips
them when it is zero, and otherwise compress-stores by the word
(`ColumnVector.cpp`, `doFilterAligned`); the compress path is compiled as a
separate target variant and taken at run time only where `isArchSupported(
x86_64_icelake)`, so every width has the native instruction and no width
falls to emulation. Three-valued `AND` and `OR` are computed on a two-bit
code chosen so that `False < Null < True` and the operators become `min` and
`max` (`FunctionsLogical.h`, `namespace Ternary`), one vectorisable op each
after an encode of three. Arithmetic wraps; overflow checks exist for
decimals only (`FunctionBinaryArithmetic.h`, `check_overflow`), so nothing
about `ANSI` transfers. The preimage API is here in full - `getPreimage`
returning a left-closed right-open interval, the analyzer pass that turns
`toYear(c) = 2023` into a range on `c` behind `optimize_time_filter_with_preimage`,
and `getMonotonicityForRange` chains that let the primary-key index answer a
predicate on a function of the key (`KeyCondition`,
`applyMonotonicFunctionsChainToRange`) - which is the origin DataFusion cites
(Item 21) and DuckDB reinvents by bisection (Item 20). An `if` chain is
folded to one `multiIf` (`IfChainToMultiIfPass`).

**Two things worth taking, and one to measure.**

1. **Lazy arguments gated per function.** `and`, `or`, `if` and `multiIf`
   declare themselves short-circuit (`isShortCircuit`), and their arguments
   arrive as unevaluated `ColumnFunction`s that are run only over the rows the
   operator has not decided: the argument's inputs are filtered by the mask,
   the function runs on the survivors, and the result is expanded back with
   defaults in the unselected rows (`MaskOperations.cpp`, `maskedExecute`);
   an all-zero mask evaluates nothing, an all-one mask evaluates without the
   filter. The policy that makes this pay is per function: an argument is
   evaluated lazily only if its function says it is suitable
   (`isSuitableForShortCircuitArgumentsExecution`), which the comment defines
   as "can throw an exception or it's computationally heavy" - integer
   division and modulo say yes, plain arithmetic says no, and
   `short_circuit_function_evaluation = force_enable` overrides for every
   function. This is the answer to the question Items 20 and 21 left open,
   when a `CASE` arm or an `AND` operand should be narrowed rather than
   blended: not by selectivity, which is not known at compile time, but by
   the arm's own cost and fallibility, which are. This engine knows both at
   emission - a chrono decomposition in an arm is heavy, an armed guard is the
   analogue of "can throw" - so the rule can be applied per node with no
   measurement of the data, and the surface benchmark's `CASE` rows are its
   measurement. It is a candidate row.
2. **Filter the nulls out before an expensive function.** When the fraction of
   rows with a null in any argument reaches
   `short_circuit_function_evaluation_for_nulls_threshold`, the default
   implementation filters every argument down to the non-null rows, runs the
   kernel on those, and expands the result (`IFunction.cpp`, "If short circuit
   is enabled"); the threshold defaults to one, so out of the box only the
   all-null batch is skipped, which this engine also does. The knob is the
   point: the same per-node cost that decides item 1 decides whether a
   mostly-null batch is worth compacting before a heavy kernel rather than
   running it masked over every lane, and this engine's compaction (`SelectionVectorOps`)
   is the filter step already written.
3. **The ternary code, to measure.** `min` and `max` on a two-bit code is the
   cheapest three-valued `AND` and `OR` on record, and this engine computes
   them on separate value and validity words with several ops each. Encoding
   costs three ops and decoding two, so a chain of several logical operators
   would have to be long before the code wins, and the words are already what
   the guards and the compaction consume. Recorded as a shape for the IR
   fuzzer's op-count oracle to price, not as a task.

**Where it stops, and this engine goes on.** ClickHouse is the one engine in
this survey that does both things: it interprets over padded columns, and an
LLVM JIT (`ExpressionJIT.cpp`, `CompileDAG`) fuses a chain of compilable
functions - arithmetic, comparison, conversion, logic, `isNull`, `isNotNull`,
`assumeNotNull`, `toNullable`, fourteen files declare `isCompilableImpl` -
into one loop per DAG fragment, with nullable values carried inside the
compiled code as value-and-flag pairs, and lazily evaluated arguments excluded
from compilation. Two policies differ from this engine's. The JIT compiles an
expression only after it has been seen three times (`min_count_to_compile_expression`),
caching by hash; this engine compiles on first sight and lets the JVM's tiers
defer the expensive optimisation, which is the right split for bytecode. And
the compiled loop is scalar IR left to LLVM to vectorise, the same bet as
Gandiva's with the same compiler; the emitter that writes lanes is still the
step not taken.

*3 November 2026, from `m8/READING_ISPC.md` 2 (a):* a second mechanism beside item 1's compaction.
ISPC emits a costly varying `if` arm once, under `any(mask)` (`emitMaskMixed`), and blends; its
`cif` emits arms up to three times, which Varka's byte budgets would refuse. In Varka that is a
per-lane-group skip of a heavy `IF` or `CASE` arm (a calendar decomposition, `AddMonths`, a bounded
division, milestone 8's exact math or decimal pair): THEN under `kT.anyTrue()`, ELSE under
`(~kT & live) != 0` in the masked body, since ELSE takes the unknown lanes, the blend kept. Only the
nodes the arm alone uses are skipped. It pays on clustered data, such as a sorted batch under
`d < cutoff`, and on random data it is a loss, an unpredictable branch per group. So it is gated
on a coherence census first: per `IfElse`, the share of lane groups all on, all off and mixed, on
the surface benchmark's `CASE` rows and a sorted variant. ISPC's paper puts the stake at 0.85x
geometric mean with coherent branches off (aobench 0.33x).


### Item 24. Comet, the accelerator built for the same contract

Recorded on 16 September 2026, from a survey of `datafusion-comet` at commit
`8c229a703`: `spark/src/main/scala/org/apache/comet` (`serde`, `rules`,
`codegen`, `CometConf`, `ExtendedExplainInfo`, `SparkErrorConverter`),
`native/spark-expr`, the contributor guide (`sql_error_propagation.md`,
`adding_a_new_expression.md`, `optimizing_expressions.md`, `expression-audits`)
and the test base, made at the owner's request. Comet was not in the record.
It is the one system in this survey with this engine's exact contract - a
plug-in that takes Spark's physical plan, runs what it can in another engine,
falls back for the rest, and must answer what Spark answers under `ANSI` - so
the comparison is of contracts and process more than of kernels, and its
kernels are DataFusion's (Item 21), read there.

**Arrived at twice.** Every expression has a serde object that says at
planning time whether it is `Compatible`, `Incompatible` with notes, or
`Unsupported` with a reason (`SupportLevel`), and the reasons are tagged on
the plan node and printed by `EXPLAIN` as `[COMET: ...]` (`ExtendedExplainInfo`,
`withFallbackReason`), which is this engine's decline reason in verbose
`EXPLAIN` (`docs/sql-varka.md`). The support table and the compatibility guide
are generated from those objects (`GenerateDocs`), as `coverage.json` is from
the compiler, and a rule that all data-producing children must be native
before an operator converts keeps islands whole. `EvalMode` is `Legacy`,
`Ansi`, `Try` (`native/spark-expr/src/lib.rs`), this engine's overflow modes.
Its recent kernel tuning is the arithmetic this engine started with:
`dayofweek` computed from the epoch day in one modulo instead of a calendar
date per row (`day_of_week.rs`, recorded in the audit as about nine times
faster), `hour`, `minute` and `second` by Euclidean division on the stored
microseconds; `date_trunc` still builds a `chrono` date per row
(`kernels/temporal.rs`). Its optimisation guide says what this repository's
skills say: measure first, keep the output bit-identical, prove the win with a
benchmark over the shapes where the change could backfire, and do not submit
without one.

**Where Comet paid for what this engine declined to buy.** Under `ANSI`, Comet
raises Spark's errors natively: each expression's query context - the start
and stop character offsets and the SQL text - is serialised into the plan,
interned into a pool, registered in a native map by expression id, attached
to the error the kernel raises, carried back as JSON and converted by a
per-Spark-version shim into the typed Spark exception with its
`SQLQueryContext` (`sql_error_propagation.md`, `QueryContextInterner`,
`SparkErrorConverter`, `ShimSparkErrorConverter`). It is a pipeline of its own,
and the compatibility guide still lists residual divergences - a byte or short
overflow raising `ARITHMETIC_OVERFLOW` where Spark raises
`BINARY_ARITHMETIC_OVERFLOW`, a long overflow reported as "integer overflow",
Rust type names in `abs` messages - and the contributor guide forbids wiring
any expression that exposes `failOnError`, `evalMode`, `nullOnOverflow` or
`ansiEnabled` through the generic scalar path, failing closed instead. This is
the evidence for the choice Item 18 recorded: declining the batch under `FAIL`
and letting the row engine raise costs nothing to keep exact, and the
alternative is a subsystem with a published list of the ways it is not.

**Three things worth taking.**

1. **The per-expression switch, and the honest tier.** Every Comet expression
   can be disabled alone (`spark.comet.expression.<Class>.enabled=false`) and
   an expression with known differences runs only if the user opts in for
   that expression (`.allowIncompatible=true`); there is no global opt-in
   (`CometConf.isExprEnabled`, `getExprAllowIncompatConfigKey`,
   `expressions.md`). This engine has one switch. A per-expression kill switch
   is the escape hatch a user needs when one kernel is wrong in production and
   the rest are not, and it is cheap: the compiler already declines by node,
   and a declined node with a reason is what the switch produces. The
   incompatible tier is not needed while every fused arm is exact, and should
   stay unneeded; the switch is a candidate row.
2. **The batch kernel from Spark's own codegen.** `CometBatchKernelCodegen`
   compiles a bound Catalyst expression plus an Arrow schema into one
   Janino-compiled method per expression and schema that reads the Arrow
   columns through `InternalRow` views, runs Spark's generated code for the
   expression, and writes one Arrow output vector - with a `NullIntolerant`
   short circuit and a common-subexpression variant - and Comet routes an
   expression through it by default whenever its native path is inexact,
   because "a byte-exact match to Spark matters more than the native speedup"
   (`compatibility/index.md`). It is Item 16's per-node fallback, built and
   shipped: an unsupported or inexact node evaluated by the row engine over
   the batch, its result handed to the columnar neighbours as a derived
   column, at the cost of one crossing per batch. Here the crossing has no
   JNI in it, which makes the case stronger, and the design question Item 16
   left - how the fused kernel takes a derived input - has Comet's answer:
   as one more Arrow vector in the batch.
3. **Tests that assert the reason.** The test base has, beside the answer
   check, `checkSparkAnswerAndOperator` (every operator replaced except a
   named list), `checkSparkAnswerAndFallbackReason` (the answer matches *and*
   the plan carries this fallback text), and `checkSparkAnswerMaybeThrows`
   (both engines throw, or both agree) (`CometTestBase`). This engine's
   compiler suite asserts decline reasons and its differential asserts fusion;
   the "maybe throws" form was the one it lacked and the one `ANSI` rows need:
   under `FAIL` the assertion is that Varka and the row engine either both
   raise the same error or both agree, which is stronger than "declined".
   VARKA-317 (16 October 2026) found the check already private to
   `VarkaCoverageDifferentialSuite`, made it the shared
   `checkSparkAnswerMaybeThrows` and `checkSparkRaisesTheSame` in
   `VarkaMaybeThrows.scala`, moved the paired intercepts of two more suites
   onto it, and proved it with planted mismatches (`m7/VARKA-317.md` 9).

**Noted for later.** Comet reverts a whole stage to Spark rows when it counts
more than a configured number of columnar-to-row transitions in it
(`transitionRevert.enabled`, `maxTransitions`), which is the plan-shape cost
this engine's fused filter-to-row node already avoids for one node and does
not yet count across a stage. Its native columnar-to-row converter writes
`UnsafeRow`s into one reused buffer that the rows point into, and it keeps an
isolated conversion benchmark with the scan excluded (`CometC2RIsolatedBench`);
this engine measures the row consumer inside the throughput benchmark, and an
isolated number belongs with whatever task next touches `VarkaColumnarToRowExec`.
Its expression audits (`expression-audits/*.md`) keep, per expression, dated
notes across Spark versions, a "tuned on" line with the PR and the speedup, and
a native-candidate assessment, updated by an agent skill; this repository keeps
the same facts per task in the plans, and the per-expression index is the view
a newcomer asks for first. Its fuzz data generator has switches for nulls,
`NaN`, negative zero, infinities, a base date and custom strings
(`DataGenOptions`); the date and string switches are the ones the IR fuzzer's
fixtures could take. And it runs Spark's own SQL test suites with Comet
enabled by patching the test base (`spark-sql-tests.md`); this engine is a
fork and can flip its default in one job, which is the widest differential
available and not yet in the record as a row.


### Item 25. Fifteen papers, read against the engine

Recorded on 16 September 2026. The owner downloaded fifteen papers on SIMD
query execution to `/home/max/Documents/SIMD`; they were transcribed
mechanically the same day (the method of `sql/varka/papers/README.md`) and read
against Items 1 to 24, `VISION.md` section 14, the design doc and the skills.
Four whose printed terms permit a copy - Lang 2020, Ngom 2021, Benson 2023,
Schmidt 2025 - are in `sql/varka/papers`; the other eleven are ACM copyright,
Creative Commons BY-NC-ND or arXiv postings, so this item is their record. Page
numbers below are the PDFs' pages. Where the papers disagree with each other,
the disagreement is written down rather than resolved, because it is a
measurement.

**What the papers confirm.** The three structural choices this engine made
without them are the ones they defend by measurement. Lang (VLDB Journal 2020,
section 6) finds that materialising a filter's survivors at an operator
boundary is the best form on out-of-order cores and that leaving lanes
protected inside a pipeline ("partial consume") loses by up to half; that is
`VarkaFilterExec`'s compaction into a dense batch, and partial consume is
excluded from the option space. Kersten et al. (PVLDB 2018, pp. 4-5) find that
fused loops win compute-bound work because intermediates stay in registers -
Typer ran Q1 in 68 instructions per tuple against Tectorwise's 162 - which is
the register-resident argument of `VISION.md` section 14 with a number, and
they report that fusing adjacent vectorised primitives into one JIT-compiled
loop "has not (yet) been integrated into any system" (p. 11), which locates
this engine. Benson, Ebeling and Rabl (ADMS 2023) reach in C++ the conclusion
this engine reached for the JVM: one portable vector layer, explicit emission
rather than the auto-vectoriser (good in two of eight cases), and one
platform-specific island where no portable form reaches the instruction -
compress-store, for them as for Item 19.

**A. Selection, divergence and narrowing** (Lang 2018 and 2020; Ngom et al.,
DaMoN 2021; Raducanu, Boncz and Zukowski, SIGMOD 2013; Polychroniou and Ross,
DaMoN 2019). Lang's cost model gives Item 16 a rule in place of "build both":
with one vector to refill, the best threshold is all lanes, so a heavy remainder
should never run with idle lanes, and the optimum falls to about five of eight
when five vectors must be refilled (pp. 10, 15); the no-op case costs a
popcount and a branch, under six percent (p. 17); static register allocation
charges for refill buffers even when unused (p. 16), which is the dead-local
effect in `vector-api-and-width.md` and the reason any in-kernel buffer must be
measured at 128 bits too. Ngom's model - tuples processed times per-tuple
iteration cost plus operation cost - puts the Full-versus-Selective crossover
above about fifteen straight-line operations (pp. 4-5); this engine's calendar
arms are about thirty; strings and integer division should run over the
compacted batch, never under a mask (pp. 3-4); and bitmap-to-selection
conversion costs a fraction of a percent (pp. 5-6), the number behind keeping
the bitmap canonical. Raducanu's Table 9 (p. 10) is the loss case the task must
register: forced full computation cost 43 percent overall and 13x on single
instances, and it paid from 30 percent selectivity on 32-bit lanes and never on
64-bit ones (p. 6), so no int32 threshold carries to milestone 5's long lanes.
Raducanu's chooser itself - explore and exploit phases on a recent-window mean,
parameters 1024, 8 and 2 (pp. 7-9) - is a fourth candidate policy beside Items
18 to 20, with two JVM caveats it never faced: an unexercised body never
reaches C2, and JIT bimodality makes a body's cost non-stationary within a run.
Polychroniou 2019 (p. 2) adds the cheapest variant, skipping a whole lane group
when the running conjunction word is zero for it, with no data movement; the
ByteSlice early-stop argument (below) says such a skip pays only where the
branch is almost always taken and narrowing should be batch-granular. The two
readings disagree on granularity, and Item 16's task settles it on a
low-selectivity ladder with a heavy remainder. Kersten's Q6 cascade (pp. 6-7)
rules out one form outright: a selection vector that turns contiguous loads
into gathers collapses the SIMD gain to scalar parity below fifty percent
selectivity, so narrowing is in-register compress or lane-group skip, never a
selection vector feeding gathers.

**B. Compilation, vectorisation and the earlier Spark attempts** (Kersten 2018;
Shen, Xiong and Jiang, ICPP 2021; Behm et al., SIGMOD 2022). Kersten's limit is
as useful as his support: vectorised interpretation wins hash-probe work
because simple loops keep more loads in flight, gather buys 1.1x, and the gain
vanishes once the table leaves cache (pp. 5, 7), so Item 4 should keep probes
as simple loops behind a batch boundary and not fuse them into the kernel.
Vector size between one and four thousand rows was best, under 64 and over 64K
hurt (pp. 5-6), which frames Item 14's sweep. He warns that IPC misleads (Q1:
40 percent higher IPC and 74 percent slower, p. 5), so comparisons rest on
stall cycles and op counts, and that branch-free all-lanes selection lost 20
percent at 20 threads from bandwidth (p. 8, footnote 8), the many-task rung
below. Shen's VEE is the third JVM attempt, missing from section 14 until this
item: a whole-engine fork of Spark 2.4 in Java relying on the JIT, no Vector
API, no fused loop, with vectorised shuffle, sort and aggregation; its own
decomposition shows plain X100-style vectorisation on Spark slower than
whole-stage codegen on 21 of 22 TPC-H queries, and the whole gain coming from
shuffle and cache-aware operators (p. 10). That is the published reason the
write-up leads with kernel-against-boundary attribution. Shen's batch length
is derived from the working set a step touches against the last-level cache
(p. 6), with an in-cache optimum near one megabyte of touched vectors (p. 8):
for a fused kernel the touched set is known at emission, so Item 14's batch
length can be per shape. Photon is Item 24's contract in native code: column
batches with a position list of active rows, kernels templated on
has-nulls times all-rows-active (Listing 2, p. 7), per-batch adaptivity on
nulls, active rows and ASCII-ness (p. 7), a rule that never starts an island
mid-plan because each costs a pivot (p. 8), a buffer pool sized by the fixed
number of allocations per batch (pp. 6-7), and a testing regime that runs one
expected table through every specialisation and hooks Spark's own expression
unit tests through the function registry (p. 9). Its reasons for leaving the
JVM and codegen (pp. 2, 4-5) each have a named answer here; the 64 KB epilogue
(VARKA-87) is the one cliff the write-up should own, and the two parity hazards
it names, native casts and time zone database versions, do not exist in the
same JVM.

**C. SIMD scans and layouts** (Willhalm et al., VLDB 2009; Feng, Lo, Kao and Xu,
SIGMOD 2015; Polychroniou, Raghavan and Ross, SIGMOD 2015). SIMD-Scan's rule,
shift the constant rather than the data (p. 7), transfers to literal slots and
to Item 11's frame-of-reference form: compare rebased narrow lanes against the
rebased literal and fold an out-of-range literal to a constant mask. ByteSlice
gives the early-stop probability, one minus two to the minus t, to the power of
lanes over eight (Eq. 2, p. 6): at register width the branch is taken almost
always, at a 64-row word about three quarters of the time, at a batch never -
which is why VARKA-24's per-group branch was declined and why any word-level
skip must be justified as a predictable branch on the running conjunction mask,
not on validity; its column-first pipelining beat predicate-first (p. 10), and
its census that ninety percent of TPC-H columns encode under 24 bits (p. 13)
supports the sixteen-lane form, with byte-slicing itself at most a filter-side
cache layout, since reconstruction costs a load per slice. Polychroniou 2015
supplies two designs: a vertical `IN` probe - a collision-free table built from
the compile-time literals, then hash, one index-map gather over a heap array,
one compare (p. 5) - as the second arm Item 19 leaves unmeasured, lifting the
sixteen-literal cap; and the vectorised Bloom filter probe (pp. 6, 10), which
matters because Spark's optimizer injects `BloomFilterMightContain` on the
probe side of most joins, it is a filter expression inside this engine's
contract, it needs only milestone 5's long lanes and a lane hash, and it is
absent from the record. His Haswell result that every vector selection variant
saturates bandwidth and branchless scalar catches up at ten percent
selectivity (p. 9) is the reading rule for filter benchmarks: once a selection
is at bandwidth, further kernel work is invisible, and Items 13 and 14 gate
every filter number.

**D. Hardware and intrinsics** (Benson 2023; Boether, Benson, Klimovic and Rabl,
PVLDB 2023; Schmidt et al., CIDR 2025; Boivin and Legaux, arXiv 2026). Benson
measured the compress gate's two instructions: native compress-store is worth
several times the best shuffle path on Ice Lake and scales 3.4x from 128 to 512
bits where table-lookup variants scale 2x (pp. 8, 10), PEXT loses to shuffles
even on Intel (p. 7), and Velox's PDEP unpacker ran at a tenth of scalar speed
on AMD Rome (p. 9); Items 19 and 22 cite it. His Ice Lake finding that the
core retires two 256-bit operations per 512-bit one (p. 7) is prior art for
`VARKA-62.md` section 11, and his long-multiply emulation losing on
AVX2-only parts (p. 5) is a row milestone 5 must add under `-XX:UseAVX=2`
before any Zen 3 runner number. He and Boether both found mask-to-bitmask the
worst code generation on NEON, with different best answers per shape (Benson
p. 6; Boether pp. 5-7, 12); this engine's validity words lean on that
conversion, so it is the first Graviton measurement. Boether's bucket-based
comparison - 16 to 64 one-byte fingerprints compared per operation, taken from
the bits the index does not use, tested for any match before extracting one
(pp. 4-8) - is the other candidate for hash-based `IN`, lane-friendly and
needing no gather; the test-before-extract rule applies to the compare chain
today. Schmidt shows a 48-core socket's DRAM saturating at about twelve scalar
threads with SIMD only lowering that count (p. 2): this engine's headline
numbers are one partition on one core, and the write-up must say per shape
whether a win is compute-bound; a partitions ladder on the Zen 5, committed,
makes that a measurement. Boivin's one useful citation is the AVX-512 frequency
licence effect (p. 3), unmeasured here and to be named in the hardware
section; his data-dependent-branch results (p. 10) are the compiler-specific
case for explicit vector code that this engine settles by measurement.

**Applicable now, as rows or amendments.**

1. Item 16 gets Lang's threshold rule, Ngom's crossover, Raducanu's loss case,
   Kersten's exclusion of gather-fed selection vectors, and the granularity
   disagreement as the thing to measure.
2. Milestone 5 re-measures selectivity policy and long multiply at 64-bit lanes
   (Raducanu p. 6; Benson p. 5) before inheriting any int32 number.
3. Item 14 sweeps batch size from one to sixteen thousand rows and derives a
   per-shape length from the touched set (Kersten pp. 5-6; Shen pp. 6, 8) and
   an output-pool size from the plan (Photon pp. 6-7).
4. The public write-up states the concurrency regime from a committed
   partitions ladder (Schmidt p. 2; Kersten p. 8) and names the frequency
   licence as unmeasured (Boivin p. 3).
5. Items 19 and 22 cite Benson's measurements for the compress gate.
6. Benchmarks gain a log-scale low-selectivity ladder with a heavy projection
   stacked on the filter, stall-cycle counters beside throughput, and a rule to
   read Intel-runner bimodality against code alignment first (Lang p. 9; Kersten
   p. 5; Benson pp. 8-9).
7. Testing gains Photon's two forms: every coverage row through both bodies
   and a lane tail with poisoned null lanes, and a hook so Spark's own
   `checkEvaluation` rows also run through a fused plan when the compiler admits
   them (p. 9).
8. The planner gains a "would add a pivot" decline reason and a per-node split
   of kernel time from conversion time (Photon p. 8; Item 24).
9. Two code rules: transform a literal once rather than per lane (Willhalm
   p. 7); test the mask before extracting a match in the `IN` chain (Boether
   p. 6).

**Applicable later.** The vertical probe and the fingerprint bucket as the two
arms against the sorted `IN` chain; `BloomFilterMightContain` as a filter
kernel on long lanes (Item 27 carries the exact recipe Spark's filter
imposes, and corrects "needs only long lanes and a lane hash"); probes kept out
of fused kernels and lane-replicated
accumulators for Item 4 (Item 26 adds that the index-map scatter those accumulators need is
lowered only under AVX-512 and is a Java loop on AVX2 machines); ASCII-ness as
a batch fact (Photon: 3x on `upper`,
p. 10) and the missing cross-lane byte shuffle on AVX2 (Benson p. 7) for Item
3; the sixteen-lane frame-of-reference form with rebased literals for Item 11;
mask-to-bitmask before any NEON number; micro-adaptivity as a fourth policy.

**For `VISION.md` section 14**, done in this item's commit: VEE as the third
attempt with its 21-of-22 result, and a paragraph on what the literature says
about where the fused-loop argument holds and where it stops.


### Item 26. HotSpot, read as a system

Recorded on 16 September 2026, from the JDK 25 sources at
`/home/max/proj/openjdk-build/jdk25`: `src/hotspot/cpu/x86/x86.ad` (the
instruction selectors and `Matcher::match_rule_supported_vector`),
`cpu/x86/matcher_x86.hpp`, `cpu/x86/c2_MacroAssembler_x86.cpp`,
`cpu/x86/vm_version_x86.cpp`, `cpu/aarch64/aarch64_vector.ad` and
`c2_MacroAssembler_aarch64.cpp`, `share/opto/vectorIntrinsics.cpp`,
`share/opto/loopTransform.cpp`, `share/opto/mempointer.hpp`,
`share/classfile/modules.cpp`, and `src/jdk.incubator.vector`'s `IntVector.java`.
The skills (`the-jit.md`, `vector-api-and-width.md`) established most of what
follows by measurement; this item is the mechanism, read from the source, and
the few places where the source says something the measurements did not reach.
Everything below is a statement about which selector matches, not about speed;
speed stays a measurement.

**Three outcomes, not two.** A Vector API call ends in one of three places. If
`match_rule_supported_vector` accepts the node for the CPU's features, an
instruction selector matches it, and the selector is either a single
instruction or a hand-written sequence in the macro assembler. If it does not,
the intrinsic is refused at `LibraryCallKit` and the call runs the Java
fallback in the API's own code (`IntVector.java`, `compressTemplate` and its
kin pass a lambda that loops over lanes), which is correct, slow and silent.
The only place the refusal is visible is `-XX:+UnlockDiagnosticVMOptions
-XX:+PrintIntrinsics`, which prints lines beginning `  ** not supported:`
(`vectorIntrinsics.cpp`, `log_if_needed`), and nothing at run time counts
them. Intrinsics exist at all only because `modules.cpp` sets
`EnableVectorSupport`, and with it the two reboxing flags, when
`jdk.incubator.vector` is defined to the boot loader at startup, and logs
`EnableVectorSupport=true` under `-Xlog:compilation`; a JVM that reaches the
module any other way runs every call as the Java fallback with no error.

**Which selector, per operation, on x86** (feature names are the source's).

* `compress`, `expand`: `vcompress_expand_reg_evex` under AVX-512VL or at 512
  bits; otherwise `vcompress_reg_avx`, a permutation through a stub table, and
  for mask compress (`CompressM`) AVX-512 plus BMI2 only (Items 19 and 22).
* `VectorMask.toLong`: with mask registers `kmov`, one instruction; on AVX2 one
  `vmovmskps` or `vmovmskpd` for int and long lanes (`vector_mask_operation`),
  with a `pext` only for the sub-word lane types. Cheap everywhere on x86.
* `VectorMask.fromLong`: `kmovq` with mask registers; on AVX2
  `vector_long_to_maskvec`, which begins with `pdepq` and continues with moves
  and a sign-extending widen, about eight instructions. So the skill's lesson
  that a guard costs its `fromLong` has its mechanism, and the AMD-before-Zen-3
  `PDEP` caution of Item 22 applies to `fromLong` as well as to
  `Long.compress`.
* Gather, `fromArray` with an index map: `vpgatherdd` and `vpgatherdq` on AVX2
  up to 256 bits for int and long; the masked form needs AVX-512VL or a 512-bit
  vector, otherwise Java; sub-word gathers are scalar loops emitted by C2. There
  is no gather from a `MemorySegment` in the API at all.
* Scatter, `intoArray` with an index map: `match_rule_supported` refuses it
  below `UseAVX=3`, so on AVX2 it is a Java loop. This corrects Item 25's note
  that lane-replicated accumulators are "expressible today": they are, on
  AVX-512 machines only.
* Long multiply: `evpmullq` needs AVX-512DQ (plus VL below 512 bits); otherwise
  `vmulL_reg`, a sequence of `vpmulld`, `vpmuludq`, shifts and `vpaddq`, and
  `matcher_x86.hpp` charges it six nodes against the unroll limit. Long
  minimum and maximum below 512 bits without AVX-512 are a compare and a blend;
  long absolute value (`AbsVL`) is refused below `UseAVX=3` and is Java on AVX2.
  Long reductions need AVX-512DQ for the single-instruction form, and long
  min and max reductions are refused without AVX-512VL, BW and DQ. Milestone 5's
  64-bit lanes meet all of these on the Zen 3 runners.
* Masked loads and stores: `vpmaskmovd` and `vpmaskmovq` from AVX1 for int and
  long lanes; the sub-word forms need AVX-512BW and are Java below it, which
  Item 3's byte kernels will meet on AVX2 machines.
* `rearrange`: `vpermd` for int lanes on AVX (256 bits needs AVX2); for long
  lanes below eight without AVX-512VL an emulation; for byte lanes at 256 bits
  a multi-instruction sequence with two temporaries unless AVX-512VBMI, which
  is Benson's "no cross-lane byte shuffle on AVX2" (Item 25) read from the
  selector.
* Lane popcount: one instruction only with AVX-512 VPOPCNTDQ (BITALG for
  sub-word); otherwise a table sequence charged forty to fifty nodes.
  Counting leading or trailing zeros needs AVX-512CD for one instruction.
  Rotates are one instruction under AVX-512 and shift-shift-or otherwise, in
  C2, not Java.
* `anyTrue`, `allTrue`: `vptest` from SSE4.1, `ktest` with mask registers, one
  instruction.
* The default width: `MaxVectorSize` is set to the highest the CPU supports, 64
  when `UseAVX` is 3, with one exception written into the source: "Don't use
  AVX-512 on older Skylakes unless explicitly requested" - on Skylake server
  parts below stepping 5, that is before Cascade Lake, HotSpot itself defaults
  `UseAVX` to 2 (`vm_version_x86.cpp`). That is the JVM's own answer to the
  frequency licence Item 25 names, and the hardware section can cite it.

**On AArch64.** `aarch64_vector.ad` refuses under NEON alone every one of
`LoadVectorMasked`, `StoreVectorMasked`, `VectorMaskGen`, `CompressV`,
`CompressM`, gather and scatter: on a NEON-only part such as Graviton2 all of
them are Java loops. Gather needs SVE and is refused for sub-word types; expand
needs SVE2. `toLong` on NEON is `fmov` plus a three-`orr` byte-mask compress
for up to eight lanes and twice that plus an `orr` for sixteen, about eight
instructions, and on SVE a path that wants the bit-permute extension.
`fromLong` needs `svebitperm`, which is SVE2, and is refused otherwise: on an
SVE1 part such as Graviton3 the validity word's `fromLong` per lane group would
be a Java loop. This is the concrete form of Item 25's "mask-to-bitmask is the
first NEON measurement": the selectors say which conversions are not lowered at
all, before anything is timed.

**Unrolling, from the source.** `policy_unroll` sums a body size in which most
vector nodes count one and a few count more (`vector_op_pre_select_sz_estimate`:
long multiply six without AVX-512DQ, gathers of sub-word types fifty, lane
popcount forty or fifty without the instruction, float-to-int casts thirty),
and refuses to unroll when that exceeds `LoopUnrollLimit`, sixty on x86, with a
four-times allowance only for sub-word loops. A fused calendar body is far past
sixty, which is the mechanism behind the skill's measured "entered zero times".
`LoopMaxUnroll` is sixteen and profile trip counts cap it further.

**SuperWord and native memory.** JDK 25's `MemPointer` parses native addresses,
including a `MemorySegment` over native memory (`mempointer.hpp`, example 6),
and `vectorization.cpp` adds a speculative alignment check for a native base
or gives up. So the auto-vectoriser is not blind to off-heap loops in
principle; the skill's measurement that a trivial `MemorySegment` loop gained
almost nothing and the calendar loop was never entered stands, and its cause is
body size and profitability, not the address kind.

**Worth taking, as rows or amendments.**

1. A no-fallback proof in CI: run the kernel suites once under
   `-XX:+UnlockDiagnosticVMOptions -XX:+PrintIntrinsics` and fail on any
   `** not supported` or `** Rejected` line whose method is a Varka class. It is
   the JVM's own statement that every emitted operation was lowered, the kind of
   evidence the project prefers, and it is the only way a silent Java fallback
   on a new runner or a new lane type shows itself before a benchmark does. A
   startup line under `-Xlog:compilation` confirming `EnableVectorSupport=true`
   belongs beside the datapath probe for the same reason.
2. Milestone 5's 64-bit plan lists the operations above that are sequences or
   Java on AVX2 - long multiply, absolute value, min and max reductions, masked
   sub-word access - and measures each on the Zen 3 runner before any long-lane
   number is published; Item 25's `-XX:UseAVX=2` row covers the multiply, and
   the others are the same run.
3. Item 19's gate reads two more selectors: `fromLong` on AVX2 is `PDEP`, and
   scatter and long absolute value are AVX-512 only. The gate is a table of
   operations against features, which the match rules already are; the
   engine's version of that table is what the emitter should consult when it
   chooses a body.
4. The ARM plan, when there is one, starts from the refused list: on NEON alone
   there is no masked access, no compress and no gather, and on SVE1 no
   `fromLong`; the design of the validity word on those parts is different, not
   slower.


### Item 27. Twelve more papers, the ones Item 25 asked for

Recorded on 16 September 2026. After Item 25 the owner downloaded the papers it
had named as unread, to `/home/max/Downloads/Worth_Papers`; they were
transcribed by the same method and read against the record in the same way.
None of the twelve prints a Creative Commons Attribution licence - VOILA and
the 2017 Gubner paper are BY-NC-ND, the rest carry ACM or IEEE notices or none
- so none is copied into `sql/varka/papers`, and this item is their record.
Page numbers are the PDFs'. Where a reader's claim was about this repository,
it was checked against the source before it was written here.

**A. Plans for conjunctions, and the staging point** (Ross, PODS 2002; Menon,
Mowry and Pavlo, PVLDB 2017). Ross is the theory behind the four engine
policies of Items 17 to 20 and 23. His cost model has three loop bodies -
branching `&&`, one-branch `&`, and a branch-free form that writes every row's
index and advances the output by the conjunction's value - each best in a
selectivity band and about twice worse than optimal outside it (pp. 3-4); the
normal form is a chain of branch-free `&`-blocks separated by `&&` points, the
cost of splitting `E & F` into `E && F` is paid back only when
`(1 - p_E) * cost(F)` exceeds the misprediction term, and the terms inside a
block order by `(p - 1) / cost` (pp. 5-7). Read in lanes, this engine's fused
conjunction is the branch-free plan, the only orderable thing is the position
of group-granular skip points, `cost` is the emitter's op count and `p` a
per-batch popcount; a skip point in front of a cheap remainder never pays, one
in front of a thirty-op calendar arm pays only when the group mask is almost
always zero, which is Lang's and Ngom's answer in Item 25 derived a third way.
His Appendix C is the warning aimed at this engine's kernels: on a superscalar
core every `&&` point serialises the blocks around it, so plans should have few
points and wide blocks, and the measurement needs stall cycles beside time
(p. 12). His precondition that reordered terms must never error (p. 2) is
Trino's rule (Item 19). Menon's relaxed operator fusion puts a stage boundary
on every SIMD operator's output so it delivers a full vector of valid ids, and
at the input of any operator doing random access into a structure larger than
cache, so it can prefetch in groups (pp. 4-6); his microbenchmark shows a
vertical SIMD probe losing to a scalar probe with prefetching even when the
table is cache-resident (p. 4), and stage vector sizes from 64 to 256 thousand
rows made no difference on seven of eight queries while the prefetch group
size did (pp. 9-10). For Item 4 the staging point is the dense batch this
engine already produces plus a companion column of lane-computed hashes, and
the probe is a scalar loop over it; the caveat is that JDK 25 has no software
prefetch, so the substitute is independent iterations that keep loads in
flight, to be confirmed from the disassembly.

**B. The design space, and compact types** (Gubner and Boncz, PVLDB 2021 and
ADMS 2017). VOILA generates the space between vectorised interpretation and
data-centric compilation from four components - computation (scalar, vector
primitives, or an eight-lane AVX-512 target), control (goto or state
machines), prefetch, and a buffer that physically removes filtered tuples - and
measures ten thousand flavours of one query ranging over ninety times (Table
6, p. 8). In that vocabulary this engine is a Spark data-centric row pipeline
with a fragment of the AVX-512 flavour spliced in for Project and Filter: goto
control, no prefetch, buffered at the filter and at the row boundary, with the
Arrow decode as the input buffer and `VarkaColumnarToRowExec` as the output
buffer. FUJI measured that computation flavour as the middle point on both its
queries, and its Table 6 says each flavour transition costs a buffer - which is
Items 13 and 14 with a published mechanism, and the argument for widening the
columnar span before tuning kernels. Its Q6 result is Item 16's missing loss
case: computing every predicate over all rows and building one selection from
the conjunction ran 2.2 times slower than a selection per predicate on a
selective filter (Table 7, p. 10). The 2017 paper's lever is compact types:
Q1's arithmetic fits bytes, shorts and ints, turning 320 bits of SIMD work into
128 (p. 3), and compact types pay only in vectorised flavours, which is Item
11's narrow-lane form as the paper's central result; its overflow rule -
prevent rather than detect, or OR the lanes' overflow flags and raise once per
morsel (p. 4) - is a data-driven alternative to this engine's range-derived
guards that milestone 5's long multiply should measure against
`inputBounds`; its identity hash for few-group aggregation, seven instructions
per sixty-four ids (p. 4), and its finding that fusing in-register aggregation
primitives "can even be detrimental" (p. 7) both go to Item 4.

**C. Tiers** (Kohn, Leis and Neumann, ICDE 2018; Kersten, Leis and Neumann,
VLDB Journal 2021). Kohn's adaptive execution maps onto the JVM exactly and
unflatteringly: his bytecode interpreter is HotSpot's interpreter, unoptimised
LLVM is C1, optimised LLVM is C2, his per-morsel function-pointer swap is
on-stack replacement, and his 0.7 ms code generation is this engine's 99
microseconds; his remaining-time arithmetic, run interpreted while the compile
would not finish sooner (Fig. 7, p. 5), is a cheap decline rule for tiny tasks
whose row count is known, and his per-morsel rate tracking is the measurement
this engine lacks - batches executed before a kernel's tier-4 compile landed,
recordable through the telemetry attribute and JFR. Kersten's Flying Start
makes the cheap tier only 1.2 times off optimal (Table 3, p. 18) so that "the
performance cliff becomes a small performance step"; the JVM inverts that
premise, since C1 with boxed vectors is about a hundred times off, so no
switching policy closes the gap and time-to-C2 per shape is the only lever,
which is why `the-jit.md`'s small-methods rule is this engine's Flying Start
and a per-shape time-to-tier-4 ladder belongs beside the cold-start benchmark.
Both papers confirm Item 23's compile-on-first-sight: Kohn says caching cannot
hide the first query's cost, and on the JVM running the kernel is the warm-up.

**D. Layouts, block statistics, and the Bloom filter** (Lang et al., SIGMOD
2016; Raman et al., PVLDB 2013; Polychroniou and Ross, DaMoN 2014). Data
Blocks keeps compression byte-addressable, evaluates predicates on the codes
after converting the constant once per block, and narrows scans with two
indexes: per-attribute minimum and maximum, and positional small materialized
aggregates, a 256-entry table keyed by the leading byte of the value minus the
block minimum that maps to a row range (pp. 3-5). Its numbers say byte-aligned
codes beat bit-packing on predicates and unpacking by large factors except when
everything qualifies (p. 12), which is the case for Item 11's narrow
frame-of-reference form over SIMD-BP128 in Item 7, and that predicates on
64-bit codes gained at most 1.5x (p. 9), a milestone 5 warning. For this
engine: Item 15's batch bounds should be computed at cache-write time as a
minimum and maximum per column per batch, so the guard decision is a compare
of the batch interval against the guard interval rather than a pass over the
data; and the positional table is a new batch-granular narrowing form for Item
16, turning an equality or range filter into a row range the lane loop runs
over, at cache-write cost and with no new Vector API. BLU's frequency
partitioning gives common values short codes and orders each partition so range
predicates work on codes (pp. 2-3); its rule of a cheap redundant minimum and
maximum check ahead of a long `IN` list (p. 4) is a one-rule change to
`compileIn` that composes with batch bounds to skip the chain for a whole
batch, and its evaluate-once-over-the-dictionary is Items 16, 18 and 19. The
Bloom paper's lane algorithm probes one hash per lane per iteration, gathers
32-bit words, permutes finished lanes to the tail and refills with a masked
load (pp. 2-4), 1.4 to 3.3 times scalar with the filter in cache (p. 5). The
correction to Item 25 is that the kernel cannot choose the hash: Spark's
`BloomFilterImpl` (`common/sketch`) fixes h1 as Murmur3 of the long, h2 as
Murmur3 seeded by h1, k from the bit and item counts, and the index as the
absolute value of `h1 + i * h2` modulo the bit size, with a 64-bit variant in
`BloomFilterImplV2` that multiplies h1 by `Integer.MAX_VALUE`; the word is the
index divided by sixty-four in an on-heap `long[]`. So the kernel needs Murmur3
in int lanes, a modulo by a per-filter runtime constant (a multiply-and-shift
pair in a literal slot for the int form; the 64-bit form needs a high multiply
the Vector API lacks and may have to decline), a gather from `long[]` by an int
index map whose intrinsification is a `PrintIntrinsics` check, and the
int-to-long lane mismatch of Item 1. With k fixed by the build side, the first
arm to measure is k unrolled gathers per lane group with a running conjunction
word and Item 25's lane-group skip, against the paper's permute-and-refill.

**E. Benchmark credibility, and the frequency licence** (Raasveldt, Holanda,
Gubner and Muehleisen, DBTest 2018; Gottschlag and Bellosa, 2019; Gottschlag,
Brantsch and Bellosa, 2020). Against Raasveldt's pitfalls the record covers
reproducibility, hot against cold, hot against warm, overly specific tuning
and disclosure; three are open. The engine-off control does not isolate what
the README says: `dev/varka_bench_surface.sh` sets both
`spark.sql.codegen.varka.enabled` and the Arrow cache serializer from the one
`varka` token, while the README says the third and fourth arms "differ only by
that flag" - the engine needs the Arrow cache to run at all, so the missing
arm is engine off with the Arrow cache on, which attributes the cache format's
share of the published ratio. Cache build time is measured by nothing and
should be named as excluded. And the driver never compares the arms' answers,
which is Item 18's checksum row. Gottschlag gives the licence mechanism the
record lacked: three per-core frequency levels on Intel server parts since
Skylake-SP, the middle one entered by heavy 256-bit or light 512-bit
instructions, the lowest by heavy 512-bit ones, where heavy means floating
point and integer multiply; the core drops throughput at once, the voltage
settles in up to half a millisecond, and the level is held for about two
milliseconds after the last qualifying instruction (2020, pp. 3, 6); a Xeon Gold
6130 ran 2.8, 2.4 and 1.9 GHz at the three levels, and scalar neighbours
slowed by a tenth with under one percent of time in AVX-512 code (2020, p. 3).
Neither paper measures AMD or anything after Skylake-SP, so the census
machines are outside their evidence. For this engine the shape is the bad one:
kernel calls of microseconds against a two-millisecond hold mean a Skylake
core never returns to the top level, and the calendar kernels are
multiply-heavy while the datapath probe uses only adds. Three effect-based
probes fit the existing survey job and need no root: a heavy multiply variant
of the datapath probe beside the light one; a tail probe timing the scalar
canary in short windows after a 512-bit burst; and a sibling probe with a
scalar control pinned to the other hyperthread. The Zen 5 is the negative
control, and Item 26 adds that HotSpot itself defaults to AVX2 on the Skylake
steppings these papers measured.

**Worth taking, as rows or amendments.**

1. Item 16 takes Ross's plan structure and VOILA's Q6 loss case; Item 15 takes
   batch bounds at cache-write time in Data Blocks' form; the positional table
   is a candidate narrowing form.
2. The surface benchmark gains a fifth arm, engine off with the Arrow cache on,
   and the README's "differ only by that flag" is corrected; cache build time
   is named as excluded.
3. The datapath probe gains a heavy multiply reading and the two licence
   probes, so the hardware section states a measurement rather than a name.
4. Milestone 5 measures the OR-the-flags overflow form against range-derived
   guards on long multiply, and reads Data Blocks' 64-bit result as the
   expectation to beat.
5. `compileIn` gains BLU's cheap bounds check ahead of the chain; the Bloom
   item carries Spark's recipe and its first arm.
6. A per-shape time-to-tier-4 ladder and a batches-below-C2 counter join the
   cold-start benchmark; Kohn's remaining-time rule is a decline rule for tiny
   tasks.


### Item 28. Gluten, the other Spark accelerator

Recorded on 16 September 2026, from a survey of `gluten-core`,
`gluten-substrait`, `backends-velox`, `gluten-ui`, `gluten-ut` and
`docs/developers` at commit `90186c196`, made at the owner's request. Gluten
was not in the record. Its kernels are Velox's (Item 18) or ClickHouse's (Item
23), read there; what it owns is the Spark side, and the comparison is with
Item 24's Comet: the same contract, a different set of answers to the planning
questions.

**Arrived at twice.** Fallback reasons are tags on plan nodes (`FallbackTags`),
collected by a reporter rule that logs each one, can fail the query on any
fallback under a test switch (`spark.gluten.sql.columnar.failOnFallback`), and
posts one event per query to a Gluten tab in the SQL UI carrying the counts of
native and fallen-back nodes and the node-to-reason map
(`GlutenFallbackReporter`, `GlutenSQLAppStatusListener`); a `Dataset` helper
returns the same summary programmatically (`GlutenImplicits.fallbackSummary`).
A per-expression blacklist (`spark.gluten.expression.blacklist`) is Item 24's
kill switch, and the support-progress tables are generated. Under `ANSI` the
default is the whole plan falling back - "Gluten currently doesn't support
ANSI mode", with an issue tracking it (`FallbackOnANSIMode`,
`velox-backend-limitations.md`) - the strongest form of Item 18's choice, made
by declining everything rather than the batch. Spark's own test suites run
against the engine as an in-repo module with a per-test exclusion list: for
Spark 3.4 on Velox, 285 suites enabled and 414 tests excluded, many of them
timestamp and cast cases (`gluten-ut`, `VeloxTestSettings`); that is the
widest differential Items 24 and 25 named, built as a module with its
exclusions written down, and the shape VARKA-81's plan should compare itself
with. The default batch is 4096 rows (`spark.gluten.sql.columnar.maxBatchSize`),
one more data point for Item 14.

**Three things worth taking.**

1. **A fallback policy that counts transitions, with a threshold and a
   comparison.** `ExpandFallbackPolicy` walks a stage (under adaptive
   execution) or the whole query, counts every columnar-to-row transition and
   every vanilla leaf as a unit of cost, optionally ignores row-to-columnar,
   and if the count reaches a threshold (`wholeStage.fallback.threshold`,
   `query.fallback.threshold`, both off by default) reverts the stage or query
   to rows - but only after costing the reverted plan too, because a reverted
   stage may still need a transition to adapt to the previous columnar stage,
   and it keeps the native plan when the vanilla one would not have fewer
   transitions (`preferColumnar`). Item 24 noted Comet's stage revert; this is
   the version with the accounting written out, and its two subtleties - the
   cost of the plan you fall back to, and table caches counting as a hidden
   transition - are the ones a Varka pivot budget would otherwise rediscover.
   With it comes a second rule worth quoting for VISION: a project or filter
   whose nested expression count reaches fifty falls back to Spark
   "considering Spark codegen can bring better performance for such case"
   (`fallback.expressions.threshold`), an accelerator's own statement that a
   vectorised interpreter loses to whole-stage codegen on deep expression
   trees, which is exactly the regime a fused emitted loop is built for.
2. **The partial project.** `ColumnarPartialProjectExec` splits a project the
   backend cannot take whole into a native project plus a JVM island: only the
   input columns the unsupported expressions read are converted to rows, Spark's
   `UnsafeProjection` evaluates those expressions, the result columns are
   converted back and composed into the batch (`VeloxColumnarBatches.compose`),
   and the native project consumes them as ordinary columns. Its admission
   rules are the design constraints Item 16's per-node fallback needs written
   down: only user-defined or blacklisted expressions qualify, the number of
   columns converted to rows must be smaller than the project's own width, and
   the complex-expression threshold still applies (`doValidateInternal`). It is
   Comet's codegen dispatch (Item 24) at the operator level rather than the
   expression level, and the two together settle how a fused kernel takes a
   derived input.
3. **Transitions as a shortest path over conventions.** Every operator declares
   the batch convention it consumes and produces - vanilla, Velox, Arrow Java,
   Arrow native - and `TransitionGraph` runs Floyd-Warshall over the registered
   conversions with a cost model to insert the cheapest chain
   (`transition/TransitionGraph.scala`, `Convention.BatchType`). The costers are
   deliberately rough: a columnar-to-row or row-to-columnar transition ten, a
   columnar-to-columnar conversion five, a native operator ten, a vanilla
   project a hundred, any other vanilla operator a thousand, a row-to-columnar
   over complex types infinite, and a project of only cheap expressions costed
   like a native one "to reduce unnecessary c2r and r2c" (`LegacyCoster`,
   `RoughCoster`). Item 11 plans several physical representations per type;
   when a second Arrow form exists, the conversions between forms and the row
   boundary become exactly this graph, and the rough costs are a starting
   table until Items 13 and 14 supply measured ones.

**Noted for later.** The reporter copies each fallback reason onto the node's
logical link, because under adaptive execution the next stage's physical plan
is a new instance that does not carry the tag; this engine's decline reasons
in verbose `EXPLAIN` should be checked for the same loss under adaptive
execution. `FallbackMultiCodegens` leaves a chain of several wide joins to
Spark's whole-stage codegen on purpose, a second admission in the same
direction as the fifty-expression threshold. The metrics framework maps native
operator statistics onto Spark's metrics by treefying both plans in one order
(`MetricsFramework.md`); an in-JVM engine has no such boundary to cross.


### Item 29. StarRocks, an interpreter that grew an expression JIT

Recorded on 16 September 2026, from a survey of `be/src/exprs/jit`,
`be/src/exprs` (arithmetic, predicates, `case`, `time_functions`),
`be/src/base/simd/filter.cpp`, `be/src/column`, `be/src/storage_primitive`
(`column_predicate.h`, `column_in_predicate.cpp`), `be/src/types`
(`date_value.h`, `time_types`), the low-cardinality rules under
`fe/fe-core/.../optimizer/rule/tree/lowcardinality`, and the session-variable
documentation, at commit `a5dc21cf97d`, made at the owner's request. StarRocks
was not in the record. It is a ClickHouse-descended vectorised C++ engine that
added an LLVM expression JIT in its third major version, so it is the newest
instance of the path ClickHouse took (Item 23), and its admission policy for
what to compile is the thing to read.

**Arrived at twice.** Nulls are a byte per row with a `has_null` flag
(`NullableColumn`); chunks are 4096 rows (`vector_chunk_size`); a kernel sees
its arguments after a generic layer unfolds constants and wraps or unwraps
nullability (`JITExpr::evaluate_checked`); filters are selector bytes; storage
predicates evaluate into a byte selection with `evaluate_and` and
`evaluate_or`, or over a `uint16_t` index list in `evaluate_branchless`, so
both of Ngom's representations coexist at the storage layer
(`column_predicate.h`), beside zone maps, bitmap indexes and Bloom filters.
Dates decompose through a lookup table of year, month, day and week per day
for two hundred years from the Unix epoch, with arithmetic beyond it
(`to_date_with_cache`, `CACHE_JULIAN_DAYS`), which is Item 10's ClickHouse
table again; the calendar functions run per row over it, and there is no
calendar kernel to learn from. Dictionary predicates are rewritten onto codes
at the segment level with an always-true, always-false, changed or unchanged
verdict (`ColumnPredicateRewriter`), and the planner rewrites whole plans over
low-cardinality string columns onto their global dictionary codes bottom-up,
inserting a decode only where strings are needed and evaluating string
expressions once over the dictionary (`AddDecodeNodeForDictStringRule`,
`DecodeRewriter`, `DecodeCollector`), which is Items 16, 18 and 19 lifted from
the batch to the plan, with a benefit estimate per column. The JIT's LLVM
pipeline is O3 with the loop and SLP vectorisers added explicitly
(`jit_engine.cpp`), and its generated code is a per-row loop over values and
null-flag bytes: the fifth engine in this catalogue to leave lanes to the
auto-vectoriser.

**Three things worth taking.**

1. **Admission by benefit vote.** `jit_level` is a bit mask over expression
   classes - arithmetic, cast, case, comparison, logical, division, modulo -
   and its default, one, means adaptive (`expr_jit_types.h`,
   `System_variable.md`). Under adaptive admission every node of a compilable
   subtree returns a score and a count (`compute_jit_score`): most nodes vote
   one, literals vote nothing, a logical `AND` or `OR` counts itself but adds
   no benefit, and a `CASE` counts each `WHEN` and `THEN` branch as valid only
   if that branch's own ratio exceeds three tenths (`case_expr_tpl.hpp`); the
   subtree is compiled only if its score exceeds eighty-eight hundredths of its
   node count and it has more than two nodes (`expr_jit_rewriter.cpp`,
   `kExprJitScoreRatio`). It is an admission model by composition - compile
   when enough of the tree gains - where this engine admits a whole shape or
   declines it. The place it applies here is the boundary: a project entry
   whose only fused work is one cheap node may not repay the row conversion
   Items 13 and 14 measured, and a benefit score over the entry's nodes
   against a threshold is the cheap form of the "would add a pivot" rule
   Items 24 and 25 ask for, with the score weights coming from the emitter's
   op counts rather than a vote of one.
2. **A sparse guard on 64-bit compress, from a down-clocking machine.**
   `filter.cpp` compacts by scanning thirty-two selector bytes per step: an
   all-dropped step is skipped, an all-kept step is one `memmove`, and only a
   mixed step does work; for 4-byte lanes the mixed step is `vpcompressd`, but
   for 8-byte lanes the code says that `vpcompressq` "is a fixed four-group
   cost per batch and, on down-clocking Intel parts, loses to a plain scalar
   copy once only a few lanes survive", so below six set bits in thirty-two it
   copies the survivors one by one (`kCompressMinBits`), while the 4-byte path
   "always takes the vectorised path". Each width is a separate function with
   a target attribute, dispatched at run time - Item 26's gate as function
   multiversioning - and the AVX2 form for every width is the scan without any
   permute table. For milestone 5 this is the row to add before the 64-bit
   compaction is written: `SelectionVectorOps` is 32-bit today, and the 64-bit
   form needs the popcount guard measured on the Intel runners, where Item 27's
   licence effect and this comment point the same way.
3. **`IN` as a bitset over the literal span.** For integer types the storage
   layer has `BitsetInPredicate`: a dense bitset over the literals' minimum to
   maximum, tested with a range check, and a `contains_range` against a
   segment's zone map that prunes the segment when no literal falls inside it
   (`column_in_predicate.cpp`). Item 19 left the crossover from the sorted
   compare chain unmeasured and Item 25 named a gather probe and fingerprint
   buckets as its arms; this is a third arm for the case that matters most for
   dates, literals within a short span: subtract the minimum, range-check, and
   test one bit, which for a span of at most sixty-four values is a shift of a
   single constant word in lanes with no gather at all, and for longer spans a
   word gather from a small table. Its `contains_range` is also the batch
   bounds check of Item 27 for `IN`, stated for a bitset.

**Where it stops.** Semantics are MySQL's; there is no `ANSI` mode and nothing
about it transfers. The JIT covers arithmetic, casts, `CASE`, comparisons and
logic, not the calendar. Its one runtime contract check is worth a sentence:
when a child declared non-nullable produces nulls, the JIT path fails the
query with a message naming the switch to turn it off ("set jit_level = 0 to
disable jit and retry", `jit_expr.cpp`), and a compile failure falls back to
the interpreter with a warning. This engine declines the batch instead, and
the message that names the switch is the form Item 24's per-expression kill
switch should take when a kernel is disabled by hand.


### Item 30. The JDK's own Vector API microbenchmarks

Recorded on 16 September 2026, from `test/micro/org/openjdk/bench/jdk/incubator/vector`
in the JDK 25 tree at `/home/max/proj/openjdk-build/jdk25` (a single-commit
snapshot, so no file histories), with the correctness tests under
`test/jdk/jdk/incubator/vector` and `doc/testing.md` for how they run. Item 26
read the match rules for which operation is lowered to what; these are the
cases the people who write the intrinsics keep to measure them, and they are
the reference beside which this engine's own costs can be told apart from the
platform's. The snapshot holds thirty hand-written benchmark classes and no
generated per-species ones, and eighty-nine correctness test files. Two facts
about using them first: they need a JMH bundle the tree does not carry
(`configure --with-jmh`, `make/devkit/createJMHBundle.sh`), and they are GPL
with the Classpath exception, so they are run from the JDK tree and never
copied into this repository; a case worth keeping here is rewritten from its
call shape, not its source.

**The cases that are this engine's operations, by name.**

* `ColumnFilterBenchmark`: a column filter by `compare`, `compress` and
  `trueCount` into an output array, int and long lanes, one to four thousand
  rows - `SelectionVectorOps` in twelve lines - and its fork pins
  `-XX:UseAVX=2`. The JDK measures its own compress at the AVX2 lowering
  (Item 26's permutation stub), which is the number Item 19's gate needs and
  has an upstream case for.
* `MaskFromLongBenchmark` per species and `MaskQueryOperationsBenchmark`
  (`trueCount`, `firstTrue`, `lastTrue`, `toLong`), `StoreMaskTrueCount`: the
  guard's `fromLong` and the validity word's `toLong`, the conversions whose
  AVX2 and NEON lowerings Item 26 read.
* `MaskCastOperationsBenchmark`: a mask cast from int lanes to long lanes and
  back, the int-to-long lane mismatch Item 1 and the Bloom recipe of Item 27
  both meet.
* `MaskedLogicOpts`: fully masked lanewise operations against partially
  masked ones, which is predicated execution under AVX-512 against a blend
  everywhere else, the masked body's cost in one case.
* `GatherOperationsBenchmark`, masked and unmasked per width;
  `LoadMaskedIOOBEBenchmark`, `StoreMaskedIOOBEBenchmark`,
  `StoreMaskedBenchmark`: masked loads and stores that run past an array's
  end, the tail problem the emitter solves with slack.
* `MemorySegmentVectorAccess`: vector loads from native against heap segments,
  and five degrees of profile pollution when one call site sees several
  segment kinds; `TestLoadStoreBytes` and `TestLoadStoreShorts`: the same
  loads from a native segment under an automatic arena against a confined
  one. This engine reads Arrow buffers through native segments; how they are
  wrapped, and whether any shared helper takes both heap and native segments
  at one site, is a measurement these two cases make cheap.
* `VectorMultiplyOptBenchmark`: six patterns of a long-lane multiply whose
  operands are masked or shifted to thirty-two bits. The benchmark exists
  because C2 recognises them: `MulVLNode::has_uint_inputs` accepts an operand
  that is an `AND` with a constant at most `0xFFFFFFFF` or an unsigned right
  shift by at least thirty-two, and `has_int_inputs` accepts a widening cast
  from int lanes or a signed shift by at least thirty-two, and lowers the
  product to one `vpmuludq` or `vpmuldq` instead of the five-instruction
  emulation of Item 26 (`vectornode.cpp`, `x86.ad` `vmuludq_reg`,
  `vmuldq_reg`). That is the rule for milestone 5's `TIME` kernels: a product
  of an int part widened to long lanes and a constant that fits thirty-two
  bits is one instruction on every runner, if the emitter keeps the widening
  cast or the mask adjacent to the multiply; `VectorXXH3HashingBenchmark`
  uses the same split into low and high halves for its lane hash.
* `VectorCommutativeOperSharingBenchmark`: `a op b` and `b op a` for `ADD`,
  `MUL`, `AND` and `OR`, kept as a benchmark because C2 shares them; the
  emitter's common-subexpression pass need not canonicalise operand order for
  those four, and the benchmark is the check that it still holds.
* `VectorZeroExtend` (`convertShape` from int to long, zero-extended) and
  `IndexInRangeBenchmark` (`indexInRange` tail masks), `SelectFromBenchmark`
  (`selectFrom` against `rearrange` over two sources, a lookup of up to twice
  the lane count of entries, which is the small-table form of Item 29's bitset
  `IN` and of a dictionary of a few entries), `RearrangeBytesBenchmark` (byte
  shuffles at each width, Item 3), `SpiltReplicate` (broadcasts hoisted out
  of loops, the skill's own lesson), `VectorExtractBenchmark` (lane extraction
  and `laneIsSet` by constant and variable index, the cost of any scalar tail
  that reads lanes one at a time).

**Worth taking.**

1. **A reference table beside Item 26.** Run the cases above, at the widths
   the emitter uses and under `-XX:UseAVX=2`, on the Zen 5 and through the
   survey job on the runners, and keep the numbers as a results file. Where a
   Varka kernel's cost exceeds the sum of its operations' reference costs, the
   difference is the engine's; where it does not, the cost is the platform's
   and no emitter change will move it. This is the file the skills cite today
   from memory of individual measurements.
2. **The thirty-two-bit multiply rule for long lanes.** An emitter rule, not
   a measurement: when a long-lane multiply has an operand that is a widened
   int or a constant under thirty-two bits, emit the cast or the mask so C2's
   pattern matches, and assert `vpmuludq` or `vpmuldq` in the disassembly test.
   It removes the five-instruction emulation from every `TIME` kernel that
   scales a part, on the AVX2 runners too.
3. **Two segment measurements**, from the two segment cases: the arena kind
   under which Arrow buffers are wrapped, and whether any helper's call site
   sees both heap and native segments, which the pollution cases price at up
   to five kinds.

**Noted for later.** The correctness tests under `test/jdk/jdk/incubator/vector`
are generated per species and cover `compress`, `expand`, the masked loads and
stores and the conversions with the JDK's own oracle; when a Vector API
operation behaves unexpectedly on a runner, they are the first thing to run
there, before any Varka suite.

### Item 31. The timestamp types on the long lane

*25 November 2026: the zoned `TIMESTAMP` is milestone 9's, as rows 656 and 657 of its task plan
(`m9/PLAN.md` 2.2 and 2.3), and the nanosecond types, "not this item" below, are its rows 660 to
662 (`m9/PLAN.md` 2.5).*

*Moved out of milestone 5 on 17 September 2026, on the owner's decision while
reading `VARKA-29.md`: "I didn't plan to support TIMESTAMP_NTZ during this
milestone." Milestone 5's row 29 had carried both timestamp types since a 15
September widening that was the assistant's, not the owner's.*

`TimestampType` and `TimestampNTZType` are `PhysicalLongType` - micros since the
epoch in the same eight-byte lane as `bigint`, `TIME` and day-time intervals -
so once VARKA-29 lands, admitting either is one arm in the compiler's
`laneOf`, one vector class in `isArrowBacked` (`TimeStampMicroTZVector`,
`TimeStampMicroVector`) and one destination in `allocateVector`. The plumbing
is not the argument. The semantics are, and the review of VARKA-29's first plan
found them, read in `datetimeExpressions.scala` and `DateTimeUtils.scala` on 17
September 2026:

* **On a zoned `TIMESTAMP`, only comparisons are zone-independent.**
  `SubtractTimestamps` evaluates `ChronoUnit.MICROS.between(localStart,
  localEnd)` on the two instants' local date-times in the session zone
  (`DateTimeUtils.subtractTimestamps`), and `TimestampAddInterval` evaluates
  `.atZone(zoneId).plusDays(days).plus(micros)` (`timestampAddDayTime`) -
  calendar days in that zone. Across a DST transition neither equals the instant
  arithmetic a long kernel would do, so a kernel that computed them would be
  wrong by an hour on the rows that cross it and right on every other row. Any
  future admission of `TIMESTAMP` beyond comparisons needs a test whose rows
  straddle both transitions of a year under a DST zone, because on any other
  rows a wrongly admitted kernel agrees with Spark.
* **The `TIMESTAMP_NTZ` family is evaluated in UTC** (`zoneIdForType`), so its
  differences and interval additions are plain long arithmetic; and both go
  through `LocalDateTime.until` and `instantToMicros`, whose exact arithmetic
  raises on overflow whatever the ANSI setting, so the checked mode is the only
  correct lowering and there is no mode to choose.
* **Decomposition** - `year(ts)` and the calendar fields through
  `floorDiv(micros, 86 400 000 000)` into the int32 civil-from-days prefix - is
  the argument `m5/PLAN.md` section 8 already kept from 15 September:
  the first kernel where a long lane feeds the calendar machinery, over a value
  range that forces the full-range exact division rather than `TIME`'s bounded
  one.
* **Not this item:** the nanosecond timestamps `TimestampNTZNanosType` and
  `TimestampLTZNanosType`, whose physical type is a sixteen-byte
  `TimestampNanosVal` stored by `ArrowWriter` as a `StructVector`. They are not
  one lane of anything and would be their own item.

Re-enters with: `TIMESTAMP_NTZ` comparisons, differences and interval addition
first, since their semantics are settled; zoned `TIMESTAMP` comparisons beside
them; zoned arithmetic only with the DST-straddling test above.

### Item 32. The bitwise and shift operators

*Opened 18 September 2026, from a coverage audit of what Varka does not
vectorize and why. The audit's other findings all named a blocker - an output
representation, a mixed width, an admission rule. These have none.*

`&`, `|`, `^`, `~`, `bit_count` and `bit_get` are the whole of
`bitwiseExpressions.scala`, and `shiftleft`, `shiftright` and
`shiftrightunsigned` sit apart from them in `mathExpressions.scala` - a division
of the source that cost this item a first draft, which scoped the audit to the
one file and missed the three. Varka admits none of the nine. They are unusual in
this catalogue for having no reason not to: the operands and the result are the
same integral lane the engine already owns, the Vector API declares every
operator natively - `AND`, `OR` and `XOR` as `Associative`, `NOT` and
`BIT_COUNT` as `Unary` - and **the emitter already emits `AND`, `XOR` and `LSHR`
today**, inside the calendar lowerings, through the same `lanewise` descriptors
an expression arm would use. The kernel side is largely built; what is missing is
IR nodes and compiler arms.

They also arrive at both widths at once, which is new. `BitwiseNot` is
`child.dataType` and the three binary ones inherit their operands', so an
`int` and a `bigint` column take the same arm at the lane each already has - the
first family since the long lane landed where covering `int` covers `bigint` for
free.

**Three groups, not six, and the split is the usual one.**

* **`&`, `|`, `^`, `~` and the three shifts - nothing in the way.** Same lane in
  and out - `BitShiftOperation` declares `dataType = left.dataType`, so a shift
  follows its operand's width exactly as the binary bitwise ops follow theirs -
  one lanewise op each, null-intolerant like every other binary node. This is the
  cheapest coverage in the audit.

  The shifts have one wrinkle the others do not: the emitter's `emitShift` takes
  a **constant** shift amount, which is all the calendar lowerings ever needed. A
  literal shift is therefore free, and a shift by a *column* needs the
  vector-operand form of `lanewise`, which the Vector API has and the emitter has
  never emitted. Worth splitting on that line rather than treating the three as
  one shape.
* **`bit_count` - clean at int32, mixed width at int64.** It returns
  `IntegerType` whatever it is given, so `bit_count(i)` is same-lane and
  `bit_count(l)` is int64 in, int32 out - the narrowing shape item 28's task
  owns in milestone 5, and the same shape as the `TIME` field extracts. The int32
  form need not wait for it.
* **`bit_get` - blocked on a representation.** It returns `ByteType`, and Varka
  has neither a byte lane nor an Arrow vector for one. This is the same blocker
  as `extract(MONTH FROM ym)`, which milestone 5 records as matched only to
  decline; the two should be lifted together, by whatever admits a narrow
  integral output, and neither is worth lifting alone.

**Two more the audit turned up beside them**, both marginal and recorded so the
next reader need not re-derive them: `floor(i)` and `ceil(i)` over an integral
return `LongType`, so they are the *widening* identity - correct, vectorizable
once item 28's conversion exists, and worth almost nothing; and `factorial(i)` is
a twenty-one entry lookup, which `selectFrom` serves natively. Neither earns work
of its own; both are free riders on machinery built for something else.

**Why it is worth a row at all**, given none of these is a headline function: the
audit that found them was looking for mechanism failures and found that Varka's
gaps are otherwise all representations, widths and admission rules. A family with
no blocker at all is the cheapest breadth available, and `bit_count` over a
`bigint` doubles as a second caller for the narrowing that the `TIME` extracts
would otherwise be the only user of - which is worth having before that lowering
is designed around one caller.

### Item 33. The integral division shapes nothing rows

*Opened 18 September 2026, from the same coverage audit as item 32, after the
owner asked what else it had found without a row.*

Three arithmetic shapes over the integral lanes are vectorizable and belong to no
task. They are separated from item 32 because each has a reason to be thought
about, where the bitwise family had none.

**`pmod`.** Milestone 5's VARKA-95 owns `i % 20` - "an int remainder at all" - and
names only `%`. `pmod` is the same family with a different sign rule: Java's `%`
takes the dividend's sign, `pmod` the divisor's, which is one masked add over the
remainder. Whoever builds `%` should build it, and the two should not be
discovered separately a second time.

*Corrected on 9 October 2026 (item 89, `m7/READING_POLARS.md` 7): `pmod` takes the divisor's sign
only for a positive divisor. Spark computes `r = a % n`, adds `n` when `r` is negative and takes the
remainder again (`MathUtils.scala:105-113`), so `pmod(7, -3)` is 1 where a floor-mod gives -2; the
masked add is right for `n > 0` and the negative divisor needs its own case.*

**`div` (`IntegralDivide`).** Int32 in, **int64 out**, so it is a *widening*
kernel - the mirror of the `TIME` field extracts, which narrow. Milestone 5's
section 2.39 covers `div` over `bigint` and says it takes 2.19's rule, exact
under a proven bound and declined otherwise; what nothing covers is the int32
form, whose output is wider than its input and which therefore waits on
milestone 5's VARKA-28 rather than on a bound. It is worth having as a second
caller for that widening, the way item 32's `bit_count(l)` is a second caller for
the narrowing.

**A note on what this is not.** `/` over two ints returns a **double** in Spark,
so it is item 3's business and not this one's; recording that here saves the next
reader the same lookup.

*Corrected on 14 October 2026 by the integer reading for milestone 8 (`m8/PLAN.md` 2.9): `div`
over two `INT` operands is not an "int32 in, int64 out" kernel. `IntegralDivide.inputType` is
`LongType` (with the decimal and interval types), so type coercion widens both operands to `BIGINT`
first and `div` over `INT` is the existing long-lane divide over two exact widening casts - a
caller of VARKA-28's widening cast, not a widening kernel of its own.*

### Item 34. Null-safe equality

*Opened 18 September 2026, from the coverage audit; the one gap it found that is
a question about Varka's own design rather than about a type or a width.*

`a <=> b` is `EqualNullSafe`, and Varka admits every other comparison. It is not
admitted, and the reason is structural rather than incidental: **every binary
node in the IR is null-intolerant**. The result is known exactly where both
operands are valid and unknown elsewhere, and the validity word is the AND of the
operands' - a rule the emitter, the compiler and the reference evaluator all
share, and which `<=>` breaks by design, since it is *true* when both sides are
null and *false* when exactly one is.

The lowering itself is not the difficulty. The validity words are already in the
kernel; `a <=> b` is the comparison's mask, narrowed to the lanes where both are
valid, OR'd with the lanes where neither is. What needs deciding is whether that
becomes a second kind of node - a null-*tolerant* binary, with its own rule
everywhere the null-intolerant one is assumed - or whether the existing machinery
can express it without a second rule for every reader to learn.

That is a design question about the null model, which is why it is a scope item
and not a task: it should be answered before it is built, and the answer is worth
more than the expression.

### Item 35. The double lane, and the math family it unlocks

*Opened 19 September 2026, from `SCOPE_FUNCTIONS.md`.*

Sixty-one of Spark's 511 registered functions are the math family, and every
one of them waits on the same thing: a `LaneType.DOUBLE`. Today a double lane
exists only as a conversion target inside one node's lowering (VARKA-88). With
the lane, 23 functions are one Vector API operator each - `sin cos tan asin
acos atan sinh cosh tanh exp expm1 log log10 log1p cbrt sqrt pow atan2 hypot`
and the sign and absolute-value pair - and a dozen more are composites of those
(`log2`, the reciprocal trig, `degrees`, `radians`, the inverse hyperbolics
Spark writes as log-and-sqrt).

Two things the lane does not give. **Rounding**: `VectorOperators` has no
`FLOOR`, `CEIL`, `RINT` or `ROUND`, so `floor`, `ceil`, `rint`, `round` and
`bround` are built from the 2^52 trick or a `D2L` round trip, and Spark's
`floor`/`ceil` return `LONG`, so the conversion is the result. **Division by a
column**: `mod`, `pmod`, `div` with a non-constant divisor have no magic and take
the double route as `a - trunc(a / b) * b`, a new lowering.

Sequencing follows VARKA-28's lane-as-a-property-of-the-node work, since a
double lane is the third lane and the first whose values are not integers.

### Item 36. The math family needs a ULP contract, an emitted fdlibm, or a decline - on every host

*Opened 19 September 2026, from `SCOPE_FUNCTIONS.md` section 3; re-read the
same day on both CI runner architectures, after the first reading proved to be
the scalar fallback measuring itself.*

`dev/varka_canary/MathLaneProbe.java`, run with the library actually reached -
the operator a compile-time constant, every operator bound before warm-up, a
forced-fallback control pass beside it - finds that **no math operator
reproduces the row engine's bits on any host**. Against the library Spark
calls, SVML at AVX-512, SVML at AVX2 and SLEEF on NEON each differ on up to
thirteen percent of ordinary inputs, by one ULP, two for `log10` everywhere and
`tanh` on x86; and the three library builds disagree with one another, so there
is no bit pattern to promise even within x86. The two exact operators - `pow`
at AVX2, `tanh` on NEON - are exact because the JDK has no symbol for them and
runs the scalar call per lane, at scalar speed. `SCOPE_FUNCTIONS.md` section 3
has the tables; the outputs are committed beside the probe.

The options, none free, now apply to the whole family rather than to six
functions. A **ULP contract**: each ported function states in the coverage
table "within 1 ulp of `java.lang.Math`" or "within 2 ulp of `StrictMath`" -
SLEEF's `_u10` tier, the standard-mode register's place for a deliberate
deviation - with a stated answer for the ghost fallback serving one query
partly from each library, which is the mix a cluster of x86 and aarch64
executors already produces for `sin`, since HotSpot's `Math.sin` differs
between the two. A **Varka-emitted fdlibm** for `exp expm1 log log10 log1p
pow`, the six whose row-engine bits are the same on every host: `exp` and `log`
are a table and a short polynomial, and a lane that reproduces fdlibm's
arithmetic reproduces its bits, at a cost against SVML to be measured. Or a
**decline** of the family. The speed at stake is width-bound - 5x to 14x at
eight lanes, 2.5x to 9x at four, 1.1x to 3.9x at two, so on NEON only `exp`,
`log10`, `expm1`, `log1p`, `pow` and `atan2` clear 2x - which is an input to
the decision, not a way round it. This is a decision about the contract before
it is a task, which is why it is a scope item.

*Corrected on 14 October 2026 by the math reading for milestone 8 (`m8/PLAN.md` 2.7.1), with
`SCOPE_FUNCTIONS.md` 3: the six `StrictMath` functions are not the only ones whose row-engine bits
are the same on every host. By the file's own list of HotSpot's x86 intrinsics (`sin cos tan exp
log log10 pow tanh cbrt`), `atan`, `atan2`, `hypot`, `sinh`, `cosh`, `asin` and `acos` have none,
so `Math` runs fdlibm for them everywhere too. Three more: an operator the JDK leaves unbound is
exact only where Spark calls `Math` (`POW` at AVX2 falls back to `Math.pow`, not Spark's
`StrictMath.pow`); `tanh` on x86 is one step against `Math.tanh`, which Spark calls, the two being
against `StrictMath`; and `log10`'s two is `StrictMath.log10`'s own error, not the library's. The
owner chose the first option on 14 October 2026 (`m8/PLAN.md` 2.7.1); the emitted-fdlibm option
stays this item's, beside item 98's SLEEF-shaped route, and must be costed without FMA, since
`StrictMath` is pure Java and FMA changes the bits.*

*30 October 2026, by the owner's word: the family is bit-exact to vanilla Spark by default, and the
first option, the ULP contract, is an opt-in mode, off by default (`m8/PLAN.md` 2.7.1,
`m8/VARKA-345.md` 2.1). The default takes this item's emitted-fdlibm option in milestone 8: the
thirteen functions whose row-engine bits are fdlibm's on every host fuse first as a per-lane
`StrictMath` call, with a lane-wise port of fdlibm 5.3, emitted as IR and held to `StrictMath` bit
for bit, as a measured option arm, the default only where it measures faster; the host-dependent
`sin`, `cos`, `tan`, `tanh` and `cbrt` take a per-lane `Math` call. Whether an exact form faster
than that call exists for the host-dependent five is open, the owner's, licence first
(`m8/VARKA-345.md` 8 point 11).*

*9 November 2026, as row 345's first part recorded it (`m8/VARKA-345.md` 2.10, 10): this item's
emitted-fdlibm option is the `PORT` arm, emitted as IR and costed without FMA as above; item 98
stays the route to one bit pattern for the opt-in library, not for the exact default. The
configuration and its emit option exist; no math function fuses yet.*

*21 December 2026:* `READING_RATTLE.md` 3.3 proposes proving that a vector port computes its
scalar source's bits, by comparing the two operation sequences under stated assumptions. For the
functions Spark sends to `StrictMath` the proof alone gives parity; for those it sends to `Math`
(`sin`, `cos`, `tan`, `tanh`, `cbrt` and their reciprocals), parity still rests on sampling against
`Math`.

### Item 37. A third AVX2 lowering for the 64-bit divide, from 32-bit converts

*Opened 19 September 2026, from reading SLEEF for
`sql/varka/skills/vector-api-and-width.md`.*

VARKA-88 step 3 gave the long-lane division two forms: the native `L2D`/`D2L`
conversions where they intrinsify, and the `0x4330000000000000` identity where
they do not (AVX2). SLEEF's `vtruncate2_vd_vd` shows a third: build the 64-bit
conversion from **32-bit** converts, which AVX2 has - split the value into
halves, `cvtdq2pd` each, combine with one FMA, and back the same way. Exact to
2^53 rather than the identity's 2^52, and no exponent bit in the argument.

**How.** A third arm behind `useAVX` at the long lane, its own admission row in
`verify_double_division.py` (the FMA changes the rounding count, which the
script's bound assumes is one per operation), and the A/B on VARKA-121's AVX2
runner beside the identity form. **Done when** the AVX2 default is chosen from
a committed file rather than from the identity being the one that was written
first.

### Item 38. Onboarding: the task tables as issues, a hardware census, and templates

*Opened 21 September 2026, from the first "can we contribute?" under the
public post, and deferred to this milestone by the owner's decision: milestone
5 stays as it is.*

A newcomer arriving from the post finds a contributing guide (`CONTRIBUTING.md`,
#284) and, behind it, a task table inside a plan file that is a record rather
than a front door. Three low-cost pieces would give the project a first rung.

1. **The task tables mirrored as GitHub issues.** Issues are now enabled on the
   fork (they are off on a fork by default; the owner switched them on). A
   script, `dev/varka_issues.py`, reads the current milestone's task table,
   opens one issue per row marked Scoped or Planned - `[Task <n>] <title>`,
   the row's deliverables and validation as the body, a link to the plan file
   - and closes the issue when the row turns Done, quoting the row's outcome.
   The table stays the source of truth; the issues are the view GitHub shows.
   Labels: `task`, `milestone-<n>`, and `good first issue` from a short
   hand-kept list of at most five rows a newcomer can finish in a day. The
   status vocabulary of milestone 5's table is not uniform (Scoped, Planned,
   Done, DONE, Withdrawn, Moved, Partly done, landed, and eight rows with no
   marker), so the script's first job is to state the rule it applies and
   list the rows it cannot classify.
2. **A hardware census page and its issue template.** `dev/varka_datapath.sh`
   prints a machine's CPU model, vector flags, the JVM's `UseAVX` and
   `MaxVectorSize`, and the datapath readings at three widths. A `HARDWARE.md`
   table seeded with the laptop and the runner census of `VARKA-62.md`
   section 11, plus an "add my machine" issue template that asks for that
   script's output, makes a first contribution that needs no build and fills
   the AVX2 and Arm gaps the committed tables have.
3. **Templates.** An issue template for taking a task (which row, the plan
   file, the acceptance line), and a `PLAN_TASK_TEMPLATE.md` with the sections
   the house rules expect - the question, the change, predictions before the
   run, the outcome - so a first plan file has the shape without reading ten
   examples.

*Pieces 2 and 3 shipped on 21 September 2026, on the owner's instruction:
`sql/varka/HARDWARE.md` with the "add my machine" template, the "take a task"
template, `PLAN_TASK_TEMPLATE.md`, and `sql/varka/WALKTHROUGH.md` (one
expression from SQL to assembly). Piece 1, the issue sync, is what remains for
this milestone.*

Set aside with reasons: a chat channel or mailing list before there are three
regular contributors, and any contributor agreement beyond the license
affirmation `CONTRIBUTING.md` already carries. **Done when** every open row
of the milestone in flight is an issue, closing a row closes its issue on the
next sync, and `HARDWARE.md` has at least one machine that is not the owner's.

### Item 39. Moved from milestone 5 on 21 September 2026

Planning milestone 5's closing task (`VARKA-118.md`) read the milestone's
exit against its open rows: the message about the 64-bit lane and `TIME`, the
three-type support claim as the coverage table states it, and the full-width
number. Twenty-eight open rows had no bearing on those and moved here, on the 15
September precedent (item 15): text and task numbers unchanged, each design
section still where it was in `m5/PLAN.md` with a note under its
heading, so every citation resolves. Twelve of them were this catalogue's own
items 16 to 29, scoped into milestone 5 on 16 September, and simply return.
None is ordered against this milestone's spine (section 5); each re-enters
with its own argument, and the reason it left is the start of that argument.

| task | what it is | `m5/PLAN.md` | why it left milestone 5 |
| ---: | :--- | :--- | :--- |
| 28 | Lane-width conversion | 2.2 | the widening cast; nothing in the message needs it, and VARKA-104 that would have leaned on it moves too |
| 30 | ANSI integer arithmetic | 2.4 | the int32 arithmetic remainder (`/`, `div`, `%`); the 64-bit half is VARKA-104 and moves with it |
| 39 | `date - date` | 2.5 | absorbed by VARKA-103 and moves with it |
| 81 | Spark's own date tests as a differential corpus | 2.11 | the date lane's differential corpus; a newcomer's task through the task template |
| 83 | One refusal, instead of four | 2.14 | an engine refactor on the int32 refusal paths; not the lane the milestone ships |
| 86 | One operand admission, stated once | 2.17 | an int32 admission refactor; not the lane the milestone ships |
| 89 | The year-month interval divisions | 2.20 | the year-month divisions beyond `extract(YEAR FROM ym)`, which landed; int32 date-lane work |
| 91 | A guard bound the shift above it chooses | 2.22 | an int32 guard-bound tuning |
| 92 | The validity write, keyed on the bit layout | 2.23 | an int-lane validity option, measured and defaulting off |
| 95 | Two int32 shapes decline that a reader would expect to fuse | 2.30 | two int32 date shapes; the date lane is milestone 4's |
| 96 | `make_ym_interval` takes only arguments derived from a date | 2.31 | a year-month interval argument rule on the date lane. *25 November 2026: a part of milestone 9's row 672 (`m9/PLAN.md` 2.11).* |
| 103 | Day-time interval expressions, absorbing VARKA-39 | 2.38 | day-time interval arithmetic; the milestone claims comparisons, selections and the interval as an operand of `TIME` arithmetic, as the coverage table states them |
| 104 | `Long` arithmetic, VARKA-30's int64 half | 2.39 | bigint arithmetic; the milestone claims comparisons and selections over bigint, as the coverage table states them |
| 127 | The 64-bit operations table on AVX2 | 2.62 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 128 | 64-bit compaction with a sparse guard | 2.63 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from. *30 December 2026: the compaction itself is milestone 9's row 870 (`m9/VARKA-870.md`); the sparse guard and its ladder of selectivities stay here.* |
| 129 | Selectivity policy re-measured at 64-bit lanes | 2.64 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 130 | Narrowing, built four ways | 2.65 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 131 | The batch-size sweep | 2.66 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 132 | Kernel time split from conversion time, and a pivot budget | 2.67 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 133 | The frequency-licence probes | 2.68 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 135 | The backward interval pass | 2.70 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 136 | The preimage rewrite | 2.71 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from. *1 January 2027: Spark does it for `year` since SPARK-62680, which the next sync brings. The owner decides in milestone 12, with the skipping of blocks, whether Varka builds what is left, `trunc` and a few forms of `year`: `m12/PLAN.md` 2.12 and its question 15.* |
| 137 | Batch bounds at cache-write time, and a bounds check ahead of `IN` | 2.72 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 138 | Three test forms | 2.73 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 139 | A per-expression switch, and the tier ladder | 2.74 | one of the thirteen rows scoped on 16 September from this catalogue's own items 16 to 29; it returns to where it came from |
| 148 | The group budget under-counts an int-lane division sevenfold | 2.84 | an emitter budget finding on the int lane; recorded, not the message |
| 157 | The widening store: a decimal output is sixteen bytes a row | 2.93 | the decimal store; the two decimal declines are named in the coverage table, which is the honest form for the message |
| 163 | The emitted three-field int kernel trails its hand-written twin by 10% to 20% while cache-resident | 2.99 | an emitter performance finding on the int lane; recorded, not the message |

Two of them change what the milestone 5 message may claim, and the plan of its
closing task says so in as many words: without 104 the `bigint` claim is
"comparisons and selections", and without 103 the day-time interval claim is
"comparisons, selections and the interval as an operand of `TIME` arithmetic".
Both are the first rows to re-enter when the long lane's arithmetic is taken up.

### Item 40. The emitter's shared constants out of the facade

*Opened 22 September 2026, from the retrospective on VARKA-159's refactor, on
the owner's instruction; items 40 to 47 come from the same review.*

After the split, `VarkaVectorWalk`, `VarkaBodyEmitter` and the two lowering
classes reach the word sentinels (`WORD_ALL_TRUE`, `WORD_DEAD`) and the limits
(`MAX_CHAIN_DEPTH`, `MAX_FUSED_NODES`, `MAX_INPUTS`) through a static import of
`VarkaLoopEmitter`, so the dependency graph has cycles that hide who needs
what: a lowering imports the facade to get a constant. The limits belong in
`VarkaEmitBudget` with the budgets they bound; the word sentinels belong with
`loadWord` and `storeWord` in the walk, which is the one path every word goes
through. **Done when** no class under `codegen/varka` static-imports
`VarkaLoopEmitter`, the facade imports the pieces and not the reverse, and
the bytes oracle is unchanged.

### Item 41. A disjointness test for the compiler's family chain

`VarkaExpressionCompiler.compileNode` chains the four family partial functions
(VARKA-159 step 3.4) and the chain is order-safe because every arm is gated by
the expression class or its data type, so no expression matches arms of two
families. That is an argument, not a test, and a fifth family or a widened
guard would break it silently: the first family in the chain would win. A
test that runs every expression of the coverage table and of the compiler
suite's corpus through each family's `arms(...).isDefinedAt`, plus the leaf,
arithmetic and fallback groups the compiler keeps, and asserts that exactly one
answers, turns the argument into a fact that stays true. **Done when** the
test exists in the compiler suite and fails when an arm is duplicated across
two families on purpose.

### Item 42. Port `VarkaIntervalCompiler` to Java, the first family port

The compiler split leaves four family objects, and the project's direction is
Java (`sql/varka/CLAUDE.md`). `VarkaIntervalCompiler` is the smallest, about
250 lines and self-contained: the year-month interval leaves, casts and
algebra. It is the right first port because it exercises the translation that
every later port repeats - a Scala `match` with guards over Catalyst
expressions into a Java `switch` with pattern matching over the same classes -
on something a reviewer reads in ten minutes, and its oracle is complete: the
compiler suite, the coverage suite and the bytes oracle. The dispatch stays a
partial function on the Scala side until the last family moves. **Done when**
the object is a Java class with the same arms and the same decline reasons,
the Scala file is deleted, and the three oracles are unchanged.

### Item 43. Javadoc position, checked

The refactor found three doc comments attached to the wrong method, each
because Java attaches a `/** */` block to the next declaration and two stacked
blocks raise no warning: `guardedWord`'s sat on `isDayOffsetShape`,
`guardScratch`'s on `reachesGuardedDay`, `emitDoubleDivide`'s on
`takesMagicDivide`. Checkstyle's `InvalidJavadocPosition` reports exactly this.
**Done when** the check is on in `dev/checkstyle.xml`, whatever it finds in
the Varka sources is fixed, and `dev/lint-java` passes.

### Item 44. A CI queue script

The fork runs at most twenty jobs at once, so the standing rule is one Build
run per PR at a time, in merge order. Today that rule is kept by hand and by
scratch scripts: one that cancels a new PR's automatic run, one that reruns the
held runs one after another when the previous run completes, one that prints
which PR is ready to merge. They belong in the repository as
`dev/varka_ci_queue.sh`: `hold <pr>` cancels the run and records it, `run`
reruns the held runs in order, each starting when the previous has completed
(polling the run's status, never `gh run watch`, which returns at once without
a terminal), and `status` prints each open PR with its run's state and whether
the run's head is the PR's. Every wait keys on a completed status, and the
script exits through a trap on every path. **Done when** the script exists,
`CONTRIBUTING.md` names it, and the scratch scripts are gone.

### Item 45. A scoped CI path for oracle-proven refactors

A byte-identical move inside the emitter costs the full matrix, about fifty
minutes and 1283 job-minutes, because a catalyst Java file changed, and the
one-at-a-time rule made VARKA-159's PRs a serial chain across a day. The bytes
oracle, the shape hashes and the coverage table already prove that such a PR
changes nothing an emitted class does. A `[REFACTOR]` tag in the title, or a
label, could send the PR down the scoped path plus the oracle suites and the
Varka `sql/core` suites, provided master runs the full matrix after the merge,
which is the condition to verify first: a scoped PR run is only safe if the
matrix still runs somewhere before a release. The trade-off is recorded either
way. **Done when** the precondition is checked and written down, and either
the tag exists and `dev/varka_scope.py` honours it, or the item says why not.

### Item 46. The refactoring tools under `dev/`

VARKA-159 was done with three scratch scripts that any later refactor or port
wants: a member map (every top-level member of a Java or Scala file with its
line range, doc comment included, and what it calls), a call graph between
named groups of members (which is how each seam's crossings were enumerated
before cutting), and an unused-import stripper driven by scalac's own
`-Wunused:imports` errors, since Spark's build makes those errors and a moved
file inherits every import of its source. They belong under `dev/` with a
README that says when to use each; a plan's member list is generated from the
map rather than written from memory, which is how VARKA-159's plan came to name
an `emitBoundedDivide` that never existed. **Done when** the three scripts are
committed with usage in the README, and `PLAN_TASK_TEMPLATE.md` points to the
member map for a refactor's inventory.

### Item 47. One place per node, deferred

VARKA-159's step 3.7 proposed each IR node's emitter knowledge - its children,
its word rule, its value emission, its range rule - in one class behind a
sealed interface, with the thirteen switches over the IR becoming one dispatch.
It was not built, on the owner's constraint against abstractions written for
types that do not exist yet: after the split, a new node already has one
obvious place per family, and the sealed IR makes the compiler refuse a switch
that misses it. The step reopens when a real second case arrives - a second
lane type, or a second physical representation of one logical type (item 11) -
so that the abstraction is written against two concrete cases rather than
none. **Done when** it is either built against that second case or this item
records why it was not needed even then.

VARKA-28, the lane-width conversion, is already in item 39's table; the
retrospective adds a third reason to take it first when the long lane's
arithmetic re-enters: `time_from_seconds(i)` declines, `hour(t) + 1` declines,
and the coverage differential had to change a row because of it.

*Added 11 November 2026 by the owner's word.* The second case this item waits for has arrived in
another form: facts that a node's consumers need are hand-written lists, and each new node or mode
is a chance to miss one. The 11 November review of #1462 (`rint`'s canonical NaN, open) found
`mayHoldOtherNaN` skipping its NaN blend for any `RoundToIntegral` child without checking the
child's mode, fixed on the branch; #1478 (row 596, open) decides that a kernel reads a decimal by an
`instanceof` test on `DecimalColumn` and `DecimalWord`, which row 597 records as missing row 360's
`bigintPair`, a lane pair with no decimal leaf; and whether a residual conjunct may raise is
`VarkaConjunctOrder.errorFreeNode`, a list over Catalyst expressions outside which everything is
assumed to raise. Row 489 (`m8/PLAN.md`) is the descriptor for the switches the passes already hold,
built on 27 October 2026 on the unmerged branch `varka-489-descriptor`; that branch predates #1329's
hash component on every node with a child and the lane pair's nodes (rows 359 to 363), so finishing
the row means rebuilding it over master, and the row's own order, before row 359, is already
overtaken. The proposal: finish row 489, then derive such facts in the analysis from each node's
descriptor and its children's facts, bottom-up as `dayRange` is - cannot produce a non-canonical
NaN, may raise within a fused subtree, reads a decimal slot, needs a mask at two lanes - so a new
node states its own entries and every consumer reads the derived fact. `errorFreeNode` itself stays
a list over Catalyst expressions, since a residual conjunct never becomes an IR node; only the IR
side of that fact is derived. Item 51's mapping type is one more field of the same record. **Done
when** row 489 has merged, the NaN and decimal-reading tests that #1462 and #1478 bring to master
(or their successors there) read derived facts with every decision and generated file unchanged, and
a test plants a node whose descriptor flips each fact and sees its consumer follow.

### Item 48. What `validityOrFirst` is for

VARKA-167's option audit emitted the oracle's whole shape set - ninety-two
coverage rows and the fuzz blocks, at both widths - under both values of every
emit option, and `validityOrFirst` is the one field that moved no hash
anywhere. Every other option moved something, including the two whose subject
only one half of the set reaches. An option that changes no emitted byte over
a corpus that size is either dead code or a switch guarding a shape the corpus
does not contain, and the audit cannot tell those apart: it reports the count,
not the reason. **Done when** the field's subject is named - the shape that
would distinguish its two values, added to the oracle's set, or the field
removed with the tests that set it - so that the oracle's silence about it
means something.

*Done on 10 October 2026 by VARKA-247: the field is alive, on the per-group validity write that
the defaults never emit - a dense body fills validity once, a masked one writes it by the bitmap
pass or computes the word inside the root. Over `validityByBitmap=false` and
`denseValidityOnce=false` its two values differ on 65 of the 92 coverage rows; the bytes oracle
pins them there, and the option table names that base as the option's subject.*
### Item 49. The two band measurements milestone 5 did not take

Milestone row 90 closed on its census and its decision, and left two
measurements behind because both need a quiet machine rather than an argument.

The first is the **arithmetic benchmark's band**. `VarkaArithmeticBenchmark`
has committed results at both widths and no band file, so a regeneration of it
is still read against a flat threshold rather than against its tiers.

*Correction, 23 September 2026: an earlier draft of this item called it "the
last family in that state", which was read off the census of the five families
that had bands rather than off the benchmark directory. Counted properly there
are eighteen Varka benchmark families and six now carry a band -
`VarkaEmitterParityBenchmark` and `VarkaThroughputBenchmark` at two widths
each, the date surface, the date chains, the `TIME` surface, and
`VarkaFilterNarrowingBenchmark`, which VARKA-145 measured because it needed one.
Twelve do not, `TimeChain`, `VarkaArithmeticBenchmark`, `VarkaFilterBenchmark`,
`VarkaNarrowingBenchmark`, `VarkaTimeBenchmark` and
`VarkaLongLaneThroughputBenchmark` among them.*

The arithmetic benchmark is still the one to take first, because it is the one
whose regenerations get compared. The general shape of the work is what VARKA-145 did in passing: a family gets its band the first time someone needs to read
a move in it, which is cheaper than banding eighteen families against a day
that may never come.

The second is **`VARKA-63.md` 9.7's 26.1% dead-local attribution**, taken
from two *unpinned* regenerations at a time when the worst case on that file
moved 75%. The mechanism is plausible - the emitted bytes did change, and a
dead local does change register pressure - but 26.1% sits at the very top of
the band later measured for the same file, so the magnitude is not evidence.
Section 2.12 of milestone 5 narrowed VARKA-82 to "a 128-bit task" on the
strength of it, which is the concrete thing a wrong number would have cost.

**Done when** the arithmetic band is committed beside its results, and 9.7's
figure has been re-taken pinned and either confirmed, corrected, or withdrawn
with VARKA-82's scope re-read against whatever replaces it. The other eleven
families are not part of this item: each gets its band when a move in it has to
be read.
### Item 50. `TIME +/- INTERVAL`: the semantics Varka's guard waits on

*Moved from milestone 5 on 23 September 2026 (row 146, `m5/PLAN.md`
2.82, text unchanged there).*

Vanilla Spark's `timeAddInterval` adds exactly and throws when the result
leaves `[0, 24h)`. A lane cannot throw, so `VARKA-102.md` 4.1 lowers
`t + dt` as a range guard that fails the whole batch into the ghost fallback,
where the row engine raises the identical error on the identical row. That is
correct and it costs a compare per batch plus, on a batch that really crosses
midnight, the whole batch on the row engine.

[SPARK-57853](https://issues.apache.org/jira/browse/SPARK-57853) asks whether
ANSI's modulo-24 replaces the throw. If it does, Varka's lowering becomes a
`floorMod` by `NANOS_PER_DAY` with no guard, no decline channel and no batch
ever falling back - strictly cheaper and strictly simpler than what ships
today.

**What changed since the row was scoped.** It was scoped on the reading that
the ticket carried no patch. It does: `apache/spark#57044`,
"[SPARK-57853][SQL] Use ANSI modulo-24 semantics for TIME +/- INTERVAL", open
since 6 July 2026, 153 lines added and 68 removed over eleven files -
`DateTimeUtils.timeAddInterval`, `TryEval`, the error class,
`TimeExpressionsSuite`, `DateTimeUtilsSuite` and the `TIME` golden files, which
is the ticket's own acceptance list. Its author asked this repository's owner
to review it on 20 July and nothing has moved since. The ticket itself is still
Open and unassigned, last touched 14 July.

So the work here is a review rather than a patch, and it is upstream work that
happens to unblock a Varka simplification. **Done when** the ticket has a
resolution Varka can lower against - a merged patch or a recorded decision to
keep the throw - and `VARKA-102.md` 4.1 says which, with its guard deleted
or kept accordingly. Size: small in Varka, and unbounded upstream, which is
why nothing in Varka blocks on it; 102's guard is built to be easy to delete.

### Item 51. A mapping type per IR node, before the non-element-wise operators

*Added on 24 September 2026, from `m6/READING.md` section 3.*

Every operator Varka fuses today is element-wise - one input lane to one output
lane - so any two of them fuse legally and profitably, and the emitter has never
had to ask. That ends with the operators this catalogue plans: aggregates
(Items 4 to 6), a hash-based `IN` (Item 3), strings. TVM classifies operators as
injective, reduction, complex-out-fusable and opaque; DNNFusion by mapping type,
as one-to-one, one-to-many, many-to-many, reorganize or shuffle, with a table of
which pairs fuse profitably, which do not, and which need a measurement.

The proposal is that each IR node carries its mapping type from the day the
first non-element-wise node is added, and that fusion across a many-to-one or
an opaque node (a UDF - XLA's custom-call) is a kernel boundary by rule, with
DNNFusion's "needs profiling" pairs measured before they are allowed. **Done
when** the first non-element-wise node lands with its type and the rule. Size:
small, if it is done then rather than retrofitted.

### Item 52. Velox's adaptive filter order

*Added on 24 September 2026, from `m6/READING.md` section 2.*

Velox orders conjunctive filters at run time by a score per filter,
time / (1 + values in - values out), so the filter that drops the most values
in the least time runs first (Pedreira et al., PVLDB 15(12), section 4.5.1). It
is one concrete rule for what Items 16 and 20 leave open - which conjunct of a
fused filter runs first, and whether the order may change per batch - and it is
cheap to compute from counts Varka's filter node already has. **Done when**
Items 16 and 20 either adopt it with a measurement or record why not. Size:
small.

### Item 53. Varka as a plugin for stock Spark

*Added on 24 September 2026, from the review of spark-vector.*

Varka ships as a fork of Spark, so trying it means building that fork.
spark-vector, a Java Vector API engine of about the same age, ships as a jar
for stock Spark 4.1.3 and turns on with `spark.plugins` and two JVM options.
For the readers the posts bring, "add a jar" and "build our Spark" are very
different asks. The item is an inventory before any design: every place
Varka's filter and projection path touches the fork rather than a public
extension point (the columnar rule, the Arrow cache serializer, the
`VARKA_ENABLED` setting, the exec nodes, the codegen hooks), and for each,
whether `SparkSessionExtensions`, a `SparkPlugin` or a cache serializer
setting already carries it on stock Spark. **Done when** the inventory says
which of them a plugin build could carry and what the rest would cost - a
patch upstream, or a feature the plugin gives up. Size: small for the
inventory; the build it leads to is its own item.

### Item 54. An expression support table for users

*Added on 24 September 2026, from the review of spark-vector.*

Comet publishes one row per Spark expression: whether it runs natively, for
which types, and the exact reason it falls back where it does. spark-vector's
`docs/expressions.md` copies that format. Varka has the facts - the fusion
report, the coverage table (VARKA-120) and each lowering's refusal reasons -
but they are written for this project, not for a reader deciding whether
Varka covers their query. The item is that table, generated from the coverage
data rather than written by hand, so it cannot fall behind the lowerings.
**Done when** the table is committed and a check fails when a lowering is
added or removed without it. Size: small.

### Item 55. Int values as the branches of `if`, `coalesce` and `greatest`

*Added on 25 September 2026, found while probing VARKA-172's kernels with
`dev/varka_emit.sh`.*

`if(c, 1, 0)` and `if(c, i, i + 1)` over an int column `i` decline, the first
as "unsupported expression" and the second as "non-date column of type int",
although the int literal is already a `LiteralSlot` on the same 32-bit lane and
the int column already a kernel input. The value leaves of `compileNode` are a
date column and a date literal; ints reach a kernel only as operands, of the
int arithmetic arms and of a comparison (VARKA-122). That is deliberate, and
`VARKA-122.md` 3.2 says why: `compileNode` also compiles date operands, and
the IR's lanes carry no type, so an int leaf there would admit
`date_add(d, i)`'s offset as a date. So the item is not to widen that leaf but
to give the value positions that take any type of their own a typed arm: the
branches of `if`/`CASE WHEN`, the operands of `coalesce`/`nvl`, and those of
`greatest`/`least`, each admitting an int column or literal when the
expression's own type is `IntegerType`, and a date one when it is `DateType`,
never mixing the two. One rule stays as it is: a whole output that reads no
column, such as a bare constant, is still refused, because the all-null
shortcut and the forwarding of bare columns assume every output reads one.
**Done when** those shapes fuse over int columns with a differential check
against the row engine, `date_add(d, i)` over an int `i` still declines, and
the coverage table lists them. Size: small.

### Item 56. JDK 27, tried at run time

*Added on 25 September 2026, from a reading of JEP 537 against the record.*

JEP 537 (Vector API, twelfth incubator) re-incubates the API in JDK 27
"without API change"; its one change is the bundled SLEEF, 3.6.1 to 3.9.0,
which serves the math intrinsics on AArch64 and RISC-V only. Every machine
this project measures on is x86, where those intrinsics are SVML's, and
`vector-api-and-width.md` already read SLEEF 3.9. So the JEP brings Varka
nothing, and the incubator flag stays. What JDK 27 carries beside it, read
from the JDK bug tracker with fix version 27, is three things:

* **Inlining deferred at the node-count cutoff** (JDK-8382700). The mechanism
  in `emitter-and-ir.md` under "a refused call is refused by the caller's
  budget": a kernel whose Vector API intrinsics parse to about
  `NodeCountInliningCutoff` nodes has its last call in program order refused,
  which is why the emitter writes the validity OR first (`validityOrFirst`,
  item 48). JDK 27 can defer such a call and inline it later instead of
  refusing it. It shipped switched off: `DelayAfterInliningCutoff` is a
  diagnostic flag, false by default, disabled again in JDK-8384948 after C2
  ran out of memory and footprint regressed on ordinary workloads. A lever
  for an experiment, then, not for a release.
* **Mask-cast chains folded** (JDK-8370863): chains of `VectorLoadMask`,
  `VectorMaskCast` and `VectorStoreMask`, the nodes `VectorMask.fromLong` and
  `toLong` lower to, which every validity word in Varka's kernels goes
  through. Whether any instruction leaves Varka's loops is a measurement.
* **A correctness fix JDK 25 lacks** (JDK-8388492): since JDK 20, C2 could
  drop a scalar store that a masked vector store follows, and the fix reached
  no release below 27. Varka's masked `intoMemorySegment` stores and its
  scalar validity writes address different segments, so the shape is not
  expected in its kernels; it is named here so that a wrong lane on JDK 25
  is checked against it before anything else.

Nothing in 27 touches the limits the record names most: C2 still does not
unroll a Vector API loop, mask registers are allocated as before, and the
8000-byte method limit stands. JDK-8380195, the bimodal-performance report,
stays closed as alignment, which `VARKA-32.md` 11 already tested and
refuted for this project's buffers.

The item is a run-time trial, not a build change: Spark's CI builds on 17, 21
and 25, Scala 2.13.18's compatibility table stops at JDK 26, and class files
compiled for release 25 run on 27, which is all the trial needs. JDK 27 GA
builds are on jdk.java.net, and Adoptium lists 27, so `setup-java` has it.

1. **A fourth rung of the demo's JDK ladder.** `varka-demo.yml` runs the
   method-size cliff on stock Spark 4.2.0 under 17, 21 and 25; add 27 and
   commit `method_size_cliff-jdk27-output.txt` beside the others. If the
   stock distribution does not start on 27, that is the finding.
2. **The engine's JMH benchmarks and the emitter parity file on JDK 27**, in
   a quiet window, twice: as shipped, and with
   `-XX:+UnlockDiagnosticVMOptions -XX:+DelayAfterInliningCutoff`. The
   results files already carry a `-jdk25` suffix, so the `-jdk27` ones sit
   beside them; `dev/varka_bench_regen.sh` reads the JDK for its provenance
   line but writes the suffix as a constant, so it takes the suffix from the
   running JDK first. The flagged run is the point of the item: it says
   whether the refused-call effect the emitter's ordering works around
   disappears when C2 defers instead of refusing, in the parity file's masked
   rows, which are where VARKA-46 saw it.
3. The generated-code comparison with `dev/varka_emit.sh --asm`, only if step
   2 moves a row, because that script runs through sbt and so needs the build
   itself on 27, which step 2 does not.

The expectation, written before the run: no headline change, since the x86
intrinsics are the same, and a measured answer on the deferred inlining
either way. **Done when** the three results files are committed with the JDK
in their provenance and this section records what the flagged run did to the
parity file's refused-call rows. Size: small, measured.

### Item 57. Supercompilation, read against the engine

*Added on 27 September 2026, from the owner's question after VARKA-219, which
had just fixed an emitter that unfolded forty copies of one node into a method
the JVM refused.*

**What it is.** Turchin's supercompiler (Refal, the 1970s and 80s; the
positive form of Sorensen, Gluck and Jones is what has been implemented since)
*drives* a program on partially unknown input: it unfolds calls symbolically,
and at every branch it propagates what the branch now knows about the data
into the branch's body. That builds a process tree of configurations, kept
finite by two mechanisms: *folding*, when a configuration is an instance of
one already seen, which becomes a call to a shared residual function; and the
*whistle* (homeomorphic embedding) with *generalization*, when the unfolding
grows without repeating. The residual program has fused traversals, no
intermediate structures and specialized branches; partial evaluation and
deforestation fall out of it, and Klyuchnikov and Romanenko later used the
same machinery to prove program equivalences by supercompiling both sides to
one residual. Slesarenko's paper in item 11 comes from the same school.

**How much of it Varka already is, under other names.**

| supercompilation | Varka |
|---|---|
| deforestation: no intermediate structures | the fused kernel, a projection in one loop with no column materialized per node; the architecture, not a transformation |
| driving with positive information | `VarkaRangeAnalysis`, `GuardedRange`, `dayRange` as an interval lattice, `guardUnderArm` qualifying a guard by its arm's condition |
| folding a repeated configuration into a shared function | CSE, `shareChronoPrefix`, `shareWholeNodes`, the shape cache keyed on structure |
| the whistle: stop unfolding, generalize | the byte budget and its regroup, the declines, and since VARKA-219 the class-file cap |
| specialization on known values | constant divisions by magic number; literals otherwise are deliberately slots, not values |

VARKA-219 was, in these terms, a supercompiler with folding switched off and no
whistle: the fuzzer drew `cse` and `shareChronoPrefix` off, forty copies of one
configuration unfolded to 67426 bytes, and the check that should have
generalized never ran (`VARKA-219.md` 2.3).

**Where the fit ends.** Supercompilation earns its keep on recursive programs
over inductive data, where unfolding reveals what a fixed pass cannot. Varka's
kernels are non-recursive DAGs over batches, and the loop is the runtime's,
not the program's: there is nothing to unfold, and every interesting decision
is which of several equal forms to emit, which is extraction under a cost
model, not driving. Its value specialization runs against the measured cost
structure: the JIT compile is the cliff (`the-jit.md`), the shape cache exists
so that one compiled class serves every literal value, and a Futamura-style
specializer would multiply shapes, each a C2 compile. And its output is
unpredictable in size and compile time, the opposite of what a byte-budgeted
emitter wants; GHC, where it was studied most (Supero; supercompilation by
evaluation), kept rewrite rules and stream fusion for the same reason.

**What to take from it.** Two design principles for the compiler's foundation,
recorded here so that item 11's design input carries them, and one research
question.

* *Driving as a discipline.* Varka propagates facts in several places, each
  written for its case; a supercompiler propagates them everywhere, always.
  One semilattice of facts per node - range, nullability, encoding, the shape
  item 11 already asks analyses to take - driven through arms and guards is
  what would let the emitter prove guards dead: `year(d)` is bounded for every
  date, so an overflow guard on `year(d) + 1` can never condemn a batch. Fewer
  guards, fewer declines, and the direction of `SCOPE_STANDARD_MODE.md`.
* *Folding as a first-class step*, decided while the code is built rather
  than measured after it. Today growth is controlled by measuring bytes after
  the build; a supercompiler recognizes the repeat during construction. Row
  199 (bytes predicted before emission) is that idea in the emitter's
  vocabulary, and item 11's hash-consed DAG is its natural home.
* *The proving use*, as research: an equivalence between a lowering and
  Spark's row semantics over a whole domain, shown by driving both to one
  residual, where the sweeps show it by exhaustion and the fuzzer by sampling.
  Not a task; a question for whoever builds the analyses above.

**What it settles.** The right relative of supercompilation for this engine is
equality saturation, and item 11 reached that conclusion for the right reason:
today the rewrite arms are few and never conflict, so saturation adds nothing,
and it becomes the engine once representation choice has to be decided per
projection. An e-graph gives what supercompilation gives for straight-line
programs - every equal form - while replacing the whistle with a cost-based
extraction the emitter can budget. So: the ideas apply, the two that matter
are above, and the machinery does not.

### Item 58. Formal verification, read against the engine

*Added on 27 September 2026, from the owner's question after item 57. The
record has no earlier consideration of solvers or proofs; "SMT" in the plans
means simultaneous multithreading.*

**The question, framed so that it has an answer.** Varka's contract is the
same answer as vanilla Spark, or a decline. Spark has no formal specification
- its date semantics are its implementation, the Julian mapping included - so
"verify Varka against Spark" is not a well-posed goal, and the differential
machinery the project already runs (the coverage oracle, the sweeps against
`java.time` and `DateTimeUtils`, the fuzzer against the reference evaluator)
is the only sound method at that level. The engine is layered, though, and
the layers answer differently.

| layer | what correct means | verdict |
|---|---|---|
| the arithmetic lowerings over bounded integers: the multiply-high division and its magic numbers (VARKA-149), `floorMod7`, the civil-from-days decomposition, the range checks, the bounds an overflow guard delivers | for every lane value in the guarded domain, the lowering equals the reference formula | **yes.** Bit-vector SMT decides these in seconds. The int32 cases are proven by exhaustion today - the multiply-high form over every dividend and every divisor in use, thirteen and a half minutes of every nightly - and the 64-bit lane cannot be exhausted: row 166 checks its two division forms with a Python model and a suite case over sampled regions near 2^52, and the long-lane fuzzer stops at VARKA-147's bound. A solver proves the same statement over all 2^64 values, and *finds* the largest bound under which a cheaper lowering is exact, which is the number `BoundedDivide` (`VARKA-102.md` 8.4) and `SCOPE_STANDARD_MODE.md` want |
| the IR's semantics against the reference evaluator | per node type, the two agree on every input | yes, and cheap; of medium value, since the sweeps check the evaluator against `java.time` already |
| the emitter: masks, validity words, lane groups, epilogues, guards, batch edges | the bytecode computes the IR, lane by lane | **mostly no.** This is where the record's real bugs were - a byte-per-lane read of a bit-packed validity buffer, two guarded shifts that did not compose until the guard was re-armed, the all-null forced batch of length one - and a proof here would be relative to a model of the Vector API and the memory layout, which is where the risk lives. The bounded model checkers for Java do not see the incubator API or `MemorySegment`. The fuzzer's poisoned nulls and edge lengths stay the method; the validity and guard word algebra is the one finite piece a model could cover |
| the plan-level logic: shape keys, declines, budgets, the regroup's termination | invariants | properties, not machinery: the fuzzer's reflective option draw already covers the key's completeness, and termination is a two-line argument in each plan |
| HotSpot | - | the trusted base; reading the JVM's own output is the method, and no proof reaches it |

*Revisited on 10 October 2026 by item 90 for the emitter row: a model of the part of the Vector
API that Varka emits, held to the real API and used to check each emitted kernel, starting with a
spike.*

*Step 2 done on 10 October 2026 by VARKA-241: the long lane's two division forms proven under the
dividend bound for every divisor in use, and the conversion form's exact bound found, over integers
rather than floating-point theory, which did not decide them (`VARKA-241.md` 2).*

*Step 3 done on 10 October 2026 by VARKA-242: every calendar division site (`ChronoDivide`, with
its range, shape and carry in the table) proven with its first failing dividend, both double forms
over each range, `floorMod7`'s three forms for every int, and the leap hash's unsigned compare -
the one built, rather than row 208's - over bit-vectors; and `sql/varka/AGENTS.md` now says a new
bounded lowering comes with its proof file. With it the item is done once the linters' minute holds
(`VARKA-241.md` 9.5).*

**Why the narrow version pays.** Three reasons, none of them about assurance
for its own sake.

* It is the only route to the same confidence on 64-bit lanes that
  exhaustion gives on 32-bit ones, and the long lane is milestone 5's whole
  subject: `TIME`, the day-time intervals, the timestamps of item 31.
* It trades CPU for a proof. A solver run of seconds in CI stands where a
  quarter of an hour of the nightly stands now; the sweep stays for one cycle
  beside the proof, because the SMT encoding of a lowering is a second
  implementation of it and agreement between the two is worth more than
  either - the same reason VARKA-149 turned its script into a test "because
  the arithmetic under proof is Java's".
* It is publishable in the sense the promotion track wants. "Every
  arithmetic lowering carries a machine-checked proof over its guarded
  domain" is a sentence for the readers of the code. The closest analogue is
  Alive2, which proves LLVM's peephole rewrites with their preconditions;
  Varka's lowerings are peepholes whose precondition is the guard's bound,
  and its `VarkaInputBound` check is what makes a bounded proof safe to rely
  on per batch.

**What to build, and done when.** One small row, in this order:

1. The multiply-high divide's exactness bound per divisor, int32, as SMT-LIB
   under `sql/varka/proofs/`, one file per lowering with the Java it encodes
   named in its header, run by a `dev/varka_prove.sh` that fails on any
   `sat` and on any solver absent. Compared against VARKA-149's sweep for one
   nightly cycle, then the sweep's opt-in test cites the proof.
2. The long-lane division forms at row 166's regions and at 2^52 - 1, which
   no sweep can reach, and the solver asked for the exact bound rather than
   handed one.
3. The other bounded lowerings as they are met: `floorMod7`'s forms, the
   decomposition's constants over the covered years, `(v - lo)` compared
   unsigned against `(hi - lo)` (row 208).

**Done when** the three proofs exist, `dev/varka_prove.sh` runs them in the
linters' CI job in under a minute, the 149 sweep names the proof it
duplicates, and `sql/varka/AGENTS.md` says that a new bounded lowering comes
with its proof file. *VARKA-241, 10 October 2026: the minute is kept by running each
file under one solver, `long_divide.smt2` under cvc5, since Z3 took 59 s for it on the
runner (`VARKA-241.md` 9.5).* Neither Z3 nor cvc5 is on the laptop today; SMT-LIB is
independent of which one CI installs. Item 59 gives these proofs a better
specification to be stated against; the tooling here comes first.

**What it does not do.** No Java-level deductive verification of the emitter
(KeY, OpenJML): the Vector API and the generated bytecode are outside their
reach and the bugs are in the plumbing the tools cannot model. No formal
specification of Spark's date semantics: it would be a transcription of
Spark's code, as trustworthy as the transcription, and the differential tests
already are that transcription, executed. No verified emitter in the
CompCert sense: out of proportion for a research fork, and it would not reach
the parts that fail.

*Correction, 9 October 2026 (VARKA-240): "bit-vector SMT decides these in
seconds" does not hold for the multiply-high division. Stated over
bit-vectors, its proof ran past five minutes under Z3, cvc5 and Bitwuzla
alike, since bit-blasting makes it the equivalence of two multiplier
circuits; stated over integers, with Java's wrapping written out, Z3 and cvc5
both prove it in under a second. The proofs are integer proofs
(`sql/varka/proofs/`, `VARKA-240.md` 2.1).*

*21 December 2026:* `READING_RATTLE.md` 3.1 proposes a page that states what each kind of coverage
row rests on and what is trusted, in the form of Rattle's threat model.

### Item 59. Verification against the SQL standard, with Spark as named deltas

*Added on 27 September 2026, from the owner's question after item 58: not
whether to prove the lowerings, which item 58 answers, but what to prove them
against.*

**The idea.** Item 58's proofs would show a lowering equal to "the reference
formula", which in this record means Java's `/` or `java.time`. The SQL
standard is a better specification source for the part of the vocabulary it
defines, because it is a definition someone outside the project wrote down,
and because a formal fragment of it is exactly the document the standard mode
of `SCOPE_STANDARD_MODE.md` would be implemented against. The work pays twice
or not at all.

**What the standard fixes, and what it does not.** ISO 9075-2 defines the
arithmetic core Varka lowers with guards: the datetime types on the Gregorian
calendar over years 0001 to 9999, `EXTRACT`, a datetime plus or minus an
interval in the year-month and day-time classes, comparison, `CASE`,
`COALESCE` and `NULLIF`, the three-valued truth tables, and exact-numeric
arithmetic whose overflow is an exception rather than a value (numeric value
out of range, SQLSTATE 22003; datetime field overflow, 22008; division by
zero, 22012). It does not define most of the coverage table, which is Spark's
function vocabulary: `date_add` with an integer, `datediff`,
`months_between`, `trunc`, `next_day`, `last_day`, `dayofweek`, `unix_date`,
`make_date`. For those the specification comes from elsewhere - ISO 8601 for
the week rules, which VARKA-37 already reads - or is Spark's behaviour written
down, which is the differential tests' knowledge made explicit.

**Spark as the standard plus named deltas.** Varka's row answers follow
vanilla Spark, always (`SCOPE_STANDARD_MODE.md` 1), and Spark departs from the
standard in a short list of places: as the datetime arithmetic rules read,
`DATE '2024-01-31' + INTERVAL '1' MONTH` is a datetime field overflow, where
`add_months` clamps to the month's end; non-ANSI Spark wraps or nulls where
the standard raises, and ANSI mode raises, which is why it is called that;
Spark's calendar is proleptic on int32 days, far past 0001-9999. So the spec
is the standard's definition with the deltas as explicit definitional patches
- `clamp_to_month_end`, `overflow_yields_null`, `proleptic_range` - and a
kernel is verified against the patched definition in Spark mode and the
unpatched one in standard mode. The register's ranges (3.1 to 3.3) become
theorems in the same objects.

**Why vector ops reduce to lane values.** A Vector API lanewise op is
lane-independent by definition, and everything the emitter produces today is
element-wise (item 51 is about the day that stops being true). So "the vector
op refines the SQL op" is a statement about one lane, with two obligations
per lowering: *soundness* - for every lane value where the SQL op is defined,
the emitted arithmetic gives its result - and *guard completeness* - a
decline only where the SQL op raises or the lowering's registered bound is
passed. Both are bit-vector statements over int32 or int64, decidable by the
solver item 58 brings. The calendar is its own layer beneath: the standard
defines it by rules (month lengths, the leap rule), the closed formulas
(Neri-Schneider, `sql/varka/papers/`) are proven against the rules in the
paper and are checked exhaustively over the standard's 3.65 million dates in
seconds, and the lowerings are proven against the formulas over the guarded
range. Rules to formula by exhaustion, formula to lowering by solver.

**What it does not cover** is item 58's boundary again: masks, validity
words, lane groups, batch edges and memory, where the record's real bugs
were. No SQL semantics reaches them; the proof says "per lane, the arithmetic
and the guard are right", and the fuzzer's job stays "the kernel applies that
arithmetic to every lane of every batch".

**What to build.** After item 58's tooling row, in this order:

1. `sql/varka/proofs/spec/`: one definition per operation the standard fixes,
   over the coverage table's operations first, with every interpretation
   choice recorded where the text leaves one (the calendar before 1582, leap
   seconds, implementation-defined precisions).
2. The deltas, each named, each with a test that shows Spark doing it, and
   the extensions' definitions marked as Spark's own or ISO 8601's.
3. Item 58's proofs re-stated as refinements of the spec, soundness and guard
   completeness, in Spark mode and in standard mode; the standard-mode
   register cites the standard-mode theorems as its bounds.

**Done when** the spec fragment covers every operation the coverage table
lowers, every departure of Spark's from it is a named delta with its test,
each proof under `proofs/` states its refinement against the spec rather than
against a Java formula, `SCOPE_STANDARD_MODE.md` cites the theorems, and the
README can say, truthfully, that each kernel is a verified refinement of ISO
9075 datetime and numeric semantics with Spark's departures named. Not a
formal semantics of SQL *queries* - bags, grouping, the null semantics of
predicates over rows - which is a literature of its own and not the
expression layer's problem; and not a mechanized proof of the calendar
theorems themselves, unless someone wants one.

### Item 60. The warm-up's verdict against the row path, per shape

*Added 29 September 2026 from VARKA-172's first-query measurement (`VARKA-172.md` 9.12).*

The kernel warm-up (VARKA-212, on by default) runs a new shape's queries on the row path until
its verdict, on the ground that the verdict comes soon and the row path is cheap meanwhile.
VARKA-172's split-conditions design at 200 ranges shows the case where neither holds: its
verdict takes three seconds, and its row path is the interpreted stage vanilla runs, about 1.7
seconds a query, so its first two queries take 1503 and 1005 ms against 420 and 350 with the
warm-up off. The range set, whose verdict comes in a tenth of a second, shows the policy at
its best (302 then 55 ms).

**What to decide.** Whether the warm-up should weigh the verdict's expected cost against the
row path's for the shape at hand - a kernel with many large methods against a row path that
is itself a giant generated method - and run the interpreted kernel meanwhile where the row
path is the slower of the two, or skip the warm-up for such a shape. The inputs exist at plan
time: the emitted class's method count and bytes, and vanilla's method size for the same stage
(`VarkaArrowSessions.vanillaMethodBytes`).

**Done when** the policy is stated in `VarkaKernelWarmup`'s doc with the shapes it is decided
by, and `VarkaColdStartBenchmark`'s range section shows the split design's first queries no
slower with the warm-up on than off.

### Item 61. What the call-site budget leaves: C1's boundary elsewhere, and the heavy groups' seconds

*Added 29 September 2026 from VARKA-209's build (`VARKA-209.md` 11 and 12).*

VARKA-209's budget holds a wide loop method under C1's limit, 93 Vector API call sites on JDK
25.0.4.1, and leaves a narrow group of heavy outputs - a `make_date` output is at the limit
alone, the size ladder's entry past it - to run under C2 alone, since splitting such a group
buys no C1 and costs a method per output for good. Three things about that are unmeasured:

* **Whether 93 travels.** C1's bailout is a count of its own virtual registers, so the boundary
  should be the JDK's and not the machine's; one dispatch of `VarkaInliningCliffSuite`'s probe
  per runner class, under the JDK the runners install, says whether the twenty-tail method
  compiles and the twenty-two-tail one is refused there too. The laptop's census read the
  512-bit and 128-bit species; the AVX2 runners' 256-bit species is the one no fork has read.
  The nightly cliff step guards the laptop's JDK only.
* **Whether 93 holds for a mask-heavy wide group.** The count is of the vector classes' calls,
  and C1 spends registers on the masks' calls and `VarkaVectorSupport`'s helpers too; a site's
  cost already differs by shape, since a `make_date` producer of 99 vector sites and about ten
  mask calls compiled in five forks of five where 99 sites of cheap tails were refused
  (`VARKA-209.md` 12.1). A split-condition filter's wide group is mostly compares, ANDs and
  ORs, and no fork has read one: a probe shape of that kind at the counts around the boundary
  says whether the unit needs the masks, or a weight per call class.
* **The heavy groups' seconds, and their two modes.** A group C1 refuses runs interpreted for
  two to four seconds until C2 compiles it - its epilogue for longer, since an epilogue reaches
  C2 only by invocation count, so a heavy kernel fed batches that leave a remainder runs its
  epilogues interpreted for thousands of batches, a cost no benchmark here has isolated - and
  VARKA-198's size ladder read two modes at sixteen
  entries, 27.5 and 36 to 38 ns a row, from one JVM run to the next (`VARKA-198.md` 13) -
  the same class, so C2's two outcomes on a heavy group. `-XX:-UseProfiledLoopPredicate` ended
  the wide groups' cycle in every fork (`VARKA-209.md` 10.3) and its cost to everything else
  is unmeasured: the throughput and parity files under the flag against their bands, and the
  size ladder's sixteen-entry rung under it in ten runs, decide whether it is a line in Varka's
  recommended JVM options.
* **The warm-up's C1 exclusion** (VARKA-212) now covers methods C1 would compile: under the
  budget a wide group's methods are under C1's limit, and the exclusion keeps C1 off them
  anyway, so they wait for C2 as the heavy groups do. A narrow benchmark run with the exclusion
  and no warm-up ran every light kernel interpreted for its whole case (`VARKA-209.md`
  12.5), so the exclusion must stay tied to the warm-up whatever its scope. Whether the exclusion should apply only to
  methods over the budget - the emitter knows which - is a cold-start measurement
  (`VarkaColdStartBenchmark`) with the cheap-tail shape added to it.

**Done when** the boundary is read on the runner classes and recorded beside the laptop's in
`VarkaInliningCliff-jdk25-probe.txt`, the flag's cost is in the band files or ruled out, and the
exclusion's scope is decided by the cold-start numbers.

### Item 62. A kernel after other kernels: the JVM's history as a variable

*Added 29 September 2026 from VARKA-209's measurement (`VARKA-209.md` 12.3 and 12.4).*

Every JIT verdict the project has taken was taken one class per JVM: the deopt guard, the
inlining-cliff probe and the warm-up probe fork a fresh JVM per case, because that is the only
way to attribute an outcome to a class. VARKA-209's shared-prefix regeneration then read, at 128
bits, one instance of a four-group kernel - every loop method under the call-site budget -
slow for its whole case, 265.8 ns a row against 5.9 for four byte-identical instances in the
same JVM and 6.0 to 6.5 in ten fresh JVMs of the class alone. VARKA-153's audit had already found
that a kernel compiled after others can meet different C2 answers, since the Vector API's
templates are shared and their profiles are the JVM's, not the class's (`VARKA-154.md`);
VARKA-209's plan named the same thing as its first risk. A production JVM runs many kernels, so
this is the condition that matters and the one no guard reads.

**Not this item's: the warm-up suite's order-dependent failure.** VARKA-209's review first read
the warm-up suite's failure after `VarkaEmitterBudgetSuite` as this item's case; the diagnosis
(`VARKA-209.md` 13.2) found the two-species hazard instead - a 128-bit int kernel run in the
shared test JVM makes the Vector API's templates bimorphic and every later 512-bit kernel's
vectors boxed. This item's own cases, the shared-prefix benchmark's slow instances, run in JVMs of
one species each, so what makes them slow is still open.

**What to measure.** A probe that compiles N other kernels of the corpus first and then the
kernel under test, forked per N, with the same reader as the cliff probe: the slow mode's
frequency as a function of N, which methods land slow, and whether
`-XX:-UseProfiledLoopPredicate` (item 61) or the warm-up's C1 exclusion moves it. The
benchmarks already run kernels after kernels; what they lack is the per-method reading. A slow instance's compile log against a fast one's, read for a
second receiver in the templates' profiles, is the first thing to rule out.

**Done when** the probe exists with its readings committed beside the cliff probe's, the slow
mode's frequency under history is a number, and the nightly runs one arm of it.

### Item 63. The grouping weights against the emitted counts

*Added 29 September 2026 from VARKA-209's build (`VARKA-209.md` 11.1).*

The grouping pass prices a node by `VarkaEmitBudget.weightOf`, a hand-maintained register
described as the lane operations a lowering emits. VARKA-209 read the emitted count beside it: a
cheap `year(d) + k` tail weighs a field's seven plus one and emits three Vector API call sites,
so the register over-counts the shape the fused ceiling is set for by more than two, and row 148
had already found a division weighed wrong. *VARKA-148 corrected that weight on 29 September 2026
and handed this item its second question, what weights are for (`VARKA-148.md` 9.3).* With two budgets now read off the built class - the
bytes and the call sites - the weights decide only the first grouping, and the regroup corrects
a group that measures over a limit but never one that measures under, so an over-count means
more loop methods than the limits need, and a method's fixed cost per batch for each.

**What to decide.** Whether the register is retuned from the emitted counts, shape by shape,
with a test that pins each weight to the count its lowering emits alone (the register test
`VarkaEmitterBudgetSuite` already has for the calendar tails, widened); or whether the
first grouping is made from measured counts too - an emission per output, which VARKA-191's
emission times make affordable for the sizes that matter - and the register retired. Row 200's
exact grouping needs a cost per node either way, and should take this as its input.

**Done when** every weight in the register equals the count its node emits alone, pinned by a
test, or the register is gone and the grouping reads the class; and the shared-prefix ladder's
group counts at each ceiling are the ones the measured costs give.

### Item 64. The configuration surface for the emit options

*Added 29 September 2026 from the review of VARKA-209's build.*

Four settings reach SQL configuration: `spark.sql.codegen.varka.enabled`,
`spark.sql.codegen.varka.warmup.enabled`, `spark.sql.codegen.varka.emit.useAVX` and
`spark.sql.codegen.varka.classDumpDirectory`. Every other field of `VarkaEmitOptions` - the
budgets, the ceiling, the lowering choices, the materialization - is set by suites, fuzz
iterations and benchmark arms through a test hook, and its class doc says so. The project's
model for a configuration is two surfaces with one mapping between them, the user-facing string
and the typed option (`VARKA-23.md` 4, `VARKA-121.md`), and the shape cache already
renders a non-default option into the shape key, so the mechanism is in place; what is missing
is the decision which options a user may set and the arm the bytes oracle pins for each,
since an option a configuration reaches has to have its emissions pinned per value
(`emitter-and-ir.md`, "The bytes oracle pins one point in the option space").

**What to decide.** The list: the call-site budget and its exemption, the byte budget and the
fused ceiling are the candidates a deployment might need to turn, since their right values are
the JDK's and the JIT's rather than the shape's; the lowering choices are not, since their right
value is measured once. And whether the string surface is one setting per field or one string
of `key=value` pairs, which is what `dev/varka_emit.sh --options` already parses.

**Done when** the user-settable options are named in `docs/sql-varka.md` with their defaults and
the reason each is exposed, each has its oracle arm, and `VarkaShapeCacheSuite` covers the
rendering of every one.

### Item 65. What a query reports: fallback counts as SQL metrics

*Added 29 September 2026 from the review of VARKA-209's build.* *Taken into milestone 7 as row 313 on 12 October 2026, with the cost of exact refusal status beside it.*

A query's plan says which entries fused (`VarkaFusionReport`, the decline reasons of VARKA-16),
and the evaluator falls back to the row path per batch when a kernel declines one at run time.
Nothing reports how often that happened: the operators under `sql/core`'s `execution` package
define no SQL metrics of their own, so a query whose kernels declined every batch shows the
same UI as one whose kernels ran every batch, and only a benchmark's timing tells them apart.

**What to build.** Per operator, the counters Spark's own operators carry: batches served by a
kernel, batches that fell back and the reason class, rows through each path, and the time in
the kernel against the time in the fallback; the warm-up's verdict (VARKA-212) and its wait as
one more, since item 60 needs the same number.

**Done when** the metrics show in the Spark UI and `EXPLAIN` output for a fused stage, a suite
asserts them on a query with a forced per-batch decline, and the benchmarks' provenance can
name the fallback share of a run instead of inferring it.

### Item 66. String transformations, beyond predicates and keys

*Added 29 September 2026 from the review of VARKA-209's build.*

Item 3 takes strings as predicates and as group keys - equality, `IN`, the fixed-width compare.
The query census (section 2) counts `substring`, `concat`, `upper`, `lower`, `trim`, `LIKE` and
`length` too, and none of them is a deliverable anywhere: a string transformation produces a
string, which needs an output representation (offsets and bytes, or a fixed width where the
type declares one) that no Varka lane has, and a `LIKE` over UTF-8 is a byte-level kernel with
its own literature. They are a family, not a node.

**What to decide.** Whether the family opens with the transformations whose output is not a
string - `length`, `LIKE` and `startswith` as predicates, which item 3's compare machinery can
carry - and leaves the string-producing ones for a representation decision under item 11; and
which of the census's counts are in a query Varka could own end to end (section 7, question 2).

**Done when** the predicate-valued functions are lowered and measured against Spark's codegen
on the strings the census names, and the string-producing ones have a representation decision
recorded, built or declined.

### Item 67. Varka on ARM

*Added 29 September 2026 from the review of VARKA-209's build.*

Every number the project has committed is from x86: the laptop's Zen 5 at 256 bits, the runner
pool's EPYC and Xeon classes, the 9V45 at 512. The comparison items discuss NEON and SVE at
length - the Vector API's `compress` falls to a scalar path where SVE is absent, Graviton2 is
NEON only - but no item measures a Varka kernel on an ARM machine, and the emitter's width
handling was written for widths of 16, 32 and 64 bytes on one instruction family. GitHub's pool
has ARM runners, so the measurement costs a dispatch.

**What to measure.** The width audit and the throughput and parity files on an ARM runner class,
with the datapath probe read first as VARKA-62 reads it on x86: which lowerings keep their
intrinsics at 128 bits on NEON, which fall to the scalar path, and where the calendar
arithmetic's constant division stands without the AVX2 or AVX-512 forms.

**Done when** an ARM results file with its provenance sits beside the x86 ones for the width
audit and the throughput file, and `vector-api-and-width.md` says which lowerings differ.

### Item 68. The fallback scratch's lifetime

*Added 29 September 2026 from VARKA-198's build (`VARKA-198.md` 11), noted as a hole in the
review of VARKA-209.*

A kernel with a materialized prefix called through the seven-argument `run` takes its scratch
from `VarkaScratch`: one buffer per thread from the global arena, regrown by doubling and never
freed. The evaluator and the warm-up pass their own scratch and never come there; the suites,
probes and tools do, and the class doc says the buffer is a fallback and not the contract.
Bounded by the largest batch a thread has run, so not a leak in the sense of growth without
limit - but a thread pool that ran one large batch keeps that buffer for the JVM's life, and a
future caller on a production path that took the seven-argument form would inherit it unseen.

**What to decide.** Whether the seven-argument form should refuse a kernel with scratch outside
test code - a check on the caller's class, or a system property the test harness sets - so that
the fallback cannot become a production path by accident; or whether the buffer is released
with the thread through a cleaner. Small either way.

**Done when** the form's contract is stated in `VarkaFusedKernel`'s doc and enforced by a test,
one way or the other.

*Done on 10 October 2026 by VARKA-253: neither of the two, but the line between them. A test-code
rule would be blind in the end-to-end suites, which run with `Utils.isTesting` set; so the
fallback refuses on a thread with a `TaskContext`, where production runs kernels, and serves the
suites, probes and tools, which call kernels on threads of their own.*

### Item 69. One species per lane type in the shared test JVM

*Added 29 September 2026 from the diagnosis of the warm-up suite's order-dependent failure
(`VARKA-209.md` 13.2).*

`vector-api-and-width.md` records that a second species of one lane type in a JVM makes the
Vector API's shared templates bimorphic, so that every kernel compiled afterwards can box its
vectors where the two species' paths merge, and its rule is never to run one in a JVM shared with
anything else. The catalyst test JVM breaks the rule. The budget, validity, composition-fuzz and
division suites run kernels at a lanes override - the int lane at 128 bits beside the preferred
512, the long lane at two lanes beside eight - in the JVM every Varka suite shares. Their answers
stay right, since a box is slow rather than wrong; what it costs is every kernel compiled after
them, which may run boxed, and any test whose verdict is a JIT outcome, which then fails by the
suites' order. The warm-up suite's compile tests did, about one full Varka run in three, until
they moved into a JVM of their own - a fix for that suite, not for the JVM.

**What to do.** A census of the in-process tests that run a second species - a lanes override, a
species constant other than the preferred, a width-dependent path - since the four suites above
are what a search for a lanes override finds, not a proof there are no others. Then move each
second-width arm out of the shared JVM, into forked children as the assembly and cliff suites
do, or into the 128-bit gate's own JVM under `MaxVectorSize=16`, without losing the coverage it
gives; and a guard in the emitter's test base that fails an in-process emission at a lanes
override other than the preferred width's, so that the next such test cannot land unseen.

**Done when** no Varka suite runs a second species of a lane type in the shared test JVM, the
guard is in place, and the full Varka run's time is read before and after, since the boxed
kernels it no longer runs are its measurable gain.

### Item 70. How long a wide kernel runs slowly before the JIT compiles it

*Added 30 September 2026 from `VarkaWideKernelBenchmark` (`VARKA-190.md` 10.4), on the
owner's decision to record it here rather than as a milestone 6 row.*

VARKA-190's A0 let one kernel hold hundreds of outputs, and its benchmark read the same thing on
every case: the best iteration fast, the average 30 to 40 times slower, the standard deviation
near twice the average. On the EPYC runner the hundred-entry ladder's best was 50.5 ns a row and
its average about 1.8 microseconds, for the unrolled driver and the table alike, so it is not the
driver. The likely cause is the JIT compiling a hundred groups' loop and epilogue methods, each
its own C2 compilation, while the benchmark's two-second warm-up has already ended; a query
meets the same thing on its first batches. The kernel warm-up (`VarkaKernelWarmup`) exists for
this and runs a new shape's kernel off the query's path until it stops allocating, but it was
sized on kernels of a few groups, and whether it covers a hundred - how long it takes, whether
its verdict waits for every group's method or for the first - has not been measured.

**What to do.** Measure it before designing anything: for the ladder at 25, 100 and 400 entries,
the time from the first call to the last group's tier-4 compilation, read from
`-XX:+PrintCompilation` in a JVM of its own, and the per-row time over that window; then the
same with the warm-up enabled, and what the node's row path costs meanwhile. Only then decide
between warming the groups in parallel, compiling them in an order the first batches need, or
nothing.

**Done when** the window is committed as a measurement, and the warm-up's behaviour on a wide
kernel is either shown adequate or changed and measured again.
### Item 71. Whether the first grouping should close groups on the cost model's prediction

*Added 30 September 2026 from VARKA-200's admission check (`VARKA-200.md` 3), which VARKA-199 had left the decision to.*

*Moved into milestone 6 on 2 October 2026, on the owner's decision: VARKA-236 answers it, since a
shape builds once only where the prediction closes its groups (`VARKA-236.md` 3.5).*

*3 October 2026: the second question is answered in `VARKA-236.md` 9.1 - under `planSize` an
output that adds no node counts toward the width the call-site budget exempts, so the group closes
before it rather than being split after the build. The first, run time, is VARKA-236's benchmark
section; the default follows its runner run (step 3).*

*Answered, 3 October 2026: on by default, under the plan. On a runner and on the laptop the
planned grouping - the prediction closing groups at the budgets less the fit's margins - ran
within the control's spread of the weights' on the four families the prediction regroups, where
the prediction without the margins filled a method of sixty-four cheap tails to the budget and ran
thirteen times slower on the runner (`VARKA-236.md` 9.3). The prediction ships with the plan,
and neither alone.*

`VarkaEmitOptions.predictGrouping` (VARKA-199) makes the first grouping close a group where the
fitted cost model predicts that the next output would put a method over the byte budget or the
call-site budget, so a shape the measurement would otherwise split builds once. It is off by
default. VARKA-200 found the greedy grouping with the prediction within 0.12% of the best
partition's ops on every family, so the exact partition it builds does not decide this; what is
not measured is run time. The prediction changes which outputs share a method on
the shapes where the measurement would have halved a group - the cheap tails and about a tenth
of the wide shapes - and a group closed earlier by prediction is not the group the halving would
have made. The check also found one shape where the prediction misses: an output that adds no
node to its group joins it whatever the budgets say, since it costs the group nothing but a
store, and that seventh output takes a group past the six-output exemption from the call-site
budget with its predicted call sites already over it, so the class is built twice.

**What to do.** A section of `VarkaWideKernelBenchmark` over the cheap tails and the wide
shapes that the two groupings split differently, predicted and not, at both bodies - the section
VARKA-200's `exactGrouping` is measured in, since both are questions about the first grouping;
and a decision on the duplicate output - whether one that adds nothing should count toward a
group's width for the call-site exemption - read off the same run. The default follows the
numbers.

**Done when** the section's results are committed and the default is set, either way, with the
reason.

### Item 72. Regenerate one benchmark section, not the whole file

*Added 30 September 2026 from the review of size control after VARKA-190 step 2 (#529); the owner
postponed it to this milestone.*

A runner regeneration of a benchmark class rewrites its whole results file on whichever CPU the
pool assigns, so a PR that adds one section replaces every other section's numbers with that
machine's. It happened on 30 September 2026: VARKA-200's run on an EPYC 7763 rewrote
`VarkaWideKernelBenchmark`'s VARKA-190 sections, measured on an EPYC 9V45, and they were spliced
back by hand; the run for VARKA-190 step 2 regenerates the whole file again. Each section already
names its CPU, so the file can hold several machines; what it cannot do is keep them.

**What to do.** A section filter that the benchmark classes take as an argument and the benchmark
workflow passes through, so that a run regenerates only the sections a PR adds or changes and
splices them into the committed file; or one results file per section. Either keeps each
section's machine its own and ends the hand splicing.

**Done when** a runner run of one section leaves every other section of its file byte for byte as
committed.

### Item 73. A default switcher for a new environment

*Added 30 September 2026 on the owner's proposal, in place of retiring options once they win:
many winners depend on the JDK and the machine, so they are measured where the code runs
instead.*

Several of `VarkaEmitOptions`' defaults were decided by a measurement on one machine and one JDK,
and some are known to move with either. The 64-bit division's second lowering exists because the
long-to-double converts do not intrinsify under `-XX:UseAVX=2` (VARKA-88); the 512-bit datapath
ratio read 1.99 on an EPYC 9V45 and 1.33 to 1.36 on Intel Xeons with the same flags (VARKA-62); C1's
call-site limit was read on JDK 25 at particular species (VARKA-209, item 61). The losing arms are
all kept and differentially tested, so a machine where another arm wins can use it without any
answer changing - but nothing today measures that machine.

**What to do.** A helper that runs in the new environment, measures the arms of every
environment-dependent option, and writes a profile. It runs a minimal set, not the benchmark
classes: per option, one small kernel that exercises the choice, taken from the A/B case that
decided it, so a whole run takes minutes where a benchmark regeneration takes hours.

* *Which options.* The plan classifies all the components: environment-dependent choices, which
  the helper measures (the division lowerings, `useAVX`, `floorMod7`, `mulHiDivide`, the validity
  forms, `narrowHalfSpecies` among them), structural ones, fixed, and test hooks, never. The
  call-site budget is calibrated by VARKA-209's probe, which answers item 61's question of whether
  C1's limit travels.
* *The decision.* Each arm is timed interleaved with the default's, several times, and switched
  only when its win is outside the spread the helper measures between repeats of the same arm;
  an inconclusive option keeps the default. The profile records each switch with its numbers and
  the environment's fingerprint: JDK, CPU model, `UseAVX` level, preferred vector width.
* *Not the defaults.* `VarkaEmitOptions.DEFAULTS` stays fixed: its documentation of `useAVX`
  records why a host-dependent default would make the committed shape hashes and emitted bytes
  describe one machine and fail on another. A profile is a session setting, its string surface a
  conf key, bound once into the typed options at the moment the `useAVX` level is applied today.
  Its switches render in the shape key as non-defaults, so every executor of a session emits the
  same class names.
* *Safety.* Every arm is already differentially tested in the suites. Before writing the
  profile, the helper checks each kernel it measured against the reference evaluator under the
  profile, which is the minimal check that the environment runs the switched arms as the suites
  do.

**Done when** a run takes under ten minutes on a four-core runner; the helper has written and
committed profiles for the laptop (256-bit datapath) and the EPYC 9V45 runner (512-bit) with their
measurements; a session under each profile answers the differential suites once, as the helper's
own acceptance; and the record says which options switched on which machine - or that none did,
which is a finding too.

### Item 74. Refactor the compiler's untidiest code

*Added 30 September 2026 on the owner's decision, from a review of the code after VARKA-190 step
2.*

Seven places, each a change of structure with no emitted byte moved, so `emitted_bytes.json` is
the proof:

1. **`VarkaEmitOptions`.** Thirty-nine switches in one positional record: a new option touches
   about nine places, and the defaults are a list of bare booleans. Build the defaults by name,
   and derive `canonical()`, the bytes suite's option inventory and the IR fuzzer's draws from
   one table of options.
2. **The size loop in `VarkaLoopEmitter.emit`.** About eight pieces of mutable state and a chain
   of fallbacks whose order matters. VARKA-236 put a plan in front of it and kept it, unchanged,
   as the last resort (`VARKA-236.md` 9.1); restructuring it is still this item's.
3. **`VarkaBodyEmitter.emitBody`.** One 372-line method for three roles, both bodies and both
   driver forms, the table driver threading through the unrolled driver's numbered steps as
   guards. Split it into driver, loop and epilogue emitters sharing the prologue helpers.
4. **`VarkaExpressionCompiler`.** 1346 lines of Scala doing classification, size admission,
   bisection, several kernels and node compilation, with triples for results and shared tables
   rolled back by hand. Port it to Java with a result type, the size admission apart from node
   compilation.
5. **`VarkaEvaluatorBase`.** 1079 lines holding the runner, the batch ledger, scratch, warm-up,
   fallback accounting and class dumping, four of which VARKA-190's further kernels needed hooks
   into. Split it into components.
6. **Method names as strings.** Names such as `loopDense` and `stageDense` are matched by prefix
   in about a dozen places in main code and many in tests. One naming class owns them.
7. **Comments that narrate history.** Notes on a change's history belong in the plans; the
   comments are rewritten to explain the code as it is, for a new reader.

**Done when** each of 1 and 3 to 7 has landed with `emitted_bytes.json` unchanged and the Varka
suites passing, one PR per item, in that order of value.

### Item 75. A kernel for an output of any size: a spill inside the output

*Added 1 October 2026 on the owner's decision, reviewing the second milestone 6 post.*

The one case Varka's size control hands back to Spark: a single output whose loop method is over
the byte budget when it is the only output of its group, so the regroup has nothing left to
split. Today it is declined at plan time with its reason, and Spark's row path computes that
entry (`VARKA-169.md`), because the emitter never splits inside an output: an output is fused
so that its intermediates stay in registers, and a call in the middle of it would spill them.

**How rare it is, and why that will not last.** No frequency is on record. On the current
surface the case needs about twenty calendar-heavy calls or a few hundred light operations in one
expression - the reproducer is a balanced `greatest` over thirty-two `add_months`, 63 operations
and a 23,505-byte loop method - and no method in the 350,384 of Spark's own suites is that wide.
The wide single expressions people write are predicates and conditionals: the predicates Varka
already serves itself (the range set and the split predicate, `VARKA-172.md`), and the
conditionals are item 55, after which a hundred-branch `CASE WHEN` over an int is one output of
hundreds of operations. The owner's rule settles it either way: Varka is to replace the Catalyst
generator, so no case may stay handed back; "rare" is not a reason, only a priority.

**The design.** Split inside the output at a spill point: the output's tree is cut where its live
values are fewest, the subtree below the cut is emitted as a loop method of its own that writes
its value to a scratch column, and the rest reads it back. One store and one load per spill per
row - what an interpreted vector engine pays at every node (vecruntime, about 58 ns a row an
entry, `VARKA-202.md`), paid here at one node. The cut is chosen from the cost model's
predicted bytes (VARKA-199) so the first build fits, and the measurement after the build stays the
last word. The scratch lives with the kernel's other per-batch scratch (item 68 decides its
lifetime). Several spills make a chain of stages inside one output, as the split driver makes
stages of groups.

**Done when** the thirty-two-`add_months` output fuses with every method under the budget and
answers as the row engine does; a benchmark prices it against the row path it displaces and
against one spill's cost per row; and the decline for size is unreachable from any projection,
so that every projection either fuses whole or declines for a reason other than size. Size:
medium.

### Item 76. The CI queue as a workflow on the base repository

*Added 1 October 2026 from `VARKA-227.md` 3, when row 227 closed on what it built.*

The queue's dispatcher is a process on the owner's laptop, `dev/varka_ci_queue.sh run
--while-open`, and it stops when the laptop does: on 28 September it slept through a run and
the queue lost the day. The design that removes that, as `VARKA-227.md` 3 lays it out: a
workflow on `vecbricks/varka`, on a five-minute cron and `workflow_dispatch`, with no queue
file - every open pull request whose head has no passed Build and is not covered by the
docs-only rule is the queue, in number order, and a label such as `ci-hold` takes one out;
each tick waits on the first PR's run if one is in progress, cancels another's, reruns the
first's newest run when none is, and writes the PR's check itself when a run completes.
It needs what the base repository's token cannot do, cancelling and rerunning runs on
`MaxGekk/spark`: a fine-grained personal access token on the fork with actions read and
write, stored as a secret of `vecbricks/varka`. **The decision it needs** is the owner's,
whether to create that token; without it the item does not start.

*A finding from VARKA-225's readings, 1 October 2026.* The lint job waits for the base image
build, so on a documents-only pull request the critical path is that build, 16 minutes on a
cache miss, in front of a lint job of 4. Whether the lint job needs the image at all, or the
image can be cached across the docs-only runs, is a question for whoever takes this item.
**Done when** a push to any open pull request reaches a Build verdict on the fork and a
synced check on the pull request with no process running on a laptop, and `hold` and
`drop` are gone from `dev/varka_ci_queue.sh`. Size: medium.

*2 October 2026, for milestone 7's VARKA-255 (`m7/PLAN.md` 2.4): the token is not
needed and the owner declined it.* A repository secret is readable by any workflow on any branch
of the repository holding it, and Actions write on the fork can dispatch workflows that push
commits. Each repository acts on itself instead: the queue runs on the fork with its own
`GITHUB_TOKEN`, and the check sync on the base repository with its own; both read the other's
public state without a credential.

### Item 77. The warm-up's verdict under a slow compile queue

*Added 2 October 2026 from `VARKA-233.md` 13.7, after #541's Build failed on it.*

`VarkaKernelWarmup` releases a shape that has no verdict sixty seconds after its warm-up was
queued (`DEADLINE_SECONDS`), and checks that deadline after each probe. On a CI runner, fifty
minutes into a test JVM, the projection of `VarkaWarmupEndToEndSuite` was released with its last
probe at 20,720 bytes against a first of 5,809,968 - compiled, and one clean probe short of the two
the verdict needs. On the laptop the same suite in fresh JVMs never came within twenty times the
deadline, even with twice as many busy processes as hardware threads (606 runs, the slowest
warm-up 3.11 seconds), and neither did it in one JVM behind four heavy suites pinned to four
cores, with forty methods in C2's queue (`VARKA-233.md` 13.8); what CI had that these runs
did not is not known. A released shape serves its batches on the row path for good,
so on a long-lived executor - the case the warm-up exists for - the same backlog costs a user the
compiled kernel.

Two changes, both in `VarkaKernelWarmup.run`: at the deadline, a shape whose last probe was clean
gets the probes it still needs before it is judged; and the deadline becomes a deadline on progress
rather than on time - released when the probes' allocation has stopped falling for a stretch, not
when sixty seconds have passed while it falls. And, since a backlog of forty methods in C2's queue
did not reproduce it, the cause still to find: a CI run of the sql module with the warm-up's probes
and C2's queue logged around the suite.

**Done when** a logged CI run shows what held the compile, the two changes are
in with a test that holds a warm-up behind a stalled compile queue and expects `COMPILED`, and
`VarkaWarmupEndToEndSuite` passes in a full CI run of the sql module. Size: small.

*Investigated 6 October 2026.* The suite's first projection test failed three more CI runs in two
days: #631's first run, and #644's first run and its rerun, each passing on another rerun or on
the next commit, and one of #644's failures on a commit whose code had passed. The CI log names
the test and no assertion, so which of two failures it was is not known; the first of them is the
one above, and the second is the test's own. The test asserts that all four batches of the first
query take the row path (`numVarkaBatches === 0`), which holds only while the warm-up outlasts the
first query's last batch. A warm-up that finishes sooner is the compile done early and the kernel
serving the batches after it, which is right, so a failure there is the test's race and not the
product's. Twenty runs of CI's SQL step under CI's conditions (`VarkaWarmupCiLike-laptop-results.txt`)
failed none: the projection's warm-up took 686 to 2868 ms, under a twentieth of the deadline at
worst, and finished 57 ms to some seconds after the first query's check ended, a margin the first
query's comparison of its answers makes look smaller than it is. So the deadline is far from the
runs that pass and the race's margin is not known to be wide, and the next CI failure says which:
`VarkaWarmupEndToEndSuite` now fails with the batch counters, how long the first query took and
every warm-up's outcome, and `dev/varka_matrix.sh`'s report prints the message lines under a
failure. The two changes above stay as written for the deadline; if the counters show a kernel
serving a later batch, the first-run assertion becomes `numWarmupBatches + numVarkaBatches ===
numBatches` with the claiming batch on the row path.

*Moved into `m8/PLAN.md` row 383, 16 October 2026 (owner's decision).* The suite failed on two pull
requests that day with `RELEASED did not equal COMPILED`, the same shape both times
(`shapeHash=wd36813e98d5e22ac`, `calls=108464`, `runNanos=1201511680`, and `calls=109608`,
`runNanos=1201138469`, as the failures were reported to the planning session). The planning
session's first reading was that the shape was released about one second into its warm-up, nowhere
near this item's
deadline, and that it shares the cause `m7/VARKA-257.md` 9.2 found for long-lane kernels after a
kernel history (on PR #873, not yet merged): compiled, with C2 code in use for every loop method,
and still allocating. So the item goes to row 383, whose reproduction on an idle runner covers
it, and whose done-when includes this item's last clause, `VarkaWarmupEndToEndSuite` passing in a
full CI run of the sql module.

*A check of the call counts against the code, the same day.* `VarkaKernelWarmup.run` at
`8d0c3d4953b` spins in blocks of 64 calls and a probe of 4 until 16,000 calls (16,048 after 236
blocks), then pauses 5 ms (`PACE_MILLIS`) before each further probe of 4. 108464 calls is 23,104
paced probes and 109608 is 23,390, so each warm-up ran at least 115 s, which is the suite's 120 s
deadline (it raises the production sixty), not one second. The `runNanos` figures read as
hundredths of that (`1201511680` against about 120,151,168,000 ns), so they were most likely
transcribed two digits short. If so, both were deadline releases after some 23,000 probes that
never came clean twice in a row, which is 257's cause (compiled and still allocating, released at
the deadline) and also this item's framing; the early exits (a first probe within its allowance,
at 68 calls; the shape leaving the cache; the kernel throwing) do not fit the counts. The CI logs'
`stopped its warm-up after ... ms` line names the exit and settles it; reading it is row 383's
first check. What changes for this item either way: the progress deadline proposed above would
not keep a shape whose probes never stop allocating, so its two changes wait for 383's cause.
The text above stays as the record of what was believed before.

*Settled from the CI log, the same day.* The failed job's own log (fork run 38912533464, `sql -
other tests`) prints the outcome in full: `runNanos=120151168042`, `firstProbeBytes=7915632`,
`lastProbeBytes=197328`, and "the first run took 508 ms". The `runNanos` the planning session read
was the failure annotation's text cut off, not a transcription slip. So it was a release at the
suite's 120 s deadline, with the last probe still allocating: 257's cause, and row 383's first
check is done.

### Item 78. A post for Spark users: how Spark compiles a query, and why it compiles it again

*Added 2 October 2026 on the owner's decision, from the post proposals made after VARKA-233's
draft: this post next, paired with item 79, and item 80 between the big posts.*

The reader runs Spark and has read the first three posts; the question is what happens between
the plan and the running code, and what it costs them. **The pipeline**, as master's source has
it: each whole-stage codegen stage becomes one Java source string; the driver compiles it with
Janino once, to check that it compiles and to read its methods' sizes - where the 64 KB fallback
and the 8000-byte check of the first and third posts are decided; the source travels to the
executors inside the stage's task binary (an internal setting since 4.0.0,
`spark.sql.codegen.broadcastCleanedSourceThreshold`, can broadcast it separately, and is off by
default), which is why the 3,000-branch stage of VARKA-233 logged `Broadcasting large task binary
with size 1071.4 KiB`; each executor compiles it again, through a per-JVM cache of generated
classes keyed by the source text, `spark.sql.codegen.cache.maxEntries`, 100 by default; and then
HotSpot runs it interpreted, then C1's code, then C2's, the wait VARKA-233 measured.

**The hook**, from a check on stock 4.2.0 on the laptop, not yet committed: because the cache key
is the source text, and integer, long, date, timestamp, float and double literals are written
into the source while strings, decimals and binaries are passed as references, `WHERE id = 6`
after `WHERE id = 5` compiled two new classes, and `WHERE s = 'b'` after `WHERE s = 'a'` none;
a new date compiled two, and so did a new value of a named parameter, `:p` - Spark binds the
parameter as a literal. A dashboard with a date filter compiles every query anew, on the driver
and on every executor, and each new class starts over in C1.

**To measure**, registered with predictions in the task's plan before any runs: Janino's compile
time against a stage's size; the compiles per executor on a small cluster (`local-cluster`); a
short query's latency with a new literal against a repeated one, where compiling may be most of
it; what happens past the cache's 100 entries; and whether passing those literals as references,
as strings already are, would be worth proposing upstream.

**Done when** the literal check and every other snippet run on stock Spark with their runner
outputs committed, the measurements are committed with provenance and their predictions scored,
and the post is published with every number tracing under `dev/varka_quote_check.py`. Size:
medium.

### Item 79. Its companion for Spark and JVM developers: bytecode without source

*Added 2 October 2026 with item 78, as its pair: published with it or right after, each linking
the other, as VARKA-210's and VARKA-181's posts were.*

Spark writes Java and has Janino parse and compile it; Varka emits bytecode directly with the
JDK's Class-File API (final since JDK 24). The post is about what that changes for a query
engine: no source to build or parse, every method's size known before the class is loaded - the
size control the second milestone 6 post described - and what an emitted class costs against a
compiled one. **To measure:** emission against Janino's compile of the same kernels, from the same
expression list; the timings in `VARKA-12.md` and `VARKA-14.md` include the kernels'
compute, so they do not answer it, and a new benchmark does. **Done when** that benchmark is
committed with its provenance and the post is published beside item 78's. Size: medium.

### Item 80. A reference post: Spark's code generator by the numbers

*Added 2 October 2026 with items 78 and 79, to go out between the big posts.*

One page of the numbers that decide what Spark compiles and how well, each with what happens past
it, how you would see it and which setting moves it: 100 fields (`spark.sql.codegen.maxFields`);
1024 characters of source, past which Spark splits code into methods
(`spark.sql.codegen.methodSplitThreshold`); 255 parameter slots; 8000 bytes twice, HotSpot's limit
for compiling a method and C2's budget for inlining into one; 65,535 bytes of a method;
`spark.sql.codegen.hugeMethodLimit`; the 100 entries of the codegen cache; and the generated fast
hash map's capacity (`spark.sql.codegen.aggregate.fastHashMap.capacityBit`, 16). Most of it is in
the record already - the first and third posts, VARKA-188's census and VARKA-233's measurements -
and each number is checked against 4.2.0's source or a stock run before it is printed. **Done
when** the post is published with every number tracing. Size: small.

### Item 81. Moved from milestone 6 on 2 October 2026

The review of milestone 6's open rows before its close read each against the milestone's
done-when list (`m6/PLAN.md` 1.3) and its size-control rows, the goal the owner set on
30 September. Thirteen open rows bore on neither, and moved here on the owner's decision the same
day, on the precedent of items 15 and 39: text and task numbers unchanged, each row still in
`m6/PLAN.md` with a note at its head and under its design section's heading where it has
one, so every citation resolves. Row 182 was this catalogue's item 8 and simply returns. None is
ordered against this milestone's spine; each re-enters with its own argument, and the reason it
left is the start of that argument.

| task | what it is | where its design is | why it left milestone 6 |
| ---: | :--- | :--- | :--- |
| 180 | Promotion, continuously | `m6/PLAN.md` 2.9 | a cadence rather than a task the milestone could close - the cross-posts, a findings post every two weeks, a living benchmark page - carried as the owner decided on 1 October |
| 182 | Extend Spark's own benchmarks, not only ours | item 8 | it was item 8, and returns to it |
| 207 | Several accumulators in the range set's loop | `VARKA-172.md` | a measured micro-optimisation of the range-set kernel, on neither the done-when list nor the size-control rows |
| 208 | One comparison per range | `VARKA-172.md` | the same |
| 213 | The warm-up chooses which of a kernel's drivers to compile from statistics | `VARKA-212.md` | a refinement of the warm-up, on neither list |
| 214 | Port `VarkaTimeCompiler` to Java | `VARKA-175.md` | the rest of the Java port, mechanical and meant for an agent |
| 215 | Port `VarkaConditionCompiler` to Java | `VARKA-175.md` | the same |
| 216 | Port `VarkaChronoCompiler` to Java | `VARKA-175.md` | the same |
| 217 | Port the compiler's facade, `VarkaExpressionCompiler`, to Java | `VARKA-175.md` | the facade, which follows 214 to 216 |
| 218 | Why the loop predicate cycles, and short calls cure it | `VARKA-189.md`, `VARKA-209.md` | optional research |
| 222 | Structural hashing of IR nodes on every map lookup | the row | a compile-time cost, not a size-control row |
| 224 | Benchmarks and tools in Java | `VARKA-191.md` | the Java port of the harness adapter and `VarkaEmitDump`, which goes with 214 to 217 |
| 231 | The other row loops read each column through the batch's vectors | `VARKA-228.md` | the fallback path's row loops, on neither list |

### Item 82. From milestone 7's paper reading: work for later milestones

*Added on 3 October 2026, from reading the fifteen papers of `m7/READING.md` section 11;
what serves milestone 7's goal became its rows 273 to 281, and this is the rest.*

* **TLP's aggregate, GROUP BY, DISTINCT and HAVING oracles** (Rigger and Su, OOPSLA 2020,
  pp. 9-12), for items 4 and 5's aggregates and item 3's grouping: a partition's partial results
  recombined must equal the whole, the contract a kernel's partial-and-merge has to keep, with
  DuckDB's partial-SUM overflow and MIN sentinel the bug classes to expect (pp. 11-12, 15); under
  ANSI a partition's SUM can overflow where the total does not.
* **NaN, both zeros and infinities, with both forms of NOT**, when item 35's double lane lands:
  IEEE vector comparisons answer false on NaN where Spark orders NaN highest, and a NOT compiled as
  a swap of the result mask is consistently wrong in a way the partition oracle passes (p. 25).
* **The `<=>` partition** as the differential for item 34's null-safe equality.
* **`floorMod7` in five operations instead of twelve** under a range bound, by Lemire, Kaser and
  Kurz's direct remainder (Theorem 1, p. 6), and a divide-free `remainderOfSixty`
  (`x < 86400`, c = 139811, F = 23); and a long-lane `BoundedDivide` for dividends below 2^31,
  where Granlund and Montgomery's existence argument (p. 4) guarantees a multiplier.
* **`DOUBLE_RECIP` by one biased reciprocal**, fl((1 + 2^-51) / d), in place of its per-divisor
  deny-list, if row 248 keeps the option (Granlund and Montgomery (7.1), p. 7).
* **Lane-level validation of every emitted kernel**, Alive2's per-function sweep (47 bugs, p. 1)
  at 23,000 lines and hours of solving (pp. 9-10), which item 58 keeps out of milestone 7; and
  Alive-style proofs of item 11's conditional rewrites (`PLAN_EGRAPH_PORT.md`).
* **Every compiled-or-interpreted combination of a kernel's methods through WhiteBox**, Artemis's
  ideal (p. 4), and trace coverage read from the compilation log (p. 11).
* **Mutation runs on each pull request's changed lines**, with one survivor per line shown in
  review (Petrovic and Ivankovic, pp. 2-3), once milestone 8 adds code rather than moving it.
* **NullAway's nullability for generics**, which the paper lacks (p. 6).
* **Catalyst expressions enumerated through the compiler** and compared with vanilla Spark, which
  would keep the compiler's admission and the emitter's shape rules in step mechanically; and
  pruning row 269's enumeration by the emitter's record, to reach size 6.

### Item 83. `WHERE d < d2` counted lost 16% between two surface regenerations

*Recorded 5 October 2026, from the regeneration of the date surface on the `varka-m6` tag
(`751def147b0`), at the owner's request.*

**The number.** On the laptop, at 1e9 rows, the Varka arm's `WHERE d < d2`, counted, fell from
88.1 M rows/s in the file committed on 13 September (`fc6a80fa5ed`) to 74.2 on the milestone 6
build, -15.8%, so the row went from 0.80x to 0.70x against stock 4.2.0. Two more counted rows
moved the same way by less, `WHERE d BETWEEN ...` (265.1 to 250.1, -5.7%) and `WHERE d IS NOT
NULL` (85.7 to 80.7, -5.8%), while every columnar-consumer row moved up, `WHERE d < d2` from
91.7 to 554.2.

**What is not yet known.** The fork's engine-off arm fell on the same row too, from 114.9 to
106.0 (-7.7%), so up to half of the loss may be the machine or the fork's row engine rather
than Varka. Each figure is one run.

**The work.** First separate the two: rerun the counted rows alone (`--only`) on both commits,
Varka on and off, several times each, under the same machine state. If Varka's share stands,
bisect the commits between them on that row. Item 13 is why counted rows sit near the
read-back floor at all; this item is only why one of them moved, and it may land as a fix, as a
cost accepted with its reason, or as noise shown to be noise. Done when the cause is named, and
the README's row is requoted if it moves.

### Item 84. Compile thresholds lowered for the kernel classes alone, on top of the warm-up

*Recorded 5 October 2026, at the owner's request, from a reading of JEP 515.*

**The idea.** One executor JVM option that scales HotSpot's compile thresholds for the emitted
kernel classes and nothing else:
`-XX:CompileCommand=CompileThresholdScaling,org.apache.spark.sql.varka.execution.VarkaFusedProjection_*::*,0.1`.
VARKA-212 rejected scaling the thresholds for the whole JVM - every method compiled sooner, the
compiles competed for the cores, and a new shape's first query got slower (`VARKA-212.md` 9.1) -
and named this per-class form only as a deployment note, never measured. Scaled to the kernels
alone, the competition is gone, and what is left to win is the part of the warm-up spent crossing
the thresholds: each kernel method needs about 5,000 of the warm-up's short calls before its C2
compile is queued, where the verdict lands after about 13,000 (`VarkaColdStartBenchmark` at 16
entries). At 0.1 the queueing comes after about 500. The warm-up's verdict takes 0.8 to 1.1 s at
16 entries and 6.3 to 6.8 s at 100 (`VARKA-212.md` 10.5); C2's time per method, about 0.4 s,
dominates at the wide shapes and this cannot touch it, so the gain is expected largest at small
shapes. It would also help a session with the warm-up off, whose kernels start the climb to C2
about a hundred batches late under the C1 exclusion (`VARKA-212.md` 10.6).

**The work.** The cold-start benchmark's warm-up arm with and without the option, at 16, 54 and
100 entries, on a quiet machine: the verdict times, and the first and second runs to show nothing
gets worse. If the verdict is at least a fifth faster at 16 entries with no regression, the option
becomes a documented executor setting - it cannot be set from inside Varka, since a compiler
directive, the runtime route `VarkaKernelCompileDirective` uses, rejects it ("No such key:
'CompileThresholdScaling'", JDK 25.0.4); otherwise the result is recorded beside VARKA-212's.

**Not this item.** JEP 515's ahead-of-time method profiles: on JDK 25.0.4,
`--add-modules jdk.incubator.vector` turns off AOT class linking and profiling altogether, and
the kernels, defined by Varka's own class loader, are outside the AOT cache in any case
(`sql/varka/skills/the-jit.md`).

### Item 85. jegg tried on the real IR, and the steps that go deeper

*Recorded 6 October 2026, at the owner's request, from `VarkaEgraphProbe` run against jegg
0.1.0 and from the owner's questions on how deep the integration could go. It takes up item 11's
"what it needs first" and turns its design inputs into gates.*

**What was tried.** jegg 0.1.0, built from jegg's `main` into a local repository (it is not on
Maven Central until the owner publishes it), run against `VarkaVectorIR` as it stands, with no
change to the IR. One generic e-node holds an IR record's class, its non-child components as the
payload and its children as class ids, and a `TreeBridge` reads that split off the record
components by reflection, so any of the 37 node kinds goes in and out by the same path; the
probe's sample covers nine of them. The probe is
`VarkaEgraphProbe` in `sql/catalyst/src/test`, on the branch `varka-jegg-0-1-0`, not merged: its
dependency does not resolve until the release. The reflection bridge is the probe's, not a
proposal; it reads components on every node, and a client would build one lambda per kind.

**What passed.** Seven trees, `InRanges`, `IfElse` and `TruncDate` among them, come out equal and
are found by `lookupTree`. A rule matching `IntArith(ADD, ?mode, x, y)` for any overflow mode
commutes it and carries the mode, so a `WRAP` sum and a `FAIL` sum never share a class; a rule
whose right-hand side read a mode its left side never bound was refused when it was built.
`date_add(date_add(d, a), b)` folds to `date_add(d, a + b)` under `WRAP`, where int addition wraps
in both, and extracts as a tree the IR's own constructors accept. `Year` and `Month` of one
shifted date extract through `extractAll` with the shared `AddDays` paid once, and a client score
over a whole selection runs. The probe compiles with `-Xlint:all` and runs without JSpecify.

**What it showed, for jegg.** No change to jegg's API was needed. Three things are on jegg's
side: a one-class e-node cannot name `Head.type()`, so a payload-binding head scans every class
(a record per kind avoids it); `Pattern.binding` wants a node class, so a generic node needs a
hand-written `Head`; and `CostFunction.nodeCost` sees one node and not its children's facts,
while Varka's costs depend on them (a scalar over slots is hoisted, a value constant for the
batch is free). The third blocks steps 3 and 4 below.

**The steps, shallow to deep.** Each gates the next, and none needs an IR change before step 4.

1. *The corpus measurement item 11 asks for, with jegg doing the rewriting.* Take the shapes of
   `VarkaEmitCostCorpus` and the TPC queries through the compiler, write the compiler's own arms
   as rules, extract under the priced `VarkaEmitCost`, and report for each shape the bytes and
   call sites of the extracted plan against the emitted one, and how many shapes merge under
   canonical forms. This replaces item 11's "one script" and is the number its decision rests on.
   Prediction, a guess scored when it runs: algebra alone changes the cost of under one shape in
   ten, and the larger gap is in grouping, step 2.
2. *Output grouping as extraction, VARKA-58's question.* `extractAll` scores a whole selection
   through a client function, so `VarkaEmitCost`'s bytes and call sites can replace
   `GROUP_BUDGET` as the thing that decides what shares a method. Gate: the order the selection
   gives for shared against split agrees with the measured order on VARKA-58's pair (0.58x) and
   on the held-out shapes of `VarkaEmitCostAudit`.
3. *Analyses that sharpen as equalities are found.* `VarkaRangeAnalysis` answers a query that
   carries the kind, days or int, down from the consumer, because the IR says only the lane; an
   e-class analysis is bottom-up, so the kind has to be on the value, item 11's first design
   input. Then equal forms' ranges intersect, and the two decisions the compiler takes from
   ranges, whether a calendar node's per-lane range check can come off and whether a checked int
   operation's overflow check can, are read off a fact that tightens with every equality found.
   The same facts feed a choice the code already names: `BoundedDivide` costs two lane
   operations where `ConstDivide` costs seven, and its bound is proved structurally or by a
   `GuardedRange` below it. That guard declines the batch to the row engine, so it is a priced
   option and never a free rewrite.
4. *Lowerings as alternatives in one class.* The division and calendar lowerings stay as
   candidate generators and the extractor chooses by a cost table keyed by operation,
   representation and width. Needs the representation on IR values.
5. *Physical forms as members of an e-class*, `yyyymmdd` the first case, probed first with
   e-nodes beside the IR and the existing prices.
6. *Shape-cache keys from a canonical form*, so equivalent queries share a kernel. There is no
   corpus of query shapes to measure the hit rate on yet (`sql/varka/traffic` holds repository
   statistics, not queries), so the corpus comes first.

**Where the nodes live.** The owner proposed holding the IR's nodes as rows of flat arrays inside
jegg, in off-heap arenas allocated once before planning and released after, with analyses, costs
and dynamic rewrites reading rows through accessors instead of records. It is jegg issue #92,
with a profile of jegg's `main` (a profile, not a committed benchmark), the pros and cons, a
staged plan, predictions and a gate. What matters here: the collector is not the payoff, since
GC time was negligible in every profiled run and a flat store gets the same from plain `int[]`;
the payoff is memory per node, the hashing and building share of rebuild and apply, and, off
heap, alignment and reuse. Three things would be Varka's to decide. First, the memory is
Varka's to supply. Compilation runs once per shape and the result is cached, and whether a task
allocator is in reach where it runs is the first thing to check. The safe default is Varka's own
arena, as the warm-up's is (`VarkaKernelWarmup`), confined to the compiling thread, 64-byte
aligned like `VarkaScratch`, and closed after extraction; whether it counts against Spark's
off-heap budget is the owner's call. Second, analyses and costs over rows lose the exhaustive
`switch` over the sealed IR, so the IR would need an opcode with accessors for them. Third,
Varka's graphs are expected to be small, a projection of ten thousand nodes being the
benchmark's size, which weakens the memory argument; the cold first compile, unmeasured, is what
counts, so a cold-start measurement gates it.

**The storage spike.** *Added 6 October 2026, at the owner's request, from a probe of Project
Valhalla's value classes and of the foreign-memory API.* The storage question above is a
measurement, and it needs neither jegg nor Maven Central, so it can run first. Two things the
probe settled change what it compares.

*Value classes do not flatten a tree.* A node whose children are references to other nodes stays a
graph of pointers whether it is a record or a value record; what a value class can flatten is an
array of small rows. The probe ran the early-access build `27-jep401ea3+1-1` of March 2026
(checksum verified; JEP 401 is a preview feature, which the JEP page says is integrated in JDK 28,
and `--enable-preview` is not something Varka's rules allow) and asked the VM, with
`ValueClass.isFlatArray`, which arrays are flat:

| array | flat |
|---|---|
| nullable value record, 7 bytes of payload | yes |
| nullable value record, 8 bytes | no: payload and null flag pass 64 bits |
| nullable value record, 16 bytes | no |
| null-restricted atomic, 16 bytes | no |
| null-restricted non-atomic, 16 bytes | no, silently given an atomic array |
| null-restricted non-atomic, 16 bytes, `@LooselyConsistentValue` | yes |

So a row of the width a node needs is flat only through `jdk.internal` classes and an internal
annotation, and the public preview flattens rows of about 63 bits and less; null-restriction is a
later, separate JEP. The probe is a scratch program, not a committed benchmark; the heap-size
deltas it also printed were noisy and are not evidence.

*Typed flat rows exist today, in final APIs.* A `StructLayout` with named `int` fields, `VarHandle`
accessors from `layout.varHandle(PathElement.groupElement(..))`, and a `MemorySegment` from an
`Arena` give a 16-byte row of opcode, payload and two child ids: off heap, 64-byte aligned, zeroed,
bounds-checked, freed when the arena closes, on JDK 25 with no preview flag and no
`--enable-native-access` (that is needed by `reinterpret`, not by `Arena.allocate`). The same
accessors run over a heap array through `MemorySegment.ofArray`. Run on this machine with a
16-byte row, a read one row past the end throws `IndexOutOfBoundsException` and a heap-backed
segment writes through to its `int[]`. The `VarHandle`s must be `static final` for the JIT to fold
them, so the accessors' cost against plain arrays is part of what is measured.

**The experiment.** Four layouts for the same graphs, in a scratch worktree and not in the
repository, because the fourth needs the preview JDK:

1. Records, today's `VarkaVectorIR`, as the baseline.
2. `int[]` columns, the layout jegg issue #92 proposes: opcode, payload, and child ids each a
   column, indexed by node id.
3. FFM struct rows on JDK 25, as above, off heap and on heap.
4. Value-record rows on the early-access JDK, as the reference for what a later JDK allows,
   including a 63-bit packed row (opcode and up to three child ids in one word, which limits a
   graph to about half a million nodes, ten thousand being the benchmark's size).

The graphs are the real IR's: the shapes of `VarkaEmitCostCorpus` and the TPC queries through the
compiler, and projections built up to ten thousand nodes. Each layout is measured on: build time;
bytes a node; structural hash and equality; one bottom-up analysis, a `dayRange`-like interval
pass; and the cold first run, which the memory argument above says is what counts. Whether a
layout is flat is read from `isFlatArray` or from the layout's own size, never from heap deltas.
Each claim under 1.3x is re-run and compared by minimums, and read against a band, as
`sql/varka/AGENTS.md` asks.

*Predictions, guesses scored when it runs.* A flat layout is at least twice as small a node as a
record, whose header and child references a row does not pay. Its time on a graph of a thousand
nodes or fewer is within 1.3x of the records' either way, because the graphs are small; the gap,
if there is one, opens past that and in hashing and equality, where ids replace a walk. FFM rows
cost more than `int[]` columns only where a `VarHandle` is not folded.

**Gate, from the decision above.** A layout is worth losing the sealed `switch` over the IR for
only if it beats records by 1.3x or more on the cold first compile of a representative projection,
or by a factor that grows with depth on hash and equality; and a layout that is not flat, or that
needs a `jdk.internal` class or the preview, is a finding about a later JDK and not a candidate.
If a layout passes, the next decision is whose schema the rows are: jegg's, generic over opcode,
payload and child ids, with Varka's IR a client of it, or Varka's. **Done when** the table of
layouts against measures exists and the gate's verdict is written.

**Result.** *Added 7 October 2026, from `VARKA-291.md` 9.* The gate's verdict is written. The
collector is not the payoff (over 3,000 builds GC time stayed in the low milliseconds for records,
A and C, and layout A allocates the least heap a build). Memory per node is not either: a record is about 24 bytes, flat
rows are 32 (A and C) or 16 (B), and only a 12-byte packed row, which needs the internal API, is
half of it. What a flat layout gives is analysis 2.8 to 7 times faster than a records pass that
memoizes by identity, a rebuild about twice as fast, and a factor that grows with depth where
records hash structurally. The cold first compile, the number this item said was unmeasured, is
a warm-up cost: FFM rows pay 7 to 13 ms of class initialization and slow interpreted accessors on
a fresh JVM, which a start-up warm-up of a few thousand rounds removes (`VarkaKernelWarmup`
already exists for kernels), and `int[]` columns are ahead after one. Layout C, heap columns
behind one owning class, is the store and A the alternative; Arrow is the wire and the native
boundary; the second question above, whose schema, is open, and the analyses' loss of the
exhaustive `switch` is the cost. The migration itself is this item's, and is not scheduled.

**When.** Step 1 needs only jegg 0.1.0 on Central and can become a task when the owner schedules it;
step 2 follows it. Steps 3 to 5 wait for the representation on IR values and for jegg's cost
function with child facts. The storage spike needs neither jegg nor Central and can run first; the
storage decision waits for its verdict, for jegg's cheaper speed items and for #92's gate. Done when
step 1's table exists and item 11's decision is taken from it.

### Item 86. Tighten the range analysis's `INT` answers

*Moved here on 9 October 2026 from `m4/PLAN.md` section 9's debt register (VARKA-264).*

`VarkaRangeAnalysis` answers every `INT` query with an interval symmetric about zero, so `+` and
`-` bound as the sum of magnitudes even over operands of opposite sign, and `greatest`, `least`
and `if` over ints answer unknown where a hull would be exact. VARKA-84 left it so on purpose: its
contract was that every shape is admitted or declined as before. Closing it is a tightening with
its own before and after: drop the symmetrisation (a literal becomes `[v, v]` under `INT`, a field
`[1, 12]` and not `[-12, 12]`), let the hull nodes hull, and let the coverage table and the
differential say which shapes newly fuse - `greatest(year(d), month(d)) * 5` under ANSI is the one
to watch. The lattice already has the operations; only the transfer functions and the tests move.

### Item 87. Why the week fold costs more than its op count

*Moved here on 9 October 2026 from `m4/PLAN.md` section 9's debt register (VARKA-264).*

`weekofyear` is 64 dense-loop calls against `year`'s prefix plus tail, yet ran at 0.41x of `year`'s
rate at 256 bits and 0.38x at 128 (`VARKA-37.md` 9), a lower share than the extra ops account for.
The same tail shape returns in `yearofweek`. The comparison to make is the dense loop's assembly
(`dev/varka_emit.sh --asm`) for `weekofyear` beside `year`, to see whether the shift's `floorMod7`
scratch or the fold's dependent chain is what the register count does not show. Item 11's
argument for choosing lowerings by cost applies.

### Item 88. The parity harness's streams and where they sit

*Moved here on 9 October 2026 from `m4/PLAN.md` section 9's debt register (VARKA-264).*

At 128 bits the parity file read `next_day(d, k)`'s masked mixed-null row 14.6% above its dense
null-free row although the two loop methods are the same 257 bytes, and a one-buffer probe timed
them within 1%. The likely cause is the harness: the dense arm streams `nfData` beside `kData`
and the masked arm `mxData` beside `kData`, two 80 MB buffers whose relative placement differs.
The experiment is to swap or pad the allocations and re-measure the pair; if the gap follows the
placement, the harness allocates its streams with a fixed stride from then on. It was not re-run
by the sweep that moved it here, and the band files (VARKA-77, 90) mark the rows whose spread
exceeds a move in the meantime.

### Item 89. What Polars adds: ideas for later milestones

*Added on 9 October 2026 from `m7/READING_POLARS.md`, which carries the evidence, the file and line
of each claim and how well it was checked. What serves milestone 7's goal became its row 301 and a
refinement of row 252; this is the rest, grouped by the items it feeds. A bullet becomes a row when
the milestone that builds the thing it informs is planned. Nothing here is a measurement of
Varka: where the reading quotes a speed, it is a source comment in Polars.*

1. **Spark's double comparison, as formulas** (items 35, 82). Polars's total-order kernels give
   Spark's answers for NaN and both zeros: `=` is `(l != l & r != r) | l == r`, `<` is
   `!(l != l | l >= r)`, `<=` is `r != r | l <= r`, `>` and `>=` swap the operands, `!=` negates `=`
   (`polars-compute/src/comparisons/simd.rs:176-252`; Spark's `genEqual` and `compareDoubles`).
   For a constant operand the emitter can do better than Polars: a constant that is not NaN gives
   the bare IEEE compares for `=`, `<` and `<=` and one negation for `>`, `>=` and `!=`; a NaN
   constant gives `isNaN(x)` forms; and NOT becomes plain mask negation, which removes item 82's
   swap hazard. `min` over doubles needs "take b if a is NaN or b < a" where `max` may propagate,
   because Spark's `min` ignores NaN and its `max` does not; a sum starts at `+0.0`.
   **Done when** item 35's first double comparison lands with a table test (NaN, both zeros, both
   infinities, the extremes, one ordinary pair) of every operator against
   `SQLOrderingUtil.compareDoubles`, the constant-specialised forms checked over the same table, and
   `least`, `greatest` and `min` fuzzed over NaN and the two zeros.
2. **One load path for a short record** (items 3, 8). `bytes_eq` reads a value of 8 to 16 bytes as
   two unaligned 8-byte loads, at the start and at `n - 8` (`polars-expr/src/key_rows/layout.rs:
   559-577`): no mask, no byte outside the value, no padding. Windows `[0, 8)` and `[2, 10)` cover
   all of `yyyy-MM-dd`, so the date cast and a `CHAR(n)` compare can share one load, which is what
   item 3's open question asks for. **Done when** a benchmark prices the overlapping loads against a
   padded block load with a scalar tail and against per-row assembly, for `yyyy-MM-dd` and for
   `CHAR(n)` up to 16, on an offsets-plus-bytes vector, and item 3 records the verdict.
3. **Aggregation** (items 4, 5). Spark's variance buffer is `(n, avg, m2)` (corrected in item 5).
   For at most 64 groups, replicate each accumulator across lanes and keep a "group seen" bit mask in
   a register, so that consecutive rows in one group do not chain a store to a load (TPC-H q1)
   (`polars-expr/src/reduce/mod.rs:46,54-136,418-430,552-575`). For the partial phase, a bounded
   table that evicts and emits instead of growing or spilling (`hot_groups/fixed_index_table.rs`);
   this fork's `HashAggregateExec` already allows duplicate partials per key through its adaptive
   pass-through. Multi-column keys packed into fixed-stride words and hashed one column at a time
   (`key_rows/layout.rs:54-125`), with Spark's `NormalizeNaNAndZero` for float keys. **Done when**
   item 4's dense step is built with the replicated accumulators or a measurement says it need not
   be.
4. **The Arrow-native Parquet reader** (the owner's planned reader). Definition levels become the
   Arrow validity bitmap by a copy when the maximum repetition level is 0 and the maximum
   definition level is 1, where Spark writes a byte per row; decode driven by a selection mask that
   skips RLE runs and bit-packed words (Spark's `readNextGroup` unpacks a whole group first) and a
   page with no selected row never decompressed; a predicate evaluated once on the dictionary, with
   pages that cannot match skipped; one explicit Vector API unpack kernel per bit width; a staged
   prefilter planned from measured selectivity. For the writer, a compatibility checklist Polars
   fails: a `created_by` that parquet-mr's `VersionParser` accepts (or BINARY and FLBA statistics are
   ignored), Spark's INT96 default, the footer keys that drive rebase, field ids, decimal
   representations. Tests with Spark's own vectorized reader as the oracle over files with tiny
   pages. **Done when** the reader's plan cites each and records yes or no.
5. **Strings** (items 3, 66). A canonical 16-byte slot for equality, `IN`, hash and group key, with
   the caveat that Spark pads a `CHAR(n)` literal to `n`, so TPC-DS equality is a 50-byte compare
   and the inline path rarely fires; `LIKE '%a%b%'` as a literal chain (two of eight LIKEs in this
   fork's TPC SQL); a code-point count as a byte compare per vector, exact only under an ASCII or
   valid-UTF-8 guard, because Spark never validates UTF-8 and counts a stray continuation byte as one
   character. The fork reads Arrow Utf8View already and nothing writes it; the kernels take
   `VarCharVector`.
6. **Decimal** (items 1, 2). Admit wider types on a runtime bound: if both unscaled operands fit
   `int32` in the batch the long product is exact, which admits TPC-H q6 at the spec's
   `DECIMAL(15,2)` that item 2's static rule refuses; skip the overflow checks the result type
   already proves; compare across scales by `clamp(x, -B, B) * 10^d`; two limbs for `+`, `-` and
   compare above 18 digits. Polars's rules are not Spark's (half-even rounding, precision always
   38): port the primitives, not the rules. Its test grid (scales 0, 1, 6, 18, 37 and 38 cubed against
   `bigdecimal`) is worth importing against Spark's `Decimal`.
7. **Time zones** (item 31). A survey experiment, to be repeated before a design leans on it:
   `LT[i] = T[i] + max(O[i-1], O[i])` is strictly increasing in every zone, and
   `instant = l - O[#{LT <= l}]` matched `LocalDateTime.atZone` over 875,000 gap and overlap points;
   transitions are at least 601,200 s apart, so a bucket of 2^39 microseconds holds at most one; and
   using the batch as the bucket (a scalar lookup, then compare, blend and add) declines only a batch
   that spans two transitions. *Repeated on 25 November 2026 for `m9/PLAN.md` 2.2
   (`sql/varka/spikes/zone-offset/results/facts.txt`): the formula equals `LocalDateTime.atZone` at
   257,568,575 local times around every change of every zone, `LT` rises strictly, and the closest
   two changes are 601,200 s apart. A year of instants in no order spans two changes in every
   batch, so the batch as the bucket declines all of them; milestone 9's row 657 builds the forms
   that do not.*
8. **Kernel experiments to price** (the filter node and the emitter), each an A/B on the idle
   laptop with its verdict recorded, "no" included: compaction for the non-four-byte lanes by 64-bit
   mask word (skip a zero word, copy an all-ones word, walk up to 16 set bits, otherwise store and
   advance); output validity written from a register in 56-bit windows instead of a byte
   read-modify-write; the vector tail as a zero-padded copy through the same body, which deletes the
   epilogue methods and is row 87's alternative; skipping the zero-fill that Arrow-java's
   `allocateNew` does over up to 64 KiB an output; a word-wise `countSet`.
9. **Cuts and pins** (items 75, 28). A min-cut for item 75's spill point, with Polars's objective
   replaced by item 75's (both sides under `GROUP_BUDGET`, duplicated prefixes not free); pin the
   fallback target so that a declining generator cannot be re-entered through the backend it fell
   back to, with a decline-everything test that asserts termination (Polars hit an infinite recursion
   and a SIGSEGV); unset-versus-zero in the fallback counters, and a test that every executed Varka
   node still resolves to its decline reason after each re-plan.
10. **Process** (rows 248, 252, 275). Land row 275's blanket second oracle in the shape of Polars's
    schema check: the check, its opt-out marker, meta-tests and every violator's fix in one pull
    request, with an output-nullability check at the exec nodes; pin the JDK patch in the jobs whose
    results are committed (bands, canary baselines, nightly fuzz verdicts) and bump it in a named task
    that reruns them; when a default flips, keep the old engine as a permanent CI variant.
11. **Guard scoping through `AND` and `OR`** (the emitter). A range guard is scoped only by the arms
    of an `IfElse` (`Analysis.java:409-436`), so a guard in a conjunct condemns lanes a sibling
    conjunct already rejected. A probe on `master` (one hostile row among a hundred ordinary ones, an offset far past the narrowed calendar range) confirmed it: for `WHERE i < 1000 AND year(date_add(d, i)) = 2021` the batch holding the row falls back to the row engine although `i < 1000` rejects the row, as it does for the `OR` form, for the guard as the left operand and with no sibling at all, with equal answers; a projection above a filter, which sees only the selected rows, does not decline. The cost is speed on data with extreme values, not answers. **Done when** the emitter scopes the right operand of
    `AND` by "not known false" on the left and of `OR` by "not known true", with a test that a
    hostile row rejected by the left operand no longer declines the batch, or a recorded reason
    that it cannot.

*Corrections made by this reading* (also noted under the items they correct): item 5's variance
buffer is `(n, avg, m2)`, and item 33's `pmod` takes the divisor's sign only for a positive
divisor.

### Item 90. A model of the Vector API subset Varka emits, for proving its kernels

*Added on 10 October 2026, from the owner's question after VARKA-240: item 58 left the emitter
layer mostly outside a solver's reach because a proof there needs a model of the Vector API, so
can such a model be built, at least for the part of the API Varka emits? A step becomes a row when
a milestone takes the item.*

*Read on 11 October 2026: `READING_LAYOUTS.md` sections 3 and 4 (Necula's translation
validation, against this item's spike).*

**The answer, in short.** Yes, for that part, and as translation validation rather than a proof of
the emitter: each emitted kernel checked against the IR it was emitted from, the way Alive2 checks
each LLVM rewrite (`m7/READING.md` 11). Item 58's "mostly no" was about a general model of the
Vector API and the memory layout. Varka needs a small fixed subset, almost all of it lane-wise, and
can hold its model to the real API the way VARKA-240 holds its prelude to the JVM.

**The subset**, counted from the emitter's call sites on 10 October 2026:

| class | what the emitter calls |
| :--- | :--- |
| `IntVector` | `add`, `sub`, `mul`, `div`, `min`, `max`, `and`, `or`, `compare`, `blend`, `broadcast`, `lanewise`, `fromMemorySegment`, `intoMemorySegment` |
| `LongVector` | `mul`, `and`, `or`, `compare`, `lanewise` |
| `DoubleVector` | `add`, `sub`, `mul`, `div`, `compare`, `lanewise` |
| `VectorMask` | `and`, `or`, `not`, `anyTrue`, `toLong`, `fromLong` |
| `Vector` | `convertShape`, `reinterpretAsLongs`, `reinterpretAsDoubles` |
| `VectorSpecies` | `length`, `loopBound`, `indexInRange` |
| `VarkaVectorSupport`, Varka's own | `ofAddress`, `zero`, `validityBitsAt`, `orValidityBitsAt`, `putValidityWord`, `setValid`, `copyColumnValidity`, `prepareOutputValidity`, `everyOutputReadsAnAllNullColumn` |

Thirty-seven API methods, nine helpers, and fourteen operators: `AND`, `XOR`, `SUB`, `NEG`, `ASHR`,
`LSHR`, `I2L`, `L2I` and the comparisons `EQ`, `LT`, `LE`, `GT`, `GE`, `ULE`. The count is of
literal call sites; the first step checks it against what the parsed classes actually invoke.

**The model.**

* *Lane-wise operations* - the arithmetic, `min`, `max`, the bitwise ones, `lanewise` with its
  operators, `compare` and `blend` - are the scalar Java operator in each lane, which
  `sql/varka/proofs/java.smt2` already states: a vector of N lanes is N terms, a mask N booleans,
  `blend` a choice per lane.
* *Cross-lane operations* are where plumbing bugs live, and get the care: `toLong` and `fromLong`
  pack and unpack lane booleans as bits, `convertShape` takes a part number that selects which
  lanes of the source fill the result, and `reinterpretAs*` re-reads bits. The API's documentation
  specifies each exactly, with a scalar equivalent per operation, and the JDK's Java fallback, which
  runs when C2 does not intrinsify (`m7/READING.md` 11), is an executable reading of the same.
* *Memory* is the input and output buffers of one lane group, little-endian, addressed by the
  group's index. `VarkaVectorSupport`'s helpers are modelled from their own source, over Arrow's
  bit-packed, least-significant-bit-first validity.
* *Doubles* are left out of the first steps. Row 241's spike found that floating-point theory does
  not decide even one division in reasonable time, and stated them over integers instead, rounding
  by the midpoints to a double's neighbours in a named binade (`VARKA-241.md` 2, `jdouble.rne` in
  `java.smt2`); the model's double lanes would take the same route.

**How a kernel is proven.** Read the emitted class back with the ClassFile API; execute its loop
method symbolically for one lane group at a symbolic index, and its epilogue for a symbolic tail
length; then ask whether, on every path that does not decline, the output data on valid lanes and
the output validity equal the IR's reference semantics (`VarkaReferenceEvaluator`), data free under
a null bit. That the groups cover the batch, each row once, is a property of the driver template,
proven once. The corpus is the bytes oracle's - every coverage row and the fixed fuzz shapes at
both widths, which `emitted_bytes.json` pins.

**Holding the model to the API.** Every modelled method gets a JVM check, as `java_check.smt2` is
for the prelude: the real operation, run on boundary and random lanes at each width, against what
the model predicts. Item 58's worry, that the risk lives in the model, then rests on evidence.

**What it would catch, and what not.** The emitter bugs on record are this layer's: a byte-per-lane
read of a bit-packed validity buffer, two guarded shifts that did not compose until the guard was
re-armed, and the all-null forced batch of length one (item 58). It proves the kernels it is run
on, not the emitter, so an IR tree outside the corpus is still the fuzzers'; and C2's compilation of
the API to instructions stays trusted, which rows 272 and 274 test.

**The risk that decides it.** A kernel mixes multiplies by constants, which a solver proves over
integers, with bitwise validity and mask work, which it proves over bit-vectors, and VARKA-240 met
each encoding failing on the other's half. The multiply-high over bit-vectors ran past five minutes
under Z3, cvc5 and Bitwuzla alike; the leap hash over integers ran past ten minutes under Z3, while
over bit-vectors all three prove it in half a second and find 102500 as its first wrong year, as
`VarkaChrono.LEAP_HASH_MAX_BIASED_YEAR` says. The plan is to split each kernel's proof - the data
lanes over integers, the validity and masks over bit-vectors, joined only through the guards'
comparisons - which is plausible and unmeasured. Hence a spike first.

**What to build, and done when.**

1. **A spike** on two kernels at one width: the int lane's `ConstDivide`, whose arithmetic VARKA-240
   proved, so that the spike adds only the plumbing - the loads, the `convertShape` halves, the
   `L2I` parts, the `or` that rejoins them, the stores - and one validity-heavy shape, a nullable
   add. Model only their calls. Record the model's size, each proof's solve time, and whether two
   historical bugs, replanted, are caught: the byte-per-lane validity read, and a `convertShape` with
   the wrong part. Done when those numbers and verdicts are recorded and this item says go or no.
2. **The subset**, if the spike says go: every method in the table modelled and checked against the
   JVM, every shape in the bytes corpus proven at both widths or carrying a recorded reason it is
   not, run nightly, and in the linters' job if it fits their minute.
3. **The doubles**, under floating-point theory, after row 241.

**What it does not do.** No proof of the emitter for every IR tree, no model of C2 or of the
intrinsics, and no shape outside the corpus. Item 59's specification, rows 243 to 245, is what the
reference semantics would be stated against once it lands; until then it is the reference
evaluator, which row 276 holds to Spark's interpreter.

*Recounted on 21 December 2026, on the owner's request, at master `3417b67a406`:*
the subset has grown since the table above. Counting the same way - every literal
`cb.invoke*(owner, "method", ...)` call site in the emitter's sources, and every `getstatic` of a
`VectorOperators` constant - the emitter now calls 82 API methods (37 on 10 October) at 589 sites,
10 of its own helpers (9) and 23 operators (14):

| class | 10 Oct | now | sites | added since 10 October |
| :--- | ---: | ---: | ---: | :--- |
| `IntVector` | 14 | 16 | 182 | `lane`, `intoArray` |
| `LongVector` | 5 | 17 | 63 | `add`, `sub`, `blend`, `addIndex`, `compress`, `lane`, `rearrange`, `reduceLanes`, `selectFrom`, `toShuffle`, `unslice`, `zero` |
| `DoubleVector` | 6 | 12 | 81 | `blend`, `broadcast`, `fma`, `fromArray`, `withLane`, `zero` |
| `VectorMask` | 6 | 9 | 87 | `andNot`, `xor`, `cast` |
| `Vector` | 3 | 5 | 42 | `reinterpretAsFloats`, `reinterpretAsInts` |
| `VectorSpecies` | 3 | 4 | 21 | `vectorByteSize` |
| `VectorShuffle` | - | 1 | 1 | `iota` |
| the lane's own vector, chosen at emit time | - | 18 | 112 | `add`, `mul`, `and`, `or`, `compare`, `blend`, `broadcast`, `fma`, `fromArray`, `fromMemorySegment`, `intoMemorySegment`, `lane`, `lanewise`, `selectFrom`, `test`, `viewAsIntegralLanes`, `withLane`, `zero` |
| `VarkaVectorSupport` | 9 | 10 | 17 | `zeroBitOutputData` |

The operators added are `ABS`, `ADD`, `BIT_COUNT`, `IS_NAN`, `IS_NEGATIVE`, `LSHL`, `NE`, `OR` and
`UGT`. The last table row is one call site serving several lanes (the byte, short, float and double
lanes milestone 8 added), so step 1's check against the parsed classes would split it by lane.

What it changes here. The growth is mostly cross-lane - `compress`, `rearrange`, `selectFrom`,
`unslice`, `toShuffle`, `iota`, `addIndex`, `reduceLanes`, `lane`, `withLane`,
`viewAsIntegralLanes` and the mask `cast`, from the table lookups, the fused count, selection
vectors and the two-lane forms - which is the part this item models with the most care, so step 2
is several times the size it was written at. `fma` is now emitted in the floating lanes, which step
3's doubles must model. Two lowerings hold 357 of the 589 sites, `VarkaVectorWalk` (183) and
`VarkaChronoLowering` (174), the natural first targets after the spike. The spike itself is
unchanged: its two kernels use only methods of the October table.

What the literal count misses, and step 2 must add. Twenty-seven call sites choose their method
name at emit time and are not in the table: `lanewise` through an operator variable (four in
`VarkaVectorWalk`, one in `VarkaConversionLowering`), `min` or `max`, `sub` or `add` in the
rounding lowerings, `reinterpretAsBytes` or `reinterpretAsShorts`; in `VarkaVectorSupport` the
validity helpers whose names are computed and `byteAt`, `shortAt`, `putByteAt` and `putShortAt`;
and the calls into the math ports (`VarkaStripEmitter`, `VarkaVectorWalk`), whose owner and name
come from the function's binding. Varka's runtime classes beyond `VarkaVectorSupport` that the
kernels call are not counted either: `VarkaMaskFromWord` (`ofInt`, `ofFloat`, building a mask from
a word), `VarkaLoopStride`, `VarkaMaskGuard` and `VarkaScratch`. Calls outside the Vector API and
Varka's runtime (`Math`, `MemorySegment.get` and `set`, the bit casts) are left out, as before.
The count was a script over the emitter's sources, not committed; step 1's reading of the parsed
classes replaces it.

*21 December 2026:* `READING_RATTLE.md` 2 and 3.2 read Rattle's verified compiler against this
item: a proof chain from the reference evaluator can reach the bytecode Varka emits, given this
item's semantics of that bytecode and its Vector API calls, with HotSpot and C2 the trusted base.

*26 December 2026, the owner's boundary:* the proofs cover the generated code down to its Vector API
calls; the API's documented behaviour is assumed and the JVM below it trusted. `READING_CONTRACTS.md`
reads two verifiers against this item and gives the shape of a kernel's contract: what it must
compute and when it must or may decline, from the reference and never from the emitter. A prototype
checker proved four emitted `int` kernels at 16 lanes under both Z3 and cvc5, and `dayofweek` with
some goals under only one of them. It derived each loop's fact about declining from the code after
the loop. It is evidence on the risk above, for one width and lane type, without `convertShape`.

*26 December 2026, the owner's word:* the proofs start in milestone 9, as part 4 of row 684
(`m9/VARKA-684-PARTS.md`): tested rules for the Vector API, `long` lanes and three widths, then the
zone kernels. The division through `convertShape` and the two replanted bugs stay here.

### Item 91. Bit-sliced columns in the Arrow cache, for filters, measured against Varka's own scan

*Added on 11 October 2026 from the owner's reading of Mathiyazhagan, "Direct-Operable SIMD
Bit-Slicing: A Framework for Memory-Efficient Predicate Evaluation" (arXiv 2608.26368v1, 2026). A
step becomes a row when a milestone takes the item.*

*Read on 11 October 2026: `READING_LAYOUTS.md` sections 1 and 4 (BitWeaving, against this
item's measurement).*

**The idea.** A column stored as bit-planes - plane *j* holds bit *j* of every value, the width
chosen per block after subtracting the block's minimum - and `=`, `<`, `>`, `BETWEEN` and `IN`
evaluated on the planes with Vector API `and`, `or` and `not`, most significant plane first, into a
selection bitmap, without decoding a value (O'Neil and Quass's bit-sliced index as the stored form).
The paper reports 3 to 11 times a scalar scan on narrow integer columns and memory in proportion to
the bit width.

**What the record already has.** Subtracting the bias from the constant rather than the data and
folding an out-of-range literal to a constant mask (SIMD-Scan, 2.64 C); frame-of-reference with
bit-packing for date columns in the cache, unpacked straight into lanes (item 7); dictionary codes
compared as ints (item 89 and 2.64); a selection bitmap as the filter's output, which Varka's filter
kernels already write. The bit-plane layout itself is the new part.

**Why it is not a speedup on the record's terms yet.** Every number in the paper is against a
branchy scalar loop over `int[]`, never against a vector compare over `int[]`, which is what a Varka
kernel is. A vertical compare covers W/32 values an instruction and a bit-sliced `>` about three
operations a plane over W values, so on compute alone the planes lead below about ten bits a value,
and past that only on memory bandwidth; the paper's own 26-bit column is 3.4 times its scalar loop,
and its long equality 0.5 times. Encoding, excluded from its timings, is recovered after 7 to 25
scans, so the layout pays only where a batch is scanned repeatedly: the Arrow cache
(`ArrowCachedBatchSerializer`), not a Parquet read. And it serves filters only: a projection needs
the value, which costs a load a plane to rebuild, the byte-slicing verdict of 2.64 C at its extreme.
The paper's IEEE 754 order-preserving transform for doubles orders -0.0 below 0.0 and NaNs by
payload, so a column would have to be normalized when it is encoded for `x = 0.0` and NaN to compare
as SQL and Spark say.

**What to do, and done when.** A measurement before any design: Varka's vector compare and a
bit-sliced `>` and `BETWEEN` (planes held in registers, an early stop on an all-zero running equal
word) over a cached-size date column spanning five years, about 11 bits after the bias, at both
vector widths and at two working sets, one in the last-level cache and one past it. Done when the
numbers are committed and this item says whether a bit-sliced cache form for filter-only columns
is worth a design beside item 7's bit-packing.

### Item 92. A baseline tier for a shape's first batches: compiled kernels per operation, the idea of copy-and-patch

*Added on 13 October 2026 from the owner's question whether low-latency JIT techniques apply to
Varka: copy-and-patch (stencils precompiled per operation, copied and patched at run time), TPDE
(a single-pass back-end from SSA IR, 8 to 26 times faster than LLVM `-O0`), Cranelift, MicroJIT
(OpenJ9's template JIT), baseline JITs built on abstract interpretation, and Druid (a metacompiler
deriving a JIT from an interpreter). A step becomes a row when a milestone takes the item.*

**Where Varka's compile latency is.** Not in emission: a kernel is emitted in one pass in about
80 microseconds (`docs/sql-varka.md`, "shape cache"). It is in HotSpot's tiers: a new class runs
interpreted, where Vector API code is a library call and an allocation an operation and slower than
Spark's row code, until C2 compiles it, 13 to 50 ms a class. So the warm-up
(`spark.sql.codegen.varka.warmup.enabled`, on by default) sends a new shape's batches to the node's
row path until its kernel is compiled, and counts them in `numWarmupBatches`. A shape seen once - an
ad hoc query, a golden file's statement - may never run its kernel at all.

**Which of the techniques apply.** TPDE, Cranelift and MicroJIT make machine code quickly; Varka
makes bytecode and HotSpot makes the machine code, and a JVM offers no supported way to load native
code a program generated, so they do not apply, and the step they speed up is already 80
microseconds here. Register allocation and scheduling by abstract interpretation are C2's work.
Deriving the emitter from an interpreter, Druid's direction, is the reverse of the record's: the
emitter is written by hand and checked against a reference evaluator. Copy-and-patch as a technique
needs native code too, but its idea - reuse code already compiled and fill only the holes - carries
over in two halves:

1. *Done already:* the shape cache keys a class by shape and holds literals in fields rather than
   constants, so a query of the same shape with other constants runs the class C2 has compiled.
2. *Missing:* a tier for a shape's first batches. A fixed set of vector kernels, one per operation,
   over Arrow buffers into scratch columns, shared by every shape and so compiled by C2 once per
   JVM, would serve a new shape node by node while its fused kernel warms, instead of the row path.
   Slower than the fused kernel, since every intermediate column is written and read again, but
   possibly faster than the row path, and it would narrow the gap between a cold shape and a warm
   one - which matters if Varka is to replace Catalyst's code generator, where every first query is
   cold. `DateVectorOps` is the existing reference for such per-operation kernels.

**What the record warns.** VARKA-202 measured an interpreted vector engine, vecruntime 0.0.3, at
about 58 ns a row an entry: 2.9 times slower than stock Spark below the 8000-byte cliff and 30 to 59
times slower than Varka. The tier is worth building only if its node-at-a-time kernels beat the row
path on a cold shape, which nothing has measured.

**What to do, and done when.**

1. *How much work goes to the row path cold.* Spark's golden-file suite through VARKA-271's Arrow
   source runs mostly shapes seen once, the case this tier is for. Run its Varka arm with the
   warm-up on (the suite turns it off) and its listener recording `numWarmupBatches` beside the
   batches served, per test and in total. Done when the share of batches and of row-path time spent
   waiting on warm kernels is committed.
2. *Whether a per-operation kernel beats the row path cold.* If step 1's share is large: one
   operation (`date_add`) and one chain of three through fixed per-operation kernels over scratch
   columns, against the row path and against the warm fused kernel, in a fresh JVM per fork so the
   fused kernel is really cold, at both vector widths. Done when the numbers are committed and this
   item says whether a baseline tier is worth a design.

### Item 93. IS NULL and IS NOT NULL over a predicate, fused

*Added on 13 October 2026 from VARKA-138's admission check (`m7/VARKA-138.md` 2 and 9). Proposed
as a milestone 7 row and moved here the same day, since it is coverage and milestone 7 is trust and
maintainability.*

**The gap.** As written, `(p) IS NULL` was fused for none of the 27 predicate rows of the coverage
table, under the default optimizer as with Spark's rewrites excluded. It reaches Varka only where
`NullDownPropagation` can push the test onto the columns, 30 of 81 cases; a predicate it cannot push
through, or a query whose optimizer settings keep the form, hands the filter or the CASE back to
Spark's row path.

**The design, started.** The unknown truth value is exactly what a fused condition already
computes: Varka's conditions carry a known-true and a known-false mask. `IsNotNull` takes a
condition child beside a column, with `kT = kT(child) | kF(child)` and `kF = ~kT` in a masked body
and constant true in a dense one, which has no unknown lane; `IS NULL` stays the NOT of it, a slot
swap. Shapes over a column emit the same bytes. A local branch, `varka-326` (commit `8077a4b9ddf`,
not pushed), holds the compiler, analysis, slot and walk changes and four coverage rows, all of
which fuse; its first catalyst run failed seven tests not yet diagnosed (the per-row kernel check,
the wide composition test and two shrinker tests of `VarkaCoverageCompositionFuzzSuite`, the bytes
oracle and its many-threads test, and the `validityOrFirst` test).

**Done when** both fuse as filters and as CASE conditions over every predicate row, with coverage
rows, the bytes oracle's entries and the cost table, the seven failures understood, and the
partition oracle of VARKA-138 querying `p IS NULL` directly.

### Item 94. A CASE without an ELSE, fused

*Added on 13 October 2026 from VARKA-138's admission check (`m7/VARKA-138.md` 2 and 9); moved here
from a proposed milestone 7 row the same day, as coverage.*

`CASE WHEN c THEN e END` was fused for none of 49 projection rows, while the same CASE with an ELSE
is a shape the coverage table fuses; the missing ELSE is a null literal of `e`'s type. **Done when**
the shape fuses for every row whose THEN fuses, with a coverage row and the bytes oracle's entry, or
the record says why it should not.

### Item 95. The warm-up's verdict and the epilogue methods

*Added on 13 October 2026 from VARKA-274's admission check (`m7/VARKA-274.md` 3.7); moved here
from a proposed milestone 7 row the same day, since it measures production's cost, not an answer.*

When `VarkaKernelWarmup` decided a kernel had stopped allocating, 32 of 39 kernels still had
interpreted epilogue methods, so the first batches after the switch may run their remainders
interpreted. **Done when** what an interpreted epilogue costs per batch on production's paths is
measured, and, if it shows, the verdict waits for the epilogues through the JIT's code list.

### Item 96. A check or a column bound qualified by the side that reads it

*Added on 13 October 2026 from VARKA-138b's ANSI form (`m7/VARKA-138.md` 10.3), as coverage: no
answer was wrong.*

A kernel computes every lane of every operand and declines the whole batch when a check fires - an
overflow, a field out of range, a date leaving the range the calendar lowering is exact over. Under
a CASE arm, `guardUnderArm` qualifies a guard by the arm's condition, so a lane the arm is not taken
for cannot condemn the batch. Two places have no such qualification, and the ANSI form's extremes
row finds both:

- **The right side of an AND.** `WHERE rid < 0 AND (i + 1) = i` declines its batch on the lane
  holding `Int.MaxValue` although `rid < 0` already rejected that row: the same for `year(d) + i`,
  `ym - ymm`, `make_date(2021, i, 1)`, `add_months(d, i)`, `d + ym` and `d - ym`, seven of the 65
  projection rows. The row path answers, correctly, and the kernel serves nothing.
- **A column's bound.** `d + CAST(i AS INTERVAL DAY)` puts a bound on the column `i`, since the cast
  throws past `INTERVAL_DAY_LIMIT_DAYS` where a kernel would wrap, and the evaluator checks it per
  batch before the kernel runs (`VarkaChronoCompiler.dayIntervalColumn`). The bound belongs to the
  column, not to the expression reading it, so the untaken CASE arm, the later COALESCE argument
  and the false AND all decline a batch holding `i = Int.MaxValue`.

**Done when** a check or bound read only on the right side of an AND, or only under one arm chain,
condemns only the lanes the left side or the arm lets through, with the ANSI form's declined
entries for these rows gone stale and removed, or the record says why one must stay whole-batch.

### Item 97. Schubfach's selection half in lanes, for the rounding band milestone 8 declines

*Added 14 October 2026 from the float-conversions reading for milestone 8 (`m8/PLAN.md` 2.7, row
346).*

`round`, `bround` and `truncate` over a `DOUBLE` act on the double's shortest decimal, and
milestone 8's kernel serves the scales 0 to 22 by a tie test under a magnitude guard, returning
`d` itself where `|d| >= 10^(16 - s)` and declining the band between the guard and that bound. The
band has a construction: Schubfach's *selection* half - which of the candidate decimals is the
shortest - costs about 24 limb multiplies and two gathers per lane and needs no digit extraction,
the part of the algorithm (and of Ryu) that a lane cannot do. **Done when** the band fuses under a
measured cost against the row path's `BigDecimal` route, or the record says the gathers lose.

### Item 98. An emitted SLEEF-shaped `exp` and `log`: one bit pattern on every host

*Added 14 October 2026 from the math reading for milestone 8 (`m8/PLAN.md` 2.7.1).*

Milestone 8 fuses the math family under a ULP contract per host library, because the JDK binds a
different library on each host and none reproduces the row engine's bits. The route to one bit
pattern on every host, and later to correct rounding, is an emitted `exp` and `log` in the shape
SLEEF uses - about 20 to 35 lane operations for `exp` and 40 for the u35 `log`, 70 for the u10 `log`
the JDK binds (hand counts, `m8/READING_SLEEF.md`) - whose arithmetic the emitter controls. It is
not an alternative to the contract: fdlibm itself is not correctly rounded, so an emitted kernel
matches Spark's bits only if it reproduces fdlibm's arithmetic, which is item 36's emitted-fdlibm
option, costed without FMA (`StrictMath` is pure Java and FMA changes the bits). **Done when** an
emitted `exp` or `log` gives one bit pattern on the three CI hosts at a measured cost against the
bound library, with its contract (fdlibm's bits, or correct rounding) stated.

*30 October 2026, by the owner's word: milestone 8 fuses the family exact by default, Spark's own
bits on each host, and the ULP contract is an opt-in mode, off by default (`m8/PLAN.md` 2.7.1,
`m8/VARKA-345.md` 2.1); this item's first sentence describes that mode. The item stays the route to
one bit pattern on every host.*

### Item 99. The NULL-mode masked loop that C2 cannot settle

*Added 16 October 2026 from `m7/VARKA-326.md` 9.4.* A kernel with a null-propagating `int` add or
subtract or a `make_date` node has no dense loop, and in the census of 2,234 fuzzer kernels every
one of the 104 that fell into C2's deoptimization cycle was of that class, with every
`profile_predicate` trap in the masked loop (47 of 204 such kernels at 512 bits, 18 of 204 at
128). Find which predicate C2 hoists and loses in that `loopMasked` (the trap's `pc=` against the
compare that branches to the stub, as `skills/the-jit.md` reads one), and whether the emitted loop
can stop offering it, as VARKA-198 did by holding fewer segments. **Done when** the class settles
in the census's three arms or the record says why the loop cannot change, measured against the
guard of `m7` row 378.

### Item 100. What `-XX:-UseProfiledLoopPredicate` costs

*Added 16 October 2026 from `m7/VARKA-326.md` 9.4.* The flag removed every trap of the census's
cycling kernels (0 over 200), so it is the operator's remedy the record can name, as the trap
limits were for the warm-up flake. Before anyone recommends it, measure what it costs the kernels
that never cycle: the throughput and parity benchmarks with and without it at both widths, and the
warm-up's time to its verdict. **Done when** the cost is committed per benchmark family and the
documentation says when the flag is worth setting, or that it is not.

### Item 101. The 2-lane long kernel: mask-free, or declined

*25 November 2026, the owner's decision 15 of `m9/PLAN.md`: milestone 9 declines at two lanes
where a section loses, and its row 657 builds the form without masks for the zone step alone; the
lowering for every long-lane kernel stays here.*
*1 January 2027:* part m of row 699 came here unbuilt. `m9/VARKA-699.md` 5.13 is its design, for the
comparisons, choices and null tests of the nanosecond timestamps, and `nanos_less.smt2` proves the
comparison's sign. 5.19 there has the plain loops that were faster still, by 1.6 to 2.6 times.
*Added 16 October 2026 from `m7/VARKA-374.md` 9.* At `-XX:MaxVectorSize=16` a `long` vector has two
lanes, and `x86.ad` refuses `VectorLoadMask`, `VectorStoreMask` and `VectorMaskCast` at
`vlen == 2` before any profile is read, so every mask operation on the long lane runs the Vector
API's Java fallback and allocates: 38 of 41 and 133 of 151 warm-up releases at 128 bits, and a
compare, mask-and and blend loop 18 times slower at two long lanes than at four int lanes, the
same under `-XX:UseAVX=1`. The aarch64 JIT supports two-lane masks, so this is an x86 host below
its native width: AVX-only and SSE-only machines. VARKA-153 left the choice open in September and
it was never taken. Either the long lane gets a lowering without masks at two lanes (validity
carried as a long, blends as arithmetic), or the compiler declines a kernel with a long-lane mask
where the species has two lanes, with the reason in `EXPLAIN`. **Done when** one of the two is
built and the 128-bit warm-up arm releases no kernel for this cause, or the record says why
neither is worth it on the hosts that have it.

*27 October 2026, the first measurement against Spark:* row 27's baseline
(`sql/core/benchmarks/VarkaBooleanOutputBenchmark-jdk25-runner-epyc7763-128bit-results.txt`, its
filter controls, EPYC 7763 at `-XX:MaxVectorSize=16`) has the fused filter
`(d < d2) AND (l < l2)` at 0.8X of Spark's row path with no nulls and 1.3X with nulls, and
`l < l2` at 1.1X, against 3.0X to 3.4X and 1.7X to 1.9X at 256 bits. So a shape Varka fuses today
is slower than the row engine on this host, and rows 27 and 347 decided to fuse long kernels at two
lanes only where they lose nothing the filters do not: this item's verdict decides those too.

*27 October 2026: option 1 is built, narrower than written, by `m8` row 503.* The compiler refuses
a filter's condition on the long lane where an x86 host's long species has two lanes, with the
reason in `EXPLAIN`; the other conjuncts still fuse. It does not decline every kernel with a
long-lane mask, because the measurement did not show every such kernel losing: under
`-XX:UseAVX=2 -XX:MaxVectorSize=16` the long filters ran at 0.5X to 0.7X of Spark's row path on
batches without nulls and 1.1X to 1.7X with them, while the blends (`CASE WHEN l < l2`,
`greatest`, `if(l IS NULL, ...)`) ran at 1.3X to 5.6X and still fuse
(`m8/results/VARKA-503/`). So the projections' warm-up releases at 128 bits are not removed by
row 503, and this item's done-when is not met. Option 2, the mask-free lowering, stays here, and
the filter numbers add a third, cheaper candidate to it: the loss is the dense body's alone (the
masked body, which carries the condition as words, wins), so a long filter at two lanes could take
the masked body for every batch, as `Analysis.maskedOnly` already does for other kernels, and fuse
again without the mask-free lowering.

### Item 102. A date column's bound per shape, not the calendar's 0001 to 9999

*Added 16 October 2026 from `m7/VARKA-379.md` 3.1.* VARKA-379 made the date column bound a check:
wherever an answer rests on a bare date column's range, the compiler notes 0001-01-01 to
9999-12-31 against the column and the kernel declines a batch with a live day outside it. That
is one constant for every shape, so days the admitted kernel computes exactly - from day -5394572
up to 0001-01-01, and from 10000-01-01 up to 42400-02-29 for a bare field, less any literal shift
the shape adds - now go to the row engine where master served them. The mechanism takes a bound
per shape already (`DeclineSink.boundSlot` carries any interval, and the compiler wraps the column
in a `GuardedRange` over it): the widest interval of the
column that keeps the admitted node's interval inside the range the lowering decomposes exactly,
found by running the range analysis's transfer functions backwards from the admission's limit,
or by asking it at the candidate bound. The proofs then take that interval as the leaf's premise.
**Done when** a calendar field over a cached column holding years 10000 to 42400 is served by its
kernel and still declines one day past the exact range, with `VarkaFarDaySuite`'s edges moved to
the new bound.

### Item 103. Why the kernel warm-up gives up on small runners

*Resolved in part on 18 October 2026 by `m7/VARKA-389.md`, which the milestone 7 close opened
when it found the same releases on the laptop; what the row could not close is below.* The
benchmark's cause was not the host: the template warm-up of VARKA-295
(#827, 15 October, the day before the pairs below ran) deoptimised the shared Vector API templates
that the benchmark's unwarmed arms had already compiled, and a wide kernel's group method, which
inlines each template hundreds of times, summed the resulting decompile count past C2's cutoff and
kept its class checks as virtual calls, which box (`VARKA-389.md` 8.4a). Row 389 moves the warm-up
before any vector code of the engine and adds the end-to-end check in the benchmark's order; its
runner pair after the fix is the measurement this item asked for on a 4-core host. What remains
of the item is the fourth JVM's "all 25 compiled" against the other three, which the fix explains
as the order in which that JVM happened to compile the templates, and is kept here only until a
pair after the fix shows three JVMs out of three. The small-host releases of the end-to-end
warm-up suite are a second cause the row traced and did not fix (`VARKA-389.md` 9.5): on four
cores a template's first compile falls after the warm-up's rounds, and lands at tier 2 whenever
C2's queue is over ten at that instant, so the kernel that inlines it keeps a virtual call; the
warm-up-side fix is named there for a row of its own (390 proposed). The text as added follows.

*Added 17 October 2026 from `m7/VARKA-322.md` and PR #900's pairs.* On a 4-core GitHub runner
(Intel Xeon 6973P-C, run 39002664252), `VarkaColdStartBenchmark`'s warm-up arm reached a COMPILED
verdict on only 20 of 25 shapes in three of four JVMs, and the other five were RELEASED after the
60-second deadline; in the fourth JVM all 25 compiled. The steady-state rows after two seconds of
batches moved from 70 to 3,876 ms between JVMs for the same code. So on a machine with few cores
a new shape can stay on Spark's row path for its first minute and longer, depending on what the
JIT does in that JVM. The m7 work on the warm-up's release flake (rows 295, 370, 373, 374) was in
test JVMs on the laptop; this is the product on a small host. Establish from the JIT log of a
runner JVM why those warm-ups miss the deadline (the compile queue and its threads, the
`profile_predicate` cycle of item 99, the trap counts of row 370) and what the warm-up can change:
its deadline, its call pattern, or a decline. **Done when** the record names the cause on a
4-core runner and either the warm-up compiles at least 24 of the benchmark's 25 shapes there in
three JVMs out of three, or the documentation states the behaviour a small host gets.

*Extended 18 October 2026 by the close.* The same on the development laptop, so the core count is
not the whole cause: `dev/varka_bench_regen.sh core VarkaColdStartBenchmark` on the milestone 7
build, pinned to eight cores as on 28 September, read RELEASED on 51 of 71 verdicts after the 60
seconds with about 56,000 calls each, where the file of 28 September had 71 COMPILED; the
once-compiled rows read 22 to 50% slower than that file, and the steady-state row after two
seconds of batches 150 ms best and 1,639 ms average against 46 and 60. Between the two files the
warm-up changed in #679, #807 and #827 (row 295) and the laptop's kernel from 7.0.0-31 to
7.0.0-38. The bisection's cheap first step: the 28 September engine's cold-start rung on today's
machine, and today's engine's on a JVM with `-XX:+PrintCompilation`, to see whether the loop
method is compiled late or never asked for. The close's runner pair (runs 39107597853 and
39107602708, an AMD EPYC 7763 and a Xeon 8370C, files
`VarkaColdStartBenchmark-jdk25-runner-*-m7-*`) read the same 51 of 71, and on all three machines
the split is by shape: every projection shape releases, only the range-filter shapes compile; on
the Xeon the once-compiled 16-entry row is 64 ms against 37 on 28 September. So the cause is in
the code since 28 September, not the host, and this item is a row's work for whatever milestone
opens next.

### Item 104. A post on the proofs alone

*Taken over by item 173 on 26 December 2026; its done-when is item 173's now.*

*Added 17 October 2026 from `m7/VARKA-270.md` 9, at the coordinator's request.* Milestone 7's
post (`m7/POST_CORRECTNESS.md`) gives the proofs one section among six. The record holds enough
for a post of their own: Java's operators stated over integers and held to the JVM, why
bit-vectors did not decide the divisions, Theorem 5.1 failing for the textbook's shifts, the
bounds labelled sufficient or exact, and the refinements in Spark mode and standard mode
(`m7/VARKA-240.md` to `VARKA-245.md`, `m7/VARKA-281.md`). **Done when** the owner chooses it and
it is published, or the record says it is not wanted.

### Item 105. A code generator of our own for the kernels, through JVMCI

*Added 18 October 2026 at the owner's request, from the discussion of the post "Two compilers,
two queues" (`m7/POST_TWO_QUEUES.md`).* Everything that post and `m7/VARKA-389.md` describe,
the tiers, the two queues, the profiles a kernel inherits from the templates it inlines, the
8,000-byte limit, the template warm-up and its order, is the price of letting C2 compile the
kernels. JDK 25 ships the interface that would let Varka compile them itself: the JVMCI module
(`jdk.internal.vm.ci`, JEP 243) lets a compiler written in Java read a method's bytecode and
profiles and install machine code into HotSpot's code cache (`CodeCacheProvider.installCode`),
with backends described for amd64, aarch64 and riscv64. Three shapes are possible, and one is
worth a spike.

* **A full JIT in place of C2** (`-XX:+UseJVMCICompiler`): every method, with GC barriers,
  safepoints, deoptimisation metadata and every intrinsic. Graal is the one production example,
  about a million lines over a decade. Not for us.
* **A backend for the kernels alone, with C2 kept for everything else.** `EnableJVMCI` without
  `UseJVMCICompiler` leaves C2 in place and still lets a program install code for a chosen
  method. Varka's kernels are a narrow language: loads and stores of primitive buffers, lane-wise
  arithmetic, compares and blends, a counted loop, no allocation and almost no object references.
  A code generator from Varka's own IR straight to AVX2 or AVX-512, later NEON or SVE, for that
  language is a bounded piece of work, and it takes the kernels out of the tier story entirely:
  compiled on first use in microseconds, no profiles, no queue, no warm-up, no method-size limit.
* **The same backend outside the JVM**, through the FFM API: native kernels generated at runtime
  and called through downcall handles, a few tens of nanoseconds a call, amortised over a batch;
  the Arrow buffers are already off-heap. No experimental flags and no HotSpot metadata, but a
  native code generator to ship and trust, and no profile to speculate on.

The second shape is the spike, because Varka already has what makes such a backend verifiable:
the IR, the reference evaluator, and the fuzzers that compare a kernel's answers with the
evaluator's and with vanilla Spark's. Its costs, to be measured by the spike rather than argued:
one backend per ISA; the frame and safepoint metadata JVMCI requires even for a leaf loop; a
debugging story of our own; and a deployment that passes `-XX:+UnlockExperimentalVMOptions
-XX:+EnableJVMCI` and the module's exports to every executor, since the flags are experimental
and the module is not exported. A Graal compiler plugin would be cheaper than all three but ties
Varka to Graal as the JIT, which Spark deployments rarely run.

**What it would buy**, each against a number the repository already holds:

* **The first query runs the kernel.** A fresh shape's first query runs Spark's row path while
  C2 compiles the kernel, about 1.5 s at 16 entries and longer for wide shapes, and without the
  warm-up the interpreted kernel is slower than Spark: the cold-start file's first runs read
  237 ms for Varka against 119 for vanilla at 16 entries and 680 against 464 at 54, with the
  warm-up 137 and 253 (`sql/core/benchmarks/VarkaColdStartBenchmark-jdk25-results.txt`). A
  backend that compiles a kernel in microseconds makes the first run the steady-state run, the
  README's 1.6x from the first batch, and the warm-up worker, its probes, verdicts and 60-second
  deadline go with it.
* **No released kernel, ever.** A kernel C2 compiled but left allocating runs 2.5x to 4x slower
  at two million rows (`m7/VARKA-389.md` 9.3); the verdict machinery exists because C2's output
  cannot be trusted unseen. Code we emit is known by construction.
* **The JIT rows stop.** 23 of milestone 7's 129 rows are about getting C2 to compile the
  kernels as needed rather than about answers or speed: the trap sums and releases (VARKA-295,
  370, 373, 374), the warm-up's order (389), the tier-2 coin (391), and the method-size rows
  behind four posts. That time returns to types and operators.
* **No method-size cliffs.** The group budgets, the splitting and the epilogue escape exist to
  keep a kernel under C2's 8,000-byte inlining limit and the 64 KB method cap; a backend of our
  own compiles a kernel of any size as one loop, and the emitter loses that machinery (register
  pressure stays ours to manage).
* **Instructions C2 cannot be asked for.** The Vector API reaches what the intrinsics offer;
  where they do not, the code falls back to allocating Java, as a long kernel with a mask does on
  x86 capped at 128-bit vectors (`m7/POST_TRAP_SUMS.md`). Our backend emits the instruction:
  compress and expand, ternary logic, gathers, non-temporal stores, the unrolling and software
  pipelining a shape wants, and the per-CPU choices the option matrix measures become code
  generation policy rather than the JIT's luck.
* **Deterministic kernels, so deterministic tests.** The suites that measure the JIT, the quiet
  JVMs CI runs them in, this week's coin and the retry of row 390 all exist because a kernel's
  compiled form depends on the JVM's history; a kernel that is a function of the IR and the ISA
  is byte-identical run after run, and the fuzzers compare exactly that.
* **Code we can keep.** Machine code per shape and ISA can be cached across JVMs and
  re-installed in milliseconds; C2's cannot, since the kernels are classes generated at runtime
  that no AOT cache sees. And with compiles that cheap, variants per constant, per null-free
  batch or per selectivity stop costing a C2 compile and a warm-up each.

What it does not buy on its own: steady-state throughput, since C2's vector code is good and
beating it is the spike's measurement, not its premise; and portability, since one backend
serves one ISA where the Vector API served all.

This is a milestone's worth of work, not a row, and a direction decision for after milestone 7's
close. **Done when** a spike installs one kernel family's code through JVMCI on one ISA, passes
the reference evaluator and the fuzzers on it, and is measured against C2's kernel of the same
shape at the sizes the cold-start and throughput benchmarks use, and the owner decides whether a
milestone follows; or the record says which cost closed the door.

*Owner's decision, 19 October 2026: the spike does not take the FFM route first; it starts with
JVMCI inside HotSpot, as the done-when reads.*

### Item 106. The compiler entry points without the family switches

*Added 18 October 2026 from `m7/PLAN.md` 10 by the close (`m7/VARKA-261.md` 5.4).* The compiler's
entry points that take no family switches stay public (`m7/VARKA-318.md` 9.3); tests and tools
call them with every family on, and a production caller that used one would ignore the user's
switches silently. **Done when** one compile-context value carries the options and the switches
through every compiler signature, and the switch-less entry points are gone or test-scoped.

*Extended 2 November 2026 by the owner's word, with item 130 folded in.* The same value is the
fix for signature churn. The compiler's entry points take each per-compile setting as its own
parameter: the two-lane decline (#1262) adds `VarkaAdmission` beside `VarkaEmitOptions` on
`explainPredicate` and `predicateLines` and removes the old overloads, and its Build failed on
callers master had added in the meantime; row 548 moves `VarkaFloatingFault` into the emit
options, which changes more signatures. The compile-context value holds the emit options, the
family switches and the admission settings, so a new setting adds a field and leaves every caller
compiling. Item 129 catches such a break before a merge; this item removes the reason for most of
them. The done-when gains one clause: adding a field with a default to the value changes no
caller.

### Item 107. The admission queue keeps dead runs

*Added 18 October 2026 from `m7/PLAN.md` 10 by the close.* A run whose pull request has merged, or
whose branch has been pushed again, still counts as ahead in the admission queue until it is
cancelled by hand; on 16 October 2026 two such runs held four pull requests' full runs for hours.
**Done when** `dev/varka_ci_admit.py` skips a run whose pull request is closed or whose head is
no longer its branch's, with a test of each case.

### Item 108. "Re-run failed jobs" on a full run skips the queue

*Added 18 October 2026 from `m7/PLAN.md` 10 by the close.* The rerun reuses the first attempt's
admission (`m7/VARKA-255.md` 9.4), so a rerun of a full run starts its module jobs ahead of every
queued run. **Done when** the admission job reruns with the failed jobs whenever any module job
does, or `docs/sql-varka.md` tells the operator to use "Re-run all jobs" and says why.

### Item 109. A port's timing pair near the job's cap

*Added 18 October 2026 from `m7/PLAN.md` 10 by the close.* `VarkaSizeLadderBenchmark`'s pair took
about four and a half hours of the job's 355-minute limit (#877); the next pair of a class that
size can time out and lose every round. **Done when** the pair tooling splits a long class's pair
across jobs by section, or records a per-class round count that keeps the pair under the cap, and
the ladder's pair has run that way once.

### Item 110. A milestone close that needs no laptop

*Added 18 October 2026 from `m7/VARKA-261.md` by the close, on the owner's word.* Milestone 7's
close spent a night and a morning of the development laptop on the README's numbers: two surface
tables at a billion and half a billion rows, three distributions each, one JVM at a time, about
two hours a table, then the cold-start benchmark, which waits on C2 for each of 18 shapes; a
load-gate refusal between arms added two hours more. The numbers need that machine (a 48 to 64 GB
driver, and a per-job constant a runner's 36 ms cannot clear under 1.4 billion rows), but the close
does not, and the milestone 6 rule that a close regenerates the surfaces tied the two together.
**Done when** the close is a documents-only change that can run from any machine: the README
quotes the latest committed surface files with their date beside each span, whatever machine took
them; surface regeneration is its own row, run when the engine changed, on the runner surface
workflow at the row counts a 7 GB driver holds, with the laptop's billion-row files kept as the
appendix that proves the fixed-share bound; and the cold-start row quotes the runner pair, spread
between JVMs included (item 103), since that is what a user's cluster sees. The milestone 8 close
is the first to run this way.

### Item 111. A child JVM outside any timed test body

*Added 19 October 2026 from `m7/PLAN.md` 12 by the close's review.* A suite that mixes in
`VarkaOwnJvm` (or carries `VarkaSuiteExtension`'s marker) runs, when its JVM is shared, in a child
JVM the first test forks and waits for. The child's budget is one test's cap less a minute for the
whole suite: `min(varka.test.watchdog.minutes, spark.test.timeout) - 1` for a ScalaTest suite, its
`@VarkaSuite(watchdogMinutes)` less one for a JUnit suite. `-Dvarka.ownJvm.timeoutMinutes` raises
it, but a larger budget alone cannot help a ScalaTest suite: the waiting test's own body is capped
by `SparkFunSuite`'s `failAfter(spark.test.timeout)`. `VarkaIrFuzzSuite` outgrew the nine minutes on
13 October, failed the nightly fuzz for six nights (`m8/VARKA-392.md`), and still fails the option
matrix under two options (row 394), where a shard's runner JVM holds other suites and cannot run it
directly. **Done when** the child runs before or beside the suite's tests rather than inside one,
with a budget scaled to the suite (its test count times the cap, or a stated suite budget), the
parent's tests report the child's results without a timed wait of their own, and the JUnit
counterpart does the same.

### Item 112. Checks behind the close review's practices

*Added 19 October 2026 from `m7/PLAN.md` 12.4 by the close's review, here rather than in milestone 8
on the owner's word.* The review found that the practices with no check lapsed under load (the state
note, the self-review line) and those enforced by code held. Four checks: (1) a section of the pull
request's description, "Self-review", saying what review ran and what it changed, read by a check on
every Varka pull request that fails when it is missing or empty; (2) the pair tooling prints, beside
each verdict, the committed results file of the same CPU class and the entries that moved past its
bound, so a slowdown is compared with a baseline before it is called a host effect (the close's
regression was visible on 16 October in #900's pairs, against the file of 28 September on the same
Xeon class); (3) each entry under `skills/calibration/` names its kind, test time or performance,
and `dev/varka_calibration.py` prints the observed ratio of each kind, so a prediction is corrected
by its own kind's ratio only; (4) each entry of the retry list in `dev/varka_scoped_suites.sh`
(#923) names the row whose fix removes it and a re-read date, and the script fails once the date has
passed. With (4) go the two findings of #923's post-merge review: the message for a quiet run that
fails with every JUnit report clean names that case instead of a missing report, and the stub runner
`m7/VARKA-390.md` 5 used is committed beside the script. **Done when** each of the four checks is in
and has failed once on purpose in its own test. *31 December 2026:* check (2) is built by milestone
9's row 801 (#2541, #2572): the pair job's summary prints the comparison with the committed file of
the runner's CPU class. The other three are open.

### Item 113. The laptop nightly's two failed JVM arms

*Added 19 October 2026 from `m7/PLAN.md` 12.2 by the close's review, here rather than in milestone 8
on the owner's word.* The `platform` step of the nightly of 18 October, the first since 26
September, failed in two of its seven arms. (1) Under `-Xcomp` the compiled test of row 274a read
797 histories as not reached: its tier witness takes a kernel with no compiled code at both edges
for an interpreted one, and `-Xcomp` has no interpreter; the test should skip its tier verdict under
`-Xcomp` and still compare every answer. (2) The fastdebug arm crashed C2 at
`opto/predicates.cpp:1286` ("CountedLoopNode should be dead when found in
OpaqueTemplateAssertionPredicateNode being marked useless") compiling `VectorSupport::rearrangeOp`
under the stress flags at seed 20261018. It is JDK-8360510, reported in June 2025 with the same
assertion and stack under `-XX:+StressDuplicateBackedge`, which the arm sets: Template Assertion
Predicates not cloned to the inner counted loop. It is fixed in JDK 26, with no JDK 25 backport
filed by 19 October 2026, and the assertion is verification code (JDK-8352418) a product build does
not run. Nothing is left to report. The arm either drops `-XX:+StressDuplicateBackedge` on JDK 25
with this item named beside it, or builds its fastdebug JDK from a 25u that carries the fix. **Done
when** the `platform` step is green on a night.

### Item 114. The JDK after row 396: 27 at run time, a 25u backport, 29 as the base

*Added 24 October 2026 from row 396's investigation (`m8/results/VARKA-396-report.md`), on the
owner's word.* JDK 25's C2 miscompiles `VectorMask.fromLong(s, m.toLong())` on x86 without AVX-512
mask registers: `VectorLongToMaskNode::Ideal` casts the mask under a `VectorStoreMask` where
canonical booleans are needed, so a select takes its ELSE branch on every true lane. Varka meets it
in every predicated select over columns with no nulls; row 491 keeps the emitter off the pattern
on JDK 25. `openjdk/jdk25u` still has the rule; mainline has rewritten it, and item 56 lists the
mask-cast change JDK-8370863 with fix version 27. This item is what follows on the JDK side.
Before any change of JDK, read `sql/varka/UPSTREAM.md` and recheck each of its entries.

1. **Verify JDK 27.** Run `m8/results/VARKA-396/Fold396.java` and the shrunk Varka case under
   `-XX:UseAVX=2` on a JDK 27 build; a pass with the guard of row 491 off is the evidence. The
   trial is item 56's: release-25 class files run on 27, so it needs no build change.
2. **If 27 is fixed, support it at run time.** Varka keeps building for 25; the guard of row 491
   is lifted where the running JDK is 27 or later, so an AVX2-only host on 27 gets the
   `fromLong` lowering back. The JDKs the guard applies to are stated in one place, beside the
   guard.
3. **On 25, a fix in a 25u release.** The owner reported the bug on 24 October 2026 through
   bugreport.java.com (reference `efdbbe29-dfaf-419b-a3c2-084dfb421bc5`; text in
   `m8/results/VARKA-396/bugreport.md`), asking for a fix or a backport of JDK-8370863's rule
   to 25 updates. Follow the JBS bug it becomes; the guard stays on 25 until a 25u release
   carries the fix. *27 October 2026:* the report became JDK-8395878, closed the same day as a
   duplicate of JDK-8378968, "C2 VectorAVX AVX2: wrong result, bad optimization in
   `VectorLongToMaskNode::Ideal`" (filed 2 March 2026, affects 20 on, fixed in 27 on 16 March
   2026). Its fix caused JDK-8380290, an AArch64 SVE assert on `VectorMaskCast`, also fixed in 27,
   so a backport carries both. No 25u backport of JDK-8378968 is recorded yet; the next step is to
   ask for one on the 25u list, naming both issues. Step 1's trial on JDK 27 now tests that fix.
4. **JDK 29 as the migration target.** JDK 25 is the long-term release Spark deploys on, and 26
   and 27 are not; the base moves at 29, the next long-term release (September 2027), with
   Spark's own JDK support. Not before.

**Done when** step 1 has a committed result, the guard's JDK range follows it, and the JBS bug
from step 3 is resolved or its 25u status recorded.

### Item 115. Row 491's guard on AVX-512 hosts without AVX512VL or AVX512BW

*Added 25 October 2026 from row 491's review, on the owner's word.* Row 491 guards every word the
masked body hands `VectorMask.fromLong` with `word & (VarkaMaskGuard.ones | VarkaMaskGuard.OPEN)`,
and `OPEN` folds the guard away where `UseAVX` is 3. C2 types a mask as a mask register only where
`match_rule_supported_vector_masked` allows it (`share/opto/type.cpp` `TypeVect::makemask`), and on
x86 that needs AVX512VL for species narrower than 512 bits and AVX512BW for byte and short lanes
(`cpu/x86/x86.ad`). A host with AVX-512F but without them - Knights Landing and Knights Mill, which
JDK 25 still supports - reports `UseAVX` 3, so the guard folds away while C2's rule can still fire:
on a forced narrower lane count, or on the byte and short lanes milestone 8 adds.

1. **Reproduce it in a public cloud.** No Xeon Phi is needed: on an Intel AVX-512 host,
   `-XX:+UnlockDiagnosticVMOptions -XX:+UseKNLSetting` makes HotSpot treat the CPU as Knights
   family and clear AVX512BW, AVX512VL and DQ (`cpu/x86/vm_version_x86.cpp`, the
   `is_knights_family()` branch). The flag has no effect on AMD, so the laptop cannot run it; an
   Intel runner can (the fork's runners include Xeon Platinum 8573C). Run
   `m8/results/VARKA-396/Fold396.java` and `VarkaAvx2SelectSuite`'s cases under it, at the
   preferred width and under `-XX:MaxVectorSize=32` and `16`, and at a byte or short lane once
   one exists.
2. **If the rule fires, close the gap.** `OPEN` has to follow what C2 does rather than `UseAVX`
   alone: from the JVM's CPU feature list if it can be read in process, or from a probe kernel
   that checks whether the round trip survives. The bytes stay host-independent, as row 491's
   do; only `OPEN`'s value changes.

**Done when** step 1 has a committed result on an Intel host under `UseKNLSetting`, and either the
rule does not fire there or `OPEN` covers the case, with a test under that flag.

### Item 116. Lean 4 where the SMT proofs stop: division by any constant, then 128-bit decimals

*Added 27 October 2026 on the owner's word.* The proofs of `sql/varka/proofs/` are SMT-LIB
instances, one per divisor or per coverage row, rendered from the code by `VarkaProofFiles` and
decided by Z3 and cvc5. That fits a bounded claim and fails a parametric or nonlinear one: the
multiply-high division is proven only for the divisors on a hand-kept list (row 496's subject),
`ym_divide.smt2` records that a symbolic divisor "was out of reach for Z3 in 50 s", and the
README says a proof that multiplies two unknowns "needs its own design". A proof assistant states
such a claim once, for all inputs.

1. **A spike: the signed multiply-high division in Lean 4 with Mathlib.** State `signedMagic`'s
   algorithm in Lean and prove that its constants give the exact truncated quotient for every
   64-bit divisor in its domain and every dividend within `ConstDivide.EXACT_DIVIDEND_BOUND`,
   then the 32-bit form. First find whether Mathlib already holds the Granlund-Montgomery
   theorem. Lean proves a model of the Java, not the Java, so a test renders the code's constants
   for sample divisors and checks them against the model's `#eval`, as `VarkaProofFiles` pins the
   SMT files. Measure the proof's size and the CI cost (Mathlib's cache is several gigabytes).
   The toolchain (`elan`, from the leanprover organisation) and Mathlib are downloads that need
   the owner's yes before the spike starts.
2. **If the spike lands, the 128-bit decimal arithmetic** (rows 359 to 364): the limb product,
   the rescale with `ROUND_HALF_UP`, the division of a 128-bit value by a 64-bit constant, each a
   product of unknowns that the SMT design cannot decide.
3. **Perhaps the calendar's decomposition and its inverse** for every integer day, if
   `refinement.smt2` assumes them rather than proves them; to be read first.

Not for Lean: the floating forms (Lean has no proven IEEE-754 double with rounding, and the
floating ordering is a finite claim SMT decides; exhaustive sweeps over every float and ULP bounds
serve the math rows), the per-shape checks of emitted kernels, which the rendered SMT files keep
in step with the code, and the compiler as a whole.

*A concrete case for the spike, noted 27 October 2026 from row 496 (`m8/PLAN.md`).* The int
lane's divisors are open: `ym / d` divides by the query's own literal, so no corpus bounds them
and row 496's check, which holds the long lane's closed set to `long_divide.smt2`, cannot close
the int lane. The coverage rows already build -7, which `VarkaProofFiles.INT_DIVISORS` lacks, so
`int_mulhi_divide.smt2` does not state that division; it is exact only by the theorem
`MulHiMagic` asserts when it builds the constants. The spike's 32-bit form closes it for every divisor.

**Done when** the spike's theorem is checked in CI with its pin to the code, its cost is recorded,
and the owner has decided from it whether steps 2 and 3 use Lean.

### Item 117. A year-month `time_bucket` over `TIMESTAMP_NTZ`

*Moved to milestone 9's task plan as row 664 on 25 November 2026 (`m9/PLAN.md` 1.1, G3).*
*Added 27 October 2026 on the owner's word, from row 339's plan (`m8/VARKA-339.md` 8).* Row 339
fuses `time_bucket` over a day-time width and declines a year-month width by name: the milestone
plan names only the day-time form, and no coverage row, TPC query or fuzz grammar uses a month
width. The form needs the year and month of the NTZ's day and two `AddMonths` over the origin's
day, so it rests on row 339's `ntzDay` and the month forms' whole-range sweep.

**Done when** `time_bucket(INTERVAL 'n' MONTH, ntz[, origin])` fuses with Spark's answer at every
origin, proven over the sweep row 339 builds, or the record says why it stays declined.

### Item 118. Drive mixed int and long kernels at the int lane's count

*Added 27 October 2026 on the owner's word.* A kernel that holds both lanes is driven at the long
lane, one long lane per row, with its int values in the low half of the int species of the same
width (`m8/VARKA-28.md` 9). At 128 bits that is two rows a step, so the kernel's int work runs at
half the int species and its long work at the two lanes x86 lowers no mask for. Driven at the int
lane's count instead, each step would load each long column as two long vectors and its int
columns as one, convert between them in two parts, and compute the int values at the full int
species: four rows a step at 128 bits. The long half's masks are still two-lane masks, so on x86
this helps only together with item 101's mask-free form; on its own it is a change of the
mixed-lane loop's shape and of every mixed kernel's bytes, measured against the long-driven one on
the mixed rows of the coverage table at all three widths.

**Done when** the int-driven form is built behind an option, measured against the long-driven one
at each width with item 101's mask-free form and without it, and the default is set by the
measurement.

### Item 119. Choose between a kernel and Spark's row path by measurement at run time

*Added 27 October 2026 on the owner's word.* The compiler decides at planning which shapes fuse,
from rules written down after measurements on a few machines; row 503's refusal of a long filter
at two lanes on x86 is one, and it gives up the masked body's wins to avoid the dense body's
losses. A parity check at run time could decide per shape and per host instead: time the shape's
kernel against Spark's row path on its first batches, keep the faster, and cache the verdict by
the shape's hash and the host, extending the kernel warm-up (`VarkaKernelWarmup`), which already
watches a shape's first batches and hands them to the row path while its kernel compiles. The
risks to design for: timings over a few batches are noisy, and a JIT still compiling either side
reads slower than it will be, so a verdict needs a settled kernel and a margin; which batches to
sample, since a batch with nulls and one without take different bodies and can disagree, as row
503's filters do; what the cache keys on and how long a verdict lives, since a host's load and a
table's null density change; and keeping the row path's side cheap to time without running every
batch twice.

**Done when** a design says how a verdict is taken, keyed and expired, a spike measures its cost
on the warm-up's own shapes, and the record says whether it replaces any planning rule such as row
503's.

A case it would catch, from row 503's measurement (`m8/results/VARKA-503/`, one run): with
`i < l` declined at two long lanes, the filter's only fused conjunct is the `isnotnull(i)` the
optimizer adds, and that kernel of null tests alone ran at 0.8X of the row path on batches
without nulls. No planning rule declines a filter kernel of null tests alone today.

### Item 120. Never slower than Spark: a gate per width

*Moved to milestone 9's task plan as row 680 on 25 November 2026 (`m9/PLAN.md` 2.11), for the
runners' two widths; the laptop's widths stay here.*
*Added 27 October 2026 on the owner's word, from the day's review of what Varka should improve.*
The rule that a fused shape is not slower than Spark's row path lives only in reviewers' heads:
row 27's baseline found `(d < d2) AND (l < l2)` at 0.8X on the EPYC 7763 at 128 bits only because
its filter control happened to time it, and m8 row 503 then declined that case. Run every coverage
row's kernel against the row path, nightly, at 128 and 256 bits on the runners and at the laptop's
widths, from one committed benchmark class driven by `coverage.json`, and fail where a row is below
1.0X by more than the noise band the benchmark's own reruns give. **Done when** the nightly runs,
its results are committed per width, and a shape below 1.0X fails it with its row named or is
declined by a recorded refusal (as row 503 does); items 101 and 119 are its remedies.

### Item 121. Generated files that concurrent pull requests do not hand-merge

*Moved to milestone 8 as row 546 on 1 November 2026 by the owner's word.* *Added 27 October 2026 on
the owner's word.* `coverage.json`, `emitted_bytes.json`, `width_audit.json`, `types.tsv`,
`census.tsv`, `casts_fused.tsv` and the docs table are each one file every type row regenerates, so
nearly every merge of master into an open pull request conflicts in them, and the resolution is to
take a side and regenerate by hand. Either regenerate them in CI on the merge result (a job that
commits the regenerated files, or that fails a pull request whose files are stale with the command
to run), or shard each by family or row so that two rows touch different files. **Done when** two
pull requests that each add coverage rows merge with master in either order without a conflict in a
generated file, and a stale file fails CI with its regeneration command.

*Moved to milestone 9's task plan as row 653 on 25 November 2026 (`m9/PLAN.md` 2.6).*
*Added 11 November 2026 by the owner's word; this part stays in milestone 9, outside row 546's
done-when.* Row 546's merge driver (#1293) merges the generated files per key, and a merge of master
into an open branch still pays for them: the driver leaves `option_arms`, the rows' places and the
docs blocks to `dev/varka_regen_generated.sh`, so each such merge is a regeneration on the laptop
and another Build. A digest can also go stale with no conflict at all: each of
`emitted_bytes.json`'s option-arm digests is one hash over every coverage shape, and #1448's body
records four of them stale on master after two merges that each added shapes. Row 546's plan
excluded a CI job that commits the regenerated files, since the fork has no token for one. Two
directions, to be measured against each other: split each generated file and each digest per shape
or family, so two rows in different families touch different files and a digest moves only with its
own shapes; or commit a digest of the generated files' inputs and have CI regenerate and compare,
failing a stale branch with its command. **Done when** a merge of master into a branch that adds
coverage rows needs no regeneration unless master moved the branch's own family, and a stale digest
fails before it reaches master. Since each branch can be fresh at its own head while the merge of
two is stale, that last check runs on the merge result, which is item 129's build of
`refs/pull/N/merge`; this note depends on it.

### Item 122. The option matrix only where a change can move it

*Added 27 October 2026 on the owner's word.* A pull request's option matrix is twelve jobs of
about three hours whatever it changes, and with the PR build's sixteen it fills the fork's 40 slots
with two pull requests in flight. Select the matrix's suites from the changed files, as the
`Varka suites` jobs already split by module: a plan-only change runs none, a test-harness change
the whole matrix, an emitter change the emitter and differential suites under every
configuration. **Done when** the selection is a committed rule with a test, a plan-only pull
request dispatches no matrix, and the nightly still runs the whole matrix so a selection gap shows
within a day.

### Item 123. A register of the upstream behaviours Varka depends on or works around

*Moved to milestone 9's task plan as row 681 on 25 November 2026 (`m9/PLAN.md` 2.11).*
*Added 27 October 2026 on the owner's word.* Varka's answers and tests rest on facts of Spark and
the JDK that a version change can move: SPARK-58482's batch pruning, which leaves NaN out of a
cached batch's statistics (the floating suites run with pruning off because of it); the JIT's
messageless `ArithmeticException` once a `Math.*Exact` site has trapped enough (the error
comparison's tolerance); JDK-8378968's mask miscompile behind `VarkaMaskGuard`; Spark's type
coercion that wraps division and the math functions in casts to double. Keep one register, each
entry with the version that has it, the upstream issue, the Varka code that depends on it and the
test that pins it, so an upgrade of Spark or the JDK has a list to recheck. Row 504 covers the
entries its checks work around; this item is the register as a whole. **Done when** the register
exists, each entry names its pinning test, and the JDK and Spark upgrade checklists read it.

### Item 124. The compile latency of the emitted kernels, read against Umbra's two back-ends

*Added 27 October 2026 on the owner's word, from the audit of the reading notes
(`m8/READING_TRACE.md`).* Kersten, Leis and Neumann, "Tidy Tuples and Flying Start: Fast
Compilation and Fast Execution of Relational Queries in Umbra" (VLDB Journal 2021), is the known
case for a query engine with two back-ends: one that compiles fast so that a query starts at once,
and an optimizing one the engine switches to adaptively when the query runs long enough to pay for
it. The record has never cited it, and it is unread here: nothing below rests on its numbers or its
design beyond that idea. Varka has the same split, but it is HotSpot's: a kernel is emitted in
microseconds (item 92), and the latency is the interpreter and C1 until C2 compiles the loop. Row
408 measured it on a real session in fresh JVMs (`m8/results/VARKA-408-first-query.txt`, merged
with row 441 in #978): C1 refuses the large masked loop methods, so they run in the interpreter
until C2's on-stack replacement lands, about 8 s at 64 entries; splitting the loops below the size
C1 refuses made it worse (14 s at 64 entries, the first ten queries 13 to 19 percent slower); a
warm-up of the loop's shape and a lower OSR threshold were not tried. Items 60, 92 and 105 are three
answers - the warm-up's policy, a per-operation baseline tier, a code generator of our own - and
no measurement sets them against each other. Read the paper first and record what it measured and
how it decides to switch; then time a fresh shape's first queries split into emission, class load,
interpreter, C1 and C2, at row 408's shapes and both widths, from one committed benchmark. **Done
when** the paper's claims are recorded with their pages, the split is committed per shape and
width, and the record says which of items 60, 92 and 105 the numbers favour, or that none pays.

### Item 125. `TryEval` over a fused subtree

*Moved to milestone 9's task plan as row 665 on 25 November 2026 (`m9/PLAN.md` 1.1, G3).*
*Added 30 October 2026 from `m9/VARKA-103.md` 8 (open point 3).* Every `try_` function whose operand
is not one of the arithmetic forms Spark rewrites into a `NULL`-returning node becomes
`TryEval(child)` (`expressions/TryEval.scala:90-97`, `:135-141`, `:229-235`, `:268-274`), which
turns any exception raised in its subtree into a null. Rows 342 and 340 decline it by name, and row
481's `NULL` guard serves a `GuardedRange` only, not a caught exception, so `try_add`,
`try_subtract`, `try_multiply` and `try_divide` over an interval have no builder, nor `try_eval`
over a subtree whose nodes raise (349's plan suggests 350 for a decimal one). A kernel can answer it
where every raising site of the subtree is a guard whose rejection is exact: those guards switch to
`NULL` mode and the subtree's null mask absorbs them; a subtree with a conservative guard or a site
no guard covers declines. **Done when** the rule is built over 481's mode, each `try_` entry over an
interval fuses with a coverage row, and a subtree with an inexact guard is shown to decline.

### Item 126. `d + dt` over a stored `INTERVAL DAY` column

*Moved to milestone 9's task plan as row 666 on 25 November 2026 (`m9/PLAN.md` 1.1, G3).*
*Added 30 October 2026 from `m9/VARKA-103.md` 8 (open point 4, its option (a)).* The date arm reads
a stored `INTERVAL DAY` column as its day offset: row 103's day quotient, narrowed to an int under
the date arm's day guard (`m9/VARKA-103.md` 2.3; `VarkaChronoCompiler.java:527`'s decline today,
where `ExtractANSIIntervalDays` fuses only inside `d + CAST(i AS INTERVAL DAY)`). The form is not in
`m5/PLAN.md` 2.38's list, so it is a scope item rather than a milestone 8 row, by the rule that a
finding becomes a row only when it serves the milestone's done-when. **Done when** `d + dt` over a
stored `INTERVAL DAY` column fuses with a coverage row, a day beyond the date arm's guard declining
to the row engine's error.

### Item 127. Choose each CPU-dependent form on the executor that runs it

*Added 1 November 2026 by the owner's word, from row 503's known limit (`m8/VARKA-503.md`, risk 5,
on branch `varka-503-two-lane-decline`).* Three of milestone 8's choices depend on the CPU: row
538's 64-bit division form (the host's AVX level), row 503's refusal of a long-driven filter
condition at two long lanes on x86, and row 359a's decline of the 128-bit pair's filters on the same
hosts. Each reads the driver's CPU once at planning (`VarkaHostIsa`,
`HOST_TWO_LANE_MASKS_FALL_BACK`), resolves it into `VarkaSessionEmit` and ships it with the plan, so
planning, EXPLAIN and every executor's compile agree and committed outputs are the same on every
machine. Where the executors' vector width differs from the driver's, the choice is wrong for them:
a driver at 128 bits declines filters that AVX2 or AVX-512 executors would run faster, and a wide or
aarch64 driver lets two-lane x86 executors fuse filters that run the Vector API's Java fallback at
about half the row path's speed. Answers are right either way. The item moves each choice to the
executor that compiles the kernel: a two-lane refusal becomes the kernel's own decline, falling
back by batch instead of being planned out; the division form keys the executor's shape cache by
its own CPU reading; and the fusion report says where an executor chose differently from the
driver's EXPLAIN. **Done when** a cluster whose driver and executors differ in vector width runs
each executor's best form, shown by a test that plants a different host on the executor side, and
the fusion report names the executor's choice.

### Item 128. `round` and `bround` of an integral type at a negative scale

*Added 1 November 2026 from `m8/READING_COMET.md`.* `round(i, -2)` and `bround(i, -2)` over
`TINYINT` to `BIGINT` round to a power of ten that can leave the type: LEGACY wraps and ANSI
raises. No milestone 8 row claims these forms over the narrow types (row 344a builds the integral
`round` over `INT` and `BIGINT`), so they are a scope item rather than a row. **Done when** the
forms fuse over every integral type with Spark's answers in LEGACY, ANSI and TRY, the wrap and the
raise each a named case.

### Item 129. Build each pull request merged with current master before it merges

*25 November 2026: milestone 9's task plan takes row 590 of item 138's table, which tests a pull
request merged with master at its Build (`m9/PLAN.md` 2.11); the rebuild whenever master moves
stays here.*
*Added 2 November 2026 from two master breaks that day.* Two pull requests that merge cleanly as
text can still break master together: #1258 changed `requireBaseline` to take a `Fusion` class
while #1261 added a caller passing a boolean, and the two-lane decline (#1262) removed compiler
overloads that #1271 had just started calling. The fork's PR Build tests the branch head, and the
Build on master after each merge is skipped on the fork, so the first to see either break was the
next branch to merge master. The item adds a job that rebuilds a green pull request merged with
the current master (`refs/pull/N/merge`) whenever master moves, compiling the modules either side
touches, and marks the pull request stale when it fails. It is harness work, outside milestone 8's
type goals, so a scope item rather than a row. **Done when** a pull request whose merge with the
current master fails to compile is marked before it can be merged, as the two cases of 2 November
would have been.

### Item 130. One record for the compiler's per-compile settings

*Added 2 November 2026 and folded into item 106 the same day by the owner's word:* item 106's
compile-context value is this record, and its text now carries this item's evidence and
done-when clause.

### Item 131. Let the cost model make the two-lane decline

*Added 2 November 2026 by the owner's word, from the two-lane decline (#1262).* #1262 refuses a
filter condition driven at a 64-bit lane on x86 hosts with two long lanes or fewer, because the
Vector API's mask operations at two lanes run its Java loop there, and keeps the boolean-output
projections, which its pair measured between 0.9X and 2.1X of the row path. The rule is written by
hand for one host shape, and each new type that meets a refused C2 rule would add another. With
row 551's host record as an input, the emit cost model (row 335a's refit) could predict a kernel's
fallback cost on the host and decline where the row path is faster. It waits for row 551 and is
cost-model work after row 335a, so a scope item rather than a row. **Done when** the two-lane
decline is the cost model's prediction, it reproduces #1262's decisions on its measured cases, and
a new refused rule needs a record field and a measurement, not a new decline.

Row 798's mask-free kernels join this item (22 December 2026, when the row closed, by the owner's
answer of 20 December 2026, `m8/VARKA-354.md` 13): `signum`'s long-lane form, the zero-divisor
test of `x / y` and the lane-wise min/max range guard of the ANSI casts and `ym * x`
(`m8/VARKA-798.md` 3, 6 and 8). Each replaces its two-lane decline only when its 128-bit run beats
the row path, by row 798's bars.

*Added 11 November 2026 by the owner's word, widened from the two-lane case.* The two-lane decline
has become a family of rules, one per row: row 503's for long-driven filter conditions, row 596's
for a decimal comparison produced as a value (#1478, open), row 597's for every decimal reader, and
row 603's choice between fixing the masked byte store at 128 bits and declining its shapes by name.
The cost model they would hand over to cannot yet tell the forms apart: `VarkaEmitCost.kindOf`
counts `rint` with and without #1462's NaN blend as one feature, `RoundToIntegral/RINT/DOUBLE`, so a
refit averages two lowerings (#1462's body). The proposal is one admission step per shape, host and
width, which takes the measured costs and item 134's census table and either admits the cheapest
form or refuses with a named reason, starting from `VarkaKernelPlan.Refusal`'s kinds; each row's
rule then becomes a census cell and a measurement. It needs `kindOf` to name every lowering the
emitter can choose, as it already does for `GuardedRange`'s NULL mode; once row 489 lands, the key
is the descriptor's cost kind (item 47), so one place names it. The done-when gains two clauses:
rows 596, 597 and 603's decisions come out of that step with their reasons, and a node whose
descriptor names no cost kind does not construct, while a second lowering of an existing node,
#1462's case, is caught by a test that each lowering the emitter can choose has its own key. The
step is built after item 134's table, as that item says.

### Item 132. A stock arm over the Arrow cache

*25 November 2026: milestone 9's row 655 takes this arm for the timestamp surface (`m9/PLAN.md`
2.11); the other surfaces stay here.*
*Added 2 November 2026 by the lead's decision on row 552's plan (`m8/VARKA-552.md` 7, decision
2).* Spark 4.3.0 is the first release to ship `ArrowCachedBatchSerializer`, opt-in through
`spark.sql.cache.serializer` (SPARK-57268). A stock arm over it, `spark-4.3.0-arrow-cache-jdk25`
(the surface script's `arrow-cache` token on the stock home), would separate what the cache format
is worth from what the kernels are worth on a release, which today only the fork's own
`varka-cache` arm does. It is not in row 552, which switches the existing arms and adds none: the
arm adds a column to every table, and the fork's serializer has moved on from the release's since
`v4.3.0`, so the two caches are not the same format. **Done when** the chains carry the stock
Arrow-cache arm beside the stock default-cache arm, from one run, and the README reads the format's
share from them, or the item records why the release's serializer cannot be compared with the
fork's.

### Item 133. Shrunk reproducers a reader can take in at once

*Added 3 November 2026, from `m8/READING_SQLANCER.md` 7 action 7 and `m8/READING_FUZZING.md` 2 (a)
item 4.* SQLancer's action 7 was proposed on 1 November and recorded nowhere but its reading: the
Spark fuzzer's shrinker re-rectifies a conjunct against its pivot after each move, so a conjunct
under a pivot can shrink (`VarkaSparkFuzz.scala` skips it today), and sets the fixture's cells to
their typed `NULL` or the safe pool's first value. Two moves from compiler reduction join it for
`VarkaShrinker`: Perses's compatible descendant (ICSE 2018 section 4.4), trying the first node of
the same kind and lane on each path up to 4 levels down, where `replacements` tries direct children
only, so `x` in `NarrowLane(IntArith(WidenLane(x)))` or the operands of an `IfElse`'s `Compare` are
out of a move's reach; and C-Reduce's constant pass (PLDI 2012 section 5), each literal set to 0,
then 1, kept if the failure signature holds, where literals are never reduced. Readability only: no
missed bug is on record for any of them. **Done when** each move is in its shrinker with a test that
a planted failure shrinks to the smaller form.

### Item 134. The operator census as a table the emitter reads

*Added 11 November 2026 by the owner's word.* `sql/varka/operator_census.json` records, for one host
and each vector width, whether C2 lowers each operator the plans rely on (I), lowers it and
allocates (I+A), or leaves it to the Vector API's Java fallback (F); other hosts' files sit in
`m8/results/` (`VARKA-329-census-epyc-7763.json`, `VARKA-376-census-neoverse-n2.json` and two more).
No main source reads them, so nothing stops the emitter choosing a form the census puts in the
fallback: row 597's decimal readers fuse at 128 bits on x86, the EPYC 7763's cells put their slot
load and its check in the fallback there (584 bytes a row), and a benchmark found the loss. Where
the census has no cell the same loss goes unseen until a run: row 603's masked byte store at 128
bits on AVX2 has none (its plan adds `int.I2B_store64_masked`), and row 479's boxed `storeMasked` on
hosts without AVX-512BW and row 503's two-lane masks were each found by a benchmark. Row 551's host
record answers named questions from HotSpot's feature list and `x86.ad`; the census measures what C2
did. The proposal: each lowering names the census cells it depends on, the census is committed per
host class and width as a table keyed by them, and planning reads a cell that reads F on the target
host as a predicted fallback cost, not as a refusal by itself: item 131's admission step weighs it
against the measured costs and rejects or swaps the form only where the row path or another form is
predicted faster, as #1262 kept the two-lane boolean projections, which measured 0.9X to 2.1X
although the EPYC 7763's `long.LT` cell reads F at 128 bits. Item 127 decides whose host that is.
This item and item 131 are one piece of work: the table here comes first, and item 131's step is its
only reader, so neither builds an admission rule of its own. An EPYC run then confirms a choice
rather than discovering it. **Done when** every lowering with a census dependency names its cells, a
test fails one that names a cell the census lacks, and, with item 131's step, rows 597 and 603's
cases are decided from the committed table with their measured outcomes. It needs row 551's record
as the table's host key.

### Item 135. A hash-consed IR: one node per structure while planning

*See also item 144, the paths #2205's interner leaves out.*

*Added 11 November 2026 by the owner's word.* Row 559 (#1329) cached each IR node's structural hash,
and the shared chains it measured, 25544 ms to plan at depth 16 before, plan in under 2 ms at depth
20. Its plan (`m8/VARKA-559.md` 3.1) chose that over interning nodes at construction, option (ii),
which VARKA-222 had priced as a second notion of node identity through `Analysis` and `Slots`, and
it lists the walks still taken per path: the lane lifts (`VarkaConditionCompiler.onIntLane` and
`onLongLane`, `VarkaIntegralCastCompiler.onLane`, `VarkaChronoCompiler.rearm`) rebuild a shared node
into distinct equal objects, and `equals` between two disjoint equal DAGs compares a shared node
once per path. Row 561's fuzzer is to draw shared trees 8 to 32 deep to find more. Interning would
give sharing one home: equality is identity, and a walk keyed by identity is correct by
construction. It does not by itself make a recursive walk visit a shared node once: each walker
still needs an identity memo, and the spike gives them one shared per-compile memo rather than a map
each, so its cost is counted, not assumed away. The share it can cut is Varka's compile and emit,
11.7% of the coverage harness's samples (`m8/results/VARKA-510-planning-local.txt`); the 45.1%
beside it is Spark's analyzer and optimizer, which rows 510 and 528 address and this item does not,
and row 541's CSE mismatch is between the gate of Spark's own filter and `GeneratePredicate`, which
Varka's fallback builds, so it lies outside the IR and this item does not settle it. jegg (item 85)
works over hash-consed e-classes, so an interned IR is also its natural input. **Done when** a spike
interns at construction, row 559's chains and row 561's draws plan with the lifts, through the
shared memo, and `equals` linear in nodes, every answer, decline and emitted byte is unchanged, and
the record says whether the identity rework VARKA-222 priced is smaller than priced. It waits for
row 561.

### Item 136. Tests that show they reached the code they name

*Added 11 November 2026 by the owner's word, from two reviews that day.* A test that asserts a
decline or a plan can pass for a reason other than its name's. The review of #1436 (row 578, open)
found its wide `CASE`-without-`ELSE` test asserting a decline reason that the decimal compiler gives
first from the output type alone (`VarkaTypes.decimalOutputDeclineReason`), so the test passes
without reaching the `CASE`; the review of #1425 (row 342, open) found its body saying four forms
decline and still answer as the row engine does, where the test asserts only that they do not fuse
and never runs the query. A `VarkaDecline` is a reason string and the failing expression; it does
not say which rule refused. Two parts: each decline carries its origin, a stable name of the
refusing rule, as `VarkaKernelPlan.Refusal` already carries a kind, so a test asserts the origin
rather than a substring of the reason; and the harness records which IR nodes and lowerings a test
compiled through so a test can assert that a named node was reached. `VarkaCompileObserver` is the
start, not the mechanism: it holds one listener, which `VarkaTestReach`'s recorder takes in the
option matrix's defaults run, it is silent inside `unobserved` compiles, and it reports compile
inputs, results and emitted IR, never a lowering, so the item adds a second listener slot and a
lowering report. Item 82's mutation runs on changed lines are the other check of this kind: a test
that kills no mutant of the code it names shows the same gap. **Done when** declines carry their
origins, the two cases above assert them and fail when pointed at the earlier rule, and a check
lists each test whose named node is never reached.

### Item 137. A normalisation pass before the sharing: equal work found where it is only equivalent

*Added 22 November 2026 by the owner's word, from the question how far Varka's common-subexpression
sharing sees; rewritten the same day on the review's findings.* The emitter shares a node that is
used twice in a loop body (`Slots.bodyUses`, a `HashMap` over the IR record, whose key is record
equality with a cached hash, `m8/VARKA-559.md` 2.2). That finds identical work and nothing that is
only equivalent: `a + b` and `b + a` are two nodes, and so are `(a + b) + c` and `a + (b + c)`. Some
normalisation exists, in the compilers and not as a stage. A comparison against a constant puts the
literal on the right (`VarkaConditionCompiler.swapped`), the `IN` list sorts and deduplicates its
elements so that the shape hash is deterministic, and `VarkaRangeAnalysis.guardColumns`, called from
`DeclineSink`, rebuilds the IR through `VarkaVectorIR.withChildren` before emission, working from
operand positions (`VarkaOperandPosition.restrictedOperands`, matched by instance). Spark has
already done what its plan can: `ConstantFolding` replaces every foldable expression, except one
that would raise inside a conditional branch, and `ReorderAssociativeOperator` reassociates integral
`Add` and `Multiply` chains and merges their literals. Spark has no algebraic rule for the math
functions. What a pass can still find is inside a kernel: operands the lowering put in different
orders, and equal work the compilers introduce themselves.

This item adds a pass that runs before the use count and puts equivalent nodes in one form. It is
bound by two standing milestone-8 rules: the answer is bit-identical to Spark's, and "the emitter
never commutes a floating `+` or `*`" (`m8/PLAN.md` 1.1 item 4 and its NaN paragraph,
`SCOPE_STANDARD_MODE.md` 3.5; the `IntArith` documentation keeps Spark's operand order at a floating
lane). So every rule below is stated for an integral lane, and a floating form is out unless the
owner changes those rules and the oracle that checks them.

Rule (1), *operand order for a commutative operation on an integral lane*: `ADD` and `MUL` under one
overflow mode, the bitwise operations, `Greatest` and `Least`, and equality, children sorted into
one order. An integral sum or product commutes exactly under every overflow mode. It does not move
which error is raised first: under `FAIL`, `a / b + c / d` with two zero divisors reports one
operand's context, and `AND` and `OR` short-circuit from the left, so `x <> 0 AND 1 / x > 1` guards
its right side. So a pair is reordered only where neither child can raise, and a case that reorders
one that can must keep the first error and the first guard, with a test for it (`m8` row 394's
raise-order tests are the model). A floating `Greatest` and `Least` are not commutative either,
since `greatest(-0.0, 0.0)` is `-0.0` and `greatest(0.0, -0.0)` is `0.0`, so they are left out with
the floating `+` and `*`.

Rule (2), *identities that hold in the lane*: an association of `WRAP` integer sums, where the
wrapped result is the same. Under `FAIL` the point at which an overflow raises moves with the
association, so a `FAIL` sum is not reassociated, and no floating association is made, since
floating addition is not associative. Spark's `ReorderAssociativeOperator` already does this for the
chains it sees in the plan, so the rule is scoped to what remains after it, and the spike counts how
much that is before building it. A rewrite that Spark's plan did not make is also here, such as the
sum of two day counts in `date_add(date_add(d, a), b)`, which item 85's probe folded to one
`date_add(d, a + b)` under `WRAP`.

Rule (3), *constant folding inside the kernel*, is narrow. Literals are of two kinds. A
`LiteralSlot` carries no value: the value is in the literal table, and the shape key counts it, so
folding two of them would put a value into the shape and break the sharing of one compiled shape
between queries that differ only in their literals. Several nodes hold a value in the IR and so in
the shape key already: the divisor and bound of `ConstDivide`, the divisor, multiplier and shift of
`BoundedDivide`, the range ends of `GuardedRange`, the level of `TruncDate`. Rule (3) may fold only
among the second kind, and each fold is a measured decision.

Where it runs matters, and the first spike answers it. The pass sorts children by their shape key,
but a shape key holds the first-occurrence indices of columns and literals, assigned in source order
before any reordering, so sorting by them gives one form inside a kernel and not across queries: `(x
+ 1) + (y * 2)` and `(y * 2) + (x + 1)` still get different slot numbers. A cross-query canonical
form needs the pass to run before slot numbering or to renumber after it, which is also item 85 step
6 (shape-cache keys from a canonical form). It must also run in a stated place relative to
`guardColumns`, and treat the operands that `restrictedOperands` names by position as fixed or carry
the position with the node.

How it is built is the open question, and item 85 has the design inputs: a rule engine over
hash-consed e-classes (jegg) writes the commutative, associative and identity rules as patterns that
carry the overflow mode, extracts the cheapest form by a cost function, and reads an interned IR
directly (item 135). A cost function that sees one node and not its children's facts is what blocked
item 85's steps 3 and 4, and the same holds here, since Varka's costs depend on the children (a
scalar over slots is hoisted, a value constant for the batch is free). The simpler route is a
fixed-order canonicalisation, but not in the IR's constructors: the records compute their `hash` in
the compact constructor and the compilers read operands by position (a literal on the right of a
`Compare`), so a constructor-level reorder changes `equals` and `withChildren` for every caller, the
shrinker included. It is a separate pre-emission pass.

**Done when** row 632 has said what the structural sharing costs and buys today for the one case it
measures (`exp(x)` and `exp(x) * 2` as two outputs), which is only the first of this item's
preconditions, so the spike also reads commuted and associated variants of the same projections; a
spike builds rule (1) as the fixed-order pass and rules (1) and (2) as the e-graph pass; the record
states, for the exp, log and hyperbolic ports and for the coverage table's projections, the distinct
nodes, the method bytes and the compile time of each against the present emitter, with a line it
must meet to go on (no node, byte or compile-time regression on any shape, and a stated minimum
share of the corpus whose nodes or bytes fall); every answer, decline and emitted byte of a shape
the rules do not touch is unchanged (the bytes oracle); every answer under a rule is held to its
oracle by the sweeps and the fuzzers, with the raise-order cases above among them; and the exact
default is stated per rule in the coverage table's verification column. It waits for rows 631 and
632 and for item 135's spike.

### Item 138. Moved from milestone 8 on 23 November 2026

The mid-course review of milestone 8 (`m8/PLAN.md` 12) set the rule that a finding moving no
census cell goes to this catalogue (12.3). On 23 November 2026 the owner applied it to the open
rows: a row stays in milestone 8 if it blocks the close or serves the milestone's goal, the new
types and their casts and math; the 40 rows below, and steps 2 and 3 of row 637 (its line below),
do neither and moved here, on the precedent of
items 15, 39 and 81: text and task numbers unchanged, each row still in `m8/PLAN.md` with a note
at its head, and each row's own plan file moved beside this catalogue, as `VARKA-64.md` and
`VARKA-73.md` were, with a note at its head. None is ordered against this catalogue's spine; each
re-enters with its own argument, and the reason it left is the start of that argument.

Row 493, read the same day, was withdrawn instead: row 507's bins replaced the shards it
balances (`m8/PLAN.md` row 493). The shard code it merged (#1023: `dev/varka_matrix_shards.py`,
`sql/varka/matrix/seconds.tsv` and `dev/varka_matrix.sh --shard`) stays in the tree unused by the
weekly matrix; removing it is carried here.

*Corrected 23 November 2026:* this item first listed 42 rows. Row 638 was among them, and the
owner returned it to milestone 8 the same day, since the local gate's sweep is the throughput
limit. The owner then returned row 637's step 1, the first stage, too: row 638 plans from its
`dev/varka_matrix_scope.py`, and the fork's slots are the other throughput limit. Row 637 and
its plan file are therefore in milestone 8 again (`m8/VARKA-637.md`), and this item keeps only
its steps 2 and 3, the optional path tiers, `--replay` and the `auto` default.

| task | what it is | where its design is | why it left milestone 8 |
| ---: | :--- | :--- | :--- |
| 404 | The int-lane reference arm's rate follows the tiered JIT | `VARKA-404.md` | a JIT reading of one benchmark arm on the int lane, not a new type |
| 430 | A kernel warmed inside the sanitizer's window deoptimizes outside one | `VARKA-430.md` A | a sanitizer profile fix that matters only under `sanitizeMemory` |
| 431 | `NullSafeEqual` in the IR fuzz grammar and the cost model | `VARKA-431.md` | fuzzer reach over shapes that fuse already: it moves no census cell |
| 432 | Mixed-lane `BitOp` and `BitCount` draws | `VARKA-431.md` | fuzzer reach over shapes that fuse already: it moves no census cell |
| 433 | The composition fuzzer reads two literal tables | `VARKA-433.md` | fuzzer reach over shapes that fuse already: it moves no census cell |
| 434 | `cast(l AS int) + i` at 128 bits: the epilogue's long mask | `VARKA-434.md` A | an epilogue speed-up over the existing int and long lanes, not a new type |
| 435 | The mask-count test read from `VarkaEmitTrace` | `VARKA-434.md` B | a test that goes with 434 |
| 436 | `p IS TRUE` and the guard under a null test | `VARKA-436.md` | a filter guard rule measured over a date column, not a new type |
| 437 | The sanitizer window's scan of every range | `VARKA-430.md` B | a sanitizer probe that goes with 430 |
| 472 | Matrix premises declared and enforced | `VARKA-472.md` | harness work on the existing lanes: it moves no census cell and serves no new type |
| 483 | The Varka-scoped CI jobs split by suites | the row | CI or tooling work: it moves no census cell and serves no new type |
| 491 | Selects without the long-to-mask round trip on AVX2 | `VARKA-491.md` | the fix merged; only its cost on both instruction sets is left, a measurement on no new type |
| 507 | The option matrix in 25 minutes | the row | CI or tooling work: it moves no census cell and serves no new type |
| 508 | A pull request's matrix reruns only what it moves | the row | CI or tooling work: it moves no census cell and serves no new type; step 2 is parked on `fork/attic/varka-508-split-units` |
| 511 | A post for Spark application developers on testing below the session | `VARKA-511.md` | a side post, not the milestone post (355) |
| 512 | A plan's number is checked against the results file it cites | the row | CI or tooling work: it moves no census cell and serves no new type |
| 513 | No bin waits on a slow setup step | the row | CI or tooling work: it moves no census cell and serves no new type |
| 515 | A Markdown change to the docs builds the site, not the API docs | the row | CI or tooling work: it moves no census cell and serves no new type |
| 516 | The Build's Varka jobs split by their suites' current times | `VARKA-516.md` | CI or tooling work: it moves no census cell and serves no new type |
| 517 | The fuzz suites skip each composition a configuration does not move | the row | CI or tooling work: it moves no census cell and serves no new type |
| 518 | The catalyst suites recorded and skipped by the tests a configuration moves | `VARKA-518.md` | CI or tooling work: it moves no census cell and serves no new type; its code is parked on `fork/attic/varka-518-catalyst-reach` |
| 520 | A Varka pull request's Build compiles only what it changed | the row | CI or tooling work: it moves no census cell and serves no new type |
| 522 | The weekly option matrix on the fork | `VARKA-522.md` | CI or tooling work: it moves no census cell and serves no new type |
| 525 | The fork's master follows Varka's and keeps the caches | the row | CI or tooling work: it moves no census cell and serves no new type |
| 526 | The harness skips an expression a configuration does not change | the row | harness work on the existing lanes: it moves no census cell and serves no new type |
| 527 | Spark's answers computed once, at the defaults | the row | harness work on the existing lanes: it moves no census cell and serves no new type |
| 528 | The harness plans each query once a run | the row | harness work on the existing lanes: it moves no census cell and serves no new type |
| 529 | A new session-checking suite is flagged toward the harness | the row | CI or tooling work: it moves no census cell and serves no new type |
| 530 | Every CI failure and flake in one ledger | the row | CI or tooling work: it moves no census cell and serves no new type |
| 531 | The fork's master runs a full option matrix after every merge | `VARKA-531.md` | CI or tooling work: it moves no census cell and serves no new type |
| 532 | The kernel checker defines each kernel once | the row | harness work on the existing lanes: it moves no census cell and serves no new type |
| 537 | The exhaustive sweeps on CI, and a sweep filter proven to select | `VARKA-537.md` | CI or tooling work: it moves no census cell and serves no new type; most of it is done through row 573 |
| 539 | An emission outside every reach window warns | `VARKA-539.md` | CI or tooling work: it moves no census cell and serves no new type |
| 546 | Generated files that concurrent pull requests do not hand-merge | `VARKA-546.md` | CI or tooling work: it moves no census cell and serves no new type; merged as #1293, question 1 went to row 547 |
| 547 | Each row records the options that change its emitted code | `VARKA-547.md` | CI or tooling work: it moves no census cell and serves no new type |
| 561 | A fuzzer that draws deep, shared trees | the row | fuzzer reach over shapes that fuse already: it moves no census cell |
| 590 | A pull request's Build tests it merged with Varka's master | `VARKA-590.md` | CI or tooling work: it moves no census cell and serves no new type. *Moved to milestone 9's task plan on 25 November 2026 (`m9/PLAN.md` 3); its plan stays in `m9/`.* |
| 625 | A push check for an option change | the row | CI or tooling work: it moves no census cell and serves no new type |
| 627 | One benchmark slug per CPU | the row | CI or tooling work: it moves no census cell and serves no new type |
| 637 | Steps 2 and 3 only: a pull request's matrix runs what its diff can move (path tiers, `--replay`, the `auto` default) | `m8/VARKA-637.md` 3.2, 3.5 and 7 | CI or tooling work: it moves no census cell and serves no new type; step 1, the first stage, was returned to milestone 8 |
| 642 | An emit option declared in one place | `VARKA-642.md` | CI or tooling work: it moves no census cell and serves no new type. *Moved to milestone 9's task plan on 25 November 2026 (`m9/PLAN.md` 3); its plan stays in `m9/`.* |

Two findings of rows marked done the same day come here too, since neither moves a census cell:

* **Row 406's late tier-4 request.** The fix of row 407 removed the slow cells, but why a slow
  arm's tier-4 request came 37 s late is not read (`m8/results/VARKA-406-slow-mode.txt`).
* **Row 563's owed follow-up row.** The push check's third-round review listed gaps in R1, R2
  and the hook, and open point 2 asks for a source stamp in each generated file's header
  (`m8/VARKA-563.md` 4).

### Item 139. The exact grouping capped at the groups the driver can afford

*Added 24 November 2026, from `m8/PLAN.md` row 644.* Under the unrolled driver, which cannot
split into stages, a class the exact grouping makes can be over the byte budget on its driver
alone (the table driver without `splitDriver` cannot split either, but no draw has shown it): the exact grouping may take one
group more than the greedy one for fewer ops, and each group adds two calls to the driver (52
bytes in the masked unrolled driver). `SizeLoop.fallBack` then drops the exact grouping. Before
it does, the exact grouping should retry with its groups capped at what the driver can afford,
read off the measured driver, through a best-partition search with a group cap. The retry cannot
always succeed: the greedy driver can be over too, a saved prefix can add bytes to each call, and
the splits' forced starts can need more groups than the cap. So the emitter records the reason
of each fallback, and `VarkaGroupingBoundSuite` replaces its excuse of one fallback for a
composition with a fallback allowed only for the reason that no capped grouping fits. **Done
when** that test holds this claim under `driverOutputTable=false` on every seed of the draw it is
run on (`-Dvarka.groupingBound.seed`).

### Item 140. Moved from milestone 8 on 27 November 2026

Milestone 8's open rows were read against its done-when list on 27 November 2026, and the owner
decided the same day what its close needs (`m8/PLAN.md` 12.5). The 34 rows below gate no item of
that list and moved here whole, or with what is left of them, on the precedent of item 138: text
and task numbers unchanged, each row still in `m8/PLAN.md` with a note at its head that says what
of it is merged and stays done. Three more lines are parts of rows that stay behind: the unbuilt
parts of rows 344 and 337, which the owner's decision 1 moved under the named gap of the census
target, and the unbuilt 349c of row 349, which follows row 157 and joined them on 19 December 2026.
A fourth line, the eight `PORT` arms of row 345, moved here by decision 3 and has since
returned whole to milestone 8 (`sinh` and `cosh` on 28 November 2026, `pow` on 29 November 2026,
and `hypot`, `asin`, `acos`, `atan` and `atan2` on 10 December 2026; row 345's line maps each port
to its m8 row). Unlike item 138, no plan file moves with this item: each stays at
`m8/VARKA-<n>.md`, where the row's unmerged branch, if it has one, still edits it. The branches
named are local, unmerged and kept. None of the rows is
ordered against this catalogue's spine; each re-enters with its own argument.

Five rows of the same reading went to milestone 9's task plan instead, not here: 577, 604, 579, 609
and 646 (`m9/PLAN.md` 3.2). Row 544 was withdrawn, overtaken by #1708. Row 332's three lines
are parts of a row that closed in milestone 8 (`m8/VARKA-332.md` 11.7). Row 352's eight lines are
parts of a row that closed in milestone 8 (`m8/VARKA-352.md` 11.7).
Row 347's lines are parts of a row that closed in milestone 8 (`m8/VARKA-347.md` 11.8).
Row 356's three lines are parts of a row that closed in milestone 8 (`m8/VARKA-356.md` 12.8).

| task | what it is | where its design is | why it left milestone 8 |
| ---: | :--- | :--- | :--- |
| 27 | A boolean output's bits packed after the loop behind an option, measured (steps 5 and 6), and the alias `!` over `BOOLEAN` | `m8/VARKA-27.md` | item 1's boolean output holds without it (#1226, #1235); `!` is one census entry and pair, named under item 2's gap; `varka-27-boolean-output-r` (4 commits, 22 November 2026) is kept |
| 157 | 157c: the decimal store's two arms in the benchmark, the verdict per width and the runner census columns | `m8/VARKA-157.md` | the store and the producers merged; what is left is a measurement that moves no census cell; no branch |
| 332 | 332's first gap of the review of 2 November 2026: a `BIGINT` narrowed to `TINYINT` or `SMALLINT` at the root of a long kernel, stored under a masked store at two long lanes or with no lane count baked, takes the Vector API's Java loop on AVX2 or declines with its reason | `m8/VARKA-332.md` 11.3 decision 4 | a decline or slow path with its reason, which item 3 of `m8/PLAN.md` 1.1 accepts |
| 332 | 332's second gap of the review of 2 November 2026: `CAST(y AS BOOLEAN)` or `CAST(b AS TINYINT)` beside a `BIGINT` column declines the kernel, with its reason | `m8/VARKA-332.md` 11.3 decision 4 | a decline with its reason, which item 3 of `m8/PLAN.md` 1.1 accepts |
| 332 | The speed of the integral-interval casts 332c fused, which no section of `VarkaIntegralCastBaselineBenchmark` times: a baseline of them on code before 332c, then the fused run | `m8/VARKA-332.md` 11.3 decision 6 | item 3 asks that the pairs fuse and are proven, not a speed |
| 337 | 337b only: `hash` and `xxhash64` over a decimal above 18 digits; with it the grammar productions, `hash.smt2`, two planted faults, the baseline and the spike | `m8/VARKA-337.md` | the owner's decision 1: two census pairs, each function's `dec`, named under item 2's gap; the rest of the row is done (#1566, #1573, #1711); unbuilt, no branch |
| 344 | 344a3, 344b and 344c only: `BIGINT` rounding at a negative scale; `floor`, `ceil` and `ceiling` over the narrow and floating types; `factorial` and `width_bucket`; the `rint(-NaN)` probe and the measurement | `m8/VARKA-344.md` | the owner's decision 1: 13 pairs of `floor`, `ceil` and `ceiling` (12 since row 622 credited `ceiling` over `INT`), `factorial`'s one and `width_bucket`'s four, named under item 2's gap (rows 622 and 623 give the integral `ceil` pairs and `factorial` their reason); the rest of the row is done (#1257, #1350, #1404, #1418); unbuilt, no branch |
| 345 | The eight `PORT` arms with no Varka expansion: `pow`, `hypot`, `asin`, `acos`, `atan`, `atan2`, `sinh` and `cosh` (*28 November 2026*: `sinh` and `cosh` leave this item, back in milestone 8 as row 357's part 357b with a `tanh` port, by the owner's word of that day, `m8/VARKA-357.md` 12; six arms stay here; *29 November 2026*: `pow` leaves as well, back in milestone 8 as row 358's part 358f, by the owner's answer 2(b) of that day, `m8/VARKA-358.md` 12; five arms stay here, `hypot`, `asin`, `acos`, `atan` and `atan2`; *10 December 2026*: `hypot`, `asin`, `acos`, `atan` and `atan2` leave as well, back in milestone 8 as rows 747 to 751 (`asin` 747, `acos` 748, `atan` 749, `atan2` 750, `hypot` 751), by the owner's word of that day, `m8/PLAN.md` 12; no arm of this row stays here) | `m8/VARKA-345.md` 2.1; `m8/PLAN.md` 13.2 item 4 | the owner's decision 3: a port is an option arm and moves no census pair, and item 5 is read as met without them; `vfdlibm` 0.3.1 holds the library half of all eight; row 345 stayed in milestone 8 for `log1p`'s port, which merged as #1877, and all eight arms have since returned there |
| 347 | The cache layout of 2.6: DECIMAL(p <= 18) cached as 8-byte longs, every reader of the cache changed; due by the owner's rule of 27 October 2026 (`BIGINT` load-only over the best form: 1.67 and 4.41 at 256 bits, 74.12 and 259.44 at 128 bits) | `m8/VARKA-347.md` 2.6, 11.3 decision 3 | a row of its own by the owner's answer to question 1 of section 8 |
| 347 | A condition-shaped measurement of `decimalIntLane`, the int arm for literal-free conditions over decimals of up to 9 digits, then its default | `m8/VARKA-347.md` 11.3 decision 4 | `VarkaDecimalLoadBenchmark` times the int arm under value chains only, so no committed number can flip it |
| 349 | 349c: the projections' rows, the `decimalMulIntInputs` reading and measurement | `m8/VARKA-349.md` 5, 10 | the owner's word of 19 December 2026: it follows row 157, which is here; 349a and the baseline merged and the row stays done in part; unbuilt, branch `varka-349c-projections` (8 commits, 20 November 2026) is kept |
| 352 | The TLP oracle's raise rule under ANSI and its second pool of values | `m8/VARKA-352.md` 2.4 | no item of `m8/PLAN.md` 1.1 names it (11.3 decision 2) |
| 352 | The fuzzers' cross-mode properties: one tree under LEGACY, ANSI and TRY, its answers held to each other | `m8/VARKA-352.md` 2.6 | no item of `m8/PLAN.md` 1.1 names it (11.3 decision 2) |
| 352 | The IR fuzzer's cast productions between every pair of types | `m8/VARKA-352.md` 2.5 | no item of `m8/PLAN.md` 1.1 names it (11.3 decision 2) |
| 352 | The generators' sweeps: specials beyond the value sources, the decimal shapes sweep, the tie windows | `m8/VARKA-352.md` 2.5 | no item of `m8/PLAN.md` 1.1 names it (11.3 decision 2) |
| 352 | The Spark-level fuzzer's run in CI's nightly | `m8/VARKA-352.md` 2.7 | no item of `m8/PLAN.md` 1.1 names it (11.3 decision 2) |
| 352 | Refits A and B of the committed IR sequences | `m8/VARKA-352.md` 2.3 | rows 431 and 432, which refit A was to take, moved to milestone 9 on 23 November 2026 (11.3 decision 2) |
| 352 | The catalyst grammar's decimal operand types, from Spark's rules | `m8/VARKA-352.md` 2.5 | no item of `m8/PLAN.md` 1.1 names it (11.3 decision 2) |
| 352 | The composition fuzzer's kernel tests over narrow, boolean and decimal inputs | `m8/VARKA-352.md` 10.4, step 2d | a third fuzzer, which item 1 of `m8/PLAN.md` 1.1 does not name (11.3 decision 3) |
| 356 | The IR fuzz productions of the per-lane calls (`MathUnary`'s call members) and of `MathBinary`, at full strength, with the open-NaN rule in the fuzzer's compare; `VarkaIrFuzzSuite.scala` excludes them and says "left for a later milestone" | `m8/VARKA-356.md` 9, 12.1; `m8/VARKA-358.md` 10 q3 | the owner's word of 15 December 2026, at row 356's close: a default of `m8/VARKA-358.md` 10 q3, not a gate of item 5 of `m8/PLAN.md` 1.1; nothing built |
| 356 | The live-word narrowing: the per-lane call skips null and masked lanes | `m8/VARKA-356.md` 2.2, 12.7 q3 | the owner's word of 15 December 2026: the bits do not depend on it, and q3's default was "not built"; nothing built |
| 356 | The vectors files `sql/varka/math/<fn>.vectors`: a format and a loader, the fixed vectors now living in the suites | `m8/VARKA-358.md` 10 q4 | the owner's word of 15 December 2026: its second reader is row 367, which is already in this item; nothing built |
| 360 | A pair operand of a class K sum rescaled by more than 18 digits: the guard would need `10^(38 - k)` with `k >= 19`, and no form of a pair times such a constant is built; it declines, "a decimal sum capped at 38 digits over a wide operand rescaled by more than 18 digits is no row's in this milestone" | `m8/VARKA-360.md` 360c2 step 1, last row | a decline with its reason, which item 3 of `m8/PLAN.md` 1.1 accepts; the exact sum may still fit, so the row engine answers |
| 367 | The opt-in math mode's measurement: the probe's second part, a run on each of three host libraries, the worst-case tables | `m8/VARKA-367.md` | item 5 holds without it while the opt-in mode contracts no entry, which was not checked: if the contract table holds one, the row is owed before milestone 8's close; `varka-367a1-r2` (8 commits, 23 November 2026) is kept |
| 368 | 368c: Spark's hash suite run under Varka | `m8/VARKA-368.md` | item 3's clause is the cast half, merged (#1636, #1646, #1669); `varka-368c-hash-suites` (17 commits, 23 November 2026) is kept, over the size cap |
| 369 | The Spark-level fuzzer's count arm, its reproducer and its planted faults | `m8/VARKA-369.md` | fuzzer reach that no item of 1.1 names; three stacked branches kept: `varka-369-fuzz-count-arm` (5 commits), `varka-369a2-reproducer` (7), `varka-369a3-plants-r` (10), all of 23 November 2026 |
| 375 | Masks built without `fromLong`: the Arm canary's run, the matrix configuration and four review findings | `m8/VARKA-375.md` | the arm merged (#1568); what is left serves no item of 1.1; no branch |
| 383 | The long lane's warm-up: `uncountedMainLoop` read on an idle machine over 144 draws, the runner tooling, the default | `m8/VARKA-383.md` | warm-up on the existing long lane, not a new type; the arm merged (#1622); `varka-383-profile-predicate` (5 commits, 20 November 2026) is kept |
| 476 | A fresh JVM's first narrow batch measured against the warm-up | `m8/VARKA-476.md` | a measurement of merged warm-up arms (#993); nothing built, no branch |
| 479 | The part-form load, one load and whole stores an iteration | `m8/VARKA-479.md` | a 128-bit performance arm; nothing built, no branch |
| 481 | The checked narrow multiply through the range guard (steps 3 and 4) | `m8/VARKA-481.md` | a refactor of a multiply that fuses today; no branch |
| 487 | The census held to the compiler | `m8/VARKA-487.md` | it finds under-claims only; the census check item 2 names is row 328's; nothing built, no branch |
| 490 | Formal verification caught up with the new types: the narrow arithmetic rows refined in three modes, `TINYINT`'s ANSI pairs swept whole | `m8/VARKA-490.md` | item 3's SMT clause holds without it (`casts.smt2`, #1291, and the both-solver nightly); no branch |
| 504 | Every check the done-when rests on proves it can fail: the differential's completeness, the changed-option-arm and skipped-row plants | `m8/VARKA-504.md` | parts 1 and 2 merged (#1634, #1662); tests only, no census cell; no branch holds unmerged work |
| 506 | The decimal kernels' proofs rendered from the IR: 506b3, 506c and the proofs of 360 to 363's planted faults | `m8/VARKA-506.md` | waits on rows 359 to 363, which gate milestone 8's close themselves; `varka-506a2-arm-loads` (5 commits, 10 November 2026) is kept |
| 550 | Narrow kernels' epilogues without AVX-512BW: the narrow-driven epilogue at an unbaked lane count | `m8/VARKA-550.md` 8, question 3, and 11 | **its done-when does not hold**: `BYTE` at 256 and 512 bits and `SHORT` at 512 are still masked, and the form waits on the owner's unanswered question 3; parts 1 and 2 merged (#1672, #1686); no branch |
| 551 | One record of what the host's C2 lowers, its readers, the mask guard and the epilogue pair | `m8/VARKA-551.md` | after row 550; nothing built, no branch |
| 570 | The option matrix's rerun workflow (step 4) and a planted-straggler dispatch (step 5) | `m8/VARKA-570.md` | CI or tooling work; the watchdog merged (#1659); `varka-570b-matrix-rerun` (3 commits, 20 November 2026) is kept |
| 597 | No decimal-reading value slower than the row path at two long lanes: 597a, its 36 baseline sections, alone (*28 November 2026:* 597b, the decline, went back to milestone 8 by the owner's word, `m8/PLAN.md` row 597) | `m8/VARKA-597.md` | a 128-bit performance arm, which milestone 9's row 680 reads; nothing built, no branch |
| 600 | 600b: the three `L2F` forms measured on the runners at both widths, and the default per width | `m8/VARKA-600.md` | a performance arm, which milestone 9's row 680 reads; 600a merged (#1625); no branch |
| 601 | 601b: the row copy of a split filter measured at both widths, scored, and the decline rule | `m8/VARKA-601.md` | a performance arm, which milestone 9's row 680 reads; 601a merged (#1664); no branch |
| 603 | 603c and 603d: `OVERLAP`, the int lane's per-row epilogue, and the narrow store's default at 128 bits | `m8/VARKA-603.md` | a 128-bit performance arm, which milestone 9's row 680 reads; #1508, #1546 and #1565 merged; no branch |
| 605 | `nullif(ntz, ntz2)` settles to C2 code under the memory sanitizer | `m8/VARKA-605.md` | it closes on row 383's rerun and goes with it; the readings merged (#1621); no branch |
| 611 | The checked `BIGINT` multiply's option B, redesigned with a pinned shape whose bytes it changes | `m8/VARKA-611.md` 9.2 | item 6 names row 104, which fuses by option A; #1626 merged and #1689 reverted it; the pin test's split comes first; no branch |
| 624 | `decimal` split by representation in the census inputs | the row | item 1 is read from `coverage.json`; the close quotes the summary's per-band line as an upper bound; nothing built, no branch |
| 626 | The width audit's regeneration: the 600-second clause | the row | #1603 merged; the clause was never shown, and the audit's cost is `m9/PLAN.md` row 695's; no branch |
| 628 | A value-position `BIGINT` compare declines at two lanes | the row | a 128-bit performance arm, which milestone 9's row 680 reads; nothing built, no branch |
| 631 | Common reductions shared between the fdlibm ports of one input | the row | the ports are option arms; waits on row 632; nothing built, no branch |
| 632 | Two calls of one math port, measured | the row | a measurement of option arms; nothing built, no branch |
| 636 | Decide what a math port does at two 64-bit lanes | the row | an option arm's speed at two long lanes; nothing built, no branch |
| 637 | 637b, the failed-bin lookup, and step 1's two dispatches, a live week's counts and four predictions (its steps 2 and 3 are in item 138) | `m8/VARKA-637.md` 4 and 10 | CI or tooling work; 637a merged (#1679); `varka-637b-failed-bins-first` (12 commits, stacked on 637a's, 25 November 2026) is kept |
| 638 | The arm sweep runs on vecbricks/varka's runners, not on the laptop | `m8/VARKA-638.md` | CI or tooling work; #1678 since lets vecbricks/varka run a pull request's whole matrix, so the owner may withdraw it; nothing built, no branch |
| 641 | The bounded magic `BIGINT` to `DOUBLE` form at two long lanes | `m8/VARKA-641.md` | an opt-in form's speed, which milestone 9's row 680 reads; nothing built, no branch |
| 643 | `VarkaFallbackReasonSuite`'s random red bin: a failure message that shows the cause, then the cause and its fix | the row | **the cause is unknown and the bin can still fail at random in any option matrix**; it moves no census cell; nothing built, no branch |
| 645 | Share one value for Spark-equivalent floating subexpressions instead of declining | the row | item 4 holds by row 341's decline (#1681); an option arm; nothing built, no branch |
| 646 | An emitter that keeps fewer live 256-bit vectors on AVX2, and puts rare lanes in blends a port can compute (as vfdlibm did for `tanh`) | `m8/VARKA-715.md` 9, 3.4 and 8.2 step 6 | an emitter change is milestone 10's (row 715's owner answer of 30 November, question 2); the sweep exposed `sinh`'s per-lane call at 8 windows of 1,024 depths (1.35 to 1.37 times the median), `cosh`'s at 8 on the ordinary class (1.40 to 1.41) and 6 on every-row-special (1.51 to 1.71), and vfdlibm's public `atan2` at 16 (1.26 to 1.47), while no port shows a window; its cheap exposure check is a count of spill copies in the loop, from the disassembly `VarkaAssemblySuite` already reads |
| 647 | `pow`'s vectorised negative-`x` path: lines 131-144's `yisint` and sign `s`, admitting a negative `x` with an integer `y` in the vector body, with a `vfdlibm` lemma of its own | `m8/VARKA-358.md` 12.8.2 question 1 | the condition it names fires: 358f5's `negative x, y = 3` table costs the finish 2.68 times the port's `ordinary` time (72.982 against 19.825 ns a row); nothing built, no branch |

Leftovers of rows marked done the same day come here too, since none is in its row's done-when:

* **Row 617's default.** The planner weighs a part run by its own seconds only under the option
  `--part-weight part-seconds`; that option as the default and the report job's refresh of the
  part-run file wait on the owner's word (`m8/VARKA-617.md` 12, decisions 8 and 9).
* **Row 630's other walks.** The row's four parts made the shape hash, the shape key's equality,
  the lane lifts and the reproduction cheap on a deep shared chain; the other per-path walks of
  `m8/VARKA-559.md` 2.3 are not measured at depth 64.
* **Row 629's other lanes.** The narrow and `FLOAT` lanes keep a chain cap of 16 until a depth
  benchmark measures them, and no arm prices the calendar chains or the bounded divisions that the
  int lane now admits to 64.
* **Row 350's leftovers.** 350d, the `LIMB_MAGIC` arm measured against `GUARD` at the twelve
  `(p, k)` pairs; the planted multiply-then-check fault of row 504's kind; and the cast rows'
  refinement in `decimal_refinement.smt2` (`m8/VARKA-350.md` 10.4 and 12, the owner's answers 1
  and 3 of 28 November 2026). The floating targets past the two exact precisions are row 366 of
  `m9/PLAN.md`, not this item.

### Item 141. The floating remainder past a quotient of 2^53

*Added 7 December 2026, from `m8/PLAN.md` row 346, on the owner's answer of
28 November 2026 to question 3 of `m8/VARKA-346.md` section 12.* Row 346's
`FloatRemainder` (`%`, `mod`, `try_mod` and `pmod` over `DOUBLE` and `FLOAT`) takes one
truncated quotient and one FMA, exact while `|x / y|` is below `2^53`
(`m8/VARKA-346.md` 2.5); a batch with a live lane at or past it declines under
`REMAINDER_BAND`, and the row engine answers. SLEEF's `xfmod` covers the rest by a loop
of at most 21 such passes, each exact, that leaves when every lane's remainder is below
`|y|` (`m8/READING_SLEEF.md` 2 and 4). **Done when** the remainder fuses at every
quotient, behind an emit option whose losing arm is the declined band; its pass loop
has a proof file of one pass and a bound on the pass count for binary64 and binary32;
`VarkaFloatingBaselineBenchmark` times a section whose operands lie past the band; and
the census reason of the four forms no longer names the band.

### Item 142. Moved from milestone 8 on 14 December 2026

The owner decided on 14 December 2026 which open rows of milestone 8 leave it (`m8/PLAN.md` 12.5):
the 15 rows below (13 since 16 December 2026, when row 774 came back to milestone 8, and row 782, which the owner had moved back on 15 December: their lines say so), whole and unbuilt except where a branch is named, text and task numbers
unchanged, on the precedent of item 140. Nine were filed on 12 and 13 December, after the close
path, and no item of 1.1 names them: 773, 774, 776, 781, 782, 783, 786, 787 and 788. Rows 540, 543,
574, 640 and row 618's leftover are the five of the close path's decision 5 of 27 November 2026
that the owner reversed: 128-bit performance or tooling arms that no item of 1.1 needs, as 597a,
600b and 601b were moved. Row 623 moves with its `factorial` arm. Each row stays in
`m8/PLAN.md` with a note at its head, and the branches named are local, unmerged and kept.

| task | what it is | where its design is | why it left milestone 8 |
| ---: | :--- | :--- | :--- |
| 540 | The scalar form of a 128-bit decimal where the lane pair is slow: an emit option `decimal128Form` whose `auto` default resolves per host | `m8/VARKA-540.md` | a 128-bit performance arm that no item of 1.1 needs, as 597a, 600b and 601b; `varka-540b-decimal128-scalar-compare-r` (8 commits, 22 November 2026; older: `varka-540b-decimal128-scalar-compare` 4, `varka-540-decimal128-scalar` 1) is kept |
| 543 | No floating-lane filter slower than the row path at two lanes on x86: the `DOUBLE` and `FLOAT` filter measurement and the widened two-lane refusal | `m8/VARKA-543.md` | a 128-bit performance arm that no item of 1.1 needs; `varka-543-floating-filter-two-lanes-r` (7 commits, 23 November 2026; older: `varka-543-floating-filter-two-lanes` 3) is kept |
| 574 | Every skipped Varka test names its reason in the JUnit report: the `VarkaSuiteRunner` rewrite and a check in `dev/varka_matrix.sh`'s report | `m8/VARKA-574.md` | tooling that no item of 1.1 needs; `varka-574-skip-reasons-junit` (5 commits, 23 November 2026) is kept |
| 618 | Row 618's leftover only: the matrix dispatch of step 3, whose JUnit shows the warm-up suite's six forked tests running under a lane count on both runner classes (the probe's width flags and `assumeOneSpecies` merged, `varka-618-work`) | `m8/VARKA-618.md` | tooling that no item of 1.1 needs; the older `varka-618-warmup-lane-count-r` (3 commits, 23 November 2026) is kept, its work since merged in other form |
| 623 | The `factorial` arm of row 623, which is item 140's line of row 344 (a table of 21 entries, null outside it); the row's census line stays done | `m8/VARKA-623.md` 6; item 140 above | the row's done-when is that arm, which 12.5 decision 1 already moved; `varka-623-factorial` (1 commit, 5 December 2026) is kept |
| 640 | The wide `BIGINT` to `FLOAT` conversion benchmark across hosts: the mixed rung, the 128-bit form and the default per width | `m8/VARKA-640.md` 5; `results/VARKA-640-wide-conversion-runs.txt` | a 128-bit and AVX2 performance arm that no item of 1.1 needs, as 600b; 24 runs are committed, sixteen of them of 8 December; `varka-640-mixed-rung` (1 commit, 23 November 2026) is kept |
| 773 | Exact x86 ports of `tanh` and `cbrt` from Intel's BSD-licensed source (bionic `s_tanh.S`, `s_cbrt.S`) | `m8/VARKA-771.md` 3.1, 3.3 | filed 12 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; waits on row 772, whose part 772a (#2152) is open; no branch |
| 774 | **Moved back to milestone 8 on 16 December 2026, by the owner's word of that day:** exact x86 ports of `sin` and `cos` (so `sec` and `csc`) from bionic's `s_sin.S` and `s_cos.S`, and the haversine class's committed run | `m8/VARKA-774.md`; `m8/VARKA-771.md` 3.1, 3.3 | left milestone 8 on 14 December 2026 (filed 12 December, after the close path, named by no item of `m8/PLAN.md` 1.1); back because the haversine post (row 782) waits for it and the owner wants the port in this milestone; row 773's licence layout and probe framework are built in 774's part 774a1, so row 773 no longer gates it and stays here; its plan moved to `m8/VARKA-774.md`; no branch |
| 776 | One output whose method is over the 8,000-byte budget emitted as a chain of methods cut at shared nodes | `m8/VARKA-770.md` 3.4; `m6/VARKA-87.md` 2.2 | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; it starts only when a real query's kernel declines with "cannot be regrouped smaller", the named candidate being the haversine query once row 774's ports are inline; no branch |
| 781 | Close the gaps that let a kernel box its vectors unseen: the 2-lane rule asserted, the budget flag guarded, no vector-typed emitted method, the width audit's int mask, the forced 2-lane gather declined | `results/VARKA-781-vector-boxing.md` | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; its part (5) waits on row 772a (#2152); no branch |
| 782 | **Moved back to milestone 8 on 15 December 2026, by the owner's word of that day ("yes, I want it in m8"):** a side post: the haversine distance fused step by step, against stock Spark's codegen | `m8/VARKA-355.md` 3.3 | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; waits on row 774; part 770b's class and committed EPYC runs are merged (#2163); back in milestone 8 (`m8/PLAN.md` owns its state); the post is drafted on the branch `varka-782-haversine-post` |
| 783 | Decline a kernel that would be slower than the row engine on the host: a per-host term for per-lane calls in the cost model of row 335 | the row | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; it comes after row 789 and needs a sweep on each runner model; no branch |
| 786 | How long a query runs before its kernel is fast, and what the warm-up buys: first compiled batch and total time of short queries, warm-up on and off, against stock Spark | the row | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; a measurement of the warm-up of row 395; no branch |
| 787 | Two independent vectors per loop iteration in the port kernels, after measuring whether they are latency-bound | the row | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; it measures first and builds only if the kernels are latency-bound; no branch |
| 788 | The shape dispatch for `exp`, `expm1`, `asin`, `acos`, `atan` and `atan2` | the row | filed 13 December 2026, after the close path, and not named by an item of `m8/PLAN.md` 1.1; waits on rows 760 and 761 and on 760b's EPYC run showing the gain on `sinh`; no branch |

Leftovers of rows marked done the same day come here too, since none is in its row's done-when:

* **Row 597's twelve 128-bit runner ratios.** `m8/VARKA-597.md` 11.5 step 10: the twelve
  sections of the rule's table read between 0.9X and 1.1X in the 128-bit runner file after the
  splice, from a dispatch on the EPYC 7763. 597b merged as #2104; the split sum's three rows went
  with row 363, which is done; 597a's 36 sections stay in item 140.
* **Row 651's runner files.** `VarkaFilterBenchmark`'s default-width runner file, both runner
  files of `VarkaNarrowingBenchmark` and of `VarkaFilterNarrowingBenchmark`, and the 128-bit
  runner file of `VarkaLongLaneThroughputBenchmark`, which `dev/varka_bench_gate.py` refuses
  until it can model an arm that declines at two long lanes (`m8/VARKA-651.md` 11).

### Item 143. The AVX2 form of `sinh`'s shape dispatch

*Superseded on 16 December 2026 by row 761's part 761c: the port's `k` is formed at level 2 by `D2I` then `I2L`, instructions on every AVX2 host, so no AVX2 form of `D2L` is needed for it and the gate named below is lifted.*

*Added 16 December 2026, from row 760's part 760a (#2166), with the owner's word that this follow-up
would be filed.* #2166 builds `sinh`'s shape dispatch only where
`VarkaEmitOptions.convertsFallBack()` is false: without AVX512DQ the port's reduction `D2L` runs
as the Vector API's Java loop and boxes (56 bytes a row, `VarkaMathDispatchSuite` under
`isa=avx2`). #2193 (row 343, part 343b2b) since merged a bounded MAGIC `D2L` for AVX2, but
`VarkaConversionLowering.takesMagic` excludes `n.portK()`, so the port's `k` still takes the Java
loop there, for a reason `takesMagic`'s javadoc gives: the magic form's guard declines a batch
past 2^51, and the port's `k` sees NaN, infinite and huge lanes, which the port's finish answers.
**Done when** the port's `k` has a form that handles those lanes bit for bit (the MAGIC form with
the guard's decline answered by the existing assembly, or a magic-number `k`), the gate in 760a
no longer excludes AVX2, and `VarkaMathDispatchSuite`
under `isa=avx2` shows the dispatch built, no allocation per pass and every answer bit for bit.

### Item 144. The IR interner on the paths it does not reach

*Added 16 December 2026, from #2205 (the row 559 family).* The interner (item 135's start) now
covers `EntryPass.classify`, but `PredicatePass` (the predicate split path: `conds` and the
`andFold(piece)` roots) and `fitsAlone` do not intern, so the exponential `equals` walk between
two disjoint equal DAGs can return on those paths for a wide filter that repeats deep trees.
Item 135's spike would remove the need for this one; if it is built first, this item is closed by
it. **Done when** both paths intern their trees before any `equals` or hash walk, and a test plans a
wide filter of repeated deep trees (row 561's draws, 8 to 32 deep) on the split path and on
`fitsAlone` in time linear in nodes, with every answer, decline and emitted byte unchanged.

### Item 145. `exp` does not settle in `VarkaHyperbolicPortBenchmark`, at two lanes and wider

*Added 16 December 2026, found by row 751's builder, whose run log (outside the repository) read as
below.* At `-XX:MaxVectorSize=16` the class fails in the section "exp, every row special" with
"the per-lane call arm did not settle: not settled after 30000 ms (C2 idle)", before the later
sections run, so no 128-bit x86 reading of the class exists beyond `sinh`, `cosh` and `tanh`.
`results/VARKA-781-vector-boxing.md` causes A and D and its rule 4 already record why 2-lane arms
fail to settle on x86 (report "did not settle", not a number); this item asks whether `exp`'s arm
is that case. *16 December 2026:* it is not two lanes alone. On the EPYC 9V45 the same section
fails the same way at 256 bits (`benchmark.yml` run 49779781740, `-XX:MaxVectorSize=32`) and at
512 bits (run 49746748480), before `hypot(x, y)` is reached, so the class gives no 9V45 reading of
`hypot` (row 751 was decided on its two EPYC 7763 runs instead) and none of any section after
`exp` on that host. **Done when** the record says which cause it is and the class either runs every
section at 128 bits and on the 9V45 at 256 and 512 bits, or skips the failing arm with its reason
named, and those runs of the class are committed.

### Item 146. The 128-bit table-lookup gather that boxes: what is left of row 781

*Added 16 December 2026, from row 772's benchmark (#2212, open when this was filed).*
`results/VARKA-781-vector-boxing.md` (cause B) already diagnoses it: at two doubles on x86 the
library's `VectorIntrinsics.checkIndex` builds a 2-lane int mask, 240 B a lookup a vector, which
matches the 3.9 to 39 MB a pass of `VarkaTableLookupBenchmark` at 128 bits (builders' local dry
runs, not committed there). #2212's results report the same class on the EPYC 7763 at 128 bits: 608
B a pass for per-lane loads against the gather's boxing, and the gather 24 to 30 times slower;
those figures wait for #2212 to merge and are to be re-checked against its results file. `AUTO`
does not pick the gather there, so no user path reaches it. What is left is 781's rule 2. **Done
when** the forced 2-lane gather is declined (or the check is moved so it does not box), a test
fails on the allocation, and the EPYC 128-bit reading of #2212 is cited from its merged file.

### Item 147. The Arm census test red under `continue-on-error`

*Added 16 December 2026, from `m8/VARKA-695.md` 3.3 question 3, which left it to the owner with
no row.* **First step: the owner's decision, fix or narrow.** In `varka-width-audit.yml` the step
"Take the census" runs `VarkaWidthAuditSuite`'s test "at the host's preferred width, every shape
is emitted and C2 has a lowering for every Vector API call in it, the 64-bit converts below
AVX-512 excepted", and it fails on every aarch64 run since #1672 (runs 49663659017 and
49478574009); the step's `continue-on-error: true` keeps the run green, so the red is not read.
Either the Arm host lacks a lowering the test expects (fix the emitter or the lowering), or the
test's claim holds on x86 only (narrow it on aarch64 with the reason in a comment). **Done when**
the owner has chosen, the test passes on aarch64 under the chosen claim, and the aarch64 run is
green for this test. The step keeps `continue-on-error`, which the workflow gives a reason for
(the regeneration and the summary after it must run on a host where the invariant fails); only
a per-test form of it may change. The test name and the run ids were read from the fork's run
logs and the step's log, not from the repository.

### Item 148. The date and `TIME` surfaces regenerated on runners against stock 4.3.0

*Added 16 December 2026, the owner's word: milestone 8 finishes row 552 (the stock comparisons on
4.3.0) on runners, and row 553, the surfaces, leaves it.* The design is `m8/VARKA-553.md` and is
unchanged: the README's date surface and `TIME` surface are laptop files at a billion and half a
billion rows with a stock 4.2.0 column; they are regenerated on `varka-surface-benchmark.yml` with
`STOCK_VERSION` 4.3.0 at 1e8 rows in two shard sets, the 256-bit columns and the `-ymm` recheck on
the AMD EPYC 7763 and the 512-bit figures with the "up to 39x" `TIME` headline on the AMD EPYC
9V45, merged with `dev/varka_bench_merge.py`, every arm in one run, committed as new
`*-spark-4.3.0-*` files beside the laptop files, which are then cited as the appendix. Until then
the README quotes the laptop files with their dates and stock 4.2.0 on purpose, and the close
names that as the gap of `m8/PLAN.md` 1.1 item 8. **First step:** row 552's step 1
(`STOCK_VERSION` 4.3.0 in the three workflows) merged. **Done when** both surfaces' 4.3.0 stock
files are committed with the Varka and engine-off files of the same runs, the README's surface
tables quote them with their date, and `dev/varka_quote_check.py` passes.

### Item 149. The planted disagreement the label rerun cannot see: what is left of row 757

*Added 17 December 2026, the owner's word: milestone 8 keeps part 363c2's skip, and row 757 leaves
it.* At seed 20261008 iteration 91, `VarkaSparkFuzzSuite`'s planted test drew the select
`d38 * d38b AS c0, d38 + d38b AS c1, CAST(b AS DOUBLE) AS c2` with output 1 forced to decline. The
default session showed the planted disagreement, but VARKA-545's label rerun under codegen-off
Spark found none and returned `unrepeated`. Under `isa=avx2` the same composition's warmed replay
raised `VarkaMemoryViolation`: a 592-byte mapping at a 128-byte registered warm-up buffer
(`warm-up memory 2`). Part 363c2 (`m8/VARKA-363.md` 10.8) made both draws take the next candidate
past these rejections, at most 20 attempts and logged; the planted test still fails an observable
plant not labelled `varka`, and the warmed arm a phase result that is not after the handover. That
stays. Three questions are left: why the label rerun cannot observe a force the default session
shows; whether the generator should avoid such compositions instead of the plant skipping them;
and whether the AVX2 violation is a kernel reading or writing past its buffers, or the warm-up
registering too little memory. **First step:** replay the recorded composition by its text, the
select above with output 1 forced to decline, under the defaults and under `isa=avx2`, and record
which rejection each run meets. Do not replay by seed and iteration: the fuzzer draws from
`sql/varka/coverage.json`, which has changed since #2085 (merge `379acc25095`) merged part 363c2,
so iteration 91 now draws another select. **Done when** each question's answer is recorded in a
plan file; whatever proves wrong (a kernel reading or writing past its buffers, a warm-up
registering too little, a label rerun that cannot see a forced decline) is fixed with a test that
fails without the fix, or is filed as a row that owns the fix; and the skip either stays with its
reason beside it in the suite or is removed because a rule in the generator excludes such
compositions, not because the draw no longer happens to meet one.

### Item 150. Moved from milestone 8 on 19 December 2026

The rows of milestone 8 that do not gate its close were read on 19 December 2026 (`m8/PLAN.md`
12.5), on the precedent of items 140 and 142: text and task numbers unchanged, each row still in
`m8/PLAN.md` with a note at its head. The moves are by the owner's answers of 19 December 2026.
Two rows move whole (793 and 797), and one row's named gap moves (row 359's 12 forms).

| task | what it is | where its design is | why it left milestone 8 |
| ---: | :--- | :--- | :--- |
| 359 | The forms the chain-depth cap declines, a named gap: group C, the 12 outputs (6 of them under a comparison too) of 10.10 and the 10 more that 359c's sweep measured (22 outputs and 16 conditions a mode), which fuse at an explicit `maxChainDepth` of 64 and decline at the cap of 16 | `m8/VARKA-359.md` 10, "Part 359c" ("C stays, and widens": the 22 and 16) and 10.10 (the 12) | the census names each with its reason; the row's other leftovers (the pair-load node, the planted faults for row 504, the op-count test) stay in milestone 8 |
| 793 | A batch whose arguments the ports' finish cannot meet runs the `sin` and `cos` ports without testing for it: the ceiling against 774b's dispatched form, then a per-batch scan and a bounded kernel | `m8/PLAN.md` row 793 | the haversine post's ceiling figures come from row 785's committed files, so the dispatch-test cost is not needed for the close; no branch |
| 797 | At emit level 2 with a 128-bit long species the truncated magic `D2L` runs about 25 times slower than the assembly: the cause, then a fix or a width-dependent default | `m8/PLAN.md` row 797 | by the owner's reading of part 798a (not merged; `m8/VARKA-798.md` 6.5 on master says it is from notes) a default session at two lanes never reaches that kernel; the benchmark-pinned loss stays unexplained and overlaps rows 798 and 800; no branch |

### Item 151. Moved from milestone 8 on 20 December 2026

The 37 open rows of milestone 8 that do not gate its close were read on 20 December 2026
(`m8/VARKA-354.md` 13), on the precedent of items 140, 142 and 150: text and task numbers
unchanged, each row still in `m8/PLAN.md` with a note at its head. The moves are by the owner's
answers of that day. Twenty rows move. Six need new work here (358, 753, 764, 791, 795 and 475); the
others join the item named in the last column.

| task | what is left | where its design is | why it left milestone 8 |
| ---: | :--- | :--- | :--- |
| 358 | The committed EPYC 7763 and 9V45 run of `VarkaHyperbolicPortBenchmark`'s `exp` sections that part 358g's done-when names | `m8/PLAN.md` row 358 | a runner reading no item of `m8/PLAN.md` 1.1 names; it heads the runner readings of the 17 December parts (784e, 791) and points at item 145 |
| 753 | The committed `pow` run on a native 512-bit host | `m8/PLAN.md` row 753 | one dispatch with row 764's, both waiting on item 145 for `exp` |
| 764 | The twelve-function run on an EPYC 9V45 with its per-function table | `m8/PLAN.md` row 764 | as row 753 |
| 791 | The committed EPYC 7763 and 9V45 runs, and the Neoverse N2 run for `tanh`, of the sections #2238 touched | `m8/PLAN.md` row 791 | the same runner readings as row 358 |
| 784 | 784d, which fits row 783 against 784c's runs, and 784e's EPYC readings | `m8/VARKA-784.md` | 784d needs row 783 (item 142); the readings join row 358's |
| 760 | The done-when's reading of `cosh` and `tanh` and of the every-row-special clause | `m8/VARKA-760.md` | row 788's shape dispatch (item 142) waits on it |
| 761 | 761d (the port readings rescored at the unknown level), 761e (`cosh`'s shape dispatch) and 761a's EPYC 7763 run | `m8/VARKA-761.md` | joins row 788 (item 142) with row 760; 761c already covers item 143 |
| 795 | 795b's rest, 795c (the blend) and 795d (the three held zero-allocation tests); 795b1 (#2292) merges in milestone 8 | `m8/VARKA-795.md` | the parts wait on C2 inlining and runner measurements |
| 475 | 3.5, the value shapes with decimal | `m8/PLAN.md` row 475 | an architecture clean-up no item of 1.1 names; decimal fuses through the pair nodes without it |
| 780 | The full matrix green on master on its schedule, its cost against a third of it, and a month of runs with no catch outside the cover | `m8/PLAN.md` row 780 | item 122 is the same question; the schedule moves with row 522 (item 138) |
| 720 | The derived configuration list of step 2 | `m8/PLAN.md` row 720 | item 122's matrix scoped by what a change can reach |
| 393 | A green weekly run on master | `m8/PLAN.md` row 393 | row 522 (item 138) moves the scheduled runs to the fork |
| 503 | The two-lane gate's narrow step | `m8/PLAN.md` row 503 | item 131: the cost model predicts what #1262 wrote by hand |
| 800 | The fused forms beyond row 798's three that run under the row path at two 64-bit lanes | `m8/PLAN.md` row 800 | item 131's decline |
| 104 | Option B of the checked multiply, and with it `dt * i`, a day-time interval by an integral column, which is the same checked product of two longs (moved from milestone 9's row 103 on 1 January 2027) | `m8/PLAN.md` row 104; `m9/VARKA-103.md` 2.5 | row 611, in item 140 |
| 337 | 337b, `hash` and `xxhash64` over a decimal above 18 digits | `m8/PLAN.md` row 337 | already a named gap of item 140 |
| 344 | 344c (`width_bucket`), `factorial`'s gather arm, the `rint(-NaN)` probe and the measurement; 344a3 and 344b are merged (#2097, #2106) | `m8/PLAN.md` row 344 | item 140's line for 344, which this corrects |
| 594 | `VarkaBooleanOutputBenchmark`'s dry run and a dry run on a real AVX2 host | `m8/PLAN.md` row 594 | row 27, in item 140 |
| 735 | The 163 lines the pairing cannot delete: caps of 16 or 32 and `MAX_FUSED_NODES` | `m8/PLAN.md` row 735 | item 150's chain-depth cap |
| 777 | The census entries that still read `dec^`: `zeroifnull`, `in`, `greatest`, `least`, `*`, `try_multiply`, `hash` and `xxhash64` | `m8/VARKA-777.md` 9 | `hash` and `xxhash64` are item 140's 337b; `*` and `try_multiply` are item 150's cap |

### Item 152. Benchmark CPU retries that hold no runner while they wait

`.github/workflows/varka-bench-cpu-retry.yml` reruns a benchmark that landed on the wrong CPU an
hour later, and its job sits on an `ubuntu-latest` runner for that hour and for the attempt it
watches. On 20 December 2026 six such watchers held six of vecbricks/varka's 20 slots while 172
matrix jobs queued, and the workflow ran 194 times that day, about 140 runner-hours from start to
finish. Done when the wait holds no runner: a short scheduled job (or a dispatch with a delay)
reads the failed runs and reruns the CPU misses, and a day's retries cost minutes, not hours. Filed
at milestone 8's close by the owner's answer of 21 December 2026.

**Closed on 31 December 2026**, by the owner's answer 1(a) quoted in item 153: row 801 is done
(`m9/VARKA-801.md` 9), and an unpinned benchmark is kept on whatever CPU it draws. The workflow of
this item is unchanged and still retries a dispatch that names a pin.

### Item 153. A CPU retry for the surface benchmarks

`varka-surface-benchmark.yml` fails on the wrong CPU like `benchmark.yml`, but no workflow reruns
it: on 20 and 21 December 2026 the math-surface runs of row 774 and of row 355's Figure 5 stayed at
their first attempt until a laptop loop (`~/varka-ops/scratch/surface-retry.sh`) reran them. Done
when the CPU retry of item 152 covers the surface workflow too. Filed at milestone 8's close by the
owner's answer of 21 December 2026. *21 December 2026, later:* by the owner's answer 1(a) to the
review at milestone 8's close (`m8/PLAN.md` 14), milestone 9's row 801 compares benchmarks within
a CPU class instead of retrying them; items 152 and 153 close with it and are built only if row
801 is not.

**Closed on 31 December 2026** with item 152: since #2572 the surface workflow measures on any
machine by default and names the class it drew. It has not been dispatched since.

### Item 154. Moved from milestone 9 on 21 December 2026

Rows 351 and 364, milestone 8's decimal rows carried over to milestone 9 on 25 November 2026,
move here by the owner's answer 4 of 21 December 2026 to the review at milestone 8's close
(`m8/PLAN.md` 14.5 item 3), which proposed landing them first in milestone 9. Row 366, carried over
with them, follows by the owner's word of the same day: it takes 364's two-pass form above
precision 18 (`m8/PLAN.md` row 366). Their text, numbers and plans stay where they are
(`m8/PLAN.md` rows 351, 364 and 366, and their `VARKA-n.md` files), as do the local branches of
their built parts (`m9/PLAN.md` 3.2). Most of the 37 decimal pairs the census leaves unfused at the
close name 351 or 364; rows 340 and 349 of milestone 8 name them for parts they leave.

| task | what is left | where its design is | why it left milestone 9 |
| ---: | :--- | :--- | :--- |
| 351 | Decimals in the existing types' functions, and the rounding functions | `m8/PLAN.md` row 351, `VARKA-351.md` | milestone 9's theme is datetime; the owner's answer 4 |
| 364 | The 128-bit decimal casts, with the ANSI double-rule finding of 364a0 | `m8/PLAN.md` row 364, `VARKA-364.md` | as row 351 |
| 366 | The exact decimal-to-floating arm, with the round-to-odd `FLOAT` at precision 8 to 15 and precisions 16 to 18 | `m8/PLAN.md` row 366, `VARKA-366.md` | it takes row 364's two-pass form above precision 18 |

### Item 155. Each side's cosine once a row, not once a pair: a rule for Apache Spark

*Added 21 December 2026 from row 794, by the owner's answer of that day: the row closed in
milestone 8 with no rule built (`m8/VARKA-794.md` 9).* In a distance join, `cos(a.lat)` and
`cos(b.lat)` each read one side, yet Spark evaluates them once a joined pair. Computing them in a
projection below the join gives the same bits. Measured on the stock arm of
`VarkaDistanceJoinBenchmark` (2048 by 2048 rows), the projected form gains +11.2% and +11.7% by
the best case on an EPYC 7763 and a 9V45, and +14.5% and +7.5% by the average; the median the
row's bar named was not measured. Varka gains nothing from the rule until it fuses a projection
above a join, which it does not, so the rule is a candidate for Apache Spark's optimizer, not
for Varka. **Done when** the owner has decided whether to propose it upstream, and, if so, the
benchmark prints a median and a run on both runners reads it.

## 5. Ordering

The survey supports an order this time rather than an argument. Item 8 leads
because the benchmarks it extends already carry their baselines upstream, so
everything below can be claimed against a published number rather than against
one this project invented:

| Order | Item | Why here |
|---|---|---|
| 1 | 8, the benchmark work | Nothing below can be claimed without it, and extending Spark's three is cheap |
| 2 | 1, decimal lanes and the de-interleave | Everything about the decimal case rests on this measurement |
| 3 | 2, decimal arithmetic | Completes TPC-H q6 with milestone 3's filters |
| 4 | 5, aggregate wiring | The plan-shape change; `sum` and `count(*)` only |
| 5 | 4, grouped aggregation | Dense-key case first, hash table second |
| 6 | 3, string keys and equality | Unlocks TPC-H q1's grouping, TPC-DS q41, and `IN` over strings |
| 7 | 6, `CASE WHEN` in `sum()` | Highest-frequency shape once the wiring exists |

Targets fall in the order 1 (TPC-H q6), 5 (taxi, if milestone 4's items 2, 3
and 6 have landed), 2 (TPC-H q1), then 3 and 4 (TPC-DS q9 and q41).

Items 10 and 11 are deliberately absent from that table. Item 11 is a
milestone 7 question by its own text, and its only near-term deliverable is
the two-column corpus measurement, which needs no ordering against the spine.
Item 10 is deliberately absent It is gated on one measurement
it does not yet have - the four-field lookup against VARKA-32's shared prefix -
and it belongs to the calendar family rather than to this milestone's decimal
and aggregation spine. If that measurement comes back the way the single-field
one did, it becomes a task in its own right and is scheduled then; if it does
not, the catalogue entry is the record of why the idea was dropped, which is
worth as much.

Item 15's fourteen tasks are also absent from the table, deliberately: each
arrived with the reason it left milestone 5 rather than with an argument for a
place here, and the two that already have one - 98, which is item 13's row
boundary by another name, and 64, which VARKA-104's divisions would need - are
scheduled when those arguments are made, not before.

Items 78 to 80, the posts, are a track beside the spine, not in its order: 78 and 79 as a pair,
78 first, and 80 between them and the next long post.

Items 13 and 14 sit beside the table rather than in it: each opens with an
admission check (a JMH pair, a profile and a batch-size sweep) that costs a
day and needs nothing from the spine, and each bounds every number the spine
can publish - item 14 the columnar relatives, item 13 the row-consumer ones.
The checks belong before item 8's first regenerated file, so that file is
measured against a floor the project has already looked at.

## 6. Explicitly out of milestone 6

* An equality-saturation engine or a representation-selecting extractor
  (item 11): the IR decisions it depends on may be taken here as they
  arise; the engine is milestone 7's.
* Joins, sorting, grouping sets, and window functions - per item 9.
* Decimal *division*, and any decimal whose result precision exceeds the lane -
  declined with a reason, not computed wrongly.
* Decimal precision above 18: the 128-bit case has no lane at any species, and
  neither benchmark needs it.
* The Arrow-native Parquet reader itself, per item 7.
* String-producing date functions, `date_format` first. When one is planned,
  start from ClickHouse's `formatDateTime` shape recorded under item 10:
  compile the format once, fill the output with a fixed-width template, patch.

## 7. Open questions

1. **Is the de-interleave cheap?** If reading a decimal128 column costs more
   than the arithmetic it feeds, the whole decimal case changes shape - it might
   argue for a Varka-side unscaled-int64 representation at cache-write time
   instead, which is a change to `ArrowCachedBatchSerializer` rather than to the
   emitter. Measure before choosing.
2. **Which benchmark is the headline?** Taxi is the only corpus Varka can own a
   whole query in, and the least cited. TPC-H q1 is the most cited and will
   always be part-scalar. Pick deliberately and say which, because it decides
   whether milestone 4's float lanes are urgent or not.
3. **Do `CHAR(n)` padding semantics survive the Arrow round trip?** The answer
   decides whether string equality is a fixed-width compare or a general one,
   which is most of item 3's cost.
4. **What scale factor?** Large enough that the JIT ladder is amortised (which
   milestone 3's VARKA-18 changes) and small enough to run on the development
   machine. Fix it once, in the harness, and commit it with the numbers.
5. **How much redundancy does the corpus carry, and in what?** Item 11's
   two-column measurement: identities that fold and shapes that merge, and
   columns whose Arrow encoding the evaluator refuses. The second column is
   what decides whether representation selection is a milestone 7 question or
   a milestone 6 one.
6. **What are the two floors made of?** Items 13 and 14 each open with a
   measurement because the record has none: the 25 ns/row of the row
   consumer has never been split into accessor, projection and iterator
   shares, and the 2.5 ns/row of the columnar consumer has never been split
   into decode, allocation, sink and kernel. Until those two splits are
   committed, every relative in the throughput file is a statement about
   the pipeline around the kernels, and should be read as one.
7. **Where would the SQL standard buy a faster kernel than Spark's semantics?**
   Opened 18 September 2026 and kept in `SCOPE_STANDARD_MODE.md` rather than
   here, because the register accumulates across milestones as tasks meet the
   cases. Varka's row answers follow vanilla Spark and that does not change;
   what the standard offers is narrower *ranges*, which is what Varka's
   lowerings want - the int-lane magic is exact only over a bounded dividend,
   and a bound the standard would declare turns a seven-op double-lane division
   into a two-op magic, and turns VARKA-103's recorded interval declines into
   kernels. The register also records why this need not change any answer: the
   per-batch `VarkaInputBound` check already exists, so the cheaper lowering can
   be guarded and a non-conforming batch declines to the row engine. Item 64's
   statistics-directed bounds are the principled source for such a bound, which
   is why the two belong together.

### Item 156. Milestone 8's debt register, three debts (21 December 2026)

Moved at milestone 8's close by its debt sweep (`m8/PLAN.md` 11, `m8/VARKA-354.md` step 7); each
entry there holds the debt, why it is one and what closing it takes. The fourth, a residual
interval division's lost `== SQL ==` block, went to milestone 9's row 103.

* **One baseline class cannot list a fused section**: `VarkaBooleanOutputBenchmark` calls no
  `requireBaseline`, and `VarkaSizeLadder.varkaFused` reads no filter node.
* **Two baseline classes title a section alike**: "TIMESTAMP_NTZ arithmetic chain, no nulls" and
  its null twin in `VarkaTimestampNtzBaselineBenchmark` and
  `VarkaTimestampNtzArithmeticBaselineBenchmark`; a rename now regenerates both classes' runner
  files at both widths.
* **`-z` and `-t` do not filter a JUnit suite's dynamic tests**: `VarkaSuiteRunner`'s
  `PostDiscoveryFilter` tests only descriptors with a `MethodSource`.

Done when each is closed as its `m8/PLAN.md` 11 entry says, or withdrawn with its reason.


### Item 157. Three rounding forms that lose at two 64-bit lanes on master (22 December 2026)

By the owner's answer 2(a) of 22 December 2026. Row 796's control run,
`VarkaRoundingBaselineBenchmark` on master `06488708b11` on an EPYC 7763 at
`-XX:MaxVectorSize=16` (`benchmark.yml` run 50945493884, attempt 5), read three fused forms below
the row path that row 796's bar did not cover. The run on #2295's head (50897198784) read them
alike (`round(l, -3)` 0.8 dense there), so none comes from that part:

* **`factorial(k)` of an INT**: 0.1 times the row path, dense and with one row in ten null.
* **ANSI `round(l, -3)` of a BIGINT**: 0.9 times dense, 0.6 with nulls.
* **`rint(x)` of a DOUBLE**: 0.9 times dense, 1.0 with nulls.

Done when each is diagnosed at two lanes (which mask or call falls back) and either declined there
by `declinesTwoLaneChecks`, as row 796 did for floor and ceiling, or made no slower than the row
path, with a committed 128-bit run that shows it.

The run is committed as
`sql/core/benchmarks/VarkaRoundingBaselineBenchmark-jdk25-runner-epyc7763-128bit-2-*`. Its other
sections under the row path are not this item's: `round(x, 2)`, `bround(x, 2)` and
`truncate(x, 2)` of a DOUBLE (0.8, 0.6 and 0.9 dense, 0.6, 0.5 and 0.7 with nulls) are row 800's,
in item 131. `truncate(l, -3)` of a BIGINT with nulls reads 0.8 under LEGACY and 0.9 under ANSI
(both 0.9 in run 50920388300, #2295's last head), at the edge of the 10% noise bar: this item's
run reads it again, and it joins the item if it stays under 0.9.

### Item 158. Row 796's default arm at 128 bits (22 December 2026)

By the owner's answer 1(a) of 22 December 2026 (`m8/VARKA-354.md` 14.9). `m8/VARKA-796.md` 10.6
item 1 times the `AUTO` arm of `VarkaWideConversionBenchmark`, section "a double cast to bigint by
the AVX2 forms", on an EPYC 7763. Its 256-bit half is committed
(`sql/catalyst/benchmarks/VarkaWideConversionBenchmark-jdk25-runner-epyc7763-796b-*`, run
51051925172): the default reads within 1 per cent of the truncated magic on every rung. Its 128-bit
half (`-XX:MaxVectorSize=16`, run 51051886326 on master `7502a7228da`) drew no EPYC 7763 in six
attempts. **Done when** a 128-bit run on an EPYC 7763 is committed and the default reads within 5
per cent of `scalar lanes` (796a: 1584.7, 1538.8 and 1249.2 M rows/s) on every rung and past 2^51,
or the gap is diagnosed and fixed.

### Item 159. A playground: an expression in, its kernel and its proof out (26 December 2026)

*Items 159 to 165 were added by the owner's word of 26 December 2026; the owner liked 159, 160 and
161 most.* A web page where a reader picks or types a SQL expression and sees what Varka makes of
it: the IR, the emitted class as readable bytecode, the reason where it declines, and, for the
shapes that have a proof, what was proved (`READING_CONTRACTS.md` section 3) and the solvers'
answer. Three steps, each useful alone:

1. **A recorded gallery**: a static page over a fixed list of expressions at the three widths, made
   by a script from `VarkaEmitDump`, `javap` and the proofs, with no server. An expression without
   a proof says so.
2. **A local tool**: one command on a developer's machine that serves the same page for any
   expression typed into it.
3. **A hosted service.** It compiles text from strangers, so it needs limits on time and memory, a
   process with no access to anything else, and an owner for its cost.

**Done when** step 1 is published at a place the owner names and one script regenerates it from a
checkout. Steps 2 and 3 each need the owner's word.

### Item 160. Test data that a solver makes (26 December 2026)

Random rows seldom reach a case that needs one exact value. The terms that row 684's part 4 builds
from a kernel's bytecode (item 90) describe each case in it, so a solver can be asked for a row that
takes it: the last day before a guard, the instant of a zone change, a null in one lane of a group.
The rows join the parity harness beside its random streams, and also run through Spark's row path.
**Done when**, for every kernel in row 684's part 4, each compare, select and decline test has a row
for each outcome or a proof that none exists, and a named planted fault that the random streams miss
is caught.

#### First part: a search over IR trees for unsound range rules (26 December 2026)

The owner approved it that day. It searches trees where the item as filed takes rows from row
684's kernel terms: a range rule's fault needs a particular tree as much as a particular row, the
trees exist today, and no solver is needed. `VarkaRangeHoles` (test code) enumerates IR trees by
size, keeps one of those that behave alike, evaluates them on 64 edge rows with `VarkaReference`,
and reports each removed overflow check that a live row overflows, asked through the tests the
compiler calls, and each lane value outside its node's interval, with a derived query where the
nodes have SQL. `VarkaRangeHolesSuite` runs it at size 4 (about 12 seconds); `KNOWN_UNSOUND`
holds any rule left unfixed, and is empty.

**Outcome.** It found two faults, both fixed before it merged (#2404): `ConstDivide` divided an
int interval past int32 although the lane had wrapped, which a query over a `smallint` column
reached with a wrong answer; and the test for a removed check read only the result's interval,
which no query reached. With both fixed: every tree of size 5 (20.3 million), and sizes 6 and 7
over the arithmetic core (`-Dvarka.rangeHoles.core=true`; 4.6 and 50 million), show nothing.

The second part covers the checks removed for `date_add`, `date_sub` and `next_day`, whose tests
moved to `VarkaRangeAnalysis` (`shiftNeedsNoCheck`, `clearOfDateEnds`) so that the compiler and the
search ask the same ones, and adds trees at the calendar rules' ends: `make_date` on the first and
last days it takes, `trunc` by a `YEAR` slot and day literals at the narrow range's limits. A date
shift is read only in the contexts the compiler builds it in; without that the search blamed a
parent for a day no kernel holds. Planted one at a time, a looser literal shift test, `SHIFT_REACH`
at 2^31, next_day's reach at either end cut to 0, a year bound of 20000 and a truncation shift of -92 each turn the
suite red. So do a year bound, a `make_date` range and a narrow range each one short, which the
first part passes. With the second part, every tree of size 5 is 29.2 million, and nothing is found
there or in the arithmetic core. next_day's lower reach is 11, `trunc` to a week computing
`3 - (d - 7)` in int32, and the search reports it put back at 7.

`VarkaIrSeries` also lists trees by size, to run them through the emitter. Its gates keep the
compiler's own bounds true, which leaves out the trees this search is for, so it is not reused.

**Every arm is listed.** The search finds a fault it can reach at its size; beside it,
`VarkaRangeProofsSuite` lists for every node of the IR what the analysis claims and where each
claim is proven (`proofs/README.md`, "The range analysis, arm by arm"), and fails on a node or a
claim that is not listed. Some claims are premises, a guard's or the compiler's admission of a
day: `range_analysis.smt2` states each as an assertion and a test enforces it. The suite lists the
analysis's public helpers too, the day shifts' tests among them; a column-offset shift may wrap,
and what is proven is that the consumer's guard refuses it. `long_divide.smt2` proves the bounded
division of `time_bucket` for any width. The proofs found one test unsound: `trunc` to a week was
admitted four days too low; the lower reach is now 11 and proven.

**What remains.** Rows made from row 684's kernel terms, which is the item's **Done when**; a
derived step through a calendar field for a day rule's fault; a count of the predicate sides each
rule took; and a last step whose literal puts the bound one past the limit.

### Item 161. A search for shorter instruction sequences, proved before use (26 December 2026)

A superoptimizer: for one small lane formula (a division by a constant, a saturating step, a
three-way choice), a program lists sequences of the Vector API calls Varka emits, drops those that
fail on test lanes, and asks Z3 and cvc5 (`dev/varka_prove.sh`, with item 90's model of the calls) to
prove the rest; a division is stated over integers, since bit-vectors did not decide one (item 58).
A proved sequence that is faster becomes an emit option, measured per CPU class and width as every
option is. The search runs offline, never in a query. Item 85's rewrites by e-graph are the nearest
relative. **Done when** the search finds again `floorMod7`'s fold and the leap hash's unsigned
compare from their reference formulas, and has been run on five more named lowerings, with each
result recorded.

*27 December 2026, a spike (`SPIKE_SOLVER_USES.md`):* a solver that fills the constants of a short
shape found the unsigned compare again, but not the fold without its shape; the five further
lowerings were not run. Open from it: a 7-operation `floorMod(x, 7)`, against the 12 of the shipped
form, wants an emit option, a proof of the whole composed from its lemmas, and a benchmark. It is
milestone 9's row 826 since 27 December 2026.

### Item 162. Proofs of the optimizer rules Varka's inputs pass through (26 December 2026)

Catalyst rewrites an expression before Varka sees it, and a wrong rule gives a wrong answer with or
without Varka. The question for a solver is whether the rule's two sides agree for every input:
value, null and error, in both ANSI modes. **Done when** ten rules over dates and integers, listed
by name before the work starts, are each proved or refuted, and a refuted one has a query that shows
it on stock Spark. A finding is shown to the owner before anything is posted to Apache Spark.

### Item 163. Shadow checking on a user's own data (26 December 2026)

An option, off by default, that runs a small share of batches through the row path as well and
compares the answers bit for bit. A difference is counted as a SQL metric and logged with the
expression and the option values; whether the data may be logged is the user's setting. It reuses
item 65's metrics and VARKA-315's reproduction file, and shares the second run with item 119.
**Done when**, with every thousandth batch checked from the first, a query of 2,000 batches over a
planted wrong kernel reports it twice, and the cost at that rate is measured.

### Item 164. Simple Scala and Java functions, compiled (26 December 2026)

Catalyst cannot see inside a user-defined function such as `x => x * 2 + 1`. The JVM has its
bytecode (a Scala lambda's body is a method of the class that defines it), and a small reader can
turn arithmetic, comparisons and choices over primitives into a Varka expression, declining
everything else: a call it does not know, a loop, a field. Null and overflow behave as the same
function does on Spark's row path (a Scala function gives null for a null input of a primitive
parameter; arithmetic wraps as the JVM's does), not as SQL's operators do. Earlier attempts in
Apache Spark are to be found and read first. This is a theme for a milestone and not one row.
**Done when** a study names a fixed set of public repositories, counts the share of their functions
such a reader takes, and measures one of them against Spark's row path.

### Item 165. The vector search functions (26 December 2026)

Spark has `vector_cosine_similarity`, `vector_inner_product`, `vector_l2_distance`, `vector_norm`
and `vector_normalize` over arrays of floats, and the aggregates `vector_sum` (floats or doubles)
and `vector_avg` (floats). Varka has no array columns, and lanes here would run inside one row's
array, not across rows. The sums add in double into one total, eight terms at a time summed left to
right and then added, so the terms may be computed in lanes but the additions keep that order. The
aggregates add element by element, so lanes across the elements keep the bits. **Done when** a study
times Spark's loops, in elements per second on each CPU class, against a form with the same bits for
one scalar function and one aggregate.

### Item 166. Skip data by proved ranges (26 December 2026)

*Added by the owner's word of 26 December 2026.* A cached batch, a Parquet row group or a table
format's file carries the least and the greatest value of each column. From these, a filter can
often be shown false for the whole batch, also where no range on one column says it: `month(d) =
7`, `year(ts) = 2024`, `price * qty > 50000`. Spark skips by tests of a bare column against
literals (comparisons, `IN`, null tests, prefixes), and none of these is one.

**How.** The ranges go up the expression: each operator maps its inputs' ranges to a range that
holds its result. An answer is "no row" or "maybe", and "maybe" only means that the batch is read.
On "maybe" the widest column's range is halved, a few levels deep, and both halves are asked. No
solver runs in a query: each rule is proved once, before release. Rows 687 and 688 are planned to
hand over a cached timestamp column's range and to evaluate ranges once a batch. The ranges of
integers and dates, and the skip itself, which must be decided before a batch is read, are this
item's work. The same ranges can show that a checked operation does not overflow in a batch, so
that it runs unchecked. For one `DATE` column with a narrow range, trying each day is the simpler
form.

**The rules, read on 26 December 2026** in `VarkaRangeAnalysis` and in `value_range.smt2`,
`range_analysis.smt2`, `range_calendar.smt2` and `time_bounds.smt2`:

| State | Operators |
| :--- | :--- |
| proved, follows its input: dates | `date_add`, `date_sub` (a literal), `next_day`, `add_months` |
| the same | `last_day`, `trunc`; `greatest`, `least` and `if` over dates |
| the same: numbers | `+`, `-`, `*`, negation, division by a constant, `INT` to `BIGINT` |
| proved, follows its input in size only | `datediff` |
| proved, and one range whatever the input | the fields of a date, `make_date` |
| proved and not connected | `abs`; `greatest`, `least`, `if` over numbers; a time's fields |
| no rule: always "maybe" | `TIMESTAMP` to `DATE`, decimals, floating point, the math functions |
| the same | bit operations, other than `bit_count`, which is always 0 to 64 |

No rule takes statistics today. A date column always has the range of the years 1 to 9999, an `INT`
or `BIGINT` column has none, and an `INT` literal `v` counts as `-|v|` to `|v|`. All three must
change here.

So the main work is a rule for each date field that follows its input, with its proof: `year` never
falls as the day grows; `quarter`, `month` and `dayofyear` do so within one calendar year, `day`
within one calendar month, `weekofyear` within one ISO week-year, and a weekday within one week as
that function counts it. Past that the field's whole range is the answer. A comparison needs its
own rule, whether it can be true over two ranges. The prototype below had such rules for `year` and
`month`, written by hand and not proved.

**A prototype** (the laptop, made-up files and rules without a batch's nulls or errors; not a
benchmark): the mini-solver ran over 2,000 files each and skipped none wrongly, which was checked
by trying all values. Z3's times are medians over 150 of the files.

| Condition | Skipped, of those that can be | Halvings | Mini-solver, a file | Z3, a file |
| :--- | ---: | ---: | ---: | ---: |
| `year(d) = 2024` | 1810 of 1810 | none | 57 ns | 0.4 ms |
| `month(d) = 7` | 1488 of 1518 | 6 | 233 ns | 12.6 ms |
| `p * q > 50000` | 1616 of 1616 | none | 15 ns | 0.1 ms |
| `p * q - p * 90 > 9000` | 1247 of 1267 | 6 | 170 ns | 0.1 ms |

Finding the exact range of one column from the condition alone, with Z3, took 263 ms for `year(d) =
2024` and 1.2 s for the same year of a timestamp in UTC.

**What to watch.** A row that raises an error must still raise it, so a condition that can fail in
the batch's range is not skipped. A range may be too wide and never too narrow, so a missing or
truncated statistic is no range. Unchecked arithmetic trusts only ranges that Varka computed
itself. Nothing is gained where every batch holds every value.

**Done when** each date field has a proved rule that follows its input, a query over the Arrow
cache skips the batches that a calendar condition and a condition on two columns rule out, a
planted range one too narrow is caught by a test, and its time against reading every batch is
committed for sorted and for unsorted data. The first version covers integers, dates and
comparisons, and neither timestamps nor Parquet. A comparison of `year(d)` with a literal may by
then come from Spark, whose SPARK-62680 rewrites it to a date range.

### Item 167. Options proved to give one answer (26 December 2026)

*Items 167 to 172 were added by the owner's word of 26 December 2026.* Where Varka has two forms of
a lowering behind an option, the matrix runs the suites under each. Row 684's part 4 is being built
to prove some kernels' bytecode against the meaning of their trees. Two forms that are each proved
against one tree give the same values and the same validity, though they may still decline
different batches. A configuration whose forms are all proved could then leave the core matrix of a
pull request, if the proofs run on that pull request. Master's full matrix keeps every
configuration, since the proofs say nothing of the JVM's own compiler, of speed, or of the trees
the fuzzers draw. **Done when** a study names the core configurations that proofs can reach, one of
them has both forms proved for a listed set of kernels, a planted fault in one form is refused, and
the jobs saved are counted. Item 122 and the core list of row 780 narrow the matrix today.

### Item 168. How many rows a sum can add unchecked (26 December 2026)

A sum of `DECIMAL(p, s)` whose values fit a long can add rows in a long lane with no overflow
check, and fold the lane into a 128-bit sum before it can wrap. Milestone 10's plan, not merged
yet, has this step for its sums. This item adds the exact edge: one long accumulator takes
`floor((2^63 - 1) / (10^p - 1))` rows, and one row more can overflow it.

| Precision | 12 | 15 | 16 | 17 | 18 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| Rows | 9,223,372 | 9,223 | 922 | 92 | 9 |

The bound holds for each accumulator. Lanes that are folded one by one take that many rows each,
and lanes that are first added together in a long share one bound. `INT` values have such a bound
too; `BIGINT` values have none from their type. **Done when** the proofs stand in
`sql/varka/proofs/`, the kernel reads its chunk length from the bound they prove, and a planted
chunk one row too long is caught by a proof and by a test. The row that builds the sums may take
this item over.

*27 December 2026, a spike (`SPIKE_SOLVER_USES.md`):* the bound is proved for `DECIMAL` precisions
1 to 18, `INT` and `BIGINT` in `proofs/decimal_sum_chunk.smt2`. No kernel reads it yet, and no test
catches a chunk one row too long.

### Item 169. Unnoticed code changes, sorted by a solver (26 December 2026)

A mutation run changes the code in small ways and lists the changes that no test notices. Each
needs a test or a reason, and today a person writes the reason: vechrono's two lists hold 88 such
lines. For straight-line integer code a solver can compare the changed method with the original. It
proves them equal, or it returns an input on which they differ. That input is a missing test, or
one that no caller can pass, and then that is the reason. **Done when** it has run over vechrono's
lists, each line is marked proved, given a test, unreachable, or out of the solver's reach with the
cause named, and no reason that a person wrote is contradicted, or the contradiction is fixed.
vechrono comes first, after its release 0.1.0, and Varka's own code when item 82 runs mutations on
it.

### Item 170. The widest range each guard can admit (26 December 2026)

A guard sends a batch to the row engine when a value leaves the range its lowering is proved for.
Some guards are already proved exact (`dt_arith.smt2`, `casts.smt2`, `fp_half_up.smt2`), and for
the others the proofs show that the range is safe and not that it is the widest. For each of those,
ask a solver for the first value on each side at which the lowering is wrong. If the guard stops
short of it, the choice is to widen the guard or to write down why not, since a round bound can be
cheaper to test. **Done when** each guard has its exact edge recorded beside its constant, and each
one that was widened has a proof of the new edge and a test on both sides of it. Item 102 does this
for the date column's bound, and item 96 narrows where a guard applies.

### Item 171. Spark's old and new code, compared at each sync (26 December 2026)

A sync can change the answers of functions that Varka reproduces, and today the suites and a reader
find it. State the scalar core of a function before and after the sync as terms, and ask a solver
for an input on which they disagree: the answer is a row to look at, or a proof that nothing moved.
The translation is the hard part, so the first step covers static methods over integers with no
loop and no call outside a named list, and reports what it cannot read. A change in how an
expression is built, such as SPARK-62950's for the `try_` functions, is outside this method. The
coverage table says which functions matter. **Done when** it has run over one past sync that
changed at least one method in its reach, found that change, and named the changes it could not
read.

### Item 172. Casts proved to keep order (26 December 2026)

Moving a cast from a column to a literal is right only while the cast keeps the order of the values
around the literal. Where a clock change breaks that order, Apache Spark's
`UnwrapCastInBinaryComparison` lost rows or returned extra ones until SPARK-63330, which this
repository holds since 1 January 2027: the rule leaves the cast where the zone's clock changes near
the literal. Varka computes its casts row by row and does not depend on this today. It would
wherever it moved a range or a comparison through a cast, as item 166 might, and the rule is a
candidate for item 162's list. State the property once for each cast and prove it, with the zone's
changes as data for the casts that read a time zone, and give the exact condition where it fails.
**Done when** each cast between `DATE`, `TIMESTAMP`, `TIMESTAMP_NTZ` and the integral types has a
proved condition.

### Item 173. A publication on proving the kernels: a post, a talk or a paper (26 December 2026)

*Added by the owner's word of 26 December 2026.* Row 684's part 4 is being built to prove an
emitted kernel's bytecode against the meaning of its expression tree, taking the Vector API's calls
as rules that are tested and not proved. On 26 December 2026 a run by hand proved five kernels at
three widths; none of it was on master yet. A first search found no paper that does this for the
generated code of a vectorized query engine, and none that verifies code written against that API.
Two searches are not a survey, so the related work comes first. `READING_CONTRACTS.md` holds the
start of it, on ByteBack and HaliVer.

1. **The claim and its evidence.** One sentence that says what is new, set against the nearest
   papers, and the numbers behind it: kernels, widths and claims proved, solver times, planted
   faults caught and missed, and each real bug that a proof found, or that none did. What is
   trusted and what is not covered is part of the claim.
2. **The form, which the owner chooses** when the evidence is in: a blog post, a talk proposal, a
   paper, or a post first and a paper from it. Each option comes with its venues, their dates and
   page limits read from their own pages, and the work it needs.
3. **The text.** The owner is the author. A venue's rules on text written with an AI are read
   before the draft, and followed. Anyone can rerun the evidence from the repository.

It takes over item 104: the material that item lists, on the proofs of milestone 7, is part of the
evidence here, and a post on it alone remains one of the forms that the owner can choose. **Done
when** the chosen text is submitted or published by the owner, or the survey shows that the work is
not new enough for a paper and the owner has decided whether a post is still wanted.

### Item 174. Milestone 11's theme: e-graphs as the compiler's foundation (27 December 2026)

*The owner's decision of 27 December 2026, over joins, a Parquet scan, strings and a code generator
of our own (item 105): the compiler goes deeper before Varka goes wider.* In the owner's words, "we
should integrate e-graph deeply to Varka, so, we should have foundation for future optimizations
over isomorphic intermediate representations". Nothing of it starts before milestones 9 and 10
close, the jegg change below included.

**The question.** Can one structure hold every equal form of a value, and one cost decide for the
whole kernel which forms are used, with the answers Spark gives? Today each such choice is made by
hand and alone: the zone forms and their ladder (rows 682, 685 and 686), the division forms, the int
or the long lane of a computation, and most of the emit options.

**The parts**, from items 11, 85, 135 and 137, in order:

1. *The IR as rows of flat arrays.* The owner asked for it again the same day. `VARKA-291.md` 9.8
   measured it and decided the layout: plain `int[]` columns behind one final class that owns them
   (layout C). On one laptop, warm, an analysis was 2.8 to 7 times as fast as over records and a
   rebuild about twice; a node takes 32 bytes against about 24, and the first compile in a fresh
   JVM is no faster on small graphs. The larger gain is the shape: a node becomes a row id, which
   is what an e-graph works on, so the IR and the graph can be one table and nothing is copied in
   or out. The cost is the sealed `switch` over records. An enum of node kinds keeps the
   compiler's check that every kind is handled, in a `switch` expression with no `default`; what
   is lost is reading a node's fields by a record pattern.
2. *A node for each meaningful step that several expressions share* (the owner's decision of the
   same day). `year`, `month` and `day` of one date share the civil-from-days decomposition, about
   45 of the 65 or so vector operations of the three together (`m4/VARKA-32.md`), and the IR does
   not show it: the emitter finds it by keys of its own (`Slots.chronoPrefixTmp`), with 8 locals
   and the options `shareChronoPrefix`, `materializeChronoPrefix` and `elideChronoMonth`. It
   becomes a node over the date, `Civil(d)` say, with several results and one small reader for
   each field, and so does its inverse, as item 11 noted on 27 September 2026. The local time under
   the clock fields and the Thursday of an ISO week, nodes already, get readers of the same kind.
   Not a node for each multiply and shift: the graph would explode, and the bounds that make the
   calendar's divisions exact would have to be carried through every one of them.
   - First as a restructuring: the emitted bytes of every shape stay the same, the month step left
     out where nothing reads it included.
   - A node with several results is new. `WideMul` has the nearest form, two nodes for the two
     words of one product that share its network.
   - The price of a shared node includes the locals it keeps alive, or a sharing that looks cheap
     runs out of registers.
   - The rules it is for come with part 3: `year(add_months(d, k))` recomposes a day and takes it
     apart again today, and over the civil form it does neither.
3. *The compiler's rewrites as rules* (item 85 step 1): the same answers and the same or better
   kernels, run beside today's compiler and compared, before anything is replaced.
4. *Extraction by the measured cost of a whole selection* (item 85 step 2), so that sharing and
   grouping follow the priced cost and not a budget.
5. *Facts on classes* (item 85 step 3): ranges, nullability and encoding, which tighten with each
   equality found and take off guards.
6. *Lowerings and physical forms as members of one class* (item 85 steps 4 and 5): the hand-made
   options become alternatives, then a date as its fields, dictionaries and Varka's own encodings.

**The gate** is after part 4. On the shapes of `VarkaEmitCostCorpus`, the coverage table and the
TPC queries, the graph's kernels are compared with today's for speed, emitted bytes and compile
time, cold and warm. The later parts are built only if they are no worse on any of these and better
on a share of the shapes that the plan fixes beforehand.

**What bounds it.**

- The answer stays bit-identical to Spark's (item 137's rules): no commuted or associated floating
  sum, no error raised in another order.
- Each rule is proved for every input before it is admitted, by the solvers under
  `sql/varka/proofs`, or carries the reason why it cannot be.
- Saturation has a budget of nodes and time, and past it the compiler emits what it emits today.
- A cost that reads the facts of a node's children is missing in jegg (its issue #122), and parts 5
  and 6 need it, in a port as in the library. It is made in the milestone and not before it, by the
  owner's word.

**Who owns the rows.** Varka, by the owner's decision of the same day, which answers question 1 of
`VARKA-291.md` 9.8: the range analysis, the shape key, the emitter and the e-graph read one table,
whose schema is Varka's.

**How jegg's algorithms come to it:** by a port into Varka, later out again as a library, perhaps
as version 2 of jegg (the owner's decision of the same day, over a redesign of jegg first, its issue
#92). Union-find, the hash of nodes, congruence repair, the matcher, the schedule and extraction are
written over Varka's table. jegg is small, 31 files and about 3,300 lines of code on 27 December
2026, and under the same license. Until then jegg stays as it is, the reference that the port is
compared with, id by id and count by count, as `vfdlibm` is for the math ports.

What the later extraction asks of the port from its first day:

- a package of its own that imports nothing of Varka's IR, compilers or emitter, and a check that
  fails when it does;
- the algorithms read a row through one final class, the owner of the columns, and know a node only
  as a kind, child ids and payload words. A library then replaces that class and nothing else, and
  the hot path has no interface in it, as `VARKA-291.md` 9.7 asks;
- Varka's rules, costs and facts stay outside the package;
- its tests come with it: jegg's own, ported, and the comparison with jegg.

**After it**, in the order proposed the same day and not decided: joins, a Parquet scan, strings,
and the code generator of item 105, which would read the same table.

### Item 175. The chain cap of a 128-bit long vector, measured on Arm (29 December 2026)

Filed by the lead's word while milestone 9 runs, so that milestone 9 does not grow. The reading is
`m9/VARKA-712.md` 9, "The width audit on Arm".

**What is lost.** A tree of the long lane alone may be 64 levels high where the long vector has 256
bits or more, and 16 where it has 128 (`VarkaEmitBudget.LONG_LANE_DEEP_MIN_BITS`). The 16 rests on
an x86 reading: at two lanes on an EPYC 7763 the fused `BIGINT` chain is 6.4 to 9.3 times slower
than the row path at every depth (`m8/VARKA-620.md` 9), because x86 at that width runs the masks as
Java. An Arm core lowers them, and it takes the same cap. In run
[52017040693](https://github.com/vecbricks/varka/actions/runs/52017040693) of the width audit
(26 December 2026, Neoverse N2) 44 shapes decline for it and run on Spark's row path. No answer is
wrong. All 44 fuse at 256 and 512 bits, and all are decimal:

```
CASE WHEN d38 < 0.00 THEN d38s38 ELSE d19 END
CASE WHEN d9 > 0.00 THEN d38s38 ELSE d19 END >= d19
CAST(d3810 AS DECIMAL(38, 0)) >= d38s0
CAST(d38s38 AS DECIMAL(38, 0)) = d38s0
CAST(d38s38 AS DECIMAL(38, 21)) <=> d19
CAST(nvl2(d38s38, d19, d3810) AS DECIMAL(38, 2)) > d38b
IF(d18 > 0.00, d38s0, d3810)
IF(d9 > 0.00, d38s38, d19) >= d19
coalesce(d19, d38s38) >= d19
coalesce(d38s38, d19)
d18 * d38
d19 < CAST(d38s38 AS DECIMAL(38, 21))
d19s8 * d19s8b
d19s8 * d19s8b < d19s8
d20 * l
d20s10 * d20s10b
d30s2 + d38s10
d38 * d38b
d38 + d9s4
d38 - d9s4 < 0
d3810 + d3810b
d3810 + d3810b > d3810 - d3810b
d3810 - d3810b
d38s0 + d38s10
d38s0 BETWEEN CAST(d38s38 AS DECIMAL(38, 0)) AND CAST(d3810 AS DECIMAL(38, 0))
d38s10 * d38s10b
d38s10 - d30s2
d38s10 - d38s0
d38s10 - d38s9
d38s38 * d38s38b
d38s9 + d38s10
equal_null(d38, CAST(d38s38 AS DECIMAL(38, 2)))
ifnull(d38s38, d19)
ifnull(d38s38, d19) >= d19
nullif(d19, CAST(d38s38 AS DECIMAL(38, 21))) <=> d19
nullifzero(CAST(d38s38 AS DECIMAL(38, 28))) >= CAST(d38s38 AS DECIMAL(38, 28))
nvl(d38s38, d3810) >= d3810
try_add(d30s2, d38s10)
try_add(d3810, d3810b)
try_add(d3810, d3810b) >= d3810 - d3810b
try_add(d38s0, d38s10)
try_add(d38s9, d38s10)
try_multiply(d38, d38b)
try_multiply(d38s10, d38s10b)
```

Five of them are timed, dense, in `VarkaDecimalBaselineBenchmark`. The EPYC 7763 figure is at 256
bits, four long lanes, so **it is no prediction for the two lanes of the N2**; it says only that
these kernels are worth fusing somewhere:

| value, no nulls | EPYC 7763, 256 bits | Neoverse N2, two runs |
|---|---|---|
| `DECIMAL(20, 2)` times `BIGINT` | 21.9X | 1.0X, 1.0X |
| `DECIMAL(38, 2) x * w` | 25.9X | 1.0X, 1.0X |
| `DECIMAL(19, 8) x * y`, its scale cut | 29.9X | 1.0X, 1.0X |
| `DECIMAL(38, 10) x * y`, its scale cut | 19.7X | 1.0X, 1.0X |
| `DECIMAL(38, 10) x + y`, its scale cut | 34.6X | 1.0X, 1.0X |

The nearest reading at two lanes on Arm is a product that is under the cap and fuses there:
`DECIMAL(20, 2) x * y` with `y` a `DECIMAL(17, 2)` is 21.2X and 19.6X on the N2, and 32.2X on the
EPYC.

**The work, in order.**

1. *The chain.* `VarkaChainDepthBenchmark` on `ubuntu-24.04-arm`, twice. It times the kernel under
   `maxChainDepth` 64 against the row path at depths 16 to 64, and it runs there as it is.
2. *The decimal shapes.* `maxChainDepth` is an emit option with no SQL configuration, so a session
   takes the default cap. The second reading is `VarkaDecimalBaselineBenchmark` on a branch that
   gives aarch64 the cap of 64, beside the committed N2 runs, and it is what decides: the chain is
   `BIGINT` arithmetic and does not price a decimal network.
3. *The cap.* aarch64's cap at 128 bits is set from the two: 64, or the deepest height that is not
   slower than the row path, or 16 with the reading that keeps it. x86 keeps 16.

**What moves with the cap:** the `isa=arm` lines of `sql/varka/matrix/skips.tsv` that name it, the
list of expected plans in `VarkaDecimalBaselineBenchmark`, the default cap that
`VarkaChainDepthBenchmark` asserts, and item 176's list if it is built first.

**Done when** both readings are committed, aarch64's cap follows them, and each of the 44 shapes
fuses on the N2 or has the number that declines it.

### Item 176. A committed list of what the width audit finds on Arm (29 December 2026)

Filed with item 175, from the same reading. The width audit's Arm job failed its suite under a
green job on 8, 19 and 26 December 2026, the runs that were read, and it was noticed on the last.
Part 712b made the job name the failure in its summary with a warning. That tells a reader of the
run and nobody else, and the same 44 shapes are named each time, so a 45th is easy to miss.

**The proposal.** Commit what the audit finds on the N2 runner beyond the x86 column: the declines,
each with its reason, and the refusals, today `CAST(y1 AS FLOAT)` alone. On an aarch64 host of 128
bits the suite compares with that list, and fails on a shape that is new, that is gone, or whose
reason changed.

| | |
|---|---|
| for | only a change fails, so a red job means something new |
| for | a stale line fails too, so the list shrinks when item 175 lifts the cap |
| for | it is the condition of any louder signal: without it a red job, or an issue opened by the sweeps' `report-failure`, fires on every push for the known set |
| against | one more generated file, and no x86 host can make it: it is taken from the runner's artifact |
| against | each new deep decimal shape moves it, as it moves `skips.tsv`, and a pull request learns of it only after the audit has run on Arm |
| against | the refusal of `CAST(y1 AS FLOAT)` comes and goes on x86 with what C2 compiled before it (`m8/rows/732.md`); if it does so on Arm, an exact comparison is flaky and the refusals need a looser rule than the declines |

**After it**, a choice: the job red on a finding, or an issue. The first is simpler, and nothing has
to be stored or closed.

Best after item 175, which may leave the list of declines nearly empty.

**Done when** the audit's suite passes on the N2 against the list, a planted extra line and a
planted missing one each fail it, and a finding reaches someone who has not opened the run.

### Item 177. A kernel hands on the smallest and largest value it wrote (31 December 2026)

*Items 177 and 178 were added by the owner's word of 31 December 2026, from a question about the
post on `TIMESTAMP`.*

Milestone 9 reads the smallest and largest value of a column before the kernel runs (rows 683 and
688), or takes them from the cache's statistics (row 687), and picks the form of a zone lookup by
them. One reading can serve every expression over that column. An expression over a computed value
can often take its range from the input's: `ts + INTERVAL '1' DAY` lies about a day later. A `CASE`,
or the rows a filter kept, give a range that is far too wide or none at all.

**The proposal.** While a kernel writes an output, it keeps the smallest and largest live value, and
the batch carries the two to the next operator. The same pass can say whether the batch is in order.
Who could read them:

| reader | what it gains |
|---|---|
| the next projection or filter | no pass of its own; the narrow form of a lookup or a cast |
| a `GROUP BY` on an integer or a date | an array indexed by the key in place of a hash table, when the range is small |
| a sum | how many rows it can add with no overflow check (item 168) |
| a filter | a batch that no value can pass, or that all pass, is decided at once (item 166) |
| a calendar function | one answer for a batch that lies in one day or month ("Bucket short-circuit" above) |

**What to watch.** The two values are a claim that later code trusts, so a range that is too narrow
gives a wrong answer. A consumer that writes to the batch, or drops rows, must drop the claim or
leave it wider. Without AVX-512 the smallest and largest of longs are a compare and a blend at each
step, so the cost must be read at each width.

**Done when** the cost a row of keeping both values is committed at 128, 256 and 512 bits, with and
without nulls; one reader is built and measured against its own pass; a planted range one too narrow
is caught by a test; and no output that nobody reads pays for it.

### Item 178. Order rows once, use the order many times (31 December 2026)

Sorting a batch for one expression does not pay today. `CAST(ts AS DATE)` takes 6.4 ns a row over
one year in no order and 6.9 over ten, where the table answers
(`m9/results/VARKA-686-table-casts-6975p-c-results.txt`), so an order could save about half a
nanosecond a row. The question is what happens when the order is used many times: by a chain of
operators, or by every query over a cached table.

**The rule, set before any run.** Ordering pays after

    uses = (cost of ordering once) / (gain of one use)

The cost holds the sort, the moving of every other column, and putting the rows back where their
order may be seen. An idea whose `uses` is above 10 for a cached table, or above 1 inside one query,
is declined with its number. **Uses inside one fused chain may share the cost of one ordering** (the
owner's decision of 1 January 2027): the gain of a chain is the sum of the gains of its uses.

**The experiments**, each a benchmark on GitHub's runners with committed results
(`SPIKE_ROW_ORDER.md` has the predictions, and what each of the four needs):

1. *What ordering costs.* Batches of 4,096 and 10,000 rows, `INT` and `BIGINT` keys, in no order,
   nearly in order and in order; then 1, 4 and 16 more columns moved. Three arms: a full sort; a
   split into buckets of time without a full sort, which may be enough for a lookup; and a check
   that finds the batch in order already.
2. *What each use gains.* The same query over ordered and unordered data: the zone functions,
   `GROUP BY` of a day and of an integer key, a selective filter, `CASE`, a join's probe.
3. *Order at the time of caching.* The table is ordered as it is cached: the size of the cache, the
   time to build it, and how many batches a filter skips. Item 7's packed columns are smaller for
   data in order.
4. *A chain.* One query with three to five uses of one order, against the same query without it.

Experiment 1 runs first and may end the idea inside a query. 3 stands without it, since a cache is
built once.

*1 January 2027:* experiment 1 is read on three CPUs (`SPIKE_ROW_ORDER.md` 2.2). A full order of
10,000 rows in no order by a `BIGINT` key, with 4 columns moved and 1 put back, costs 16 to 21 ns a
row, and a split into buckets about 6. The rule waits for the gains of experiment 2.

**What to watch.** A table in another order may answer `LIMIT`, `first`, `collect_list`,
`monotonically_increasing_id` or a sum of doubles in another way than vanilla Spark. So rows are
only moved where Spark promises no order and the result cannot show it, or the user asks for it. The
gain of data that arrives in order comes free: time series and logs often do.

**Done when** the four experiments are committed, each use has its number of `uses`, and each arm is
kept as a row or declined by the rule.
