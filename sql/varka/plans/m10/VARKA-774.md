# VARKA-774: An exact vector `sin` and `cos` on x86, from Intel's BSD-licensed source

Row 774 is in `m8/PLAN.md` section 3 and moved here by item 142 of `m10/SCOPE.md` (14 December
2026). This is its task plan, written before any code, by the plan-only change that adds it; the
row's own text, `m8/VARKA-771.md` 3.1 and 3.3 and `m8/POST_HAVERSINE.md` are its inputs. Nothing in
sections 1 to 8 is built. Predictions are registered in 6.1 and scored in section 9 when the runs
exist.

## 1. Where this came from

Row 771's feasibility record (`m8/VARKA-771.md` 3.1) found `sin` and `cos` on x86 feasible with
caveats: HotSpot JDK 25 runs Intel's scalar library stubs, which are not fdlibm (VARKA-587:
21,203 of 1,048,576 `sin` lanes and 21,016 `cos` lanes differ from fdlibm), they use only
separately rounded SSE2 add, subtract and multiply with no fused multiply-add, and Intel's BSD
3-clause copy of the same code, bionic's `libm/x86_64/s_sin.S` and `s_cos.S`, gave `Math`'s bits
on 0 of 5,242,896 inputs per function (`m8/VARKA-771.md` 1.1). Row 774 is the port.

The case for building it now is the haversine post (`m8/POST_HAVERSINE.md`, on branch
`varka-782-haversine-post` while the post is open). After row 750's `atan2` port the kernel's only
per-lane calls are two `sin` and two `cos` a row. On the EPYC 7763 it reads 59.9 ns a row, about
1.5 times stock Spark's 90.0; the Vector API's own `sin`, `cos` and `atan2` read 23.9 ns, 3.8
times Spark, with 1154 of 8192 rows' bits differing from Spark's. The gap between 59.9 and 23.9
is what an exact vector `sin` and `cos` can take. The same two functions are the core of every
geodetic and signal query, so the port is not haversine's alone.

## 2. The admission check

Done by row 771: the bionic files equal `Math` on 5,242,896 inputs per function, 0 differences.
Two checks stay open and are the part's first step, 774a step 1:

* **Sin and cos bits are one JDK build's.** A later JDK can change its stubs. The start-up probe of
  3.4 turns the port off when it disagrees with `Math`, and its fixed probe set is chosen here:
  row 587's inputs plus every range edge named in 3.1.
* **Aarch64 is outside the port** (3.5). HotSpot's own `sin` and `cos` there are an FMA-fused
  fdlibm (`m8/VARKA-771.md` 3.2: 54,794 `sin` and 29,538 `cos` lanes differ from `StrictMath` in
  `VARKA-587-math-host-arm.txt`), so nothing here applies to it.

What the check would have rejected: an x86 library that differs from the BSD copy. It does not,
on the one JDK measured; nothing else is claimed.

## 3. The design

### 3.1 The source and the rule

The port is derived only from bionic's `s_sin.S` and `s_cos.S` (commit `5d4f0e6a26b6`'s lineage,
BSD 3-clause, Intel 2014), kept in the repository with their licence and the attribution it asks
for, as row 773 does for `s_tanh.S` and `s_cbrt.S`. No other code is read for it: not HotSpot's
`stubGenerator_x86_64_{sin,cos}.cpp` (GPLv2 only), not the JDK's, not any other library's. The
port keeps each operation and its grouping, uses no `Fma` node, and keeps the compensated sums
in the order the source has them (`m8/VARKA-771.md` 3.1, "sin", point 4).

Ranges, from the record (verified against the BSD source by 774a step 1, not by this plan):

* main path `2^-252 <= |x| < 90112`, branch-free in the vector: one reduction `x = N*(pi/32) + r`
  with three Cody-Waite parts, one 64-entry by 4-double table (2 KB, shared by `sin` and `cos`),
  four lookups a lane;
* the tiny arms and zero (blended in the vector) and, for `cos`, `1 - |x|` below the window;
* `|x| >= 90112`, NaN and the infinities: a per-lane `Math` call (3.3).

`sec` and `csc` are `1 / cos` and `1 / sin` in Spark, so they ride on the same two ports.

### 3.2 The table node

