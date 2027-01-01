# Varka's benchmarks, in detail

The short table of results is in the [`README.md`](../../README.md). This page holds the long form:
every comparison with stock Spark, the rows where Varka loses, what limits the gain, and how to run
the benchmarks yourself. [`HARDWARE.md`](HARDWARE.md) describes the machines. The timestamp results
of December 2026 are not here; the README has the main ones and names their files.

Two questions, and they have different answers. **How much faster is a query
that does real arithmetic?** About **10x**. **How much faster is a single date
call?** Up to **39x** - but most of that is Spark's per-row overhead rather than
vectorised arithmetic, and the honest way to read the two numbers is below the
tables.

Every figure here comes from a committed file under
[`sql/varka/bench/benchmarks/`](bench/benchmarks), each carrying its
own CPU, JDK, kernel, row count, cache residency and vector-datapath probe, so
a claim can be checked without rerunning anything. Both runs compare four
distributions on identical data: stock Spark 4.3.0 on JDK 17, stock 4.3.0 on
JDK 25, this fork with the engine **off**, and this fork with the engine **on**.
The engine-off column is the control that separates "Varka" from "a fork of
Spark that happens to be newer". The two chain tables below are measured against
4.3.0, the newest feature release, on GitHub runners at one commit
(`689e1f8ddcc`); the two surface tables are dated laptop files that still quote
stock **4.2.0**, on purpose, until they are re-measured against 4.3.0 on runners
(`sql/varka/plans/m10/SCOPE.md` item 148). The stock 4.2.0 chain files stay
committed as the record; the September Varka and engine-off chain files were
replaced in place by the December ones and are in git history (`git show
2af48c4cd1f:sql/varka/bench/benchmarks/<file>`), which is where the "September"
Varka figures below come from. The runners' kernel moved from 6.17 to 7.0 between
the two sets, which each file's provenance records.

## Chained expressions, on a verified 512-bit machine

`DateChain-*-results.txt`. Twelve expressions three and four operations deep,
mixing all three types Varka covers in one int32 lane - DATE, INT and the
year-month interval - over 200M Arrow-cached rows, one partition, table fully
resident. AMD EPYC 9V45, JDK 25, datapath probe **2.05** (a genuine 512-bit
unit, not a double-pumped one), worst per-row fixed cost 3.5% of wall time.

| Expression | ns/row | vs stock 4.3 (JDK 25) |
| :--- | ---: | ---: |
| `datediff(add_months(last_day(date_add(d, i)), i) + ymy, last_day(d + ym))` | 7.6 | **14.5x** |
| `weekofyear(add_months(last_day(d + ymm), i) + ymy)` | 10.2 | **13.0x** |
| `make_ym_interval(year(add_months(last_day(date_add(d, i)), i) + ymy), month(d + ymm) + i)` | 9.4 | **11.5x** |
| `dayofweek(add_months(last_day(date_add(d, i)), i) + ymy)` | 7.2 | **11.3x** |
| `quarter(next_day(add_months(last_day(date_add(d, i)), i) + ymy, 'MONDAY'))` | 7.8 | **11.3x** |
| `year(add_months(last_day(date_add(d, i)), i) + ymy)` | 7.4 | **9.4x** |
| all twelve | 7.0 - 11.7 | **9.4x - 14.5x**, median 10.4x |

Against the fork with the engine off the same twelve read 9.6x to 15.0x, so the
speedup is the engine and not the fork. Against stock 4.2.0 the committed
September files read 9.4x to 14.2x, median 10.2x: the 4.3.0 release moved the
stock arm by less than 5% on every entry (median -0.8%).

## The date surface: one entry per supported expression

`DateSurface-*-results.txt`. Every date expression the engine covers, written
the way a reader would write it, over 1B Arrow-cached rows on an AMD Ryzen AI 9
HX PRO 370 (JDK 25). This is the coverage document, and it commits the losses.
Its stock column is Spark **4.2.0**, on purpose: the file predates the switch to
4.3.0 and has not been re-measured.

