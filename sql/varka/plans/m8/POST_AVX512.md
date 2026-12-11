# Eight lanes at once: where a fused math port wins

An ordinary `tanh` row costs 2.5 ns in Varka's fdlibm port on an AMD EPYC 9V45. Stock Spark's
codegen takes 11.4 ns for the same row, and Varka's own per-lane `Math.tanh` call takes 21.1 ns.
The port is 4.6x faster than stock Spark and 8.4x faster than the call. The same run says where
the port loses: for `sinh` and `cosh`, vfdlibm's public entry is 1.7x and 3.2x faster than the
port, because that entry is a scalar-family call made once a vector, and the port blends its
branches lane by lane.

Both halves come from one run: four arms, one JVM, one expression per function, over three
input classes. The
numbers are the run's, not a promise about another machine. The host matters because its
datapath is full width: the same probe reads 58.9 / 116.4 / 237.4 lane-operations per nanosecond
at 128, 256 and 512 bits, a 512:256 ratio of 2.04.

> **In short**
>
> On a full-width AVX-512 host, Varka's inline `sinh`, `cosh` and `tanh` port is 3.3x to 4.6x
> faster than stock Spark's codegen and 4.8x to 8.4x faster than Varka's per-lane `Math` call on
> ordinary and sparse data. Its `tanh` reading also edges vfdlibm's direct entry, 1.2x, inside
> the single run's spread; for `sinh` and `cosh`, vfdlibm is 1.7x to 3.2x faster. Every-row-special
> data inverts the ranking, `pow` was not in this run, and on x86 `tanh`'s port is a measured form,
> not the code the compiler emits. The numbers speak for this EPYC 9V45, whose 512:256 datapath
> reads 2.04.

![Four arms, one dataset](figures/svg/fig75-four-arms.svg)

*Figure 1. Nanoseconds per row for the four forms of `sinh`, `cosh` and `tanh` on ordinary
`x` in [-10, 10), with each arm's every-row-special value as the thin bar under it; blue is
vfdlibm's public entry, orange is Varka's port, a ratio below 1 means the port is slower, and a
ratio near 1 is inside the run's spread. One
JVM, a 16,384-row buffer per input class, from
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt`. The
host's datapath, from
`VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-provenance.txt`:
58.9 / 116.4 / 237.4 lane-ops/ns at 128 / 256 / 512 bits, 512:256 = 2.04.*

## Four arms, one dataset

The harness times the four forms a reader would actually compare. Arm 1 is stock Spark: an
`UnsafeProjection` over Catalyst's `Sinh`, `Cosh` or `Tanh`, a row at a time. Arm 2 is vfdlibm
0.3.2's public `VFdlibm` entry, called once per 512-bit vector with its bodies inlined by
`-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*`. Arm 3 is Varka's per-lane call: a
kernel that emits `Math.sinh`, `Math.cosh` or `Math.tanh` once for each of the eight doubles in
the vector. Arm 4 is Varka's fdlibm port, the same algorithm emitted as IR inline, with its
branches blended per lane.

The mechanism explains the ranking before the numbers do. The port pays no call; its price is
the lane-wise blend that selects the ordinary path, the overflow path and the underflow path
eight lanes at a time. The per-lane call pays one `Math` call a lane, eight to a vector. vfdlibm's
entry is a scalar-family call made once a vector: it takes the vector's common range in one go
and finishes the lanes outside that range with one `StrictMath` call at a time. Its price is paid
once, not once a lane, which is why it can be the fastest arm even though it crosses a call
boundary every vector.

The arms fall into two groups by the routine they call, and each group agrees with itself. Over
all three input classes vanilla Spark and the per-lane call agreed with each other on every
sampled row, and `StrictMath`, vfdlibm and the port agreed with each other on every sampled row.
On x86 `Math.tanh` and `StrictMath.tanh` differ on 926 of 16,384 ordinary rows and 909 of the
one-in-64 class, and on none of the all-special class: that is Intel's stub in `Math.tanh`, the
reading the harness expects on this host. The port is compared with the reference, not with the
stub.

## The row the port wins

On ordinary and one-row-in-64 data, the port beats stock Spark by 3.3x to 4.6x and the per-lane
call by 4.8x to 8.4x, for all three functions. The per-lane call is the arm the port most clearly
replaces: at 30.1 ns a row for `sinh`, 26.1 for `cosh` and 21.1 for `tanh`, eight `Math` calls a
vector cost more than the whole fused kernel.

Its best case is `tanh`. The port's 2.5 ns against the per-lane call's 21.1 and stock Spark's
11.4 is an 8.4x and a 4.6x win. It also edges vfdlibm's entry, 2.5 ns to 3.1, by 1.2x; that
ratio is inside the run's spread, so it is recorded as a reading, not claimed as a win.

Sparse data barely moves the port: with one row in 64 special, its `sinh` cost goes from 4.5 to
4.9 ns, `cosh` from 5.1 to 5.3, `tanh` from 2.5 to 2.9. vfdlibm's entry stays fast too, and the
per-lane call stays where it was. The ordinary row and the sparse row tell one story, which is
why the claim covers both.

## The rows the call wins

Two rankings go the other way, and the post keeps them beside the wins.

First, `sinh` and `cosh` against vfdlibm. The port takes 4.5 ns a row for ordinary `sinh` where
vfdlibm's entry takes 2.7, and 5.1 for `cosh` where vfdlibm takes 1.6. The port is 0.6x and 0.3x
of vfdlibm there, so vfdlibm is 1.7x to 3.2x faster. This is the price of the blend: a fused port
selects its lane paths eight at a time, while the scalar-family call has no lane paths to blend.
The port does not win these two functions on this host, and this post does not claim it does.

Second, every-row-special data inverts the ranking among the vector arms. When every lane takes
the slow path, the port has nothing to amortize: 7.6 ns for `sinh` against the per-lane call's
6.9, 7.5 for `cosh` against 6.0, 7.2 for `tanh` against 4.1. The per-lane call is 1.1x to 1.8x
faster there. The port still beats stock Spark on `sinh` and `cosh` (1.8x and 1.4x); its `tanh`
edge over stock Spark falls to 1.2x, inside the run's spread.

That spread deserves naming. The near-1 ratios - port against vfdlibm on all-special data at
1.0x to 1.1x, and port against stock Spark on `tanh` at 1.2x - are single-run readings. They are
recorded, and they are not claimed as wins. Every win the section above names rests on a ratio of
3.3x or more.

Two forms are named on the output and do not enter the comparison. `pow`'s arms are not in this
run: the harness printed "mathPortPow is in this checkout; its four arms are VARKA-358's to add
here", so the run says nothing about `pow`. And `tanh`'s arm 4 on this x86 host is a measured
form, not the code the compiler emits: the port does not answer Spark's bit on JDK 25 amd64, so
the compiler keeps `Math.tanh`, and the row measures the port's own cost. On an Arm host, where
the port does answer, the arm is the emitted one.

## Why this host

The port's advantage is a width story. `dev/varka_datapath.sh` times the same integer vector loop
at each width; on this EPYC 9V45, from the run's
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-provenance.txt`, it
reads 58.9 lane-ops/ns at 128 bits, 116.4 at 256 and 237.4 at 512, a 256:128 control of 1.98 and
a 512:256 ratio of 2.04. A ratio near 2 means the 512-bit operations are issued at full width; a
ratio near 1 means each is issued as two 256-bit halves. The second case is not a smaller version
of the first: a port built for eight lanes has done its work only when eight lanes retire
together, and a host that splits the operation may not show the same ranking at all.

