# One engine, every number

*DRAFT, 19 December 2026, for the owner's edit. Census numbers are read from master at the
commit named in the closing section and move until the census freeze. Text in square brackets
beginning `OWED` is a number or a link this draft does not have yet; each stays where it
stands until it is filled or cut.*

Stock Spark 4.3.0 counts the rows of a hundred-million-row table where `x*x + y*y < 1`, the heart
of a Monte Carlo estimate of pi, in 2,066 milliseconds on one core. Varka counts them in 235. The
answer is the same row count, 78,542,650, to the last digit. That is 8.8 times faster by the clock
and 11 times faster by the executor's own time, on a runner whose wider vector unit plays no part.

> **In short**
>
> Varka compiles Spark's scalar expressions into vector kernels. Over thirteen numeric and
> temporal types it now answers 696 of 877 (function, type) pairs exactly as Spark does, 79%.
> Every cast between the types is either tried on
> every input, proved by a solver, or sampled and fuzzed. Everything else stays with Spark, and
> each case has a written reason.

![One filtered count on stock Spark 4.3.0 and on Varka](figures/svg/fig84-pi-count.svg)

*Figure 1. The count of rows with `x*x + y*y < 1`, 100 million `DOUBLE` rows, one core: best wall
time and best executor time, stock Spark 4.3.0 against Varka.*

A speedup is worth nothing if the answers differ. The rest of this post is about the other half of
that sentence: which of Spark's expressions get a kernel, and how we know each kernel answers like
Spark, down to NaN, negative zero and the overflow of a narrowing cast.

## What fuses?

Spark registers 605 function names and applies 28 operators implicitly. The **census** is the
list of those that a vector kernel could serve at all: 180 entries once strings, aggregates,
nested types and a few others are set aside, each for a stated reason. Crossing each entry with
the types it admits gives 877 **pairs**. A pair is **fused** when a kernel computes it on an x86 host at the default emit level and its
answers, nulls and errors equal Spark's under both ANSI and legacy mode.

![Fused pairs per type](figures/svg/fig70-share-per-type.svg)

*Figure 2. Fused pairs over admitted pairs, per type. `DECIMAL` trails because a pair counts only
when every form of the type fuses.*

Every type but one sits between 77% and 92%. `TIMESTAMP_NTZ` is highest at 49 of 53: underneath it
is a 64-bit count of microseconds, so the integer lanes serve it. `DECIMAL` is the outlier at 29
of 66, because it is two types in one. Up to 18 digits a decimal is a single `long` scaled by a
power of ten. Above 18 it is a 128-bit value, carried as a pair of 64-bit lanes with its own
multiply and division. Another 18 of its pairs fuse for one form or scale and not another; the
census counts such a pair as unfused, since a query cannot choose its band and the schema does.

Longer expressions tell the same story. On a runner with a
512-bit vector unit, chains of date functions run a median 10 times faster than on stock Spark
4.3.0, and chains over `TIME` a median 28 times; on the 256-bit runner, 9 and 15 times.
In floating arithmetic, a chain of `DOUBLE` operations runs 5.2 times faster
than Spark's row path at 256 bits and 4.8 times at 128. Two cases lost at 128 bits, `signum` and
the day-time quotient, at 0.2X; at that width they now stay with Spark and run at the row path's
speed (1.0X), and a kernel that wins there is later work.

## How is a cast known to be right?

A cast is a small function that is easy to get subtly wrong: the rounding of `CAST(2.5 AS INT)`,
the overflow of a narrowing cast under ANSI, the halfway case of a `DOUBLE` cast to `DECIMAL`.
Among the thirteen types, 106 of the 169 ordered pairs are legal casts in Spark. Each one has a
proof kind.

![How each cast is known to be right](figures/svg/fig71-cast-proofs.svg)

*Figure 3. The 106 legal casts, by how each is held to Spark: every input tried (sources of 32
bits or fewer), the integer rule proved by an SMT solver (wider sources), or sampled and fuzzed.*

**Exhaustion** covers 62, every cast from a type of 32 bits or fewer. Every input, all four billion
of them for a 32-bit source, goes through the kernel and through Spark, and the answers are
compared. **SMT** covers 32 casts whose source is a `BIGINT`, `DECIMAL`, `TIME`,
`TIMESTAMP_NTZ` or day-time interval: a solver is given the kernel's integer rule and
Spark's, asked for an input where they differ, and shows that none exists. The remaining 12,
eight of them from `DOUBLE`, have no rule a solver can state neatly, so they are sampled at their
known edges and run through the fuzzers.

