# VARKA-798: Fused forms that lose at two 64-bit lanes: name the cause, decline, then mask-free kernels

## 1. Where this came from

Row 798, filed 19 December 2026 from part 343r (`VARKA-343.md`, "The two-lane rule at 128 bits:
missed"). `benchmark.yml` run 50452346773 of `VarkaFloatingCastBaselineBenchmark` on an EPYC 7763
at `-XX:MaxVectorSize=16` (`sql/core/benchmarks/VarkaFloatingCastBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`)
reads the section `DOUBLE CAST(x AS INT), ANSI` fused whole at 22.6 M rows/s against the row
path's 23.4 with no nulls, and 15.8 against 24.0 with one row in ten null, while the LEGACY
sibling `DOUBLE CAST(w AS INT)` runs 109.9. This sheet is the row's first step only: the cause.
No code changed.

## 2. Evidence

**The reproduction is the EPYC's kernel.** The laptop has AVX512DQ, so the run pins
`-XX:MaxVectorSize=16 -XX:UseAVX=2` and `spark.sql.codegen.varka.emit.useAVX=-1` (a `-D` of the
config key reaches the session through `SparkConf`). Its output lists the same eight fused
sections as the EPYC file ("fuses whole on the varka on arm"), and the kernels bake
`DoubleVector.SPECIES_128` (two lanes) and `IntVector.SPECIES_128`. The laptop's rates are
higher than the EPYC's and the ratios the same: ANSI about 1.0X the row path, LEGACY about 3.8X
(exploration only, not committed). Command:
`flock ~/varka-ops/heavy.lock build/sbt -batch "project sql" 'set Test/javaOptions ++= Seq(...)' "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaFloatingCastBaselineBenchmark"`.

**The kernels differ by the guard.** The class dump (`spark.sql.codegen.varka.classDumpDirectory`,
`javap -c -p`) of the ANSI kernel's `loopDense0`, two rows an iteration, holds per iteration:

    DoubleVector.compare(GE, -2.1474836489999995E9)   DoubleVector.compare(LE, 2.1474836479999998E9)
    VectorMask.and   VectorMask.not   VectorMask.or (into the loop-carried mask)
    convertShape(D2I, IntVector.SPECIES_128, 0)   IntVector.intoMemorySegment

and, after the loop, `VectorMask.anyTrue`. The LEGACY kernel is the load, `convertShape(D2I)`
and the store alone: no compare, no mask.

**C2 cannot compile the guard's vector ops.** `-XX:+PrintInlining` on the ANSI `loopDense0` (the
C2 compile, level 4) reads, for each of those calls, `VectorSupport::compare`,
`VectorSupport::binaryOp` (the mask's and, or, not), `VectorSupport::fromBitsCoerced` (the mask's
broadcast) and `VectorSupport::test` (`anyTrue`): `failed to inline: failed to inline
(intrinsic)   failed to inline: static call node changed: trying again`, twice. The loads,
`convertShape` (`VectorSupport::convert`) and the store are `(intrinsic)   late inline
succeeded`. `-XX:+PrintIntrinsics` names the reason:

    ** not supported: arity=2 op=comp/7 vlen=2 etype=double ismask=usestore
    ** not supported: arity=2 op=comp/5 vlen=2 etype=double ismask=usestore
    ** not supported: arity=2 opc=433 vlen=2 etype=long ismask=1 is_masked_op=0   (mask and/or)
    ** not supported: arity=2 op=test/4 vlen=2 etype=long ismask=1                (anyTrue)

**HotSpot's source says why** (jdk-25-ga, `src/hotspot/cpu/x86/x86.ad`,
`match_rule_supported_vector`): `Op_VectorLoadMask` and `Op_VectorStoreMask` return false when
`vlen == 2` ("Implementation limitation"), and a mask of a 64-bit lane type is held, without
AVX512, as a stored boolean vector (`VecMaskUseStore`), which needs both. So at two 64-bit lanes
on an x86 host with no AVX512, every `VectorMask` operation falls to the Java fallback of the
Vector API (`Double128Vector$Double128Mask`, a boolean array behind an object), per iteration
and not intrinsified. At 256 bits a double has four lanes, the rule does not apply and the
section is 4.6 times the row path; with AVX512VL masks are k registers and it does not apply.

**What is ruled out.** Not the error path (the kernel branches once after the loop, on the
accumulated mask, and the benchmark's data never raises); not boxing of the value vectors (the
loads, convert and store inline); not a scalar fallback of the batch (the plan is `WHOLE` and the
kernel runs). Not measured: an allocation count (JFR). The mask fallback is the inference from
the failed intrinsics, not a counted allocation; a first fix measures it by its rate.

**The null case (inferred, not read).** No `PrintIntrinsics` of `loopMasked0` was taken. The masked body (`loopMasked0`) adds `VectorMask.fromLong` of the validity
word and a mask `and` per iteration, which would be more unsupported mask ops, so the larger loss (0.66
times) is expected; the first fix's measurement settles it.

## 3. Cause