| Case | vs stock 4.2 (JDK 25) |
| :--- | ---: |
| `dayofweek(d)`, projection | 36.5x |
| `weekofyear(d)`, projection | 27.3x |
| `date_add(d, 3)`, projection | 22.6x |
| `year(d)`, projection | 17.2x |
| `last_day(d)`, projection | 14.9x |
| `add_months(d, i)`, projection - the heaviest single call | 11.9x |
| `WHERE d BETWEEN ... AND ...`, columnar consumer | 7.2x |
| `WHERE d < d2`, columnar consumer | 7.1x |
| `WHERE year(d) = 2020`, columnar consumer | 6.6x |
| `WHERE d IN (3 literals)`, columnar consumer | 6.4x |
| `WHERE d < d2 AND month(d) = 6`, counted | 3.4x |
| `WHERE d IS NULL`, counted | 3.1x |
| `WHERE d < d2`, counted | **0.69x** |
| `WHERE d IS NOT NULL`, counted | **0.43x** |

45 projection rows span 11.4x to 53.8x with a median of 20.2x; 18 filter rows
span 0.43x to 13.7x. Measured on the milestone 7 build (`varka-m7`). The two
rows above 40x, `-ymm` and `abs(ymm)`, are not Varka getting faster: the stock
arm ran them at half its 5 October rate in this run (33 against 76 M rows/s).
Rerun alone the next morning it gave 82 and 83 M rows/s
(`DateSurface-spark-4.2.0-jdk25-ymm-recheck-results.txt`), against which the
two rows read 21.8x and 20.2x, and against this fork's engine-off arm they read
18.6x and 17.7x. Without them the projections span 11.4x to 36.5x.

**The two remaining losses are both counted rows**, and neither is the kernel.
(An earlier version of this section said all three were one bug; the
measurement below disproved it.)

The first cause is a *narrowing projection*. A predicate over two columns
forwards both, so a `SELECT d` above it genuinely narrows - and a projection of
bare forwarded columns fuses nothing, so the rule used to decline it and leave a
row-based operator on top, dragging the discarded column across the row
boundary. One-column predicates never hit this, because Spark's own column
pruning removes the redundant projection first. Absorbing that projection into
the filter node fixed the columnar-consumer row: **`WHERE d < d2` went from
0.59x to 1.14x**, a loss turned into a win, and on the milestone 7 build it reads
7.1x.

The second cause is the **read-back floor**: about 25 ns for every row that
crosses from the vector world into Spark's row world. It is why the two
*counted* rows are still below 1.0x while both columnar rows are fine. Removing
the operator boundary moved `WHERE d < d2` counted from 0.56x to 0.80x and could
not take it further (it reads 0.69x on the milestone 7 build), and it left
`WHERE d IS NOT NULL` counted at 0.43x
essentially untouched - that one is a single-column predicate, so it never had a
narrowing projection to remove. Heavy expressions clear the floor; a bare
`COUNT(*)` over a cheap predicate cannot, because there is almost nothing else
in the row for the vector loop to have saved.

One row is quoted against the engine-off column instead of stock:
`trunc(d, 'QUARTER')` reads 30.5x against stock 4.2.0 but **21.5x** against this
fork's own row engine, because the fork tracks Spark master and its `truncDate`
is faster than 4.2.0's. That difference is upstream Spark's, not Varka's. (This
paragraph quotes 4.2.0 on purpose: 4.3.0 carries the same `truncDate`, SPARK-56769,
so against 4.3.0 the two baselines should agree, and the surface's re-measurement
will say.)
It and the two interval rows above are the only rows of the 63 where the two
baselines disagree by more than 20%.

## Small tables gain less

The tables above read 200M rows and more. Every query first pays a fixed cost for
parsing, planning and starting its job, with Varka or without. On a table of a
thousand rows that is almost the whole query, so Varka makes little difference;
the gain grows with the table. `date_add(d, 3)` on one core of an AMD EPYC 7763,
JDK 25, Varka against this fork's own row engine:

| Rows | Row engine | Varka | Gain |
| ---: | ---: | ---: | ---: |
| 1,000 | 9.4 ms | 8.9 ms | 1.1x |
| 2 million | 73 ms | 9 ms | 7.9x |
| 20 million | 661 ms | 26 ms | 25.7x |

[`VarkaQueryCostBenchmark-jdk25-runner-epyc7763-results.txt`](../core/benchmarks/VarkaQueryCostBenchmark-jdk25-runner-epyc7763-results.txt)
has these and two more projections, and what each step of a query costs.

## The TIME chains, on the same verified 512-bit machine

