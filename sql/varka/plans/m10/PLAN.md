# Varka Milestone 10 Plan: whole aggregation queries

*Opened 26 December 2026, while milestone 9 runs. The owner set the theme the same day: `GROUP BY`,
sums and averages over every type Varka has, with strings as keys and filters. The decisions in
section 1 are fixed; this plan works inside them. No row of this milestone starts before
milestone 9 closes.*

This is a task plan, not a scope catalogue. The catalogue, `m10/SCOPE.md`, still sits in this
folder. It moves on to the next milestone, by `dev/varka_catalogue_move.sh`, in a pull request of
its own when milestone 9 closes: about 400 files cite it, and moving it earlier would conflict with
every open branch. Milestone 9's plan and its catalogue were two pull requests too (#1712, #1747).

Spark and Varka were read for this plan at master `e2cd593b3da`. Line numbers are of that commit.

## 1. The question, and what "done" means

**Can a whole aggregation query, and not only its filter, run in Varka's kernels, with Spark's
answer to the last bit, and how much faster is it?** Today a fused filter hands its rows to
Spark's aggregate, and most of the gain is lost there: over 20 million cached rows the pi query
took 606 ms in Spark, 736 ms with the filter alone fused, and 60 ms once the count was fused too
(`VarkaCountBenchmark-jdk25-runner-epyc7763-fused-count-results.txt`).

**The owner's decisions (26 December 2026).**

1. **The theme** is whole aggregation queries: `GROUP BY`, sums and averages over every type Varka
   has, plus strings as grouping keys and in filters.
2. **A hard limit on other types.** `STRING`, with `CHAR` and `VARCHAR`, gets grouping keys,
   `count`, `=`, `<=>`, `IN` and `IS NULL`. `min` and `max` of a string are out: the code showed
   that they are another plan (2.7). `BINARY` comes in only if the string design covers it cheaply.
   `count(x)` takes any type, since it reads validity alone. No string functions, no `LIKE`, no
   casts, no collation but the default; `UUID` later; no `ARRAY`, `STRUCT`, `MAP` or `VARIANT`.
3. **Window functions are out.**
4. **A sum of `DOUBLE` keeps Spark's order**, so it is bit-exact. There is no fast-order mode.
5. **No Parquet measurement first, and no Parquet reader** in this milestone.
6. **Every published number says it is on cached data**, in its headline, with the time to load the
   cache shown apart. This was proposed to the owner and accepted with the scope; the words are not
   the owner's. The published times are Varka and Spark on the same Arrow cache.
7. **The data comes from our own generators with a fixed seed**: `lineitem` by the rules of TPC-H's
   specification, and trips whose distributions follow the published ones. A runner can make both
   and nothing is downloaded. The post says "derived from TPC-H" and claims no TPC result.
8. **No side tracks**: neither the two-kernel proof spike (`m10/SCOPE.md` item 90) nor the
   measurement of what an e-graph would find in the corpus (item 85, step 1).
9. **Nothing starts before milestone 9 closes**, rows 813 and 814 included. *2 January 2027:* Claude
   Opus agents build this milestone, by the owner's word. Until then row 815 was to go to a cheaper
   model.
   *27 December 2026:* reading and small experiments beside milestone 9 were allowed; no row starts.

### 1.1 Goals

- **G1. The six target queries run whole.** TPC-H q6 and q1 at `DECIMAL(15, 2)`, and the four taxi
  queries. *Done when* the plan of each shows no Spark aggregate below the shuffle, no batch falls
  back on the benchmark's data, and its results equal Spark's.
- **G2. Faster than Spark on the same cache.** *Done when* each of the six has committed times on
  the EPYC 7763 at 256 bits, none is slower than Spark, and q6 and q1 meet the target the owner
  sets for them. The owner sets it after row 813, which measures Spark and splits its time between
  filter, expressions and grouping, and before row 815 starts.
- **G3. The functions.** Group 1: `count`, `count_if`, `sum`, `try_sum`, `avg`, `mean`, `try_avg`,
  `min`, `max`. Group 2: the seven names of `stddev*` and `var*`, `bit_and`, `bit_or`, `bit_xor`,
  and the five of `bool_and`, `every`, `bool_or`, `any` and `some`. That is 24 of the 88 aggregate
  names Spark registers. *Done when* the census of row 814 counts each fused over every type of
  decision 1 it takes, grouped and ungrouped, or names the reason.
- **G4. The keys.** Any number of keys, of every fixed-width type Varka has and of strings.
  *Done when* the census of keys says so and a table test groups by each type, null, NaN and both
  zeros among the values.
