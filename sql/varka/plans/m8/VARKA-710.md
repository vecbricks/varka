# VARKA-710: decline two day-time and NTZ forms at two 64-bit lanes, where the row path is faster

*Planned on 29 November 2026, for a builder that has only this file and the repository's
`AGENTS.md` files. Its code facts were checked on master `ad31bccb12d`. No JVM was started for this
plan; section 7 lists what only a JVM settles, with the command that settles it. Part 710a is
a Sonnet-class build; 710b is the lead's (a runner rerun, on the owner's word); 710c is built only
if 710b says so.*

## 1. Where this came from

Row 612 declines, at two 64-bit lanes (an x86 host whose `Long` vector species has two lanes,
`-XX:MaxVectorSize=16` on an EPYC 7763), the checked day-time forms its 128-bit baseline measured
slower than the row path (`VARKA-612.md` 3.1, 9.1). Its 128-bit half, `VARKA-612.md` 9.6, found
two more fused forms slower than the row path there, and row 340's part 5 (`VARKA-340.md` 10.5)
found the second independently. Row 710 takes over both declines, plus the section `dt / 1.5`
that 9.4 owes. The numbers, from the committed files (best time, row path over varka on):

| form | no nulls | one row in ten null | file |
|---|---|---|---|
| `dt / 24` | 0.70x (92 / 131 ms, 46.1 against 65.6 ns a row) | 0.73x (93 / 127 ms) | `sql/core/benchmarks/VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` (run 46141665054) |
| `make_timestamp_ntz(d, tm)` | 1.10x (191 / 174 ms) | 0.68x (172 / 254 ms, 85.9 against 126.8 ns a row) | `sql/core/benchmarks/VarkaTimestampNtzFieldsBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` (run 46137364599) |
| `dt * 1.5`, the control | 0.93x | 0.89x | the day-time file |
| `CAST(tm AS TIMESTAMP_NTZ)`, the control | 1.17x | 0.93x | the NTZ file |

At 256 bits the same forms win, `dt / 24` at 3.7X and `make_timestamp_ntz(d, tm)` at 11.0X and
11.3X (the two 256-bit runner files, runs 46055735411 and 46055743205), so the decline is for
two lanes only. The 20% margin is row 612's step 3; the 1.3x a loss needs to be stated from one run
is `.agents/measurements.md`'s.

## 2. The admission check, done

What has to be true: each form is slower at two lanes than the row path by more than 1.3x in one
of its sections (so one run states the loss), and no mechanism the compiler already has declines
it. Checked on master `ad31bccb12d`:

1. **`dt / 24` is not reached by `twoLaneMeasured`.** `VarkaIntervalCompiler.java:245` sends
   `DivideDTInterval` to `dayTimeDivide` (`:758`), not through `twoLaneMeasured` (`:666`), and
   `ownLongCheck` (`:637`) only matches an `IntArith` of the form's own operation, an `IntNeg`
   under `abs`'s blend or a product's `GuardedRange`. The quotient is `halfUpDivLong`
   (`VarkaNodeCompiler.java:1168`), which builds no `FAIL` or `NULL` node: `floorDivLong`, wrapping
   `IntArith`, a `BitOp` and, for a divisor that is not a power of two, a `ConstDivide` (`:1190`;
   a power of two is a shift, `:1189`). So no check is there to refuse, and the reason of
   `TWO_LANE_CHECK_REASON` (`VarkaKernelPlan.java:252`, "its overflow test is a long-lane mask")
   would be false for it.
2. **`make_timestamp_ntz(d, tm)` is reached by nothing either.**
   `VarkaTimeCompiler.makeTimestampNtz` (`:908`) builds `new IntArith(IntOp.ADD,
   Overflow.FAIL, midnight, ...)` directly, and
   `DeclineSink.declinesTwoLaneChecks` (`DeclineSink.java:163`) is read only by `twoLaneChecked`
   (`VarkaNodeCompiler.java:1490`, the `BIGINT` operations), `twoLaneMeasured`, and
   `VarkaDecimalCastCompiler` (`:211`, `:225`, `:242`). `VarkaKernelPlan.hostRefusal` (`:373`)
   refuses a condition root, a decimal boolean and a wide decimal output, and its javadoc says it
   refuses no check on the long lane.
3. **The data of the 128-bit sections reaches the fused kernel.** Both files' headers list the two
   sections as "fuses whole on the varka on arm, so it times a kernel there", and
   `requireKernel` runs each `WHOLE` section's every batch as a kernel, so the 0.70x and 0.68x are
   kernels against the row path and not a fallback.
4. **The literal date form is a different shape.** `makeTimestampNtz` takes `date instanceof
   Literal` to `new WidenLane(d.get())` (`:928`) and a column to `ntzMidnightDay(d.get())`, the
   range guard. The rewritten `CAST(tm AS TIMESTAMP_NTZ)` carries a literal date
   (`VarkaTimeCompiler.java:336-345`), has no guard, and reads 1.17x and 0.93x: under the 1.3x a
   claim needs, a direction only, so it stays fused.

What the check would have rejected: a row that asked to refuse "a checked add" through
`twoLaneMeasured` (it would also refuse `CAST(tm AS TIMESTAMP_NTZ)`, whose add is the same node,
and the mask reason would be wrong for `dt / 24`); and one that declined the decimal branch
`dt / 1.5` now, with no number for it.

