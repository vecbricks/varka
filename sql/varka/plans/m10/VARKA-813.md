# VARKA-813: The baseline of the six target queries

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Nothing was
compiled or timed for this plan. `J` is `sql/core/src/test/java/org/apache/spark/sql/execution`
and `S` is `sql/core/src/test/scala/org/apache/spark/sql/execution`.

## 1. Where this came from

Milestone 10 asks whether a whole aggregation query can run in Varka (`m10/PLAN.md` 1). Its goal
G2 is a speed target for TPC-H q6 and q1, which the owner sets from this row's results before row
815 starts. No committed file times any of the six queries. The nearest is
`VarkaCountBenchmark-jdk25-runner-epyc7763-fused-count-results.txt`: a filter and a count over 20
million cached rows took 606 ms in Spark, 736 ms with only the filter fused and 60 ms with the
count fused too. So the row measures Spark, splits its time by step, and checks the table of
`m10/PLAN.md` 2.1, which was read from the code and not run.

**This plan predicts no result and sets no target.** It says how the numbers are made and read.

## 2. The admission check, done

**What the tree has.**

- q1's and q6's text: `sql/core/src/test/resources/tpch/q1.sql` and `q6.sql`. The benchmark reads
  these two files, so the text cannot drift.
- `S/benchmark/VarkaArrowSessions.scala`: `createSession` (one thread, adaptive execution off, the
  Arrow cache serializer) and `cache`, which fails if the cache is not Arrow's.
- `J/benchmark/VarkaSqlBenchmarkBase.java`: `section`, `runCases`, `withConf` (:221),
  `holdsVarkaNode` (:208) and `fusion(plan)` (:356), which says how much of a plan is Varka's.
- `J/benchmark/VarkaQueryCostBenchmark.java:142`: the check that a cached table is whole in memory.
- Nothing makes `lineitem`: `TPCHBase.scala` has a schema with `DECIMAL(10, 0)` measures and no
  data. Nothing in the tree has the taxi queries.

**Where `lineitem`'s rules come from.** The TPC-H specification 3.0.1, clause 4.2.3
(`https://www.tpc.org/tpc_documents_current_versions/pdf/tpc-h_v3.0.1.pdf`), read on 27 December
2026. The rules are in 3.2.

**Where the trips' distributions come from.** The search, on 27 December 2026:

The one page with shares is the 2014 Taxicab Fact Book of New York's Taxi and Limousine Commission
(`https://www.nyc.gov/assets/tlc/downloads/pdf/2014_tlc_factbook.pdf`), "the book" below.

- **`trip_distance`: found.** The book, page 3, has a histogram of yellow taxi trips in bins of half
  a mile.
- **`total_amount`: the average only.** The book gives the average yellow taxi fare of 2013, 1,340
  cents.
- **year: found, flat.** The book's page 3 draws the trips a day from December 2008 to November
  2013. They swing by season and show no trend over the years.
- **`passenger_count`: not found, so it is read from a trip file (below).** The ClickHouse page of
  the queries, its tutorial, Todd Schneider's study of the data and the book give no share a count.
- **`cab_type`: not found, so it is read from the trip files too.** The same pages give no share of
  yellow and green cabs.

The histogram prints no numbers on its bars. The shares in 3.3 were read from the drawing itself:
the file holds each bar as a rectangle, and the bars' heights were measured in it. Their sum, on the
chart's own percent axis, is 100 to within a tenth. The page states three facts, and the bars give
nearly them: 20% of trips under one mile (the bars, 21%), 99% under 12 miles (99%), and an average
of 2.6 miles (2.7, taking the middle of each bin). So the shares are the published ones up to the
reading of a chart, and are for yellow cabs alone.

**The two columns with no published share.** The lead's default, set after advice on 27 December
2026 and not the owner's own words: the shares are read once from one published month of 2013, and
the files and the method are recorded. 3.3 has the steps. The same default lets the bars of the
book's chart stand as the distance shares, noted everywhere as "read from a chart". No share of
these two columns can change which code runs: they set how many rows fall in each of a handful of
groups.

