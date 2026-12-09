# VARKA-613: No projection that fuses in part slower than the row path

## 1. Where this came from

Row 613 of `PLAN.md`, added on 14 November 2026 from the day-time baseline runs of row 103's
first part (#1534, `VARKA-103.md` 10), run 43582841112 at 256 bits and run 43582853857 at 128.
The section `extract DAY, HOUR, MINUTE and SECOND together` fuses in part: `extract(DAY FROM
dt)` fuses, and the other three wait for 103b (`VARKA-103.md` 5). The projection is then slower
than not fusing it at both widths.

## 2. The admission check, done

Read on master at `e5d70012bdc`, 20 November 2026, with the fresh runner run the lead pointed
to. No run was made for this plan.

1. **The loss, committed.** In
   `VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` the varka on arm
   reads 66.1 ns a row against 47.2 for the row path without nulls, and 67.4 against 49.9 with
   one row in ten null. In
   `VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` it reads 94.4
   against 47.2, and 93.7 against 50.3.
2. **The fused entry is fast, so the loss is the partial plan.** In the same 256-bit file
   `extract(DAY FROM dt)` alone reads 3.9X without nulls and 4.9X with them. A fresh EPYC 7763
   run at 256 bits on master `e5d70012bdc` (run 44485236913 of pull request #1550, not yet
   merged) repeats the loss; its results file is not on master, so this plan quotes no number
   from it. Nothing on master since #1534 changes the section's plan at either width.
3. **Where the time goes, from the code.** `PartialVarkaProjection` classifies the four entries:
   one `FusedOutput` and three `ResidualOutput`. `VarkaColumnarToRowExec` runs the kernel for
   `DAY`. Then it builds each output row in `mergeProjection`, an `UnsafeProjection` over a
   `JoinedRow` of the input row and the fused row, which evaluates `HOUR`, `MINUTE` and `SECOND`
   per row. That projection is not whole-stage code, so it pays the per-row read-back that
   `VARKA-12.md` 6.2 measured. Spark's plan does all four extracts in one whole-stage loop. The
   kernel saves the row path one extract a row and adds a batch pass plus the merge's
   indirection.
4. **The record already had this shape.** `VARKA-12.md` 6.3 timed a residual-heavy projection
   (one fused entry, four residual) through a row consumer at 0.7x, in milestone 2. The
   all-fused row-consumer case then also lost (0.8x). It now wins 3.9x (item 2), so the read-back
   got cheaper, but the partial shape did not. No other committed baseline section is `PARTIAL`.
5. **103b would close it another way.** Once `HOUR`, `MINUTE` and `SECOND` fuse, the section is
   `WHOLE`. 103b waits on rows 332b, 157 and 347 (`VARKA-103.md` 5, item 3). None of them is
   close to merging, so this row cannot wait for it.

The problem holds.

## 3. The design

### 3.1 A decline of a partial projection, chosen by a probe

The fix is a decline in `VarkaColumnarRule`'s post stage, where `ColumnarToRowExec` over a
`VarkaProjectExec` becomes a `VarkaColumnarToRowExec` (`VarkaColumnarRule.scala`, the
`case ColumnarToRowExec(varka: VarkaProjectExec)` arm). Only there is the consumer known to want
rows. `VarkaExpressionCompiler.compilePartial` cannot see the consumer: the pre stage asks it
through `isVarkaEligible` before the transitions are inserted, so a demotion there would also
decline the columnar consumer's partial projection, which wins (`VARKA-12.md` 6.3, 1.5x). When the
rule fires, the arm builds Spark's `ProjectExec` over a plain `ColumnarToRowExec` of the child
instead, and the node's fusion report records the reason. The same check guards the post
stage's `ProjectExec ... if isVarkaEligible` arm, which builds a `VarkaColumnarToRowExec` for a
projection the pre stage did not see, over the very `ProjectExec(ColumnarToRowExec(child))`
shape the decline emits; there a declined projection stays the `project` it was. So no second
route or second pass re-fuses it. The narrowing arm needs no check: what it absorbs fuses
nothing. The rule reads the node's
`classification()`, the compile that already serves its `EXPLAIN`. Two rules are candidates, and a
probe chooses between them before the code (step 1):

* **(R1) Shared input.** Decline when every column the fused entries read is also read by a
  residual entry. The merge pass then reads and converts those columns anyway, so the kernel
  saves no read. This is 598's reasoning for filters: a second pass in front of a row pass that
  reads every row regardless. The blend fires (all four read `dt`). `date_add(d, 3), i, i + 1`
  does not.
* **(R2) Residual-heavy.** Decline when residual entries outnumber fused ones. This is simpler,
  but it ignores what the entries read and cost.

The probe, `VarkaPartialProjectionProbe`, is over the day-time baseline's table on the laptop
under `-XX:UseAVX=2` at `MaxVectorSize` 32 and 16, both sessions, best times, and its output is
committed as `results/VARKA-613-probe.txt`. The rule is chosen from the 256-bit shapes. At 128
bits the checked arithmetic arms of shapes c and d carry row 612's two-lane loss (`abs(dt)` and
`dt * 3` at 0.5X to 0.9X in the committed 128-bit file), which is not the partial plan's, so
their 128-bit readings are recorded but do not choose the rule; shapes a and b have no check and
are read at both widths. It has four shapes:

The three arithmetic arms are `-dt`, `abs(dt)` and `dt * 3`, all over `dt` alone.

| shape | fused | residual | R1 | R2 |
|---|---|---|---|---|
| a. the blend | `DAY` | `HOUR`, `MINUTE`, `SECOND` of `dt` | declines | declines |
| b. other inputs | `DAY` of `dt` | `HOUR`, `MINUTE`, `SECOND` of `dt2` | keeps | declines |
| c. heavy, shared | the three arithmetic arms | `HOUR` of `dt` | declines | keeps |
| d. heavy, other | the three arithmetic arms | `make_dt_interval(i, i2, i3)` | keeps | keeps |

A shape counts as a loss or a win only when its ratio to the row path is past 1.3x either way
(risk 1); between, it counts for neither. A rule matches when it declines every shape that
loses and keeps every shape that wins. If both match, (R1) is taken: it declines only where the
merge pass reads the kernel's inputs anyway, the cause 2 item 3 names, while (R2) only counts
entries. If neither matches, the plan falls back to (R3): decline every partial projection
under a row consumer. All three rules sit in the post stage's row-consumer arms, so a columnar
consumer keeps its partial projection under any of them. That fallback is the owner's to accept
(question 10.1).
**Alternative: restructure so the fused part carries the work.** This means computing
`HOUR`, `MINUTE` and `SECOND` in the kernel, which is 103b's design (`VARKA-103.md` 2.3) and
blocked as in 2 item 5. A cheaper restructure, Spark's whole-stage projection over a columnar
kernel output, is the "assemble then read" form that `VARKA-12.md` 6.2 measured at 0.5x to 0.7x
and deleted. Neither is built here. When 103b lands, the blend becomes `WHOLE` and the rule
stops firing on it by itself.

### 3.2 What is deliberately unchanged

* Projections that fuse whole, and partial projections the chosen rule keeps.
* `VarkaProjectExec` under a columnar consumer, under every rule.
* Filters (rows 598 and 601).

### 3.3 Registered op counts

None: no kernel's bytes change, and declined projections have no kernel.

## 4. Files

| file | what |
|---|---|
| `VarkaPartialProjectionProbe.java`, `results/VARKA-613-probe.txt` | the diagnosis, step 1 |
| `VarkaPartialProjectionProbeBenchmark.java`, new | the probe under a name `benchmark.yml` runs, for question 3 of section 10 |
| `VarkaColumnarRule.scala` | the decline in the post stage, and its reason |
| `VarkaPartialDeclineSuite.scala`, new | the rule's plans under a row and a columnar consumer |
| `VarkaDayTimeIntervalBaselineBenchmark.java` | the blend's class, `PARTIAL` to `NONE` |
| `VarkaDayTimeIntervalBaselineQueriesSuite.scala` | the class and answers over the table |
| `VarkaDecimalBaselineQueriesSuite.scala` | its `PARTIAL` fusion-class case, if the rule moves it |

## 5. Tests, and what each is for

