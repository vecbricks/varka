# VARKA-709: Decline the truncating NTZ-to-TIME cast at two long lanes

## 1. Where this came from

Row 709 of `m8/PLAN.md`, filed on 28 November 2026 from row 340's step 6 at 128 bits
(`VARKA-340.md` 10.5) and row 612's 128-bit half (`VARKA-612.md` 9.6). In
`sql/core/benchmarks/VarkaTimestampNtzFieldsBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`
(run 46137364599 of vecbricks/varka, master `fb7d8261711`, AMD EPYC 7763 at
`-XX:MaxVectorSize=16`) the section `CAST(ntz AS TIME(3))` fuses whole and reads 0.68x of the
row path by best time without nulls (91 / 133 ms, 45.6 against 66.4 ns a row) and 0.72x with one
row in ten null (93 / 129 ms, 46.4 against 64.5 ns a row); the varka arm is more than 1.3 times
slower in both, the margin one run needs. The same file's `CAST(ntz AS TIME)` reads 1.15x and
1.25x, and the 256-bit file of the same class (run 46055743205) reads the truncated section at
3.7X and 4.6X. Row 710, which merged as #1882 before this row started, measured the same pattern
in `dt / 24`: a form that divides by a long constant twice is slower than the row path at two
64-bit lanes, and its reason names the pattern rather than a cause. This row supplies the cause.

## 2. The admission check, done

The loss is stated by the committed 128-bit runner file above; one run is enough because the
margin exceeds 1.3x. What remains to admit the fix is which node costs the time, and that no
existing mechanism already declines the form.

**The emitted kernel, read at two long lanes.** `dev/varka_emit.sh "CAST(ntz AS TIME(3))"
--columns ntz:timestamp_ntz --asm --width=16` and the same run of `"CAST(ntz AS TIME)"`, on
`varka-709`:

| | `CAST(ntz AS TIME)` | `CAST(ntz AS TIME(3))` |
|---|---|---|
| shape hash | `b472660c15e1a69c` | `91a9657fbd1f78ed` |
| `loopDense0` bytes | 281 | 333 |
| LongVector invocations | 14 | 16 |
| DoubleVector invocations | 1 | 2 |
| conversion invocations | 2 | 4 |
| `ConstDivide` nodes | 1 (`divc:10546875`) | 2 (the same, and `divc:1000000`) |

The truncated form is the untruncated one plus `(mul (divc:1000000 (mul <nanos> 1000)) 1000)`.
The two extra `IntArith MUL` nodes are the `LongVector` 14 to 16 and add only `vpmullq`. The
`divc:1000000` is the node that costs the time: on the long lane `VarkaDivisionLowering` emits a
`ConstDivide` as the conversion form, `L2D` + `vdivpd` + `D2L`, and the table's `DoubleVector`
1 to 2 and `convert` 2 to 4 are exactly that one more conversion division. C2's assembly for
`loopDense0` names the same three instructions (`vcvtqq2pd`, `vdivpd`, `vcvttpd2qq`). The row
path pays a scalar multiply-shift for `nanos / 1000000`; at two long lanes the truncation pays a
dependent vector divide that serves two rows an instruction, which is why the extra division
turns a 1.15x win into a 0.68x loss.