`TimeChain-*-results.txt`. Twelve chained `TIME` expressions three to five
operations deep - truncations, differences, interval addition and the
hour/minute/second extracts - over 100M Arrow-cached rows, one partition, table
fully resident. AMD EPYC 9V45, JDK 25, datapath probe **2.01**.

| Expression | ns/row | vs stock 4.3 (JDK 25) |
| :--- | ---: | ---: |
| `time_diff('MILLISECOND', greatest(time_trunc('MINUTE', t + dt) + dt2, t2), least(...))` | 4.0 | **36.9x** |
| `greatest(time_trunc('MINUTE', t + dt), time_trunc('MINUTE', t2) + dt2) - least(...)` | 4.1 | **36.0x** |
| `time_diff('HOUR', time_trunc('MINUTE', t + dt) + dt2, time_trunc('SECOND', ...))` | 4.0 | **33.1x** |
| `least(time_trunc('MINUTE', t + dt) + dt2, time_trunc('SECOND', t2) + dt2, time_trunc('HOUR', t) + dt)` | 4.1 | **31.7x** |
| `hour(least(time_trunc('MINUTE', t + dt) + dt2, time_trunc('SECOND', t2) + dt2, ...))` | 4.3 | **30.5x** |
| `if(l > l2, time_diff('MINUTE', time_trunc('HOUR', t) + dt, t2), time_diff('SECOND', ...))` | 4.7 | **17.7x** |
| all twelve | 4.0 - 5.6 | **17.7x - 36.9x**, median 28.0x |

By executor time, which excludes the job's fixed cost, the same twelve read
19.1x to 40.4x with a median of **30.0x**. Against the fork with the engine off,
by executor time, they read 18.4x to 41.0x, median 28.6x. Against stock 4.2.0
the September files read 19.5x to 47.1x, median 32.1x: unlike the date
chains, the stock `TIME` arm is 6% to 36% faster on 4.3.0 (median 23%) at
the same row count, so the ratio fell although Varka's own rate did not (the
engine-off arm moved by -2.6% at the median). The 4.2.0 files were taken in
September on another runner kernel, so the release is not the only difference.

The `TIME` chains, on both machines, are taken above this project's 5% fixed-cost
ceiling, as is the count surface's counted row (`benchmark=count`, VARKA-650): its
fused count leaves the job constant at 22.5% of a 235 ms wall time at 1e8 rows, so its four
files were taken with the bound lifted to 30 and each prints its own share. A cloud runner's
constant is about 36 ms, Varka does about 0.4 s of work per
iteration here, and no row count both fits 15 GiB and keeps the constant under
5% - so the bound was lifted to 11% and each file prints the share of every row. The 4.3.0 set was accepted by the owner on 19 December 2026 although one
Varka row's share is 11.7% against the 11% bound (the median of the twelve rows
is 9.0%; `VARKA-552.md` 10 lists each). The constant inflates every arm alike, so it drags the ratio *down*: the
wall column above is the conservative one, which is why the executor figures are
reported beside it rather than instead of it.

## The TIME surface: one entry per supported TIME expression

`TimeSurface-*-results.txt`. Every `TIME` and day-time interval expression the
engine covers, over 500M Arrow-cached rows on an AMD Ryzen AI 9 HX PRO 370
(JDK 25), with `spark.sql.timeType.enabled=true` on every arm. As with the date
surface this is the coverage document, and it commits the losses; its stock column
is Spark **4.2.0**, on purpose, since the file has not been re-measured on 4.3.0.

| Case | vs stock 4.2 (JDK 25) |
| :--- | ---: |
| `time_trunc('MILLISECOND', t2)`, projection | 39.2x |
| `time_trunc('MINUTE', t)`, projection | 35.9x |
| `time_diff('microsecond', t2, t)`, projection | 32.7x |
| `t + dt`, projection | 20.4x |
| `hour(t)`, projection | 17.9x |
| `t - t2`, projection | 14.8x |
| `minute(t)`, projection | 14.2x |
| `WHERE time_trunc('MINUTE', t) = ...`, columnar consumer | 10.5x |
| `WHERE l2 IS NULL`, counted | 2.7x |
| `WHERE t < t2`, counted | **0.92x** |
| `WHERE greatest(l, l2) > ...`, counted | **0.58x** |
| `WHERE dt IS NOT NULL`, counted | **0.35x** |