* `VarkaPartialDeclineSuite` (sql/core, new), at `useAVX` -1, 2 and 3: shapes a to d of the
  probe under a row consumer, each planned as Spark's projection or as `VarkaColumnarToRowExec`
  as the chosen rule says, with the reason in the fusion report; a declined shape handed to the
  post stage as `ProjectExec(ColumnarToRowExec(scan))`, and the post stage run twice, stays
  Spark's projection; the same shapes under a
  columnar consumer keep their `VarkaProjectExec`; an all-fused projection is unchanged. It
  catches a rule that fires on the all-fused case or reaches the columnar consumer.
* `VarkaDayTimeIntervalBaselineQueriesSuite`: the blend lists `NONE` at both refusal settings,
  and both sessions answer alike over the first 2000 rows.
* `VarkaDecimalBaselineQueriesSuite`'s fusion-class tests: `x9 < y9, -x38 < y38` reads two
  different column pairs, so (R1) keeps it `PARTIAL`. (R2) ties at one each and keeps it too.
  The test is unchanged under both. It catches a rule broader than chosen.
* The golden corpus and `VarkaFusionReport`'s lines move where a recorded projection was partial
  with shared inputs. They are regenerated, and the diff is read entry by entry.

## 6. The measurement

The probe, step 1, decides the rule (laptop, diagnostic only). The done-when's evidence is the
day-time baseline rerun on the EPYC 7763 runners at both widths after the change, dispatched by
the owner. The controls are `extract(DAY FROM dt)` alone and the `CASE WHEN` control, which the
rule does not touch.

### 6.1 Predictions, registered before the run

1. In the probe, shape a loses at both widths (as the runners show), and shape c wins at 256
   bits by at least 1.3x, since three fused arithmetic entries carry most of the row path's work.
2. Shape b is within 10% of the row path at 256 bits. The kernel reads `dt`, which the merge
   pass then does not read, but the pass still converts `dt2`.
3. Shape d wins at 256 bits by at least 1.3x.
4. So (R2) matches, with c as the shape that separates the rules: R1 declines c, R2 keeps it.
   If c loses, (R1) is chosen. Shape b is where R2 declines and R1 keeps: inside the 1.3x band
   it counts for neither rule, and if it loses past it, that is evidence for (R2).
5. After the change the blend reads 1.0X on the runners within 5% at both widths and densities:
   its plan is Spark's.

## 7. Risks

1. The probe runs on a laptop shared with other agents' JVMs. Arms are read against each other
   within a run, by best time, as `results/VARKA-598-probe.txt` was. A shape whose ratio is
   under 1.3x is not used to choose the rule.
2. A rule chosen on day-time shapes may misjudge other families' partial projections (decimal,
   floating). The census of partial plans in the golden corpus (5) lists every one it moves, for
   the review to read.
3. 103a2 or 103b may land first and fuse more of the blend. Then the section's class moves under
   this change's feet. The class check fails the run in either order, which is the alarm.

## 8. Sequencing

One pull request, about 350 lines.

1. Step 1: the probe and its committed output. Done when `results/VARKA-613-probe.txt` holds
   shapes a to d at both widths, and this plan records the rule chosen.
2. Step 2: the decline, its tests and the classes. Done when `build/sbt 'sql/testOnly
   *VarkaPartialDeclineSuite *VarkaDayTimeIntervalBaselineQueriesSuite
   *VarkaDecimalBaselineQueriesSuite'` passes.
3. Step 3: the regenerated golden corpus and fusion report. Done when
   `dev/varka_regen_generated.sh --all` leaves no diff.
4. Step 4: the owner's runner dispatch at both widths, and the results committed. Done when
   `dev/varka_quote_check.py` passes and the blend reads within 5% of 1.0X or above, by the
   minimums of two runs, at 256 and 128 bits.

