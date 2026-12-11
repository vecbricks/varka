# Eight lanes at once: where a fused math port wins

Take a query that computes `sinh` or `tanh` over a column of doubles. Varka evaluates eight rows at
a time, so one kernel serves eight seats. The simplest way to fill the seats is a `Math` call in
every one: for `tanh`, eight calls a vector cost 21.1 ns a row, while a kernel that blends its
branches across the seats costs 2.5 ns. That simple form is not the fastest. Nor is the blended
kernel fastest everywhere: for `sinh`, a library form that makes one call a vector beats it. A
query pays this once per row, so the form Varka emits decides whether the vector work is paid
back.

## Four arms, one run

Four forms evaluate the same eight doubles, and Figure 1 draws each from input to output.
Arm 1 is stock Spark: the eight doubles go into Janino-generated Java a row at a time, which makes
one scalar `Math.sinh`-class call per row, and eight scalar results come out. Arm 2 is vfdlibm
0.3.2's public `VFdlibm` entry: the eight doubles go into one call with its body inlined, which
tests the vector's range once, runs the common-range body over the seats and finishes any
out-of-range seat with one `StrictMath` call, and eight results come out of that one call. Arm 3
is Varka's per-lane kernel: the eight doubles go in, the emitted loop calls `Math.sinh` once for
each - eight calls a vector - and eight results come out. Arm 4 is Varka's fdlibm port emitted as
IR inline: the eight doubles go into one fused kernel that makes no call, computes the ordinary,
overflow and underflow paths for the seats and blends between them, and eight results come out of
that one kernel.

![How each arm evaluates one vector](figures/svg/fig79-how-each-arm-evaluates.svg)

*Figure 1. The same eight rows, four ways of filling them: eight scalar calls, eight `Math` calls,
one call with a scalar tail, or one kernel with no call. In row order: stock Spark's row loop,
vfdlibm's one call with a scalar tail, the per-lane loop's eight calls, and the port's one kernel.
Every row starts from the same eight doubles; what differs is what the seats pass through.*

The port pays a blend; vfdlibm pays one call a vector and, beyond the vector's common range, one
`StrictMath` call a lane. That is why vfdlibm can beat the fused port although it crosses a call
boundary every vector (Figure 2).

![What each arm pays per vector](figures/svg/fig77-per-vector-cost.svg)

*Figure 2. What each arm pays to produce one 512-bit vector, drawn as eight seats: stock Spark
makes one call a row, so eight calls fill the seats; the per-lane kernel makes one `Math` call a
seat; vfdlibm makes one call a vector and a scalar tail; the port makes no call and blends three
paths across the seats.*

One JVM times them over three input classes. Vanilla Spark and the per-lane call agree on every
sampled row, and so do `StrictMath`, vfdlibm and the port. On x86, `Math.tanh` and
`StrictMath.tanh` differ on 926 of 16,384 ordinary rows and 909 of the sparse class, and agree on
all-special data: Intel's stub, as the harness expects. The port is compared with the reference,
not the stub.

![Four arms, one dataset](figures/svg/fig75-four-arms.svg)

*Figure 3. Nanoseconds per row for the four forms on ordinary `x` in [-10, 10), with each arm's
every-row-special value as the thin bar under it; blue is vfdlibm's entry, orange the port, and a
ratio below 1 means the port is slower. One
JVM, a 16,384-row buffer per class, from
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt`;
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-provenance.txt`
gives the datapath, 58.9 / 116.4 / 237.4 lane-ops/ns at 128 / 256 / 512 bits, 512:256 = 2.04.*

## Where the port wins

On ordinary and one-row-in-64 data, the port beats stock Spark by 3.3x to 4.6x and the per-lane
call by 4.8x to 8.4x, for all three functions. At 30.1 ns a row for `sinh`, 26.1 for `cosh` and
21.1 for `tanh`, eight `Math` calls a vector cost more than the whole fused kernel.

Its best case is `tanh`. The port's 2.5 ns against the per-lane call's 21.1 and stock Spark's 11.4
is an 8.4x and a 4.6x win. It also edges vfdlibm's entry, 2.5 to 3.1, by 1.2x; that ratio is
inside the run's spread, so it is recorded as a reading, not claimed as a win.

Sparse data barely moves the port: with one row in 64 special, its `sinh` cost goes from 4.5 to 4.9
ns, `cosh` from 5.1 to 5.3, `tanh` from 2.5 to 2.9. vfdlibm stays fast and the per-lane call stays
where it was. Both classes tell one story, so the claim covers both.