- **G5. Spark's answer.** *Done when* Spark's own aggregate suites pass over inputs cached with the
  Arrow serializer, with a committed count of the aggregates that fused (section 6), the fuzzer
  draws aggregates each night, and the sum arithmetic of 2.4 is proven.
- **G6. No shape slower.** *Done when* milestone 9's gate (row 680), which times scalar expressions,
  times the aggregate shapes too (row 824), a grouping with as many groups as rows among them.
- **G7. The post**, on the six queries.

### 1.2 What is out

- Decisions 2, 3 and 5, and with them any join. A target is one table.
- `percentile*`, `median`, `collect_*`, `listagg`, `mode`, `regr_*`, histograms and sketches.
  `first`, `last`, `any_value`, `min_by`, `max_by`, `corr` and `covar_*` only if time allows.
- Work of its own for `count(DISTINCT x)`, `ROLLUP`, `CUBE` and `GROUPING SETS`. Spark rewrites them
  to groupings, some with an `Expand` below, and what then fits the operator runs.
- Streaming aggregates, session windows, Python aggregates and user-defined ones.
- The final aggregate above the shuffle. It reads rows from an exchange, few of them, and stays
  Spark's.
- Every other row that milestones 8 and 9 marked as moved to milestone 10 and that section 3 does
  not name. Of them this plan takes 351, 364 and 366, and since January 2027 four that no goal of
  1.1 needs: 878, three forms of the nanosecond timestamps that row 699 of milestone 9 leaves; 800,
  the expressions slower than Spark at 128 bits; 912, a decimal of 35 to 38 digits cast to
  `TIMESTAMP`; and 913, `gcd` and `lcm`. A fifth, 696, is about the work and not about Varka: the
  census's files, one an entry. The rest go on with the catalogue.

## 2. Design

### 2.1 The six queries, expression by expression

TPC-H's text is in the tree (`sql/core/src/test/resources/tpch/q1.sql`, `q6.sql`). Its schema there
has `DECIMAL(10, 0)` measures (`TPCHBase.scala`), which make every price a whole number; the
specification's `DECIMAL(15, 2)` is what this milestone runs. The data is decision 7.

The taxi queries are **not** in the tree. The text below follows `m10/SCOPE.md` section 1.5 and the
four queries that ClickHouse's documentation publishes for this data set
(`https://clickhouse.com/docs/getting-started/example-datasets/nyc-taxi`; it takes the year of a
`DATE` column, where these take it of the pickup time). Row 813 pins it with the schema: `cab_type
STRING`, `passenger_count INT`, `pickup_datetime TIMESTAMP`, `trip_distance DOUBLE`, `total_amount
DOUBLE`.

- T1: `SELECT cab_type, count(*) FROM trips GROUP BY cab_type`
- T2: `SELECT passenger_count, avg(total_amount) FROM trips GROUP BY passenger_count`
- T3: `SELECT passenger_count, year(pickup_datetime), count(*) FROM trips GROUP BY 1, 2`
- T4: `SELECT passenger_count, year(pickup_datetime), round(trip_distance), count(*) FROM trips
  GROUP BY 1, 2, 3 ORDER BY 2, 4 DESC`

"Compiles" is what the compilers accept today; it was read from the code, not run, and row 813 runs
it. "In Varka today" is whether that expression reaches a Varka node in this query. The two differ
because Spark leaves an aggregate's argument inside the aggregate, where no Varka rule looks: only
a filter and a projection are rewritten, and of the aggregates only a lone `count(*)`.

| query | expression | type | compiles on master | in Varka today |
| :--- | :--- | :--- | :--- | :--- |
| q6 | `l_shipdate >= .. AND l_shipdate < ..` | `DATE` | yes, `VarkaConditionCompiler.java:957-1003` | yes, the filter |
| q6 | `l_discount BETWEEN 0.05 AND 0.07` | (15, 2) | yes, the same | yes, the filter |
| q6 | `l_quantity < 24` | (15, 2) | yes, the same | yes, the filter |
| q6 | `l_extendedprice * l_discount` | (31, 4) | yes, `wideningProduct`, `VarkaDecimalCompiler.java:1596` | **no**, in the aggregate |
| q6 | `sum` of it | buffer (38, 4) and `isEmpty` | no aggregate | no |
| q1 | `l_shipdate <= ..` | `DATE` | yes | yes, the filter |
| q1 | `l_returnflag`, `l_linestatus` as keys | `STRING` | **no**: no string reaches a kernel | no |
| q1 | `sum(l_quantity)`, `sum(l_extendedprice)` | buffer (25, 2) | the column, yes; the sum, no | no |
| q1 | `l_extendedprice * (1 - l_discount)` | (32, 4) | yes, `wideningProduct` over a (16, 2) difference | **no**, in the aggregate |
| q1 | that `* (1 + l_tax)` | 49 digits, capped to (38, 6) with its scale kept | yes, `checkedProduct`, `:1916`; not timed at this shape | **no**, in the aggregate |
| q1 | `avg` of three columns | buffers (25, 2) and a count | the column, yes; the average, no | no |
| q1 | `count(*)`, grouped | `BIGINT` | ungrouped only, `VarkaColumnarRule.scala:182-203` | no |
| T1 | `cab_type` as a key | `STRING` | **no** | no |
| T2 | `passenger_count` as a key | `INT` | the column, yes; a key, no | no |
| T2 | `avg(total_amount)` | buffer `DOUBLE` and a count | the column, yes; the average, no | no |
| T3, T4 | `year(pickup_datetime)` | `INT` | **no**: `TIMESTAMP` is declined whole, `VarkaTypes.java:732`; milestone 9's fields | no |
| T4 | `round(trip_distance)` | `DOUBLE` | yes at scale 0, `VarkaRoundingCompiler.java:368`; a band of values declines its batch | yes, in a projection that fuses in part |
| q1, T4 | `ORDER BY` | | Spark's sort, over few rows | no, and stays so |