**What is not known, and no document says.** Why `dt / 24` loses. The row says the quotient "has no
overflow check"; the 128-bit run does not say which node costs. The differing node between
`dt * 1.5` (0.93x and 0.89x; `d = 2`, a shift) and `dt / 24` (0.70x; `d = 24`, a `ConstDivide`) is
the divide by a constant that is not a power of two, which suggests it, but one divisor of each
kind is not a measurement. So the reasons of 3.1 and 3.2 name what was measured, never a cause,
and question 1 of section 10 asks whether to measure a power of two.

## 3. The design

### 3.1 `dt / k` for an integral literal declines at two lanes

`VarkaIntervalCompiler.dayTimeDivide` (`:758`) runs, in order: the divisor-type decline, the
non-literal declines, the NULL decline, the fraction (`num`, `den`), the zero decline (`:793`), the
"under one, or -1" decline (`:796`), then `return dayTimeByRatio(m.interval(), num, den, m, inputs,
literals, sink)` (`:801`). The new decline goes directly before that return, so every existing
decline, with its reason, still wins over it, and no literal or long slot has been taken (the
decline leaves nothing to truncate, unlike `twoLaneMeasured`):

```java
    // An integral divisor above 1 that divides a day is a day split by halfUpDivLong, which
    // ran slower than the row path at two 64-bit lanes: dt / 24 reads 0.70x (VARKA-710). A
    // decimal divisor takes the same ratio and stays fused until its own reading.
    if (!(l.value() instanceof Decimal) && sink.declinesTwoLaneChecks()) {
      long[] fraction = dayTimeFraction(num, den);
      if (fraction != null && fraction[1] > 1) {
        return sink.decline(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON, m);
      }
    }
```

`dayTimeFraction` is `null` for a divisor that does not divide a day (`dt / 7`): that form keeps
its own decline from `dayTimeByRatio` (row 30), at both widths. `fraction[1] > 1` leaves `dt / 1`
fused: it is the operand and builds no division. `dt / -1` has already declined above. `Decimal`
and `VarkaKernelPlan` are imported in the file (`:65`, `:45`).

The reason constant goes in `VarkaKernelPlan.java` directly after `TWO_LANE_CHECK_REASON` (`:252`):

```java
  /** The refusal of a day-time interval divided by an integral literal at two long lanes. */
  public static final String TWO_LANE_DAY_TIME_DIVIDE_REASON = "a day-time interval divided by "
      + "an integral literal, on an x86 host whose 64-bit species have two lanes or fewer: the "
      + "fused kernel measured slower than the row path there (VARKA-710)";
```

It states the measurement and no cause (2, last paragraph).

**Alternative: build the form and decline it after, as `twoLaneMeasured` does.** Its decline would
then appear only where the form would otherwise fuse, so an unsupported operand keeps its own
reason. It needs `mark`/`truncate` of the slots, and it is the same at two lanes, where both
forms go to the row path. The plain `if` is chosen, as the row says; the cost is that
`dt / 24` over an operand the compiler would itself decline reports this reason and not the
operand's, which no answer shows.

### 3.2 `make_timestamp_ntz(date column, time)` declines at two lanes

`VarkaTimeCompiler.makeTimestampNtz` (`:908`) opens with the decline of a literal day outside the
midnight range. Directly after it, before `compileNode` of the date, add:

```java
    // A date column's day is range-guarded and its midnight added to the time with a checked
    // add on the long lane, which ran slower than the row path at two 64-bit lanes (VARKA-710).
    // A date literal, the form a rewritten CAST(time AS TIMESTAMP_NTZ) carries, has no guard
    // and stays fused.
    if (!(date instanceof Literal) && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON, si);
    }
```

and `import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;` between the
imports of `VarkaFamily` (`:60`) and `VarkaTypes` (`:61`) of that file. The condition is
`!(date instanceof Literal)`, not "a column": any other date expression (`date_add(d, 1)`) has the
same guard under it. A `NULL` date literal is a `Literal` and stays as it is. The constant, after
the first:

```java
  /** The refusal of make_timestamp_ntz over a date column at two long lanes. */
  public static final String TWO_LANE_NTZ_MAKE_REASON = "make_timestamp_ntz over a date that "
      + "is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the "
      + "fused kernel measured slower than the row path there (VARKA-710)";
```

The no-null section's 1.10x is given up with the decline; it is under the margin a claim needs.

### 3.3 The two benchmark classes follow

The classes list which sections fuse, and fail the run when a plan differs from the list.

- `VarkaDayTimeIntervalBaselineBenchmark.sections(boolean declinesLongConditions)` already takes the
  session's refusal. Its `dt / 24` section, `Fusion.WHOLE` today (`:198`), becomes the same
  `checked` class as `dt * 3` (`declinesLongConditions ? Fusion.NONE : Fusion.WHOLE`; the local is
  named for checks, the comment above it says why `dt / 24` joins it). A new section directly after
  it: `dt / 1.5`, `"SELECT " + dt + " / 1.5 AS a" + from`, `Fusion.WHOLE` at both widths. That is
  the section `VARKA-612.md` 9.4 owes.
