# Our vector kernel lost to Spark's row loop, then won

We compiled a query people really run, the great-circle distance between two points, into SIMD
code that works on eight rows at a time. On a 512-bit AMD EPYC server it took about one and a half
times as long per row as the plain Java that Spark generates for the same query. Two changes in
how our code calls `Math.sin` and its relatives turned that around, and a third, a vector `sin`
and `cos` that returns `Math`'s bits, finishes it: Varka then takes under half of Spark's time on
the EPYC servers (OWED, see the end), and every row still has exactly the bits Spark returns. This
post is about why vector code lost to a row-at-a-time loop, and what fixed it.

Varka is our fork of Apache Spark that compiles SQL expressions into Java Vector API code
([vecbricks/varka](https://github.com/vecbricks/varka)). Its rule is that a query returns the same
bits with Varka as without it, so every speedup below keeps Spark's answer on every row.

> **In short**
>
> - The haversine distance is five `Math` calls a row and a little arithmetic around them.
> - Our first vector code made the calls one after another, each waiting for the last, and lost
>   to Spark's own generated code on both x86 servers we tried, by up to one and a half times.
> - Two fixes: keep the calls independent, then give them loops of their own outside the vector
>   loop. Varka was then about 1.8 to 1.9 times as fast as Spark on two AMD EPYC servers.
> - Giving up exactness would buy more, four to eleven times, but one row in seven would change.
>   Instead we are porting the JVM's own `sin` and `cos` to vector code, keeping Spark's bits: 2.0
to
>   2.4 times as fast as Spark on the EPYC servers (OWED).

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

*Figure 1. The haversine tree. Blue nodes are arithmetic and `sqrt`, which vector instructions do
eight rows at a time; orange nodes are `Math` calls: two `sin`, two `cos` and one `atan2` a row.*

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
and `cos` as Intel's hand-tuned library routines. The calls of one row do not depend on those of
the next, so the CPU, which runs instructions out of order, overlaps consecutive calls. Spark takes
about 90 ns a row on the EPYC 7763 and 56 to 70 on the EPYC 9V45, whose cloud machines differ from
run to run, so every comparison below is made within one run.

## Our first kernel was slower

We compiled the same tree into a *kernel*: a loop of Java Vector API code that handles four or
eight rows per step, one row in each *lane* of a vector register. The arithmetic and `sqrt`
became vector instructions. Java has no vector `sin` that returns `Math.sin`'s bits, so the five
calls stayed `Math` calls inside the kernel, one for each lane. Every row matched Spark's bits.

It was slower on both x86 servers, and by more as the vectors got wider: a fifth longer than
Spark on the 7763 at four lanes, a third longer on the 9V45 at four and one and a half times as
long at eight. On the Arm Neoverse N2, at two lanes, it was level. A port of fdlibm's `atan2`
that gives the same bits removed one call a lane but did not turn the loss around. The trend
with the lane count is the clue.

## Why: the calls waited for each other

The kernel calls `Math.sin` once for each lane. To do that, it read lane k out of the vector,
called, and inserted the result back into the same vector. In Java, for each lane k, the
generated loop did the equivalent of:

```java
v = v.withLane(k, Math.sin(v.lane(k)));   // before
```

so lane k + 1 was read from the vector that lane k's result had just been written into. Each
call's argument waited for the previous call's result, through an extract, an insert and a round
trip through memory. The calls of one vector ran strictly one after another, while Spark's calls
are independent and the CPU overlaps them (Figure 2).

![Chained and independent lanes](figures/svg/fig84-chained-and-independent-lanes.svg)

*Figure 2. Four per-lane calls: before the fix each read waits on the previous insert, after it
every read comes from the untouched source vector.*

It was not the number of calls (five a row in both), not the library (the same routines) and not
memory allocation (none). A laptop probe showed the chain at work: at four lanes the chained form
ran 1.4 to 1.8 times as long as a plain loop of the same calls, and the same code with independent
reads 0.85 to 1.1 times. Wider vectors make longer chains, which is the trend above. Laptop
timings are noisy, about 25 percent, so these show the mechanism rather than measure it.

## The first fix: read every lane from the source

Our code generator now keeps the source vector, reads each lane from it, and writes the results
into a separate vector, so no call waits for another:

```java
r = r.withLane(k, Math.sin(v.lane(k)));   // after: r starts as v
```

*The Java equivalent of the generated bytecode, for each lane k.* The bits do not change, since
each lane still calls the same function on the same value (Figure 3).

![Varka's kernel against stock Spark](figures/svg/fig83-three-forms-by-host.svg)

*Figure 3. Time a row of Varka's kernel, `atan2` a per-lane call, over stock Spark's, before and
after the first fix, for points anywhere on Earth. The 8-lane host went from 1.45 times Spark's time
(86 ns against 59) to 0.64 times (37 ns against 58); the 7763 from 1.18 (106 against 90) to 0.69 (62
against 90); the two-lane Arm host, a Neoverse N2 both times, from 0.95 (80 against 84) to 0.89 (75
against 84).*

The kernel now beats Spark's own code on both EPYC servers at every vector width we ran, by about
1.4 to 1.55 times; with `atan2` in vector code too, which Varka does by default, about 1.5 times
on the 7763 and 1.8 on the 9V45 at 512 bits. The fix is not haversine's alone: every per-lane
call gets it, and the per-lane `tanh` went from about 26 to 14 ns a row on the 7763 and from 22 to
under 9 on the 9V45. On the two-lane Arm Neoverse N2 the fix moves less, from 0.95 of Spark's time
to 0.89: a two-lane vector has a chain of at most two calls, so there is little to unchain.

## The second fix: calls in loops of their own

After the first fix the calls no longer wait for each other, but each still sits inside the
vector loop. A call may overwrite the CPU's vector registers, so around every call the kernel
saves the vectors it still needs and loads them back, besides taking the argument out of its
lane and putting the result back in. Spark's row loop pays none of that.

The second fix splits the loop. For each chunk of rows, vector code computes every call's
argument and stores it in a buffer; a plain scalar loop runs `Math.sin` or `Math.cos` down the
buffer; and vector code picks the results up and finishes the rows. In outline:

```java
// The idea in outline, for one chunk of rows (not the generated code).
// 1. Vector code: each row's argument, into a buffer.
for (int i = 0; i < CHUNK; i += LANES)
    argument(i).intoArray(buf, i);
// 2. Scalar code: one call a row, back to back.
for (int i = 0; i < CHUNK; i++)
    buf[i] = Math.sin(buf[i]);
// 3. Vector code: the results back, and the rest of each row.
for (int i = 0; i < CHUNK; i += LANES)
    finish(i, DoubleVector.fromArray(SPECIES, buf, i));
```

The middle loop is the shape the CPU likes best: independent calls, back to back, as in Spark's
own row loop. The arithmetic around the calls stays vector code, and each row still calls the
same function on the same value, so the bits do not change. A call whose argument needs another
call's result, like `atan2` when it is a call, waits for a second round. Varka builds this form
under the option `stripCalls`, which is not yet its default (Figure 4).

![Two fixes, server by server](figures/svg/fig86-two-fixes-by-host.svg)

*Figure 4. Time a row over stock Spark's in the same run, for points anywhere on Earth. "before"
is the kernel before the first fix, from the earlier run; the other bars of each server come from
one later run, so its first-fix bars differ a little from Figure 3's: the first fix, the second
fix, and the second fix with `atan2` also in vector code (Varka's default for `atan2`). The
Neoverse N2 has no run of that last form.*

With both fixes Varka takes a little over half of Spark's time on both EPYC servers: about 1.8
times as fast on the 7763 and 1.8 to 1.9 times on the 9V45. As a target we had written the
second fix's loops by hand, all three functions as calls. They are the best that scalar calls
can do, and the generated form comes within about 3 percent of them on the 9V45, though not on the
7763,
where they are a fifth faster.

## The third step: Math's own sin and cos in vector code

After the strip, what is left is the four `sin` and `cos` calls a row, still scalar. The Vector
API has vector `sin`, `cos` and `atan2`, and a hand-written kernel that uses them runs about four
times as fast as Spark on the 7763 and eleven times on the 9V45 at 512 bits. But they are
different functions: one row in seven comes out different from Spark's answer, in its last few
bits (Figure 5, red). A query whose digits change when Varka is switched on would be a bug in
Varka, so we do not use them.

![How far each fix went](figures/svg/fig85-how-far-each-fix-could-go.svg)

*Figure 5. Time a row on the EPYC 7763, points anywhere on Earth, every bar but the first from one
run. Orange is the kernel before the first fix, blue the first fix, green the second; grey is the
second fix's loops written by hand, with all three functions as calls. Every bar but the red one
gives Spark's bits on every row.*

What we need is a vector `sin` and `cos` that computes what Spark's do, operation by operation.
On x86 the JVM's are Intel's library routines, which use only separately rounded adds,
subtracts and multiplies, with no fused multiply-add, so the same operations in the same order on
a vector give the same bits. Intel's BSD-licensed copy of the routines gave `Math`'s bits on all
5,242,896 inputs we tried for each function, on JDK 25, and we are porting it to the Vector API.
The port
is built to check itself against `Math` when the compiler starts and steps aside if they disagree,
since a
later JDK may change its routines.

The kernel with the port, `atan2` still a per-lane call, is the fastest form that gives Spark's
bits: 2.0 times as fast as Spark on the 7763, 2.3 on the 9V45 at 256 bits and 2.4 at 512 bits
(OWED, Figure 6; the kernel keeps `atan2` a call, so its flags, not the default `atan2` port's,
are what ship). It also beats the hand-written strip of `Math` calls on the 9V45, 23 ns a
row against 30 at 512 bits and 25 against 31 at 256, in the same runs, and ties it on the 7763.
One call a row is left, and it stays: a kernel with every
port, `atan2`
too, tied the 9V45 at 256 bits and lost on the 7763, even with the size caps lifted.

![Exact vector sin and cos, host by host](figures/svg/fig87-exact-vector-sin-cos.svg)

*Figure 6 (OWED: drawn by `figures/fig87-exact-vector-sin-cos.py` from the master rerun's files;
no SVG yet). Time a row over stock Spark's in the same run, on each EPYC server: the first fix,
the hand-written loops, and the kernel with the exact `sin` and `cos`.*

On Arm the port does not apply: HotSpot's `sin` and `cos` there are fused-multiply-add routines,
so this port does not carry over, and the best exact form stays the strip, an opt-in. On the
Neoverse N2, with `atan2` in vector code, it takes 57 ns a row against 58 for the
hand-written loops and 83 for Spark, 1.46 times as fast (OWED until the run's file is on master).

## What carries over

Haversine is not special. Any expression that calls a library function with no exact vector form
runs that call once per lane inside vector code, and the fixes live in the code generator, not
in a haversine special case: the first applies to every such call, the second to the calls in the
kernel's main loop, the third to `sin` and `cos` on x86. The lesson is broader than Varka: vector
code is only as fast as the scalar
work it cannot vectorize, so keep that work independent and out of the vector loop.

## How these were measured

Each number is the `Per Row(ns)` column of a committed `VarkaHaversineBenchmark` results file
(`sql/catalyst/benchmarks/VarkaHaversineBenchmark-jdk25-runner-*`), JDK 25 on GitHub-hosted
runners: an AMD EPYC 7763 (four lanes), an EPYC 9V45 at 512 and, with `-XX:MaxVectorSize=32`, at
256 bits, and an Arm Neoverse (two lanes). 512 passes over 8,192 rows per class; every kernel and
every exact variant is checked against Spark's raw bits before timing. Two 9V45 runners can
differ by a fifth, Spark's code included, so every ratio here is within one run. Table 1 holds
the numbers behind Figures 4 and 5.

| ns a row (times as fast as Spark) | Spark | first fix | + vector `atan2` | second fix | second fix + vector `atan2` |
|---|---|---|---|---|---|
| EPYC 7763 | 90.2 | 62.2 (1.45) | 61.2 (1.47) | 57.9 (1.56) | 51.3 (1.76) |
| EPYC 9V45, 256-bit | 57.2 | 39.9 (1.43) | 34.1 (1.68) | 30.6 (1.87) | 31.6 (1.81) |
| EPYC 9V45, 512-bit | 69.5 | 45.1 (1.54) | 39.1 (1.78) | 36.8 (1.89) | 36.4 (1.91) |
| Neoverse N2 | 84.1 | 75.3 (1.12) | 69.9 (1.20) | 65.7 (1.28) | not run |

*Table 1. Points anywhere on Earth; one run for each server, every column from it. In the same runs
the hand-written loops of the second fix read 48.5 ns on the 7763, 29.6 on the 9V45 at 256 bits and
36.2 at 512 bits, and the Vector API's inexact functions 23.9, 14.4 and 6.5, their rows off by up to
2 units in the last place at 256 bits and 6 at 512. The Neoverse N2 row is an earlier run, from
before the second fix took kernels with a condition, which `atan2`'s vector form has.*

The runs before the first fix are 49104401035 (7763), 49104424465 (9V45, 512 bits), 49104443857
(9V45, 256 bits) and 49104464754 (Neoverse N2), all on commit `7497070cc52`; Figure 3's runs after
it are 49459922388, 49459926992 and 49459931218, on master after the fix merged (`d4ea0ffd732`),
and 49664821704 (the Neoverse N2, on a later master, `af301c3a42f`); a Neoverse V3 run of the
same class (49466540178) is committed as `arm-2` and not used. Table 1 and Figures 4 and 5 are
runs 49860826986 (7763), 49915482553 (9V45, 256 bits) and 49906255482 (9V45, 512 bits), of the
pull request that let the second fix take a kernel with a condition (`8bf94850b76` for the 7763,
`76865295e64` for the 9V45), and run 49674702780 (Neoverse N2) of the pull request that added
`stripCalls`; the before bars of Figures 4 and 5 are the runs before the first fix. The
hyperbolic rows are `VarkaHyperbolicPortBenchmark` runs 49459935481 (7763) and 49459940483 (9V45)
against its earlier files.

The baseline is Spark's `UnsafeProjection` over the same Catalyst tree in the same build, which is
the Java Spark generates for a projection and calls `Math`. The code excerpt above is the
`debugCodegen()` output of the same expression on a separate vanilla Spark 5.0.0-SNAPSHOT build
(checkout `d95f1e070bc`); the real code also tests each column for null, and the excerpt drops
those tests. The two-line Java equivalents are the emitter's per-lane call (`emitMathLaneCall`)
written as the Java it makes, checked against `javap -c -p`. The laptop probe is in
`results/VARKA-789-chained-lane-calls.md`. The three-loop outline is the idea, not the generated
code, which keeps the arguments in planes of the kernel's scratch memory.

[OWED: rerun on master after 774 merges. The 2.0, 2.3 and 2.4 times, the 23 against 30 ns and the
tie on the 7763 come from diagnostic runs on an old base (draft PR #2248; scratch, not committed:
7763 97 ns for Spark against 48, 9V45 at 256 bits 59 against 25, at 512 bits 56 against 23).
Figure 6 (`fig87`) and a Table 1 column for the port take their values from that rerun's committed
files on the three EPYC hosts, which also refreshes Table 1 and Figures 4 and 5. The `atan2` remark
rests on scratch runs (109 against 107 ms at 256 bits on the 9V45, 274 against 205 on the 7763).
The Neoverse N2 numbers are in PR #2254's file `VarkaHaversineBenchmark-jdk25-runner-arm-784c-
results.txt` (branch `varka-784c-results`); quote them with their run once it is on master, and
Figure 4 gains the N2's `atan2` bar. No form is called Varka's default until #2241 ships.]