## Where the call wins

Two rankings go the other way. First, `sinh` and `cosh` against vfdlibm. The port takes 4.5 ns a row
for ordinary `sinh` where vfdlibm takes 2.7, and 5.1 for `cosh` where vfdlibm takes 1.6. The port is
0.6x and 0.3x of vfdlibm, so vfdlibm is 1.7x to 3.2x faster. This is the price of the blend: the
port computes the ordinary, overflow and underflow paths for every seat and keeps one (Figure 4),
while the scalar-family call has none to blend.

![The port's three paths](figures/svg/fig80-three-paths.svg)

*Figure 4. An illustrative vector's eight seats through the port's three paths: every path is
computed for every seat, then a blend keeps one path's value a seat. That selection is the cost a
per-lane form does not pay.*

Second, every-row-special data inverts the ranking among the vector arms. When every lane takes the
slow path, the port has nothing to amortize: 7.6 ns for `sinh` against the per-lane call's 6.9, 7.5
for `cosh` against 6.0, 7.2 for `tanh` against 4.1. The per-lane call is 1.1x to 1.8x faster there.
The port still beats stock Spark on `sinh` and `cosh`, by 1.8x and 1.4x; its `tanh` edge over stock
Spark falls to 1.2x, inside the run's spread.

![Where each arm wins](figures/svg/fig78-where-each-arm-wins.svg)

*Figure 5. The fastest arm for each function and input class, and how much faster it is than the
port; 1.0x is the port itself. Blue is vfdlibm, orange the port, grey the per-lane call. A ratio
near 1, and `tanh`'s 1.2x over vfdlibm, are readings, not wins.*

The near-1 ratios - port against vfdlibm on all-special data at 1.0x to 1.1x, and port against
stock Spark on `tanh` at 1.2x - are single-run readings, not wins. Every win the port takes on
ordinary or sparse data rests on a ratio of 3.3x or more.

## Why this host

The port's advantage is a width story. `dev/varka_datapath.sh` times the same integer vector loop
at each width; on this EPYC 9V45 it reads 58.9 lane-ops/ns at 128 bits, 116.4 at 256 and 237.4 at
512, a 256:128 control of 1.98 and a 512:256 ratio of 2.04. A ratio near 2 means 512-bit operations
issue at full width; near 1 means each issues as two 256-bit halves. A port built for eight lanes
has done its work only when eight lanes retire together, so a splitting host may not show the same
ranking.

That is why one run on one host decides the scope. Intel's server cores read 1.33 to 1.36 on the
same probe; the owner's laptop reads 1.14. Those hosts are named and left out. Nothing here speaks
for a machine below 1.50, and the next step on a 256-bit datapath is a measurement there, not an
interpolation from this one.

![A full-width 512-bit datapath](figures/svg/fig76-full-width-datapath.svg)

*Figure 6. The datapath probe's three widths on the EPYC 9V45, in lane-operations per nanosecond,
beside the same 512:256 ratio on the hosts `sql/varka/HARDWARE.md` records, where only 1.50 and
above counts as a native 512-bit datapath.*

## What this does not say

This is one run on one host. It says nothing about `pow`, whose arms were not in it: the harness
printed that `mathPortPow` is in the checkout and its four arms are VARKA-358's to add. On this x86
host `tanh`'s port is a measured form, not the compiler's code: the port does not answer Spark's bit
on JDK 25 amd64, so the compiler keeps `Math.tanh` and the row measures the port's own cost. On an
Arm host, where it does answer, the arm is emitted.

## How these were measured

Run 48633342835 on an AMD EPYC 9V45, OpenJDK 25.0.5.1, with `-XX:MaxVectorSize=64` and the vfdlibm
inline command, through `.github/workflows/benchmark.yml`. The class is
`VarkaHyperbolicPortBenchmark` from row 752's pull request (#2076). One JVM times the four arms over
a 16,384-row buffer per input class, 256 passes each, and refuses an arm its tier witness does not
read as settled. The numbers are the `Per Row(ns)` column of
`VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt`; the provenance file gives the
datapath, the CPU and the exact command. The table and caveats are in `VARKA-355.md` section 9;
the measurement is row 753.

![How the measurement was made](figures/svg/fig81-how-measured.svg)

*Figure 7. How the run was made: three input classes through one JVM, four arms, 256 passes, and
a tier witness that refuses an unsettled arm; the first two draws, a 7763 and a 9V74, fell off to
the side and were rerun, not averaged.*
