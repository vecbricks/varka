# VARKA-798: Name why the fused ANSI `DOUBLE CAST(x AS INT)` loses at 128 bits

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

## 8. Sequencing

One part: the fix (option 1 for the dense body, or option 3 by the owner's word), after a model of
two-lane `min` and `max`. Nothing here is built.

## 9. Outcome

19 December 2026: the cause is named (section 3) from a reproduction at the EPYC's level, the
class dump, `PrintInlining` and `PrintIntrinsics` of the dense loop and HotSpot's source; the
null case's share, the allocation count and the Arm reading are not measured. No code changed.