The ANSI form's range guard (`GuardedRange` over a double, `VarkaVectorWalk.emitFloatingRangeMask`,
two `compare`s, `and`, `not`, `or` into the accumulator, `anyTrue` after the loop) is built from
`VectorMask` operations, and C2 on x86 without AVX512 does not intrinsify any mask operation at
two 64-bit lanes. The conversion itself is fast (the LEGACY sibling is 4.9 times the row path).
The limit is already on record (`VARKA-503.md` 1; `skills/vector-api-and-width.md`, "Masks at
two 64-bit lanes have no lowering on x86"); what is new is that the ANSI cast guard is built
on it. The same limit makes the BOOLEAN filter at two lanes slow, which `declineTwoLaneConditions`
already declines.

## 4. Proposed fix options

1. **A mask-free guard at two lanes (preferred; small to medium).** The dense loop keeps the
   guarded column's lane-wise min and max in two vectors (`Analysis.accumulatesRange`,
   `VarkaVectorWalk.emitRangeAccumulate`, today for the int-lane day guard alone) and compares
   them once after the loop. `DoubleVector.min` and `max` propagate NaN, and two doubles are
   expected to intrinsify at two lanes (not checked: no `PrintIntrinsics` read of `min` at
   `vlen=2`; Java's NaN and -0.0 rules may lower to a compare-and-blend, so model it first, as
   `plans/m8/results/VARKA-600/NarrowL2F600.java` models the mask-free ops), so a NaN or an out-of-range lane still declines
   the batch. Extend `guardsStoredValues` to a floating column guard, with `Overflow.FAIL`. Cost
   to settle: a null row's stored value would condemn the batch (the day guard accepts this,
   `Analysis.guardsStoredValues`: slower, never wrong), so the masked body needs the same
   decision; a value under a null is not promised to be in range (not checked here), so a one-in-ten null
   column could decline batches, and the null case would need the validity applied by a blend, which is
   a mask op again. Expected effect: the dense section goes to the LEGACY kernel's rate plus two
   vector ops (a guess of about 4x the row path, to be modelled); the null section is the open question.
2. **Compare on the long lane (small).** Reinterpret the doubles as longs and test the range
   with lane-wise integer arithmetic into a vector accumulator, avoiding `VectorMask`. A 64-bit
   integer compare is a mask op too, so this needs the arithmetic form (sign bit of a
   subtraction), which has no 64-bit min or max on AVX2 either; larger than option 1.
3. **Decline at two lanes (smallest; the owner's word).** The row's second "done when": the
   form declines where the vector is two 64-bit lanes on x86 without AVX512, as
   `declineTwoLaneConditions` does for the BOOLEAN filter. Expected effect: 1.0X at both
   densities instead of 0.97 and 0.66, no loss, no gain.

Arm's two-lane species (NEON, `isa=arm` at 128 bits) is not read here: option 3's host test must
say whether the loss shows there before it reuses `declineTwoLaneConditions`.

## 5. Next step

Build option 1 for the dense body, measure on the EPYC 7763 at 128 bits (`benchmark.yml`, extra
Java option `-XX:MaxVectorSize=16`), and decide the masked body by that run; ask for option 3's
word if the null density cannot reach 3 times the row path. The same limit holds for every other
fused kernel that uses a mask at two 64-bit lanes on AVX2: the width audit (rows 374 and 376) already holds the per-cell census, so check it before filing one.

## 6. Other forms that lose at two lanes (19 December 2026)

A second reading, asked for after the 128-bit arithmetic run (`benchmark.yml` run 50494500943,
`VarkaFloatingArithmeticBaselineBenchmark`, EPYC 7763, `-XX:MaxVectorSize=16`, merged as #2276)
showed four more forms under the row path. The measurements are in
`results/VARKA-798/two-lane-intrinsics-by-form.txt` (what C2 declines, per form) and
`results/VARKA-798/SignumTwoLane798.java` (a JDK-only model of `signum`). The owner widened row 798
to these forms on 19 December 2026 (the row's text: 798a declines at two long lanes the fused
forms with no mask-free kernel that read under the row path or gain nothing within the run's
noise; 798b builds the mask-free kernels this sheet names).

### 6.1 History: not a regression, the sections started to fuse

`git log --follow -p` on `VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`
holds two versions. The first, #1228 (`433a8edff5a`, 31 October 2026, run 41159168035 on commit
`0ec82557973`, `varka-342-baseline`), was "timed before row 342 fused anything": both arms are
Spark's row path, so every section reads 1.0x (the benchmark's own javadoc says so; its header
has no "fuses whole" notes). The second is #2276 (`bee1496caeb`, 19 December, commit
`60801f4bdd3`): every section declares `Fusion.WHOLE`, and the header notes that each "fuses whole
on the varka on arm, so it times a kernel there". The fusing landed after the October file:

| form | fused by | October 128-bit (row / varka on, M rows/s) | 19 December 128-bit |
| :--- | :--- | :--- | :--- |
| `signum(x)` | #1248 `7346935ce65`, 1 November | 26.6 / 26.8 (null 25.5 / 25.6) | 27.2 / 5.6 (null 25.5 / 4.8), 0.2x |
| `ym * x` | `e2b104844af`, authored 20 November (342d); reached master with #2192, 14 December | 19.7 / 19.7 (null 18.2 / 18.4) | 19.3 / 13.4 (null 18.7 / 10.9), 0.69x, 0.58x |
| `dt / x` | `27c4bb3fc5a`, merged by #2258 on 19 December | 18.7 / 18.8 (null 19.5 / 19.3) | 18.5 / 4.2 (null 19.4 / 2.5), 0.23x, 0.13x |
| `x / y` ANSI | #1248, 1 November | 19.3 / 19.0 (null 21.3 / 21.4) | 19.8 / 37.1 (1.9x); null 21.7 / 22.2 (1.0x) |

So the 1.0x of October meant "not fused". No fused kernel got slower between two measurements:
there is no 128-bit run of these sections between 31 October and 19 December (no results file
or plan note holds one), so the history is two endpoints, a row path and a kernel. That the kernels
were slow from the day they fused is inferred, from the `signum` form being the one #1248 built
(three compares and two blends, `VARKA-342.md` 5.1 and `results/VARKA-342-signum-ops.txt`) and
from the mask cause below, which does not depend on the date; the emitted bytes were not diffed
across the period. The row
paths moved -2.3% to +8.5% between the files (host drift is not the cause), and the same sections
at 256 bits (`VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc7763-results.txt`, run
50474227531) are fast: `signum` 141.0 against 27.3 (5.2x), `ym * x`
111.3 against 20.3, `dt / x` 103.5 against 18.6, `x / y` ANSI 74.1 against 19.8. The other
128-bit floating files (`VarkaFloatingBaselineBenchmark`, `VarkaFloatingCastBaselineBenchmark`)
hold no `signum` or interval row. Master's `VARKA-342.md`, section 10 "342r results", already records these misses ("recorded, no row
opened") and the A.7 (3) prediction of the 342r sheet, "masks at two 64-bit lanes fall back on x86", which the cause
below confirms for `signum` and `dt / x`; the loss is larger than the prediction's 0.7 band.