T4's projection carries `year(..)`, which declines, beside `round(..)`, which fuses. It is kept,
since its entries left to Spark (one) do not outnumber its fused ones (one):
`VarkaPartialDecline.java` leaves a projection whole to Spark only where they do and also outweigh
them.

What the table says:

- **The expressions are nearly done and the aggregates are not begun.** Of the scalar expressions
  only `year` over a `TIMESTAMP` is missing. It is milestone 9's row 668, which waits for the type
  (656), the zone's node (682), the zone's kernels (657) and the pilot (659).
- **The products compile and are never used.** Alone, over 2 million rows, `x * y` at (15, 2) takes
  24 ms against Spark's 398, and `x * (1 - y)` 26 against 476
  (`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`). Moving the argument out of
  the aggregate is what lets q6 and q1 have that.
- **Every decimal buffer of the targets is wider than 18 digits.** So the two-word sum is on the
  critical path of both TPC-H queries and is not a later refinement.
- **What a bare `DOUBLE` column gains is not known.** T2's average has no expression under it and no
  filter. Its additions stay in row order (2.3), so any gain comes from the keys and from not
  building rows; row 813 measures Spark's share of each.
- **q1 needs strings.** Its two keys are one character each, so row 820 is on q1's path.
- **None of the six needs rows 351, 364 or 366.** An average of decimals divides only in Spark's
  final aggregate. The three widen the arguments an aggregate can take, beside the path.

### 2.2 What Spark's buffers are

| function | buffer | what a kernel must keep |
| :--- | :--- | :--- |
| `count(x)`, `count(*)` | `count BIGINT`, from 0 (`Count.scala:82-84,94-104`) | nothing: any order |
| `sum` of integers, intervals | `sum`, null until the first value; under `TRY`, `sum` from 0 and `isEmpty` from true (`Sum.scala:106-137`) | the overflow of 2.4 |
| `sum` of `DECIMAL(p, s)` | `sum (min(p + 10, 38), s)` from 0, and `isEmpty` (`Sum.scala:82`) | the overflow of 2.4 |
| `sum` of `FLOAT`, `DOUBLE` | `sum DOUBLE`, null until the first value, then from `0.0` | row order |
| `avg` of `DECIMAL(p, s)` | `sum (min(p + 10, 38), s)` and `count` (`Average.scala:81`) | the overflow of 2.4 |
| `avg` of integers | `sum DOUBLE` and `count`: each integer is cast first (`Average.scala:84,133`) | row order, unless the sum is exact |
| `avg` of intervals | the interval and `count` | the overflow of 2.4 |
| `stddev*`, `var*` | `n`, `avg`, `m2`, all `DOUBLE` (`CentralMomentAgg.scala:76`) | row order; a division a row (`:125`) |
| `min`, `max` | the value, null at first; replaced only by a strictly smaller or greater one | for floats, which of two equal values came first |
| `bit_*` | the value | nothing: any order |

Notes on the table:

- **The optimizer changes narrow decimals before Varka sees them** (`Optimizer.scala:3860`). A sum
  at 8 digits or fewer becomes a `BIGINT` sum of `UnscaledValue(x)`, and an average at 11 or fewer
  a `DOUBLE` average of it. No Varka compiler has an arm for `UnscaledValue`, which is a plain read
  of the column's long. Row 816 adds it, or every narrow decimal misses.
- **Three families are other functions in disguise.** `count_if(p)` is `count(nullif(p, false))`,
  `bool_and` is `min` and `bool_or` is `max` over a `BOOLEAN`.
