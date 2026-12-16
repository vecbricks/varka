# Our vector kernel lost to Spark's row loop, then won

We compiled a query people really run, the great-circle distance between two points, into a
Vector API kernel that does the arithmetic eight rows at a time. On a 512-bit AMD EPYC it took
about one and a half times as long per row as the Java that Spark itself generates for the same
query, with the same bits on every row. One change in how the kernel reads its lanes turned that
around: it now takes about two thirds of Spark's time. This post is about why it lost and what
the change was.

> **In short**
>
> The haversine distance has five `Math` calls a row and little else. Our first kernel made them
> one lane after another, each waiting for the last, and lost to Spark's own generated code on
> every x86 host, by 1.45 times at eight lanes. Reading each lane from the untouched source
> vector breaks the wait and leaves the bits alone: the kernel is now about 1.45 times faster
> than Spark on an EPYC 7763 and about 1.55 times faster on an EPYC 9V45. What is left is the
> `sin` and `cos` calls; the `stripCalls` option moves them into loops of their own and reaches
> 1.65 times on the 7763 and 1.87 times on the 9V45 at 512 bits with the same bits, and only an exact vector `sin` and `cos`
> would take them into the kernel.

## A query people really run

The haversine formula gives the distance in kilometres between two latitude and longitude pairs.
A Spark developer writes it as SQL,

```sql
SELECT 2 * 6371.0 * atan2(sqrt(a), sqrt(1 - a)) AS km FROM (
  SELECT s1 * s1 + cos(lat1) * cos(lat2) * s2 * s2 AS a FROM (
    SELECT lat1, lat2, sin((lat2 - lat1) / 2) AS s1, sin((lon2 - lon1) / 2) AS s2
    FROM points))
```

or as a DataFrame:

```scala
val s1 = sin((col("lat2") - col("lat1")) / 2)
val s2 = sin((col("lon2") - col("lon1")) / 2)
val a  = s1 * s1 + cos(col("lat1")) * cos(col("lat2")) * s2 * s2
df.select((lit(2 * 6371.0) * atan2(sqrt(a), sqrt(lit(1.0) - a))).as("km"))
```

Four `DOUBLE` columns in radians, 6371 the Earth's mean radius in kilometres. The optimizer
folds `2 * 6371.0` to one literal. The tree has five library calls and the arithmetic around
them (Figure 1).

![The query as a tree](figures/svg/fig82-the-query-as-a-tree.svg)

*Figure 1. The haversine tree. Blue nodes are arithmetic and `sqrt`, which a vector does eight
rows at a time; orange nodes are `Math` calls: two `sin`, two `cos` and one `atan2` a row.*

## What Spark's own code does

Spark generates Java for the projection and runs it one row at a time. Trimmed to the lines that
matter, with the comments ours:

```java
// s1 = sin((lat2 - lat1) / 2), computed once and shared
project_value_27 = project_expr_2_0 - project_expr_0_0;
project_value_26 = (double)(project_value_27 / 2.0D);
project_value_25 = java.lang.Math.sin(project_value_26);
...
// s1 * s1, cos(lat1) * cos(lat2)
project_value_38 = project_subExprValue_0 * project_subExprValue_0;
project_value_42 = java.lang.Math.cos(project_expr_0_0);
project_value_44 = java.lang.Math.cos(project_expr_2_0);
project_value_41 = project_value_42 * project_value_44;
...
// the three calls that finish the row
project_value_49 = java.lang.Math.sqrt(project_subExprValue_2);
project_value_50 = java.lang.Math.sqrt(project_value_51);
project_value_48 = java.lang.Math.atan2(
    project_value_49 + 0.0, project_value_50 + 0.0);
```

Five calls to `Math` a row (`s2` is a second `sin` of the same shape). On x86 the JVM runs `sin`
and `cos` as Intel's library stubs, and the calls do not depend on each other across rows, so
the core overlaps them. It takes about 58 ns a row on the EPYC 9V45 and 90 ns on the EPYC 7763.