## Where the width allows, every value

Exhaustion is not only for casts. A function of one `TINYINT` has 256 inputs and one of a
`SMALLINT` 65,536; both fit in a test that runs in seconds. Of the 1,089 coverage rows, 31 are
checked over every input, 183 are proved, 851 are held by the differential suites alone, which
compare kernel and Spark on generated and edge data, and 24 are owed. Figure 4 counts a row once
for each type it reads, 1,378 in all.

![How each coverage row is verified, per type](figures/svg/fig72-verification-by-type.svg)

*Figure 4. The coverage rows of each type by how each is verified: every input tried, proved by a
solver, held by the differential suites alone, or owed to a later row.*

The proved share is highest for `DECIMAL`, 129 of 231 rows, where the 128-bit arithmetic is the
easiest to get wrong.

## Floating point, where exhaustion stops

`DOUBLE` has 2^64 inputs, so nothing tries them all. Three things hold the floating pairs.

The **edges** are listed and always run: NaN and its many bit patterns, both zeros, the
subnormals, the largest finite values, and the halfway points where rounding direction matters.
The **fuzzers** generate expressions, not only values: one builds random expression trees inside
the compiler, the other writes random SQL and runs it through Spark with and without Varka. Both
compare every row, every null and every error. The tree fuzzer also runs every night on a new
seed: on the 65 passing nights from 27 September to 20 December 2026 whose logs print the budget,
that is 160,000 trees a lane each night, about ten million a lane in all, beside 400 compositions of
fused filters a night. The 18 nights that failed are not counted.

The **math functions** are exact by default. Where a vector port answers the same bits as
Spark's call and is measured faster on the host, the port is the default: `asin`, `acos`, `atan`
and `atan2` from fdlibm, and `sin` and `cos`, so `sec` and `csc` too, from Intel's libm on
AVX-512. Everywhere else the kernel calls the method Spark calls, per lane, so the bits are Java's
own, and the kernel still beats Spark's per-row call.

![Sixteen math functions, stock Spark 4.3.0 over Varka](figures/svg/fig85-math-vs-stock.svg)

*Figure 5. Wall time of stock Spark 4.3.0 over Varka's for sixteen functions over 100 million
`DOUBLE` rows, one core: on an EPYC 9V45 at 512 bits with AVX-512, and on an EPYC 7763 at 256
bits, which has no AVX-512.*

With AVX-512 the kernels run 1.7 to 7.7 times faster than stock, and at 256 bits on the EPYC 7763
2.6 to 5.3 times. The inverse functions gain most: their fdlibm ports are the default on both
hosts. `tan`, `cot`, `exp`, `expm1` and the logarithms stay per-lane calls, and they gain less on
the 9V45 than on the 7763 because stock Spark's own call is faster there: `exp` takes 3,003 ms
on the 9V45 against 5,096 on the 7763, Varka 1,095 against 1,337. Ports of those exist behind
flags, each held bit for bit to fdlibm's reference (`StrictMath`) over millions of inputs; a port
becomes the default only where it answers Spark's bits on the host and is measured faster. That
story is in the posts on [the math on the host](POST_MATH_HOST.md) and [AVX-512](POST_AVX512.md).

The floating casts show the same pattern against the row path of the same build: `INT` to
`DOUBLE` is 5 times faster, `DOUBLE` to `FLOAT` 6, `DOUBLE` to `INT` under legacy mode 6 and under
ANSI 5, `BIGINT` to `FLOAT` 3.5. Two forms gain little, `BIGINT` to `DOUBLE` at 1.3 and `try_cast`
of `DOUBLE` to `BIGINT` at 1.1, because on that data the kernel's guard declines every batch and
the timing is Spark's own fallback path. A form that falls back says so in the plan, and the
benchmark prints it beside the number.

## What stays Spark's, and why

181 pairs do not fuse. None fails silently: a kernel that cannot answer a query **declines**,
Spark's own code runs, and the plan records why. Of the 181, 41 are one form of a type that
fuses while the other does not (18 of them `DECIMAL`), 128 are owed to a named piece of work
whose rule is not built yet, and 12 are owed for plumbing, a last-bit question, or with no
piece of work named. Every reason is in the support table, generated from the same census, so a
reader can look up any function and type and see whether it fuses and, if not, why.

The haversine distance, a query that mixes most of the families above, has its own post:
[Faster Spark math with the same answers](POST_HAVERSINE.md).

## How these were measured