### 6.2 Reproduction at the EPYC's kernel

`-XX:MaxVectorSize=16 -XX:UseAVX=2` and `-Dspark.sql.codegen.varka.emit.useAVX=-1` (as section 2;
the `dt / x` section sets emit level 2 in its own conf, so its list is taken at level 2),
the benchmark class with its sections filtered by a scratch system property (not committed). Each
section listed "fuses whole on the varka on arm" and the kernels bake `DoubleVector.SPECIES_128`.
Laptop rates (`results/VARKA-798/laptop-rates-two-lane.txt`, one JVM, six sections): `signum` 9.1
against 42.9 (0.21x), with nulls 8.3 against 41.2 (0.20x); `dt / x` 6.1 against 30.8 (0.20x);
`ym * x` 24.6 against 30.4 (0.81x); `x / y` ANSI 56.2 against 34.1 (1.6x), with nulls 34.3 against
35.7 (0.96x). The ratios match the EPYC's, as in
section 2. One section a JVM with `-XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation
-XX:+PrintInlining -XX:+PrintIntrinsics -XX:CICompilerCount=2`: one C2 thread keeps the compiles
from interleaving, so a block of lines after one method's level-4 compile line is that compile's
(read whole for `signum`; for the other forms the lines after the plain compile line, with the
OSR compile's among them for `dt / x`). The sites are therefore upper bounds, and a failed site
prints once or twice, so the counts are not exact.
These runs are the laptop's; the EPYC's own `PrintIntrinsics` was not read.

### 6.3 `signum(x)` (0.2x): the whole form is masks

The emitted `loopDense0` (javap of the class dump) computes `IfElse(x = 0.0 OR isnan(x), x,
IfElse(x < 0.0, -1.0, 1.0))` (`VARKA-342.md` 5.1) in the Vector API's mask calls: four
`DoubleVector.test(IS_NAN)`, three `compare` (two `GE`, one `EQ`), three `or`, three `not`, two
`and` and two `blend`, per two rows, and no guard and no accumulated mask. `test(IS_NAN)` is not a
single call: its Java body (`DoubleVector.testTemplate`, jdk-25-ga) is `bits.and(MAX)`, then a
`LongVector.compare(GT, 0x7ff0...)` and a mask `cast` from the long mask to the double mask. The
level-4 compile of the loop prints, once per failed site and twice for the retry:

    ** not supported: op=comp/1 vlen=2 etype=long ismask=usestore     (the IS_NAN's long GT; 4 sites)
    ** not supported: op=cast/1 vlen1=2 etype1=long ismask=1          (its mask cast; 4)
    ** not supported: op=comp/7 etype=double (GE, 2) and comp/0 (EQ, 1)
    ** not supported: opc=433/435/437 etype=long ismask=1             (mask and, or, xor for not: 2, 3, 3)
    ** not supported: op=broadcast etype=long ismask=1                (the all-true mask of not: 3)
    ** not supported: op=blend vlen=2 etype=double ismask=useload     (2)

`PrintInlining` agrees in the window read (`results/VARKA-798/signum-printinlining.txt`):
`VectorSupport::compare`, `binaryOp`, `fromBitsCoerced` and the mask `convert` have sites that
read "failed to inline (intrinsic)", beside sites of the same methods that inlined (the mask-free
broadcasts and arithmetic). That is about 24 declined sites an iteration; the EPYC's 359 ns an
iteration (179.5 ns a row, against 7.8 for `-x`) over 24 sites is about 15 ns a site (arithmetic
on the file's number; the fallback's cost per call is not measured and no allocation count was
taken). The reason is section 2's: a mask of a
64-bit lane is a stored boolean vector (`VecMaskUseStore`) at two lanes on x86 without AVX512, and
`Op_VectorLoadMask`/`Op_VectorStoreMask` are refused at `vlen == 2`. So the loss here has no
guard and no accumulator: it is the form's own value computation.

**A mask-free form exists, modelled.** `SignumTwoLane798.java` (`jdk.incubator.vector`, arrays, not
Varka code) times a reduced form of the kernel's masks (one `IS_NAN` test, `EQ` and `LT` compares, two
blends; the kernel has four tests and three compares) against one that uses long lanes only: with `a = bits &
MAX`, `nz = (a | -a) >>> 63` (1 where `x` is not a zero), `nan = (INF - a) >>> 63` (1 where
`|x|` is over infinity), `m = -(nz & ~nan)` and `r = (bits & ~m) | (((bits & SIGN) | ONE) & m)`.
At `-XX:UseAVX=2 -XX:MaxVectorSize=16` on the laptop (`results/VARKA-798/SignumTwoLane798-output.txt`):
both forms bit-identical to `Math.signum` on 2^20 values, the 13 edge values (both zeros, NaNs with
a payload, both infinities, the extremes, the subnormals) and a seeded random draw; 23.3 and 28.2
ns an element for the mask form against 0.43 and 0.44 for the long form (two steady repetitions; a
model on arrays, exploration, not a result), and the long form's level-4 compile prints no "not
supported" line and no failed `VectorSupport` call (the mask form's prints fourteen "not
supported" lines and twelve failed `VectorSupport` calls). This is `VARKA-342.md` 5.1's
"cheaper signum" candidate taken to its end: that candidate still blends under a mask, this one
does not. The long-lane ops are not the failing ones: the `dt / x` kernel below also runs `LongVector`
`lanewise` `LSHR`, `NEG`, `and`, `add`, `sub` and the `reinterpret` calls at two lanes, and none
is on its declined list.

798's options: **option 1 (min/max accumulators) does not apply**: `signum` has no range guard to
move after the loop, the masks are its value. Option 3 (decline at two lanes) removes the loss
(1.0x) and also the gain a mask-free kernel would bring, which the model suggests is large but
puts at no number against the row path. A
mask-free lowering of `signum` is a new small option beside 798's, one row.

### 6.4 `ym * x` (0.69x, 0.58x with nulls): the 798 guard, plus masks in the rounding

The `loopDense0` is `I2D`, a multiply, the `GE`/`LE` compares against the interval's bounds,
`and`, `not`, `or` into the loop-carried mask, then `D2I`, then, in the value path, `I2D` back, a
subtract, two `LE` compares, each `toLong` then `fromLong`, two `IntVector.blend`s and an `add`
(the rounding's correction, read from the class dump: bci 301 to 399), and `anyTrue` after the
loop. The first half is section 2's guard
(`VARKA-343.md` 343b2a, `emitFloatingRangeMask`: inferred from the shape of the calls in the class
dump; the emitter's code was not read for this form). `PrintIntrinsics` lists `comp/5` (LE), `comp/7` (GE), the long mask and, or, xor, the broadcast
masks and `test/4` (`anyTrue`): the cast's set, with the rounding's `LE`s. The
line `op=cast#465/3 vlen2=2 etype2=long` is `VectorMask.toLong`: HotSpot prints it from
`inline_vector_mask_operation` (`vectorIntrinsics.cpp:604`, opcode 465 `VectorMaskToLong`), where a
double mask reports its element type as long; so the two `toLong` calls are declined too. The loss
is mild (0.69x against the cast's 0.97x and signum's 0.2x), consistent with fewer declined sites
than `signum`'s 24: the log lists nine kinds, about a dozen sites by an upper bound (guard: two
compares, `and`, `not`, `or`, broadcasts; rounding: two compares, two `toLong`). The rounding's
two `fromLong` and two `IntVector.blend` are in the class dump and are not on the log's list, so
they are not counted as declined. The null body (0.58x) was not read: its extra mask calls are
inferred.

798's options: **option 1 covers the guard half only** (a double compared with two bounds, the
cast's guard) and leaves the rounding's compares and `toLong`s, which are in the value, so
`ym * x` would improve and not become a mask-free kernel; option 3 applies whole. The two-lane
rule of `VARKA-342.md` part 342r's sheet, `floatingScaled`: `if (sink.declinesTwoLaneChecks())
return sink.decline(TWO_LANE_CHECK_REASON, whole)`, is the same decline as 798's option 3,
already triggered (0.69x) and not yet built.

### 6.5 `dt / x` (0.23x, 0.13x with nulls): a long-lane assembly built on masks

Its section runs at emit level 2 (the benchmark sets `emit.useAVX=2`: on an x86 session level 2
takes the `D2L` assembly, 343b2b; `VARKA-342.md`, part 342r's sheet). The kernel (`loopDense0`, 693 bytes) holds
`LongVector` `lanewise` (eight), `LongVector.compare` (four), `DoubleVector.compare` (seven),
`LongVector.blend` (two), `VectorMask.cast` (five), `or` (seven), `and` and `not` (two each),
`fromLong` and `anyTrue` (one each): the assembly decides the saturation and rounding of the double's
long image with long compares and blends, and guards the result with double compares. The declined
list: long `LT` and `GT` compares, double `EQ`/`GE`/`LE` compares, the long-to-double mask cast, `AndV`/`OrV`/`XorV` on long masks, the mask broadcasts, long `blend`s, and
`anyTrue`. So its loss, 0.23x, is the largest of the interval forms for the same reason as
`signum`: many declined calls an iteration (the count was not taken whole: the two compiles interleave), 236.7 ns a row against the row path's 54.1.

798's options: **option 1 does not cover it**: removing the guard's masks leaves the assembly's own
long compares and blends. Option 3 (decline at two lanes) covers it: the section keeps its
row-path rate. A mask-free `D2L` (a magic-number conversion, or the `signum` model's arithmetic
form for each compare-and-blend) is possible and is bigger than `signum`'s; not modelled. Note
`VARKA-342.md`'s part 342r sheet records `dt / x` at 128 bits as "recorded, not ruled on": a session on that host
does not resolve to level 2 and keeps the unknown level, where `dt / x` declines (`VARKA-343.md`
A.4.5). If so, a user at two lanes who does not set `emit.useAVX` does not run this kernel, and
the 0.23x is the benchmark's pinned level, not the default (taken from those notes, not checked by
a session run).

### 6.6 `x / y` ANSI with nulls (1.0x): the same limit, small

The no-null kernel is fast (37.1 against 19.8, 1.9x) with the divisor's zero test as one `compare`
(`EQ`), one mask `or` into the accumulator and `anyTrue` after the loop: `PrintIntrinsics` lists
all three as declined (`comp/0`, `opc=435`, `test/4`, and two mask broadcasts: five sites), and it
still gains, since the division is a long-latency op that hides them. With nulls the body adds
`VectorMask.fromLong` (the validity word, twice) and an `and`: the declined list of `loopMasked0`
gains the `and` (`opc=433`) and more double-mask broadcasts; the two `fromLong` are in the class
dump and not on the list. The gain goes (22.2 against 21.7). This is the cast's null case again
(section 2, "the null case"): the extra calls are inferred, the rate not decomposed.

798's options: option 1's min/max does not express "no lane is zero"; a mask-free zero test would
accumulate `(a | -a) >>> 63` over the divisor's bits and test the AND after the loop (not
modelled), and the validity lanes would need the same treatment; option 3 would give about 1.0x
at both densities and lose the dense 1.9x.

### 6.7 What this changes for the next step (the owner's)

* One cause, read for each form in the lists of `results/VARKA-798/two-lane-intrinsics-by-form.txt`:
  the mask compares, mask and/or/xor, mask broadcasts, mask casts, `toLong`, `anyTrue` and
  mask-controlled `blend` that these kernels call are declined at two 64-bit lanes on x86 without
  AVX512. The loss grows with the number of declined sites, about 5 (`x / y` dense, 1.9x) to 24
  (`signum`, 0.2x): a reading across four forms, not a fitted model. One caveat on `dt / x`: its
  0.23x is at the benchmark's pinned emit level 2; whether a default session at two lanes runs
  that kernel is from the 342r notes and not checked (6.5), so a row spent on it may fix a
  benchmark-only loss.
* **798's option 1 covers the ANSI cast** (a range guard) **and half of `ym * x`** (its guard, not
  its rounding), **not `signum`, `dt / x` or `x / y`'s zero test**. Option 3's decline covers all of them at the price of their gain.
* `signum` has a modelled, bit-exact, mask-free form worth a row of its own; whether the rest are
  done as 798's option 1 or as mask-free lowerings is the owner's word, and the width audit
  (rows 374 and 376) should hold their cells before a row is filed.

## 8. Sequencing

Two parts, after the owner's widening of 19 December 2026. **798a** first: option 3's decline at
two long lanes for every fused form with no mask-free kernel that reads under the row path or at
break-even (the ANSI cast, `signum`, `ym * x`, `dt / x`; ANSI `x / y` only where the decline can
tell its null case, since it gains 1.9 times dense and 1.02 times with nulls), with a default
two-lane session checked first for `dt / x`, whose 0.23x is a benchmark-pinned kernel (6.5). **798b**
after it: the mask-free kernels, each replacing its decline when its 128-bit run beats the row path:
`signum`'s long-lane form (modelled, 6.3); `x / y`'s zero test (not modelled; bar: its LEGACY
sibling, about 2 times); the min/max range guard for the ANSI casts and `ym * x`'s guard half,
whose first step is a model of two-lane `min` and `max` (section 4: NaN and -0.0 may lower to a
compare-and-blend), before the guard is built. `dt / x` has no mask-free kernel in 798b; its level 3 decline is the narrowed 798b of 8.2. The null bar of 798b is
no slower than the row path with one row in ten null, because option 1 fixes the dense body and the
masked body's validity handling (`fromLong`, a mask `and`) stays a mask operation (sections 4 and
6.6); a kernel that removes it too may claim the dense bar by its own run. Nothing here is built.

### 8.1 Build sheet: 798a (19 December 2026)

**Branch:** `varka-798a` from master. **Title:** `[VARKA-798] Decline signum, double guards and
interval scaling at two lanes`. **Builder:** Sonnet-class; no local JVM (CI verifies). It reuses
the setting that declines the BOOLEAN filter, `declineTwoLaneConditions` (`VarkaAdmission`; a
compile reads it as `DeclineSink.declinesTwoLaneChecks`: x86 with two 64-bit lanes or fewer).

**Premises, each read on master before the edit.** `DeclineSink.declinesTwoLaneChecks` is the one
flag the checked-`BIGINT`, day-time and decimal declines read (`VarkaNodeCompiler`,
`VarkaIntervalCompiler.twoLaneMeasured`, `VarkaTimeCompiler`). `VarkaFloatingCompiler.signum`
builds the `IfElse` of compares; `VarkaFloatingCastCompiler.toIntegral` builds the
`GuardedRange.floating` under ANSI and TRY; `VarkaIntervalCompiler.floatingScaled` is the one body
of `ym * x`, `ym / x`, `dt * x` and `dt / x`, built on `scaledHalfUp`'s guard and rounding
compares. The benchmark's `dt / x` sections pin `emit.useAVX=2` (not at two lanes, by the owner's answer 9(a): below).

**What a default two-lane session does with `dt / x` (read from code, not run).** The default
`emit.useAVX=-2` resolves from the host (`VarkaSessionEmit.resolve`): level 2 only where the
host's conversions fall back (no AVX512DQ) *and* its long species is at least 256 bits
(`MAGIC_MIN_LONG_BITS`); at 128 bits that host resolves to the unknown level, -1; and a host with
AVX512DQ resolves to level 3 at any width. So a default session at two lanes never resolves level
2. At -1 `VarkaKernelPlan.conversionRefusal` refuses the `D2L` and `L2D` that `dt / x` holds, so on
the EPYC 7763 a user who sets nothing already runs `dt / x` on the row path, and the 0.23 times is
the benchmark's pin. **798a therefore declines nothing for `dt / x`**, as the row says. At level 3
(an AVX512DQ host held to 128 bits, as the laptop is under `-XX:MaxVectorSize=16`) the kernel fuses
and runs the guard and rounding compares of `ym * x`, which no run has timed. **The owner's answer
9(a) of 19 December 2026: drop the pin at two lanes.** The benchmark's `dt / x` sections now pin
`emit.useAVX=2` only where the session does not decline two-lane checks, and read `NONE` where it
does, so at 128 bits the section reads as a default session runs it, about 1.0X; the 0.23 times
(0.13 with nulls) of the committed file was a benchmark-only reading, to be replaced by the next
128-bit run. The kernel stays measured by `VarkaWideConversionBenchmark`. A user who sets
`emit.useAVX=2` at 128 bits still gets that slow kernel: 798a leaves it, as the setting is explicit;
declining at level 3 stays the owner's to choose.

**What is declined, and what is not.** Only the forms a 128-bit run measured, as VARKA-612 and
VARKA-729 did: `signum(x)` over a `DOUBLE` (0.2 times); the ANSI `CAST(x AS INT)` of a `DOUBLE`
(0.97, 0.66); `ym * x` with a `DOUBLE` factor (0.69, 0.58). Left fusing, unmeasured at 128 bits:
`try_cast` of a `DOUBLE`, the ANSI cast to a narrow type or to `BIGINT`, a `FLOAT` source (four
lanes at that width), `ym / x` (a division may hide the masks, as the ANSI `x / y`'s does), `ym * f`
with a `FLOAT` factor, `ym * 0.5D` with a literal factor, `dt * x`, `signum` of an interval, and the other builders of a double guard
(`time_from_seconds`, the rounding functions, the decimal cast's bound).

**ANSI `x / y` stays.** Its loss is with nulls only (dense 1.9 times, with nulls 1.02), and the
kernel's dense or masked body is chosen per batch when the plan runs (`runDense` or `runMasked`,
`VarkaMethodNames`), by the batch's validity, so a compile has no way to tell the batches that carry
a null: a nullable column with no null in a batch runs the dense body. A decline would take the
dense gain with it; 798b's mask-free zero test is the fix.

**Steps.**

1. `VarkaKernelPlan`: `TWO_LANE_SIGNUM_REASON` and `TWO_LANE_FLOATING_GUARD_REASON`, beside
   `TWO_LANE_DAY_TIME_CAST_REASON`.
2. `VarkaFloatingCompiler.signum`: decline at the top where `declinesTwoLaneChecks()`.
   `VarkaFloatingCastCompiler.toIntegral`: decline at the top where the mode is `FAIL`, the source
   `DOUBLE`, the target `INT`. `VarkaIntervalCompiler.floatingScaled`: decline at the top for the
   int lane, `MUL` and a `DOUBLE` factor. Each declines before it compiles an operand, so it leaves
   no slot behind.
3. The lists that name the forms: `DeclineSink` (two comments), `VarkaExpressionCompiler.compilePartial`,
   `VarkaAdmission` (two), the `declineTwoLaneConditions` doc in `SQLConf`. No hand-kept list of
   `ADDING_AN_EXPRESSION.md` or `ADDING_AN_OPTION.md` changes; no IR node is added, so none of the
   suites that walk every node type is named.
4. Tests: `VarkaExpressionCompilerSuite` (the compile's reasons with the admission on and off, and
   the forms that keep fusing), `VarkaTwoLaneDefault128Suite.doubleLaneMaskFormsDecline` (a projection
   of the three declined forms beside six that stay fused, on a JVM at 128 bits, answers against
   Spark, `EXPLAIN` holds both reasons), and the two baseline benchmarks' `sections(boolean)` with
   their queries suites, which check the classes with the refusal off and on (the `NONE` class
   skips the batch check, `VarkaSqlBenchmarkBase.requireSection`).
5. No test source uses a form as a declined example. `git grep -n -i 'signum' -- sql/catalyst/src/test
   sql/core/src/test` (a pathspec with a glob in the middle, `'sql/*/src/test'`, matches nothing on
   this tree) finds emitter suites that compile with no host refusal, `VarkaFloatingLaneSuite`, whose
   sessions set the refusal off, and the two benchmarks' suites. `MultiplyYMInterval` is called by
   `VarkaEmitterIntervalScaleSuite` through `scaledHalfUp`, which is not changed, and by Spark's own
   `eval` in `IntervalExpressionsSuite` and `VarkaHarnessParitySuite`.

**CI runs** (no local run): `catalyst/testOnly *VarkaExpressionCompilerSuite`; `sql/testOnly
*VarkaTwoLaneDefault128Suite *VarkaFloatingArithmeticBaselineQueriesSuite
*VarkaFloatingCastBaselineQueriesSuite`. Generated files that go stale, and that
`dev/varka_regen_generated.sh --all` rewrites, so the first Build's generated-file checks are red
until it has run: the coverage blocks of `docs/sql-varka.md` (their "not emitted" column gains the
two reasons), the two-lane census `results/VARKA-612-refused.txt`, `width_audit.json`.

**The 128-bit run the lead dispatches after the pull request** (`benchmark.yml`, EPYC 7763,
`extra-java-options=-XX:MaxVectorSize=16`, no `fuseCheck=false`):
`VarkaFloatingArithmeticBaselineBenchmark` (all 20 sections: `signum(x)` and `ym * x` at both
densities read `NONE` and about 1.0X; `DOUBLE x / y, ANSI` reads as before, 1.9X and 1.0X, and `dt / x` reads `NONE`, about 1.0X, with its
level 2 pin dropped by the owner's answer 9(a)) and `VarkaFloatingCastBaselineBenchmark` (all 18: `DOUBLE CAST(x AS INT), ANSI` at
both densities about 1.0X). Commit both result files and their provenance over the 19 December ones.
By the owner's answer 25(a) of 20 December 2026 the same class also runs on an EPYC 9V45 at
`-XX:MaxVectorSize=16`, committed beside the 7763's file: there a default session resolves emit
level 3 (AVX512DQ), where `dt / x` and `dt * x` fuse, and the benchmark classes the `dt / x`
sections by what the session's compile does (`fusesQuotient`), `WHOLE` there and `NONE` on the
7763. Its `dt / x` and `dt * x` readings decide whether 798a declines them at level 3.

**The 128-bit runs' reading (20 December 2026).** All three ran at `-XX:MaxVectorSize=16`:
`VarkaFloatingArithmeticBaselineBenchmark` on an EPYC 7763 (run 50582106559) and on an EPYC 9V45
(run 50582121595, committed as `-runner-epyc9v45-128bit-`), and `VarkaFloatingCastBaselineBenchmark`
on an EPYC 7763 (run 50582114234). The 7763 files replace the 19 December ones, as this section
says.
- On the 7763 every prediction holds. `signum(x)` reads 1.0X at both densities, against 0.2X. So do
  `ym * x` (0.7X and 0.6X before) and `dt / x` (0.2X and 0.1X before, now `NONE`). `DOUBLE x / y,
  ANSI` reads 1.7X dense, against 1.9X, and `CAST(x AS INT), ANSI` reads 1.0X with nulls, against
  0.7X. `DOUBLE x / y, LEGACY` reads 1.7X dense, against 2.1X. 798a does not touch that form, so
  this is read as runner variance; no other section moved by more than 0.6X.
- On the 9V45 the session resolves level 3 and `dt / x` fuses whole. It reads **0.4X** at both
  densities (83.8 and 96.5 ns a row against the row path's 33.2 and about 38). By the owner's answer
  36(a) of 20 December 2026, 798a merges with this reading, and a follow-up part, 798b, declines
  `dt / x` at level 3 at two lanes with its own measured run. `signum(x)` (0.9X, 1.0X) and `ym * x`
  (1.0X) are at par there.
- The class has no `dt * x` section, so that half of answer 25(a) is unmeasured. 798b adds the
  section.

**What the sweep of the 128-bit EPYC 7763 files found** (reading only: every file of `git ls-files
'sql/*/benchmarks/*epyc7763*128bit*results.txt'` was scanned for "varka on" at 1.12X or less; the
catalyst microbenchmarks have no row-path arm and were not read). The files that note "fuses whole"
give the fused sections; the sections of the others are listed by value alone.

| file (run date) | sections at or under 1.0X | read |
| :--- | :--- | :--- |
| `VarkaFloatingBaselineBenchmark` (19 Dec) | `DOUBLE choice` 0.8X dense, 0.6X nulls; `x % w` 0.2X, `x % 2.5` 0.3X, `pmod(x, w)` 0.1X, `f % wf` 0.2X (nulls the same) | masks (a choice's blend, a remainder's guard); fresh, fused, not covered: a row for the owner |
| `VarkaMathBaselineBenchmark` (9 Dec) | `log`, `log2`, `log(2.0, p)` 1.0X; `log10`, `ln`, `log1p` 0.9X; `log(c, p)` 0.6X; `asinh` 0.4X, `acosh` 0.5X (nulls 0.3X, 0.4X) | ports at two lanes (rows 357, 358; VARKA-636 keeps a per-lane call there) |
| `VarkaDayTimeIntervalBaselineBenchmark` (7, 9 Dec) | `dt * 1.5` 0.9X with nulls, 1.1X dense; `dt / 2` 1.1X; `extract(DAY FROM dt)` 1.0X, 1.1X | within the 10% noise bar; not declined |
| `VarkaIntegralCastBaselineBenchmark` -2 (5 Dec) | `CAST(dt AS BIGINT)` 0.6X, 0.5X | declined by VARKA-729 after the file |
| `VarkaTimestampNtzArithmeticBaselineBenchmark` (14, 16 Dec) | `time_bucket` at 15 minutes 0.6X, 0.5X; `+ INTERVAL '1' MONTH` with nulls 1.1X | `time_bucket` declined by VARKA-790 after the file |
| `VarkaTimestampNtzFieldsBaselineBenchmark` (7 Dec) | `hour(ntz)` 1.0X; `year(ntz)`, `hour(ntz)`, `CAST(tm AS TIMESTAMP_NTZ)` with nulls 1.0X | within the noise bar |
| `VarkaDecimalBaselineBenchmark` (27 Nov) | DECIMAL(9, 2) casts, choices, sums, differences and products 0.2X to 0.4X | declined at two lanes by VARKA-597 after the file |
| `VarkaRoundingBaselineBenchmark` (sections replaced 7 Dec) | `round(x, 2)` 0.8X, `bround(x, 2)` 0.6X, `truncate(x, 2)` 0.9X (nulls 0.6X, 0.5X, 0.7X) | its rounding sections were replaced on 7 December from run 47801506431, row 346's fused measurement, so these are a fused reading; row 800 owns them |
| `VarkaBooleanOutputBenchmark` | `(d < d2) AND (l < l2)` filter control, no nulls 0.8X | a filter declined at two lanes (VARKA-503); both arms the row path, so 0.8X is the file's own spread |
| `VarkaCountBenchmark` | `COUNT(*)` over the filter, 85% selected, 0.8X | a count against Janino, not a fused projection; not read further |
| `VarkaFloatingArithmeticBaselineBenchmark`, `VarkaFloatingCastBaselineBenchmark` (19 Dec) | the forms above | 798a |

Unread in the sense that they hold no fused section under 1.0X by this scan: `VarkaBigintArithmetic`
(its 1.0X sections are the declined checked forms), `VarkaIntArithmetic`, `VarkaIntegralDivision`,
`VarkaFilterBenchmark`, `VarkaTimestampNtzBaselineBenchmark`. Guards on a double that 798a does not
touch and no 128-bit run times at a fused form: `time_from_seconds` (`VarkaTimeCompiler`), the
rounding functions (`VarkaRoundingCompiler`) and the decimal cast's bound (`VarkaDecimalCastCompiler`).

**Size:** 360 counted lines of source and tests, plus this text.

### 8.2 Build sheet: 798b (20 December 2026)

**Branch:** `varka-798b` from master. **Title:** `[VARKA-798] Decline DT / x at two lanes on
AVX-512 and time DT * x`. **Builder:** Sonnet-class; no local JVM (CI verifies). This is not the
mask-free kernels of section 8, which stay later work: it is the owner's answer 36(a) of 20
December 2026, narrowed.

**Premise, read on master.** `VarkaIntervalCompiler.floatingScaled` already declines `ym * x`
before it compiles an operand, for `declinesTwoLaneChecks()`. `dt / x` took no such decline since
at the unknown level the kernel plan refuses its long conversions and level 2 is never resolved at
two lanes; at level 3 (`VarkaEmitOptions.AVX512_LEVEL`) it fuses, and read 0.4X on the 9V45 (above).

**Steps.**
1. `VarkaKernelPlan.TWO_LANE_DAY_TIME_QUOTIENT_REASON`, beside the other two-lane reasons.
2. `floatingScaled`: a second decline at the top, for the long lane, `DIV`, a column `DOUBLE`
   divisor, `declinesTwoLaneChecks()` and `sink.options().useAVX() == AVX512_LEVEL`. Level 2 at two
   lanes stays an explicit setting and the unknown level stays the plan's refusal. Float and
   literal divisors, which no run timed, and `dt * x` keep fusing.
3. The lists that name the forms (`DeclineSink`, `VarkaExpressionCompiler`, `VarkaAdmission`).
4. Tests: `VarkaExpressionCompilerSuite` ("dt / x declines at emit level 3 ...": the reason at level
   3 with the admission on, none with it off, at level 2 or unknown, for float and literal divisors,
   or for `dt * x`). The benchmark gains a `dt * x` section beside `dt / x` (22 sections), each
   classed by what the session's compile does (`fusesProduct`, as `fusesQuotient` asks of the
   quotient, which now reads `NONE` at level 3 at two lanes); `VarkaFloatingArithmeticBaseline
   QueriesSuite` counts 22 and passes both flags.

**CI runs:** `catalyst/testOnly *VarkaExpressionCompilerSuite`; `sql/testOnly
*VarkaFloatingArithmeticBaselineQueriesSuite *VarkaTwoLaneDefault128Suite`. Generated files that may
move: the coverage blocks of `docs/sql-varka.md`, `width_audit.json`, the two-lane census
`results/VARKA-612-refused.txt`; `dev/varka_regen_generated.sh --all` rewrites them.

**The 128-bit run the lead dispatches:** `VarkaFloatingArithmeticBaselineBenchmark` on the 9V45 at
`-XX:MaxVectorSize=16`: `dt / x` should read `NONE`, about 1.0X; `dt * x` reads `WHOLE`, its first
128-bit figure.

### 8.3 Part 798c: decline `dt * x` at level 3 (21 December 2026)

**Branch:** `varka-798c`; no build sheet beyond the lead's brief. 798b's run on the EPYC 9V45 at
`-XX:MaxVectorSize=16` (benchmark.yml run 50893400578, commit `06488708b11`; committed as
`sql/core/benchmarks/VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc9v45-128bit-2-*`)
read `dt / x` `NONE` at 1.0X at both densities and `dt * x` fused whole at 0.6X dense and 0.4X with
one row in ten null (63.5 against 37.3 ns, and 84.7 against 34.9 ns a row). `dt * x` goes through
the same `floatingScaled` as `dt / x`, so its decline is the same condition (long lane, a column
`DOUBLE` factor, `declinesTwoLaneChecks()`, emit level 3) with
`VarkaKernelPlan.TWO_LANE_DAY_TIME_PRODUCT_REASON`. A `FLOAT` factor and a literal factor keep
fusing, as the quotient's do: no 128-bit run at level 3 times a `DOUBLE` literal or a `FLOAT`
factor, so those shapes are left fused unmeasured (the sweep's `dt * 1.5` row, within noise, is a
`DECIMAL` literal on the 7763 and no evidence for them). Only the unit test covers the new path: the
shared sessions pin level -1, so the baseline suites cannot reach level 3. Both the plan and the benchmark's `fusesProduct` follow, so the
`dt * x` sections read `NONE` there. CI runs `catalyst/testOnly *VarkaExpressionCompilerSuite` and
`sql/testOnly *VarkaFloatingArithmeticBaselineQueriesSuite *VarkaTwoLaneDefault128Suite`.

## 9. Outcome

19 December 2026: the cause is named (section 3) from a reproduction at the EPYC's level, the
class dump, `PrintInlining` and `PrintIntrinsics` of the dense loop and HotSpot's source; the
null case's share, the allocation count and the Arm reading are not measured. No code changed.

19 December 2026, second reading (section 6): the four other 128-bit losses of the floating
arithmetic run are the same limit, not a regression (October's file timed the row path on both arms
before the forms fused); `signum` has a modelled mask-free form, 798's option 1 covers the cast's
guard and half of `ym * x`, and option 3 covers all. Row 798's text now carries the widening (798a, 798b).
Files: `results/VARKA-798/` (`two-lane-intrinsics-by-form.txt`, `laptop-rates-two-lane.txt`,
`signum-printinlining.txt`, `SignumTwoLane798.java` and its output).

21 December 2026, part 798c: the 9V45's 128-bit run of `VarkaFloatingArithmeticBaselineBenchmark`
(run 50893400578, master `06488708b11`) read `dt / x` at 1.0X at both densities (declined, as
798b predicted) and `dt * x` fused whole at 0.6X dense and 0.4X with nulls, so 798c declines
`dt * x` at emit level 3 at two long lanes, with the quotient's cause (long-lane and double-lane
compares and blends C2 does not lower there). The same run's other sections: `signum(x)` and
`ym * x` 1.0X (declined), `DOUBLE x / y, ANSI` 1.8X dense and 1.0X with nulls; nothing else is
under 1.0X. The 128-bit rerun after this part should read `dt * x` `NONE`, about 1.0X.

22 December 2026, the rerun after 798c: `VarkaFloatingArithmeticBaselineBenchmark` at 128 bits on
the EPYC 9V45, `benchmark.yml` run 50925939908 (#2314's head `44b1470417e`,
`-XX:MaxVectorSize=16`), committed as
`sql/core/benchmarks/VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc9v45-128bit-3-*`,
reads both declined interval forms at the row path, best times in ms, Varka on:

| section | no nulls | one in ten null |
| :--- | ---: | ---: |
| `dt / x` | 67, 1.0X | 66, 1.0X |
| `dt * x` | 65, 1.0X | 63, 1.0X |

798c merged as #2314 (`7502a7228da`). The row closes in milestone 8 on 798a, 798b and 798c, each
with its 128-bit run; the mask-free kernels of section 8 (`signum`'s long-lane form, the zero
test of `x / y`, the min/max range guard) are not built and join `m10/SCOPE.md` item 131 beside row
800, by the owner's answer of 20 December 2026 (`VARKA-354.md` 13).