**What still needs a run**, and is part A's first step: that both tables fit whole in the memory of
a runner. By type the seven columns of `lineitem` take about 80 bytes a row (four decimals of 16
bytes, a date, two strings of an offset and a byte), so about 480 MB, and a trip about 40 bytes, so
about 800 MB. Two sessions hold a copy each. The benchmark runs with 6 GB of heap
(`.github/workflows/benchmark.yml:395`). *Rule:* the check of 3.5 fails the run. If it fails, cache
one session's table at a time; if it still fails, halve the trips and record it here.

## 3. The design

### 3.1 The queries

One Java class holds the six texts, `J/VarkaTargetQueries.java`, a record
`Target(String name, String table, String sql, List<String> ladder)`. q6 and q1 are read from the
resource files. The four others are, with `trips` as the table:

- T1: `SELECT cab_type, count(*) FROM trips GROUP BY cab_type`
- T2: `SELECT passenger_count, avg(total_amount) FROM trips GROUP BY passenger_count`
- T3: `SELECT passenger_count, year(pickup_datetime), count(*) FROM trips GROUP BY 1, 2`
- T4: `SELECT passenger_count, year(pickup_datetime), round(trip_distance), count(*) FROM trips
  GROUP BY 1, 2, 3 ORDER BY 2, 4 DESC`

The session time zone is pinned to `America/New_York`, the zone of the data, on both sessions. A
fixed-offset zone would make `year` cheaper than users of this data set see.

### 3.2 `lineitem`, scale factor 1

`J/VarkaTargetData.java`, `static void lineitem(SparkSession session, long orders)`, makes a view
with Spark SQL over `range`, as `VarkaCountBenchmark.cacheUnit` does. No random generator is used:
each random value is a hash of the row's key, so any partitioning gives the same rows.

`rnd(tag, a, b)` is `a + pmod(xxhash64(SEED, o, line, tag), b - a + 1)`, with `SEED = 813`, `o` the
order's number and `line` the line's (0 for a value of the order). The seven columns:

| step | rule | clause 4.2.3 |
| :--- | :--- | :--- |
| orders | `range(1, orders + 1)`, 1,500,000 at scale factor 1 | ten a customer, 150,000 customers |
| lines an order | `explode(sequence(1, rnd('n', 1, 7)))` | "within [1 .. 7]" |
| order date `od` | 1992-01-01 plus `rnd('od', 0, 2405)` | STARTDATE to ENDDATE - 151 |
| part `p` | `rnd('p', 1, 200000)` | `[1 .. (SF * 200,000)]` |
| retail cents | `90000 + (p div 10) % 20001 + 100 * (p % 1000)` | `P_RETAILPRICE` |
| `l_quantity` | `rnd('q', 1, 50)` | `[1 .. 50]` |
| `l_extendedprice` | quantity times retail | the same |
| `l_discount` | `rnd('d', 0, 10)` hundredths | `[0.00 .. 0.10]` |
| `l_tax` | `rnd('t', 0, 8)` hundredths | `[0.00 .. 0.08]` |
| `l_shipdate` | `od` plus `rnd('s', 1, 121)` | the same |
| receipt date, not stored | ship date plus `rnd('r', 1, 30)` | the same |
| `l_returnflag` | receipt after 1995-06-17: `N`; else `R` or `A` by `rnd('f', 0, 1)` | the same |
| `l_linestatus` | shipped after 1995-06-17: `O`; else `F` | the same |

2405 is the days from 1992-01-01 to 1998-12-31 less 151. The builder checks it with `datediff`.
The four measures are `DECIMAL(15, 2)`, made from cents exactly:
`CAST(CAST(cents AS DECIMAL(17, 0)) / 100 AS DECIMAL(15, 2))`. The flags are `STRING`. The columns
are the seven that q1 and q6 read, in the specification's order, and no other.

