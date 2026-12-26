# Varka Milestone 10 Plan: whole aggregation queries

*Opened 26 December 2026, while milestone 9 runs. The owner set the theme the same day: `GROUP BY`,
sums and averages over every type Varka has, with strings as keys and filters. The decisions in
section 1 are fixed; this plan works inside them. No code of this milestone starts before milestone
9 closes, unless the owner answers question 4 of section 7 otherwise.*

This is a task plan, not a scope catalogue. The catalogue, `m10/SCOPE.md`, still sits in this
folder. It moves on to the next milestone, by `dev/varka_catalogue_move.sh`, in this plan's own pull
request, once milestone 9's part 807b has merged. Every citation of it here is by its path and an
item number, so the script rewrites them all; this paragraph is then corrected by hand.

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
   `count`, `=`, `<=>`, `IN` and `IS NULL`, and `min` and `max` last. `BINARY` comes in only if the
   string design covers it cheaply. `count(x)` takes any type, since it reads validity alone. No
   string functions, no `LIKE`, no casts, no collation but the default; `UUID` later; no `ARRAY`,
   `STRUCT`, `MAP` or `VARIANT`.
3. **Window functions are out.**
4. **A sum of `DOUBLE` keeps Spark's order**, so it is bit-exact. There is no fast-order mode.
5. **No Parquet measurement first, and no Parquet reader** in this milestone.
6. **Every published number says it is on cached data**, in its headline, with the time to load the
   cache shown apart. This was proposed to the owner and accepted with the scope; the words are not
   the owner's. The published times are Varka and Spark on the same Arrow cache.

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
  not name. Of them this plan takes 351, 364 and 366 alone; the rest go on with the catalogue.

## 2. Design

### 2.1 The six queries, expression by expression

TPC-H's text is in the tree (`sql/core/src/test/resources/tpch/q1.sql`, `q6.sql`). Its schema there
has `DECIMAL(10, 0)` measures (`TPCHBase.scala`), which make every price a whole number; the
specification's `DECIMAL(15, 2)` is what this milestone runs. The data is question 2 of section 7.

The taxi queries are **not** in the tree. The text below is an assumption, from the structure in
`m10/SCOPE.md` section 1.5, and row 813 pins it with the schema: `cab_type STRING`,
`passenger_count INT`, `pickup_datetime TIMESTAMP`, `trip_distance DOUBLE`, `total_amount DOUBLE`.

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
  cannot overflow it. A count of rows is the whole guard. This covers every bare column of the
  targets.
- `INT` and narrower into `BIGINT`: `2^32` rows are safe. A year-month interval is summed in an
  `INT`, so it reads the batch's largest magnitude, as `BIGINT` does.
- q6's product at (31, 4) into (38, 4) and q1's at (32, 4) into (38, 4) have seven and six digits
  to spare, and q1's (38, 6) into (38, 6) none. These read the largest high word of the batch.

**The ungrouped decimal sum looks different in Spark.** Generated code with no keys holds the
buffer in Java variables (`AggregateCodegenSupport.scala`), and the check of the grouped path is in
writing the row. So the two may answer differently when a running sum leaves 38 digits and comes
back. Row 817 settles this with a test on stock Spark before it writes a kernel, and Varka follows
whichever path Spark would have taken for that query.

**Adding wide decimals in lanes.** A batch of longs is added in long lanes and folded into the
two-word buffer often enough that no lane wraps: 9,223 values of 15 digits fit one long. Values
past 18 digits are added as two words with a carry. At 128 bits a decimal in a projection already
declines on x86 (`TWO_LANE_READ_REASON`, `VarkaDecimalCompiler.java:223`), and the sums decline
with it.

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
  (`SparkStrategies.scala:493-500`). Varka compiles both (`VarkaNodeCompiler.java:307`,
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
order is free are kept once a lane and added at the end, so that neighbouring rows of one group do
not wait for each other. A value outside the range moves the task to the hash table, its buffers
with it.

**The hash table (row 819).** Lanes compute the hash and the group numbers; the probe is scalar at
first, since the Vector API has no scatter to a memory segment (`m10/SCOPE.md` item 4). Several
keys are packed into fixed words, with a bit for each null. Buffers are kept by column.

**When memory runs out.** The table asks Spark's memory manager and may be refused. It can then
write out what it holds as partial rows, clear itself and go on: the final aggregate merges two
partial rows of one group in any case, and as 2.5 leaves no complete mode in Varka, every table has
a final aggregate above it. Section 2.3 says what this may do to a `DOUBLE` sum. A checked integral
or decimal sum may be split only under 2.4's bound taken over the whole partition, or a running sum
that Spark would have caught is lost.

**Many groups.** A grouping that does not reduce its input gains nothing from a partial phase, and
the number of groups is not known when the query is planned. So the way out is at run time. After a
first run of rows, and at each growth of the table, the node compares rows with groups. Where the
ratio is under a threshold:

- **if every function's buffer may be split** (counts, bits, `min` and `max` but for floats, and
  sums under the bound above), the table is written out and the remaining rows pass through as
  partial rows of one row each, as Spark's adaptive pass-through does (off by default there);
- **if one may not** (sums and averages of floats, `stddev`, `var`), passing through would break 2.3
  with memory to spare, so the table goes on.