- `VarkaTimestampNtzFieldsBaselineBenchmark.sections()` has no refusal parameter and lists
  `make_timestamp_ntz(d, tm)` as `fuses = true` at every width (`:215-216`), so after 3.2 its
  fuse check would fail the 128-bit run. It becomes `sections(boolean declinesTwoLaneChecks)`, the
  `make_timestamp_ntz(d, tm)` section's `fuses` flag is `!declinesTwoLaneChecks`, and the
  benchmark reads the flag as the day-time class does
  (`VarkaSessionEmit.of(varka.sessionState().conf()).declineTwoLaneConditions()`, `:244` of that
  file). **Row 710 does not name this class's change; the done-when's rerun needs it.**

### 3.4 What is deliberately unchanged

- `dt / 1.5` and every decimal divisor: fused at both widths, until 710b's reading (10, question 2;
  710c).
- `dt * 1.5` and `dt * 3`: `twoLaneMeasured` as row 612 left them.
- `CAST(tm AS TIMESTAMP_NTZ)` and `make_timestamp_ntz(<date literal>, tm)`: fused at both widths.
- `dt / 1` and `dt / 7`: as they are (3.1).
- Every host with four or more 64-bit lanes, and aarch64: `declinesTwoLaneChecks` is false there.
- No kernel's bytes: the declined forms have no kernel at two lanes, and every committed oracle
  (`coverage.json`, `emitted_bytes.json`, the golden corpus) compiles under
  `VarkaAdmission.NO_HOST_REFUSAL` (`VarkaAdmission.java`, its javadoc), so they do not move.
- `VarkaKernelPlan.hostRefusal` and its `Kind`: no tree check is added (row 612's 3.1 chose
  per-arm declines for what it measured, as `twoLaneMeasured` does).

### 3.5 Registered op counts

None: no kernel is emitted or changed at two lanes, and none at four lanes and wider.

## 4. Files

| file | what |
|---|---|
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaKernelPlan.java` | two reason constants after `TWO_LANE_CHECK_REASON`; the javadoc of `hostRefusal` (`:368`) |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaIntervalCompiler.java` | the decline of 3.1; the javadoc of `dayTimeDivide` and the comment at `:225` |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaTimeCompiler.java` | the decline of 3.2, one import |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/DeclineSink.java`, `VarkaExpressionCompiler.java`, `varka/VarkaAdmission.java` | prose that lists what the setting declines (rule 4 and 8) |
| `sql/catalyst/src/main/scala/org/apache/spark/sql/internal/SQLConf.scala` | the same list in the doc of `VARKA_DECLINE_TWO_LANE_CONDITIONS` (`:3609`) |
| `sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/VarkaExpressionCompilerSuite.scala` | a new test after `:3702` |
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaDayTimeIntervalBaselineBenchmark.java` | the section `dt / 1.5`, `dt / 24`'s class, the class javadoc |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/VarkaDayTimeIntervalBaselineQueriesSuite.scala` | `resultTypes`, the class lists |
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaTimestampNtzFieldsBaselineBenchmark.java` | `sections(boolean)` |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/VarkaTimestampNtzFieldsBaselineQueriesSuite.scala` | its three callers of `sections()` |
| `sql/core/src/test/java/org/apache/spark/sql/execution/VarkaTwoLaneDefault128Suite.java` | a date column in the checks table, one new test |
| `sql/varka/plans/m8/results/VARKA-612-refused.txt`, `sql/varka/width_audit.json`, `docs/sql-varka.md`, the census files | regenerated, never edited |
| `sql/varka/plans/m8/PLAN.md`, this file | the row's state and section 9 |

Trees (rule 5, `git ls-files`): all of `VarkaKernelPlan`, the three compilers, `DeclineSink` and
`VarkaAdmission` are catalyst main; `VarkaExpressionCompilerSuite` is catalyst test;
the two benchmark classes, their two queries suites and `VarkaTwoLaneDefault128Suite` are sql
(core) test. The suites that gain no second lane width (rule 9): `VarkaTwoLaneDefault128Suite`
already runs with `ownJvm = true`, and the catalyst suite compiles but does not run kernels.

## 5. Tests, and what each is for

- `VarkaExpressionCompilerSuite`, new test (8, step 5), in the form of "a checked bigint operation
  declines on a two-lane host, its wrapping forms fuse there": `dt / 24`, `dt / -24`,
  `dt / 86400000000` and `dt / 2` have exactly the new reason at the two-lane admission and none at
  `NO_HOST_REFUSAL`; `dt / 1`, `dt / 1.5` and `dt * 1.5` have none at either; `dt / 7` and `dt /
  -1` have their old reasons at both (the order of 3.1); `make_timestamp_ntz(d, t6)` has the NTZ
  reason at two lanes and none at the other; with a date literal it has none at either, and with a
  literal day outside the midnight range its own old reason at both. It catches a decline that
  reaches the controls, one that shadows an older reason, and one that leaks to the wide
  admission.
- `VarkaTwoLaneDefault128Suite`, new test (8, step 10): through the session at the 128-bit
  defaults, a projection holding `dt / 24`, `make_timestamp_ntz(d, t)` and five entries that fuse
  (`dt / 1.5`, `dt * 1.5`, two blends, and `t + dts`) has exactly entries 0 and 1 declined, each
  with its reason, answers as Varka off does, names both reasons in `EXPLAIN` and serves batches;
  and a second query holding `CAST(t AS TIMESTAMP_NTZ)` beside an entry that fuses names neither
  reason. It is the one test that shows `CAST` still fuses at two lanes through the rewrite
  (`ComputeCurrentTime`), which a catalyst suite has no way to apply.
