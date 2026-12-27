# Varka

Varka is a research fork of [Apache Spark](https://spark.apache.org/) exploring
SIMD-vectorized execution for SQL: eligible projections are compiled into a
single fused vector loop - bytecode emitted at runtime with the JDK 25
Class-File API, running the Vector API over zero-copy views of Arrow columnar
buffers - behind one config flag, falling back to stock Spark per batch on
anything the engine cannot serve. A Varka failure never fails a query.

The scope is no longer only dates. The census of Spark's expressions
(`sql/varka/plans/m9/census.tsv`, summarised by `dev/varka_census.py --summary`)
tracks sixteen types: BOOLEAN, TINYINT, SMALLINT, INT, BIGINT, FLOAT, DOUBLE,
DECIMAL, DATE, TIME, TIMESTAMP_NTZ, the year-month and day-time intervals, and three that no
kernel reads yet: TIMESTAMP and the nanosecond TIMESTAMP_NTZ(p) and TIMESTAMP_LTZ(p). For
each expression and type it records what fuses today and what is still to build,
and the coverage is uneven across the types. Whether one expression is covered is
answered by the generated coverage table below, not by this paragraph.

## Main ideas

Each one line, with the details in [`docs/sql-varka.md`](docs/sql-varka.md)
and the architecture in [`sql/varka/VISION.md`](sql/varka/VISION.md). For the
question those do not answer at a glance - *is my expression covered?* - see the
[expression coverage table](docs/sql-varka.md#expression-coverage), which is
generated from the compiler and fails the build when it drifts from it.

* **Generate the loop, not a call to it**: every projection becomes its own
  emitted class, so call sites stay monomorphic where a shared interpreter
  goes megamorphic.
* **Zero-copy Arrow morsels**: Arrow buffers are mapped to Panama
  `MemorySegment`s; no per-row heap objects on the fast path.
* **Whole-projection fusion**: one loop, one load per input column, one store
  per output - with common subtrees computed once per lane group *across*
  outputs (DAG-CSE in vector registers).
* **Predication, not branches**: `CASE WHEN` runs by `VectorMask.blend` with
  SQL's three-valued null logic in mask algebra, so data-dependent conditions
  cost the same as predictable ones.
* **Partial eligibility**: fusable entries fuse, untouched columns are
  forwarded zero-copy, the rest runs the stock row path and merges.
* **Filters as mask kernels**: a predicate's fusable conjuncts compile to one
  loop whose output is a selection bitmap (null-as-false by construction);
  the batch is compacted by it, or its rows skipped at the row boundary.
* **Ghost fallback**: the Janino projection is compiled lazily, only if a
  batch actually needs it; any Varka failure degrades to stock Spark.
* **Per-task class loading**: emitted classes unload with the task - proven
  Metaspace reclamation instead of a growing codegen cache.
* **Telemetry baked into the bytes**: every emitted class carries a
  `SourceFile` naming its operator and stage plus a `VarkaDebugInfo`
  attribute with its IR and plan fragment, so profilers and heap dumps name
  the plan node with no mapping table.

This is not the first attempt to vectorise Spark's expressions inside the JVM;
[`sql/varka/VISION.md`](sql/varka/VISION.md) section 14 records the two earlier
ones, what they found, and what this engine does differently.

## Benchmarks

Two questions, and they have different answers. **How much faster is a query
that does real arithmetic?** About **10x**. **How much faster is a single date
call?** Up to **39x** - but most of that is Spark's per-row overhead rather than
vectorised arithmetic, and the honest way to read the two numbers is below the
tables.

Every figure here comes from a committed file under
[`sql/varka/bench/benchmarks/`](sql/varka/bench/benchmarks), each carrying its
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

### Chained expressions, on a verified 512-bit machine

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

### The date surface: one entry per supported expression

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

### Small tables gain less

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

[`VarkaQueryCostBenchmark-jdk25-runner-epyc7763-results.txt`](sql/core/benchmarks/VarkaQueryCostBenchmark-jdk25-runner-epyc7763-results.txt)
has these and two more projections, and what each step of a query costs.

### The TIME chains, on the same verified 512-bit machine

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

### The TIME surface: one entry per supported TIME expression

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

### Why 10x and 39x are both true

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

### What the 512-bit datapath is worth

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
withdrawn from this README; the `TIME` surface's division rows under
`-XX:UseAVX=2` still run at 0.09 to 0.16 of their full-width rate on the same
laptop, which is a measurement of that surface and not of these chains.

### Reproducing it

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

#### The 512-bit numbers, which need a machine you probably do not have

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

#### Where the benchmarks live

| what | where |
| :--- | :--- |
| the expressions, one list per benchmark | [`Surface.java`](sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench/Surface.java), [`Chains.java`](sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench/Chains.java), [`Times.java`](sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench/Times.java), [`TimeChains.java`](sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench/TimeChains.java) |
| the driver: tables, arms, guards, provenance | [`DateSurfaceBenchmark.java`](sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench/DateSurfaceBenchmark.java) |
| the shell entry point | [`dev/varka_bench_surface.sh`](dev/varka_bench_surface.sh) |
| the workflow that runs it on GitHub | [`.github/workflows/varka-surface-benchmark.yml`](.github/workflows/varka-surface-benchmark.yml) |
| every committed result | [`sql/varka/bench/benchmarks/`](sql/varka/bench/benchmarks) |

Each entry list is data with a comment saying why each expression is in it -
`TimeChains` records the emitter op count that earns every entry its place, and
a unit test holds the list to it - so adding an expression is one line and
removing one is visible in review.

### Micro-benchmarks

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

## Quick start

Build (JDK 25 required), then enable the engine and the Arrow cache:

```bash
./build/mvn -DskipTests clean package
./bin/spark-shell \
  --conf spark.sql.codegen.varka.enabled=true \
  --conf spark.sql.cache.serializer=org.apache.spark.sql.execution.columnar.ArrowCachedBatchSerializer
```

```scala
spark.sql("select date_add(date'2020-01-01', cast(id as int) % 1000) as d from range(2000000)")
  .createOrReplaceTempView("t")
spark.catalog.cacheTable("t")
val q = spark.sql("select datediff(date_add(d, 1), d) from t")
q.collect()   // a new kernel: this run's batches take the row path while it compiles
Thread.sleep(5000)
q.collect()   // compiled: this run's batches run the kernel
// The fused node and its metrics:
println(q.queryExecution.executedPlan.treeString)   // VarkaColumnarToRowExec (varka: ...)
```

A fused plan shows a `Varka*Exec` node whose `numVarkaBatches` metric counts
the batches the kernels actually served. A newly emitted kernel serves none
until HotSpot has compiled it: a background thread warms it on a copy of the
first batch, within a few seconds for a narrow kernel and longer for a wide
one, and the batches that took Spark's row path meanwhile are counted in
`numWarmupBatches` (`spark.sql.codegen.varka.warmup.enabled`). Anything else
fell back to stock Spark and stayed correct.

## Reading the source

Varka is about 50 non-test source files across three modules, and they are not
equally interesting. What follows is one query's journey, in the order the code
runs it. Read these nine and you have the engine; the rest is telemetry,
caching and leaf helpers hanging off them. For the same journey taken by one
expression, with the compiler's tree, the IR, the emitted loop and the
assembly it compiles to, read
[`sql/varka/WALKTHROUGH.md`](sql/varka/WALKTHROUGH.md).

**Plan time - deciding what Varka will run.**

1. [`VarkaColumnarRule`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaColumnarRule.scala)
   (Scala, `sql/core`) rewrites the physical plan. It finds projections and
   filters sitting above a columnar source, asks whether they are eligible, and
   swaps in a Varka node - switching a dual-mode source to its columnar output
   where needed. Eligibility is *partial*: a projection qualifies when at least
   one entry compiles, and the rest is forwarded or left to stock Spark. Start
   here, because everything else is reached from this decision.
2. [`VarkaExpressionCompiler`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaExpressionCompiler.java)
   (Java, `sql/catalyst`) answers that question by trying to translate the
   Catalyst expression trees into Varka's own IR, entry by entry, through the
   expression families beside it (`VarkaNodeCompiler` and the `Varka*Compiler`
   classes it chains), which are what know Spark's expression classes and what
   to extend when adding an expression. It is also where a translation is
   *declined*, which matters as much as where one succeeds - a decline is how
   correctness is preserved.
3. [`VarkaVectorIR`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaVectorIR.java)
   (Java) is that IR: a sealed interface whose records are values over int32
   lanes. It is deliberately much smaller than Catalyst's expression tree, and
   deliberately carries no literal *values* - a folded literal becomes a slot
   index, so one emitted class serves every literal a query might use and the
   shape cache can key on structure alone.

**Emit time - turning the IR into a machine loop.**

4. [`VarkaLoopEmitter`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaLoopEmitter.java)
   (Java) walks the IR post-order and assembles a class with the JDK 25
   Class-File API - no Java source, no Janino, no ASM. Intermediates are left
   on the JVM operand stack so they stay in vector registers rather than
   memory. This is the largest and most intricate file in the engine, and the
   one to read slowly.
5. [`VarkaFusedKernel`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaFusedKernel.java)
   (Java) is the interface that emitted class implements - the seam between
   generated bytecode and ordinary Java. Small, and worth reading before the
   emitter, because it tells you what the emitter has to produce.
6. [`VarkaShapeCacheImpl`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaShapeCacheImpl.java)
   and [`VarkaShapeKey`](sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaShapeKey.java)
   keep one emitted class per plan *shape*, so the emit cost is paid once
   rather than per task.

**Run time - the loop over Arrow buffers.**

7. [`VarkaMorsel`](sql/varka/engine/src/main/java/org/apache/spark/sql/varka/memory/VarkaMorsel.java)
   (Java, `sql/varka/engine`) maps an Arrow vector's data and validity buffers
   onto Panama `MemorySegment`s, zero-copy and off-heap. This is the "morsel" a
   kernel reads and writes.
8. [`DateVectorOps`](sql/varka/engine/src/main/java/org/apache/spark/sql/varka/vector/DateVectorOps.java)
   and [`ChronoVectorOps`](sql/varka/engine/src/main/java/org/apache/spark/sql/varka/vector/ChronoVectorOps.java)
   are hand-written Vector API kernels. They are no longer the execution path -
   the emitted loop is - but they are the **reference semantics** the emitter
   mirrors, and they are commented at that level. Read `DateVectorOps` to
   understand what a Varka loop *is* before reading the emitter that generates
   one.
9. [`VarkaProjectExec`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaProjectExec.scala),
   [`VarkaFilterExec`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaFilterExec.scala)
   and [`VarkaColumnarToRowExec`](sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaColumnarToRowExec.scala)
   are the plan nodes that call the kernel per batch, and the boundary back to
   Spark's row world.

**The safety property to look for while reading.** Every stage above is allowed
to give up - the compiler on an expression it cannot translate, the emitter on
a shape it will not build, the node on a batch whose inputs do not fit. Each
gives up *into stock Spark*, per batch, and the query still returns the right
answer. This is the "ghost fallback", and it is why a decline is a normal
outcome in this code rather than an error path.

If you want to *add* an expression rather than read one,
[`sql/varka/ADDING_AN_EXPRESSION.md`](sql/varka/ADDING_AN_EXPRESSION.md) is the path from a
Catalyst tree to a committed benchmark case, with the files named in the order the code
runs them.

[`docs/sql-varka.md`](docs/sql-varka.md) is the full architecture guide - it opens with a
glossary, which is worth two minutes before anything else here: *lane*, *word*, *morsel*
and *epilogue* all mean something specific in this codebase and appear on almost every
page -
morsel layout, the emitted method anatomy, the null and predication algebra,
configuration and limitations. Read it alongside step 4 when the emitter stops
being obvious.

## How Varka is checked

"Right" means what vanilla Spark says: the same rows, the same nulls, and
where Spark raises an error, the same error, compared by error class, SQLSTATE
and message parameters. A kernel that cannot promise that for a batch declines
it and Spark's row engine computes the batch; a kernel that throws is caught the
same way. Under test that safety net may hide nothing: a fallback no test
declared fails the test.

Ten methods check the kernels against that oracle. Each, with what it found:

* **Solver proofs** of every bounded arithmetic rewrite, Z3 and cvc5 agreeing:
  a textbook magic-number shift that fails its own theorem for 327 million
  divisors, none in use; and a date column assumed inside years 1 to 9999
  where Spark stores any 32-bit day - a wrong answer, fixed.
* **Enumeration** of every kernel tree to five nodes, nearly four million, and
  eight **variants** of each that must keep its answer, against the reference
  evaluator: nothing.
* **The reference evaluator against Spark's expression engine**: one
  disagreement, the harness's own.
* **Random queries against Spark with Varka off**, failures shrunk and saved
  as replaying reproducers: four defects.
* **Spark's own tests**, its golden SQL files and 731 date statements:
  nothing; Varka computes under 4% of those queries.
* **Coverage of the generated code**: a quarter of the kernels run had both
  loops compared at first, nearly nine in ten now.
* **Mutation testing**, 1,760 planted faults in the two kernel-planning
  classes: no wrong answer, five missing tests.
* **The JIT's tiers**, seven JVM configurations and eight warm-up histories,
  a witness naming the compiler that answered: no disagreement; the JIT's log
  found a warmed kernel still allocating.
* **Memory checking** on every suite: one output mapped at twice its width.

Nine defects in all; the one every method passed over, a fused condition run
on rows an earlier condition had excluded, was found by reading. The post
[How a SQL engine is tested](https://vecbricks.github.io/where-the-checking-stops/)
says what each method costs and where it stops. The files: the
[proofs](sql/varka/proofs/) with the
[SQL-92 definitions and Spark's departures](sql/varka/proofs/spec/), the
[saved reproducers](sql/varka/fuzz/spark/), the
[coverage report over every emitted class](sql/varka/coverage/generated.md)
and the [mutation survivors' notes](sql/varka/mutation/notes.tsv).

## Status and roadmap

Development happens in `sql/varka/plans/`, one plan file per milestone and
task, each with a recorded outcome.

*A note for anyone arriving here first:* those plans are **engineering
records**, not documentation. They say what was planned, what was built, what
was measured and where a prediction turned out wrong, and they keep the wrong
predictions in place rather than editing them away - which makes them long
(32 MB across 1,026 files), and makes them the wrong place to learn what Varka is.
For that, read [`docs/sql-varka.md`](docs/sql-varka.md) and the "Reading the
source" section above. The same goes for the lesson files under
[`sql/varka/skills/`](sql/varka/skills/), indexed by [`SKILLS.md`](SKILLS.md):
they are a lab notebook of measured lessons, most of them negative results kept
so nobody re-litigates a settled question, and they assume you already know the
codebase.

The milestones:

* **Milestone 1 (done)**: the MVP - per-op SIMD kernels over Arrow-cached
  dates, the columnar rule and both exec nodes, ghost fallback, per-task
  class unloading.
* **Milestone 2 (done)**: the fused vector loop - expression IR and
  Class-File emitter, nested chains with DAG-CSE, predication, partial
  eligibility with zero-copy forwarding, telemetry attributes, and the
  benchmark/docs pass that produced the numbers above.
* **Milestone 3 (done)**: *reach* - the task plan is in
  [`sql/varka/plans/m3/PLAN.md`](sql/varka/plans/m3/PLAN.md).
  Its spine: reuse the emitted class across tasks (done - VARKA-18's shape
  cache removed the per-task JIT warm-up and moved every committed
  end-to-end number above), fuse date *filters* rather than only
  projections (where a corpus survey found 53-78% of real date references
  live), lower `IN` lists and `Coalesce` onto the mask algebra - Spark's own
  benchmark puts `IN` over dates at 31.2 M rows/s, its slowest primitive
  (done - VARKA-20 fuses `IN` in condition position at 3.5-3.9x up to a
  16-literal cap, with `coalesce` and `IS [NOT] NULL` riding the new
  validity condition), and
  `coalesce` is the corpus' third most common non-aggregate function - and
  answer the whole-stage charter question in writing. The row-consumer
  question above is settled (VARKA-19: the rule keeps fusing - heavy shapes
  win through rows and no plan-time number separates them from the cheap
  chains that do not).
* **Milestone 4 (done)**: *breadth* - the task plan is in
  [`sql/varka/plans/m4/PLAN.md`](sql/varka/plans/m4/PLAN.md)
  (VARKA-24 to VARKA-31): the types, expressions and loop schedules the engine cannot
  say yet. The scalar tail is gone already - VARKA-24 replaced it with a masked
  epilogue and took the filter's compaction to `compress(mask)` with it -
  leaving `year` and the extraction family, boolean outputs, lane-width
  conversion, int64 lanes for `TimestampNTZ`, and ANSI-correct integer
  arithmetic - of which the int32 half has since shipped as VARKA-63, checked
  where the operands' own ranges cannot rule overflow out and unchecked where
  they can - plus two tasks that add no vocabulary at all: one asking how
  many independent chains the emitted loop should carry, since a superscalar
  core has vector ports that a single dependency chain leaves idle, and one
  asserting the *instructions* the kernels compile to rather than inferring
  vectorization from a throughput ratio. Float lanes wait for the taxi
  target, and aggregation leads the follow-on ladder.
* **Milestone 5 (done)**: *the other lanes* - the task plan is
  [`sql/varka/plans/m5/PLAN.md`](sql/varka/plans/m5/PLAN.md):
  the tasks milestone 4 planned for every lane but the date's int32, moved out
  when milestone 4 was re-scoped to the date family and the emitter under it -
  boolean outputs, lane-width conversion, int64 lanes (`TimestampNTZ`,
  `bigint`), the rest of ANSI integer arithmetic (`/`, `div`, `%` and the
  int64 forms; the int32 add, subtract, multiply and negate came back to
  milestone 4 as VARKA-63), `date - date`, and civil-from-days in long lanes.
* **Milestone 6**: *the compiler's foundation*, closed on 3 October 2026 - the
  task plan is
  [`sql/varka/plans/m6/PLAN.md`](sql/varka/plans/m6/PLAN.md):
  no shape Varka admits can fail to emit, every method bounded in bytes by
  construction, the size ladder and a realistic query measured against vanilla
  Spark, a census of where Spark's code generation gives up, and three posts:
  [the 8000-byte cliff](https://vecbricks.github.io/the-8000-byte-cliff/),
  [under 8000 bytes by construction](https://vecbricks.github.io/under-8000-bytes-by-construction/)
  and [when Spark stops compiling your query](https://vecbricks.github.io/when-spark-stops-compiling-your-query/).
* **Milestone 7**: *trust and maintainability*, closed on 18 October 2026 - the
  task plan is
  [`sql/varka/plans/m7/PLAN.md`](sql/varka/plans/m7/PLAN.md):
  every bounded lowering proven by solver over its guarded range, the tests
  reaching what they had missed (the section "How Varka is checked" above), the
  compiler and the evaluators ported to Java with no emitted byte moved, CI
  that needs no laptop, and six posts:
  [how Spark compiles a query](https://vecbricks.github.io/how-spark-compiles-a-query/),
  [Spark's code generator by the numbers](https://vecbricks.github.io/nine-numbers/),
  [the class got cheaper](https://vecbricks.github.io/the-class-got-cheaper/),
  [why a warmed kernel can still allocate](https://vecbricks.github.io/why-a-warmed-kernel-can-still-allocate/),
  [a large CASE WHEN, split only where it has to be](https://vecbricks.github.io/split-only-where-it-has-to-be/)
  and [where the checking stops](https://vecbricks.github.io/where-the-checking-stops/).
  The record of every milestone is [`CHANGELOG.md`](CHANGELOG.md).
* **Milestone 8**: *every numeric and temporal type*, closed on 23 December 2026 - the task plan is
  [`sql/varka/plans/m8/PLAN.md`](sql/varka/plans/m8/PLAN.md): `BOOLEAN`,
  `TINYINT`, `SMALLINT`, `FLOAT`, `DOUBLE`, `TIMESTAMP_NTZ` and `DECIMAL` up to
  precision 38 beside the six types Varka fused before, and most of Spark's scalar
  expressions and casts over all thirteen, counted by a census of the function
  registry (131 of 180 entries and 696 of 877 entry-and-type pairs fused on 21 December 2026,
  unchanged at the close), and three posts:
  [your sin() depends on your JDK and your instruction set](https://vecbricks.github.io/your-sin-depends-on-your-jdk/),
  [eight lanes at once](https://vecbricks.github.io/eight-lanes-at-once/) and
  [faster Spark math with the same answers](https://vecbricks.github.io/faster-spark-math-same-answers/);
  its own post, [one engine, every number](https://vecbricks.github.io/one-engine-every-number/),
  followed the tag.
  The record of every milestone is [`CHANGELOG.md`](CHANGELOG.md).
* **Milestone 9**: *every timestamp, in every time zone* - the task plan is
  [`sql/varka/plans/m9/PLAN.md`](sql/varka/plans/m9/PLAN.md): `TIMESTAMP` with a
  time zone, the nanosecond timestamps Spark previews, and what milestone 8
  leaves of the intervals, `TIME` and `DATE`.
* **Milestone 10**: *coverage* - the scope catalogue is in
  [`sql/varka/plans/m10/SCOPE.md`](sql/varka/plans/m10/SCOPE.md),
  driven by a census of TPC-DS, TPC-H and the New York taxi benchmark. What that
  census says: `DateType`, the only type Varka had when it was taken, is 3.1% of the columns
  in TPC-DS and TPC-H; `DECIMAL` is the most-aggregated type and strings are 60%
  of grouping keys; and 122 of 125 queries end in an aggregate. So the milestone
  is decimals, strings as keys, grouped aggregation, and benchmarks that publish
  the number - extending three of Spark's own rather than only writing more of
  ours.

Docs map: [`docs/sql-varka.md`](docs/sql-varka.md) (user-facing guide),
[`sql/varka/VISION.md`](sql/varka/VISION.md) (architecture),
[`SKILLS.md`](SKILLS.md) (the index over the measured lessons the project keeps,
which live in [`sql/varka/skills/`](sql/varka/skills/)).

## Contributing

The work is organised as milestones with a numbered task table each; the
milestone in flight is named in
[`sql/varka/plans/README.md`](sql/varka/plans/README.md),
and its rows marked **Scoped** or **Planned** are open. Pick one, say so on
the row's issue, and read [`CONTRIBUTING.md`](CONTRIBUTING.md) for how
the work is done here: plans as records, numbers that trace to committed
files, the gate, and the pull request conventions. Measurements
from hardware the project does not have, AMD AVX2 machines and Arm in
particular, are a contribution on their own: run `dev/varka_datapath.sh` and
open an issue with the "Add my machine" template, and the machine joins
[`sql/varka/HARDWARE.md`](sql/varka/HARDWARE.md).

## About Apache Spark

This is a research fork of [Apache Spark](https://spark.apache.org/) and is
not affiliated with or endorsed by the Apache Software Foundation. Everything
outside the Varka additions is upstream Spark; see the
[upstream repository](https://github.com/apache/spark) for Spark itself, its
[documentation](https://spark.apache.org/documentation.html) and
[contribution guide](https://spark.apache.org/contributing.html). Licensed
under the [Apache License 2.0](LICENSE), like Spark itself.