That is why one run on one host decides the scope. Intel's server cores read 1.33 to 1.36 on the
same probe, because they retire 256-bit integer vector operations on three ports and 512-bit ones
on two; the owner's laptop reads 1.14. Those hosts are named and left out. Nothing here speaks
for a machine that reads below 1.50, and the next step for the port on a 256-bit datapath is a
measurement there, not an interpolation from this one.

![A full-width 512-bit datapath](figures/svg/fig76-full-width-datapath.svg)

*Figure 2. The datapath probe's three widths on the EPYC 9V45, in lane-operations per
nanosecond, with the 256:128 control and the 512:256 ratio that qualify the host for the
four-arm run; beside it, the same ratio on the hosts `sql/varka/HARDWARE.md` records, where only
1.50 and above counts as a native 512-bit datapath. The measured line: 58.9 / 116.4 / 237.4
lane-ops/ns at 128 / 256 / 512 bits, 512:256 = 2.04.*

## What this means

For a host with a native 512-bit datapath, the port is a real alternative for `sinh`, `cosh` and
`tanh` on ordinary and sparse data: it removes the eight calls a vector that the per-lane form
still pays. It is not a universal replacement. Where the scalar-family library entry is already
one call a vector, as vfdlibm's is for `sinh` and `cosh`, the port's lane blend is a cost worth
measuring rather than assuming away, and on data where every lane is special the per-lane call
can be the better vector form. The honest reading of this run is a ranking by function, input
class and host, not a single speedup.

## How these were measured

Run 48633342835 on `AMD EPYC 9V45 96-Core Processor`, OpenJDK 25.0.5.1, with
`-XX:MaxVectorSize=64` and the vfdlibm inline command, through
`.github/workflows/benchmark.yml`. The class is `VarkaHyperbolicPortBenchmark` from row 752's
pull request (#2076). One JVM times arm 1, arm 2, arm 3 and arm 4 over a 16,384-row buffer for
each of the three input classes, 256 passes each, and refuses to time an arm its tier witness does
not
read as settled. The numbers are the run's `Per Row(ns)` column in
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt`; the
provenance file beside it,
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-provenance.txt`,
records the datapath probe at 58.9 / 116.4 / 237.4 lane-ops/ns at 128 / 256 / 512 bits, a
512:256 ratio of 2.04, with the CPU and the exact command. The run's first two draws
were an EPYC 7763 and an EPYC 9V74, neither of them a native 512-bit datapath; both were
discarded and rerun rather than averaged into the result. The per-function four-arm table and
the caveats are in `sql/varka/plans/m8/VARKA-355.md` section 9, and the measurement itself is
row 753.
