# Our vector kernel lost to Spark's row loop, then won

We compiled a query people really run, the great-circle distance between two points, into a
Vector API kernel that does the arithmetic eight rows at a time. On a 512-bit AMD EPYC it took
about one and a half times as long per row as the Java that Spark itself generates for the same
query, with the same bits on every row. Two changes in how the kernel makes its library calls
turned that around: it now takes a little over half of Spark's time, still with Spark's bits.
This post is about why it lost and what the changes were.

> **In short**
>
> The haversine distance has five `Math` calls a row and little else. Our first kernel made them
> one lane after another, each waiting for the last, and lost to Spark's own generated code on
> every x86 host, by 1.45 times at eight lanes. Reading each lane from the untouched source
> vector breaks the wait and leaves the bits alone: the kernel became about 1.45 times faster
> than Spark on an EPYC 7763 and about 1.55 times faster on an EPYC 9V45. Moving the calls out
> of the vector loop into scalar loops of their own, the `stripCalls` option, with `atan2`
> inline, takes it to 1.76 times on the 7763 and 1.91 times on the 9V45 at 512 bits, level there
> with a hand-written loop of the same calls. What is left is `sin` and `cos` themselves, and
> only an exact vector form of them would go further.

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
the core overlaps them. It takes about 90 ns a row on the EPYC 7763 and 56 to 70 ns on the EPYC
9V45, whose runners differ from run to run, so every comparison below is within one run.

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

## The first fix: read every lane from the source

The emitter now keeps the source vector, reads each lane from it, and inserts the results into a
separate result vector, so no call waits on another:

```java
r = r.withLane(k, Math.sin(v.lane(k)));   // after: r starts as v
```

*The Java equivalent of the emitted bytecode, for each lane k.* The bits do not change, since
each lane still calls the same function on the same value (Figure 3).

