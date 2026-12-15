# Our vector kernel lost to Spark's row loop

We compiled a query people really run, the great-circle distance between two points, into a
Vector API kernel that does the arithmetic eight rows at a time. On a 512-bit AMD EPYC it took
about one and a half times as long per row as the Java that Spark's own whole-stage codegen
writes for the same query, and gave the same bits on every row. This post is about why, what
fixed it, and how much of the query is still waiting on the library calls.

> **In short**
>
> The haversine distance has five `Math` calls a row and little else. Our first kernel ran those
> calls one lane after another, each waiting for the last, and lost to Spark's row loop on every
> x86 host we tried, by more on wider vectors. Reading each lane from the untouched source vector
> breaks the wait and leaves the bits alone. What remains is the `sin` and `cos` calls: a hand
> arm with them as scalar loops runs about twice as fast as stock Spark, and only an exact vector
> `sin` and `cos` would take them into the kernel.

## A query people really run

The haversine formula gives the distance in kilometres between two latitude and longitude pairs.
A Spark developer writes it like this:

```scala
val s1 = sin((col("lat2") - col("lat1")) / 2)
val s2 = sin((col("lon2") - col("lon1")) / 2)
val a  = s1 * s1 + cos(col("lat1")) * cos(col("lat2")) * s2 * s2
df.select((lit(2 * 6371.0) * atan2(sqrt(a), sqrt(lit(1.0) - a))).as("km"))
```

Four `DOUBLE` columns in radians, 6371 the Earth's mean radius in kilometres, and `2 * R` folded
to one literal by the optimizer. Drawn as a tree, it has five library calls and the arithmetic
around them (Figure 1).

![The query as a tree](figures/svg/fig82-the-query-as-a-tree.svg)

*Figure 1. The haversine tree. Blue nodes are arithmetic and `sqrt`, which a vector does eight
rows at a time; orange nodes are `Math` calls: two `sin`, two `cos` and one `atan2` a row.*

## What stock Spark writes

Here is what Spark's whole-stage codegen writes for it, trimmed to the lines that matter. The
shared `sin` is computed once, in a helper, and the rest is a loop body over one row:

```java
project_value_27 = project_expr_2_0 - project_expr_0_0;           // lat2 - lat1
project_value_26 = (double)(project_value_27 / 2.0D);
project_value_25 = java.lang.Math.sin(project_value_26);          // s1, shared
...
project_value_38 = project_subExprValue_0 * project_subExprValue_0;   // s1 * s1
project_value_42 = java.lang.Math.cos(project_expr_0_0);          // cos(lat1)
project_value_44 = java.lang.Math.cos(project_expr_2_0);          // cos(lat2)
project_value_41 = project_value_42 * project_value_44;
...
project_value_49 = java.lang.Math.sqrt(project_subExprValue_2);   // sqrt(a)
project_value_50 = java.lang.Math.sqrt(project_value_51);         // sqrt(1 - a)
project_value_48 = java.lang.Math.atan2(project_value_49 + 0.0, project_value_50 + 0.0);
```

One row at a time, five calls to `Math` (`s2` is a second `sin` of the same shape). On x86 the JVM runs `sin` and `cos` as Intel's library
stubs, and the calls do not depend on each other across rows, so the core overlaps them. It takes
about 59 ns a row on the EPYC 9V45 and about 90 ns on the EPYC 7763.

## Our first kernel was slower

We compiled the same tree into a Vector API kernel: the arithmetic and `sqrt` as vector
operations, the five calls as `Math` calls inside the kernel, one for each lane. Every row of
the output matched stock Spark's bits. It was slower on every x86 host, and by more as the
vectors got wider (Figure 2).

![First kernel against stock Spark](figures/svg/fig83-three-forms-by-host.svg)

*Figure 2. Time per row over stock Spark's, for the kernel with `atan2` as a call and with
`atan2` as an inline fdlibm port, on the four committed hosts, world-wide pairs of points.*

On the 7763, at four lanes, the kernel took about a fifth longer than stock. On the 9V45 it took
about a third longer at four lanes and about one and a half times as long at eight. On the Arm
Neoverse N2, at two lanes, it was level. Moving `atan2` into the kernel as a port helped, since
it removed one call a lane, but did not change the order.

## Why: the calls waited for each other

The kernel keeps four or eight rows in one vector and calls `Math.sin` once for each lane. To do
it, it read lane k out of the vector, called, and inserted the result back into that same vector.
Lane k + 1 was then read from the vector lane k had just been inserted into, so each call's
argument waited on the previous call's result, through an extract, an insert and a spill. Five
calls a row, but the calls of one vector ran strictly one after another. Stock Spark's calls
are independent across rows and the out-of-order core overlaps them (Figure 3).