- **`0.0` and `-0.0` are equal and NaN is the greatest** in Spark's order, and `max` keeps the first
  of two equal values (`arithmetic.scala:1768`, a strict `gt`). So the sign of a zero answer is the
  first zero's in row order. A lane reduction finds the value and, where it is a zero, reads the
  first one's sign.
- **An average of integers is exact while every running sum stays within `2^53`,** and exact sums
  have the same bits in every order. The last sum does not show it, since values of both signs
  cancel: the magnitude bound of 2.4, taken against `2^53`, does. Where it holds, lanes may be
  used.
- **`min` and `max` over decimals keep their type.** The optimizer only moves a widening cast out of
  them (`Optimizer.scala:3943-3956`), so row 817 takes them, in one word to 18 digits and two above.

### 2.3 The order in which a sum of doubles sees its rows

Spark's partial aggregate takes one row at a time from its child, in the order the child gives them
(`TungstenAggregationIterator.scala:206`), and adds it to the buffer of its group. So a group's
partial sum is `((0.0 + v1) + v2) + ...` over that group's rows of one partition, in row order.
Three things follow.

- **What a grouped kernel must keep.** Each group's values are added in row order, onto the buffer
  carried from the batch before. Two different groups are independent. A kernel may compute the
  arguments, the keys, the hashes and the group numbers in lanes; the additions of one group stay
  in a chain.
- **What it may not do** for an order-bound function: split a group across lanes and add the lanes
  at the end, or hold two buffers for a group and add them later. The replicated accumulators of
  `m10/SCOPE.md` item 89 point 3 are therefore for counts, integers, decimals and bits only.
- **What the reference is.** Spark itself does not always give one answer. When its hash map runs
  out of memory it writes the map out, starts again and adds the partial sums
  (`TungstenAggregationIterator.scala:260`), its adaptive pass-through does the same, and the final
  aggregate adds the partitions' buffers in the order the shuffle delivers them. **By definition,
  the reference here is Spark's partial buffer over the same rows of the same partition with no
  spill.** Varka meets it to the bit while its memory is granted. When memory is refused it may
  write its partial buffers out and go on, as Spark does on a spill, and a `DOUBLE` sum may then
  differ in its last bits, as Spark's own does. This is the default, and row 819's plan settles the
  mechanism. Tests compare partial buffers, or run one partition; a test of a `DOUBLE` sum over
  several partitions would fail at random against Spark itself.

