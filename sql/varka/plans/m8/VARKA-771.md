# VARKA-771: An exact vector form for the Math functions HotSpot intrinsifies on x86

## 1. Where this came from

Row 771, filed from the owner's question after the post "Eight lanes at once" (row 754): which
real queries a fused kernel wins. Spark computes `sin`, `cos`, `tan`, `tanh` and `cbrt` with
`java.lang.Math`, which on x86 runs Intel's scalar stubs, so the compiler emits a per-lane call
for them. The row asked for the owner's decision on whether and how a port of the stubs may be
derived (they are GPLv2 only; Varka is Apache 2.0), then a feasibility record per function.

Spark first: propose upstream that Spark SQL call `java.lang.StrictMath` for `sin`, `cos`, `tan`,
`cot`, `sec`, `csc`, `tanh` and `cbrt`, as SPARK-28519 did for `log`, `log1p`, `exp`, `expm1` and
`pow` in Spark 3.0. Spark's answers for these functions then stop depending on the host (x86 runs
Intel's stubs, aarch64's `sin` and `cos` its own fdlibm with fused multiply-adds, and the stubs change between JDK
versions; VARKA-587 measured it), and Varka's existing `tanh` port, and new fdlibm ports for `sin`,
`cos`, `tan` and `cbrt`, answer Spark's bits on every host with no GPL code. The record below, written before the
decision as its input, shows the other road: a port of the stubs is feasible for exactness, but
matching them bit for bit takes their constants and tables, which in practice means translating
GPLv2-only code into an Apache 2.0 project. That road was parked: it was to reopen only if Spark declined
the change, and then only after the licence question was settled outside this repository.


### 1.1 Amended the same day: the licence premise was wrong, and both roads go ahead