This is "derived from TPC-H". It is not `dbgen`'s data, since the random stream differs, so no
answer set of the specification applies and no TPC result is claimed (owner's decision 7).

### 3.3 Trips

`static void trips(SparkSession session, long rows)`, 20,000,000 rows for the benchmark.
`pick(tag, shares)` is a `CASE` over `pmod(xxhash64(SEED, id, tag), 10000)` against the running sums
of a table of shares, each table a Java `int[]` that must sum to 10,000 (the class checks it).

- `trip_distance DOUBLE`: a bin by the table below, then uniform in the bin to the hundredth of a
  mile. The last bin is 20 miles and more, taken as 20 to 25.
- `total_amount DOUBLE`, in cents before the division by 100: `250 + round(410 * miles * f)`, `f`
  uniform in 0.80 to 1.20 by hundredths. The slope is ours. It is set so that the mean is the
  published average fare.
- `pickup_datetime TIMESTAMP`: uniform by the second from 2009-01-01 up to 2014-01-01, New York
  time. That gives T3 five years, the whole years of the page's chart.
- `passenger_count INT` and `cab_type STRING`: by the two tables that the next steps make.

**`PASSENGER_SHARES` and `CAB_SHARES`: read once, before the trips are generated.**

1. The source is the Commission's trip record page,
   `https://www.nyc.gov/site/tlc/about/tlc-trip-record-data.page`, October 2013: the yellow file and
   the green file of that one month. A file holds one kind of cab, so `cab_type` needs both. (The
   page did not answer when this plan was written, so its links are not quoted here.)
2. Download the two into a new folder outside the repository. Record each link, the date, the size
   and the `sha256sum`.
3. Count with the built tree's `bin/spark-sql`, over both files together:
   `SELECT passenger_count, count(*) FROM .. GROUP BY 1`, and the rows of each file.
4. `PASSENGER_SHARES`: the counts for 0 to 6 passengers, as published, 0 included. Null and any
   other value are left out, and how many is recorded. `CAB_SHARES`: the rows of the yellow file and
   of the green one. Each is scaled to 10,000 by largest remainder.
5. Write the links, sizes, sums, the queries, the raw counts and the two tables into
   `sql/varka/plans/m10/results/VARKA-813-trip-shares.txt`, and the tables into this section and
   `VarkaTargetData`. Delete the files. No trip record is committed, and no benchmark downloads one.

**If either file cannot be had, stop and ask the lead.** No share is invented in its place. The two
tables are one month's, used for all five years, and the class's comment says so.

`DISTANCE_SHARES`, of 10,000, one a half mile from 0, read from the book's chart:

```
368, 1780, 1950, 1465, 1059, 729, 536, 384, 292, 220, 179, 139, 114, 89,
74, 62, 61, 62, 64, 59, 55, 48, 41, 31, 25, 17, 14, 11, 10, 8,
8, 7, 6, 4, 3, 3, 3, 3, 3, 2, 12
```

No column has a null, as the queries' sources have none that a page states. The rows of later
benchmarks that need nulls make their own.

### 3.4 The arms, and how Spark's time is split

Spark compiles a whole query into one loop, so its steps cannot be timed one by one inside it. The
benchmark times a **ladder** instead: queries that each add one step to the one before. The
difference of two neighbours is the step. It is an estimate, and the results file says so in a note.

| rung | what is timed | the difference is |
| :--- | :--- | :--- |
| R0 | `SELECT count(*) FROM t` | nothing: the fixed cost and the batches |
| R1 | R0 and, for each column the query reads, a comparison that holds | reading the cache |
| R2 | R1 and the query's own filter | the filter |
| R3 | R2 and a comparison that holds for each computed argument and key | the arguments |
| R4 | the query's aggregates with no `GROUP BY` | the updates of the buffers |
| R5 | the whole query | the grouping, and the sort of q1 and T4 |

For q6 R4 is the query, and R5 is left out. For T1 to T4 R2 equals R1 and is left out. Each
comparison is one Spark cannot fold: `l_quantity > 0`, `l_extendedprice * l_discount >= 0`,
`cab_type > ''`, `year(pickup_datetime) > 0`. A comparison a column is a cost the real query does
not pay, so "reading the cache" is read as an upper bound. The texts are in `VarkaTargetQueries`.

**Arms:** each rung on the Spark session and on the Varka session of master, with nothing set.
Which rungs hold a Varka node is printed by `fusion(plan)` as a note and is not required: this row
records what master does.

**The bare `DOUBLE` column.** Three sections over `trips`: `sum(total_amount)`, `avg(total_amount)`
and `stddev(total_amount)`, with no filter and no key, both arms.

### 3.5 The benchmark

`J/benchmark/VarkaTargetQueriesBenchmark.java extends VarkaSqlBenchmarkBase`, `local[1]`, sinks by
`queryExecution().toRdd().count()` as `VarkaCountBenchmark.run` does. In order: make and cache
`lineitem` on both sessions, check it, run q6 and q1, uncache; then the same with `trips`. The check
is the one of `VarkaQueryCostBenchmark.java:142`: disk size 0 and every partition cached. It also
writes, as notes, each table's row count, its bytes in memory and the time to load the cache, which
the milestone's published numbers must show (decision 6). Before a query is timed, its answers in
the two sessions are compared: ordered queries as lists, the others as sorted lists. T2's average
compares equal because each session has one task and one partition: the views end in `coalesce(1)`.

### 3.6 The check of 2.1's table

`S/VarkaTargetQueriesSuite.scala`, with `VarkaSharedSessions` for its two sessions (and that trait's
`varka-session-lint: allow` comment, as `VarkaFusedCountSuite.scala` has), prints for each
expression of 2.1's table two answers:

- *Does it compile?* Ask `VarkaExpressionCompiler.declines(..)` (`VarkaExpressionCompiler.java:195`)
  over the resolved argument or key, and print the decline's reason.
- *Does it reach a Varka node in its query?* Plan the query and look for the expression in the
  node's own expression list.

The suite compares its text with the committed `sql/varka/plans/m10/results/VARKA-813-queries.txt`
and rewrites it under `VARKA_TARGETS_REGEN=true`, as `VarkaCastMatrixSuite.java:322` does for its
file. Where the file differs from 2.1's table, the table gets a dated note; the table is not edited.

### 3.7 What is deliberately unchanged

No kernel, node, rule or option. `TPCHBase.scala` keeps its schema: other suites read it. No op
count changes, so none is registered.

## 4. Files

| file | what |
|---|---|
| `J/VarkaTargetData.java` | new: the two generators and the share tables |
| `J/VarkaTargetQueries.java` | new: the six texts and their ladders |
| `S/VarkaTargetDataSuite.scala`, `S/VarkaTargetQueriesSuite.scala` | new: section 5 |
| `J/benchmark/VarkaTargetQueriesBenchmark.java` | new |
| `sql/varka/plans/m10/results/VARKA-813-queries.txt` | new: what compiles and what fuses |
| `sql/varka/plans/m10/results/VARKA-813-trip-shares.txt` | new: 3.3's counts and their source |
| `sql/core/benchmarks/VarkaTargetQueriesBenchmark-jdk25-runner-*` | results |
| `sql/varka/plans/m10/PLAN.md` | a dated note under 2.1's table, if it is wrong |
| `sql/varka/ci/suite-times.tsv` and the lists the pre-commit names | the two suites' times |

## 5. Tests, and what each is for

`VarkaTargetDataSuite`, over 20,000 orders and 200,000 trips:

- **`the rules of clause 4.2.3 hold`**: every bound of 3.2 by `min` and `max`; the flags against the
  dates; at most four `(l_returnflag, l_linestatus)` pairs. Fails on a wrong rule.
- **`lines are 1 to 7 an order, 4 on average`**: within 2% of 4. Fails if the hash of the count is
  shared with another column.
- **`the same rows whatever the partitions`**: a checksum over 1 and over 7 partitions is equal.
  Fails if a value depends on the row's place.
- **`the trips follow the tables`**: each bin's rows within 10% or 30 rows of its share; the mean
  distance within 2% of the table's; the mean amount within 2% of 1340 cents.
- **`each table of shares sums to 10,000`**.

`VarkaTargetQueriesSuite`:

- **`the committed table is what the tree does`**: 3.6. Fails when a later row makes one of these
  expressions fuse, which is the wanted signal: the row regenerates the file.
- **`every rung keeps its rows`**: over the small tables, R1's and R3's counts equal their parents'.
  Fails if a comparison meant to hold drops rows, which would make a rung too cheap.
- **`both sessions answer alike`**: the six queries over the small tables, ANSI on and off.

## 6. The measurement

`gh workflow run benchmark.yml -f pr=<n> -f class=VarkaTargetQueriesBenchmark -f jdk=25
-f expected-cpu="AMD EPYC 7763"`, and again with `-f extra-java-options=-XX:MaxVectorSize=16` for
the 128-bit file. The run lands through `dev/varka_bench_sections.py`
(`sql/varka/.agents/measurements.md`).

### 6.1 Predictions, registered before the run

None on the size of a time: the row exists because nobody knows them. Three on the shape, each with
the reading if it is wrong:

1. The rungs do not fall: R1 is no faster than R0, and so on. A fall over the run's own spread means
   that a rung compiled to another shape; print its plan and fix the ladder before any split is
   read from it.
2. In the Varka session R2 of q6 fuses whole, and R4 does not. If R4 is reported whole, `fusion`
   does not see the aggregate and is wrong for this milestone.
3. `sum` and `avg` over the bare column cost Varka's session what they cost Spark's, within the
   spread, since no Varka node is in either plan.

**What the owner gets.** One table in section 9: for each query the time of Spark, and of each step
by difference, in ms and in ns a row; then what a query would take if the filter and the arguments
cost what Varka's R2 and R3 cost and the rest stayed Spark's. That last column is the bound that
fusing no aggregate would reach. The target is the owner's to set from it.

## 7. Risks

1. *A rung is not the step it names.* It is said in the note, and prediction 1 catches a wrong one.
2. *The runner's CPU is another model.* The dispatch's `expected-cpu` check and the retry handle it.
3. *The invented part of the trips is quoted as published.* The class's comment and the results
   file's notes name the source of each column, with "ours" where it is ours.
4. *The run is too long.* About 60 cases. If it passes three hours, split the class by table.

## 8. Sequencing

Two pull requests and a results one, in order.

### 8.1 Part A: the data and the queries

**Title:** `[VARKA-813] Generate the data of the six target queries`
**Branch:** `varka-813a-target-data` from `master`
**Size:** about 650 counted lines: 220 of generators, 130 of queries, 300 of tests.
**Waits for:** milestone 10 to open.

1. Premises: `git grep -n "createSession" S/benchmark/VarkaArrowSessions.scala` finds one method;
   `ls sql/core/src/test/resources/tpch/q6.sql`. If either is gone, find what replaced it first.
2. The two tables of shares, by the steps of 3.3. If a file cannot be had, stop and ask the lead.
3. Write `VarkaTargetData` with 3.2 and 3.3, then its suite.
4. Write `VarkaTargetQueries` and its suite; generate `VARKA-813-queries.txt` and compare it with
   2.1's table line by line. Add the dated note if they differ.
5. `build/sbt 'sql/testOnly *VarkaTargetDataSuite *VarkaTargetQueriesSuite'`.

### 8.2 Part B: the benchmark

**Title:** `[VARKA-813] Time the six target queries and their steps`
**Branch:** `varka-813b-target-benchmark` from `master` after 813a merged
**Size:** about 350 counted lines.

1. Write the benchmark of 3.5. Run it once on a laptop with 1% of the rows only to see that it ends;
   these numbers are not kept.
2. Dispatch both widths. Commit the files, then section 9 with the table of 6.1, in the same or a
   following results pull request.
3. Tell the lead that the split is ready: row 815 waits for the owner's target.

## 9. Outcome

Not started.