**What this costs is not measured.** The additions of one group are a chain, so lanes do not speed
them up. That bounds the kernel, not the query: over the Arrow cache Spark takes 26 to 30 ns a row
for a filter and a count (`VarkaCountBenchmark`'s fused-count file), far more than one dependent
addition, and a kernel that builds no rows saves part of that even for `sum(x)` over a bare `DOUBLE`
column. Spark's own `AggregateBenchmark` does not answer it: its 0.7 ns a row is `sum(id)` over
`spark.range`, a `BIGINT` with no cache. Row 813 times ungrouped `sum(x)`, `avg(x)` and `stddev(x)`
over a cached `DOUBLE` column. `stddev` and `var` also divide once a row, in Spark and here.

### 2.4 Overflow at the right row

Spark checks each addition, so what it does depends on every running sum and not only on the last.
A lane sum adds in another order. It can pass a limit that Spark's order never reaches, or miss one
that Spark's order does.

| buffer | mode | what Spark does when a running sum leaves the type |
| :--- | :--- | :--- |
| `BIGINT` | legacy | wraps; any order gives the same bits |
| `BIGINT` | ANSI | raises at that row, even if a later row would bring it back |
| intervals (an `INT` or a `BIGINT`) | legacy, ANSI | raises at that row in both |
| `BIGINT`, intervals | `TRY` | null, and null for good, with `isEmpty` false |
| decimal, grouped | all | the buffer turns null as it is written (`UnsafeRow.java:271`); the final aggregate raises or gives null |

**The rule.** Before a batch's sum is used, a bound proves that no running sum can leave the type
in any order: the magnitude carried in, plus the rows times the largest magnitude in the batch.
Where it holds, lanes add in any order. Where it does not, the batch is added in row order by the
fallback, which is Spark's own behaviour. The bound is cheap where types give it:

- A `DECIMAL(p, s)` with `p <= 28` has a buffer ten digits wider, so fewer than `10^10` rows
  cannot overflow it. This covers every bare column of the targets.
- `INT` and narrower into `BIGINT`: `2^32` rows are safe. A year-month interval is summed in an
  `INT`, so it reads the batch's largest magnitude, as `BIGINT` does.
- q6's product at (31, 4) into (38, 4) and q1's at (32, 4) into (38, 4) have seven and six digits
  to spare, and q1's (38, 6) into (38, 6) none. These read the largest high word of the batch.

The two limits on rows are guards that the node keeps: it counts the rows it has read in the
partition, and past the limit it bounds each batch by its largest magnitude, as for `BIGINT`.

**The ungrouped decimal sum looks different in Spark.** Generated code with no keys holds the
buffer in Java variables (`AggregateCodegenSupport.scala`), and the check of the grouped path is in
writing the row. So the two may answer differently when a running sum leaves 38 digits and comes
back. Row 817 settles this with a test on stock Spark before it writes a kernel, and Varka follows
whichever path Spark would have taken for that query.

**Adding wide decimals in lanes.** A batch of longs is added in long lanes and folded into the
two-word buffer often enough that no lane wraps: 9,223 values of 15 digits fit one long. Values past
18 digits are added as two words with a carry.

**At 128 bits nothing new declines** (the owner's decision of 2 January 2027: what is slower than
Spark there stays in Varka, is listed, and is made faster in this milestone). A sum or a key over a
decimal column runs at 128 bits; its row measures it there, and a loss goes on the never-slower
gate's list (`VARKA-824.md` 3.6) with that row or row 800 as its owner. The decline that exists
stays as it is: a projection's computed value that reads a decimal column is Spark's there
(VARKA-597, `TWO_LANE_READ_REASON` in `VarkaDecimalCompiler.java`). An aggregate's computed
arguments are such a projection, so q6 and q1 stay Spark's aggregates at 128 bits.

### 2.5 The operator

One node, **the partial aggregate**, below the shuffle. It takes a columnar child, the filter's
condition, the keys, and each aggregate's argument; it gives rows of the keys and Spark's partial
buffers, bit for bit. Spark's final aggregate reads them and never knows.

- **It absorbs the filter**, as `VarkaFilterCountExec` does: the selection is a mask over the
  update and nothing is compacted. A `FILTER (WHERE ..)` clause is one more mask, for one function.
- **It computes the arguments itself**, in the same kernel where they fit one (section 2.1).
- **It compiles its grouping expressions as well as its arguments.** Spark moves a computed key such
  as `year(..)` into a `Project` below the aggregate, which today's rewrite takes. A `FLOAT` or
  `DOUBLE` key does not stay a plain column: the physical planner wraps the aggregate's own grouping
  expression in `KnownFloatingPointNormalized(NormalizeNaNAndZero(..))`
  (`SparkStrategies.scala:646-652`). Varka compiles both (`VarkaNodeCompiler.java:307`,
  `VarkaFloatingCompiler.java:122`), so the node only has to ask. The two left the census's scope on
  13 December 2026 because no query brings them to Varka; for a grouping key that stops being true,
  and row 814 puts them back.
- **All or nothing.** If one function of the aggregate declines, the whole aggregate is Spark's.
  Splitting it would need two hash tables and a join of their results.
- **A batch that cannot run** goes through Spark's own update expressions, row by row, into the same
  buffers. So the buffers have one layout that both paths write.

**Complete mode.** Where the data already has the right partitioning, or is one partition, Spark
merges the two aggregates into one before Varka's rule runs (`QueryExecution.scala:908`, on by
default). There is then no final aggregate to hide behind. The rule undoes the merge: Varka's
partial node below, Spark's final aggregate above, in the same stage. This is one shape to build in
place of two, and a benchmark over one partition meets it at once.

### 2.6 Grouping

Two forms, chosen by the keys' types and by what the batches hold.

**Few groups (row 818).** A small integral, `BOOLEAN` or `DATE` key whose range in the data is short
indexes an array of buffers directly. No hash is computed. With 64 groups or fewer, buffers whose
order is free are kept in a few copies and added at the end, so that neighbouring rows of one group
do not wait for each other. For functions whose order is not free, `DOUBLE` sums among them, row 818
also times one loop that adds all sums of a row and then goes to the next: each sum keeps its order.
A value outside the range moves the task to the hash table, its buffers with it.

**The hash table (row 819).** Lanes compute the hash and the group numbers; the probe is scalar at
first, since the Vector API has no scatter to a memory segment (`m10/SCOPE.md` item 4). Several
keys are packed into fixed words, with a bit for each null. Buffers are kept by column.

**When memory runs out.** The table asks Spark's memory manager and may be refused. It then writes
out what it holds as partial rows, clears itself and goes on, for every function: the final
aggregate merges two partial rows of one group in any case, and as 2.5 leaves no complete mode in
Varka, every table has a final aggregate above it. If even the emptied table is refused, the task
stops with Spark's own out-of-memory error, as Spark's does
(`TungstenAggregationIterator.scala:276`).