## Our first kernel was slower

We compiled the same tree into a Vector API kernel: the arithmetic and `sqrt` as vector
operations, the five calls as `Math` calls inside the kernel, one for each lane. Every row of
the output matched Spark's bits. It was slower on every x86 host, and by more as the vectors got
wider. On the 7763, at four lanes, it took about a fifth longer than Spark. On the 9V45 it took
about a third longer at four lanes and about one and a half times as long at eight. On the Arm
Neoverse N2, at two lanes, it was level. Moving `atan2` into the kernel as an inline fdlibm
version helped, since it removed one call a lane, but did not turn the loss around.

The trend with lane count is the clue.

## Why: the calls waited for each other

The kernel keeps four or eight rows in one vector and calls `Math.sin` once for each lane. To
do it, it read lane k out of the vector, called, and inserted the result back into that same
vector. In Java, for each lane k, the emitted loop did the equivalent of:

```java
v = v.withLane(k, Math.sin(v.lane(k)));   // before
```

so lane k + 1 was read from the vector lane k had just been inserted into. Each call's argument
waited on the previous call's result, through an extract, an insert and a spill. The calls of one
vector ran strictly one after another, while Spark's calls are independent across rows and the
out-of-order core overlaps them (Figure 2).

![Chained and independent lanes](figures/svg/fig84-chained-and-independent-lanes.svg)

*Figure 2. Four per-lane calls: before the fix each read waits on the previous insert, after it
every read comes from the untouched source vector.*

The call count is five a row in both, the stubs are the same and there is no allocation. A probe
on a laptop showed the rest: the chained form ran 1.4 to 1.8 times as long as a plain loop of the
calls at four lanes, the same code with independent reads 0.85 to 1.1. The wait grows with the
lane count, which is the trend above. The laptop's noise is about 25 percent, so read these as
ratios of a mechanism, not as results.

## The fix

The emitter now keeps the source vector, reads each lane from it, and inserts the results into a
separate result vector, so no call waits on another:

```java
r = r.withLane(k, Math.sin(v.lane(k)));   // after: r starts as v
```

*The Java equivalent of the emitted bytecode, for each lane k.* The bits do not change, since
each lane still calls the same function on the same value (Figure 3).

![Varka's kernel against stock Spark](figures/svg/fig83-three-forms-by-host.svg)

*Figure 3. Time a row of Varka's default kernel over stock Spark's, before and after the change,
for points anywhere on Earth. The 8-lane host went from 1.45 times Spark's time (86 ns against
59) to 0.64 times (37 ns against 58); the 7763 from 1.18 (106 against 90) to 0.69 (62 against
90); the two-lane Arm host, a Neoverse N2 both times, from 0.95 (80 against 84) to 0.89 (75
against 84).*

The kernel is now faster than Spark's own code on both EPYC hosts, at every width we ran: about
1.45 times on the 7763, about 1.4 times on the 9V45 at 256 bits and about 1.55 times at 512 bits.
With `atan2` inline as well it reaches about 1.5 times on the 7763 and 1.8 times on the 9V45 at
512 bits. The same change moved the per-lane `tanh` and `sinh` rows of the hyperbolic benchmark:
`tanh` on ordinary data from 25.6 to 14.2 ns on the 7763 and from 21.8 to 8.5 on the 9V45.

On the Arm host, a Neoverse N2 at two lanes, the change moves less: the kernel took 0.95 of
Spark's time before and 0.89 after, and with `atan2` inline 0.84 before and 0.83 after. Two lanes
leave a chain of at most two calls to wait on, so there is little to unchain.

## What is left

Before building more, we timed what each next step could reach (Figure 4).

![What is left](figures/svg/fig85-how-far-each-fix-could-go.svg)

*Figure 4. Time a row on the EPYC 7763 for points anywhere on Earth. Blue arms give Spark's bits
on every row; the red one does not. The `stripCalls` arm is from its own run (Table 1), so its
Spark reads 88.0 ns there against 90.0 here.*