![Chained and independent lanes](figures/svg/fig84-chained-and-independent-lanes.svg)

*Figure 3. Four per-lane calls: before the fix each read waits on the previous insert, after it
every read comes from the untouched source vector.*

The call count is five a row in both, the stubs are the same, there is no allocation. A probe on
a laptop showed the rest: the chained form ran 1.4 to 1.8 times as long as a scalar loop at four lanes,
the same code with independent reads 0.85 to 1.1. The wait grows with the lane count, which is
the trend Figure 2 shows. The laptop's noise is about 25 percent, so read these as ratios of a
mechanism, not as results.

## The fix

Here is the loop of the kernel for `sin(x)` at four lanes after the change, as `javap` prints it,
trimmed to two of the four lanes. The vector loaded from memory stays on the stack for the whole
loop, and each `lane` call reads from it:

```
fromMemorySegment            // v: the loaded vector, kept
dup                          // the result starts as a copy of v
dup2; pop                    // v is on top again
iconst_0; DoubleVector.lane  // read lane 0 of v
Math.sin
iconst_0; dup_x2; pop
DoubleVector.withLane        // insert into the result
dup2; pop                    // v again, not the result
iconst_1; DoubleVector.lane  // lane 1 is read from v too
Math.sin
...
```

The emitter now keeps the source vector, reads each lane from it, and inserts the results into a
separate result vector (the listing below is the loop after the change; Figure 3 draws the form
before it). The bits do not change, since each lane still calls the same function on
the same value. What it buys on the hosts of Figure 2 is [OWED: haversine runs after the fix,
EPYC 7763 run 49459922388, EPYC 9V45 at 512 bits run 49459926992 and at 256 bits run
49459931218; no committed run is after the fix]. On the laptop the kernel went from slower than
stock to faster, a mechanism reading.

## What is left

Before building more, we timed what each next step could reach (Figure 4).

![How far each fix could go](figures/svg/fig85-how-far-each-fix-could-go.svg)

*Figure 4. Time per row of each arm on the EPYC 7763, the world-wide class, slowest to fastest,
before the fix above. Blue arms give stock Spark's bits on every row; red arms do not.*

Two arms stay exact. A vector `atan2` with the `sin` and `cos` calls as scalar loops runs about
one and a half times as fast as stock, and a scalar strip, in which the vector parts write the
calls' arguments to a buffer and tight scalar loops of `Math` run over them, about one and
three quarters as fast. On the 9V45 at 512 bits the strip is about twice as fast. Both are
written by hand in the benchmark, so they bound a fix; they are not the kernel.

The last rung is the Vector API's own `sin`, `cos` and `atan2`: about four times as fast on the
7763, and one row in seven differs from Spark's answer, by up to two units in the last place. It
shows the size of the prize and that it is not free.

The calls that stay are `sin` and `cos`. On x86 they are Intel's library stubs, so an exact
vector form has to reproduce their bits operation by operation, from the BSD-licensed copy of
the same library; nobody has built it yet, and what it would buy is [OWED: a committed run of
the port, which does not exist]. It would match x86's bits and leave Arm's own `Math` to the
per-lane call.

## How these were measured

Each number is the `Per Row(ns)` column of a committed `VarkaHaversineBenchmark` results file
(`sql/catalyst/benchmarks/VarkaHaversineBenchmark-jdk25-runner-*`), JDK 25 on GitHub-hosted
runners: an AMD EPYC 7763 (four lanes), an EPYC 9V45 at 512 and, with `-XX:MaxVectorSize=32`, at
256 bits, and a Neoverse N2 (two lanes). 512 passes over 8,192 rows per class; every kernel and
every exact arm is checked against stock Spark's raw bits before timing. Stock Spark is
`UnsafeProjection` over the same Catalyst tree in the same build, calling `Math`. Figure 4 is
the `-ceilings` file of the 7763. All of these runs predate the fix above; those after it are
dispatched on master after it merged and are the markers owed. The diagnosis and the laptop
probe are in `results/VARKA-789-chained-lane-calls.md`. The kernel excerpt is `javap -c -p` of
the class the emitter writes for `sin(x)` over a `DOUBLE` column at 256 bits, from the checkout of
the fix (`VarkaEmitDump`, the tool behind `dev/varka_emit.sh`), its `loopDense0` method, trimmed. Spark's generated code is printed by
`debugCodegen()` for the DataFrame query above, over a Parquet file, on a vanilla Spark
build (`spark-catalyst_2.13-5.0.0-SNAPSHOT.jar`, `d95f1e070bc`) with the Parquet columns nullable, which is why the real code also tests each
column for null; the excerpt drops those tests.