This is what Spark does, and its answer is then its own second one. On a spill Spark starts new
buffers (`TungstenAggregationIterator.scala:260`) and later adds the pieces by `mergeExpressions`
(`Sum.scala:154-171`). So a checked sum is checked inside each piece and again where pieces are
added, and not along the whole run of rows. Under ANSI a sum that would leave `BIGINT` across the
split and come back does not raise; one that leaves it inside a piece does. Under `TRY`, and for
decimals, a piece that overflowed is null and makes the whole null. Varka's split keeps these rules,
though it may fall at another row than Spark's. So 2.3's definition holds for checked sums as it
does for `DOUBLE`: equal to Spark with no spill while memory is granted, and an answer Spark could
give at some spill when it is not.

**Many groups.** A grouping that does not reduce its input gains nothing from a partial phase, and
the number of groups is not known when the query is planned. So the rule is decided at run time
only, by the rows and groups the node has seen, and **no aggregate declines at plan time because its
key could have many groups**. The node looks at the share of new groups among its latest rows. Where
that share is so high that the table costs more than it saves, rows pass through, one partial row
each, and only as long as the rows passed are at most half of what the table would have cost up to
then. With the cost measured right that is at most 1.5 times "all through the table", which is
proven. Against the better of that and "all passed", the worst cells tried are 1.35 on the grid from
two million rows on, 1.43 in an order found by a search for bad cases, 1.87 at 40,001 rows where the
cost of a row jumps as the table grows, and 2.5 just past 10,000 rows, where the loss is under a
millisecond. With the cost wrong by two the worst found from 30,000 rows on is 2.07 (`VARKA-819.md`
3.6). A query with few groups, T2 for one, never meets the rule. Passing is allowed only where
splitting a buffer cannot change the answer, since memory is not short here:

| the buffer may be split | it may not |
| :--- | :--- |
| `count`, `bit_*`, `bool_*`; `min` and `max` but for floats | `min` and `max` of floats: which zero came first |
| `sum` of integers in legacy mode, which wraps | `sum` of `BIGINT` under ANSI and `TRY` |
| `sum` of `INT` and narrower, in every mode, under 2.4's guard of `2^32` rows | `sum` and `avg` of intervals, checked in every mode |
| `sum` and `avg` of `DECIMAL(p, s)`, `p <= 28`, under 2.4's guard of `10^10` rows | `sum` and `avg` of wider decimals |
| `avg` of `TINYINT` and `SMALLINT`: within `2^53` for `2^38` rows | `avg` of `INT` and `BIGINT`: `INT` passes `2^53` after `2^22` rows |
| | `sum` and `avg` of floats, `stddev*`, `var*` |

The right column needs a bound over rows not yet read, so there is none. An aggregate passes through
only if all its functions are in the left column. If it then reaches a guard's limit of rows, it
goes back to the table for the rest of the partition.

An aggregate with a function in the right column has three ways on, and all keep every buffer whole:
stay in the table; copy the table's buffers into Spark's own hash map and let Spark's row code
finish the partition; or, *added on 1 January 2027*, keep the remaining rows in memory, in 256 runs
by their hash, and group run by run, so that each run's groups fit in the cache. An append keeps the
order of rows, so a group still has one buffer and its rows in order; that is our argument, and a
test checks it. For the left column there is a second way beside passing through: a *frozen* table,
which, while rows pass, passes on only those it does not know. Row 819's part A measures Spark, the
table and these four ways at 1, 2, 10, 100 and 1,000 rows a key and over skewed keys, before the
table is wired into the node, sets the cost of a row and drops what does not pay. If no way reaches
Spark's time at few rows a group, no rule is left that spares the queries with few groups, and part
A's numbers go to the owner, who decides whether G6 takes an exception.

### 2.7 Strings

A string column of the Arrow cache is offsets and bytes (`VarCharVector`). Two uses, one load:

- **A key of up to 8, then up to 16 bytes** is read into one or two longs with its length, and is
  from then on a fixed-width key of 2.6. That covers q1's flags and T1's cab type. A `CHAR(n)`
  value is padded to `n`, so TPC-DS keys are often longer.
- **A longer key** is hashed over its bytes and compared by length and bytes on a match (row 821).
- **A filter** `x = 'lit'`, `<=>` or `IN` compares the length first and then the same words.
- **`min` and `max` of a string are another plan.** Their buffer has no fixed width, so Spark plans
  a sort and a sort aggregate, and Varka's rule would have to replace both. So they are out
  (decision 2), and such an aggregate stays Spark's.