**What already declines it: nothing.** Row 612's tree refusal (`VarkaKernelPlan.Kind.
TWO_LANE_CHECK`) declines only a form whose own node is a long-lane check (`IntArith` or `IntNeg`
in `FAIL`/`NULL`, or a `GuardedRange` on the long lane). This cast builds none - its truncation is
a `ConstDivide` - so the refusal does not reach it. Row 710's rule declines a day-time interval
dividend whose reciprocal's denominator is not a power of two; it is that family's, not this
one's. The mechanism 710 adopted - a second long constant division at two lanes - is the finding
this row adopts.

The check would have rejected the decline if `CAST(ntz AS TIME)` had also lost (then the floor
division inside `microsOfDay`, not the truncation, would be the cost and the fix would be another
node's), and it rejects the second option the row offers - a cheaper lowering - because neither
form `emitConstDivide` can take today is cheaper: the conversion form and the magic form both pay
a `vdivpd`, and the long lane has no 64-bit multiply-high at two lanes. So the row's first option,
the decline, is the fix.

## 3. The design

### 3.1 The decline in `ntzToTime`

`VarkaTimeCompiler.ntzToTime` builds the nanosecond of the day for every precision, then, for
`to.precision() < TimeType.MICROS_PRECISION()`, adds the truncating `ConstDivide` and its product.
The truncation declines where the session declines two-lane checks
(`DeclineSink.declinesTwoLaneChecks`), through a reason of its own in `VarkaKernelPlan`,
`TWO_LANE_NTZ_TIME_TRUNCATE_REASON`, beside `TWO_LANE_DAY_TIME_DIVIDE_REASON`. The reason names
the measured pattern and the truncation, since there is no check to name:

> a TIMESTAMP_NTZ cast to a TIME below microsecond precision, on an x86 host whose 64-bit
> species have two lanes or fewer: the fused form divides by a long constant to truncate, and
> that form ran slower than the row path there (VARKA-709)

The decline sits after the child compiles, so a child that declines on its own keeps its reason:
when `n` is empty it is returned as it is. At `to.precision() >= MICROS_PRECISION()` there is no
truncation and `n` is returned as it is, so the form the row path's own `CAST(ntz AS TIME)` and
`CAST(ntz AS TIME(6))` build still fuses at every width. On a host with four or more 64-bit
lanes, or aarch64 where `twoLaneMasksFallBack` is false, `declinesTwoLaneChecks` is false and the
truncating form fuses unchanged.

The benchmark follows the compiler: `VarkaTimestampNtzFieldsBaselineBenchmark.sections` lists
`CAST(ntz AS TIME(3))` as fusing only where the session does not decline two-lane checks, as
`make_timestamp_ntz(d, tm)` already is (VARKA-710), and the class's javadoc says so.

### 3.2 What is deliberately unchanged

* `CAST(ntz AS TIME)` and `CAST(ntz AS TIME(6))`: no truncating division, so they fuse at both
  widths (measured 1.15x/1.25x at 128 bits and 4.4X/5.7X at 256).
* `CAST(ntz AS TIME(p))` for `p >= 7`: `TimeType.MAX_PRECISION` is 9 but a microsecond count has
  no digit past the sixth, so the existing code returns the nanosecond count for `p >= 6` and
  this task does not touch it.
* The floor division inside `microsOfDay` (one long constant division, `divc:10546875`): the
  untruncated cast measured a win at two lanes, so it stays fused.
* `hour`, `minute`, `second` of an NTZ value and the calendar fields: another lowering, no
  change.
* Row 710's day-time interval divisor refusal and its reason: another family.
* Row 612's checked-form refusal and `twoLaneMeasured`: unchanged.

### 3.3 Registered op counts

From `dev/varka_emit.sh ... --asm --width=16` on `varka-709`, the `loopDense0` table:

| expression | bytes | IntVector | LongVector | DoubleVector | convert | VectorMask |
|---|---|---|---|---|---|---|
| `CAST(ntz AS TIME)` | 281 | 0 | 14 | 1 | 2 | 0 |
| `CAST(ntz AS TIME(3))` | 333 | 0 | 16 | 2 | 4 | 0 |

After the decline there is no emitted method at two long lanes for `CAST(ntz AS TIME(3))`; the
form declines instead. The counts at four lanes and wider are unchanged, which the existing
emission oracles (`emitted_bytes.json` and the emitter suite) hold; this task changes no bytes
there. The decline is what the new compiler test of section 5 asserts.

## 4. Files

| file | what |
|---|---|
| `VarkaTimeCompiler.java` | `ntzToTime` declines `p < 6` under `declinesTwoLaneChecks`, after the child compiles |
| `VarkaKernelPlan.java` | `TWO_LANE_NTZ_TIME_TRUNCATE_REASON`, beside the other two-lane reasons |
| `VarkaExpressionCompilerSuite.scala` | the decline at the pinned two-lane admission, and the fused forms |
| `VarkaTimestampNtzFieldsBaselineBenchmark.java` | the section's `fuses` flag follows the refusal, and the javadoc |
| `sql/varka/width_audit.json`, `docs/sql-varka.md`, the census, `VARKA-612-refused.txt` | regenerated by `dev/varka_regen_generated.sh --all` |
| `sql/varka/plans/m8/PLAN.md`, this file | the row's state and the record |

`VarkaTimestampNtzFieldsBaselineQueriesSuite` already loops over both refusal settings on
`sections(...)`, so its fuse check follows the benchmark's list with no edit.

## 5. Tests, and what each is for

* `VarkaExpressionCompilerSuite`, new test "a truncated NTZ-to-TIME cast declines on a two-lane
  host, the untruncated forms fuse there": under `new VarkaAdmission(java.util.Set.of(), true)`
  the pinned two-lane admission, `Cast(ntz, TimeType(3))` and `Cast(ntz, TimeType(0))` decline
  with `TWO_LANE_NTZ_TIME_TRUNCATE_REASON`; under `VarkaAdmission.NO_HOST_REFUSAL` they fuse;
  `Cast(ntz, TimeType(6))` and `Cast(ntz, TimeType())` fuse under both. The oracle is the
  compiler's own `declines`, the same form the two-lane tests of rows 612 and 710 use. It catches
  the form regressing to a fused kernel at two lanes, and the untruncated forms being swept into
  the refusal.
* `VarkaTimestampNtzFieldsBaselineQueriesSuite`'s existing fuse test runs `sections(false)` and
  `sections(true)`, so the benchmark's list and the compiler cannot disagree at either setting.
  With the section listed `NONE` under the refusal, a 128-bit run's `requireBaseline` expects the
  row path and passes.
* `VarkaExpressionCompilerSuite`'s existing NTZ field and cast tests hold the fused forms at the
  default admission, so the four-lane and wider behaviour is covered without a new test.

None of the pinned fixtures moves: no emitted byte changes at four lanes and wider, and the
benchmark's list changes only the section's `fuses` flag under the refusal.

## 6. The measurement

The decline's own runner evidence is the committed 128-bit file of section 2; under the refusal
both arms of the section run the row path, so its ratio is 1.0X by construction and needs no new
dispatch. The 256-bit section is unchanged and still fuses; the queries suite's fuse check holds
it. The 128-bit companion file named in row 612's second run (row 710b) will record the section
as `NONE`, which needs no new run from this row.

The A/B pairs, when that file is read, are `spark row path (varka off)` against `varka on` for
`CAST(ntz AS TIME(3))` and its controls `CAST(ntz AS TIME)` and `CAST(tm AS TIMESTAMP_NTZ)`, each
with no nulls and with one row in ten null, at both widths.

### 6.1 Predictions, registered before the run

1. At two long lanes `CAST(ntz AS TIME(3))` declines, so both arms time the row path and the
   section reads 1.0X within the band in row 612's second 128-bit run. The rule: a form that
   divides by a long constant twice at two lanes declines, as row 710 ruled.
2. At 256 bits the section still fuses and keeps its 3.7X and 4.6X, because the refusal is
   conditioned on `declinesTwoLaneChecks` and the emitted bytes there do not change.
3. `CAST(ntz AS TIME)` and `CAST(ntz AS TIME(6))` still fuse at both widths and keep the 256-bit
   file's 4.4X and 5.7X, and the 128-bit file's 1.15x and 1.25x.

## 7. Risks

1. The decline could catch a cast the measurement did not cover, such as `TimeType(0)`; the
   compiler test asserts `TimeType(0)` and `TimeType(3)` decline, and the rule is the same
   truncating division for every `p < 6`. The risk a non-truncating form is caught is covered by
   the test's fused `TimeType()` and `TimeType(6)` assertions.
2. The benchmark's `fuses` flag could disagree with the compiler on a host whose refusal setting
   differs from the one the class reads; the queries suite checks both settings and fails the
   build, not the runner.
3. A child that declines for its own reason could be masked by the new decline; `ntzToTime`
   returns an empty child as it is before the refusal, and the compiler suite's existing
   decline tests would show a changed reason.

## 8. Sequencing

1. The plan: this file and the row's `Planned` state in `m8/PLAN.md`.
2. The decline, its reason, the compiler test and the benchmark's list, in one commit; the
   catalyst suite and the sql queries suite pass.
3. `dev/varka_regen_generated.sh --all`, committed with what it moved.
4. The review's verified findings fixed, then the merge of `origin/master` and the pre-push gate.

## 9. Outcome

Built on `varka-709`, not pushed. The node that costs the time is the truncation's
`ConstDivide`: at width 16 `CAST(ntz AS TIME(3))` carries one more `divc` than
`CAST(ntz AS TIME)` and the emitter's table shows the extra conversion form (`DoubleVector` 1 to
2, `convert` 2 to 4). The truncated form declines where the session declines two-lane checks,
with `VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON`; `CAST(ntz AS TIME)` and
`CAST(ntz AS TIME(6))`, which keep only the day's floor division that measured a win, stay fused.

The fix is the row's first option, so no new benchmark run was dispatched: under the refusal both
arms of the section run the row path, and its 128-bit companion file is row 612's second run
(row 710b). The 128-bit evidence stays
`sql/core/benchmarks/VarkaTimestampNtzFieldsBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`
(run 46137364599), where the section fuses and reads 0.68x and 0.72x, more than 1.3x slower, and
the 256-bit file (run 46055743205) still reads 3.7X and 4.6X. `CAST(ntz AS TIME)` keeps 1.15x and
1.25x at 128 bits and 4.4X and 5.7X at 256.

6.1's predictions, scored:

1. The 128-bit section declines, so its two arms time the row path. **Right** in direction; the
   new 128-bit file is 710b's and reads 1.0X by the decline.
2. The 256-bit section still fuses. **Right**: the refusal is conditioned on
   `declinesTwoLaneChecks`, and the queries suite's fuse check under `sections(false)` and the
   unchanged `emitted_bytes.json` hold it.
3. `CAST(ntz AS TIME)` and `CAST(ntz AS TIME(6))` still fuse at both widths. **Right**, asserted
   by the new compiler test and the queries suite's two refusal settings.

What moved that the plan did not list: nothing beyond section 4. `dev/varka_regen_generated.sh
--all` moved `sql/varka/width_audit.json` (the `128` entries of `CAST(ntz AS TIME(0))` and
`CAST(ntz AS TIME(3))`, each now one `declined:` line), `docs/sql-varka.md` (the two rows' last
cell reads `not emitted: ...`) and the two-lane census `VARKA-612-refused.txt` (two rows added,
`46 of 586`).

Tests: `catalyst/testOnly *VarkaExpressionCompilerSuite` ran 194, all passed;
`sql/testOnly *VarkaTimestampNtzFieldsBaselineQueriesSuite` ran 3, all passed. A planted fault
(`false && sink.declinesTwoLaneChecks()`) failed the new test. The review added a case at the
production default in `VarkaTwoLaneDefault128Suite` and the new form to the javadoc lists that
enumerate what the setting refuses.

Left for later: none. The section's new 128-bit reading is row 612's second run (row 710b).