- `VarkaDayTimeIntervalBaselineQueriesSuite` (step 7) and
  `VarkaTimestampNtzFieldsBaselineQueriesSuite` (step 9): each class's lists at both refusal
  settings, so the next change to how a section fuses fails a pull request and not the runner.
  The first also runs the new section on both sessions and compares answers.
- Fixtures that move: none. Both vector widths: the catalyst test and the benchmark suites are
  independent of the lane count (the refusal is a setting); the session test runs at the
  128-bit defaults by its own flags.

## 6. The measurement

710a measures nothing: its forms have no kernel at two lanes, and the 256-bit forms are unchanged.
710b is the measurement, on an EPYC 7763 at `-XX:MaxVectorSize=16`: both baseline classes, the
whole class, dispatched by the lead on the owner's word after 710a merges.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master \
      -f class=VarkaDayTimeIntervalBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16
    gh workflow run benchmark.yml -R vecbricks/varka --ref master \
      -f class=VarkaTimestampNtzFieldsBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16

(`-Dvarka.baseline.fuseCheck=false` is not needed: 3.3 makes each class's list exact at both
widths.) The control rows are the day-time class's `dt * 1.5`, the blend `CASE WHEN` and
`extract(DAY FROM dt)`, and the NTZ class's other twelve sections: none changes class.

### 6.1 Predictions, registered before the run

1. `dt / 24` and `make_timestamp_ntz(d, tm)` read 1.0X, within 0.9X to 1.1X, at both densities:
   both arms then run the row path, so the ratio is the noise (row 612's 9.6 saw 0.99x for the
   declined filter control).
2. `dt / 1.5` reads under 0.8X at both densities, so 710c is built. The reason: its ratio `2 / 3`
   makes `halfUpDivLong` divide by 3, a `ConstDivide`, as `dt / 24` does (2); `dt * 1.5`, whose
   division by 2 is a shift, reads 0.89x to 0.93x. This is a guess from one pair of forms.
3. Every other section of both files moves by under 15% against the committed 128-bit files, and
   `CAST(tm AS TIMESTAMP_NTZ)` stays 1.17x and 0.93x within the noise of a pair (14% has been seen
   from noise alone, `skills/benchmarking.md`).
4. The added test time of 710a is under 20 s: one catalyst test over a dozen compiles, one session
   test of two queries over cached 20,000-row views, and two sections of benchmark list checks. At
   VARKA-243's observed ratio of 2 for a new suite's own sessions the session test is the bulk,
   about 10 s (the calibration table, `dev/varka_calibration.py`); its suite already starts the
   sessions.

## 7. Risks

1. **The decline reaches the literal form.** If `CAST(tm AS TIMESTAMP_NTZ)` stopped fusing at two
   lanes, 3.2's test `date instanceof Literal` is wrong for the rewritten cast (the rewrite could
   leave a `Cast` or a foldable non-literal). The session test of 5 shows it; no other test does.
2. **A section's class differs from 3.3's.** `requireSection` plans the query under the session; the
   first run of the two queries suites is the proof.
3. **The width audit moves more than two rows.** `width_audit.json`'s 128 section is that host's
   census; the two rows move from `per-lane: ...` to `declined: <reason>`. If another row moves,
   the decline reached a form 3.4 says it does not.
4. **`dt / 2` is declined unmeasured.** A power of two is a shift, which may not lose; 3.1 declines
   it with the rest on the row's word, and question 1 asks.
5. **The census file's count.** `VARKA-612-refused.txt` counts "31 of 555 value rows refused", and
   a row of `make_timestamp_ntz` or `dt /` it did not list would also move; the expected change is
   exactly two added rows, `dt / 24` and `make_timestamp_ntz(d, t)`, from 31 to 33.
6. **Midnight.** A query holding `CAST(... AS TIMESTAMP_NTZ)` compared across two sessions can
   differ over a midnight; 5's second query compares no answer for that reason.

What only a JVM settles: risks 1 to 3 and 5, by the commands of 8 (3 to 6); prediction 2 only by the
runner.

## 8. Sequencing

