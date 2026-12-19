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

### 8.1 Build sheet: 798a (20 December 2026)

**Branch:** `varka-798a` from master. **Title:** `[VARKA-798] Decline signum, double guards and interval scaling at two lanes`.
**Builder:** Sonnet-class; no local JVM (CI verifies). Follows `plans/README.md`, "A part's build
sheet", and the setting 798a reuses: `declineTwoLaneConditions` (`VarkaAdmission`, read in a compile
as `DeclineSink.declinesTwoLaneChecks`, on x86 with two 64-bit lanes or fewer).

**Premises, each read on master before the edit.** `DeclineSink.declinesTwoLaneChecks` exists and
is the one flag the checked-`BIGINT`, day-time and decimal declines read (`VarkaNodeCompiler`,
`VarkaIntervalCompiler.twoLaneMeasured`, `VarkaTimeCompiler`). `VarkaFloatingCompiler.signum` builds
the `IfElse` of compares; `VarkaFloatingCastCompiler.toIntegral` builds the `GuardedRange.floating`
under ANSI and TRY; `VarkaIntervalCompiler.floatingScaled` is the one body of `ym * x`, `ym / x`,
`dt * x` and `dt / x`, built on `scaledHalfUp`'s guard and rounding compares. The benchmark's
`dt / x` sections pin `emit.useAVX=2`. `VarkaSessionEmit.resolve` is read below.

**What a default two-lane session does with `dt / x` (read from code, not run).** The default
`emit.useAVX=-2` resolves from the host (`VarkaSessionEmit.resolve`): `FALLBACK_LEVEL` (2) only where
the host's conversions fall back (no AVX512DQ) *and* its long species is at least 256 bits
(`MAGIC_MIN_LONG_BITS`); at 128 bits the same host resolves to the unknown level, -1, and a host with
AVX512DQ resolves to level 3 whatever the width. So a default session at two lanes never resolves
level 2. At -1 `VarkaKernelPlan.conversionRefusal` refuses the kernel's `D2L` and `L2D`
(`dt / x` holds both), so on the EPYC 7763 a user who sets nothing already runs `dt / x` on the row
path, and the 0.23 times is the benchmark's pin. At level 3 (an AVX512DQ host held to 128 bits, as
the laptop is under `-XX:MaxVectorSize=16`) the kernel fuses and runs the same guard and rounding
compares as `ym * x`, which no run has timed. 798a therefore declines at the one body, for every
level: on the EPYC it changes the reason a user reads and not the plan, and at level 3 it removes
a kernel that has the cause of the measured loss and no measurement of its own. `ym / x` and
`dt * x` share the body and decline with it; neither has a 128-bit section.

**ANSI `x / y` stays.** Its loss is with nulls only (dense 1.9 times, with nulls 1.02), and the
kernel's dense or masked body is chosen per batch when the plan runs (`runDense` or `runMasked`,
`VarkaMethodNames`), by the batch's validity, so a compile has no way to tell the batches that carry
a null: a nullable column with no null in a batch runs the dense body. A decline would take the
dense gain with it, and 798b's mask-free zero test is the fix. Nothing is built for it here.

**Steps** (files; every line a hand-written source or test line):

1. `VarkaKernelPlan`: `TWO_LANE_SIGNUM_REASON` and `TWO_LANE_FLOATING_GUARD_REASON`, beside
   `TWO_LANE_DAY_TIME_CAST_REASON`.
2. `VarkaFloatingCompiler.signum`: decline at the top where `declinesTwoLaneChecks()`.
   `VarkaFloatingCastCompiler.toIntegral`: decline at the top where the mode is not `WRAP`, the
   source is `DOUBLE` and the flag holds (a `FLOAT` source has four lanes at 128 bits and keeps
   fusing, as does the LEGACY cast). `VarkaIntervalCompiler.floatingScaled`: decline at the top
   where the flag holds. Each declines before it compiles an operand, so it leaves no slot behind.
3. The lists that name the forms: `DeclineSink` (two comments), `VarkaExpressionCompiler.compilePartial`,
   `VarkaAdmission` (two), the `declineTwoLaneConditions` doc in `SQLConf`. No hand-kept list of
   `ADDING_AN_EXPRESSION.md` or `ADDING_AN_OPTION.md` changes; no IR node is added, so none of the
   suites that walk every node type is named.
