# Faster Spark math with the same answers: why our SIMD code lost first

We compiled a query people really run, the great-circle distance between two points, into SIMD
code that works on several rows at once. The first version was slower than the plain Java that
Spark generates for the same query. Two changes in how it calls `Math.sin` and its relatives
turned that around: about 1.8 times as fast as Spark, with exactly Spark's bits on every row. A
third, a vector `sin` and `cos` that gives the same answers, bit for bit, as Java's `Math`, aims
at more (OWED: still being measured; see the end).

![The journey](figures/svg/fig88-the-journey.svg)

*Figure 1. Varka's haversine code started slower than Spark's and, after two fixes, ran about 1.8
times as fast, with Spark's bits on every row.*

These numbers are the projection step alone: Spark's generated `UnsafeProjection` against
Varka's compiled loop for the same tree, in the same build, per row. They are not a whole job; a
stage that spends its time in such a projection gains in proportion, and a stage that waits on
a shuffle or on the disk does not.

Varka is our fork of Apache Spark that compiles SQL expressions into Java Vector API code
([vecbricks/varka](https://github.com/vecbricks/varka)). Its rule is that a query returns the same
bits with Varka as without it.

> **In short**
>
> - The query is five `Math` calls a row and a little arithmetic around them, and the numbers
>   cover that projection only.
> - Our first vector code lost to Spark's because each `Math` call waited for the one before it.
> - Two fixes, keeping the calls independent and giving them loops of their own, made it about
>   1.8 times as fast as Spark on two AMD EPYC servers, with Spark's answers.
> - The JDK's own vector `sin` and `cos` would be four to eleven times as fast but change one row
>   in seven. Our vector version of the exact routines keeps Spark's bits: 2.0 to 2.4 times as fast (OWED).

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

Four `DOUBLE` columns in radians, 6371 the Earth's mean radius in kilometres. In `explain()` the
whole computation is one `Project` node. That node is the part Varka replaces; the scan, the
filter and the exchange are Spark's as before (Figure 2).

![Where it runs](figures/svg/fig89-where-it-runs.svg)

*Figure 2. Varka replaces the `Project` node of the plan and nothing else.*

The optimizer folds `2 * 6371.0` to one literal. The tree has five library calls and the
arithmetic around them (Figure 3).

![The query as a tree](figures/svg/fig82-the-query-as-a-tree.svg)

*Figure 3. The haversine tree has five `Math` calls (orange) in arithmetic and `sqrt` that vector
instructions handle several rows at a time (blue).*

## What Spark's own code does

Spark generates Java for the projection and runs it one row at a time. Trimmed to the five calls,
from `debugCodegen()`:

```java
project_value_25 = java.lang.Math.sin(project_value_26);   // sin((lat2 - lat1) / 2)
...
project_value_42 = java.lang.Math.cos(project_expr_0_0);   // cos(lat1)
project_value_44 = java.lang.Math.cos(project_expr_2_0);   // cos(lat2)
...
project_value_48 = java.lang.Math.atan2(project_value_49 + 0.0, project_value_50 + 0.0);
```

The fifth call is the second `sin`. On x86 the JVM runs `sin` and
`cos` as Intel's hand-tuned library routines. The calls of one row do not depend on the next row's,
so the CPU overlaps consecutive calls. That overlap
is what Spark's loop has going for it.

## Our first kernel was slower

We compiled the same tree into a *kernel*: the compiled loop that runs a whole projection over a
batch of rows. It is written with the Java Vector API and handles several rows per step, one row
in each *lane*, a row's seat in a vector register. A 256-bit register holds four `DOUBLE` lanes, a
512-bit one eight, and a 128-bit Arm one two. The arithmetic and `sqrt` became vector instructions.
Java has no vector `sin` that returns `Math.sin`'s bits, so the five calls stayed `Math` calls
inside the kernel, one for each lane (Figure 4). Every row matched Spark's bits.

![Rows and lanes](figures/svg/fig90-rows-and-lanes.svg)

*Figure 4. Spark's loop takes one row at a time; the kernel holds four or eight rows in the lanes
of one register, but a `Math` call takes one lane out at a time.*

It was slower than Spark on both x86 servers, a 256-bit AVX2 server (AMD EPYC 7763) and a 512-bit
AVX-512 server (AMD EPYC 9V45), and more so as the vectors got wider. On an Arm server (Neoverse
N2, 128-bit) it was level. Porting `atan2` to vector code, with the same
bits, removes one call a lane. The trend with the width is the
clue.

## Why: the calls waited for each other

The kernel read lane k out of the vector, called `Math.sin`, and inserted the result back into the
same vector. So lane k + 1 was read from the vector that lane k's result had just been written
into. Each call's argument waited for the previous call's result, because the value had to leave
the vector register, pass through memory and come back. The calls of one vector ran strictly one after another, while
Spark's calls are independent and the CPU overlaps them (Figure 5).

![Chained and independent lanes](figures/svg/fig84-chained-and-independent-lanes.svg)

*Figure 5. Before the fix each per-lane call waits on the previous insert; after it, every read
comes from the untouched source vector.*

It was not the number of calls (five a row in both), the library (the same routines) or memory
allocation (none). A laptop probe showed the chain: at four lanes a plain loop of the same calls
was 1.4 to 1.8 times as fast as the chained form, and independent reads matched the plain loop.
Wider vectors make longer chains, which is the trend above.
Laptop timings are noisy, so they show the mechanism only.

## The first fix: read every lane from the source

Our code generator now keeps the source vector, reads each lane from it, and writes the results
into a separate vector, so no call waits for another. The bits do not change, since each lane still
calls the same function on the same value (Figure 6).

![Varka's kernel against stock Spark](figures/svg/fig83-three-forms-by-host.svg)

*Figure 6. The first fix turned a loss into a win of about 1.5 times as fast as Spark on both EPYC
servers and a small one on the Arm server, for points anywhere on Earth.*

Each comparison is within one run, and runs differ: Spark's own time moves a little between
figures (for example 106 against 90 ns a row on the 7763).

The fix is not haversine's alone: every per-lane call gets it. On the two-lane Arm server it moves
less, because a two-lane vector has a chain of at most two calls, so there is little to unchain.

## The second fix: calls in loops of their own

After the first fix the calls no longer wait for each other, but each still sits inside the
vector loop. A call may overwrite the CPU's vector registers, so before every call the kernel
must copy the vectors it still needs to memory and read them back after, besides taking the argument out of its
lane and putting the result back in. Spark's row loop pays none of that.

The second fix splits the loop. For each chunk of rows, vector code computes every call's
argument and stores it in a buffer; a plain scalar loop runs `Math.sin` or `Math.cos` down the
buffer, independent calls back to back, as in Spark's own row loop; and vector code picks the
results up and finishes the rows (Figure 7). Each row still calls the same function on the same
value, so the bits do not change. A call whose argument needs another call's result, like `atan2`
when it is a call, waits for a second round. This form is Varka's default.

![Calls in loops of their own](figures/svg/fig91-calls-in-loops-of-their-own.svg)

*Figure 7. The second fix runs the `Math` calls in a tight loop of their own, between two vector
loops.*

![Two fixes, server by server](figures/svg/fig86-two-fixes-by-host.svg)

*Figure 8. Both fixes together reach about 1.8 times as fast as Spark on both EPYC servers and
about 1.3 on the Arm server.*

With both fixes Varka is about 1.8 times as fast as Spark on the 7763 and 1.8 to 1.9 on the 9V45.
These numbers have `atan2` in vector code, Varka's default; the second fix alone gives 1.56 on
the 7763 (Table 1). As a target we wrote plain Java loops of the same `Math` calls. Against them the generated form is within 7 percent on the 9V45;
on the 7763 they take 48.5 ns a row against its 51.3.

## The third step: Math's own sin and cos in vector code

What is left is the four `sin` and `cos` calls a row, still scalar. The Vector API has its own
vector `sin`, `cos` and `atan2`, and a hand-written kernel using them runs about four times as fast
as Spark on the 7763 and eleven times on the 9V45 at 512 bits. But they are different functions:
one row in seven comes out different from Spark's answer, in its last few bits (Figure 9, red). A
query whose digits change when Varka is switched on would be a bug in Varka, so we do not use
them.

![How far each fix went](figures/svg/fig85-how-far-each-fix-could-go.svg)

*Figure 9. On the 256-bit server each fix is faster than the last, and only the Vector API's own
functions (red) go much further, by changing answers.*

What we need is a vector `sin` and `cos` that computes what Spark's do, operation by operation. On
x86 the JVM's are Intel's library routines, which use only separately rounded adds, subtracts and
multiplies, so the same operations in the same order on a vector give the same bits. Intel's
BSD-licensed copy gave `Math`'s bits on all 5,242,896 inputs we tried for each function, on JDK 25,
and we are rewriting it on the Vector API. The few lanes outside the range the
vector code covers go through `Math` (Figure 10). It checks itself against `Math` when the compiler starts and
steps aside if they disagree, since a later JDK may change its routines.

![Exact vector sin and cos](figures/svg/fig92-exact-vector-sin-cos.svg)

*Figure 10. Lanes go through a vector `sin` and `cos` that does Intel's operations in the same
order, and the rare lanes it cannot take exactly fall back to `Math`.*

The kernel with the exact vector `sin` and `cos`, `atan2` still a per-lane call, is the fastest form that gives Spark's
bits: 2.0 times as fast as Spark on the 7763, 2.3 on the 9V45 at 256 bits and 2.4 at 512 bits
(OWED, Figure 11). It is also about 1.3 times as fast as the hand-written loops on the 9V45 and
ties them on the 7763 (OWED). One call a row is left, and it stays: in scratch runs the same
kernel with `atan2` in vector code too tied it on the 9V45 at 256 bits and lost to it on the 7763
(OWED).

![Exact vector sin and cos, host by host](figures/svg/fig87-exact-vector-sin-cos.svg)

*Figure 11 (OWED: drawn by `figures/fig87-exact-vector-sin-cos.py` from the master rerun's files;
no SVG yet). The exact vector `sin` and `cos` beat the first fix and the hand-written loops on
each EPYC server.*

On Arm that version does not apply: HotSpot's `sin` and `cos` there use fused multiply-add instructions,
which round differently, so the best exact form stays the second fix, 1.28 times as fast as Spark in Table 1. A later Arm
run with `atan2` in vector code measured about 1.5 times (OWED until its file is on master).

## What this means for your queries

Haversine is not special. Varka fuses twenty-six math functions, each returning Spark's answer
bit for bit: `sin`, `cos`, `tan`, `sec`, `csc`, `cot`, `asin`, `acos`, `atan`, `atan2`, `sinh`,
`cosh`, `tanh`, `asinh`, `acosh`, `atanh`, `exp`, `expm1`, `cbrt`, `ln`, `log`, `log10`, `log1p`,
`log2`, `pow` and `hypot`. The JDK has no exact vector form of these, so each runs as a call inside
vector code. A projection full of them gains the most, because the fixes live in the code
generator and apply to every such call. The lesson: vector code is only as fast as the scalar work it
cannot vectorize, so keep that work independent and out of the vector loop.

The first two fixes are on whenever Varka is on, which is
`spark.sql.codegen.varka.enabled=true`; they need no other setting. Your answers do not change. Varka returns Spark's bits, which is why it does not use the JDK's
vector functions; a looser setting, `spark.sql.codegen.varka.math.ulpContract.enabled`, is off by
default and changes no plan today. The gain shows in a CPU-bound stage that spends its time in
such a projection. It does not show in a stage that waits on a shuffle or the disk.

To try it: Varka is a research engine in this fork, not a Spark release. It needs JDK 25 with
`--add-modules jdk.incubator.vector` and `--enable-native-access=ALL-UNNAMED`, the engine jar
passed with `--jars`, and `spark.sql.codegen.varka.enabled=true`, which is off by default. It reads
Arrow batches, and the recommended source is a table cached with
`spark.sql.cache.serializer=org.apache.spark.sql.execution.columnar.ArrowCachedBatchSerializer`.
Without an Arrow source every batch runs on Spark's row engine and the results stay correct. In
`explain()` the `Project` node then reads `VarkaProjectExec` (`VarkaColumnarToRowExec` ahead of a
consumer that wants rows). The exact vector
`sin` and `cos` are off by default until the measurements land.

## How these were measured

Each number is the `Per Row(ns)` column of a committed `VarkaHaversineBenchmark` results file
(`sql/catalyst/benchmarks/VarkaHaversineBenchmark-jdk25-runner-*`), JDK 25 on GitHub-hosted
runners: a 256-bit AVX2 server (AMD EPYC 7763), a 512-bit AVX-512 server (AMD EPYC 9V45) at 512
and, with `-XX:MaxVectorSize=32`, at 256 bits, and an Arm server (Neoverse N2, 128-bit). 512
passes over 8,192 rows per class; every kernel and every exact variant is checked against Spark's
bits before timing. Two 9V45 runners can differ by 20 percent, Spark's code included. The baseline is Spark's `UnsafeProjection` over the same Catalyst
tree in the same build, which is the Java Spark generates for a projection. The real code also
tests each column for null; the excerpt drops those tests.

| ns a row (times as fast as Spark) | Spark | first fix | + vector `atan2` | second fix | second fix + vector `atan2` |
|---|---|---|---|---|---|
| EPYC 7763 | 90.2 | 62.2 (1.45) | 61.2 (1.47) | 57.9 (1.56) | 51.3 (1.76) |
| EPYC 9V45, 256-bit | 57.2 | 39.9 (1.43) | 34.1 (1.68) | 30.6 (1.87) | 31.6 (1.81) |
| EPYC 9V45, 512-bit | 69.5 | 45.1 (1.54) | 39.1 (1.78) | 36.8 (1.89) | 36.4 (1.91) |
| Neoverse N2 | 84.1 | 75.3 (1.12) | 69.9 (1.20) | 65.7 (1.28) | not run |

*Table 1. Points anywhere on Earth; one run for each server, every column from it. In the same runs
the hand-written loops of the second fix read 48.5 ns on the 7763, 29.6 on the 9V45 at 256 bits and
36.2 at 512 bits, and the Vector API's inexact functions 23.9, 14.4 and 6.5, their rows off by up to
2 steps in the last binary place of the result at 256 bits and 6 at 512. The Neoverse N2 row is an earlier run, from
before the second fix could be combined with `atan2` in vector code.*

| Figure or table | Runs | Commit |
|---|---|---|
| Before the first fix (Figure 6 and Figure 8 "before" bars, Figure 9 first bar) | 49104401035 (7763), 49104424465 (9V45, 512 bits), 49104443857 (9V45, 256 bits), 49104464754 (Neoverse N2) | `7497070cc52` |
| After the first fix (Figure 6) | 49459922388, 49459926992, 49459931218 | master after the fix merged, `d4ea0ffd732` |
| After the first fix, Neoverse N2 (Figure 6) | 49664821704 | `af301c3a42f` |
| Table 1, Figures 8 and 9 | 49860826986 (7763), 49915482553 (9V45, 256 bits), 49906255482 (9V45, 512 bits) | `8bf94850b76` (7763), `76865295e64` (9V45) |
| Table 1, Neoverse N2 row | 49674702780 | the pull request that added the second fix |
| Not used | 49466540178, a Neoverse V3 run of the same class, committed as `arm-2` | |
| Java excerpt | `debugCodegen()` of the same expression on a separate vanilla Spark 5.0.0-SNAPSHOT build | `d95f1e070bc` |
| Laptop probe | `results/VARKA-789-chained-lane-calls.md` | |

[OWED, to resolve by a rerun on master after row 774 merges:
- The 2.0, 2.3 and 2.4 times, the 1.3 times and the tie on the 7763 come from diagnostic runs on an
  old base (scratch, not committed: 7763 97 ns for Spark against 48, 9V45 at 256 bits 59 against
  25, at 512 bits 56 against 23).
- Figure 11 and a Table 1 column for it take their values from that rerun's committed files
  on the three EPYC hosts, which also refreshes Table 1 and Figures 6, 8 and 9.
- The `atan2` remark rests on scratch runs (109 against 107 ms at 256 bits on the 9V45, 274 against
  205 on the 7763).
- The Neoverse N2 numbers (57 ns a row against 58 for the hand-written loops and 83 for Spark,
  1.46 times as fast) are in PR #2254's results file; quote them with their run once it is on
  master, and Figure 8 gains the N2's `atan2` bar.
- The exact vector `sin` and `cos` (`mathPortSin`, `mathPortCos`) stay off by default until
  the measurements land.]