Two arms bound a fix. The Vector API's own `sin`, `cos` and `atan2` are about four times as fast
on the 7763, but one row in seven differs from Spark's answer, by up to two units in the last
place. The other keeps the bits: the vector parts write the calls' arguments to a buffer and tight
scalar loops of `Math` run over them, so the calls overlap again. Our emitter now has that form
as an option, `stripCalls`, and it answers Spark's bits on every row (the table).

| ns a row, world (times as fast as Spark) | Spark | kernel | atan2 inline | `stripCalls` |
|---|---|---|---|---|
| EPYC 7763 | 88.0 | 62.0 (1.42) | 61.1 (1.44) | 53.2 (1.65) |
| EPYC 9V45, 256-bit | 69.4 | 47.7 (1.45) | 42.2 (1.64) | 37.9 (1.83) |
| EPYC 9V45, 512-bit | 55.9 | 36.3 (1.54) | 31.1 (1.80) | 29.9 (1.87) |
| Neoverse N2 | 84.1 | 75.3 (1.12) | 69.9 (1.20) | 65.7 (1.28) |

*Table 1. The strip runs are separate runs from Figure 3's, so the kernel column differs a little
from it. `stripCalls` with `atan2` inline is not built yet.*

The calls that stay are `sin` and `cos`. On x86 they are Intel's library stubs, so an exact
vector form has to reproduce their bits operation by operation, from the BSD-licensed copy of
the same library; it is future work. A dependency through one vector serialises scalar calls
that would otherwise overlap, and the prize that remains is an exact vector `sin` and `cos`.

## How these were measured

Each number is the `Per Row(ns)` column of a committed `VarkaHaversineBenchmark` results file
(`sql/catalyst/benchmarks/VarkaHaversineBenchmark-jdk25-runner-*`), JDK 25 on GitHub-hosted
runners: an AMD EPYC 7763 (four lanes), an EPYC 9V45 at 512 and, with `-XX:MaxVectorSize=32`, at
256 bits, and an Arm Neoverse (two lanes). 512 passes over 8,192 rows per class; every kernel and
every exact variant is checked against Spark's raw bits before timing. The runs before the change
are runs 49104401035 (7763), 49104424465 (9V45, 512 bits), 49104443857 (9V45, 256 bits) and
49104464754 (Neoverse N2), all on commit `7497070cc52`, before the change; the runs after it are
49459922388, 49459926992, 49459931218 and 49664821704 (Arm, a Neoverse N2, on a later master, `af301c3a42f`), on
master after the change merged (`d4ea0ffd732`); a Neoverse V3 run of the same class
(49466540178) is committed as `arm-2` and not used. Table 1 is runs 49777757884 (7763), 49674696970 (9V45, 256 bits), 49744687363 (9V45, 512 bits) and 49674702780
(Neoverse N2), all of the pull request that added `stripCalls`. The
hyperbolic rows are `VarkaHyperbolicPortBenchmark` runs 49459935481 (7763) and 49459940483 (9V45)
against its earlier files. Figure 4 is the 7763's run after the change, whose extra variants come
from the same class; its before bar is the earlier run.

The baseline is Spark's `UnsafeProjection` over the same Catalyst tree in the same build, which
is the Java Spark generates for a projection and calls `Math`. The code excerpt above is
different: it is the `debugCodegen()` output of the same expression, read from a Parquet file, on
a separate vanilla Spark 5.0.0-SNAPSHOT build (`spark-catalyst_2.13-5.0.0-SNAPSHOT.jar`, checkout
`d95f1e070bc`), not the benchmarked build; the real code also tests each column for null, and
the excerpt drops those tests. The two-line Java equivalents are the change to the emitter's
per-lane call (`emitMathLaneCall`) written as the Java it makes, checked against `javap -c -p`
of the class the emitter writes for `sin(x)` over a `DOUBLE` column at 256 bits. The laptop probe
is in `results/VARKA-789-chained-lane-calls.md`.