Only the default collation, where equality is equality of bytes. Any other declines.

## 3. Tasks

Sizes are the house's small, medium and large. A large row names its parts, each one pull request
under 1000 counted lines. New rows start at 813 and open **Filed**; each gets its plan file in the
pull request that opens it. A plan is self-contained, so that a builder needs no other context.
Row 878 has its plan already: the part sheets of `m9/VARKA-699.md` 5, and for part u the row itself.
Row 800 keeps its one file in milestone 8, `m8/rows/800.md`; what this milestone asks of it beyond
that file is in section 4.

The table is one file a row under `rows/`, named by the row's number;
`dev/varka_plan_rows.py table m10` prints it and `row <n>` prints one row.

<!-- varka-task-table -->

### 3.1 Goals to rows

| goal | rows |
| :--- | :--- |
| G1 the six queries | 813, 815 to 820 |
| G2 speed | 813, 815 to 820, 825 |
| G3 the functions | 814, 816, 817, 822, and 351, 364 and 366 for their arguments |
| G4 the keys | 814, 818 to 821 |
| G5 Spark's answer | 824, and a test in every row |
| G6 no shape slower | 819, 823, 824 |
| G7 the post | 825 |
| none: moved from milestone 8 | 800 |
| none: from milestone 9 | 696, 878, 912, 913 |

## 4. Order, and who builds

| wave | rows |
| :--- | :--- |
| W0, what there is | 696 the census's files one an entry, then 814 the census; 813 the baseline beside them |
| W1, the operator | 815 |
| W2, ungrouped | 816, then 817. **q6 whole** |
| W3, grouped | 818, after 817. **T2 whole**; then 819. **T3 and T4 whole**, with milestone 9's `year` |
| W4, strings | 820. **T1 and q1 whole**; then 821 |
| W5, breadth | 822, 823, and 351, 364, 366 |
| W6, the close | 825 |
| beside all of them | 800, 878, 912, 913 |

Claude Opus agents build every row and draft the post (decision 9). The lead reads the results.

Row 824 runs through every wave from W1: each row brings its cases, and its fuzzer part starts as
soon as row 816 merges.

**Row 696 opens the milestone**, by the owner's word of 2 January 2027. Two branches that fuse
neighbouring entries conflict in the census's files today, and the rows from W1 on change them side
by side. Row 814 changes the same files, so it comes after 696. Row 813 touches none of them and
waits for nothing.

**The critical path** is 813 and 814, with 696 before 814, then 815, 816, 817, 818, 819, 820, 825.
Rows 351, 364 and 366 are beside it and wait for no row here; their built parts are on local
branches (`m9/PLAN.md` 3.2) and can land as soon as this milestone starts.

**Rows 878, 800, 912 and 913** are beside the path too. No goal of 1.1 needs them, and no row waits for
them.

- *878*: about 5,250 counted lines by the estimates of its parts, and none has a branch.
- *800*: by the owner's decision of 2 January 2027, what is slower than Spark at 128 bits stays in
  Varka, is listed, and is made faster here. The list is `sql/varka/ci/never-slower.tsv`. On
  2 January 2027 it holds 222 checks at 128 bits, 221 of row 800 and one of row 603. Beside the
  list the row has the forms that milestone 9 declines
  there, named in its file, and a sum or a key of this milestone that loses there and that its own
  row does not mend (2.4). The known cause is a vector mask that C2 does not compile at two long
  lanes, so a kernel with no mask is tried first. *Done here when* each line that names row 800 is
  gone, by a 128-bit run that reads the expression no slower than Spark, or stays with the time of
  the best form tried and the reason; and each of those declines is replaced by a kernel that is
  ahead, or stays with its time.
- *912*: small. The cast's two-word form is there, and its proofs
  and tests stop at 34 digits.
- *913*: a measurement first. Spark's `gcd` is a loop whose length differs by row, so it is built
  only if a kernel of the loop is faster, and else declined by name.

**Sizes, 2 January 2027**, by the plans' own estimates, in counted lines: row 815 about 4,060 in six
parts; row 818 about 5,340 in eight, of which F and G, 1,200, are beside the critical path; row 819
about 5,520 in nine. Two parts of 819 come only if a measurement asks for them: A4, about 300, and
G, about 900. **Measured first, then built:** 819's part B, which wires the table, waits for A1b's
times and for A2, which edits the same file; A3, 530, runs beside B and C, and D waits for it
(`VARKA-819.md` 8). So two dispatches on a runner are on the critical path. New since 28 December
are 818's F and G and 819's A2, A3, A4 and G (`READING_GROUPING.md` 8). Row 825 waits for neither
818's F and G nor 819's A4 and G.

