# Varka

**Varka makes [Apache Spark](https://spark.apache.org/) SQL expressions run many rows at a time.**
It is a research fork of Spark. It turns the expressions of a query into one loop of vector (SIMD)
instructions, generated while the query runs, inside the JVM. There is no native library.

* **Much faster on real expressions.** About 10 times faster than Spark 4.3.0 on chains of date
  functions, and 28 times on chains of `TIME` functions.
* **The same answers.** Rows, nulls and errors are the ones Spark gives.
* **Safe to switch on.** One setting turns Varka on, and another caches tables in the Arrow format it
  reads. Whatever Varka cannot compute, Spark computes.

[Results](#results) | [Quick start](#quick-start) | [What it covers](#what-it-covers) |
[How it works](#how-it-works) | [How it is checked](#how-varka-is-checked) | [Roadmap](#roadmap) |
[Posts](#posts)

## Results

Nanoseconds for each row, on one core, over tables cached in memory. Lower is better.

**Against Apache Spark 4.3.0**, on an AMD EPYC 9V45 with 512-bit vectors and JDK 25
(December 2026). `d` is a date column, `t` a `TIME`, `i` an integer, `x` and `u` doubles, and names with
`ym` or `dt` are intervals:

| What runs | Spark 4.3.0 | Varka | Faster |
| :--- | ---: | ---: | ---: |
| `datediff(add_months(last_day(date_add(d, i)), i) + ymy, last_day(d + ym))` | 109.6 | 7.6 | **14.5x** |
| `dayofweek(add_months(last_day(date_add(d, i)), i) + ymy)` | 82.2 | 7.2 | **11.3x** |
| `year(add_months(last_day(date_add(d, i)), i) + ymy)` | 69.9 | 7.4 | **9.4x** |
| `time_diff('HOUR', time_trunc('MINUTE', t + dt) + dt2, time_trunc('SECOND', time_trunc('MINUTE', t2) + dt2))` | 133.4 | 4.0 | **33.1x** |
| `minute(least(time_trunc('MINUTE', t + dt), time_trunc('SECOND', t2) + dt2))` | 101.9 | 4.2 | **24.3x** |
| `acos(u)` | 30.6 | 4.0 | **7.7x** |
| `sin(x)` | 23.5 | 6.0 | **3.9x** |
| `exp(x)` | 30.0 | 11.0 | **2.7x** |

Over all the cases of each kind, the middle one is **10.4x** faster for the 12 date chains, **28.0x**
for the 12 `TIME` chains, and **3.1x** for 16 math functions, which return Spark's result to the last
bit. On an older server with 256-bit vectors, an AMD EPYC 7763, the same three are 9.3x, 14.6x and
3.3x.

**Timestamps in the time zone of Los Angeles**, one year of values in no order. These compare Varka
with Spark's own row-by-row code in the same build, with Varka switched off. The functions were
measured on different 512-bit machines, so compare the numbers within a row, not between rows. `ts` and
`ts2` are timestamps, `ntz` is a timestamp without a time zone, `d` a date, and `k` a number of days from
-12 to 12:

| What runs | Spark's code | Varka | Faster | Machine |
| :--- | ---: | ---: | ---: | :--- |
| `hour(ts)` | 62.1 | 5.6 | **11x** | Intel Xeon 6975P-C |
| `dayofweek(ts)` | 91.5 | 5.4 | **17x** | Intel Xeon 6975P-C |
| `CAST(ts AS DATE)` | 70.5 | 5.5 | **13x** | AMD EPYC 9V45 |
| `CAST(ts AS DATE)`, ten years in no order | 74.6 | 6.9 | **11x** | Intel Xeon 6975P-C |
| `date_trunc('DAY', ts)` | 55.9 | 5.6 | **10x** | AMD EPYC 9V45 |
| `datediff(ts, ts2)` | 108.8 | 5.1 | **21x** | AMD EPYC 9V45 |
| `CAST(ntz AS TIMESTAMP)` | 112.5 | 5.8 | **19x** | AMD EPYC 9V74 |
| `CAST(d AS TIMESTAMP)` | 125.9 | 5.6 | **22x** | AMD EPYC 9V74 |
| `timestampadd(DAY, k, ts)` | 320.0 | 10.6 | **30x** | Intel Xeon 8370C |

Each number is one run on a machine hosted by GitHub, and comes from a committed file: the chains and
the math from [`sql/varka/bench/benchmarks/`](sql/varka/bench/benchmarks), the timestamps from the
`VarkaTimestamp*BaselineBenchmark` files in [`sql/core/benchmarks/`](sql/core/benchmarks), and the ten
years from `VARKA-686-table-casts-6975p-c-results.txt` in `sql/varka/plans/m9/results/`. More tables,
the chains Varka loses and how to run them yourself are in
[`sql/varka/BENCHMARKS.md`](sql/varka/BENCHMARKS.md).

### When to expect less

* **Small tables.** Spark needs a few milliseconds to plan and start any query. On 1,000 rows Varka
  makes almost no difference; on 2 million rows the same query was 7.9 times faster, and on
  20 million 25.7 times.
* **Data that is not cached in Arrow's format.** Varka reads Arrow data. Reading Parquet files
  directly is the theme of milestone 12.
* **Very cheap work whose rows go back to Spark.** Handing rows over takes time of its own. A light
  filter under an operator that Spark runs can end up slower than in Spark alone.
* **Going from local time to UTC over many years.** Casts to `TIMESTAMP` over ten years in no order, and
  adding up to 1,000 days to a timestamp, gained only 1.1 to 1.2 times when last measured.
* **Shorter vectors.** The widest gains need AVX-512. On Intel and AMD machines limited to 128-bit
  vectors, some timestamp functions stay in Spark's code, and some other expressions over 64-bit
  values are slower than in Spark. [`never-slower.tsv`](sql/varka/ci/never-slower.tsv) lists the
  ones we know; making them faster is part of milestone 10.

## Quick start

You need JDK 25. Build Spark, then start it with Varka and its Arrow cache switched on. The engine's jar
is not part of the built Spark yet, so it goes on the class path by hand:

```bash
./build/mvn -DskipTests clean package
./bin/spark-shell \
  --driver-class-path "$(ls $PWD/sql/varka/engine/target/varka-engine-*.jar | grep -v tests | head -1)" \
  --conf spark.sql.codegen.varka.enabled=true \
  --conf spark.sql.cache.serializer=org.apache.spark.sql.execution.columnar.ArrowCachedBatchSerializer
```

```scala
spark.sql("select date_add(date'2020-01-01', cast(id as int) % 1000) as d from range(2000000)")
  .createOrReplaceTempView("t")
spark.catalog.cacheTable("t")
val q = spark.sql("select datediff(date_add(d, 1), d) from t")
q.collect()          // the first run: Spark computes it while Varka's loop is compiled
Thread.sleep(5000)
q.collect()          // now Varka computes it
println(q.queryExecution.executedPlan.treeString)   // look for a Varka*Exec node
```

The plan shows a Varka node even when Spark did the work, so look at the node's metrics in the Spark UI:
`numVarkaBatches` counts the batches Varka computed and must be above zero. `numWarmupBatches` counts
those that Spark computed while the new loop was being compiled. If Varka computed none, the log says
why; a `ClassNotFoundException` there means that the engine's jar is missing.

## What it covers

Projections and filters over these types. Each count is the functions and operators that Varka
computes, out of those that could run in vector code for that type:

| Type | Covered | Type | Covered |
| :--- | ---: | :--- | ---: |
| `DATE` | 57 of 66 | `TINYINT` | 70 of 81 |
| `TIME` | 48 of 52 | `SMALLINT` | 70 of 81 |
| `TIMESTAMP` | 74 of 76 | `INT` | 95 of 100 |
| `TIMESTAMP_NTZ` | 63 of 63 | `BIGINT` | 74 of 91 |
| `TIMESTAMP` with nanoseconds | 62 of 65 | `FLOAT` | 51 of 65 |
| `TIMESTAMP_NTZ` with nanoseconds | 63 of 66 | `DOUBLE` | 87 of 101 |
| year-month interval | 53 of 54 | `DECIMAL` | 36 of 72 |
| day-time interval | 51 of 56 | `BOOLEAN` | 32 of 40 |

Spark itself keeps two of these types switched off: `TIME` needs `spark.sql.timeType.enabled=true`, and
the timestamps with nanoseconds, a preview in Spark, need `spark.sql.timestampNanosTypes.enabled=true`.

Together that is **986 of 1,129** pairs of a function and a type. Strings, arrays, maps and structs
are not covered, and of the aggregates only a plain `COUNT(*)` over a filter is. To look up one
function, see the [support table](docs/sql-varka.md#expression-coverage), which is generated from the
compiler. The counts come from the census in `sql/varka/plans/m9/census.tsv`, and
`dev/varka_census.py --summary` prints them.

## How it works

1. **One loop for the whole projection.** Varka compiles all the outputs of a projection into a single
   class. Each input column is read once, and a part that several outputs share is computed once.
2. **Many rows per instruction.** The loop uses the JDK's Vector API. A 512-bit register holds 16 dates
   or 8 timestamps.
3. **No copies and no objects.** It reads and writes Arrow's memory directly.
4. **No branches on data.** `CASE WHEN` computes with masks, so a condition that is hard to predict
   costs the same as an easy one.
5. **Spark is always there.** If Varka does not know an expression, or a value leaves the safe range,
   Spark's own code computes that batch. An error inside Varka never fails a query.

To go deeper:

| Document | What it is for |
| :--- | :--- |
| [`docs/sql-varka.md`](docs/sql-varka.md) | The user guide: settings, coverage, limits and a glossary |
| [`sql/varka/WALKTHROUGH.md`](sql/varka/WALKTHROUGH.md) | One expression, from SQL to machine instructions |
| [`sql/varka/VISION.md`](sql/varka/VISION.md) | The architecture, and earlier attempts by others |
| [`sql/varka/MAP.md`](sql/varka/MAP.md) | Where things are in the code |
| [`sql/varka/ADDING_AN_EXPRESSION.md`](sql/varka/ADDING_AN_EXPRESSION.md) | How to add a function |

### Reading the source

These nine steps are one query's journey, in the order the code runs it:

| Step | Where | What it does |
| ---: | :--- | :--- |
| 1 | [`VarkaColumnarRule`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaColumnarRule.scala) | Finds the projections and filters Varka can run, and puts its nodes into the plan. Start here. |
| 2 | [`VarkaExpressionCompiler`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaExpressionCompiler.java) | Translates Spark's expressions into Varka's own tree, or declines them |
| 3 | [`VarkaVectorIR`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaVectorIR.java) | That tree. It holds no literal values, so queries that differ only in a literal share one class. |
| 4 | [`VarkaLoopEmitter`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaLoopEmitter.java) | Writes the loop as bytecode. The hardest file; read it slowly. |
| 5 | [`VarkaFusedKernel`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaFusedKernel.java) | The interface of every generated class |
| 6 | [`VarkaShapeCacheImpl`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaShapeCacheImpl.java) | Keeps generated classes, so that the next task can use them again |
| 7 | [`VarkaMorsel`](sql/varka/engine/src/main/java/org/apache/spark/sql/varka/memory/VarkaMorsel.java) | Gives the loop direct access to Arrow's memory |
| 8 | [`DateVectorOps`](sql/varka/engine/src/main/java/org/apache/spark/sql/varka/vector/DateVectorOps.java), [`ChronoVectorOps`](sql/varka/engine/src/main/java/org/apache/spark/sql/varka/vector/ChronoVectorOps.java) | Loops written by hand. They no longer run in queries, but they show what a generated loop does. |
| 9 | [`VarkaProjectExec`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaProjectExec.scala), [`VarkaFilterExec`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaFilterExec.scala), [`VarkaColumnarToRowExec`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaColumnarToRowExec.scala) | The plan nodes that run the loop on each batch, and hand rows back to Spark |

## How Varka is checked

"Right" means what Spark says: the same rows, the same nulls and the same errors. In tests, a fallback
to Spark that the test did not expect is a failure, so the safety net cannot hide a bug.

* **Proofs.** Two SMT solvers, Z3 and cvc5, check the arithmetic rewrites over their whole range
  ([`sql/varka/proofs/`](sql/varka/proofs/)).
* **Every input.** Where a type has few enough values, all of them are tried.
* **Random queries.** Every night generated queries run with Varka on and off, and the answers must
  match. A failure is made smaller and saved as a test ([`sql/varka/fuzz/spark/`](sql/varka/fuzz/spark/)).
* **Every small tree.** Nearly four million expression trees of up to five nodes, each against a
  reference.
* **Spark's own tests**, run with Varka on.
* **Planted mistakes.** Faults are put into the code on purpose to see whether a test notices
  ([notes](sql/varka/mutation/notes.tsv)).
* **The JIT compiler's stages.** The same loops run under several JVM configurations.

The post [How a SQL engine is tested](https://vecbricks.github.io/where-the-checking-stops/) says what
each method found, what it costs and where it stops.

## Roadmap

Work goes in milestones. **Milestone 9 is nearly finished:** what it set out to build is almost all in
`master`, and is now being measured and recorded. The later ones are planned, and each starts when the
one before it is finished:

| | Milestone | What you get |
| ---: | :--- | :--- |
| **9** | **Every timestamp, in every time zone** ([plan](sql/varka/plans/m9/PLAN.md)) | `TIMESTAMP` in the session's time zone, timestamps with nanoseconds, and the rest of the interval, `TIME` and `DATE` functions |
| 10 | Whole aggregation queries ([plan](sql/varka/plans/m10/PLAN.md)) | `GROUP BY` with counts, sums, averages, minimums and maximums, and strings as grouping keys and in filters |
| 11 | A compiler that compares its choices ([plan](sql/varka/plans/m11/PLAN.md)) | An e-graph holds all the equal forms of an expression, and measured costs choose the fastest for the machine |
| 12 | Parquet in and out, and a Spark to download ([plan](sql/varka/plans/m12/PLAN.md)) | Queries that stay in vector code from a Parquet file to the answer, and a ready build, so that nobody has to compile Spark |
| 13 | Varka that anyone can understand ([plan](sql/varka/plans/m13/PLAN.md)) | An interactive book with a playground, from the overview down to the machine instructions |
| 14 | Dates and numbers from text ([plan](sql/varka/plans/m14/PLAN.md)) | Casts from strings, related functions, and formatting dates as text |
| 15 | Ordinary loops where vectors do not help ([scope](sql/varka/plans/m15/SCOPE.md)) | Work that goes back to Spark today is done inside Varka's loop, one value at a time |
| 16 | Code for single rows ([scope](sql/varka/plans/m16/SCOPE.md)) | Varka writes the code that reads and writes Spark's rows, in place of the compiler Spark uses for it |

Finished, all in 2026:

| | Milestone | Closed |
| ---: | :--- | :--- |
| 8 | Every numeric and temporal type: seven new types, `DECIMAL` up to 38 digits among them | 23 December |
| 7 | Trust and maintainability: proofs, more tests, the compiler moved to Java | 18 October |
| 6 | The compiler's foundation: every generated method stays small enough for the JIT | 3 October |
| 5 | 64-bit values, and the `TIME` type | September |
| 4 | The date functions | September |
| 3 | Filters, `IN` lists and `coalesce` | September |
| 2 | One generated loop for a whole projection | August |
| 1 | The first version, for dates | 27 August |

[`CHANGELOG.md`](CHANGELOG.md) says what each one shipped. The plans under `sql/varka/plans/` are
engineering records: long, detailed, and with the wrong predictions left in. They are not the place to
learn what Varka is.

## Posts

Newest first:

* [The hour of a timestamp depends on where you ask](https://vecbricks.github.io/the-hour-depends-on-where-you-ask/):
  time zones in vector code
* [One engine, every number](https://vecbricks.github.io/one-engine-every-number/): what milestone 8
  covers, type by type
* [Faster Spark math with the same answers](https://vecbricks.github.io/faster-spark-math-same-answers/)
* [Eight lanes at once](https://vecbricks.github.io/eight-lanes-at-once/): when a vector math function
  wins
* [Your sin() depends on your JDK and your instruction set](https://vecbricks.github.io/your-sin-depends-on-your-jdk/)
* [How a SQL engine is tested](https://vecbricks.github.io/where-the-checking-stops/)
* [How Spark compiles a query](https://vecbricks.github.io/how-spark-compiles-a-query/)

All of them are at [vecbricks.github.io](https://vecbricks.github.io/).

## Contributing

[`CONTRIBUTING.md`](CONTRIBUTING.md) says how the work is done and how to find a task. Measurements
from machines the project does not have are welcome too, Arm and AMD machines without AVX-512 above
all: run `dev/varka_datapath.sh`, open an issue with the "Add my machine" template, and the machine
joins [`sql/varka/HARDWARE.md`](sql/varka/HARDWARE.md).

## About Apache Spark

This is a research fork of [Apache Spark](https://spark.apache.org/) and is not affiliated with or
endorsed by the Apache Software Foundation. Everything outside the Varka additions is upstream Spark;
see the [upstream repository](https://github.com/apache/spark) for Spark itself, its
[documentation](https://spark.apache.org/documentation.html) and
[contribution guide](https://spark.apache.org/contributing.html). Licensed under the
[Apache License 2.0](LICENSE), like Spark itself.
