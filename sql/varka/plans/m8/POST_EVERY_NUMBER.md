# One engine, every number

*DRAFT, 14 December 2026. Numbers read from the census on master `f1c0dcc34fc`; they move until the
data is frozen after the last gate rows merge. Figures 3 to 5 are not drawn yet.*

Of the 66 of Spark's scalar functions that take a `DECIMAL`, 46 have a fused coverage row for
decimals of up to 18 digits, and 40 for wider ones. Yet the census credits only 8 of them as fused
for `DECIMAL`. The gap is a rule, not a bug: an entry counts for a type only when every form of
that type fuses, and a decimal has two forms that are built nothing alike. That rule is why this
post can say "every number" without hedging.

> **In short**
>
> Varka compiles Spark's scalar expressions into vector kernels. Over thirteen numeric and temporal
> types it now answers 651 of 877 (function, type) pairs exactly as Spark does, 74%. Every cast
> between the types is either tried on every input, proved by a solver, or sampled and fuzzed.
> Everything else stays with Spark, and each case has a written reason.

## What fuses?

Spark registers 605 function names and applies 28 operators implicitly. The **census** is the
list of those that a vector kernel could serve at all: 180 entries once strings, aggregates,
nested types and a few others are set aside, each for a stated reason. Crossing each entry with the
types it admits gives 877 **pairs**. A pair is **fused** when a kernel computes it and its
answers, nulls and errors equal Spark's under both ANSI and legacy mode.

![Fused pairs per type](figures/svg/fig70-share-per-type.svg)

*Figure 1. Fused pairs over admitted pairs, per type, on today's master. `TIMESTAMP_NTZ` is
nearly complete, and `DECIMAL` trails the rest because it counts only when both of its forms fuse.*

The 32- and 64-bit integers sit near 80%. `TIMESTAMP_NTZ`, new in this round, is at 52 of 53:
underneath it is a 64-bit count of microseconds. `FLOAT` sits lowest after `DECIMAL`, at 44 of 64.
[The reason per type is read from the census's `need` column at the freeze.]

`DECIMAL` is the outlier because it is two types in one. Up to 18 digits a decimal is a single
`long` scaled by a power of ten, and the integer lanes serve it. Above 18 digits it is a 128-bit
value, which the kernel carries as a pair of 64-bit lanes with its own multiply and division. The
census will not credit `DECIMAL` for a function that fuses in one band only. A query cannot choose
its band; the schema chooses it.

## How is a cast known to be right?

A cast is a small function that is easy to get subtly wrong: the rounding of `CAST(2.5 AS INT)`,
the overflow of a narrowing cast under ANSI, the halfway case of a `DOUBLE` cast to `DECIMAL`. Among the
thirteen types, 106 of the 169 ordered pairs are legal casts in Spark. Each one has a proof kind.

![How each cast is known to be right](figures/svg/fig71-cast-proofs.svg)

*Figure 2. The 106 legal casts, by how each is held to Spark: every input tried (sources of 32 bits
or fewer), the integer rule proved by an SMT solver (64-bit sources), or sampled and fuzzed.*

**Exhaustion** covers 62, every cast from a type of 32 bits or fewer: `BOOLEAN`, `TINYINT`,
`SMALLINT`, `INT`, `FLOAT`, `DATE` and the year-month interval. Every input, all four billion of
them for a 32-bit source, goes through the kernel and through Spark, and the answers are compared.
**SMT** covers 32 casts from the 64-bit types (`BIGINT`, `DECIMAL`, `TIME`, `TIMESTAMP_NTZ` and the
day-time interval): a solver is given the kernel's integer rule and Spark's, asked for an input
where they differ, and shows that none exists; sampled regions and the fuzzer check the rest. The
remaining 12, eight of them from `DOUBLE`, have no rule a solver can state neatly, so they are
sampled at their known edges and run through the fuzzers.

## Where the width allows, every value

Exhaustion is not only for casts. A function of one `TINYINT` has 256 inputs, and a function of
one `SMALLINT` has 65,536; both fit in a test that runs in seconds. [To write from `coverage.json`'s
`verified` field at the freeze: how many coverage rows per type are checked over every value, how
many by a proof, how many by sampling.]

![How each coverage row is verified, per type](figures/svg/fig72-verification-by-type.svg)

*Figure 3. The coverage rows of each type by how each is verified: every input tried, proved by a
solver, held by the differential suites alone, or owed to a later row.*

## Floating point, where exhaustion stops

`DOUBLE` has 2^64 inputs, so nothing tries them all. Three things hold the floating pairs instead.

The **edges** are listed and always run: NaN and its many bit patterns, both zeros, the
subnormals, the largest finite values, and the halfway points where rounding direction matters.
The **fuzzers** generate expressions, not only values: one builds random expression trees inside
the compiler, the other writes random SQL and runs it through Spark with and without Varka. Both
compare every row, every null and every error.

The **math functions** are exact by default. Where Spark calls `java.lang.Math`, the kernel calls
the same method per lane, so the bits are Java's own. Faster vector ports of the fdlibm algorithms
exist behind flags, each held bit for bit to Java's reference library over millions of inputs, and
a port becomes the default only on a host where it is measured faster.

![The floating casts and how each is held](figures/svg/fig73-floating-casts.svg)

*Figure 4. The 30 legal casts with `FLOAT` or `DOUBLE` at either end: every input tried where the
source has 32 bits or fewer, sampled at the edges and fuzzed where it is a `DOUBLE`, or a 64-bit
integer or decimal rounding to floating point.*

## What stays Spark's, and why

226 pairs do not fuse. None of them fails silently: a kernel that cannot answer a query
**declines**, Spark's own code runs, and the plan records why. The reasons fall into a few
classes:

* **Later work.** A function whose lowering is planned and not built yet, such as an interval
  divided by a fraction.
* **A declined band.** Shapes the kernel could compute but where a measurement showed it would be
  slower than Spark's row path, such as 128-bit decimals on hosts with only two 64-bit lanes.
* **A decision.** Cases where matching Spark exactly would need a choice the project has not made,
  such as a decimal division whose result scale differs between Spark versions.

![The unfused pairs by reason class](figures/svg/fig74-unfused-by-reason.svg)

*Figure 5. The 224 pairs that do not fuse, by the class of their reason: one form of the type
fuses and the other does not, or the pair is owed to a named row.*

Every one of those reasons is in the support table, generated from the same census, so a reader
can look up any function and type and see whether it fuses and, if not, why not.

## How these were measured

The census is a committed file, regenerated from Spark's function registry and Varka's coverage
rows. A check fails the build when the file is stale. The cast matrix, its proofs and the coverage
rows are committed beside it. Every number in this post is read from those files by the scripts
that draw the figures. [The closing section's links, provenance and the reading pointers (Goldberg;
the Handbook of Floating-Point Arithmetic) are written at the freeze.]