The census is a committed file, regenerated from Spark's function registry and Varka's coverage
rows; a check fails the build when it is stale. The cast matrix, its proofs and the coverage rows
are committed beside it. The figure scripts read these files and stop when a total moves.

- Figure 1: `sql/varka/bench/benchmarks/CountSurface-spark-4.3.0-jdk25-zen3-results.txt` and
  `CountSurface-varka-jdk25-zen3-results.txt`, one run (10 December 2026, an AMD EPYC 7763 GitHub
  runner, JDK 25, one core, 1.5 GiB cached input, 78.5% of rows selected, equal checksums). The
  benchmark times the filtered count, not the division by n. The Varka arm is at 256 bits: the EPYC 7763
  has no AVX-512, so 8.8 is a 256-bit number. 22.5% of the
  Varka wall time is fixed cost outside the executor, so wall time is the headline and executor
  time the second figure. The older "0.8X to 10.2X" is against the fork's own Janino arm and is
  not used.
- Figures 2 to 4: `sql/varka/plans/m8/census.tsv`, `casts.tsv`, `sql/varka/coverage.json` and
  the generated tables of `docs/sql-varka.md`, on this branch's merge of master `99f18a46bb4` (the census last changed at `55d83b22a2f`);
  `dev/varka_census.py --summary` reads 696 of 877 and 106 legal casts there, and reads the same
  (131 of 180 entries, 80 casts fused at least in part) on master `6ba300c880a`, the merge of row 796's
  last part (#2295, 22 December 2026), the census freeze.
- Figure 5: `MathSurface-{spark-4.3.0,varka}-jdk25-zen5-results.txt` (EPYC 9V45, run
  50774736485, master `463ea58b9bc`) and `MathSurface-{spark-4.3.0,varka}-jdk25-zen3-m8-results.txt`
  (EPYC 7763, run 50766111216, master `08ba0b7d28f`), 21 December 2026, one core, 100 million
  rows; the ratios are of the Best Time column, and the checksums of stock and Varka agree for every
  function. The datapath ratio of 512 to 256 bits is 2.00 on the 9V45 and 1.00 on the 7763. Both
  runs exceed the benchmark's 5% bound on the share of wall time spent outside the executor on
  some Varka rows (up to 13.1% on the 9V45), so the wall-time ratios understate Varka's executor
  gain there. The older files of 23 November 2026, without the `-m8` suffix, are kept beside them.
- Chains: `DateChain-*` and `TimeChain-*` in the same directory, the four sets of
  `VARKA-552.md` section 10 (runs 50307440110, 50307481303, 50307518212, 50307555108); the
  medians are of twelve entries each, stock 4.3.0's rate against Varka's wall rate.
- The port finding (a port is not the default where it is slower): `sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc7763-twelve-2-results.txt`, run 49329214971, 14 December 2026.
- Floating casts: `sql/core/benchmarks/VarkaFloatingCastBaselineBenchmark-jdk25-runner-epyc7763-results.txt`,
  run 50456176407, 19 December 2026; the comparison is Varka on against the same build's row path.
- Floating arithmetic: `sql/core/benchmarks/VarkaFloatingBaselineBenchmark-jdk25-runner-epyc7763-results.txt`
  (run 50463610847, 256 bits) and `...-128bit-results.txt` (run 50467253821), the "DOUBLE arithmetic
  chain, no nulls" section; `signum` and `dt / x` at 128 bits from
  `VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` (run
  50582106559, after row 798's declines; the 0.2X of the earlier run 50494500943 is in its git
  history). Each ratio is Varka on against the same build's row path.
- The nightly fuzz counts: `sql/varka/plans/m8/results/VARKA-355-nightly-fuzz-record.txt`, read
  from the logs of the scheduled runs of `.github/workflows/varka-fuzz.yml` on vecbricks/varka.
- Reading for the floating-point ground under the casts and the math: David Goldberg, "What Every
  Computer Scientist Should Know About Floating-Point Arithmetic", in the numbered reprint of the
  Sun Studio 11 *Numerical Computation Guide*, Appendix D
  (https://docs.oracle.com/cd/E19422-01/819-3693/ncg_goldberg.html): D.3.2 Relative Error and Ulps,
  D.3.5 Exactly Rounded Operations, D.4.1.4 Operations, D.4.3 NaNs, D.5.2 Languages and Compilers
  and D.7 Summary. Jean-Michel Muller and others, *Handbook of Floating-Point Arithmetic*, first
  edition (2010, ISBN 978-0-8176-4704-9): 2.6.1 The ulp function and 4.2 Exact Operations.
