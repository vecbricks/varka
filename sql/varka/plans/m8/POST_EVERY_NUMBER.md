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

![A 38-digit decimal as two 64-bit lanes](figures/svg/fig94-decimal-lane-pair.svg)

*Figure 3. Above 18 digits: Arrow stores each decimal as sixteen bytes, and a kernel splits two
loads into a vector of low words and one of high words, so each row keeps one lane.*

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

![Every cast between the thirteen types](figures/svg/fig93-cast-grid.svg)

*Figure 4. The 169 ordered pairs of the thirteen types. Each of the 106 legal casts is outlined by
how it is held to Spark: every input tried (sources of 32 bits or fewer), the integer rule proved
by an SMT solver (wider sources), or sampled and fuzzed. A circle marks a cast that fuses in every
form, a small circle one that fuses in some of its forms.*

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
compare kernel and Spark on generated and edge data, and 24 are owed. Figure 5 counts a row once
for each type it reads, 1,378 in all.

![How each coverage row is verified, per type](figures/svg/fig72-verification-by-type.svg)

*Figure 5. The coverage rows of each type by how each is verified: every input tried, proved by a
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

*Figure 6. Wall time of stock Spark 4.3.0 over Varka's for sixteen functions over 100 million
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

Every number comes from a committed file. The census is regenerated from Spark's function
registry, and the build fails when it is stale; the cast matrix and its proofs are committed beside
it, and both are read on master `6ba300c880a`, the census freeze. Every timing is a results file of
a GitHub-hosted runner (AMD EPYC 7763 or 9V45, JDK 25, one core), against stock Spark 4.3.0, the
same build's row path, or, for the math ports, Varka's own per-lane call. The files, runs and commits behind
each figure, the caveats, and the reading on floating point are on
[one page in the Varka repository](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/results/VARKA-355-post-measurements.md).