15 projection rows span 13.2x to 39.2x with a median of 14.8x; 28 filter rows
span 0.35x to 10.5x, on the milestone 7 build. The losses are the same read-back
floor the date surface has, and the explanation below applies unchanged: a
`COUNT(*)` over a cheap predicate has almost nothing in the row for a vector
loop to save.

Two things this table is not. The extracts - `hour`, `minute`, `second` - are
measuring vanilla Spark's `LocalTime` allocation as much as Varka's lane, so
they are the rows least likely to generalise to a workload that is not already
building one object per row. And the whole table is a development-machine
measurement: the laptop's own datapath probe reads 1.14, so nothing here is a
claim about 512-bit hardware. The chains above are, and they are the reason that
list exists separately.

## Why 10x and 39x are both true

Stock Spark's cost per row is *overhead plus arithmetic*; Varka's is
*arithmetic divided by lanes*. So the ratio between them depends entirely on
how much arithmetic there is:

* On `dayofweek(d)` - one call, a few instructions - almost all of stock's 23 ns
  is per-row machinery, and removing it reads as 37x; the lightest `TIME` call,
  `time_trunc('MILLISECOND', t2)`, reads 39x the same way.
* On a four-deep chain, that machinery is amortised across real work, and what
  is left is the arithmetic speedup: **about 10x**.

Both numbers are real; they measure different things. **10x is what to expect on
your own workload**, and it is the figure to carry away. Anyone quoting 39x
should say that it is a single call on cached columnar data.

The surface also understates the engine in the other direction: about a third of
its entries move four bytes in and four out per row and are limited by memory
bandwidth, not by the vector unit - `date_add(d, 3)` runs at 0.5 ns/row, roughly
single-core DRAM speed. No width of datapath moves those, which is why the
chains exist as a separate list.

**Where each table can be measured, which is why they are on different machines.**
A benchmark row is only worth reading if the job's constant cost - scheduling a
task and collecting its result - is small against the work being timed, and this
project fails a run whose constant exceeds 5% of any Varka row's wall time. On
the development laptop that constant was about 15 ms when this was written and
28 ms on the night the milestone 7 files were taken, so a 0.5 ns/row entry needs
between 300M and 1.1B rows to clear it; at a billion the lightest Varka row of
each milestone 7 file sits just over the bound, at 5.1% and 5.6%, and the file
says so beside the row. On a cloud CI runner
it is about 36 ms, and the same entry would need **1.4 billion rows - some 33 GiB
of cached data on a 15 GiB machine**. So the surface, whose lightest third is
that fast, cannot be measured honestly on a CI runner at all, and stays a
development-machine table. The chains can, because they do enough arithmetic per
row to need only 200M.

## What the 512-bit datapath is worth

Less than the lane count suggests. Comparing the same date chains on a 256-bit
machine (an AMD EPYC 7763, Zen 3, `avx avx2` only) and the 512-bit one, at the
same row count and commit, Varka gains 1.80x - but the three scalar arms gain
1.58x, 1.60x and 1.59x on the same pair of machines, which is the machine
generation and not the vector width. Subtracting that leaves roughly **1.13x**
attributable to the wider datapath: these kernels are limited by the dependency
chains between their operations rather than by how many vector operations issue
per cycle. A same-machine confirmation at `MaxVectorSize` 32 against 64 is
future work. (Each figure is the geometric mean of the twelve entries' rate
ratios, from `DateChain-*-zen3-results.txt` and `DateChain-*-results.txt`.)

**On `TIME` the same comparison reads higher.** The same twelve `TIME` chains
ran on the 7763 at the same row count and commit. The three scalar arms gain
1.69x, 1.64x and 1.66x between the machines, the same generation effect as
above; Varka gains **3.01x**, so roughly **1.8x** is the width and the lowering
together. That is far below the 14.6x the September files read (a 256-bit file
taken at an earlier commit, `f87091eaa35`), which is not reproduced: the
September `-zen3` Varka file is 4.6 times slower than this one on the same
machine type. The cause of the earlier gap is not measured here, so the earlier
account of the division lowering as worth 4.7x on a machine without AVX-512 is
withdrawn from this page; the `TIME` surface's division rows under
`-XX:UseAVX=2` still run at 0.09 to 0.16 of their full-width rate on the same
laptop, which is a measurement of that surface and not of these chains.

## Reproducing it

