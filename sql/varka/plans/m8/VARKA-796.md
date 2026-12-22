# VARKA-796: a scalar D2L at emit level 2

## 1. Where this came from

Row 796, filed 18 December 2026 by the owner's word of that day from row 343's rule 4.4 run
(`vecbricks/varka` `benchmark.yml` run 50305420766 of `VarkaWideConversionBenchmark` on an EPYC
7763, `sql/catalyst/benchmarks/VarkaWideConversionBenchmark-jdk25-runner-epyc7763-3-results.txt`,
scored in `VARKA-343.md`, "343d: rule 4.4 scored"). The section "a double cast to bigint by the
AVX2 forms" at 256 bits reads, in M rows/s, the assembly 1033.8 (L2), 942.5 (L3) and 865.0 (past
L3), the truncated magic 1793.1, 1641.1 and 1261.3, and a scalar Java loop 2277.8, 2048.4 and
1369.2: the loop is 1.27, 1.25 and 1.09 times the magic. The EPYC 7763 has no AVX512DQ, so no packed
double-to-long instruction exists there, and a scalar `cvttsd2si` a lane may beat the magic's
vector arithmetic. The loop is standalone, which a fused kernel cannot be: its lanes must be
extracted and inserted. The row's first step is therefore a fused kernel whose `D2L` reads each
lane, casts it by Java's `(long)` and inserts it, as `NarrowConversionForm.SCALAR` does for `L2F`
(VARKA-600), measured at 256 and 128 bits beside the assembly and the magic on the same inputs.

