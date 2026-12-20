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