Done when (the row's): the blend either declines whole (the row engine answers) or is
restructured so the fused part carries the work. The baseline section then shows it no slower
than the row path at 256 and 128 bits.

## 9. Outcome

Started 20 November 2026, while the owner was away; steps 1 and 2 are built, steps 3 and 4 are
owed (below).

### 9.1 Step 1, the probe

`VarkaPartialProjectionProbe` ran on the laptop before the change, three passes of each null
density: run 1 at 256 and at 128 bits, then run 2 at 256 bits. Its output is
`results/VARKA-613-probe.txt`. The laptop was shared at a one-minute load of 30 to 60 (about 40 at
the start of run 1, about 60 at the end of run 2, the file gives each), far busier than 598's
probe.

**The control decides which passes count.** `extract(DAY FROM dt)` alone is committed at 3.9X on
the runners, but it lost in the no-null pass of every run (0.8X, 0.9X, 0.8X), and won in every
nulls pass (2.6X, 1.4X, 2.1X). A pass whose control loses is not measuring the kernel, so only
the nulls passes are read. This drops c's 2.2X in run 1's no-null pass, which favours (R2), as
well as both readings that contradict it: a at 1.3X in run 1 and b at 1.6X in run 2, each in a
pass whose row arm read far slower than the same query at the other density (301 against 103 ms,
506 against 289).

Best times, ms, row path then varka on, the counted passes:

| shape | run 1, 256 bits | run 2, 256 bits | run 1, 128 bits |
|---|---|---|---|
| a. the blend | 103 / 153, loss | 395 / 426, band | 305 / 394, band |
| b. other inputs | 128 / 136, band | 289 / 351, band | 281 / 402, loss |
| c. heavy, shared | 118 / 81, win | 328 / 296, band | (row 612's loss) |
| d. heavy, other | 285 / 183, win | 464 / 515, band | (row 612's loss) |

The 128-bit no-null pass is not read either (its control read 0.9X); there a and b read 0.8X and
0.5X, losses for both.

**The rule is (R2), residual-heavy.** (R1) declines c, which wins, and keeps b, which loses at
128 bits, so it fails twice. (R2) declines a and b and keeps c and d, which fits every counted
reading and the runners' committed loss of the blend at both widths. The rule is
`VarkaPartialDecline.reason`: decline when the residual entries outnumber the fused ones, the
entries of every kernel together, with forwarded columns counted as neither. The review round
(9.2) weighs the entries by their operators instead of counting them.

Predictions of 6.1, scored on the counted passes:

1. Shape a loses at both widths: **half right**. It read 0.7X at 256 bits in run 1 and stayed in
   the band in run 2 and at 128 bits. Shape c wins at 256 bits by 1.3x: **right** in run 1
   (1.5X), in the band in run 2.
2. Shape b within 10% of the row path at 256 bits: **right** in run 1 (6%), **wrong** in run 2
   (21% slower, still inside the 1.3x band).
3. Shape d wins at 256 bits by 1.3x: **right** in run 1 (1.6X), in the band in run 2.
4. (R2) matches, c separates the rules: **right**.
5. The blend at 1.0X on the runners: owed (step 4).

*Correction, 29 November 2026.* This section, 3.1 and the probe's Javadoc say the probe timed a
projection under a row consumer. It did not: each arm runs through `VarkaSqlBenchmarkBase.noop`,
a `noop` write, which the rule treats as a columnar consumer (9.6). So these laptop readings
are of the kernel and its merge under that write, the plan #1619's decline never reached, and the
choice of (R2) rests on that consumer. Section 11 reads the same probe on the runners; the Javadoc
is fixed in part 613b (12.2).

### 9.2 Step 2, the decline

Built as 3.1 says, with the reason in `VarkaPartialDecline` rather than a fusion report
(decisions, item 1). `VarkaColumnarRule`'s post stage asks it in the
`ColumnarToRowExec(VarkaProjectExec)` arm, which then plans Spark's `ProjectExec` over the
child's rows (correction below), and in the `ProjectExec ... if isVarkaEligible` arm, which then leaves the projection as it is.
The blend's class in `VarkaDayTimeIntervalBaselineBenchmark` is `NONE` at both densities.
`VarkaDecimalBaselineQueriesSuite`'s `x9 < y9, -x38 < y38` ties one to one and stays `PARTIAL`, so
that suite is unchanged. Only `build/sbt sql/Test/compile` was run in this window; the suites of
step 2's done-when are owed.

One quick run of `VarkaPartialDeclineSuite` passed four of its five tests. The fifth compared
the declined plan with the plan of the shared Varka-off session, `disabledSpark`, and failed
there: that session reads the Arrow cache as rows (`Project` over `InputAdapter`, no
`ColumnarToRow`), while the declined plan reads it as batches. The test now asserts the declined
plan's operators instead and has not been run since. Prediction 5 rests on the benchmark's
varka off arm reading batches too, as its `VarkaArrowSessions` session sets the vectorized cache
reader; the owed plan-only dry run of the baseline is where to check it.

*Correction, the same day, before any further run.* That guess was wrong, and the failure was a
finding about the code, not the test. `ApplyColumnarRulesAndInsertTransitions` inserts no to-row
transition under a row parent when the child produces rows as well as batches
(`ensureOutputsRowBased`), and the Arrow-cached `InMemoryTableScanExec` does both. So Spark's
row-path plan is `Project` over the scan read as rows, in every session without Varka, the
benchmark's varka off arm included, and the declined `ProjectExec(ColumnarToRowExec(scan))` was a
third plan that nobody had measured. The decline now gives the projection its child's rows as the
transition rule would (`declinedChild`): a child that produces rows itself as it is, a Varka filter
as its to-row node (the second bug the reading found: `transformUp` does not revisit what an arm
returns, so a compacting `VarkaFilterExec` would have stayed under the declined projection), and
any other columnar child under a `ColumnarToRowExec`. The suite's comparison with `disabledSpark`
is back, and a filtered shape is added. Both ran in the review round (9.5).

*Review round, 22 November 2026 (`/code-review high`, three important findings).*

1. **Cost beside count.** The rule counted entries, so one expensive fused entry beside two cheap
   residual ones was declined, losing a kernel that carries most of the work. It now also weighs
   each entry by the operators of its expression (inner nodes, not aliases or leaves), and
   declines only when the residual entries outnumber the fused ones (every kernel) and also
   outweigh them. Weighing alone was tried first and moved `x9 < y9, -x38 < y38` (1 to 3) to a
   decline, which 3.1 and `VarkaDecimalBaselineQueriesSuite` say stays `PARTIAL`; requiring both
   declines no shape the count kept. Reason for this design over IR op counts or a cost model:
   the probe's shapes keep their verdicts (a and b decline at 3 entries of 3 operators to 1 of 1;
   c and d keep), it needs no new API on the classification, and it is the smaller change. It is
   still a proxy that no measurement calibrates beyond those shapes; the runner probe of step 4
   is where to widen it. A new test keeps `abs(-dt * 3)` beside two residual extracts (2
   entries of 2 operators to 1 of 3, which the count alone declines).
2. **Nested projections.** `declinedChild` left an inner `VarkaProjectExec` under a plain
   `ColumnarToRowExec`, so the inner kernel with its merge ran under a row consumer. The arm and
   `declinedChild` now share `projectionToRows`, which asks the rule of the inner projection too.
   A test hand-builds the blend over shape b's projection (the optimizer collapses two) and
   asserts no Varka node is left.
3. **The final shape was never run.** The owed suites ran; see 9.5.

### 9.3 Where the plan was wrong

1. 3.1's procedure has no rule for a failed control or for a shape that reads both ways in two
   passes. The control rule above is the one this probe needed; a later probe should state it
   before it runs.
2. Step 3's done-when, `dev/varka_regen_generated.sh --all` leaving no diff, does not cover the
   golden corpus, which has its own switch (`skills/working-in-this-repo.md`, the `--all`
   section): `VARKA_GOLDEN_REGEN=true build/sbt -batch "sql/testOnly *VarkaGoldenCorpusSuite"`.
3. 3.1's "the node's fusion report records the reason" cannot hold for a declined plan, which
   has no Varka node (decisions, item 1).
4. 3.1 plans "Spark's `ProjectExec` over a plain `ColumnarToRowExec` of the child", and 6.1 item 5
   expects "its plan is Spark's". The two disagree over an Arrow-cached scan, which Spark reads as
   rows; 9.2's correction takes item 5's side.

### 9.5 Suites run

On 22 November 2026 on the laptop, defaults, under the heavy lock, one JVM, after merging master
and with the review round's changes: `dev/varka_matrix.sh --defaults --suites` over 34 suites,
456 tests, 0 failed. They are `VarkaPartialDeclineSuite` (with the filtered shape, the
`disabledSpark` shape comparison, the heavy-fused counter-shape and the nested declined
projections), `VarkaDayTimeIntervalBaselineQueriesSuite`, `VarkaDecimalBaselineQueriesSuite`, every
other `*BaselineQueriesSuite`, `VarkaEndToEndSuite`, `VarkaSparkFuzzSuite`,
`VarkaFloatingLaneSuite`, `VarkaGoldenCorpusSuite` and the suites that name `VarkaProjectExec`,
`VarkaColumnarToRowExec` or `PARTIAL`. The first run failed four tests, two findings:

* `VarkaDecimalBaselineQueriesSuite` (three tests): the weighing-only rule declined the decimal
  `PARTIAL` shape; fixed by requiring the count too (item 1 above).
* `VarkaCodegenGiveUpSuite` G34: its projection (one fused date entry beside sixty `CASE WHEN`
  entries) is declined under a row consumer by this change, whichever of count or weight is used,
  so it has no Varka node there. The test now asserts that and runs its two measured windows
  through a `noop` write, where the node and its merge path remain; answers are checked beside.

### 9.4 Owed

* Step 2's suites: done, see 9.5.
* Step 3: the golden corpus regenerated with its own switch, then `dev/varka_regen_generated.sh
  --all`, and both diffs read entry by entry.
* Step 4: the owner's runner dispatch of the day-time baseline at both widths, and beside it
  `VarkaPartialProjectionProbe` on the EPYC 7763 at both widths, which confirms (R2) on a quiet
  machine or widens it. The blend declines under all three rules, so the row's done-when does not
  depend on that second run.

### 9.6 The day-time baseline at 256 bits after the decline (28 November 2026)

The decline merged as #1619 on 22 November 2026. The class's 256-bit runner file,
`VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`, is now run 46055735411
of vecbricks/varka, on an AMD EPYC 7763. It measured `refs/pull/1791/head`, `3a7891ad404`, which
is master `a5c8d1f0972` plus two plan-only commits (`VARKA-612.md` 9.5 has the run's details).

Prediction 5 of 6.1 at 256 bits, the blend at 1.0X within 5%: **wrong.** By best time the row
path and varka on read 93 and 134 ms without nulls (0.69x) and 99 and 134 ms with one row in ten
null (0.74x), or 46.7 against 66.8 and 49.3 against 66.9 ns a row. Step 4's done-when is not met.
This is one run, but a second one would not change the reading. The gap is far past 5%, and the
varka on arm's rate is the same as in the replaced file from before the change: 15.1 to 15.0 M
rows/s without nulls, 15.0 to 15.0 with them. The row path's rate moved by 3% and 6%.

**Why, from the code (**[I]**: the run does not print the plan it timed).** The run's class check
and its timed arm read two different plans. `requireBaseline` reads the section's plan from
`varka.sql(query).queryExecution().executedPlan()`. That plan's root consumes rows, so the decline
fires and the class is `NONE`, as listed. But each arm is timed through
`VarkaSqlBenchmarkBase.noop`, a write to the `noop` source. Under that write the rule keeps every
partial projection's `VarkaProjectExec` by design: it treats the write as a columnar consumer, and
`VarkaPartialDeclineSuite`'s test "a columnar consumer keeps every partial projection's kernel"
holds it to that. So the varka on arm still times the kernel for `DAY` with the merge of the three
residual extracts, as it did before #1619. This also bears on 3.1. Section 3.1 keeps the partial
projection under a columnar consumer because `VARKA-12.md` 6.3 measured it winning there (1.5x).
Under this write, the runner reads it at 0.69x and 0.74x.

Registered before the 128-bit file is read: the blend's varka on arm there reads within 10% of the
committed 128-bit file's 94.4 and 93.7 ns a row, so 0.5X to 0.6X. Its plan under the write is the
same, and row 612's refusal does not reach `extract`.

**Owed.** The 128-bit half comes from runs 46137362031 and 46137364599 of vecbricks/varka, which
time this class and `VarkaTimestampNtzFieldsBaselineBenchmark` at `-XX:MaxVectorSize=16`. Both
were dispatched on master `fb7d8261711` on 28 November 2026 and were still running when this was
written. The done-when then waits on question 10.3.

### 9.7 The day-time baseline at 128 bits (28 November 2026)

The class's 128-bit runner file is now run 46141665054 of vecbricks/varka, at master
`1ad2c5c5bd0`, on an AMD EPYC 7763 at `-XX:MaxVectorSize=16`. It is the redispatch of 46137362031,
which failed the CPU check; `VARKA-612.md` 9.6 has the details.

The 128-bit prediction of 9.6, the varka on arm within 10% of 94.4 and 93.7 ns a row and so 0.5X
to 0.6X: **right**. It reads 91.3 and 92.5 ns a row, 3.3% and 1.3% under the committed numbers. By
best time the blend reads 0.53x without nulls (97 / 183 ms) and 0.55x with one row in ten null
(102 / 185 ms). So prediction 5 of 6.1 is **wrong at 128 bits too**, for 9.6's reason. Step 4's
done-when is not met at either width, and the row waits on question 10.3.

## Decisions taken while the owner was away (20 November 2026)

1. **Where the reason lives.** A declined projection has no Varka node, so no fusion report can
   carry the reason as 3.1 says. The rule is one Java method, `VarkaPartialDecline.reason`,
   which returns the reason or nothing; both post-stage arms call it, the rule logs the reason at
   DEBUG with the projection (as it logs a filter it leaves to Spark), and
   `VarkaPartialDeclineSuite` reads the same method. Reason: it is the smallest place that both
   the rule and a test can read, and it adds no plan node or tag that Spark's `EXPLAIN` would not
   show anyway.
2. **A forced residual is never declined.** `forceResidualAt` (VARKA-296) makes an entry
   residual so that the Spark differential and the composition fuzzer run the merge path. A
   forced residual can tip a projection's count, so under the decline a forced shape could lose
   its Varka node, and the differential would count the force as not applied instead of checking
   the merge. So the rule returns nothing while the option is set. Reason: the option is a fault
   injector that no user configuration reaches, and the merge path still runs for every partial
   projection under a columnar consumer and every one the rule keeps.
3. **The rule is Java, the arms Scala.** The classification is a sealed `VarkaOutputSpec`
   matched exhaustively, which is the house style for the IR (AGENTS.md, "Java code"); the rule
   object stays Scala because it is a Catalyst rule.
4. **The probe's passes are read by their control, and the rule is (R2).** The laptop could not
   be made quiet in this window, and a third run under the same load would not have been
   cleaner. 9.1 gives the control rule and the reading. (R3) was not taken: it would decline c
   and d, which never lose past 1.3x at 256 bits in any reading. Question 10.1 is therefore moot.
5. **The declined projection reads its child's rows as Spark would give them** (9.2's
   correction), not through the `ColumnarToRowExec` 3.1 names. Reason: the done-when compares the
   declined plan with the row path, and over an Arrow-cached scan the row path reads rows; a
   to-row transition there would be a plan no session without Varka builds.

## 10. Questions for the owner

1. **The fallback rule (R3), if the probe matches neither (R1) nor (R2).** Recommended: accept
   it. It declines every partial projection under a row consumer and keeps the columnar one.
   That is the broadest rule, but it rests on two measurements a milestone apart (`VARKA-12.md`
   6.3 and this row's). I cannot decide it because it gives up partial fusion for every row
   consumer. That is the engine's main plan shape, and a scope call.
2. **Taking the decline while 103b is pending.** Recommended: yes. The rule is general and stays
   useful after 103b, and the blend is the only committed loss. The alternative is to leave the
   section losing until 103b, which the owner's "no fused shape slower than the row path" rules
   out.
3. **The blend under the baseline's `noop` write (9.6, 28 November 2026).** The decline fires
   under a row consumer, but the baselines time through a `noop` write, which the rule treats as
   a columnar consumer and keeps the kernel. So the section still reads 0.69x and 0.74x at 256
   bits. There are three ways forward:
   * (a) Time the baselines' arms through a row consumer, so that each section measures the plan
     its class check reads. `VarkaSqlBenchmarkBase.noop` is shared, so this changes the timed plan
     of every baseline that has a partial or row-consumer-sensitive section.
   * (b) Let the rule decline the residual-heavy blend under that write too. This reverses 3.1's
     choice, which rests on `VARKA-12.md` 6.3's 1.5x, a milestone-2 reading that this run
     contradicts for the blend.
   * (c) Accept the baseline as timing the columnar consumer, and score the done-when on a row
     consumer some other way.

   Recommended: (b), because the loss is in what users get under a columnar consumer, not only
   in what the baseline times. (b) has to be measured, though: the rule would decline a shape
   that `VARKA-12.md` 6.3 saw win, so `VarkaPartialProjectionProbe` should first be run under a
   `noop` write on the EPYC 7763. I cannot decide it. It is a change of the rule's scope, and of
   what the baselines measure, which both rows 598 and 612 read too.

   *Answered on 28 November 2026, by the owner's word of that day: (b).* The probe's reading on
   the EPYC 7763 comes first. Spark's benchmark runner runs only classes whose names end in
   `Benchmark`, so the probe is dispatched as `VarkaPartialProjectionProbeBenchmark` (`gh workflow
   run benchmark.yml -R vecbricks/varka -f pr=<n> -f class=VarkaPartialProjectionProbeBenchmark
   -f expected-cpu="AMD EPYC 7763"`, and again with `-f extra-java-options="-XX:MaxVectorSize=16"`);
   its runner files are `VarkaPartialProjectionProbeBenchmark-jdk25-results.txt` and
   `-128bit-results.txt`, where a laptop run of the probe writes
   `VarkaPartialProjectionProbe-jdk25-results.txt`. The probe now writes the `noop` write's plan
   into its results file: the plain query's plan, a row consumer's, is not the plan it times. Its
   own text and 9.1 said it measured a row consumer; it measured the `noop` write, a columnar one.

## 11. The probe on the runners (29 November 2026)

Step 1 of question 10.3's answer. `VarkaPartialProjectionProbeBenchmark` ran on an AMD EPYC 7763
at both widths, each on `refs/pull/1848/head` (`9b1dc8d7c1a`), #1848's head, whose code is
master's after its merge:

* run 46176146024 of vecbricks/varka, no `MaxVectorSize`, 256 bits:
  `m8/results/VarkaPartialProjectionProbeBenchmark-jdk25-runner-epyc7763-results.txt`;
* run 46176149113, `-XX:MaxVectorSize=16`, 128 bits:
  `m8/results/VarkaPartialProjectionProbeBenchmark-jdk25-runner-epyc7763-128bit-results.txt`.

Each has a provenance file of the same name ending `-provenance.txt`, which reads `cpu: AMD EPYC
7763 64-Core Processor` and the run's `extra-java-options`. A CI run writes the plain name
`VarkaPartialProjectionProbeBenchmark-jdk25-results.txt` that 10.3 gives; the committed copies
take the runner spelling of `skills/benchmarking.md`, "Start here", point 1. Each arm is timed
through the `noop` write, a columnar consumer, and each pass is one run on one machine.

### 11.1 The readings

Best times in ms, the row path then varka on, and their ratio, the row path's time over varka
on's (above 1 a win). A loss or a win counts only past 1.3x either way (3.1); "band" is neither.
The 256-bit columns are from
`m8/results/VarkaPartialProjectionProbeBenchmark-jdk25-runner-epyc7763-results.txt`, the
128-bit ones from
`m8/results/VarkaPartialProjectionProbeBenchmark-jdk25-runner-epyc7763-128bit-results.txt`.

| shape | 256 bits, no nulls | 256 bits, nulls | 128 bits, no nulls | 128 bits, nulls |
|---|---|---|---|---|
| control, `extract(DAY FROM dt)` alone | 86 / 35, 2.46x, win | 77 / 21, 3.67x, win | 88 / 89, 0.99x, band | 80 / 74, 1.08x, band |
| a. the blend | 102 / 138, 0.74x, loss | 99 / 145, 0.68x, loss | 107 / 191, 0.56x, loss | 100 / 195, 0.51x, loss |
| b. other inputs | 114 / 137, 0.83x, band | 116 / 146, 0.79x, band | 115 / 193, 0.60x, loss | 117 / 196, 0.60x, loss |
| c. heavy, shared | 91 / 65, 1.40x, win | 90 / 68, 1.32x, win | 91 / 175, 0.52x, loss | 92 / 220, 0.42x, loss |
| d. heavy, other | 152 / 111, 1.37x, win | 151 / 107, 1.41x, win | 154 / 230, 0.67x, loss | 153 / 267, 0.57x, loss |

Every pass counts by the control rule of 9.1: the control reads as the committed day-time
baseline reads it at each width, a win at 256 bits (3.6X and 4.6X in
`VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`) and a tie at 128
(1.0X and 1.1X in `VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`).

### 11.2 The plans under the write

The probe prints the `noop` write's plan before each shape. Its Varka node's lines, the same at
both widths and with the two densities' column names (`dt_n`, `i_n`) in the `_n` passes:

    OverwriteByExpression noop-table NoopWrite
    +- VarkaProject [extractansiintervaldays(dt#422) AS a#844]
    +- VarkaProject [extractansiintervaldays(dt#422) AS a#13876, extractansiintervalhours(dt#422) AS b#13877, extractansiintervalminutes(dt#422) AS c#13878, extractansiintervalseconds(dt#422) AS d#13879]
    +- VarkaProject [extractansiintervaldays(dt#422) AS a#23812, extractansiintervalhours(dt2#423) AS b#23813, extractansiintervalminutes(dt2#423) AS c#23814, extractansiintervalseconds(dt2#423) AS d#23815]
    +- VarkaProject [-dt#422 AS a#33748, abs(dt#422) AS b#33749, (dt#422 * 3) AS c#33750, extractansiintervalhours(dt#422) AS d#33751]
    +- VarkaProject [-dt#422 AS a#45524, abs(dt#422) AS b#45525, (dt#422 * 3) AS c#45526, make_dt_interval(i#424, i2#425, i3#426, 0.000000) AS d#45527]

(the 128-bit file's ids; each line is the write's child, over the shape's `Scan In-memory table
varka_day_time_interval`). So every shape keeps its `VarkaProjectExec` under the write, as the
rule of #1619 keeps it, and none is a `VarkaColumnarToRow`. The lines do not show the split:
`VarkaProjectExec` prints its whole project list, and the probe's `describe` adds the per-entry
lines only for a `VarkaColumnarToRowExec`. So the split is the one 3.1's table names, read from
the code, not from the file: one fused entry and three residual in a and b, three fused and one
residual in c and d at 256 bits. At 128 bits the checked arithmetic entries of c and d may be
residual by row 612's refusal, which the file cannot show either. Part 613b makes `describe`
print the entries of a `VarkaProjectExec` too.

### 11.3 The reading against question 10.3's premise

The premise of (b): a residual-heavy shape loses under the columnar write as well, at both
widths. It holds.

* **a, the blend, loses past 1.3x in all four passes** (0.74x, 0.68x, 0.56x, 0.51x). It is the
  shape (R2) declines, and these are the losses the day-time baseline records (9.6, 9.7).
* **b, also residual-heavy, never wins.** It sits in the band at 256 bits (0.83x, 0.79x) and
  loses at 128 (0.60x, 0.60x). (R2) declines it; no reading argues for keeping it.
* **c and d, one residual entry beside three fused, win at 256 bits** (1.40x and 1.32x, 1.37x and
  1.41x). (R2) keeps both. c's nulls pass is the narrowest, 1.32x against the 1.3x line.
* **c and d lose at 128 bits** (0.52x, 0.42x, 0.67x, 0.57x). 3.1 sets their 128-bit readings
  aside: their checked arithmetic carries row 612's two-lane loss, which is not the partial
  plan's. Their kernels stay under (R2) at either width; that loss is row 612's to settle.

So (R2) declines every shape that loses past 1.3x at 256 bits and keeps every shape that wins,
under the columnar write as under the row consumer of 9.1; at 128 bits it declines a and b,
both losses. The readings support applying the decline under every consumer, and section 12
plans it. They also narrow 10.3's worry that (b) reverses `VARKA-12.md` 6.3: the 1.5x that 3.1
cites is 6.3's "mixed projection", one fused entry, one forwarded and one residual, which ties
one to one and which (R2) keeps under every consumer.

Predictions were not registered for this run before it was read; none is scored here.

## 12. The decline under every consumer: the parts (29 November 2026)

### 12.1 The design

`VarkaPartialDecline.reason` stays as it is: the count and the weight of 9.2's review round,
the forced-residual exemption of decision 2. What changes is where it is asked.

* **The pre stage asks it.** `VarkaColumnarRule.preColumnarTransitions`'s projection arm builds a
  `VarkaProjectExec` only when the rule gives no reason; a declined projection stays Spark's
  `ProjectExec` over its columnar child, and the transition rule then gives it rows as for a
  session without Varka (the Arrow-cached scan reads as rows, 9.2's correction; a Varka filter
  under it gets a `ColumnarToRowExec`, which the post stage's filter arm makes a
  `VarkaFilterColumnarToRowExec`). Before transitions the consumer is unknown, so asking here is
  asking for every consumer, which is the owner's (b).
* **The post stage keeps both of its checks.** The `ProjectExec ... if isVarkaEligible` arm must
  still leave a declined projection alone (it now meets every declined one, over the scan or over
  a transition). `projectionToRows` and `declinedChild` stay for a `VarkaProjectExec` built
  outside the pre stage's arm; rule-built plans no longer reach their decline branch, and the
  suite keeps one hand-built test of it.
* **The reason's text** drops "under a row consumer": "fuses in part, and its residual entries
  outnumber and outweigh its fused ones, ..., so evaluating them per row would cost more than
  the kernel saves (VARKA-613)".

No kernel changes, so no op count, no emitted byte and no coverage row moves. What moves is the
plan of a residual-heavy partial projection under a columnar consumer: a `noop` write, or a DSv2
write whose connector declares `supportsColumnarWrite`. Among the committed baselines only the
day-time blend is such a shape (2, item 4; `VarkaDecimalBaselineQueriesSuite`'s `PARTIAL` case
ties one to one and stays), so of the committed results files only the day-time baseline's
blend sections should move (part 613m).

Alternative considered: decline in `VarkaExpressionCompiler.compilePartial`, so that
`isVarkaEligible` itself says no. Not taken: `compilePartial` also serves the nodes'
classification, `VarkaFusionReport` and the task-side `VarkaKernelEvaluator`, which must go on
classifying every entry; the count and the weight need the project list, which the rule has;
and the forced-residual exemption lives in the rule. The pre-stage arm is the one place that
builds the node.

### 12.2 Part 613b: the decline under every consumer

- **Title:** `[VARKA-613] Leave residual-heavy partial projections to Spark under every consumer`
- **Branch:** `varka-613b-every-consumer`, from master. **Builder:** Sonnet-class.

**Size:** about 200 counted lines (`dev/varka_msg_check.py size`): the rule and its comments 30,
`VarkaPartialDecline` 30, the probe 20, `VarkaPartialDeclineSuite` 50, G34 30, the docs line and
the two baseline comments 10, the plan and the row 30. **Waits on:** this plan's pull request,
merged (the sheet is read from `origin/master`).

**Before the first command.** Follow `sql/varka/plans/m8/BUILD_SHEETS.md` in full, with `sql/varka/AGENTS.md` as of
`origin/master` (`git show origin/master:sql/varka/AGENTS.md`). Start the worktree from the main
checkout with origin/master's copy of the script:
`git show origin/master:dev/varka_task_new.sh > <scratch>/task_new.sh && bash <scratch>/task_new.sh
613 --part 613b`. Run every sbt command in the foreground, one at a time, under the heavy lock.

**B0.** On the worktree's master, each line prints `1`, or stop and report:

    E=sql/core/src/main/scala/org/apache/spark/sql/execution
    T=sql/core/src/test/scala/org/apache/spark/sql/execution
    J=sql/core/src/test/java/org/apache/spark/sql/execution/benchmark
    grep -c 'case ColumnarToRowExec(varka: VarkaProjectExec) => projectionToRows(varka)' $E/VarkaColumnarRule.scala
    grep -c 'fuses in part under a row consumer' sql/core/src/main/java/org/apache/spark/sql/execution/VarkaPartialDecline.java
    grep -c 'a columnar consumer keeps every partial projection' $T/benchmark/VarkaPartialDeclineSuite.scala
    grep -c 'Under a columnar consumer, a noop write, the node' $T/VarkaCodegenGiveUpSuite.scala
    grep -c 'under a consumer that wants rows, a projection whose residual' docs/sql-varka.md
    grep -c 'The cost of a projection that fuses in part under a row consumer' $J/VarkaPartialProjectionProbe.java

**Steps.** Paths use B0's `E`, `T` and `J`; every file is on master (`git ls-files` lists it).

1. `$E/VarkaColumnarRule.scala`, `preColumnarTransitions`, the first arm. Replace its body
   (`if (child.supportsColumnar) { VarkaProjectExec(projectList, child) } else { ... }`) with:

        if (!child.supportsColumnar) {
          leftToSpark("projection", child)
          project
        } else {
          // A residual-heavy partial projection is left to Spark under every consumer
          // (`VarkaPartialDecline`); the consumer is not known yet, so this decides for all.
          val session = VarkaSessionEmit.of(SQLConf.get)
          if (partialDecline(compilePartial(projectList, child.output, session), projectList,
              session).isDefined) {
            project
          } else {
            VarkaProjectExec(projectList, child)
          }
        }

2. The same file, the class Scaladoc: in the bullet "after transitions, ...", replace "That is the
   plan a row consumer got before this two-stage split existed, unchanged, except that a
   projection whose residual entries outnumber its fused ones is left to Spark there
   ([[VarkaPartialDecline]]), since only there is the consumer known to want rows." with "That is
   the plan a row consumer got before this two-stage split existed, unchanged." Then add a
   paragraph after the bullets: "A projection that fuses in part and whose residual entries
   outnumber and outweigh its fused ones ([[VarkaPartialDecline]]) gets no Varka node under any
   consumer: the pre stage leaves it to Spark, where the transition rule gives it rows as it
   would without Varka, and the post stage leaves one it meets as it is." In
   `postColumnarTransitions`, replace the three comment lines above `case
   ColumnarToRowExec(varka: VarkaProjectExec) => projectionToRows(varka)` with: "// The pre stage
   asked `VarkaPartialDecline` before it built this node; `projectionToRows` asks again, for a
   node built elsewhere, and gives a declined one Spark's projection over its child's rows."
3. `sql/core/src/main/java/org/apache/spark/sql/execution/VarkaPartialDecline.java`:
   * The class Javadoc's first sentence: "Whether a projection that fuses in part is left whole
     to Spark (VARKA-613), and why: ..." (drop "when its consumer wants rows"; the rest as is).
   * The second paragraph, from "Under a row consumer such a projection" to "the weight does.":
     "Such a projection runs its kernel over each batch and evaluates its residual entries per
     row outside whole-stage code, then merges the two, while Spark's own plan evaluates every
     entry in one whole-stage loop over the batch. So the kernel wins only where the work it
     takes off the row path outweighs what it adds, and with more residual entries than fused
     ones it does not, under a columnar consumer as under a row one: on the EPYC 7763 runners,
     under a {@code noop} write, the day-time baseline's {@code extract} of four fields, of which
     only the day fuses, ran at 0.74x and 0.68x the row path at 256 bits and 0.56x and 0.51x at
     128, while three fused arithmetic entries beside one residual entry won at 256 bits, 1.40x
     and 1.32x over the same column and 1.37x and 1.41x beside other columns ({@code
     VARKA-613.md} 11). So whether the residual entries share the fused ones' columns does not
     decide it, the weight does." Keep the paragraph's last sentence ("Both must hold, ...").
   * The third paragraph's first sentence: "The rule is asked in {@link VarkaColumnarRule}'s
     pre stage, before the consumer is known, so it applies under every consumer, and again in
     its post stage for a projection that stage meets." It replaces the two sentences "The rule is asked only where the consumer
     is known to want rows, in {@link VarkaColumnarRule}'s post stage; a columnar consumer keeps
     every partial projection." (keep the `{@link}` form; keep the forced-decline sentence).
   * The method Javadoc: "Why {@code partial} is left to Spark, or empty when it keeps its
     kernel: ..." (drop "under a row consumer").
   * The reason: `"fuses in part, and its residual entries outnumber and outweigh its fused
     ones, " + residual + " entries of " + residualWeight + " operators to " + fused + " of " +
     fusedWeight + ", so evaluating them per row would cost more than the kernel saves
     (VARKA-613)"`, wrapped at 100 columns.
4. `$J/VarkaPartialProjectionProbe.java`:
   * Javadoc, first sentence: "The cost of a projection that fuses in part under a columnar
     consumer, a {@code noop} write (VARKA-613), over the day-time baseline's table at each null
     density, each query timed on both sessions." Replace the two sentences from "The plan is the
     {@code noop} write's" to "keeps fused." with: "The plan is the {@code noop} write's, the one
     the arms time; a declined shape has no Varka node there, and the others list their entries."
   * `describe`: after the `if (p instanceof VarkaColumnarToRowExec node) { ... }` block, add an
     `else if (p instanceof VarkaProjectExec node)` block with the same body
     (`VarkaFusionReport.lines(node.classification(), node.projectList(),
     node.child().output())`), and import `org.apache.spark.sql.execution.VarkaProjectExec`.
     The Javadoc's "with the Varka node's line per entry" then holds under the write.
5. `$T/benchmark/VarkaPartialDeclineSuite.scala`:
   * Class Scaladoc: "The decline of a projection that fuses in part (VARKA-613), ..." and the
     sentence from "Under a row consumer the shapes" to "keeps its `VarkaProjectExec`." becomes:
     "The shapes whose residual entries outnumber their fused ones, a and b, plan Spark's own
     projection, the plan of the session without Varka, under a row consumer and under a
     columnar one, a `noop` write; c and d keep their kernel, as a `VarkaColumnarToRowExec` under
     the first and a `VarkaProjectExec` under the second." Replace "reaches a columnar consumer,
     or keeps a shape it should decline" with "keeps a shape it should decline under either
     consumer".
   * Test "a declined projection over a declined projection leaves both to Spark": after
     `val outer = ...`, replace the lines from `val pre = ...` to the last assertion (keep the
     bare `()` after it) with:

            val pre = varkaSpark.withActive(VarkaColumnarRule.preColumnarTransitions(outer))
            assert(varkaNodes(pre).isEmpty, pre.treeString)
            // Varka nodes built by hand, as no stage now builds them, so the post stage's own
            // guard (`projectionToRows`, `declinedChild`) is still run.
            val handBuilt = varkaSpark.withActive(
              VarkaProjectExec(outer.projectList, VarkaProjectExec(inner.projectList, scan)))
            val post = varkaSpark.withActive(
              VarkaColumnarRule.postColumnarTransitions(ColumnarToRowExec(handBuilt)))
            assert(varkaNodes(post).isEmpty, post.treeString)
            assert(post.isInstanceOf[ProjectExec] && post.children.head.isInstanceOf[ProjectExec],
              post.treeString)

   * Test "the decline's reason weighs the entries, ...": keep `val planned = ...`, and replace
     the three lines `val pre = ...`, `val node = pre.collectFirst { ... }` and
     `.getOrElse(fail(...))` with a node built from the planner's projection, since the pre stage
     builds none for a declined shape:

            val project = planned.collectFirst { case p: ProjectExec => p }
              .getOrElse(fail(s"no projection planned:\n${planned.treeString}"))
            val node = varkaSpark.withActive(VarkaProjectExec(project.projectList, project.child))

     and the comment above it: "The classification the rule reads, on a node over the planner's
     projection."
   * Test "a columnar consumer keeps every partial projection's kernel": rename it "a columnar
     consumer declines the same shapes and keeps the others' kernel", tag it `PinsDefaults` (its
     verdicts are the defaults' classification, as the row-consumer test's are), and make its
     loop body:

            val plan = writeToNoop(varkaSpark, query)
            assert(!plan.exists(_.isInstanceOf[VarkaColumnarToRowExec]), plan.treeString)
            if (declines) {
              assert(varkaNodes(plan).isEmpty, plan.treeString)
              assert(shape(plan) === shape(writeToNoop(disabledSpark, query)), plan.treeString)
            } else {
              assert(plan.exists(_.isInstanceOf[VarkaProjectExec]), plan.treeString)
            }

     with the loop's pattern `(title, query, declines)`.
6. `$T/VarkaCodegenGiveUpSuite.scala`, test G34. Replace the comment that starts "Varka's answer:
   the sixty entries decline" and ends "used as vanilla's is." (six lines) with: "Varka's answer: the sixty entries decline and the date entry
   fuses, and the sixty residual entries outweigh the one fused entry, so the projection is left
   to Spark under every consumer (VARKA-613) and its plan is vanilla's. Its windows run outside a
   stage, as vanilla's first ones do, since in a stage Spark's projection compiles into the
   stage's class: under the splitter its methods stay small, and with the splitter off it is the
   same one method past 8000 bytes, used as vanilla's is." Then wrap the lines from `val split =
   logged(compilerLoggers, Level.INFO)(run(varkaSpark))` to the end of the `withSessionConf(
   varkaSpark, unsplit) { ... }` block in `withSessionConf(varkaSpark,
   SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key -> "false") { ... }`, re-indented. No assertion changes,
   and no other conf: the Varka windows do not take `limitAt8000` today and do not here.
7. Hand-kept prose (`plans/README.md` rules 4 and 8):
   * `docs/sql-varka.md`, the row **partial eligibility**: replace "with one exception: under a
     consumer that wants rows, a projection whose residual entries outnumber its fused ones is
     left whole to stock Spark, whose one whole-stage loop is then faster than the kernel and the
     per-row merge (VARKA-613)." with "with one exception: a projection whose residual entries
     outnumber and outweigh its fused ones is left whole to stock Spark under every consumer,
     since Spark's one whole-stage loop is then faster than the kernel and the per-row
     evaluation of the residual entries (VARKA-613)."
   * `$J/VarkaDayTimeIntervalBaselineBenchmark.java`, class Javadoc: "a projection that fuses in
     part under a row consumer with more residual entries than fused ones stays whole on the row
     path" becomes "a projection that fuses in part with more residual entries than fused ones
     stays whole on the row path under every consumer".
   * `$T/benchmark/VarkaDayTimeIntervalBaselineQueriesSuite.scala`, the comment above `checked`:
     "a projection under a row consumer whose residual entries outnumber its fused ones is left
     to Spark (VARKA-613)" becomes "a projection whose residual entries outnumber its fused ones
     is left to Spark under every consumer (VARKA-613)".
   * The other hand-kept lists (`ADDING_AN_EXPRESSION.md`'s "What a port touches",
     `ADDING_AN_OPTION.md` step 5, the suites that walk every IR node, `VarkaFamily`'s
     descriptions) stay: no expression, option, node or family changes. Rule 9 (`ownJvm`) does
     not apply: no kernel gains a lane width.
8. The record: in this file, a subsection "12.4 Outcome of 613b", added at the end of the file
   after 12.3, with what was built, the
   commands and their results, and anything that went otherwise than this sheet; in
   `sql/varka/plans/m8/PLAN.md`, row 613, a dated entry at the front of the `**Started**`
   parenthesis: "*<the build's date, as `29 November 2026`>*, built on
   `varka-613b-every-consumer`: the decline under every consumer (`VARKA-613.md` 12.4); ". Leave "merged as #n" to the lead.

**The commands, in order** (the exports of `BUILD_SHEETS.md` 2 first).

1. `flock "$VARKA_HEAVY_LOCK" build/sbt sql/Test/compile`: `[success]`.
2. `dev/varka_regen_generated.sh --all` (bare). No generated file moves: `git status --short`
   lists only the files of steps 1 to 8. A moved generated file is a stop.
3. `flock "$VARKA_HEAVY_LOCK" build/sbt 'sql/testOnly *VarkaPartialDeclineSuite
   *VarkaDayTimeIntervalBaselineQueriesSuite *VarkaDecimalBaselineQueriesSuite
   *VarkaCodegenGiveUpSuite'`: `All tests passed.`, and `VarkaPartialDeclineSuite` runs eight
   tests, as before the part (`grep -c '^  test(' $T/benchmark/VarkaPartialDeclineSuite.scala`
   prints `8` before and after).
4. The suites that write to `noop` or name the Varka projection nodes, as 9.5 ran them:
   `dev/varka_matrix.sh --module sql --defaults --suites
   VarkaColumnarWriteSuite,VarkaDifferentialSuite,VarkaCodegenCliffLogSuite,VarkaWarmupEndToEndSuite,VarkaProjectExecSuite,VarkaColumnarToRowExecSuite,VarkaEndToEndSuite,VarkaSparkFuzzSuite,VarkaFloatingLaneSuite,VarkaGoldenCorpusSuite,VarkaDecimalReadPathSuite`:
   no failing test. Then `VARKA_GOLDEN_REGEN=true flock "$VARKA_HEAVY_LOCK" build/sbt -batch
   "sql/testOnly *VarkaGoldenCorpusSuite"` leaves `git status --short` as step 2 left it: the
   corpus records row-consumer plans, which this part does not change.
5. The planted check, run once and reverted: in step 1's arm, change `.isDefined` to `.isEmpty`.
   Command 3's `VarkaPartialDeclineSuite` must fail the columnar-consumer test. Revert with `git
   checkout -- $E/VarkaColumnarRule.scala` after committing (`BUILD_SHEETS.md` 7), and rerun
   command 3.
6. The checks of `BUILD_SHEETS.md` 6 (Java and Scala both change), then
   `dev/varka_ops/pre-pr-slot.sh <worktree>` in the foreground: `pre-pr: passed on <sha>`.

**Stop rules,** beside `BUILD_SHEETS.md` 8: a test that names a columnar consumer and a Varka
node, other than the ones above, fails (report it; do not change it); G34's windows fail under
the conf of step 6 (report the logged methods); the new columnar-consumer test's `shape`
comparison with `disabledSpark`'s write fails (report both plans' `treeString`; do not loosen the
assertion); the golden corpus (tracked files under `sql/`) or a generated file moves.

**Done when** merged with a green Build and a green option matrix, and the suites of command 3
pass on master.

**Not here.** The baseline's rerun (613m). The rule's thresholds: count and weight stay as 9.2
set them. Row 612's two-lane refusal of c's and d's arithmetic.

### 12.3 Part 613m: the day-time baseline rerun, and the row's record

- **Title:** `[VARKA-613] Rerun the day-time baseline on the EPYC 7763 after the decline`
- **Branch:** `varka-613m-baseline`, from master after 613b merged. **Builder:** Sonnet-class.
  The lead dispatches; the builder commits, scores and writes.

**Size:** about 60 counted lines, the plan and the row; the results files do not count.
**Waits on:** 613b merged, and the owner's approval of the runs (benchmark dispatches are
approved when needed; CI otherwise stays the owner's).

**Predictions, registered here before any run.**

1. The blend reads 1.0X within 5% by best time at 256 and at 128 bits, at both densities, by the
   minimums of two runs at each width: under the `noop` write its plan is now Spark's, as the
   varka off arm's is (6.1 item 5, which was wrong for 9.6's reason).
2. No other section of the class moves past what an unchanged run of it moves (no other section
   is a residual-heavy partial projection, 12.1).

**Steps.**

1. The lead dispatches, during the day, on master's head after 613b merged, two runs at each
   width, with no `sections` (`skills/benchmarking.md`, "Start here", point 2):

        gh workflow run benchmark.yml -R vecbricks/varka --ref master \
          -f class=VarkaDayTimeIntervalBaselineBenchmark -f expected-cpu="AMD EPYC 7763"
        gh workflow run benchmark.yml -R vecbricks/varka --ref master \
          -f class=VarkaDayTimeIntervalBaselineBenchmark -f expected-cpu="AMD EPYC 7763" \
          -f extra-java-options="-XX:MaxVectorSize=16"

   each twice. A run that fails only the CPU check is rerun by `varka-bench-cpu-retry.yml`; after
   "gave up: attempt 6 of 6 is the cap", dispatch it again.
2. The lead downloads each artifact into its own new empty directory
   (`gh run download <run> -R vecbricks/varka -D <dir>`, then the tar inside untarred into a
   subdirectory) and checks its provenance: `cpu: AMD EPYC 7763 64-Core Processor`, the run's
   `extra-java-options`, and a commit on master after 613b's merge. A file that fails a check is
   not committed.
3. The builder commits, for each width, the first run's files over the committed runner files,
   as 9.6 and 9.7 did (`VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`
   and `-provenance.txt`; `-runner-epyc7763-128bit-` for 128 bits), and the second run's beside
   them as `-runner-epyc7763-2-` and `-runner-epyc7763-128bit-2-` files (`skills/benchmarking.md`,
   point 1: "one more stored run of that class on that CPU").
4. Before the commit, `dev/varka_bench_diff.py --git HEAD <each replaced results file> --requote`:
   it lists every document line that quotes a moved number of the replaced files; each one is
   either a dated record that quotes the number on purpose (this file's 9.6 and 9.7,
   `VARKA-612.md`) or is requoted.
5. The record: a subsection "12.5 Outcome of 613m" with the blend's best times and ratios at each
   width, density and run, both predictions scored, and row 613's done-when read; in `PLAN.md`
   a dated entry at the front of row 613's parenthesis, and its state `**Done**` if the
   done-when holds, else `**Started**` with what is left.
6. `python3 dev/varka_quote_check.py` and `python3 dev/varka_plan_lint.py --check --offline` pass.

**Stop rules:** the blend reads under 0.95X in either run at either width (report both runs'
lines; do not mark Done); a section other than the blend moves past 1.3x either way (report it).

**Done when** (the row's): the blend reads within 5% of 1.0X or above at 256 and 128 bits, both
densities, by the minimums of two runs, and the files and the record are merged.

**Not here.** A rerun of the probe; its per-entry lines (613b's `describe`) would show c's and
d's 128-bit split, which is row 612's question.

### 12.4 Outcome of 613b

*29 November 2026*, built on `varka-613b-every-consumer` from master `580cde992ba`.

**Built.** The sheet's steps 1 to 8, as written: the pre stage of `VarkaColumnarRule` asks
`VarkaPartialDecline` and leaves a residual-heavy partial projection to Spark under every
consumer; the post stage keeps both its checks; the reason's text and the class documents drop
"under a row consumer"; the probe's `describe` lists the entries of a `VarkaProjectExec` too;
`VarkaPartialDeclineSuite`'s columnar-consumer test now expects the declined shapes to plan
Spark's own projection, and its two other tests build the Varka node by hand; G34 runs the
Varka windows outside a stage; the docs row and the two baseline comments say "every consumer".

**Commands and results.**

1. `build/sbt sql/Test/compile`: `[success]`.
2. `dev/varka_regen_generated.sh --all`: no generated file moved; the width audit's probes ran.
3. The four suites of command 3: `All tests passed.`, 45 tests;
   `VarkaPartialDeclineSuite` has 8 tests before and after.
4. The eleven suites of the matrix run at the defaults: 336 ok, no failure. The golden corpus
   under `VARKA_GOLDEN_REGEN=true` left `git status --short` as it was.
5. The planted check (`.isDefined` to `.isEmpty` in the pre-stage arm): the columnar-consumer
   test and the nested-decline test failed, six of eight tests passed; the file was restored
   from a copy kept aside, since the work was not yet committed, and command 3 passed again.

**Otherwise than the sheet.** The class document of `partialDecline` said "under a row
consumer"; it now says "under every consumer".

**The review** (`/code-review high`, one round): seven nits. Fixed: the post stage's comments
(`projectionToRows`, the projection arm) and the nested-decline test's comment, which still named
a row consumer, and two wraps. Left, since the sheet decides them: the pre stage compiles a
projection up to three times at plan time (the arm's guard, the new arm, the node's lazy
classification); G34's Varka windows run with whole-stage codegen off; the class document's
reasoning cites the 256-bit wins of c and d, whose 128-bit readings (11.1) are row 612's;
the probe's `describe` has two like branches.

## 13. The close verification (9 December 2026)

Built on `varka-613-close` from master `5cfdc90c80f`. 613b merged as #1880; this part
re-verifies the decline on that master and states what the row's done-when now rests on. The
second runs and their record were built on `varka-613fin-work` from master `19d96422503`.

**The verification.** The commands of 12.2, in order, on master `5cfdc90c80f`:

1. `build/sbt sql/Test/compile`: `[success]`, 363 s.
2. `dev/varka_regen_generated.sh --all`: "skipping the JVM steps: nothing the regeneration
   reads changed since 5cfdc90c80f", then "no JVM regeneration owed"; no generated file moved,
   and `git status --short` stayed empty.
3. The four suites of 12.2's command 3: `All tests passed.`, 45 tests, 0 failed;
   `VarkaPartialDeclineSuite` runs its eight tests.
4. The eleven suites of 12.2's command 4 at the defaults: 342 ok, 0 failed, 0 canceled, 0
   aborted, in 395 s. Then `VARKA_GOLDEN_REGEN=true` over `VarkaGoldenCorpusSuite`: ten tests,
   all passed, and `git status --short` stayed empty.
5. The planted fault, `.isDefined` to `.isEmpty` in the pre stage's projection arm: 42 of the
   45 tests passed. The failures were the columnar-consumer test "a columnar consumer declines
   the same shapes and keeps the others' kernel", the nested-decline test "a declined
   projection over a declined projection leaves both to Spark", and the decimal suite's "a row
   operator decides a plan's fusion class before a Varka projection's entries". The file was
   restored from a copy kept aside, and command 3 passed again.
6. `BUILD_SHEETS.md` 6's checks, then `pre-pr-slot.sh` on the worktree.

**The blend's plan.** The evidence is `VarkaPartialDeclineSuite`'s columnar-consumer test,
which runs the probe's four shapes through a `noop` write over this baseline's table: the blend
is shape a, and for it the test asserts that no Varka node plans the write and that the plan's
operators equal the session without Varka's. The committed files cannot show this themselves:
their "fuses whole" header comes from each section's declared class, which the class check
reads from the row-consumer plan, and the blend was declared `NONE` there before 613b too
(9.6's correction). The decline's effect in the files is the timing move: the blend's varka on
arm fell from 134 to 93 ms at 256 bits, from the pre-613b file's 0.69X to the committed file's
1.0X, and the section now times the row path, as question 10.3's answer (b) asked (12.1 quotes
it).

**The committed readings, and prediction 5.** The day-time files were replaced after 613b by
row 710's runs: at 256 bits run 47886483784 on `9f66bad1024`, and at 128 bits run 47919956812
on `eddb3b17824`, both after #1880's merge `f0fb75678f2`. The blend reads 91 / 93 ms without
nulls and 91 / 93 ms with one row in ten null at 256 bits (0.98X at both densities), and 94 /
95 and 106 / 100 ms at 128 (0.99X and 1.06X). Prediction 5 of 6.1, "within 5%" with no "or
above" clause, is **missed as written**: the 128-bit nulls reading is 1.06X, 6% above 1.0X,
and the 0.98X and 0.99X readings are 2% and 1% under it. The acceptance 613m registers,
"within 5% of 1.0X or above", holds at all four. These are one run at each width: 613m's
done-when and `.agents/measurements.md` ask for the minimums of two runs before a ratio under
1.3X is written down, and these ratios are what one run read, not a claim. The second run at
each width is below, and the minima decide the row.

**The second run at each width.** 613m owes two runs at each width, and the close above read
one: row 710's runs 47886483784 at 256 bits and 47919956812 at 128, on `9f66bad1024` and
`eddb3b17824`. The second runs were dispatched on master `19d96422503` of vecbricks/varka with
`sections` blank and `expected-cpu="AMD EPYC 7763"`: run 48354130200 at 256 bits and run
48354144649 at `-XX:MaxVectorSize=16`. Each `cpu:` line reads `AMD EPYC 7763 64-Core Processor`,
each `inputs:` line the width its dispatch asked for, and each `run:` line names its dispatch.
They are committed as the class's `-2-` twins beside the first runs, which stay as the record
(`skills/benchmarking.md`, "a number or a tag before `-results.txt`"):
`VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-2-results.txt` with its
provenance, and `-runner-epyc7763-128bit-2-results.txt` with its own.

**By minimums.** The blend's section is `NONE`, so both arms time Spark's row path (the
paragraph above). Best times in ms, the row path then varka on; the ratio is the row path's
time over varka on's (11.1), and the minimum is each arm's over the two runs:

| width | density | first run | second run | minimum | ratio |
|---|---|---|---|---|---|
| 256 | no nulls | 91 / 93 | 92 / 93 | 91 / 93 | 0.98X |
| 256 | one row in ten null | 91 / 93 | 98 / 98 | 91 / 93 | 0.98X |
| 128 | no nulls | 94 / 95 | 94 / 95 | 94 / 95 | 0.99X |
| 128 | one row in ten null | 106 / 100 | 100 / 100 | 100 / 100 | 1.00X |

No other section's arm moved past 1.3x between the runs; the largest moves were `CAST(dt AS
INTERVAL HOUR)`'s varka arm at 128 bits, 130 to 107 ms (17.7%), and the `CASE WHEN` control's
row-path arm at 256 bits, 93 to 108 ms (16.1%). Scored on the minima the blend reads 0.98X,
0.98X, 0.99X and 1.00X. 613m's acceptance, "within 5% of 1.0X or above", holds at all four, so
row 613 is **Done**; prediction 5 of 6.1, missed as written on the first run alone (1.06X at
128 bits with nulls), also holds on the minima.

Sections 9.6, 9.7 and 11.1 quote the day-time files as they stood before row 710 replaced them
on 7 December 2026; their numbers are the ones those runs moved away from.