**What it needs from milestone 9:** `year` over a `TIMESTAMP` (T3 and T4: row 668, behind 656, 657,
659 and 682), the `TIMESTAMP` lane (row 656, for its `min`, `max` and keys), the split of the IR's
nodes (row 807, since row 815 adds nodes), and the never-slower gate (row 680).

## 5. Risks

- **The gain is smaller than the pi query's.** That was a count, with no buffer to update. Row 813
  splits Spark's time first, and the owner sets G2's target on it before the operator is built.
- **`DOUBLE` measures bound T2.** Section 2.3 leaves its additions scalar, so the gain has to come
  from the keys and from building no rows. How much that is, row 813 says.
- **The method size limit.** q1 has eight aggregates, two of them over products of two words. One
  kernel may pass the emitter's budget, and row 815 must be able to split a stage's arguments over
  several.
- **Two paths into one buffer.** The kernel and the row fallback both write it, and an error there
  shows only when a batch falls back in the middle of a group. Row 824 forces fallbacks at random
  batches.
- **Memory.** A new consumer of Spark's memory manager can fail where Spark did not. Row 819 tests
  with memory refused at each request in turn.
- **String loads** may cost more than the lanes save on one-byte keys. Row 820 prices three forms of
  the load before it chooses (`m10/SCOPE.md` item 89 point 2).
- **None of the data is in the tree**, TPC-H's or the taxi's. Row 813 writes both
  generators first (decision 7). No page that states the shares of the trips' columns was found in a
  short search on 26 December 2026, and a generator with invented shares would not be "following the
  published ones"; row 813 says what it does then.
- **Ideas from papers that do not carry over.** The three new ways to group rows come from C++ on
  other machines. Each is an arm with a written line that drops it (`VARKA-818.md` 6, `VARKA-819.md`
  6), and no row depends on one.
- **Milestone 9 closes late.** Then all of this waits (decision 9). If it closes without row 668, T3
  and T4 wait for that row and the other four queries do not.

## 6. Tests

- **Buffers against Spark's**, one partition, no spill: every function, type, mode and null rate,
  the batch boundary inside a group, an empty input, and an all-null group.
- **Overflow in the middle:** sums that leave the type and come back, for each row of 2.4's table.
- **Spark's suites:** `DataFrameAggregateSuite` and the `group-by*.sql` golden files in `sql/core`,
  and `HashAggregationQuerySuite` in `sql/hive`. Most of their inputs are not cached, so with Varka
  merely on they pass with nothing fused. The run caches their tables and views with the Arrow
  serializer, counts the aggregates that became Varka's node, and fails under the committed count.
- **The fuzzer** draws keys, functions, a filter and a forced fallback, and checks each query
  against Spark and against its own split by a predicate (`m10/SCOPE.md` item 82).
- **Proofs:** the bound of 2.4, and the two-word sum with its folding of long lanes, for the
  solvers that `sql/varka/proofs` already runs.

## 7. Questions for the owner

The four that the draft asked were answered on 26 December 2026: decision 2 for `min` and `max` of a
string, and decisions 7 to 9. Two more were asked and answered on 1 January 2027. None
is open.

1. **May a grouping keep its remaining rows in memory?** The partitioned form of `VARKA-819.md` 3.9
   needs 16 bytes a row for a key and one argument, 320 MB for 20 million rows in a task, where the
   table of 2 million groups needs about 100 MB (our arithmetic).
   - **(a) Yes, charged to Spark, and given up when Spark refuses** (recommended). *For:* it is the
     one way past the cache for a `DOUBLE` sum, and no query fails that the table would finish.
     *Against:* a task may hold three times the memory, and take it from its neighbours.
   - (b) Yes, and the runs may be written to disk. *For:* it never falls back. *Against:* a second
     spill to build and test, for a case that Spark's own sort handles.
   - (c) No. The arm is dropped from part A2, and many groups with a `DOUBLE` sum stay in the table.

   **Answer (1 January 2027): (a).** What a refusal gives up is the partitioned form, and not Varka:
   the rows kept so far are grouped and freed, and every later row goes through Varka's table. Varka
   writes no kept row to disk.
2. **If the partitioned form wins in part A2, is it built in this milestone?** It is about 900
   lines.
   - **(a) Yes, beside the critical path** (recommended): row 825 does not wait for it. *For:* G6
     asks that no shape be slower, and this is the shape most likely to be. *Against:* one more
     large part late in the milestone.
   - (b) In the next milestone, with A2's numbers as its reason. *For:* milestone 10 closes sooner.
     *Against:* G6 may then need an exception (rule 4 of `VARKA-819.md` 6).

   **Answer (1 January 2027): (a),** if the form wins in part A2.