4. Tests: `VarkaExpressionCompilerSuite` (the compile's reasons with the admission on and off),
   `VarkaTwoLaneDefault128Suite.doubleLaneMaskFormsDecline` (a projection of the five declined
   forms beside six that stay fused, on a JVM at 128 bits, answers against Spark, `EXPLAIN` holds both
   reasons), and the two baseline benchmarks' `sections(boolean)` with their queries suites, which
   check the classes with the refusal off and on.
5. No test source uses a form as a declined example. `git grep -n -i 'MultiplyYMInterval\|DivideDTInterval'
   -- 'sql/*/src/test'` finds suites that either call `scaledHalfUp` directly
   (`VarkaEmitterIntervalScaleSuite`), compile with no host refusal (the compiler suite's other
   tests, `VarkaEmitterIntervalCastSuite`), or evaluate Spark's own expression
   (`IntervalExpressionsSuite`, `VarkaHarnessParitySuite`); every session suite of sql/core sets the
   refusal off but `VarkaTwoLaneDefault128Suite`.

**CI runs** (no local run): `catalyst/testOnly *VarkaExpressionCompilerSuite`; `sql/testOnly
*VarkaTwoLaneDefault128Suite *VarkaFloatingArithmeticBaselineQueriesSuite
*VarkaFloatingCastBaselineQueriesSuite`; the gate's compile of both Test trees. Generated files owed,
regenerated by `dev/varka_regen_generated.sh --all` when CI reports them stale: `docs/sql-varka.md`'s
coverage blocks (their "not emitted" column gains the two reasons), the two-lane census
`results/VARKA-612-refused.txt`, `width_audit.json`.

**The 128-bit run the lead dispatches after the pull request** (`benchmark.yml`, EPYC 7763,
`extra-java-options=-XX:MaxVectorSize=16`, no `fuseCheck=false`): `VarkaFloatingArithmeticBaselineBenchmark`
(all 20 sections; `signum(x)`, `ym * x`, `dt / x` at both densities must read `NONE` and about 1.0X,
and `DOUBLE x / y, ANSI` at both densities stay as they were, 1.9X and 1.0X) and
`VarkaFloatingCastBaselineBenchmark` (all 18; `DOUBLE CAST(x AS INT), ANSI` at both densities about
1.0X). Commit both 128-bit result files and their provenance files over the 19 December ones.

**What the sweep of the 128-bit EPYC 7763 files found** (reading only; `git ls-files
'sql/*/benchmarks/*epyc7763*128bit*results.txt'`, the sections that note "fuses whole" and read 1.12X
or less for "varka on"). Not 798a's: no row is opened here.

| file (run date) | sections at or under 1.0X | read |
| :--- | :--- | :--- |
| `VarkaFloatingBaselineBenchmark` (19 Dec) | `DOUBLE choice` 0.8X dense, 0.6X nulls; `x % w` 0.2X, `x % 2.5` 0.3X, `pmod(x, w)` 0.1X, `f % wf` 0.2X, both densities | masks (a choice's blend, a remainder's guard); not covered, the one set the sweep found that is fresh and fused |
| `VarkaMathBaselineBenchmark` (9 Dec) | `log`, `log2`, `log(2.0, p)` 1.0X; `log10`, `ln`, `log1p` 0.9X; `log(c, p)` 0.6X; `asinh` 0.4X, `acosh` 0.5X (nulls 0.3X, 0.4X) | ports at two lanes (rows 357, 358); `VARKA-636` keeps a per-lane call there |
| `VarkaDayTimeIntervalBaselineBenchmark` (7 and 9 Dec) | `dt * 1.5` 0.9X with nulls, 1.1X dense; `dt / 2` 1.1X; `extract(DAY FROM dt)` 1.0X, 1.1X | within the 10% noise bar; not declined |
| `VarkaIntegralCastBaselineBenchmark` -2 (5 Dec) | `CAST(dt AS BIGINT)` 0.6X, 0.5X | already declined by VARKA-729 after this file |
| `VarkaTimestampNtzArithmeticBaselineBenchmark` (14, 16 Dec) | `time_bucket` at 15 minutes 0.6X, 0.5X; `+ INTERVAL '1' MONTH` with nulls 1.1X | `time_bucket` declined by VARKA-790 after the file |
| `VarkaTimestampNtzFieldsBaselineBenchmark` (7 Dec) | `hour(ntz)` 1.0X; `year(ntz)`, `hour(ntz)`, `CAST(tm AS TIMESTAMP_NTZ)` with nulls 1.0X | within the noise bar |
| `VarkaDecimalBaselineBenchmark` (27 Nov) | DECIMAL(9, 2) casts, choices, sums, differences, products 0.2X to 0.4X | declined at two lanes by VARKA-597 after the file |
| `VarkaFloatingArithmeticBaselineBenchmark`, `VarkaFloatingCastBaselineBenchmark` (19 Dec) | the forms above | 798a |

`VarkaRoundingBaselineBenchmark` (5 Nov) reads `round`, `bround`, `truncate` of a double 0.5X to
0.9X, but the file predates rows 344 and 346 fusing (both arms were the row path), so it is no
evidence. Guards on a double that 798a does not touch and no 128-bit run times: `time_from_seconds`
(`VarkaTimeCompiler`, a `GuardedRange.floating` of the nanoseconds), the rounding functions
(`VarkaRoundingCompiler`) and the decimal cast's bound (`VarkaDecimalCastCompiler`); they build the
guard directly and not through `toIntegral`, so the decline does not reach them. A 128-bit run of the
rounding and `time_from_seconds` sections is the next reading, the owner's to ask for.

**Size:** about 150 counted lines (code 30, tests 100, benchmarks 20); the sheet and the plan cell are
text and count too, 120.

## 9. Outcome

19 December 2026: the cause is named (section 3) from a reproduction at the EPYC's level, the
class dump, `PrintInlining` and `PrintIntrinsics` of the dense loop and HotSpot's source; the
null case's share, the allocation count and the Arm reading are not measured. No code changed.