Row 819's first part measures Spark, the table and the pass-through at 1, 2, 10 and 1000 rows a
group, before the table is wired in. That sets the threshold, and says whether the second case is
ever slower than Spark; if it is, such an aggregate over keys of a type that allows many groups
declines until row 823 lowers the price of rows.

### 2.7 Strings

A string column of the Arrow cache is offsets and bytes (`VarCharVector`). Two uses, one load:

- **A key of up to 8, then up to 16 bytes** is read into one or two longs with its length, and is
  from then on a fixed-width key of 2.6. That covers q1's flags and T1's cab type. A `CHAR(n)`
  value is padded to `n`, so TPC-DS keys are often longer.
- **A longer key** is hashed over its bytes and compared by length and bytes on a match (row 821).
- **A filter** `x = 'lit'`, `<=>` or `IN` compares the length first and then the same words.
- **`min` and `max` of a string are another plan.** Their buffer has no fixed width, so Spark plans
  a sort and a sort aggregate, and Varka's rule would have to replace both. The owner put them last;
  question 1 asks whether they stay, now that this is known.

Only the default collation, where equality is equality of bytes. Any other declines.

## 3. Tasks

Sizes are the house's small, medium and large. A large row names its parts, each one pull request
under 1000 counted lines. New rows start at 813 and open **Filed**; each gets
its plan file in the pull request that opens it. A plan is self-contained, so that a builder needs
no other context.

The table is one file a row under `rows/`, named by the row's number;
`dev/varka_plan_rows.py table m10` prints it and `row <n>` prints one row.

<!-- varka-task-table -->

### 3.1 Goals to rows

| goal | rows |
| :--- | :--- |
| G1 the six queries | 813, 815 to 820 |
| G2 speed | 813, 815 to 820, 825 |
| G3 the functions | 814, 816, 817, 822, and 351, 364 and 366 for their arguments |
| G4 the keys | 818 to 821 |
| G5 Spark's answer | 824, and a test in every row |
| G6 no shape slower | 819, 823, 824 |
| G7 the post | 825 |

## 4. Order, and who builds

| wave | rows | builder |
| :--- | :--- | :--- |
| W0, what there is | 813 the baseline, 814 the census | cheaper model; the lead reads the results |
| W1, the operator | 815 | strong model (question 4) |
| W2, ungrouped | 816, then 817. **q6 whole** | 816 cheaper, but the overflow rule strong; 817 strong for its parts A and B |
| W3, grouped | 818, after 817. **T2 whole**; then 819. **T3 and T4 whole**, with milestone 9's `year` | strong model |
| W4, strings | 820. **T1 and q1 whole**; then 821 | strong model |
| W5, breadth | 822, 823, and 351, 364, 366 | cheaper; 823 strong if it changes the row format |
| W6, the close | 825 | strong model |

Row 824 runs through every wave from W1: each row brings its cases, and its fuzzer part starts as
soon as row 816 merges.

**The critical path** is 813, 815, 816, 817, 818, 819, 820, 825. Rows 351, 364 and 366 are beside
it and wait for no row here; their built parts are on local branches (`m9/PLAN.md` 3.2) and can land
whenever the merge queue has room.

**What it needs from milestone 9:** `year` over a `TIMESTAMP` (T3 and T4: row 668, behind 656, 657,
659 and 682), the split of the IR's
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
- **None of the data is in the tree**, TPC-H's or the taxi's. Row 813 waits for question 2.
- **Milestone 9 closes late.** Then T3 and T4 wait, and the other four queries do not.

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

## 7. Open questions for the owner

Each lists its options with the recommended one first.

1. **`min` and `max` of a string.** They were agreed as last. The code shows they are another plan:
   a sort and a sort aggregate to replace, and not one more function of the operator (2.7), and no
   target has one. (a) Out of the milestone. (b) Last, if time allows. *Recommended: (a).*
2. **The data of the six queries.** (a) Our own generators with a fixed seed: `lineitem` by the
   rules of TPC-H's specification, and trips whose distributions follow the published ones. A
   runner can make both and nothing is downloaded. (b) `dbgen` for `lineitem` and the published
   trip files. `dbgen` is a third-party tool, so its source and licence come to the owner for
   approval first. *Recommended: (a)*, and the post then says "derived from TPC-H" and claims no
   TPC result.
3. **The two side tracks** offered beside the theme: the two-kernel proof spike (`m10/SCOPE.md`
   item 90) and the measurement of what an e-graph would find in the corpus (item 85, step 1).
   (a) Neither in this milestone. (b) Both, as small rows for idle slots. *Recommended: (a).* The
   proofs of section 6 are this milestone's, and neither track helps a target.
4. **When does it start, and who builds row 815?** (a) Rows 813 and 814 as soon as milestone 9 has a
   free slot, the rest after its close; and row 815 named for Opus, since the owner's rule allows it
   for named rows only and every later row stands on this one. (b) Everything after the close, and
   row 815 by a cheaper model from a plan the strong model writes. *Recommended: (a).* Rows 813 and
   814 change no compiler code, and their numbers may change this plan. The other rows that section
   4 marks strong are asked for one by one, as their plans are written.