This plan is the row's first part, 796a: the form behind a test-only option value, and the
benchmark arm. No default changes (the row's "Done when" decides that after the run).

## 2. The admission check, done

What has to be true: a lane read, a cast and a lane insert, fused, costs less than the magic's 23
lane calls. The standalone loop's rates above are the upper bound (it has no extract or insert),
and the loop beating the magic by 1.25 at L2 and L3 is the margin the extract and insert must fit
in. The premises were read from the committed `-3-` files on 19 December 2026 and print the
numbers above (1033.8, 1793.1, 2277.8; 942.5, 1641.1, 2048.4; 865.0, 1261.3, 1369.2).

The check cannot be done on this laptop (no local JVM work, and its AVX-512 is not the EPYC's
level), so the admission is the benchmark arm itself: it is the measurement, and section 6.1's
rule says what the run must show before anything builds on the form. It would reject the form if
the arm at 256 bits does not reach 1.1 times the magic in L2 and L3.

The answer's check is exact, not measured: `(long) x` is Spark's own cast, so the form is
whole-range and needs no window, no guard and no refusal. Every `VarkaEmitterFloatToIntegralSuite`
cell of the assembly holds for it.

## 3. The design

### 3.1 The scalar form

`WideConversionForm` gains a fourth value, `SCALAR`, appended after `XOR_SPLIT` so the other
values keep their order. It is `TABLE`'s existing `wideConversionForm` choice, so the option
matrix derives the configuration `useAVX=2,wideConversionForm=SCALAR` and the emitted-bytes file
gains its pinned arm; no entry of `VarkaEmitOption.TABLE` changes.

What `SCALAR` emits, below emit level 3 only (`convertsFallBack()`):

- `D2L`, and `F2L` after its exact `F2D`, over a kernel with a baked long lane count: the double
  vector is parked in one scratch local, a zero long vector of the kernel's species is built, and
  each lane `k` is read by `DoubleVector.lane(k)`, cast by `d2l` and inserted by
  `LongVector.withLane(k, ...)`. No guard, no window: Java's cast saturates and sends NaN to 0 as
  Spark's does.
- A kernel with no baked long lane count (validity by width off, a lane override with no long
  species) cannot name a constant index, so it takes the assembly, which gives the same answer on
  every double. `VarkaConversionLowering.takesScalarLanes` decides it for the emission, and the
  grouping weighs the form the emission takes (below).
- `L2D`, a floor or ceiling to the long, and a math port's reduction `k` are not `D2L`: `L2D`
  takes the XOR split (the whole-range arm, as under `XOR_SPLIT`), a floor or ceiling its default
  arm (`VarkaRoundingLowering.takesMagic` is true under `MAGIC` alone), and `k` its int form or
  the assembly, as they do under every non-`MAGIC` value.

The grouping's weight (`VarkaEmitBudget.weightOf`) of a scalar `D2L` is
`scalarCalls(SCALAR_WEIGHT_LANES)`, plus one for an `F2L`, as `L2F`'s scalar form is. A kernel
that bakes no long lane count would emit the assembly, so `GroupOps` weighs it under the options
with `XOR_SPLIT` in place of `SCALAR` (`VarkaConversionLowering.weighedOptions`), the same
decision made once, by the one method.

### 3.2 What is deliberately unchanged

- The default: `wideConversionForm` stays `MAGIC`. Whether `SCALAR` replaces it is the row's
  second step, after the run.
- Row 797 (the 128-bit long species's truncated magic at 21.3 M rows/s) and row 798 (two-lane
  declines, `declineTwoLaneConditions`) are others' rows; this part reads neither and edits
  neither.
- `L2F`'s `NarrowConversionForm.SCALAR` and its helpers.
- The hand-kept lists of `ADDING_AN_OPTION.md` step 5, by its rules: `option-classes.tsv`'s
  `wideConversionForm` row gains the new reading methods in its reason (the option, its scope and
  its reader files stay); `C2_OPTIONS` stays (the form is bytes on the species the kernel has, and
  the option is already read under `useAVX=2`); `FULL` in `VarkaTestReach` stays (only the
  compiler and the emitter read it); `pairGroups` stays (one node's form); `skips.tsv` gets
  nothing before a matrix run says so. `docs/sql-varka.md`'s coverage notes stay: they name the
  default and the arm that matters to a session, and `SCALAR` is test-only.
- Every generated file is left to CI to say stale: the new value adds the arm
  `wideConversionForm=SCALAR over useAVX=2` to `sql/varka/emitted_bytes.json`'s `option_arms`
  (`dev/varka_regen_generated.sh --all` writes it, and the lead runs it when CI names the file;
  the builder runs no JVM).

### 3.3 Registered op counts

A scalar `D2L` at `n` long lanes is `2n + 1` lane calls: `n` reads, `n` inserts and the zero
vector, which is `VarkaConversionLowering.scalarCalls(n)`; with no baked lane count the kernel
emits the assembly's 41. `VarkaEmitterBudgetSuite` asserts both (section 5).

## 4. Files

| file | what |
|---|---|
| `sql/catalyst/src/main/java/.../codegen/varka/VarkaEmitOptions.java` | `SCALAR` in `WideConversionForm`, its Javadoc and the `@param` text |
| `.../varka/VarkaDescriptors.java` | `LONG_WITH_LANE` |
| `.../varka/VarkaConversionLowering.java` | `takesScalarForm`, `takesScalarLanes`, `weighedOptions`, `emitScalarToLong`, the `emit` switch's `SCALAR` arm, scratch, the class comment |
| `.../varka/VarkaEmitBudget.java` | the scalar `D2L` weight |
| `.../varka/VarkaLoopEmitter.java` | `GroupOps` weighs under `weighedOptions` |
| `.../varka/VarkaEmitOption.java` | the entry's comment names the new value (no table change) |
| `sql/catalyst/src/test/java/.../varka/VarkaEmitterFloatToIntegralSuite.java` | `avx2Arms()` gains the `SCALAR` arm |
| `sql/catalyst/src/test/scala/.../varka/VarkaEmitterBudgetSuite.scala` | the weight test |
| `sql/catalyst/src/test/scala/.../varka/VarkaMatrixSuite.scala` | the configuration list gains the new configuration |
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaWideConversionBenchmark.java` | the `D2L` section's scalar-lane arm |
| `sql/varka/plans/m8/VARKA-796.md`, `PLAN.md` | this plan and row 796's state |

## 5. Tests, and what each is for

- `VarkaEmitterFloatToIntegralSuite.avx2ToLong`, over the new arm (it iterates `avx2Arms()`):
  `D2L` and `F2L` under LEGACY, TRY and ANSI at lane counts 2, 4 and 8, every length and null
  pattern, both bodies, against the reference, on every cell of `cells(source)` (NaN, the
  infinities, the long's edges, ties), not the window. Catches a lane inserted at the wrong index,
  a NaN not sent to 0 and a missing saturation, which no other test reaches since the arm is new.
- `VarkaEmitterBudgetSuite`, "a double conversion to bigint by scalar lanes weighs ...": the
  emitted call count is `scalarCalls(n)` at 2, 4 and 8 lanes, and with no baked lane count equals
  the assembly's 41 and the grouping's weight of it. Catches the budget and the emitter
  disagreeing, as the `L2F` sibling does.
- `VarkaMatrixSuite`, "an arm that emits what the defaults or another arm emits does not run":
  the configuration list holds `useAVX=2,wideConversionForm=SCALAR`, and no two configurations
  emit alike.
- `VarkaEmitOptionSuite` and `VarkaEmitOptionClassSuite` stay as they are (the option, its
  reason and its readers do not change); CI runs them.
- The benchmark checks the arm's first answer against Java's cast on every row, at every rung,
  including the rung whose values pass 2^51.

Fixtures that move: none by hand. `emitted_bytes.json` gains an arm (3.2).

## 6. The measurement

`VarkaWideConversionBenchmark`, section "a double cast to bigint by the AVX2 forms", the new case
`cast(x AS bigint), scalar lanes` beside `the assembly`, `the truncated magic` and `a scalar
loop`, the rungs of the ladder (L2, L3, past L3, and "every value past 2^51", where the magic has
no rate), at 256 bits and at 128 bits (`-XX:MaxVectorSize=16`), on an EPYC 7763 through
`benchmark.yml` as the class's header says. The lead dispatches. The control is the standalone
scalar loop, the file's own.

### 6.1 Predictions, registered before the run

1. At 256 bits the scalar lanes are 1.0 to 1.2 times the truncated magic in L2 and L3 (1800 to
   2150 M rows/s in L2), and never above the standalone loop: its read and insert add a
   `vextract` and `vinsert` a lane pair. The rule: the form is a default candidate (a later part,
   the owner's word) only if it passes 1.1 times the magic in L2 and L3 and is not below it past
   L3; under 1.0 the row closes by this run.
2. At 128 bits (two long lanes) the scalar lanes are at least 10 times the truncated magic (about
   20 M rows/s there, row 797) and above the assembly's 519 M rows/s.
3. On the rung past 2^51 the scalar lanes run within 10 per cent of their L2 rate (no
   data-dependent branch) and above the assembly, the only other arm with a rate there.

## 7. Risks

1. A kernel whose long lane count is not baked emits the assembly while its weight says scalar:
   the budget test asserts both counts, and `weighedOptions` is the one place the weight reads.
2. The scalar form at eight long lanes is 17 calls against the assembly's 41, but the emitted
   method grows with the lane count: the matrix runs it at the widths of `WIDE_LANES`.
3. C2 without AVX512DQ may not intrinsify `lane` and `withLane` at two lanes (row 798's cause is
   masks at two 64-bit lanes): the benchmark at 128 bits shows it; no claim is made here.
4. A test that names the non-`MAGIC` arms as the whole-range ones stays true: `SCALAR` is
   whole-range (`VarkaMatrixRuns.boundedForms` and the suites reading it).

## 8. Sequencing

Part 796a (this branch, `varka-796`, from `origin/master`): the form, its tests and the benchmark
arm, behind the option value. Part 796b, after the run: either the form joins the default by the
owner's word, with its measurement committed, or the row closes by the run in which it does not
beat the magic.

## 9. Outcome

796a built on `varka-796`; CI verifies it, since no JVM was run when it was written.

- **Built:** `wideConversionForm=SCALAR` for `D2L` and `F2L` (3.1), with its weight and the
  grouping's `weighedOptions`; the benchmark arm `cast(x AS bigint), scalar lanes`; the tests of
  section 5, `avx2ToLong` and the exhaustive float sweeps over the arm, the budget test at lane
  counts 2, 4 and 8 for both conversions and without a baked count, and the matrix list.
- **What differed from section 3:** `SCALAR` has no form of its own for `L2D`, a floor or a
  ceiling, and the XOR split is its `L2D`, so its matrix configuration runs `L2D` kernels
  identical to `XOR_SPLIT`'s; the bytes differ for `D2L` and `F2L` only (the option's `@param`
  says so). The review's findings were the generated files owed (`emitted_bytes.json` and
  `config-suite-seconds.tsv` gain the arm when regenerated), the sweeps and the `F2L` count
  missing from the tests, and the `@param` text, all fixed but the generated files.
- **Owed:** the regeneration (`dev/varka_regen_generated.sh --all`), the run of
  `VarkaWideConversionBenchmark` at 256 and 128 bits on an EPYC 7763, and 6.1's scores.

### 9.1 The run (20 December 2026)

`benchmark.yml` runs 50548268665 (256 bits) and 50540267970 (`-XX:MaxVectorSize=16`), both on an
AMD EPYC 7763 at `320fbde3ae7`, committed as
`sql/catalyst/benchmarks/VarkaWideConversionBenchmark-jdk25-runner-epyc7763-796a-results.txt` and
`...-epyc7763-128bit-796a-results.txt` with their provenance files. Section "a double cast to
bigint by the AVX2 forms", in M rows/s (L2, L3, past L3):

| Arm | 256 bits | 128 bits |
|---|---|---|
| the assembly | 1039.7, 969.8, 905.0 | 519.2, 500.8, 504.5 |
| the truncated magic | 1807.2, 1680.3, 1324.5 | 21.7, 21.5, 21.1 |
| scalar lanes | 1043.6, 975.6, 927.3 | 1584.7, 1538.8, 1249.2 |
| a scalar loop | 2271.5, 2073.6, 1399.5 | 2268.3, 2055.9, 1390.3 |

1. **Fails.** At 256 bits the scalar lanes are 0.58, 0.58 and 0.70 times the magic, and run at
   the assembly's rate: by 6.1's rule the form is no default candidate at 256 bits.
2. **Holds.** At 128 bits they are 73 times the magic and 3.1, 3.1 and 2.5 times the assembly.
3. **Holds.** Past 2^51 they read 1043.6 (256 bits) and 1595.5 (128 bits), within 10 per cent of
   their L2 rates and above the assembly (1037.7 and 518.8).

Risk 3 did not happen: C2 compiles the lane reads and inserts at two lanes. What 796b decides is
whether the form becomes the default at two long lanes only, which the owner's rule on width-
dependent defaults allows; at 256 bits the magic stays.

## 10. Part 796b: the scalar-lane D2L at two long lanes, as the default

Part 796b is built on `varka-796b`; CI verifies it, since no JVM was run when it was written. It
is the part 9.1 left open: 796a's `SCALAR` form, made the default where it wins, at two long
lanes. The text below is the part's build sheet, drafted on 19 December 2026 by reading
`varka-796` and `origin/master`, kept as it was written (its section numbers are 10.0 to 10.8
here, and its `file:line` citations are those of that day); the owner's decision and the refresh
against master come first.

### The owner's decision (answer 28(a), 20 December 2026)

Build the sheet's **option A** (10.3): `wideConversionForm` gains `AUTO` as its default, resolved
to `SCALAR` at exactly two baked long lanes and to `MAGIC` otherwise, and `conversionRefusal`
skips a `D2L` or `F2L` that will take the scalar lanes, at the unknown level too. Not B, C, D or
E.

**The hold.** More `D2L` kernels start fusing at two lanes under this default, among them the
ANSI and TRY casts, whose guards use masks, and 796a's benchmark had no guarded cast. So the
default does not flip on master until the run of 10.6 item 2 (`VarkaFloatingCastBaselineBenchmark`
at 128 bits on the EPYC 7763: the new LEGACY and ANSI `CAST(w AS BIGINT)` pair, and `try_cast`)
has been read, and item 3's floor and ceiling run with it. This part builds the code, the
benchmark arms and the sections; the lead dispatches the runs after the pull request. A section
that loses is declined at two lanes by `declinesTwoLaneChecks`, in a follow-up if needed.

### Sheet refresh (20 December 2026, master at `d18141a1dc0`)

796a (`SCALAR`, `takesScalarForm`, `weighedOptions`) has merged; the premises, re-read on master:

- `emitScalarToLong` becomes package-private for the rounding lowering.
- **One resolver, from the options alone.** The sheet's `wideForm(options, longs)` reads the
  plan's baked long lane count and the `Analysis` constructor replaces `AUTO`. Every reader that
  matters holds options only (`VarkaEmitBudget.weightOf`, `VarkaRoundingLowering.takesMagic`,
  `takesIntForm(options, n)`, which already reads `Lane.emitLanes(options, Lane.LONG)` itself),
  so the resolver is `VarkaConversionLowering.wideForm(options)` and reads
  `Lane.emitLanes(options, Lane.LONG)`. For a kernel driven at a 64-bit lane, which every kernel
  with a `D2L` is, that is the plan's `lanesOf(Lane.LONG)`, and `lanesOverride` and a width with
  no baked count (0) enter through the same call. `Analysis` needs no change, and no reader sees
  `AUTO`.
- **The unknown level in `takesWideForm`.** The sheet gates `takesScalarForm` at
  `convertsFallBack() || levelUnknown()`; master's `takesWideForm` also decides `scratch`, the
  emission's dispatch in `VarkaVectorWalk` and the slots, so it gains `|| takesScalarForm` too,
  and the scratch and emission follow with no other edit.
- **`L2D` at two lanes.** The sheet says `L2D` is unchanged (10.4.4). A default session is
  unchanged (`L2D` stays refused at -1), but an explicit level 0 to 2 at two long lanes now
  resolves `AUTO` to `SCALAR`, whose `L2D` is the whole-range XOR split (796a), in place of the
  bounded magic. That is correct on every long and unmeasured; the report names it for the owner.
- The test readers of `wideConversionForm() == MAGIC` are the ones 10.5 lists plus
  `VarkaMatrixRuns.boundedForms`' callers; each asks the resolved form (`wideForm`) now.
### 10.0 Read this first: the default session does not reach a scalar-lane D2L

**On the EPYC 7763 at 128 bits a default session resolves emit level -1 (unknown), and at -1 the
kernel plan refuses every `CAST(double AS BIGINT)` and every other `D2L`/`F2L` conversion node. The
scalar form is also never taken at -1, because it is gated on `convertsFallBack()`, which is false
at -1. So 796a's form, made the default for two long lanes with nothing else changed, reaches
no user at all.** Only a session that names `emit.useAVX=2` (or 0, 1) at 128 bits would run it.

The one admitted `D2L` at -1 is the floor/ceil-to-BIGINT node and it does not use the form (it
emits `convertShape` D2L itself). So 796b needs either the refusal lifted for the scalar form, or
a different level at 128 bits. The options are in section 3; the design in sections 4 onward
assumes option A. The owner decides.

Also: the task text says VARKA-798.md section 8.1 is "on master". It is not. Master's
`VARKA-798.md` ends at section 9 and has no 8.1 (`git show origin/master:sql/varka/plans/m8/VARKA-798.md`);
8.1 is on branch `varka-798a`, PR #2283, **open**, and so are row 798a's declines. Master has the
same reading of the level in 6.5 ("taken from the 342r notes, not checked"). The code below confirms
it.

### 10.1 The admission check, read from code

#### (a) The level a default session resolves

`VarkaSessionEmit.of` takes `useAVX = -2` (`USE_AVX_FROM_HOST`, `core/.../VarkaSessionEmit.java:112`)
through `resolve(host)` (`:234`, `:270-287`):

| host | resolves to | where |
|---|---|---|
| x86, feature list read, **no AVX512DQ**, preferred long species >= 256 bits | 2 (`FALLBACK_LEVEL`, `:120`) | `:282-283`, `MAGIC_MIN_LONG_BITS = 256` at `:132` |
| the same host at **128 bits** (the 7763 under `-XX:MaxVectorSize=16`; also a 0-bit unread width) | **-1** (`USE_AVX_UNKNOWN`, `VarkaEmitOptions.java:1068`) | `:282-283` |
| x86 **with AVX512DQ**, any width, and aarch64 whose list was read | 3 (`AVX512_LEVEL`, `VarkaEmitOptions.java:1088`) | `:285-286`, `VarkaHostIsa.Reading.conversionsAreInstructions` (`VarkaHostIsa.java:125`) |
| x86 whose list could not be read, or another architecture | -1 | `:285-286`, with a one-time warning `:271-280` |

So, as the brief says, the 7763 at 128 bits is -1. The 128-bit DQ host (the laptop, a Zen 4
9V45 under `MaxVectorSize=16`) is level 3, where `D2L` is one instruction. At -1,
`convertsFallBack()` is false (`VarkaEmitOptions.java:1108-1110`: `useAVX != UNKNOWN && useAVX < 3`)
and `levelUnknown()` is true (`:1119-1121`). The unit test that pins the table is
`VarkaEvaluatorComponentsSuite.scala:590-615` (128 bits resolves `unknown`).

#### (b) Is the refusal about masks or about conversions? Would a scalar-lane D2L be admissible?

It is about conversions falling back, not masks.
`VarkaKernelPlan.conversionRefusal` (`.../varka/VarkaKernelPlan.java:756-783`, its Javadoc `:735-755`)
walks every `ConvertLane` and refuses, where `options.levelUnknown()`:
- `c.target() == LONG && !c.portK()`: "a <lane> conversion to BIGINT at an unknown emit level, which
  may be a host's without AVX512DQ (row 343)" (`:766-770`), and
- `c.child() is LONG` (`L2D`, `L2F`): the mirror (`:771-774`).

The stated reason is that `convertShape` would run as the Vector API's Java loop. A scalar `D2L`
(`lane`, `d2l`, `withLane`; 796a's `emitScalarToLong`) has no `convertShape` and no mask, so it is
admissible in principle, and 796a's run says C2 compiles it at two lanes (796 section 9.1, risk 3
did not happen). Two things stop it today:
1. The refusal reads only `levelUnknown()`, not the form. It runs first in `VarkaKernelPlan.of`
   (`:108-111`), before the lane count is computed (`:123`), so a lift has to read
   `Lane.emitLanes(options, Lane.LONG)` itself (`Lane.java:467-477`).
2. `takesWideForm` (`VarkaConversionLowering.java:168-171`) starts with `options.convertsFallBack()`,
   false at -1, so `takesScalarForm`/`takesScalarLanes` (`:224-227`, `:236-238`) are false at -1 and
   the emitter would write the plain `convertShape` D2L, the Java loop.
`L2D` and `L2F` stay refused at -1 either way: the scalar form is `D2L`/`F2L` only (796 3.1: `L2D`
under `SCALAR` is the XOR split, which needs `convertsFallBack()`).

The two-lane rule does not touch these: `twoLaneMasksFallBack` is "x86 at two 64-bit lanes or
fewer" (`VarkaKernelPlan.java:343-345`), and `hostRefusal` refuses only a condition root or an
`InterleaveDecimal` root at a 64-bit drive lane (`:419-432`). A cast to BIGINT is neither.

#### (c) Which kernels with a D2L reach a default two-lane session (the 7763 at 128 bits, -1)

Every producer of a floating-to-long conversion, from `new ConvertLane(.., LONG)` in the compilers:

| kernel | producer | at -1 today |
|---|---|---|
| `CAST(x AS BIGINT)`, `F2L`/`D2L`, LEGACY, ANSI, TRY | `VarkaFloatingCastCompiler.toIntegral` (`:151`) | **refused** (conversion); row path |
| `time_from_seconds(double)` | `VarkaTimeCompiler.timeFromFloatingSeconds` (`:1303`) | **refused**; row path |
| `dt * x`, `dt / x` | `VarkaIntervalCompiler.scaledHalfUp` (`:763-768`: `L2D` of the count, `D2L` of the rounded product) | **refused** (both `L2D` and `D2L`); row path. Lifting `D2L` alone does not admit them, `L2D` still refuses |
| `ym * x`, `ym / x` | the same builder on the int lane (`D2I`, `I2D`) | not a long conversion: fuses (798a declines `ym * x` with a DOUBLE factor) |
| `CAST(l AS DOUBLE)`, `CAST(l AS FLOAT)`, decimal to floating | `VarkaFloatingCastCompiler.convert`, `VarkaDecimalCastCompiler:291-296` | `L2D`/`L2F`: refused; unaffected by 796b |
| math ports' reduction `k` | `VarkaMathPort.java:446` (`portK = true`) | exempt from the refusal (`:766`), but math declines at two lanes (`VarkaMathCompiler:487`, `twoLaneMasksFallBack`) |
| **`floor(x)`, `ceil(x)` to BIGINT** | `VarkaRoundingCompiler.roundDouble` -> `RoundToIntegral(.., LONG)` (`:203`), **not a `ConvertLane`** | **admitted** (`RoundToIntegral` is not walked by `conversionRefusal`). It emits `emitShapeConversion(DOUBLE, LONG)` (`VarkaRoundingLowering.java:280`), the Java loop at -1, plus compares and blends on double masks. Its committed 128-bit rounding file is the 5 November pre-fusion baseline (both arms row path), so **no committed run times it fused at two lanes** |
| a constant division on the long lane (`hour(ntz)`, `CAST(dt AS BIGINT)`, `time_bucket`...) | `VarkaDivisionLowering` conversion form (`:522-537`, `convertShape` L2D then D2L) | admitted at -1 by design (538: 21.4 ns vs the magic's 44.7 at 128 bits); its D2L does not go through `ConvertLane` and 796a's form does not touch it |

Row 798a (open PR #2283) adds no decline for any of these: it declines `signum(DOUBLE)`, the ANSI
`CAST(DOUBLE AS INT)` and `ym * x`; it says plainly "798a therefore declines nothing for `dt / x`"
(branch `varka-798a`, 8.1). If 798a merges first nothing in this table changes.

So the **default two-lane beneficiaries of a lifted scalar D2L** are `CAST(x AS BIGINT)` (LEGACY
has no mask; ANSI/TRY add a `GuardedRange.floating`, i.e. double compares, `or`, `anyTrue`: the
masks 798 found slow at two lanes, so those are unmeasured and may lose), `time_from_seconds`
(a guard too) and the floor/ceil D2L step. `dt * x`/`dt / x` are not, until `L2D` is also lifted.
One check that settles whether a LEGACY BIGINT cast section exists at 128 bits: the committed
`VarkaFloatingCastBaselineBenchmark-...-epyc7763-128bit-results.txt` has `DOUBLE try_cast(w AS BIGINT)`
at 1.0X (row path on both arms, the plan refuses it) and no LEGACY `CAST(w AS BIGINT)`; the build
adds one (section 6).

#### (d) Where a width-dependent default lives; precedent

- Row 600 question 1 (`m8/VARKA-600.md:368-373`): "a default that differs by width, resolved from
  the emitted lane count, which is already in the shape key"; the owner answered yes on 20 November
  2026 (memory `width-dependent-defaults-allowed`). It said then that "no default in
  `VarkaEmitOptions` depends on the width yet". 600's own per-width `L2F` default was never built
  (row 600 moved to m10, `m8/PLAN.md:1412`).
- The shape the code has since taken, which 796b should copy: **an `AUTO` enum value as the
  option's default, resolved where the lane count is baked.**
  - `TableLookupForm.AUTO` (`VarkaEmitOptions.java:947`): `VarkaTableLookup.gather(options, lanes)`
    (`VarkaTableLookup.java:50-54`), `gatherPays(useAVX, lanes)` with `GATHER_MIN_LANES = 4`
    (`:40`, `:58-61`): "loses by about 30 times at 128 bits (two lanes), so the gather is taken
    at 4 lanes or more".
  - `maxChainDepth` auto (`AUTO_CHAIN_DEPTH = 0`, `VarkaEmitBudget.java:269`, resolved per lane
    width in `chainDepthCap` `:357-369`, with `chainCapLongBits` carrying the driver's width into
    the executors, `VarkaEmitOptions.java:585-590`).
  - `VarkaConversionLowering.narrowForm(options, longs, floats)` (`:265-271`) falls back from
    `SCALAR` to `ROUND_TO_ODD` where no lane count is baked, and the grouping asks the same method
    (`VarkaLoopEmitter.java:1855`), so weight and emission agree.
- At the session level the width already enters through `VarkaSessionEmit.resolve` (`MAGIC_MIN_LONG_BITS`)
  and `VarkaSessionEmit.of` fills `longBits` (`:234`, record field `chainCapLongBits`).

### 10.2 What has to be true (the admission, as 796 section 2 states it)

1. At 128 bits a default session must run the scalar form, not refuse: needs the lift (section 3).
2. The form must not change a byte at 256 bits or above, nor at level 3 (a DQ host, any width).
3. Every answer is Spark's: the form is whole-range (796 2), so no window, no guard, no new refusal.
4. The floor/ceil kernels, which run at -1 today and change under the new default, must not lose
   to the row path at 128 bits (unmeasured fused; section 7 risk 1).

### 10.3 The options for the refusal (the owner's; I do not decide)

**A. Lift the refusal for `D2L`/`F2L` where the form resolves to scalar lanes, at the unknown
level too (recommended).** `wideConversionForm` gains `AUTO` as its default, resolved to `SCALAR`
at exactly two baked long lanes and to `MAGIC` otherwise; `conversionRefusal` skips a `D2L`/`F2L`
that will take the scalar lanes; `takesScalarForm` holds at `convertsFallBack() || levelUnknown()`.
- Pros: the session level, the division form (538), `L2D`/`L2F` and level 3 stay exactly as they
  are; the change is local to `D2L`/`F2L`; the `AUTO` shape is the repo's own precedent; the scalar
  form is correct at any level, so unknown costs only speed, never an answer.
- Cons: the unknown level also covers an x86 host whose feature list was unreadable and non-x86,
  non-aarch64 hosts; on such a host with AVX512DQ at 128 bits the scalar lanes cost 5 calls where
  one instruction would do (the host was never read; 538 accepted that trade for the division). A
  new default for `wideConversionForm` touches about ten test readers of `BASE.wideConversionForm()
  == MAGIC` (section 5). More `D2L` kernels start fusing at 128 bits on the 7763 (ANSI/TRY casts
  included), each a possible two-lane loss, so the guard-bearing ones need the run (risk 2).

**B. Resolve level 2 at 128 bits too (drop `MAGIC_MIN_LONG_BITS` for conversions).**
- Pros: no new refusal logic; the form applies by the existing `convertsFallBack()` gate.
- Cons: level 2 also selects the division's magic form (`VarkaDivisionLowering:360-364`), which 538
  measured at 0.48 times the conversion form at 128 bits (44.7 against 21.4 ns for `hour`), and the
  `L2D` XOR split and 797's truncated magic (21.7 M rows/s); every constant division on the long
  lane at 128 bits would slow down. Unless the division is made width-aware as well, this is a
  regression for the common time kernels. I do not recommend it.

**C. A new level value between -1 and 2** (a "fallback host at 128 bits" level). Pros: the exact
fact is named; cons: every level switch, the shape key, the option table, `VarkaMatrixRuns` and the
census learn a new value; larger than A for the same effect.

**D. Build the option value and the default only for explicit levels, and leave -1 refusing.** A
session that names `useAVX=2` at 128 bits gets the form; the default session gains nothing, so
796's goal ("a default session at 128 bits casts to BIGINT faster") is not met. Smallest; I would
treat it as closing the row at 796a plus a doc note.

**E. A with the `L2D` lifted too** (so `dt * x`, `dt / x`, `CAST(l AS DOUBLE)` fuse at -1). Out of
796b's scope (`L2D` has no scalar form, and `dt / x` at two lanes lost 0.23x with the assembly,
798 6.5; the masks in its guard remain). A follow-up row if wanted.

### 10.4 The design (option A)

#### 4.1 The form

- `WideConversionForm` gains `AUTO`, appended after `SCALAR` (`VarkaEmitOptions.java:964`), and
  becomes the default of `VarkaEmitOption`'s `wideConversionForm` choice (`VarkaEmitOption.java:632-633`)
  and of `DEFAULTS` (`VarkaEmitOptions.java:1155`). Its tag keeps the default rendering empty.
- One resolver, `VarkaConversionLowering.wideForm(VarkaEmitOptions options, int longs)`:
  `AUTO` is `SCALAR` where `longs == 2` and `MAGIC` otherwise (4, 8, 16 lanes; 0 where the count is
  not baked; one lane stays `MAGIC`, unmeasured). Any other value is itself.
  Lane count read: the plan's baked long count (`Analysis.lanesOf(Lane.LONG)`), which honours
  `lanesOverride` (`Lane.emitLanes`, `Lane.java:467-477`), so a suite on a wide host can emit two
  long lanes with `lanesOverride=2` and run them.
- Every reader sees a resolved value: `weighedOptions(options, longs)` (796a, `:244-247`) and the
  `Analysis` constructor replace `AUTO` by `wideForm(...)`, so `takesMagic`, `takesScalarForm`,
  `VarkaRoundingLowering.takesMagic` and the budget's `weightOf` read `MAGIC`/`SCALAR`, never `AUTO`,
  and need no lane count of their own. The `emit` switch (`:317`) gets no `AUTO` case.
- The gate: `takesScalarForm` holds where the form is `SCALAR` and `convertsFallBack() ||
  levelUnknown()` (not at level 3, where one instruction converts, nor at an explicit level 3 under
  `SCALAR`, which keeps 796a's behaviour: `takesWideForm` false). The emission also needs the baked
  lanes (`takesScalarLanes`, `:236`), true at two.

#### 4.2 The refusal

`conversionRefusal` (`VarkaKernelPlan.java:756`): the `c.target() == LONG` branch (`:766`) skips a
`D2L`/`F2L` for which `VarkaConversionLowering.wideForm(options, Lane.emitLanes(options, Lane.LONG))
== SCALAR`. The `L2D`/`L2F` branch (`:771`) and the reason strings stay. The Javadoc (`:735-755`)
and the three tests that name the refusal change with it (section 5).

#### 4.3 Floor and ceiling to BIGINT

`VarkaRoundingLowering.takesMagic` is false under `SCALAR`, so at two lanes (level 2 explicit, and -1)
floor/ceil take the rint arm and its last step `emitShapeConversion(DOUBLE, LONG)` (`:280`), the
Java loop where conversions fall back. Under the new default that step uses the scalar lanes:
call `emitScalarToLong` (it parks the doubles in one local; reuse the `mask` scratch, `tmp[2]`, or
raise `scratch` from 3 to 4: the builder picks, the budget test settles which) where
`takesScalarLanes`-like conditions hold, and weigh it in `VarkaEmitBudget.weightOf`
(`:946-949` weighs only the magic arm; add the scalar arm's `scalarCalls(SCALAR_WEIGHT_LANES) - 1`
over the node's own weight). `emitScalarToLong` is `private static` in `VarkaConversionLowering`
(`:644`); make it package-private for the rounding class.

#### 4.4 What is unchanged

256 bits and wider: `AUTO` is `MAGIC`, so the default's bytes and weights do not move. Level 3: no
form is taken. `L2D`, `L2F`, the division, 797's truncated magic, the session's `resolve` and
`MAGIC_MIN_LONG_BITS` (`VarkaEvaluatorComponentsSuite:606` still asserts 256).

### 10.5 Files and tests

| file (main, `...` as above) | what |
|---|---|
| `.../varka/VarkaEmitOptions.java` | `AUTO` in `WideConversionForm`; its Javadoc and the `@param wideConversionForm` text (`:523-529`); default at `:1155` |
| `.../varka/VarkaEmitOption.java` | the `wideConversionForm` choice's default and comment (`:626-636`); the option table keeps the order |
| `.../varka/VarkaConversionLowering.java` | `wideForm`, `takesScalarForm` gate, `weighedOptions` and the `Analysis` resolution, `emitScalarToLong` visibility, class comment |
| `.../varka/VarkaKernelPlan.java` | `conversionRefusal` lift and Javadoc |
| `.../varka/VarkaRoundingLowering.java` | the scalar final step of floor/ceil, its scratch |
| `.../varka/VarkaEmitBudget.java` | the floor/ceil scalar weight |
| `.../varka/Analysis.java` | resolve `AUTO` once (it already reads `wideConversionForm`, `grep` showed it among the readers) |
| `sql/varka/matrix/option-classes.tsv` | `wideConversionForm` reason gains `wideForm()` |
| `sql/varka/plans/m8/VARKA-796.md`, `PLAN.md` | section 9.2 and row 796's state |
| `docs/sql-varka.md` | the sentence on 128-bit `BIGINT` casts, if it names the refusal (grep first) |

Readers of `BASE.wideConversionForm() == MAGIC` that decide "bounded forms" and must ask the
resolved form instead (they live in test code, `git grep -n 'wideConversionForm()'`): `VarkaMatrixRuns.boundedForms`
(`:352-355`; callers `:359, :369, :411, :419, :428`), `VarkaBigIntConformanceSuite:42`,
`VarkaTypeConformance:199`, `VarkaIrFuzzSuite.scala:677`, `VarkaFloatingLaneSuite.scala:760`,
`VarkaFloatingCastBaselineBenchmark.takesBoundedForms` (`:231`). A bounded form needs `convertsFallBack()`
and the resolved form `MAGIC`, which now depends on the lane count: pass the lane count in, or ask
`VarkaConversionLowering.wideForm`. The matrix's `credited(BASE)` is level 2 at 256 bits, still
`MAGIC` there.

Tests (CI only; no local run), each with what it catches:
1. `VarkaEmitterFloatToIntegralSuite.avx2ToLong` over an `AUTO` arm at lane counts 2, 4, 8 (the
   suite iterates `avx2Arms()`, `:419-420`): `D2L`/`F2L` under LEGACY/TRY/ANSI against the reference
   on every `cells(source)` cell. Catches a resolution picking the wrong form at a width.
2. The three refusal tests flip at two lanes and hold elsewhere: `VarkaEmitterFloatToIntegralSuite`
   `unknownLevelRefusal` (`:908-916`) and `:396`, `VarkaEmitterFloatingCastSuite:524`. At -1 with two
   baked long lanes `D2L`/`F2L` are admitted and `L2D`/`L2F` refused; at four lanes `D2L` still refused.
   Pass the lane count by `lanesOverride`.
3. `VarkaEmitterBudgetSuite` (next to 796a's `:891` test): the `AUTO` arm at two lanes emits
   `scalarCalls(2) = 5` lane calls for `D2L`, 6 for `F2L`, and at four lanes 23 (the magic);
   floor/ceil's last step at two lanes `scalarCalls(2)` against 1 before; the weight equals the
   emission (the 796a test's pattern).
4. A bytes test: `AUTO` at 2 lanes has the bytes of `SCALAR`; at 4 and 16 the bytes of `MAGIC`; at level
   3 the bytes of the old default (`VarkaEmittedBytesSuite`, the `useAVX=3` arm unchanged).
5. `VarkaEmitterRoundingSuite` (it has a `MAGIC` pin at `:783`): floor/ceil at two lanes under
   `AUTO` at -1 and 2, every `cells` and the tie rows, answers equal Spark's; four lanes keep the magic
   window. Catches the scratch reuse and the scalar last step.
6. `VarkaTwoLaneDefault128Suite` (sql/core; `master` has it, 798a extends it): a default session on
   a JVM at 128 bits plans `CAST(w AS BIGINT)` as fused, answers equal Spark's on the LEGACY, TRY and
   ANSI forms including NaN, the infinities and the long's edges; and `EXPLAIN` shows no refusal
   for it. On a DQ host the plan is level 3 and the suite asserts that instead (derive the host at
   run time, README rule 7).
7. `VarkaMatrixSuite` / `VarkaMatrixRuns`: the `useAVX=2,wideConversionForm=SCALAR` configuration
   from 796a stays (it is no longer the default arm); the default arm now differs by width;
   `VarkaEmitOptionClassSuite` and `VarkaEmitOptionSuite` run unchanged in intent.
8. `ownJvm` (README rule 9): a suite that makes a `BIGINT` cast fuse as a long kernel beside an int
   lane may need `@VarkaSuite(ownJvm = true)`; check `git grep -c -E 'ownJvm = true|VarkaOwnJvm'` in
   each suite step 2 and 5 touch.

Expected generated moves (regenerated by `dev/varka_regen_generated.sh --all`; CI names what is
stale): `sql/varka/emitted_bytes.json`: the `lanes` digests and `option_arms` at key `"4"` (128 bits,
two long lanes) for every arm whose level is below 3 (`useAVX=-1`, `0`, `1`, `2` and any arm built on
them) over kernels holding `D2L`, `F2L`, floor or ceil to BIGINT; key `"16"` unchanged; `useAVX=3`
unchanged (a check, not an expectation to trust: the first CI report is the evidence). The 796a arm
`wideConversionForm=SCALAR over useAVX=2` stays and now equals `AUTO`'s at `"4"`. Also possibly
`coverage.json`, `width_audit.json` and the two-lane census `m8/results/VARKA-612-refused.txt`
(the `BIGINT` cast leaves its refused list at 128 bits), `config-suite-seconds.tsv`.

Registered counts: `D2L` at two lanes 5 lane calls (2n+1), `F2L` 6, the magic 23 and the assembly
41 at four or more; floor/ceil's conversion 1 call before, 5 after at two lanes.

### 10.6 The measurement

All on the committed path: `benchmark.yml` on an EPYC 7763, the lead dispatches; commit results and
provenance as 796a did.

1. **`VarkaWideConversionBenchmark`** (`sql/catalyst/src/test/java/org/apache/spark/sql/VarkaWideConversionBenchmark.java`),
   section "a double cast to bigint by the AVX2 forms", a new arm `the default (AUTO)` beside the
   existing four (arms list `:108-126`), at 128 bits (`-XX:MaxVectorSize=16`) and at 256 bits:
   - 128 bits: the default reads within 5 per cent of `scalar lanes` (796a: 1584.7, 1538.8,
     1249.2 M rows/s) on every rung, and past 2^51.
   - 256 bits: the default reads within 5 per cent of `the truncated magic` (1807.2, 1680.3, 1324.5),
     the no-regression control. The arm is the proof that the option resolves per width.
2. **`VarkaFloatingCastBaselineBenchmark`** (core), 128 bits on the 7763, no `fuseCheck=false`: the
   `DOUBLE try_cast(w AS BIGINT)` sections (now fused; today 1.0X), plus a new LEGACY and ANSI
   `DOUBLE CAST(w AS BIGINT)` pair at both null densities. `fusesToBigint(emit)` (`:213-218`)
   decides each section's expected fusion from the plan, so the sections need no list edit. The bar,
   per the 612/729/798a precedent: a section that fuses is no slower than the row path; one that
   loses (ANSI and TRY carry the guard masks, which 798 found slow at two lanes) is declined at two
   lanes by `declinesTwoLaneChecks`, as 798a does for the ANSI int cast, in the same part or a row.
3. **`VarkaRoundingBaselineBenchmark`** (core), 128 bits, the `DOUBLE floor(x)` and `ceil(x)`
   sections, both modes, both densities: the committed 128-bit file predates fusion, so this run is
   the first fused reading at two lanes. Bar: 1.0X or better against the row path, else a decline.
4. **The 9V45 (Zen 4) is not needed**: it has AVX512DQ, resolves level 3, and the form is never
   taken there; the `useAVX=3` bytes arm unchanged is the check. The Arm runner likewise resolves
   level 3. A 256-bit 7763 run of item 1 is the control only.

Predictions, registered before any run (a bar for each, not a forecast I can defend): the default
arm of item 1 matches scalar lanes at 128 bits and the magic at 256; LEGACY `CAST(w AS BIGINT)` at
128 bits fuses and beats the row path (the standalone scalar lanes are 3.1 times the assembly there;
the int-lane LEGACY cast, which has no mask and no D2L, is 4.9 times the row path, `VARKA-798.md` 3;
so a mask-free long cast should be well above 1.0X, which the run must show);
ANSI/TRY and floor/ceil are the unknowns, scored by items 2 and 3.

### 10.7 Risks

1. **Floor/ceil change form at two lanes and are unmeasured fused.** They were admitted at -1 before
   with a Java-loop D2L and double-mask compares and blends; the new last step removes one fallback
   but the compares stay. If item 3 reads under 1.0X they need the two-lane decline
   (`VarkaRoundingCompiler`, by `declinesTwoLaneChecks`) in this part, which the size allows.
2. **More kernels fuse at 128 bits on the 7763**: the guard-bearing casts (ANSI, TRY),
   `time_from_seconds`. The same masks that made the ANSI int cast 0.66 to 0.97 times the row path
   apply; item 2 decides, and declines are cheap (798a's shape). `time_from_seconds` has no 128-bit
   section; add one or decline it at two lanes, builder's call after the run.
3. **The unknown level covers hosts never read** (unreadable list, other architectures). Scalar
   lanes are right on all of them and fast where D2L is not an instruction; on a DQ host that
   failed to read they are 5 calls where one would do. The log warning already exists
   (`VarkaSessionEmit.java:271-280`). Stated to the owner in section 3, option A cons.
4. **Cache keys**: the shape key renders the options; `AUTO` is the default so the rendering is
   empty and the lane count is in the key (600's argument, 10.1), so a 128-bit session and a
   256-bit one cache apart, as before. A driver at 128 bits and executors at 256 (a heterogeneous
   cluster) resolve per JVM; `chainCapLongBits` shows the repo's way of pinning the driver's width
   (`VarkaSessionEmit`, VARKA-697); `wideForm` reads the plan's baked lanes, the executor's own,
   which is the rule 7 of the README (derive at run time). Name this in the plan; no extra mechanism.
5. **Mixed kernels**: a `D2L` in a kernel whose other lane has a different count (float beside long)
   is the `VarkaSpeciesGuard` case: the budget test and README rule 9's `ownJvm` apply.
6. **One long lane** (`-XX:MaxVectorSize=8`): `AUTO` stays `MAGIC` and the refusal stays; unmeasured.
   The owner said two lanes only.
7. **The 796 section 9.1 numbers are a standalone microbenchmark**, not a SQL kernel: the end-to-end
   gain is what items 2 and 3 measure; do not quote the 73 times for a query.
8. A test that names a form as the default (`VarkaWideConversionBenchmark:194,233`, the
   `fusesToBigint`/`takesBoundedForms` pair) must ask the resolved form (section 5).

### 10.8 Sequencing and size

Part 796b, branch `varka-796b-scalar-default` from `master after 796a merged` (README rule 10;
796a is PR #2282, not merged, so 796b waits on it: its `SCALAR` value and tests are the base). The
`VARKA-798` part 798a (#2283) touches `DeclineSink`, `VarkaFloatingCastCompiler`, `VarkaTwoLaneDefault128Suite`
and the two floating baseline benchmarks: not the same lines, but test 6 and benchmark item 2 overlap, so merge order is
the owner's (memory `order-merges-of-overlapping-prs`); suggested: 798a, then 796a, then 796b, so
the 128-bit baselines 798a re-runs are the 796b baselines too.

Size by counted lines (`dev/varka_msg_check.py size`): main about 110 (`wideForm` and resolution 35,
refusal lift 12, gate 10, rounding scalar step and weight 35, option, Javadoc and comments 20); tests
about 190 (items 1 to 6); benchmark arms about 45; plan text about 60. About 400 in all, under the
1000 cap. Generated files and results do not count.

Order: step 0 B0 premises (each `grep -c` prints a count: `wideConversionForm` readers list
above, `conversionRefusal` at `VarkaKernelPlan:756`, `emitScalarToLong` present); edit main;
`dev/varka_regen_generated.sh --all`; tests by CI; the lead dispatches the runs of section 6; the
builder scores them in `VARKA-796.md` 9.2 and the row. No push, no PR number in the text (README rule 3).
Builder: not Sonnet-class without the owner's word; the resolution touches `Analysis`, the plan and
the rounding lowering and needs a full-strength read of the shape key (my judgement, not a repo rule).


### 10.9 Outcome: 796b built on `varka-796b`

Built option A as decided above, in `VarkaConversionLowering.wideForm(options)`, which reads the
options only (`Lane.emitLanes`), so `Analysis` is unchanged and `validityByWidth=false`, which bakes
no width, keeps `MAGIC`; `L2D` and `L2F` stay refused at the unknown level.

**The hold, and the run that read it.** More `D2L` kernels fuse at two lanes, the ANSI and TRY
casts among them, whose guards use masks. 796a's benchmark had no guarded cast, so the default was
held until the section 6 item 2 run was read: `VarkaFloatingCastBaselineBenchmark` at 128 bits on
the 7763 with its new LEGACY and ANSI `CAST(w AS BIGINT)` sections and `try_cast`. That run is
50630571839 (the pull request's head `ab296673114`, `-XX:MaxVectorSize=16`), best times in ms,
row path against Varka:

| section | no nulls | | one in ten null | |
| :--- | ---: | ---: | ---: | ---: |
| `try_cast(w AS BIGINT)` | 268 to 80 | 3.35x | 267 to 80 | 3.34x |
| `CAST(w AS BIGINT)`, LEGACY | 82 to 15 | 5.5x | 81 to 12 | 6.8x |
| `CAST(x AS BIGINT)`, ANSI | 85 to 109 | 0.78x | 78 to 138 | 0.57x |
| `time_from_seconds(s)` | 84 to 100 | 0.84x | 83 to 157 | 0.53x |

The two guarded forms whose guard is double-lane masks lose, as row 798 found for the ANSI cast
to `INT`; the `try_cast` and the LEGACY cast win. So both losers decline at two lanes through
`declinesTwoLaneChecks`, on the pull request itself rather than in a follow-up: the ANSI cast of a
`DOUBLE` to `BIGINT` under row 798's reason, and `time_from_seconds` over a `DOUBLE` or a
`FLOAT` under `TWO_LANE_TIME_FROM_SECONDS_REASON`: a `FLOAT` argument is widened to the double
lane before the same guard, as `signum`'s is, and the width audit lists its double compares at two
lanes as unsupported by C2. The ANSI cast of a `FLOAT` to `BIGINT` keeps fusing unmeasured, as
its `INT` form does: its guard is on the `FLOAT` lane, four lanes at 128 bits. Of 10.6's predictions, this run scores
two: LEGACY `CAST(w AS BIGINT)` fuses and beats the row path, true (5.5 and 6.8 times); and of the
unknowns, TRY wins and ANSI loses. Item 1's and item 3's are unread.

What the hold still names, for the item 3 run after the pull request: floor and ceil to `BIGINT`,
which under `AUTO` now end in the scalar lanes at the default's unknown level at two lanes
(`VarkaRoundingLowering.takesScalarLanes`), with no fused 128-bit measurement (10.1(c), risks 1
and 2); and the ANSI cast of a `FLOAT` above. A section of that run that loses is declined at two lanes the
same way.

**Item 3, the floor and ceil run (21 December 2026).** `VarkaRoundingBaselineBenchmark` at 128 bits
on the 7763, `benchmark.yml` run 50897198784 (the pull request's head `b45a926e6b8`,
`-XX:MaxVectorSize=16`), best times in ms, row path against Varka, the committed pair
`sql/core/benchmarks/VarkaRoundingBaselineBenchmark-jdk25-runner-epyc7763-128bit-796b-results.txt`
and `-provenance.txt` (the file before the decline; the decline's rerun is a new pair):

| section | no nulls | | one in ten null | |
| :--- | ---: | ---: | ---: | ---: |
| `DOUBLE floor(x)`, LEGACY | 81 to 97 | 0.8X | 80 to 87 | 0.9X |
| `DOUBLE ceil(x)`, LEGACY | 78 to 97 | 0.8X | 80 to 88 | 0.9X |
| `DOUBLE floor(x)`, ANSI | 82 to 379 | 0.2X | 82 to 418 | 0.2X |
| `DOUBLE ceil(x)`, ANSI | 80 to 370 | 0.2X | 80 to 414 | 0.2X |
| `DOUBLE floor(xw)` and `ceil(xw)`, LEGACY | 82 to 94 | 0.9X | 80 to 88 | 0.9X |
| `DOUBLE floor(xwf)` and `ceil(xwf)`, ANSI | 82 to 372 | 0.2X | 82 to 419 | 0.2X |
| `INT floor(i)`, LEGACY and ANSI | 79 to 18 and 17 | 4.4X, 4.6X | 80 to 12 and 82 to 11 | 6.9X, 7.2X |

The bar missed (1.0X or better against the row path): **declined at two lanes in this part**, by
`declinesTwoLaneChecks` in `VarkaRoundingCompiler.floorOrCeil`, under
`TWO_LANE_FLOOR_CEIL_REASON`, in both modes and for a `FLOAT` operand as well as a `DOUBLE`, which
the analyzer widens to the double lane (the same finding as `time_from_seconds`'s). The causes the
sheet already names: the compares and blends on double masks of the rint arm (10.1(c)), and under
ANSI the range guard on double masks. `INT floor(i)`, read 4.4X to 7.2X, and `BIGINT` keep fusing;
`rint(x)`, read 0.9X dense and 1.0X with nulls, is not the bar's and keeps fusing.
The benchmark lists `floor` and `ceil` over `x`, `xw` and `xwf` as fusing only where the session
does not decline two-lane checks. A 128-bit rerun on the new head is owed; it should read about
1.0X, the row path on both arms. The committed 5 November 128-bit file reads these sections at
1.0X because both of its arms were the row path before fusion, so it is no evidence that the fused
form once ran at the row path's speed. Section 10.5's rows 3 and 5 hold as written for the emitter, which
the decline does not touch; they no longer describe a default two-lane session's kernel.

**The rerun after the decline (22 December 2026).** The same benchmark at 128 bits on the 7763,
`benchmark.yml` run 50920388300 (the pull request's last head `4888ce0592f`,
`-XX:MaxVectorSize=16`), committed as
`sql/core/benchmarks/VarkaRoundingBaselineBenchmark-jdk25-runner-epyc7763-128bit-796b-2-*`, reads
every `DOUBLE` floor and ceil section at 1.0X in both modes and at both densities, over `x`, `xw`
and `xwf` (best times 76 to 83 ms on both arms), as predicted: the declined form is the row path.
`INT floor(i)` keeps fusing at 4.5X and 5.2X dense, 6.5X and 7.2X with nulls. #2295 merged
(`6ba300c880a`). A control run on master before it (`06488708b11`, run 50945493884, committed as
`...-128bit-2-*`) reads the same sections at 0.6X to 0.7X under LEGACY and 0.2X under ANSI. Its
other sections under the row path predate this row: `factorial`, ANSI `round(l, -3)` and `rint`
move to milestone 10 by the owner's answer 2(a) of 22 December 2026, recorded by the close
(#2313: `VARKA-354.md` 14.8 and `m10/SCOPE.md` item 157); `round`, `bround` and `truncate` of a
`DOUBLE` at scale 2 are row 800's; and `truncate(l, -3)` of a `BIGINT` with nulls, 0.8X under
LEGACY and 0.9X under ANSI here and 0.9X in both on the rerun, at the edge of the 10% noise bar,
is read again by item 157's run and joins it if it stays under 0.9X.

**Item 1, the default arm (22 December 2026).** `VarkaWideConversionBenchmark` on master
`7502a7228da` on the 7763. At 256 bits, `benchmark.yml` run 51051925172 (attempt 4), committed as
`sql/catalyst/benchmarks/VarkaWideConversionBenchmark-jdk25-runner-epyc7763-796b-*`, the section
"a double cast to bigint by the AVX2 forms" reads, in M rows/s:

| arm | L2 | L3 | past L3 |
| :--- | ---: | ---: | ---: |
| the truncated magic | 1807.2 | 1681.4 | 1283.5 |
| the default (`AUTO`) | 1803.2 | 1673.0 | 1288.7 |
| scalar lanes | 1043.0 | 975.5 | 890.1 |

The default is within 1 per cent of the magic on every rung, inside the 5 per cent bar: `AUTO`
resolves to the magic at 256 bits, the no-regression control. The 128-bit half (run 51051886326)
is still waiting for an EPYC 7763 through the CPU retry; by the owner's answer 1(a) of
22 December 2026 the close commits it if it has run, or names it as left in milestone 10.

**Adapted from the sheet.**
- The ANSI benchmark section casts `x`, not `w`: Spark's ANSI cast raises on `w`'s NaN, infinities
  and values past the long.
- Floor and ceil to BIGINT end in `emitScalarToLong` wherever the form resolves to `SCALAR`, so
  796a's explicit `SCALAR` arm now moves for those kernels at every lane count; their weight is
  `scalarCalls(8) - 1` over the level 3 weight, a fixed over-weight at two lanes.
- `L2D` at an explicit level 0 to 2 and two lanes takes the XOR split under the resolver, which
  the sheet's 4.4 left unchanged. This is unmeasured; default sessions are unaffected because
  `L2D` is refused at the unknown level.
- `VarkaMatrixRuns.credited` pins `AUTO` to `MAGIC`, so generated records read the same at 128
  bits. The option matrix gains the configuration `useAVX=2,wideConversionForm=MAGIC`.