Three parts, in this order, each its own pull request: 710a (the build, a code pull request, so
the owner merges it), 710b (the lead's rerun, a results-only pull request), 710c (only if 6.1's
prediction 2 holds, on the lead's word after 710b). 710b waits on 710a being merged; 710c on 710b.

### 8.1 Part 710a, the build sheet

- **Title:** `[VARKA-710] Decline dt / k and make_timestamp_ntz over a date at two 64-bit lanes`
  (79 characters).
- **Branch:** `varka-710a-two-lane-declines`, from `origin/master`. **Builder:** Sonnet-class.
- **Size:** about 230 counted lines (`dev/varka_msg_check.py size`): step 1 about 14, step 2 about 12,
  step 3 about 9, step 4 about 22, step 5 about 38, step 6 about 20, step 7 about 14, step 8 about
  20, step 9 about 8, step 10 about 55, step 11 about 3, the plan's row and section 9 about 15.
  Stop at 340.

Every sbt line runs from the worktree's root as

    export SPARK_LOCAL_IP=127.0.0.1 JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
    dev/varka_bg.sh start <name> -- flock "$VARKA_HEAVY_LOCK" build/sbt '<task>'
    dev/varka_bg.sh wait <name> 100      # again, in a new call, until "<name>: exited N"

with `VARKA_HEAVY_LOCK` the slot the lead gave you (`/home/max/varka-ops/locks/heavy.lock` if
none), and is done when the log (`target/bg/<name>.log`) prints `[success]`. Call
`dev/varka_regen_generated.sh` bare, never under `flock`: it takes the lock itself, and it must run
on the laptop whose CPU `width_audit.json` names (`AMD Ryzen AI 9 HX PRO 370 w/ Radeon 890M`); on
any other CPU it skips that file and says so, which is a stop here.

**Step 0.** `git worktree add --no-track -b varka-710a-two-lane-declines
../varka-710a-two-lane-declines origin/master`, and `dev/varka_precommit.sh --install-hook` in it.
`dev/varka_task_new.sh 710 --part 710a` makes the same (this file has no `--part` table yet, so the
script may refuse: then use the first line).

**B0, the premises, before any edit.** Each prints what it says, or stop and report:

1. `grep -c 'return dayTimeByRatio(m.interval(), num, den, m, inputs, literals, sink);'
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaIntervalCompiler.java`
   prints `1`.
2. `grep -c 'private static Optional<VarkaVectorIR> makeTimestampNtz('
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaTimeCompiler.java`
   prints `1`, and `grep -c 'import .*varka.VarkaKernelPlan;'` of the same file prints `0`.
3. `grep -c 'public static final String TWO_LANE_CHECK_REASON'
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaKernelPlan.java`
   prints `1`.
4. `git grep -c 'TWO_LANE_DAY_TIME_DIVIDE_REASON\|TWO_LANE_NTZ_MAKE_REASON'` prints nothing.
5. `grep -n 'out.add(new Section("dt / 24" + density' -A1
   sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaDayTimeIntervalBaselineBenchmark.java`
   prints the section with `Fusion.WHOLE` on the second line.
6. `grep -c 'static List<Section> sections()'
   sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaTimestampNtzFieldsBaselineBenchmark.java`
   prints `1`.
7. `grep -c 'dt \* 1.5, one row in ten null: fuses whole'
   sql/core/benchmarks/VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`
   prints `1`: the committed 128-bit files stay as they are in this part.

**Steps.**

1. `VarkaKernelPlan.java`: directly after the `TWO_LANE_CHECK_REASON` constant (it ends with
   `"Java fallback";`), add the two constants of 3.1 and 3.2, each with its one-line javadoc, in
   that order. In the javadoc of `hostRefusal` (the paragraph "A check on the long lane is not
   refused here"), after "the day-time interval arithmetic ({@code
   VarkaIntervalCompiler.twoLaneMeasured}, VARKA-612)", add ", the day-time division by an integral
   literal and `make_timestamp_ntz` over a date that is not a literal (VARKA-710)", keeping the
   lines under 100 columns.
2. `VarkaIntervalCompiler.java`, `dayTimeDivide`: the block of 3.1, directly before
   `return dayTimeByRatio(m.interval(), num, den, m, inputs, literals, sink);`. In its javadoc,
   after "and any other divisor declines naming row 30, whose constant division claims it.", add
   "On a host whose 64-bit species have two lanes or fewer ({@link
   DeclineSink#declinesTwoLaneChecks}) an integral divisor above 1 declines with
   {@link VarkaKernelPlan#TWO_LANE_DAY_TIME_DIVIDE_REASON}; a decimal one fuses (VARKA-710)." In
   the comment at `:225-226`, "The add, subtract, abs and product below are the forms measured
   slower than the row path on the two-lane host (VARKA-612), so there a checked one declines
   (twoLaneMeasured)." gains: " The quotient by an integral literal declines in `dayTimeDivide`
   itself (VARKA-710)."
3. `VarkaTimeCompiler.java`: the import and the block of 3.2.
4. Prose that lists what the setting declines (rules 4 and 8): `DeclineSink.declinesTwoLaneChecks`'s
   javadoc (it names "the checked day-time interval arithmetic measured slower there (VARKA-612)"),
   `VarkaExpressionCompiler`'s javadoc of `compilePartial` and the comment at its `admission`
   field (both name the same), and `VarkaAdmission`'s class javadoc and `@param
   declineTwoLaneConditions`: each gains "and the forms of VARKA-710 (a day-time interval divided
   by an integral literal, `make_timestamp_ntz` over a date that is not a literal)", reworded to
   fit the paragraph and under 100 columns. `SQLConf.scala`, the doc of
   `VARKA_DECLINE_TWO_LANE_CONDITIONS`, whose last sentences read "On the same hosts a projection's
   checked BIGINT +, -, *, negation or abs ... the LEGACY forms stay fused.": insert before "A test
   that checks two-lane kernels' answers sets it false." the sentence " The measured day-time
   interval forms decline there too: the checked sum, difference, abs and product, and the
   quotient by an integral literal, and make_timestamp_ntz over a date column." The conf's text is
   not rendered anywhere (`.internal()`), so no generated file moves for it.
5. `VarkaExpressionCompilerSuite.scala`: directly after the test "a checked bigint operation
   declines on a two-lane host, its wrapping forms fuse there" (it ends with the assert of
   `MultiplyDTInterval(SubtractTimestamps(ntz, ntz), Literal(1))`), add

        test("a day-time quotient by an integral literal and make_timestamp_ntz over a date " +
            "decline on a two-lane host") {
          val twoLane = new VarkaAdmission(java.util.Set.of(), true)
          def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
            VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
              admission).asScala.values.map(_.reason).toSeq
          def dec(v: String): Literal = Literal(BigDecimal(v))
          val divides = Seq(DivideDTInterval(dt, Literal(24)),
            DivideDTInterval(dt, Literal(-24.toShort)),
            DivideDTInterval(dt, Literal(86400000000L)), DivideDTInterval(dt, Literal(2)))
          for (e <- divides) {
            assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON), e)
            assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
          }
          // A decimal divisor, a divisor of one and the products fuse; a divisor that does not
          // divide a day, or -1, keeps its own reason at both widths.
          val fused = Seq(DivideDTInterval(dt, Literal(1)), DivideDTInterval(dt, dec("1.5")),
            MultiplyDTInterval(dt, dec("1.5")), MultiplyDTInterval(dt, Literal(1)))
          for (e <- fused) {
            assert(reasons(e, twoLane).isEmpty, e)
          }
          for (e <- Seq(DivideDTInterval(dt, Literal(7)), DivideDTInterval(dt, Literal(-1)))) {
            val old = reasons(e, VarkaAdmission.NO_HOST_REFUSAL)
            assert(old.size === 1 && reasons(e, twoLane) === old, e)
          }
          val column = MakeTimestampNTZ(d, t6)
          assert(reasons(column, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON))
          assert(reasons(column, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
          // The form a rewritten CAST(time AS TIMESTAMP_NTZ) takes: a date literal fuses at both
          // widths. A literal day whose midnight is not a long keeps its own reason at both.
          val literal = MakeTimestampNTZ(Literal.create(18000, DateType), t6)
          assert(reasons(literal, twoLane).isEmpty)
          assert(reasons(literal, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
          val outOfRange = MakeTimestampNTZ(Literal.create(Int.MaxValue, DateType), t6)
          val old = reasons(outOfRange, VarkaAdmission.NO_HOST_REFUSAL)
          assert(old.size === 1 && reasons(outOfRange, twoLane) === old)
          assert(old.head != VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON)
        }

   (`dt`, `d`, `t6` and `withLong` are the suite's own, `:3350`, `:61`, `:3349`, `:3355`.
   `DateType` and `MakeTimestampNTZ` are imported already. Break any line past 100 columns.)
6. `VarkaDayTimeIntervalBaselineBenchmark.java`: in `sections(boolean)`, `dt / 24`'s last argument
   `Fusion.WHOLE` becomes `checked`, and directly after that section add

        out.add(new Section("dt / 1.5" + density,
            "SELECT " + dt + " / 1.5 AS a" + from, Map.of(), Fusion.WHOLE));

   In the comment above `Fusion checked`, after "(VARKA-612).", add " The quotient by an integral
   literal joins them (VARKA-710): its decline is not a check's, but the 128-bit run put it
   with them." In the class javadoc: the list "the product by an integral literal, ...  the
   quotient {@code dt / 24}, whose divisor divides a day" gains ", the quotient by a decimal
   {@code dt / 1.5}"; the sentence listing the fused sections (`dt + dt2 - dt`, `abs(dt)`, `dt * 3`,
   `dt * 1.5`, `dt / 24` and `extract(DAY FROM dt)`) gains `dt / 1.5`; and the paragraph that
   ends "so {@code dt + dt2 - dt}, {@code abs(dt)} and {@code dt * 3} are {@code NONE} there too"
   becomes "... {@code dt * 3} and {@code dt / 24} are {@code NONE} there too (VARKA-710)".
7. `VarkaDayTimeIntervalBaselineQueriesSuite.scala`: `resultTypes` gains a sixth `Seq(dayTime)`
   in its first line (`Seq(dayTime), Seq(dayTime), Seq(dayTime), Seq(dayTime), Seq(dayTime),`
   becomes six of them, the new one being `dt / 1.5`'s; line breaks as the file's). In the test
   "every section of the day-time interval baseline runs, and both sessions answer alike",
   `val checked = Seq("dt + dt2 - dt", "abs(dt)", "dt * 3")` stays, and the next line, `val
   projections = ...`, becomes

        val declined = checked :+ "dt / 24"
        val projections = checked ++ Seq("dt * 1.5", "dt / 24", "dt / 1.5", "extract(DAY FROM dt)")

   and `refusedDensity`'s `checked.exists(c => ...)` becomes `declined.exists(c => ...)`. The
   comment above lists the checked three: add "and the quotient by an integral literal
   (VARKA-710)", and the sentence "the range guard of dt * 1.5 is under its half-up divide, a form
   the refusal leaves fused until it is measured" becomes "... of dt * 1.5 and dt / 1.5 is under
   its half-up divide ...". (`refused`, a few lines down, is a different name; do not reuse it.)
8. `VarkaTimestampNtzFieldsBaselineBenchmark.java`: `static List<Section> sections()` becomes
   `sections(boolean declinesTwoLaneChecks)`, its javadoc gains "a class that lists
   `make_timestamp_ntz(d, tm)` fused only where the session does not decline it (VARKA-710)", and
   the section's last argument `true` becomes `!declinesTwoLaneChecks`. In `runBenchmarkSuite`, after
   the loop that creates the views, add

        List<Section> sections = sections(
            VarkaSessionEmit.of(varka.sessionState().conf()).declineTwoLaneConditions());

   and both `for (Section s : sections())` become `for (Section s : sections)`; add
   `import org.apache.spark.sql.execution.VarkaSessionEmit;` between the imports of
   `org.apache.spark.sql.VarkaBenchmark` and `org.apache.spark.sql.internal.SQLConf`. In the class
   javadoc, "No section is listed today; each step lists the sections it fuses" stays, and
   after the sentence ending "the same class and the same labels time the fused code." add "Under
   a session that declines two-lane checks, `make_timestamp_ntz(d, tm)` is not listed (VARKA-710)."
9. `VarkaTimestampNtzFieldsBaselineQueriesSuite.scala`: its calls at `:153` and `:212` become
   `sections(false)`, and the one inside `forEachTwoLaneRefusal { declines =>` becomes
   `sections(declines)`; its comment "The listing holds with the two-lane condition refusal
   (VARKA-503) off ... and on, as the benchmark's 128-bit companion runs, so both are checked."
   gains "; the list differs by `make_timestamp_ntz(d, tm)` (VARKA-710)".
10. `VarkaTwoLaneDefault128Suite.java`: in `checksTableSql`, add to the select list
    `d, dn` (and the matching expressions) so the table has a date column:
    `date_from_unix_date(cast(pmod(hash(id, 10), 20000) as int)) as d` in the inner select
    (after `as ntz`, with a comma) and `case when id %% 10 = 7 then null else d end as dn` beside
    the other `n` columns; the outer select list becomes `dt, dt2, dts, t, ntz, d,` (the first
    line). Then, after `longLaneChecksDecline`, add a test `measuredLongLaneFormsDecline`, in its
    form: `assumeTrue(varka != null, ...)`; for each of `""` and `"n"` build

        "SELECT dt" + n + " / 24 AS a, make_timestamp_ntz(d" + n + ", t" + n + ") AS b, dt" + n
            + " / 1.5 AS c, dt" + n + " * 1.5 AS e, CASE WHEN dt" + n + " > dt2 THEN dt" + n
            + " ELSE dt2 END AS f, CASE WHEN dt" + n + " < dt2 THEN dt" + n + " ELSE dt2 END AS g,"
            + " t" + n + " + dts AS h FROM two_lane_checks"

    run it on both sessions and compare the sorted answers as the sibling does; assert the node's
    `partial.declines().keySet()` is `Set.of(0, 1)`, `declines().get(0).reason()` is
    `VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON` and `declines().get(1).reason()` is
    `VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON`; entries 2 to 6 are `FusedOutput`; `EXPLAIN`
    (`FormattedMode$.MODULE$`) contains both reasons; `numVarkaBatches` is positive. A second
    query, `"SELECT CAST(t" + n + " AS TIMESTAMP_NTZ) AS a, t" + n + " + dts AS b, CASE WHEN dt" +
    n + " > dt2 THEN dt" + n + " ELSE dt2 END AS c FROM two_lane_checks"`, asserts only: one
    projection node, `numVarkaBatches` positive, and an `EXPLAIN` that contains neither new
    reason. (Copy the sibling's helpers: `sorted`, `collectProjections`; its `@Test` and
    `@DisplayName` form; a `@DisplayName` that says what the sibling's says for these forms.)
    Extend the class javadoc's sentence on projections by "a day-time quotient and
    `make_timestamp_ntz` over a date column (VARKA-710)".
11. The plan: row 710 of `sql/varka/plans/m8/PLAN.md` opens with `**Started**` and says "built on
    `varka-710a-two-lane-declines`, PR #<n> open" once the pull request exists (the builder writes
    that only after the lead opens it; before that, "710a built, not pushed"); the lead writes
    "merged as #<n>". This file's section 9 gets a heading `### 9.1 Part 710a`, saying what was
    built, the commands' results, 6.1's prediction 4 scored, and anything that went differently.

Hand-kept lists (rules 4 and 8): the tables of `ADDING_AN_EXPRESSION.md` and `ADDING_AN_OPTION.md`
stay (no expression, option or IR record is added, and the setting is not an emit option);
`VarkaFamily`'s descriptions and the docs' math paragraph stay (what fuses is the same at wide
lanes); the prose lists above are step 4; `skips.tsv` stays (no test pins a default).

**The commands, in order.**

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `dev/varka_regen_generated.sh --all` (bare; the exit status 0; its first line must not say "no
   JVM regeneration owed", which would mean it found nothing changed). Then `git diff --stat`
   lists `sql/varka/width_audit.json`, `docs/sql-varka.md`,
   `sql/varka/plans/m8/results/VARKA-612-refused.txt`; and in `width_audit.json` only the `128`
   entries of `dt / 24` and `make_timestamp_ntz(d, t)` move, each to a single `declined: ...` line
   with the new reason; in the census file two lines are added, `Day-time interval arithmetic`
   `dt / 24` and the time family's `make_timestamp_ntz(d, t)`, and its header reads `33 of 555`;
   in the docs the two rows' last cell reads `not emitted: <the reason>`. `coverage.json`,
   `emitted_bytes.json`, `types.tsv` and the casts files do not move. Anything else: stop.
3. `catalyst/testOnly *VarkaExpressionCompilerSuite *VarkaCoverageSuite *VarkaWidthAuditSuite
   *VarkaEmittedBytesSuite *VarkaTimestampNtzCastSuite *VarkaEmitterIntervalCastSuite`: no failed
   test. (`VarkaWidthAuditSuite` and `VarkaCoverageSuite` pass only after command 2.)
4. `sql/testOnly *VarkaDayTimeIntervalBaselineQueriesSuite
   *VarkaTimestampNtzFieldsBaselineQueriesSuite *VarkaTwoLaneDefault128Suite
   *VarkaPartialDeclineSuite`: no failed test. `VarkaTwoLaneDefault128Suite` runs its tests in a
   child JVM and cancels off x86; a canceled run is a failed step.
5. The planted check, once, reverted with `git checkout --` before the next command: in step 2 flip
   `fraction[1] > 1` to `fraction[1] > 0`; `catalyst/testOnly *VarkaExpressionCompilerSuite -- -z
   "a day-time quotient by an integral literal"` must fail, its first failure naming
   `DivideDTInterval(dt, 1)` (the one it now declines). Then in step 3 replace
   `!(date instanceof Literal)` by `true`: the same test must fail on the literal-date line.
6. `dev/varka_bg.sh start gate -- dev/varka_ops/pre-pr-slot.sh <worktree>`, waited on as above:
   `pre-pr: passed on <sha>`.

Stop at the local commit (title above, a body, one trailer `Generated-by: <tool> (<model>)`, nothing
else, whatever a session reminder says; `python3 dev/varka_msg_check.py commit <file>` checks it)
and report the branch, the commit, each command's result and the size count. The lead reviews,
opens the pull request, and gets the owner's merge.

**Stop rules,** beside `m8/BUILD_SHEETS.md` section 8's: a B0 line that does not print what it says;
command 2 moving a file or a row that it names no; a test failing that the steps do not name; the
two queries suites listing a section other than as 3.3 says; a size count over 340.

**Done when** merged with a green Build and option matrix: both reasons appear at the two-lane
admission and only there; `CAST(tm AS TIMESTAMP_NTZ)` fuses at both widths (the session test);
and `dev/varka_regen_generated.sh --all` has regenerated the census, the width audit and the docs.

**Not here.** The 128-bit rerun (710b), the second pull request for `dt / 1.5` (710c), row 612's
step 3 done-when (its second 128-bit run), and row 709's `CAST(ntz AS TIME(3))`.

### 8.2 Part 710b, the rerun (the lead's, on the owner's word)

After 710a merges: the two dispatches of 6 on master. Land each run's file in the runner-named
128-bit results file with its provenance (`dev/varka_bench_sections.py restore`, whose header
describes it, or the whole file when the class's section list changed, as 9.6 of row 612 did), and
check `dev/varka_quote_check.py`. Read: `dt / 24` and `make_timestamp_ntz(d, tm)` at 1.0X within
20% at both densities (the done-when); record `dt / 1.5`'s first reading. A results-only pull
request, merged by the lead once green. If `dt / 1.5` reads past 20% slower by best time at either
density, 710c.

### 8.3 Part 710c, `dt / 1.5` declines too (only if 710b says so)

A second pull request, `varka-710c-decimal-divide-decline`, on the lead's word. Its sheet is 8.1's
steps 2 and 5 to 7, small:

1. `VarkaIntervalCompiler.dayTimeDivide`: in 3.1's block, the condition `!(l.value() instanceof
   Decimal)` goes, so a decimal divisor with `fraction[1] > 1` declines too, with the same constant
   (a decimal divisor `2.0`, whose fraction is `1 / 2`, then declines as `dt / 2` does); the
   comment says which reading put the decimal form in.
2. The tests: step 5's `dt / 1.5` moves from the fused list to the declined; step 10's query keeps
   its entries but entry 2 (`dt / 1.5`) joins the declined ones, `Set.of(0, 1, 2)`.
3. `VarkaDayTimeIntervalBaselineBenchmark`: `dt / 1.5`'s class becomes `checked`; the queries suite's
   `declined` list gains it.
4. `dev/varka_regen_generated.sh --all`: `width_audit.json` and the docs row of `dt / 1.5`, and a
   third added line in the census file.
5. A third 128-bit dispatch of the day-time class by the lead; it reads `dt / 1.5` at 1.0X.

## 9. Outcome

Empty until the parts land. 6.1's four predictions are scored there one by one.

## 10. Questions for the owner

1. **Which integral divisors decline: all above 1, or only those that are not a power of two.**
   Recommended: all above 1, as the row says. Only `dt / 24` was measured, and the one form with
   a shift, `dt * 1.5`, lost less (2). A power of two (`dt / 2`, `dt / 1024`) may fuse fast, and
   declining it costs only two-lane hosts a win. I cannot decide it: the number is missing, and
   measuring needs a runner dispatch, which is the owner's. If the answer is "measure first": add the section `dt / 2` in 710a (about 8
   lines and a `resultTypes` entry), and 710b's run decides the divisors of 710c's condition.
2. **`dt / 1.5`'s threshold.** The row's 20% (by best time, at either density) is applied as
   written. Recommended: keep it. It differs from the 1.3x that states one run's loss, because the
   row follows row 612's step 3, so a form between 1.2x and 1.3x slower declines on a number that
   one run does not establish; 710b may then ask for a second run first. The owner's call whether a
   result in that band declines.
3. **The reasons name no cause.** Recommended: as 3.1 and 3.2 have them. If the owner wants the
   mechanism in the text, someone has to read the 128-bit code of `ConstDivide` and the guard first
   (a `-XX:+PrintAssembly` or `dev/varka_inlining_cliff.sh` job), which this row does not do.