![Varka's kernel against stock Spark](figures/svg/fig83-three-forms-by-host.svg)

*Figure 3. Time a row of Varka's kernel, `atan2` a per-lane call, over stock Spark's, before and
after the change, for points anywhere on Earth. The 8-lane host went from 1.45 times Spark's time
(86 ns against 59) to 0.64 times (37 ns against 58); the 7763 from 1.18 (106 against 90) to 0.69 (62
against 90); the two-lane Arm host, a Neoverse N2 both times, from 0.95 (80 against 84) to 0.89 (75
against 84).*

The kernel is now faster than Spark's own code on both EPYC hosts, at every width we ran: about
1.45 times on the 7763, about 1.4 times on the 9V45 at 256 bits and about 1.55 times at 512 bits.
With `atan2` inline as well, which Varka now does by default, it reaches about 1.5 times on the
7763 and 1.8 times on the 9V45 at 512 bits. The same change moved the per-lane `tanh` and `sinh`
rows of the hyperbolic benchmark: `tanh` on ordinary data from 25.6 to 14.2 ns on the 7763 and
from 21.8 to 8.5 on the 9V45.

On the Arm host, a Neoverse N2 at two lanes, the change moves less: the kernel took 0.95 of
Spark's time before and 0.89 after, and with `atan2` inline 0.84 before and 0.83 after. Two lanes
leave a chain of at most two calls to wait on, so there is little to unchain.

## The second fix: calls in loops of their own

After the first fix the calls no longer wait for each other, but they still sit inside the
vector loop, and each one still costs an extract, an insert, and spills of the vectors live
across it. Our emitter's `stripCalls` option takes them out. For a chunk of rows, the vector code writes
each call's argument to a buffer, a tight scalar loop of `Math.sin` or `Math.cos` runs over the
buffer, and the vector code that needs the results loads them back; a call whose argument holds
another call waits one stage more. The calls in such a loop are independent, as in Spark's row
loop, the arithmetic around them stays vector work, and each row still calls the same function
on the same value, so the bits do not change (Table 1).

| ns a row, world (times as fast as Spark) | Spark | kernel | `atan2` inline | `stripCalls` | `stripCalls`, `atan2` inline |
|---|---|---|---|---|---|
| EPYC 7763 | 90.2 | 62.2 (1.45) | 61.2 (1.47) | 57.9 (1.56) | 51.3 (1.76) |
| EPYC 9V45, 256-bit | 57.2 | 39.9 (1.43) | 34.1 (1.68) | 30.6 (1.87) | 31.6 (1.81) |
| EPYC 9V45, 512-bit | 69.5 | 45.1 (1.54) | 39.1 (1.78) | 36.8 (1.89) | 36.4 (1.91) |
| Neoverse N2 | 84.1 | 75.3 (1.12) | 69.9 (1.20) | 65.7 (1.28) | not run |

*Table 1. Each row is one run, every column from it. The Neoverse N2 row is an earlier run, from
before the strip took kernels with a condition, which `atan2`'s inline form has.*

The strip is the fastest exact kernel on every host. On the 9V45 at 512 bits it is level with a
hand-written loop of the same calls over a buffer, 36.4 ns against 36.2, so the emitter gets what
the form can give; on the 7763 it is within 3 ns of it, 51.3 against 48.5.

## What is left

![How far each fix went](figures/svg/fig85-how-far-each-fix-could-go.svg)

*Figure 4. Time a row on the EPYC 7763 for points anywhere on Earth, every bar but the first from
one run. Blue arms give Spark's bits on every row; the red one does not.*

The calls that stay are `sin` and `cos` (Figure 4). A hand-written kernel with the Vector API's
own `sin`, `cos` and `atan2` runs about four times as fast as Spark on the 7763 and eleven times
on the 9V45 at 512 bits, but one row in seven differs from Spark's answer, by up to two units in
the last place on the 7763 and six on the 9V45. On x86 Spark's `sin` and `cos` are Intel's
library stubs, so an exact vector form has to reproduce their bits operation by operation, from
the BSD-licensed copy of the same library; that port is what we are building now. A dependency
through one vector serialises scalar calls that would otherwise overlap; loops of their own win
most of the rest back, and an exact vector `sin` and `cos` is the prize that remains.

## How these were measured

Each number is the `Per Row(ns)` column of a committed `VarkaHaversineBenchmark` results file
(`sql/catalyst/benchmarks/VarkaHaversineBenchmark-jdk25-runner-*`), JDK 25 on GitHub-hosted
runners: an AMD EPYC 7763 (four lanes), an EPYC 9V45 at 512 and, with `-XX:MaxVectorSize=32`, at
256 bits, and an Arm Neoverse (two lanes). 512 passes over 8,192 rows per class; every kernel and
every exact variant is checked against Spark's raw bits before timing. Two 9V45 runners can
differ by a fifth, Spark's code included, so every ratio here is within one run. The runs before
the change are runs 49104401035 (7763), 49104424465 (9V45, 512 bits), 49104443857 (9V45, 256
bits) and 49104464754 (Neoverse N2), all on commit `7497070cc52`; the runs after it are
49459922388, 49459926992 and 49459931218, on master after the change merged (`d4ea0ffd732`), and
49664821704 (the Neoverse N2, on a later master, `af301c3a42f`); a Neoverse V3 run of the same
class (49466540178) is committed as `arm-2` and not used. Table 1 and Figure 4 are runs
49860826986 (7763), 49915482553 (9V45, 256 bits) and 49906255482 (9V45, 512 bits), of the pull
request that let the strip take a kernel with a condition (`8bf94850b76` for the 7763,
`76865295e64` for the 9V45), and run 49674702780 (Neoverse N2) of the pull request that added
`stripCalls`. The hyperbolic rows are `VarkaHyperbolicPortBenchmark` runs 49459935481 (7763) and
49459940483 (9V45) against its earlier files. Figure 4's before bar is the earlier run.

The baseline is Spark's `UnsafeProjection` over the same Catalyst tree in the same build, which
is the Java Spark generates for a projection and calls `Math`. The code excerpt above is
different: it is the `debugCodegen()` output of the same expression, read from a Parquet file, on
a separate vanilla Spark 5.0.0-SNAPSHOT build (`spark-catalyst_2.13-5.0.0-SNAPSHOT.jar`, checkout
`d95f1e070bc`), not the benchmarked build; the real code also tests each column for null, and
the excerpt drops those tests. The two-line Java equivalents are the change to the emitter's
per-lane call (`emitMathLaneCall`) written as the Java it makes, checked against `javap -c -p`
of the class the emitter writes for `sin(x)` over a `DOUBLE` column at 256 bits. The laptop probe
is in `results/VARKA-789-chained-lane-calls.md`.

[OWED: `stripCalls` turns on by default with #2241; the post then calls the strip the default.
After #2241, whose plane layout changes the strip's timing, a rerun of the three EPYC hosts for
Table 1 and Figure 4, and a Neoverse N2 run of the strip with `atan2` inline.]