Intel published the same library under a BSD 3-clause licence. From 2014 to 2022 AOSP's bionic
libm carried `libm/x86_64/s_{sin,cos,tan,tanh,cbrt}.S`, added by Intel engineers (bionic commit
`5d4f0e6a26b6`, "Add the optimized implementation of 18 math functions for x86 and x86_64
respectively"), each headed "Copyright (c) 2014, Intel Corporation" with BSD terms. Bionic
removed them on 18 November 2022 (`a0faeb299d3a`, "Remove remaining ASCII binary blobs") because
they were compiler output without source, not for a licensing reason; the old commits keep the
grant.

They are the stubs' code. Assembled on the repository's laptop and run against OpenJDK 25.0.5.1's
`Math` on 5,242,896 inputs per function (a million each over [-pi, pi), [-100, 100), [-1e6, 1e6)
and [-1e300, 1e300), a million random bit patterns, and sixteen specials: zeros, NaN, infinities,
subnormals, the range edges), they differ on 0 inputs for each of the five. One JDK build on one
host: a later JDK can change its stubs, so a port keeps a parity test against `Math`.

The constants could not have come from the literature instead: the `sin`/`cos` table matches its
documented definition (sin and cos of j*pi/32 split into parts) on 62 to 64 of its 64 entries per
field, but its low sine part carries only about 80 bits, and the polynomial coefficients are
Intel's own fits. An independent derivation would not reproduce the bits; the BSD source does.

The owner's decision (12 December 2026): **keep both roads**, so Varka's exactness does not
depend on what Spark's committers decide. The Spark proposal goes ahead as above, and the x86
port is derived from the BSD source, never from HotSpot's GPLv2 stubs: rows 772 (a gather node),
773 (`tanh` and `cbrt`) and 774 (`sin` and `cos`). If Spark adopts `StrictMath`, the fdlibm ports
serve the default, and if Spark also adds a legacy setting that restores `Math`, the ports serve it.

The record in sections 2 to 7 was written before the decision, as its input. No code was
written; the port is rows 772 to 774 (section 1.1). Licensing discipline: this record describes structure only (kinds, sizes, ranges). It
quotes no code, assembly, constant, coefficient or table entry from the stubs. Sources read:
`src/hotspot/cpu/x86/stubGenerator_x86_64_{sin,cos,tan,tanh,cbrt}.cpp` and
`stubGenerator_x86_64_constants.cpp` (the shared sin/cos table), JDK 25 tree.

The Spark side was filed on 12 December 2026 as SPARK-62895
(https://issues.apache.org/jira/browse/SPARK-62895), and the change opened as apache/spark#61435
(https://github.com/apache/spark/pull/61435): `Sin`, `Cos`, `Tan`, `Cot`, `Sec`, `Csc`, `Tanh` and
`Cbrt` call `StrictMath`, and an internal legacy setting,
`spark.sql.legacy.useJavaMathForTrigonometricFunctions` (default `false`), restores `Math`.

## 2. The admission check, done

* x86-64 `StubGenerator` generates all five stubs when `UseLibmIntrinsic && InlineIntrinsics`
  and `vmIntrinsics::is_intrinsic_available(...)` hold. `UseLibmIntrinsic` is a DIAGNOSTIC flag,
  default true (`globals_x86.hpp`). No AVX, FMA or other CPU-feature gate appears: the sin file
  says the 64-bit code is "at most SSE2" (SSE3 `movddup` is used when present, and it gives the
  same bits as the fallback). So every x86-64 host runs the same stubs.
* The interpreter (`templateInterpreterGenerator_x86_64.cpp`), C1 (`c1_LIRGenerator_x86.cpp`) and
  C2 (`library_call.cpp`, `runtime_math`) all call the same `StubRoutines::dsin/dcos/dtan/dtanh/
  dcbrt` address. Tiers agree. Only a null stub (flag off) falls to `SharedRuntime::dsin` etc.;
  for tanh and cbrt there is no such fallback (C1 asserts, C2 declines the intrinsic).
* I found no C2 constant folding of these calls (grep of `share/opto` for the intrinsic ids shows
  only `library_call.cpp` and `c2compiler.cpp`). Not proven; a test with literal arguments would
  settle it.
* Measured disagreement with fdlibm (row VARKA-587, `results/VARKA-587-math-host-laptop.txt` and
  `-x86-runner.txt`, same numbers on both, 1,048,576 inputs each): sin 21203, cos 21016, tan
  22721, tanh 130493 (max 2 ulp, 1563 lanes at 2), cbrt 86727 (+64 NaN-payload lanes). So the
  stubs are not fdlibm: about 2% of lanes for sin, cos and tan, 8% for cbrt, 12% for tanh.

## 3. The design

### 3.1 The stubs, function by function

The ns figures below are predictions from operation counts read in the source; none is
measured.

* Pure SSE2 double arithmetic: add, sub, mul, and for tan and tanh one `divsd`. No FMA
  instruction in any of the five files (grep: none). No x87. No AVX. Rounding is the default
  round-to-nearest-even; no MXCSR changes.
  So the stubs are IEEE-exact sequences of separately rounded ops. The Vector API's lanewise
  add/sub/mul/div are IEEE-exact and not contracted, so a port reproduces the bits PROVIDED the
  exact operation order and grouping of the stub is reproduced (including the compensated
  sums). A port must NOT use `Fma` nodes here; this is the opposite of the aarch64 case (sec. 8).
* Packed (2-wide) ops are used for scheduling, each half an independent value. Counting a packed
  op as two lane-flops gives the upper bounds below.
* Integer work: classification by the top 16 bits of the double (sign, exponent, 4 mantissa
  bits), sign copy by AND/OR with a sign mask, double-to-int by truncating convert (sin, cos,
  tan) or round-to-nearest convert (tanh, `cvtsd2siq`). All are available as 64-bit-lane
  integer and convert nodes (`ReinterpretLane`, `ConvertLane`, `RoundToIntegral`).
* sin/cos/tan large-argument path: Payne-Hanek-style reduction from a table of the bits of 2/pi,
  64-bit integer multiply with carry chains and normalization, looping; then it rejoins the main
  evaluation. Not vectorizable in any sensible form; stays a per-lane call.
* Vector API gather in JDK 25: `DoubleVector.fromArray(species, double[], offset, int[] indexMap,
  mapOffset)` takes the index map as an int[] ARRAY (verified in the JDK source tree), not an
  index vector. A port stores the index vector to a scratch int[] and gathers; C2 may or may not
  elide the round trip. Varka's IR has no table node today: the existing fdlibm ports
  (`VarkaMathPort`) are table-free (polynomials with literal constants through `Constants`,
  blends via `IfElse`/`Cond`, per-lane finishing via `MathFinish`). A table-lookup IR node and
  its emitter lowering would be new work shared by all five ports. The only related thing in the
  emitter is `selectFrom` (in-register permute, up to two vectors of entries).
* Existing IR that helps: `IfElse` and `Compare` (blends), `MathFinish` (finish the rare lanes
  by a call: this is the model for the Payne-Hanek and special lanes), `ReinterpretLane`,
  `RoundToIntegral`, `ConvertLane`, `BitOp`, `ConstDivide` (for cbrt's exponent div 3).

#### sin

1. Ranges: main path 2^-252 <= |x| < 90112 (top-word window test). Below the window: a tiny-
   argument form (two sub-arms: for the smallest magnitudes one multiply by a constant just
   under 1; otherwise a scale-up, subtract, scale-down), and zero. Above: NaN/Inf give NaN
   (one arm); finite |x| >= 90112 go to the large-argument path.
2. Reduction: x = N*(pi/32) + r with |r| <= pi/64. N from a multiply by 32/pi, add a half with
   x's sign (round half away from zero), truncating convert. 3-part Cody-Waite
   (two 32-bit parts so N*P is exact for |N| <= 932560, one 53-bit part), producing r, and a
   correction c carried through. Done at full accuracy on every lane: branch-free. Large path
   (Payne-Hanek): |x| >= 90112; on |x| < 1e5 that is x in [90112, 1e5), about 10% of a
   uniform [0,1e5) draw but ~0 for typical data (angles, radians within +-1000).
3. Table: 64 entries x 4 doubles (an offset and three sine and cosine parts; 2 KB), index = N mod 64, shared
   with cos. A vector form: 1 index computation (and, shift or index = N&63), then 4 gathers
   per lane (one per field), or 4 `selectFrom` rounds of 4 registers each.
4. Order details: the stub sums in four parts (hi, med, pols, corr) with two compensated
   (Knuth two-sum style) summations and a fixed final sum order; the degree-7 polynomial is evaluated
   in a fixed split of even and odd parts. Bits depend on that order: reproduce it literally, do not
   regroup. No FMA, no x87. Sign handling by bit AND/OR of the input.
5. Per-lane fallback: |x| >= 90112, NaN, Inf (NaN arm could be a blend: result is a NaN; check
   the payload/sign rule against `nanPayload` in VARKA-587), plus possibly the tiny and zero
   arms if not blended. Fraction on ordinary data: ~0 (angles, coordinates). On wide-exponent
   random data (VARKA-587 draws bits over exponents -750..750) most lanes are |x| huge or tiny
   and the fraction is large (the tiny arms are blendable, the huge ones are not).
6. Cost: main path ~27 scalar + 15 packed fp ops = about 57 flops upper bound, 2 converts,
   4 gathers, ~8 integer/blend ops. An fdlibm sin port (reduction + 6-coefficient kernel + quadrant
   blend) is roughly 35 flops, 0 gathers. So ~1.6x the flops plus 4 gathers per lane.
7. Verdict: FEASIBLE WITH CAVEATS (needs a table/gather IR node; large-argument lanes per-lane).

#### cos

Same structure, same table, same constants as sin; it differs in the index offset (N shifted
by a quarter turn, i.e. +16 mod 64) and the small-argument arm: for |x| below the window the
result is 1 - |x| (one op, blendable); no tiny scaling arms. Large path as sin.
1-6: as sin; flops ~57 upper bound (27 scalar + 15 packed), 4 gathers on the shared table.
7. Verdict: FEASIBLE WITH CAVEATS, built together with sin (one reduction, one table; sin and
   cos in one query, e.g. haversine, can share the gathers only if the same N, which is not the
   case for different arguments).

#### tan

1. Ranges (top-word windows): main path about 0.10 <= |x| < 1.28e4 (I derived the endpoints from
   the window test, one top-word step is 1/16 of an octave; verify by test). Below: a small-
   argument odd polynomial (degree 11, 5 terms, pure mul/add, no table) for |x| from about 2^-29
   up to the main window; then a tiny arm (scale-up/add/scale-down) below 2^-29; zero; NaN/Inf
   give NaN; |x| >= the window top goes to Payne-Hanek. So a vector form has 4 arms to blend.
2. Reduction: x = N*(pi/32) + r with N mod 32 selecting a breakpoint (tan has period pi).
   Same style (3-part Cody-Waite, packed as two lanes with two different constant sets because
   a coarse and a fine multiple are computed together), branch-free in the window; large path
   Payne-Hanek, taken for 1.28e4 <= |x| < 1e5 (rare on ordinary data).
3. Tables: 32 blocks of 22 doubles (5632 bytes): 16 polynomial coefficients (2 of them always
   zero, kept for SIMD regularity) plus 6 per-breakpoint constants (T_hi, T_lo, sigma, T_hl, tau,
   mask). Index from N mod 32 times a 176-byte block stride. Gathers on the main path: the
   non-zero 14 coefficients + 6 constants = 20 gathers per lane (the stub loads 22 doubles).
   This is the main cost driver; a `selectFrom` form needs 32 entries = 4 registers per field.
4. Order details: polynomial deg 15 split into even/odd halves evaluated as packed pairs, r^8
   multiplied last; reciprocal of the reduced argument is a SINGLE division whose divisor is
   first rounded down by a mask to a shorter significand (so the quotient's error is
   controlled), then a compensated High + Med sum, then low parts, then a final sum; tau is
   -1 or 0 (decides whether the reciprocal is used, a data-dependent multiplier, not a branch).
   Lane divide (`div` on vectors) is IEEE-exact. No FMA, no x87.
5. Fallback: Payne-Hanek lanes, NaN/Inf; the small and tiny arms are blendable. Fraction on
   ordinary data ~0.
6. Cost: ~29 scalar + 29 packed = about 87 flops upper bound, 1 divide, 3 converts, 20 gathers,
   ~10 integer ops, plus the small-argument polynomial (~14 flops) if |x| < 0.1 lanes occur
   (it is blended; computing both arms costs ~100 flops). An fdlibm tan (reduction + kernel_tan,
   ~1 division) is ~45 flops + 1 div. So ~2x the flops, 20 gathers, one division as in fdlibm.
7. Verdict: FEASIBLE WITH CAVEATS, but the most expensive and gather-bound of the five; the
   benefit over the call (which includes about 20 ns per row for libm calls) is smallest here
   after tanh and depends on gather throughput (slow on Zen 3 AVX2).

#### tanh

1. Ranges: |x| >= 22 gives +-1 (blend, with the sign); NaN gives NaN; Inf gives +-1;
   main 2^-4 <= |x| < 22; Taylor arm 2^-64 <= |x| < 2^-4 (odd poly through x^13, 6 terms, no
   table); |x| < 2^-64 returns x (denormal inputs: a tiny arm); zero returns zero.
2. Reduction: x*log2(e) with log2(e) split into a 26-bit high part and a double low part; |x|
   split into a 26-bit upper and lower part by a bit mask so the high product is exact;
   k+f from a round-to-nearest convert of the high product scaled by 2^9 (k integer, f has 8
   bits); r the remainder, |r| < 2^-9 + 2^-14. Branch-free in the main range. No large-argument
   path (it saturates at 22).
3. Table: 256 entries x 2 doubles (Tn, Dn: 4 KB), indexed by f (8 bits). 2 gathers per lane (or
   one gather of an adjacent pair loaded as a pair; the Vector API needs two). Small constant
   sets (6 doubles) are literals.
4. Order details: an exponential of -2|x| from a table pair times a degree-5 polynomial; the
   scaling by 2^{-k} is made by building a power of two in the exponent field with integer
   ops (`pinsrw`, shifts); the reciprocal R of (1 + T0 + p T0) is a single division, then
   truncated by a bit mask to 35 significant bits; the result is that reciprocal times a
   short sum plus correction terms, sign applied at the end. Round-to-nearest convert (not truncate). No FMA.
5. Fallback: none required for correctness; every arm is a closed form. A vector form can blend
   all arms; 0 per-lane lanes on any data. Fraction: 0.
6. Cost: ~40 scalar + 5 packed = about 50 flops, 1 divide, 1 convert, 2 gathers, ~8 integer ops.
   Varka's existing tanh port (s_tanh.c over expm1: ~40-50 flops, 1 divide) is similar; the
   stub is about the same cost plus 2 gathers (the port measured 2.5 ns/row; expect 3-4).
7. Verdict: FEASIBLE (needs the gather node; no per-lane lanes). Best candidate: the biggest win
   (21.1 ns -> ~3 ns), and the one where stubs differ from fdlibm most often (12% of lanes).

#### cbrt

1. Ranges: zero and NaN: result is x (one branch); +-Inf: result x; denormal inputs: scale by
   2^63 first, then the main path with an exponent correction; all other: main path. No other
   arms.
2. Reduction: x = 2^(3k+j) * 1.b1..b52 (j in 0..2); k = exponent / 3 by a 32-bit multiply with a
   magic constant (an integer divide by a constant, supported by `ConstDivide`), j the remainder.
   Then a mantissa-indexed reciprocal r = (m - m_trunc) * rcp[b1..b5] using the top 5 mantissa
   bits. Branch-free except the denormal arm. No large-argument path.
3. Tables: 3 tables: reciprocal (32 doubles, indexed by the top 5 mantissa bits, 256 B), cbrt
   values T[j][b1..b5] (3 x 32 doubles = 768 B) and corrections D[j][b1..b5] (3 x 32 = 768 B).
   3 gathers per lane (index j*32 + b).
4. Order details: a table value plus a correction, scaled by a power of two, with a degree-7
   polynomial evaluated as packed pairs; 2^k built by integer exponent arithmetic. No
   division, no FMA.
5. Fallback: none required (zero, NaN, Inf, denormal are blendable; the denormal arm needs both
   scales computed or a blend of two reduced inputs). Fraction 0.
6. Cost: ~10 scalar + 8 packed = about 26 flops, 0 divides, 3 gathers, ~15 integer ops (exponent
   split, magic multiply, exponent rebuild). Cheaper than any fdlibm port. Estimated like a
   cheap exp port plus 3 gathers.
7. Verdict: FEASIBLE (needs the gather node; least arithmetic of the five).

### 3.2 What is deliberately unchanged

Its own header calls it "an optimized version of fdlibm sin/cos adapted for AARCH64": the same
algorithm as the C `sin/cos` (reduction by `__ieee754_rem_pio2` with a medium path and a large
path, then kernel_sin/kernel_cos), with tables reshaped for loads, loops unrolled and vectorized,
and "NOTE" lines marking differences. The listed NOTEs are mostly bookkeeping (moving
`y[0] = r-w` earlier, removing already-done checks, converting the int 2/pi table to doubles,
moving coefficients into a table, specializing for prec=2). The code uses fused multiply-adds
(`fmadd/fmsub`) in the reduction (the scaled-integer step, `w`) and in the kernel polynomials
where fdlibm's C has separate multiply and add; the NOTEs do not list FMA. That is the source of
last-bit differences. It was not designed to be bit-identical to StrictMath.
Measured (VARKA-587, `VARKA-587-math-host-arm.txt`, Neoverse N2, JDK 25, 1,048,576 inputs): sin
differs from fdlibm on 54,794 value lanes (+125 NaN-payload lanes) and cos on 29,538 (+125); max
1 ulp; tan, tanh and cbrt agree with fdlibm on aarch64 (no intrinsic). Nothing more is needed to
settle it. Consequence for Varka: aarch64 sin/cos stay per-lane Math calls; an exact port of this
one would need FMA lanes and the stub's reduction details, a separate row.

### 3.3 Registered op counts

| fn | main path | per-lane lanes | fp ops/lane (ub) | div | gathers | table size |
|---|---|---|---:|---:|---:|---|
| sin | 2^-252 <= abs < 90112 | abs >= 90112, NaN, Inf | ~57 | 0 | 4 | 64x4 doubles, 2 KB |
| cos | same | same | ~57 | 0 | 4 | same table |
| tan | ~0.10 <= abs < 1.28e4 | abs >= 1.28e4, NaN, Inf | ~87 (+14) | 1 | 20 | 32x22 doubles, 5.6 KB |
| tanh | 2^-4 <= abs < 22 | none | ~50 | 1 | 2 | 256x2 doubles, 4 KB |
| cbrt | all normal | none | ~26 | 0 | 3 | 32+96+96 doubles, 1.8 KB |

Gather cost is the main unknown. Each gather is 4 element loads at 256 bits or 8 at 512, through
an int[] index map (sec. 1). Gather throughput is host-dependent (Zen 3 AVX2 is slow, EPYC 7763
is the benchmark runner). A measurement (not done here) of a 4- or 20-gather microkernel on the
laptop (Zen 5, AVX-512) and the EPYC would settle whether tan beats the 21 ns call.

## 4. Files

None: this row writes no code.

## 5. Tests, and what each is for

None: no code. A port (rows 773, 774) must be compared bit for bit with `Math`
over billions of inputs per function (section 7).

## 6. The measurement

None. The counts in 3.3 are estimates from the source.

## 7. Risks

* Exactness is feasible in principle for all five: the stubs use only IEEE add/sub/mul/div and
  integer tricks, no FMA or x87, so a faithful operation-for-operation port gives the same bits
  on any host (Vector API ops are exactly rounded). The risk is transcription (hundreds of
  constants, fixed grouping), which a derived port must prove by test against the stub over
  billions of inputs, including bit-pattern NaN/zero/denormal edges, per function.
* Per function: tanh FEASIBLE (no per-lane lanes, ~3 ns expected vs 21.1 call); cbrt FEASIBLE
  (cheapest); sin and cos FEASIBLE WITH CAVEATS (large arguments per-lane, 4 gathers); tan
  FEASIBLE WITH CAVEATS (20 gathers, 4 arms, large per-lane; payoff unproven).
* Common prerequisites: a table-lookup (gather) IR node and emitter lowering through an int[]
  index map; a bit-for-bit comparison harness against the stub on x86 (VARKA-587 harness).
* Licensing: the stubs are GPLv2 only. A port made from the algorithm descriptions alone cannot
  reproduce the bits: the reduction constants, table values and polynomial coefficients are
  not in the descriptions (they name only what is stored). Deriving them independently
  (regenerating the 64-entry sin table, tan's 32 minimax sets, cbrt/tanh tables) is possible
  in principle, but matching the stub's coefficient rounding bit for bit is an inverse problem
  with no guarantee. So the exact route in practice requires copying or mechanically
  translating the constants, which is the owner's licensing decision. Amended (section 1.1):
  Intel's BSD-licensed copy supplies the same constants and bits, so no GPL code is needed.

## 8. Sequencing

Both roads (section 1.1). The Spark proposal is SPARK-62895, open as apache/spark#61435
(section 1). The port is rows 772, 773 and
774, in that order: the gather node first, then `tanh` and `cbrt`, then `sin` and `cos`; `tan` waits
for row 772's gather throughput.

## 9. Outcome

HotSpot uses one x86-64 stub per function on all three tiers (interpreter, C1, C2), gated only
by a default-on diagnostic flag and plain SSE2, so every x86 host answers with the same bits.
Those stubs use only separately rounded IEEE add, sub, mul, one division (tan, tanh) and
integer bit tricks, with no FMA and no x87, so a Vector-API port that keeps each operation and
grouping gives the same bits; a port of tanh and cbrt needs no per-lane calls, sin and cos need
them only for |x| >= 90112 (and NaN/Inf), tan for |x| >= about 1.3e4. The cost is table lookups
(sin/cos 4 gathers per lane, tanh 2, cbrt 3, tan 20) plus 26 to 87 flops per lane, so tanh looks worth doing (about 3 ns against the call's 21.1),
cbrt too (cheapest of the five; its per-lane call was not measured), sin/cos likely (about 4
to 6 ns), tan doubtful
until gather throughput is measured. A new gather IR node is the shared prerequisite. The blocker this
section first named, that the exact constants and tables exist only in the GPLv2 sources, was
wrong: Intel's BSD-licensed copy gives the same bits (section 1.1). On aarch64 the
sin/cos intrinsic is an FMA-fused fdlibm that differs from StrictMath (VARKA-587: sin 54,794 and cos
29,538 of 1,048,576 lanes) and stays a per-lane call.