Every lookup uses row 772's table-lookup IR node (part 772a, built on `varka-772`, #2152) and its
gather-or-per-lane-load lowering. This row adds no node of its own. It waits on 772a's merge and
on 772b's benchmark, which says whether four gathers a lane pay at 128, 256 and 512 bits on the
EPYC 7763 (AVX2 gathers are slow on Zen 3).

### 3.3 The rare lanes

`|x| >= 90112` (Payne-Hanek, a looping integer path), NaN and infinities stay a per-lane `Math`
call through `MathFinish`, so the port is exact on them by being the call. The shape dispatch of
row 760 applies the same way: when a vector's lanes are all in the main window the emitted body
is the slim one with no per-lane step, and only a vector with a flagged lane takes the finishing
body. Row 760's form (the min/max test over the lanes, the slim body in the drive loop, never a
helper call that boxes) is the model, and 774b adopts it after row 760's own measurement; until
that merges, 774b is the blended form with the per-lane finish.

### 3.4 Flags, probe and default

One emit flag per port, `mathPortSin` and `mathPortCos`, off until the default is decided, as
`mathPortSinh` and the others are (`m8/VARKA-357.md` 2). The port is chosen only where `Math` runs
Intel's library (an x86 HotSpot), decided when the compiler starts by comparing the port with
`Math` on the fixed probe set; it falls back to the per-lane call on any difference and on every
non-x86 host. A test plants a mismatch and expects the fallback.

### 3.5 Arm

The repository records that on aarch64 `sin` and `cos` are HotSpot's own FMA-fused stubs and that
they stay per-lane `Math` calls (`m8/VARKA-771.md` 9). This row leaves Arm out: no port, the
flags decline there, and the haversine arm on the Neoverse N2 is measured once (774c) only to
confirm that nothing regressed. A fused port for Arm would be a row of its own.

### 3.6 The reference and the cross-link