The benchmark is a standalone jar that runs on **any** Spark 4.x distribution -
it depends on no part of this fork, so the same jar measures the fork and the
releases it is compared against. From a clean checkout with JDK 17 and JDK 25
installed:

```bash
# Quieter logs, as the CI run does it.
cp conf/log4j2.properties.template conf/log4j2.properties
sed -i 's/rootLogger.level = info/rootLogger.level = warn/g' conf/log4j2.properties

# The assembly, so this checkout's own bin/spark-submit runs it as a distribution.
./build/sbt -Pscala-2.13 -Phive -Phive-thriftserver package

# The benchmark driver, compiled against the *released* Spark at provided scope,
# and the engine jar. The engine jar is not optional - see the warning below.
./build/mvn -f sql/varka/bench/pom.xml -DskipTests package
./build/mvn -f sql/varka/engine/pom.xml -DskipTests package

# A stock release to compare against.
curl -sSLO https://archive.apache.org/dist/spark/spark-4.3.0/spark-4.3.0-bin-hadoop3.tgz
tar xf spark-4.3.0-bin-hadoop3.tgz

# All five distributions, one after another, into sql/varka/bench/benchmarks/.
# Each argument is LABEL=SPARK_HOME:JAVA_HOME with an optional trailing token.
# `:varka` switches on the engine *and* the Arrow columnar cache it reads through
# - the kernels need that cache to run at all - and `:arrow-cache` switches on the
# cache alone, under the row engine. So the fourth and fifth arms separate what
# the cache format is worth from what the kernels are worth, and the third is the
# fork with neither.
J17=/usr/lib/jvm/java-17-openjdk-amd64
J25=/usr/lib/jvm/java-25-openjdk-amd64
dev/varka_bench_surface.sh --benchmark chains --rows 200000000 \
  spark-4.3.0-jdk17=$PWD/spark-4.3.0-bin-hadoop3:$J17 \
  spark-4.3.0-jdk25=$PWD/spark-4.3.0-bin-hadoop3:$J25 \
  varka-off-jdk25=$PWD:$J25 \
  varka-cache-jdk25=$PWD:$J25:arrow-cache \
  varka-jdk25=$PWD:$J25:varka
```

**Do not skip the engine jar.** A distribution with Varka switched on and no
engine jar falls back on every batch, logs a `ClassNotFoundException` and then
measures the *row* engine under the kernel's name - a wrong number rather than a
failure. `dev/varka_bench_surface.sh` guards against exactly this: it fails the run
if *any* batch of a row expected to fuse fell back to the row engine - not merely if
all of them did, because a partial decline publishes a rate blended from kernel and
row-engine batches, which looks like a kernel rate and is not one.

`--benchmark surface` runs the coverage list instead, `--benchmark time` the
`TIME` surface over its own table (the type is switched on for every arm by the
driver, so the recipe above needs no extra flag), and `--benchmark timechains`
the `TIME` chains over that table. The script refuses a run
whose cached table did not stay in memory or whose per-row fixed cost exceeds 5%
of wall time, so a result that survives is one worth reading; it records the
datapath probe and the machine in every file it writes. The bound has been
lifted in two places: the `TIME` chains on a cloud runner, where the job's
constant is about 36 ms and no row count both fits 15 GiB and keeps the
constant under 5% - those files were taken at 11%, which the dispatch below
passes explicitly so that a run records the bound it was held to - and the
count surface's counted row (VARKA-650), whose fused count leaves 22.5% of a
235 ms wall at 1e8 rows and whose four committed files were taken with
`max-fixed-share=30`. Sizes are for a 16 GiB
machine - lower `--rows` if the table will not fit, and the script will tell you
if it did not.

Ratios between two files, and the tables above:

```bash
dev/varka_bench_diff.py sql/varka/bench/benchmarks/DateChain-spark-4.3.0-jdk25-results.txt \
                        sql/varka/bench/benchmarks/DateChain-varka-jdk25-results.txt
```

### The 512-bit numbers, which need a machine you probably do not have

The chain tables above were measured on a full-width 512-bit machine, and most
hardware - including every laptop we have measured - executes AVX-512
instructions on a 256-bit datapath instead, at half the throughput. Rather than
ask you to own the right machine, the workflow that produced those files runs
on GitHub-hosted runners, and anyone with a fork can dispatch it:

```bash
gh workflow run varka-surface-benchmark.yml --repo <your-fork>/varka --ref master \
  -f stop-after=run -f require-datapath=512 -f benchmark=timechains \
  -f rows=100000000 -f partitions=1 -f driver-memory=12g \
  -f max-fixed-share=11 -f create-commit=false
```

That is the `timechains` benchmark, which is what the `TIME` chain table
above was measured with; swap `benchmark` and `rows` for the date chains
(`chains` at 2e8) and drop `max-fixed-share`, which only the `TIME` chains
need.

Three things to know before spending runner minutes on it. The gate runs the
datapath probe **inside the measuring job**, on the VM that will do the
measuring, so a dispatch that lands on a 256-bit machine aborts in about a
minute rather than producing a number under the wrong label. That is what
happens most of the time: roughly one GitHub runner in eighteen has a genuinely
full-width datapath, so a batch of ten to fifteen dispatches is the unit of
work, and the `Measure` job's `Run the surface` step having started is what
tells you one got through. And a `stop-after=build` dispatch first, from any
runner, warms the jar cache for the commit so the lucky machine spends its hour
measuring rather than building.

The results arrive as a run artifact whose files carry the CPU, the JDK, the
kernel, the row count, the cache residency, `MaxVectorSize` and the probe's own
reading, so the machine can be checked against the claim without taking anyone's
word for it.

### Where the benchmarks live

| what | where |
| :--- | :--- |
| the expressions, one list per benchmark | [`Surface.java`](bench/src/main/java/org/apache/spark/sql/varka/bench/Surface.java), [`Chains.java`](bench/src/main/java/org/apache/spark/sql/varka/bench/Chains.java), [`Times.java`](bench/src/main/java/org/apache/spark/sql/varka/bench/Times.java), [`TimeChains.java`](bench/src/main/java/org/apache/spark/sql/varka/bench/TimeChains.java) |
| the driver: tables, arms, guards, provenance | [`DateSurfaceBenchmark.java`](bench/src/main/java/org/apache/spark/sql/varka/bench/DateSurfaceBenchmark.java) |
| the shell entry point | [`dev/varka_bench_surface.sh`](../../dev/varka_bench_surface.sh) |
| the workflow that runs it on GitHub | [`.github/workflows/varka-surface-benchmark.yml`](../../.github/workflows/varka-surface-benchmark.yml) |
| every committed result | [`sql/varka/bench/benchmarks/`](bench/benchmarks) |

Each entry list is data with a comment saying why each expression is in it -
`TimeChains` records the emitter op count that earns every entry its place, and
a unit test holds the list to it - so adding an expression is one line and
removing one is visible in review.

## Micro-benchmarks

Narrower questions - codegen cost, cold start, `CASE WHEN` predictability, the
read-back floor - live in `sql/core/benchmarks/` and `sql/catalyst/benchmarks/`
(same machine, 2M rows, best of >= 5 iterations over 2s windows):

| Case | vs stock Spark (Janino) |
| :--- | :--- |
| `CASE WHEN`, unpredictable / predictable condition | 7.0x / 5.8x - predication costs the same either way |
| `CASE WHEN d IN (...)`, 5 / 16 literals | 3.5x / 3.9x (fused to a 16-literal cap; longer lists decline with a reason) |
| Two outputs sharing a subchain (DAG-CSE) | 6.0x |
| Chain of 8 date ops, columnar consumer | 6.9x - flat from depth 1 to 8 since the VARKA-18 class cache |
| The same chains through a **row** consumer | 0.8x - the ~25 ns/row read-back floor; heavy shapes clear it |
| `COUNT(*)` over an 85%-selective filter | 0.8x - nearly every row crosses the floor (1.8x at 15%) |
| Cold start: a fresh plan shape of 16 entries | 1.6x once the warm-up's kernel is in (31 ms against 49 ms best); the first run itself takes the row path at 0.9x - a fresh shape misses the class cache by design, and the warm-up's verdict comes in about two seconds on the milestone 7 build |
| Emit + load + instantiate a kernel vs one Janino compile | 66x cheaper (~99 us vs ~6.5 ms) |

Regenerate with `SPARK_GENERATE_BENCHMARK_FILES=1`:

```bash
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaThroughputBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaColdStartBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaCodegenBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaInExpressionBenchmark"
build/sbt "catalyst/test:runMain org.apache.spark.sql.VarkaEmitterParityBenchmark"
```