`vfdlibm` (github.com/vecbricks/vfdlibm) is the reference and test oracle for every other port
here, but fdlibm's `sin` is not Intel's, so it cannot be this port's oracle. The oracle is `Math`
itself on x86, the only definition of the bits. Whether `vfdlibm` also gains Intel's algorithm
(a scalar Java transliteration of the BSD source, so the port is testable on hosts where `Math`
differs and the bits are reviewable) is the owner's question 1 below. If it does, the two repos
link their issues both ways, `vfdlibm#<n>` in the Varka row and `varka row <n>` in the issue
(`m8/VARKA-357.md` does this for `tanh`, vfdlibm#195), and the `vfdlibm` change merges first.

## 4. Files

Named by 774a's sheet, not here: `VarkaMathPort.java` (the two ports), the table constants and
their licence file under the repository's third-party directory with a `dev/.rat-excludes`
entry, `VarkaMathPortSuite` and `VarkaMathExactSuite` (the tests), the `mathPortSin` and
`mathPortCos` options and the registry and census lists they touch
(`sql/varka/ADDING_AN_OPTION.md` step 5), and `VarkaHaversineBenchmark` for 774c.

## 5. Tests, and what each is for

1. The port against `Math` on the row 587 probe inputs, then on a billion seeded inputs per
   function on an x86 runner at 128, 256 and 512 bits, including `+-0`, NaN payloads, the
   infinities, the subnormals and both sides of `2^-252` and `90112`: it catches a mistyped
   constant or a regrouped sum, the main risk.
2. Planted faults, one per kind (a constant's last bit, a swapped compensated sum, an FMA): each
   must fail test 1, as row 747's three planted faults do.
3. The start-up probe turns the port off under a planted mismatch; the flag off gives today's
   per-lane call bit for bit.
4. A kernel with a flagged lane and one with none give the same bits as the per-lane call.
5. The registry suites that walk every node and option, and `VarkaEmitBudgetSuite`'s size check
   for the haversine kernel (risk 3): a size over 8,000 bytes fails, not declines silently.

## 6. The measurement

`VarkaHaversineBenchmark` gains the port arm beside the per-lane arm and the Vector API arm; a
`sin` and a `cos` microbenchmark arm in `VarkaHyperbolicPortBenchmark`'s shape reads each port
against the call and against `Math` per row, at 256 and 512 bits, committed. Runs are dispatched
on `vecbricks/varka` runners: the EPYC 7763 (the reference), the EPYC 9V45 for 512 bits and one
Neoverse N2 run for 3.5. The control row is the per-lane arm of the same file.

### 6.1 Predictions, registered before the run

1. Haversine at 256 bits on the 7763 reads **28 to 32 ns a row (about 3 times stock Spark's
   90.0)**, against 59.9 today and the Vector API's inexact 23.9. This is a prediction to
   measure, not a fact. Reason: the Vector API arm is the floor with inexact `sin` and `cos`; the
   exact port has about 1.6 times the flops of an fdlibm-class `sin` and four gathers a lane
   (`m8/VARKA-771.md` 3.1), so it should cost the floor plus roughly 4 to 8 ns for four calls.
   A reading above 40 ns (under 2.2 times Spark) says the gathers or the method budget, not the
   arithmetic, are the cost.
2. A bare `sin` or `cos` port reads about 4 to 6 ns a row (`m8/VARKA-771.md` 9), against the call's
   cost the post measured; if gathers are slow on the 7763 it reads 8 ns or more, and the
   decision turns on 772b.
3. On the haversine query, every row's bits equal Spark's: 0 of 8192 differ, against 1154 for the
   Vector API.
4. The haversine kernel stays under the 8,000-byte method budget with four ports inline; if it
   does not (four copies of about 57 flops and a table each), row 776's chain is the fallback, and
   row 776 starts then.

The default is on for x86 when the port reads at least 1.5 times faster than the per-lane call on
the 7763 on every class of `VarkaHaversineBenchmark` and on the bare arms, and off where any class
reads slower, by the rule `m8/VARKA-357.md` 12.6 states for the other ports.

## 7. Risks

1. **Bit-exactness of the reduction.** A wrong grouping of the three Cody-Waite parts or of the
   compensated sums shows as a few differing lanes in a billion; test 1 at that volume is the
   only check that sees it, and the planted faults prove the check can fail.
2. **The large-argument path.** `|x| >= 90112` stays a call; data with many such lanes (random bit
   patterns) loses the gain. The shape dispatch bounds the loss to the call's cost, which row 760
   measures for `sinh`; row 774's own every-lane-special class must read no slower than the call.
3. **Code size.** Four ports of about 57 flops and four table reads each in one haversine kernel
   may pass the 8,000-byte method budget (`DontCompileHugeMethods`); the `sinh + cosh + tanh`
   composite already reads 9,016 bytes. Test 5 measures it; row 776 is the way out.
4. **Gather cost.** 4 gathers a lane through an `int[]` index map may cost more than the arithmetic
   on Zen 3; row 772b decides before this row's port is timed.
5. **The JDK moves.** The probe of 3.4 is the guard; a JDK whose stub changes turns the port off.
6. **Licence and provenance.** A reader of HotSpot's stub could taint the port; the rule of 3.1
   names the only source, and the review of the port's PR checks that no constant came from
   elsewhere.

## 8. Sequencing

Parts, each its own pull request, the sheets written when 772a merges:

* **774a** the `sin` and `cos` ports from the BSD source behind `mathPortSin` and `mathPortCos`,
  the licence files, the probe, tests 1 to 3; waits on 772a, and on the owner's question 1 for the
  `vfdlibm` reference. Large.
* **774b** the rare-lane form: the per-lane finish for `|x| >= 90112`, NaN and infinities, and the
  shape dispatch once row 760 merges; test 4. Medium.
* **774c** the harness arms and the committed runs: the haversine arm, the bare arms, the 7763 and
  9V45 runs and the one Arm run (3.5). Medium; it needs 774a and a runner.
* **774d** the default (6.1's rule), the docs, `sec` and `csc` in the census, and the haversine
  post's closing figure; the owner's word on the default.

It unblocks the haversine class's exact kernel (row 782's post, which waits on this row), every
query over `sin`, `cos`, `sec` and `csc`, and a clean test of row 776 on a real kernel.

## Questions for the owner

1. Does `vfdlibm` gain a scalar Java form of Intel's `sin` and `cos` (from the BSD source) as the
   reference, or is `Math` on an x86 runner the only oracle?
2. May 774a start before row 760's shape dispatch merges, with the blended finish first?
