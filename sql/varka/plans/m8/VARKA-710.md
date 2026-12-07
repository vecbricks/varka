# VARKA-710: decline two day-time and NTZ forms at two 64-bit lanes, where the row path is faster

*Planned on 29 November 2026, for a builder that has only this file and the repository's
`AGENTS.md` files; drafted by a Sonnet-class planner in a trial and finished by a review round.
Its code facts were checked on master `ad31bccb12d`. No JVM was started for this plan; section 7
lists what only a JVM settles, with the command that settles it. Part 710a is a Sonnet-class
build; 710b is the lead's (the runner reruns, on the owner's word, one of them row 612's second
128-bit run); 710c is built only if 710b says so.*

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
   `IntArith`, `BitOp`s and `ConstDivide`s. Every quotient starts with `floorDivLong(x,
   MICROS_PER_DAY)` (`:1175`), a `ConstDivide` by the day's odd part, 10,546,875 (`:1077-1095`);
   the biased remainder is then divided by `|k|`, by a second `ConstDivide` (`:1190`) unless `|k|`
   is a power of two, which is a shift (`:1189`). So `dt / 2` and `dt * 1.5` (whose `/ 2` is that
   shift) divide by a long constant once, and `dt / 24` and `dt / 1.5` (a `/ 3`) twice. No check
   is there to refuse, and the reason of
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
   Literal` to `new WidenLane(d.get())` (`:929`) and a column to `ntzMidnightDay(d.get())`, the
   range guard. Both forms divide the time's nanoseconds by 1000, one `ConstDivide`. The
   rewritten `CAST(tm AS TIMESTAMP_NTZ)` carries a literal date (the cast arm,
   `VarkaTimeCompiler.java:337-345`), has no guard, and reads 1.17x and 0.93x: under the 1.3x a
   claim needs, a direction only, so it stays fused.

What the check would have rejected: a row that asked to refuse "a checked add" through
`twoLaneMeasured` (it would also refuse `CAST(tm AS TIMESTAMP_NTZ)`, whose add is the same node,
and the mask reason would be wrong for `dt / 24`); and one that declined the decimal branch
`dt / 1.5` now, with no number for it.

**What the width audit shows, and what is not known.** The committed census of C2's refusals at
128 bits (`sql/varka/width_audit.json`, `widths."128"`, taken on the laptop) does not tell the
losses from the wins by what C2 refuses. `dt / 24` refuses 8 operations, a subset of the 12 that
`dt * 1.5` (0.93x and 0.89x) refuses. `CAST(ntz AS TIME(3))`, row 709's loss (0.68x and 0.72x),
refuses the same 8, and so does `CAST(ntz AS TIME(6))`, the shape of the section `CAST(ntz AS
TIME)`, which reads 1.15x and 1.25x. What the losing day-time and time forms carry and their
neighbours do not is a second long `ConstDivide`: `dt / 24` divides by 10,546,875 and by 24, `dt *
1.5` by 10,546,875 alone; `CAST(ntz AS TIME(3))` by 10,546,875 (`microsOfDay`) and by `10^6`,
`CAST(ntz AS TIME(6))` by 10,546,875 alone. `make_timestamp_ntz` has another pattern: both date
forms divide once (the nanoseconds by 1000), and the audit's `make_timestamp_ntz(d, t)` refuses
one operation more than its `make_timestamp_ntz(DATE'2021-06-01', t)`, `comp/1` (12 against 11),
the compare of the date's range guard. The column form loses with nulls (0.68x); the literal
form, the shape of `CAST(t AS TIMESTAMP_NTZ)`, does not (1.17x and 0.93x). One pair of forms per
pattern is a correlation, not a measurement of a node. So the reasons of 3.1 and 3.2 name the
measured pattern (a second long constant divide; the range guard), never a cause, and 710b
measures `dt / 2`, a quotient that divides once, to test the first pattern (question 1).

**Row 709.** Row 709, `CAST(ntz AS TIME(p))` for `p < 6`, the other long constant division at two
lanes, says that whichever of rows 709 and 710 lands second reads the first's finding before it
starts. Row 709 is filed and not started, so this row is expected to land first: its finding for
row 709 is the paragraph above and 710b's reading of `dt / 2`, which section 9 records. Row 709's
own first step, the 128-bit assembly from `dev/varka_emit.sh "CAST(ntz AS TIME(3))" --columns
ntz:timestamp_ntz --asm --width=16`, is the reading that would name the node (question 3).

## 3. The design

### 3.1 `dt / k` declines at two lanes where `1 / k`'s denominator is not a power of two

`VarkaIntervalCompiler.dayTimeDivide` (`:758`) runs, in order: the divisor-type decline, the
non-literal declines, the NULL decline, the fraction (`num`, `den`), the zero decline (`:793`), the
"under one, or -1" decline (`:796`), then `return dayTimeByRatio(m.interval(), num, den, m, inputs,
literals, sink)` (`:801`). The new decline goes directly before that return, so every existing
decline, with its reason, still wins over it, and no literal or long slot has been taken (the
decline leaves nothing to truncate, unlike `twoLaneMeasured`):

```java
    // A divisor whose fraction 1 / k, in lowest terms, has a denominator that is not a power
    // of two makes halfUpDivLong divide by a long constant twice, by a day's odd part and by
    // that denominator, and dt / 24 ran slower than the row path at two 64-bit lanes
    // (VARKA-710), where dt * 1.5, which divides once, did not. The rule reads the fraction,
    // not the literal's spelling, on the owner's decision of 29 November 2026: dt / 24.0 and
    // dt / 1.5 (2 / 3) decline with dt / 24, and dt / 2 and dt / 2.0 stay fused.
    if (sink.declinesTwoLaneChecks()) {
      long[] fraction = dayTimeFraction(num, den);
      if (fraction != null && Long.bitCount(fraction[1]) > 1) {
        return sink.decline(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON, m);
      }
    }
```

For an integral `k` the fraction is `+-1 / |k|`, so `fraction[1]` is `|k|`; for a decimal `k =
u / 10^s` it is `10^s / u` in lowest terms, so `1.5` gives `2 / 3`, `24.0` gives `1 / 24`, `2.5`
gives `2 / 5` and `2.0` gives `1 / 2`. `Long.bitCount(...) > 1` is "not a power of two": it leaves
`dt / 1` (`2^0`, the operand, no division), `dt / 2`, `dt / -2`, `dt / 1024` and `dt / 2.0` fused,
and declines `dt / 24`, `dt / 3`, `dt / 86400000000` (whose second divide is by the whole day,
`:1190` with `m = D`), `dt / 24.0`, `dt / 1.5` and `dt / 2.5`. *29 November 2026: the owner chose
option a', the rule that does not depend on the literal's spelling, so a decimal divisor declines
by the same fraction as an integral one; the block first exempted every decimal (`!(l.value()
instanceof Decimal)`), which was 710c's first form (8.3), done now in 710a.* `dt / 0.5`, whose
fraction is `2 / 1`, never reaches the block: it declines above as a divisor under one in
magnitude (VARKA-414), at both widths. `dayTimeFraction` is `null` for a divisor that
does not divide a day (`dt / 7`): that form keeps its own decline from `dayTimeByRatio` (row 30), at
both widths. `dt / -1` has already declined above. `VarkaKernelPlan` is imported in the file
(`:45`).

The reason constant goes in `VarkaKernelPlan.java` directly after `TWO_LANE_CHECK_REASON` (`:252`):

```java
  /**
   * The refusal of a day-time interval divided by a literal {@code k}, integral or decimal, whose
   * reciprocal {@code 1 / k} in lowest terms has a denominator that is not a power of two, at two
   * long lanes (VARKA-710): {@code dt / 24}, {@code dt / 24.0} and {@code dt / 1.5}.
   */
  public static final String TWO_LANE_DAY_TIME_DIVIDE_REASON = "a day-time interval divided by "
      + "a literal whose reciprocal in lowest terms has a denominator that is not a power of two, "
      + "on an x86 host whose 64-bit species have two lanes or fewer: the fused quotient divides "
      + "by a long constant twice, and that form ran slower than the row path there (VARKA-710)";
```

It states the measured pattern and no cause (2, the audit paragraph).

**Alternative: every integral divisor above 1, as the row words it.** The row's plain `if` would
also decline `dt / 2`, which divides once, like `dt * 1.5`, which holds 0.93x and 0.89x. That
declines with no number a form the one pattern on record says does not lose, against
`VarkaKernelPlan.hostRefusal`'s rule that "this refusal follows the measured losses"
(`VarkaKernelPlan.java:362-364`). The lead chose the narrower condition (question 1), and 710a adds
the section `dt / 2` so that 710b measures it.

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
    // A date that is not a literal is range-guarded on the long lane, and that form ran slower
    // than the row path at two 64-bit lanes (VARKA-710). A date literal, the form a rewritten
    // CAST(time AS TIMESTAMP_NTZ) carries, has no guard, did not lose, and stays fused.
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
  /**
   * The refusal of make_timestamp_ntz over a date that is not a literal, at two long lanes
   * (VARKA-710).
   */
  public static final String TWO_LANE_NTZ_MAKE_REASON = "make_timestamp_ntz over a date that "
      + "is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the "
      + "fused form guards the date's range on the long lane, and that form ran slower than the "
      + "row path there (VARKA-710)";
```

The no-null section's 1.10x is given up with the decline; it is under the margin a claim needs.

### 3.3 The two benchmark classes follow

The classes list which sections fuse, and fail the run when a plan differs from the list.

- `VarkaDayTimeIntervalBaselineBenchmark.sections(boolean declinesLongConditions)` already takes the
  session's refusal. Its `dt / 24` section, `Fusion.WHOLE` today (`:198`), becomes the same
  `checked` class as `dt * 3` (`declinesLongConditions ? Fusion.NONE : Fusion.WHOLE`; the local is
  named for checks, the comment above it says why `dt / 24` joins it). Two new sections directly
  after it: `dt / 1.5`, `"SELECT " + dt + " / 1.5 AS a" + from`, the section `VARKA-612.md` 9.4
  owes, of the `checked` class too since the owner's decision of 29 November 2026 (3.1); and
  `dt / 2`, `"SELECT " + dt + " / 2 AS a" + from`, `Fusion.WHOLE` at both widths, the quotient
  that divides once, which the lead's answer to question 1 asks 710b to measure.
- `VarkaTimestampNtzFieldsBaselineBenchmark.sections()` has no refusal parameter and lists
  `make_timestamp_ntz(d, tm)` as `fuses = true` at every width (`:215-216`), so after 3.2 its
  fuse check would fail the 128-bit run. It becomes `sections(boolean declinesTwoLaneChecks)`, the
  `make_timestamp_ntz(d, tm)` section's `fuses` flag is `!declinesTwoLaneChecks`, and the
  benchmark reads the flag as the day-time class does
  (`VarkaSessionEmit.of(varka.sessionState().conf()).declineTwoLaneConditions()`, `:244` of the
  day-time class). **Row 710 does not name this class's change; the done-when's rerun needs it.**

### 3.4 What is deliberately unchanged

- `dt / 2`, `dt / 2.0` and every divisor whose reciprocal's denominator is a power of two: fused
  at both widths, until 710b's reading of `dt / 2` (10, question 1).
- A product by a decimal whose denominator is not a power of two (`dt * 0.07`, `7 / 100`;
  `dt * 0.2`, the same kernel as `dt / 5`) also divides twice, and stays fused: unmeasured, it is
  `twoLaneMeasured`'s as row 612 left it.
- `CAST(d AS TIMESTAMP_NTZ)` over a date column builds the same long-lane range guard as
  `make_timestamp_ntz(d, tm)` (`VarkaNodeCompiler.ntzOfDate`) and stays fused: it has no 128-bit
  number, and the decline of 3.2 follows the measured form only.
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
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaIntervalCompiler.java` | the decline of 3.1; the javadocs of `dayTimeDivide` and `twoLaneMeasured`, the comment at `:225` |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaTimeCompiler.java` | the decline of 3.2, one import |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/DeclineSink.java`, `VarkaExpressionCompiler.java`, `varka/VarkaAdmission.java` | prose that lists what the setting declines (rule 4 and 8) |
| `sql/catalyst/src/main/scala/org/apache/spark/sql/internal/SQLConf.scala` | the same list in the doc of `VARKA_DECLINE_TWO_LANE_CONDITIONS` (`:3609`) |
| `sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/VarkaExpressionCompilerSuite.scala` | a new test after `:3702` |
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaDayTimeIntervalBaselineBenchmark.java` | the sections `dt / 1.5` and `dt / 2`, `dt / 24`'s class, the class and `sections` javadocs |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/VarkaDayTimeIntervalBaselineQueriesSuite.scala` | `resultTypes`, the class lists, the comment on the checked arms |
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaTimestampNtzFieldsBaselineBenchmark.java` | `sections(boolean)`, the class javadoc |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/VarkaTimestampNtzFieldsBaselineQueriesSuite.scala` | its three callers of `sections()` |
| `sql/core/src/test/java/org/apache/spark/sql/execution/VarkaTwoLaneDefault128Suite.java` | a date column in the checks table, one new test |
| `sql/varka/plans/m8/results/VARKA-612-refused.txt` (the census file), `sql/varka/width_audit.json`, `docs/sql-varka.md` | regenerated, never edited |
| `sql/varka/plans/m8/PLAN.md`, this file | the row's state and section 9 |

Trees (rule 5, `git ls-files`): all of `VarkaKernelPlan`, the three compilers, `DeclineSink` and
`VarkaAdmission` are catalyst main; `VarkaExpressionCompilerSuite` is catalyst test;
the two benchmark classes, their two queries suites and `VarkaTwoLaneDefault128Suite` are sql
(core) test. The suites that gain no second lane width (rule 9): `VarkaTwoLaneDefault128Suite`
already runs with `ownJvm = true`, and the catalyst suite compiles but does not run kernels.

## 5. Tests, and what each is for

- `VarkaExpressionCompilerSuite`, new test (8, step 5), in the form of "a checked bigint operation
  declines on a two-lane host, its wrapping forms fuse there": `dt / 24`, `dt / -24`, `dt / 3`
  and `dt / 86400000000` have exactly the new reason at the two-lane admission and none at
  `NO_HOST_REFUSAL`, and so have `dt / 24.0`, `dt / 1.5` and `dt / 2.5`; `dt / 1`, `dt / 2`,
  `dt / -1024`, `dt / 2.0`, `dt / -4.00` and `dt * 1.5` have none at either; `dt / 7`, `dt / -1`
  and `dt / 0.5` have their old reasons at both (the order of 3.1);
  `make_timestamp_ntz(d, t6)` has the NTZ reason at two lanes and none at the other; with a date
  literal it has none at either, and with a literal day outside the midnight range its own old
  reason at both. It catches a decline that reaches a power of two or the controls, one that
  shadows an older reason, and one that leaks to the wide admission.
- `VarkaTwoLaneDefault128Suite`, new test (8, step 10): through the session at the 128-bit
  defaults, a projection holding `dt / 24`, `make_timestamp_ntz(d, t)`, `dt / 1.5` and four
  entries that fuse (`dt / 2`, `dt * 1.5`, a blend, and `t + dts`) has exactly entries 0 to 2
  declined, each with its reason, answers as Varka off does, names both reasons in `EXPLAIN` and
  serves batches; and a second query holding `CAST(t AS TIMESTAMP_NTZ)` beside two entries that
  fuse has no declined entry, its entry 0 (the cast) a `FusedOutput`, and names neither reason. It
  is the one test that shows `CAST` still fuses at two lanes through the rewrite
  (`ComputeCurrentTime`), which a catalyst suite has no way to apply.
- `VarkaDayTimeIntervalBaselineQueriesSuite` (step 7) and
  `VarkaTimestampNtzFieldsBaselineQueriesSuite` (step 9): each class's lists at both refusal
  settings, so the next change to how a section fuses fails a pull request and not the runner.
  The first also runs the two new sections on both sessions and compares answers.
- Fixtures that move: none. Both vector widths: the catalyst test and the benchmark suites are
  independent of the lane count (the refusal is a setting); the session test runs at the
  128-bit defaults by its own flags.

## 6. The measurement

710a measures nothing: its forms have no kernel at two lanes, and the 256-bit forms are unchanged.
710b is the measurement, on an EPYC 7763, dispatched by the lead on the owner's word after 710a
merges: both baseline classes at `-XX:MaxVectorSize=16`, the whole class, and the day-time class
again at 256 bits. The day-time 128-bit run is also row 612's second 128-bit run, the one its step
3 waits for (`VARKA-612.md` 9.6): the three checked arms are `NONE` in it as in the first.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master \
      -f class=VarkaDayTimeIntervalBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16
    gh workflow run benchmark.yml -R vecbricks/varka --ref master \
      -f class=VarkaTimestampNtzFieldsBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16
    gh workflow run benchmark.yml -R vecbricks/varka --ref master \
      -f class=VarkaDayTimeIntervalBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763"

(`-Dvarka.baseline.fuseCheck=false` is not needed: 3.3 makes each class's list exact at both
widths.) The 256-bit day-time run is there because 710a adds two sections to the class: without
it `dt / 1.5` and `dt / 2` have no 256-bit number, the row's "fuse at four lanes" would rest on the
plan check alone, and the committed 256-bit file would list fewer sections than the class. It also
shows that the decline moved no 256-bit section. The NTZ class gains no section, so its 256-bit
file stays. The control rows are the day-time class's `dt * 1.5`, the blend `CASE WHEN` and
`extract(DAY FROM dt)`, and the NTZ class's other twelve sections: none changes class.

### 6.1 Predictions, registered before the run

1. `dt / 24` and `make_timestamp_ntz(d, tm)` read 1.0X at 128 bits, within 0.9X to 1.1X, at both
   densities: both arms then run the row path, so the ratio is the noise (row 612's 9.6 saw 0.99x
   for the declined filter control).
2. `dt / 1.5` reads 1.0X at 128 bits, within 0.9X to 1.1X, at both densities, as `dt / 24` does:
   since the owner's decision of 29 November 2026 (3.1) it declines there, its ratio `2 / 3`
   making `halfUpDivLong` divide by a long constant twice, as `dt / 24` does (2), so both arms run
   the row path. (Registered first as "under 0.8X, so 710c is built", a guess from the one
   pattern on record, before the decline moved into 710a.)
3. `dt / 2` reads at least 0.8X at 128 bits at both densities, as `dt * 1.5` does (0.93x, 0.89x):
   it divides once. If it reads under 0.8X at either density, the pattern of 2 is wrong, and 710c
   widens 3.1's condition to every integral divisor above 1, the row's wording.
4. At 256 bits `dt / 1.5` and `dt / 2` win, each at least 2X without nulls (`dt / 24` read 3.7X
   there), and every other section of the day-time file moves by under 15% against the committed
   256-bit file.
5. Every other section of both 128-bit files moves by under 15% against the committed 128-bit
   files, and `CAST(tm AS TIMESTAMP_NTZ)` stays 1.17x and 0.93x within the noise of a pair (14%
   has been seen from noise alone, `skills/benchmarking.md`).
6. The added test time of 710a is under 20 s: one catalyst test over about twenty compiles, one
   session test of two queries over cached 20,000-row views, and four sections of benchmark list
   checks. At VARKA-243's observed ratio of 2 for a new suite's own sessions the session test is
   the bulk, about 10 s (the calibration table, `dev/varka_calibration.py`); its suite already
   starts the sessions.

## 7. Risks

1. **The decline reaches the literal form.** If `CAST(tm AS TIMESTAMP_NTZ)` stopped fusing at two
   lanes, 3.2's test `date instanceof Literal` is wrong for the rewritten cast (the rewrite could
   leave a `Cast` or a foldable non-literal). The session test of 5 shows it; no other test does.
2. **A section's class differs from 3.3's.** `requireSection` plans the query under the session; the
   first run of the two queries suites is the proof.
3. **The width audit moves more than two rows.** `width_audit.json`'s 128 section is that host's
   census; the two rows' lists of `not supported: ...` lines become one `declined: <reason>` line
   each. If another row moves, the decline reached a form 3.4 says it does not.
4. **A power of two may lose too.** `dt / 2` stays fused at two lanes on the pattern of 2 alone,
   with no number of its own; 6.1's prediction 3 tests it in 710b, and 710c declines it if it
   loses.
5. **The census file's count.** `VARKA-612-refused.txt` counts "31 of 555 value rows refused", and
   a row of `make_timestamp_ntz` or `dt /` it did not list would also move; the expected change is
   exactly two added rows, `dt / 24` and `make_timestamp_ntz(d, t)`, from 31 to 33.
6. **Midnight.** A query holding `CAST(... AS TIMESTAMP_NTZ)` compared across two sessions can
   differ over a midnight; 5's second query compares no answer for that reason.

What only a JVM settles: risks 1 to 3 and 5, by the commands of 8.1 (2 to 4); predictions 1 to 5
only by the runner.

## 8. Sequencing

Three parts, in this order, each its own pull request: 710a (the build, a code pull request, so
the owner merges it), 710b (the lead's rerun, a results-only pull request, which is also row 612's
second 128-bit run), 710c (only if 6.1's prediction 2 holds or its prediction 3 fails, on the
lead's word after 710b). 710b waits on 710a being merged; 710c on 710b.

### 8.1 Part 710a, the build sheet

*29 November 2026: the steps below are the sheet as the builder followed it, with the decimal
exemption of the first rule. The owner's option a' (3.1) replaced that rule after the build; where
a step's wording or test list says a decimal divisor fuses, 3.1 and 5 hold.*

- **Title:** `[VARKA-710] Decline dt / k and make_timestamp_ntz over a date at two long lanes`
  (79 characters).
- **Branch:** `varka-710a-two-lane-declines`, from `origin/master`. **Builder:** Sonnet-class.
- **Size:** about 260 counted lines (`dev/varka_msg_check.py size`): step 1 about 18, step 2 about
  18, step 3 about 9, step 4 about 22, step 5 about 42, step 6 about 26, step 7 about 16, step 8
  about 22, step 9 about 8, step 10 about 62, step 11 about 3, the plan's row and section 9 about
  15. Stop at 360.

Every sbt line runs from the worktree's root as

    export SPARK_LOCAL_IP=127.0.0.1 JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
    dev/varka_bg.sh start <name> -- flock "$VARKA_HEAVY_LOCK" build/sbt '<task>'
    dev/varka_bg.sh wait <name> 100      # again, in a new call, until "<name>: exited N"

with `VARKA_HEAVY_LOCK` the slot the lead gave you (`/home/max/varka-ops/locks/heavy.lock` if
none), and is done when the log (`target/bg/<name>.log`) prints `[success]`. Call
`dev/varka_regen_generated.sh` bare, never under `flock`: it takes the lock itself, and it must run
on the laptop whose CPU `width_audit.json` names (`AMD Ryzen AI 9 HX PRO 370 w/ Radeon 890M`); on
any other CPU it skips that file and says so, which is a stop here.

**Step 0.** From the main checkout, origin/master's copy of the script (`sql/varka/AGENTS.md`, "A
row that already has a plan", step 4): `git show origin/master:dev/varka_task_new.sh >
<scratch>/task_new.sh && bash <scratch>/task_new.sh 710 --part 710a --dry-run`, then the same
without `--dry-run`. It reads this sheet's `**Branch:**` line on origin/master (so the plan's
pull request must have merged first) and makes
`../varka-710a-two-lane-declines` on that branch from `origin/master`, hooks installed. If it
refuses the branch as held, stop and report.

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
4. `git grep -c 'TWO_LANE_DAY_TIME_DIVIDE_REASON\|TWO_LANE_NTZ_MAKE_REASON' -- ':!sql/varka/plans'`
   prints nothing (the plans name both constants, so they are left out).
5. `grep -n 'out.add(new Section("dt / 24" + density' -A1
   sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaDayTimeIntervalBaselineBenchmark.java`
   prints the section with `Fusion.WHOLE` on the second line.
6. `grep -c 'static List<Section> sections()'
   sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaTimestampNtzFieldsBaselineBenchmark.java`
   prints `1`.
7. `grep -c 'dt \* 1.5, one row in ten null: fuses whole'
   sql/core/benchmarks/VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`
   prints `1`: the committed 128-bit files stay as they are in this part.

**Steps.** Line numbers are those of master `ad31bccb12d`; find each place by its quoted text,
which may wrap across source lines (grep its first few words).

1. `VarkaKernelPlan.java`: directly after the `TWO_LANE_CHECK_REASON` constant (it ends with
   `"Java fallback";`), add the two constants of 3.1 and 3.2, each with its javadoc, in that
   order. In the javadoc of `hostRefusal` (the paragraph "A check on the long lane is not refused
   here", `:368`), after "the day-time interval arithmetic ({@code
   VarkaIntervalCompiler.twoLaneMeasured}, VARKA-612)", add ", the day-time quotient by an
   integral literal that is not a power of two and {@code make_timestamp_ntz} over a date that is
   not a literal (VARKA-710)", keeping the lines under 100 columns.
2. `VarkaIntervalCompiler.java`, `dayTimeDivide`: the block of 3.1, directly before
   `return dayTimeByRatio(m.interval(), num, den, m, inputs, literals, sink);`. In its javadoc,
   after "and any other divisor declines naming row 30, whose constant division claims it.", add
   "On a host whose 64-bit species have two lanes or fewer ({@link
   DeclineSink#declinesTwoLaneChecks}) an integral divisor whose magnitude is not a power of two
   declines with {@link VarkaKernelPlan#TWO_LANE_DAY_TIME_DIVIDE_REASON}; a power of two and a
   decimal divisor fuse (VARKA-710)." In the comment at `:225-226`, "The add, subtract, abs and
   product below are the forms measured slower than the row path on the two-lane host
   (VARKA-612), so there a checked one declines (twoLaneMeasured)." gains: " The quotient by an
   integral literal that is not a power of two declines in dayTimeDivide itself (VARKA-710)." In
   the javadoc of `twoLaneMeasured` (`:653-665`), after "unmeasured, they fuse at both widths.",
   add "The quotient by an integral literal that is not a power of two declines in {@link
   #dayTimeDivide}, which does not ask this method (VARKA-710)."
3. `VarkaTimeCompiler.java`: the import and the block of 3.2.
4. Prose that lists what the setting declines (rules 4 and 8): the javadoc of `DeclineSink`'s
   admission constructor (`:127-131`, "the measured day-time interval arithmetic decline") and
   `DeclineSink.declinesTwoLaneChecks`'s javadoc (`:155-161`; it names "the checked day-time
   interval arithmetic measured slower there (VARKA-612)"),
   `VarkaExpressionCompiler`'s javadoc of `compilePartial` (`:162`) and the comment above its
   `admission` field (`:584-588`), both naming the same, and `VarkaAdmission`'s class javadoc
   (`:28`) and `@param declineTwoLaneConditions` (`:42`): each gains "and the forms of VARKA-710 (a
   day-time interval divided by an integral literal that is not a power of two, {@code
   make_timestamp_ntz} over a date that is not a literal)", reworded to fit the paragraph and under
   100 columns (in a `//` comment, without `{@code}`). `SQLConf.scala`, the doc of
   `VARKA_DECLINE_TWO_LANE_CONDITIONS` (`:3609`), whose last sentences read "On the same hosts a
   projection's checked BIGINT +, -, *, negation or abs ... the LEGACY forms stay fused.": insert
   before "A test that checks two-lane kernels' answers sets it false." the sentence " The
   day-time interval forms measured slower there decline too: the checked sum, difference, abs
   and product, the quotient by an integral literal that is not a power of two, and
   make_timestamp_ntz over a date that is not a literal." The conf's text is not rendered anywhere
   (`.internal()`), so no generated file moves for it.
5. `VarkaExpressionCompilerSuite.scala`: directly after the test "a checked bigint operation
   declines on a two-lane host, its wrapping forms fuse there" (it ends with the assert of
   `MultiplyDTInterval(SubtractTimestamps(ntz, ntz), Literal(1))`, `:3701`), add

        test("a day-time quotient by a divisor that is not a power of two and " +
            "make_timestamp_ntz over a date decline on a two-lane host") {
          val twoLane = new VarkaAdmission(java.util.Set.of(), true)
          def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
            VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
              admission).asScala.values.map(_.reason).toSeq
          def dec(v: String): Literal = Literal(BigDecimal(v))
          // A divisor whose magnitude is not a power of two divides by a long constant twice.
          val divides = Seq(DivideDTInterval(dt, Literal(24)),
            DivideDTInterval(dt, Literal(-24.toShort)), DivideDTInterval(dt, Literal(3)),
            DivideDTInterval(dt, Literal(86400000000L)))
          for (e <- divides) {
            assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON), e)
            assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
          }
          // A power of two, one among them, divides once; a decimal divisor waits for its own
          // reading; the products are twoLaneMeasured's. All fuse. A divisor that does not
          // divide a day, or -1, keeps its own reason at both widths.
          val fused = Seq(DivideDTInterval(dt, Literal(1)), DivideDTInterval(dt, Literal(2)),
            DivideDTInterval(dt, Literal(-1024.toShort)), DivideDTInterval(dt, dec("1.5")),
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

   (`dt`, `d`, `t6` and `withLong` are the suite's own: `:3350`, `:61`, `:3349` and `:3355` on
   master `ad31bccb12d`. `DateType`, `MakeTimestampNTZ`, `VarkaAdmission` and `VarkaKernelPlan`
   are imported already. Break any line past 100 columns. The `val old` inside the last `for`
   and the one after it are separate scopes, as written; keep both.)
6. `VarkaDayTimeIntervalBaselineBenchmark.java`: in `sections(boolean)`, `dt / 24`'s last argument
   `Fusion.WHOLE` becomes `checked`, and directly after that section add

        out.add(new Section("dt / 1.5" + density,
            "SELECT " + dt + " / 1.5 AS a" + from, Map.of(), Fusion.WHOLE));
        out.add(new Section("dt / 2" + density,
            "SELECT " + dt + " / 2 AS a" + from, Map.of(), Fusion.WHOLE));

   In the comment above `Fusion checked`, after "(VARKA-612).", add " The quotient by 24 joins
   them (VARKA-710): its decline is not a check's, but it divides by a long constant twice, and
   the 128-bit run put it with them; dt / 2 divides once and stays fused." Four javadoc passages
   name what fuses or what the refusal declines; each changes:
   - the class javadoc's list of sections (`:33-36`): directly after "the quotient {@code dt /
     24}, whose divisor divides a day" and before its ";", insert ", the quotient by a decimal,
     {@code dt / 1.5}, and by a power of two, {@code dt / 2}";
   - its list of the fused sections (`:44-46`), "{@code dt * 1.5}, {@code dt / 24} and
     {@code extract(DAY FROM dt)}", becomes "{@code dt * 1.5}, {@code dt / 24}, {@code dt / 1.5},
     {@code dt / 2} and {@code extract(DAY FROM dt)}";
   - "the checked three of them on a four-lane host only (below)" (`:60-61`) becomes "the
     checked three of them and {@code dt / 24} on a four-lane host only (below)";
   - "so {@code dt + dt2 - dt}, {@code abs(dt)} and {@code dt * 3} are {@code NONE} there too."
     (`:75-77`) becomes "so {@code dt + dt2 - dt}, {@code abs(dt)} and {@code dt * 3} are
     {@code NONE} there too, and so is {@code dt / 24}, whose quotient divides by a long constant
     twice (VARKA-710).";
   - the javadoc of `sections(boolean)` (`:172-177`), which ends "a projection holding a check on
     the long lane, which {@code dt + dt2 - dt}, {@code abs(dt)} and {@code dt * 3} are", gains ",
     and the quotient {@code dt / 24}, which the same session declines (VARKA-710)".
7. `VarkaDayTimeIntervalBaselineQueriesSuite.scala`: `resultTypes`'s first line, five
   `Seq(dayTime)`, becomes seven, the two new ones being `dt / 1.5`'s and `dt / 2`'s (line breaks
   as the file's). In the test "every section of the day-time interval baseline runs, and both
   sessions answer alike", `val checked = Seq("dt + dt2 - dt", "abs(dt)", "dt * 3")` stays, and
   the next line, `val projections = ...`, becomes

        val declined = checked :+ "dt / 24"
        val projections = checked ++
          Seq("dt * 1.5", "dt / 24", "dt / 1.5", "dt / 2", "extract(DAY FROM dt)")

   and `refusedDensity`'s `checked.exists(c => ...)` becomes `declined.exists(c => ...)`. The
   comment above them (`:144-149`) reads "The three checked arms hold a check on the long lane,
   which the refusal below leaves to the row path (VARKA-612). The others fuse at both widths: the
   extract has no check, and the range guard of dt * 1.5 is under its half-up divide, a form the
   refusal leaves fused until it is measured." It becomes "The three checked arms hold a check on
   the long lane, which the refusal below leaves to the row path (VARKA-612), and dt / 24, which
   divides by a long constant twice, is left there too (VARKA-710). The others fuse at both
   widths: the extract has no check, the range guard of dt * 1.5 and dt / 1.5 is under its
   half-up divide, a form the refusal leaves fused until it is measured, and dt / 2 divides
   once." (`refused`, a few lines down, is a different name; do not reuse it.)
8. `VarkaTimestampNtzFieldsBaselineBenchmark.java`: `static List<Section> sections()` becomes
   `sections(boolean declinesTwoLaneChecks)`; its javadoc, "Every section, in the order they run:
   each null density, then each form.", gains " {@code make_timestamp_ntz(d, tm)} is listed fused
   only where the session does not decline two-lane checks (VARKA-710)."; and the section's last
   argument `true` becomes `!declinesTwoLaneChecks`. In `runBenchmarkSuite`, after the loop that
   creates the views, add

        List<Section> sections = sections(
            VarkaSessionEmit.of(varka.sessionState().conf()).declineTwoLaneConditions());

   and both `for (Section s : sections())` become `for (Section s : sections)`; add
   `import org.apache.spark.sql.execution.VarkaSessionEmit;` between the imports of
   `org.apache.spark.sql.VarkaBenchmark` and `org.apache.spark.sql.internal.SQLConf`. In the class
   javadoc, "No section is listed today; each step lists the sections it fuses, so the same class
   and the same labels time the fused code." (`:62-63`) is false already, every section being
   listed: it becomes "Each step of VARKA-340 listed the sections it fused, and every section is
   listed, so the same class and the same labels time the fused code; under a session that
   declines two-lane checks {@code make_timestamp_ntz(d, tm)} is not (VARKA-710)."
9. `VarkaTimestampNtzFieldsBaselineQueriesSuite.scala`: its calls at `:153` and `:212` become
   `sections(false)`, and the one inside `forEachTwoLaneRefusal { declines =>` (`:180`) becomes
   `sections(declines)`; its comment "The listing holds with the two-lane condition refusal
   (VARKA-503) off ... and on, as the benchmark's 128-bit companion runs, so both are checked."
   (`:166-167`) gains "; the list differs by make_timestamp_ntz(d, tm) (VARKA-710)".
10. `VarkaTwoLaneDefault128Suite.java`: in `checksTableSql`, add a date column and its null copy:
    `date_from_unix_date(cast(pmod(hash(id, 10), 20000) as int)) as d` in the inner select (after
    `as ntz`, with a comma), `case when id %% 10 = 7 then null else d end as dn` after the `ntzn`
    line (with a comma on that line), and `d` in the outer select's first line, which becomes
    `select dt, dt2, dts, t, ntz, d,`. Its javadoc's column list gains "{@code d}, a date between
    1970 and 2024;" before "and {@code dtn}", and the null list becomes "{@code dtn}, {@code tn},
    {@code ntzn} and {@code dn}". Then, after `longLaneChecksDecline`, add a test in its form:

        @Test
        @DisplayName("a day-time quotient that divides twice and make_timestamp_ntz over a date "
            + "column are the row path's at the default, and CAST(time AS TIMESTAMP_NTZ) fuses")
        void measuredLongLaneFormsDecline() {

    with a comment saying why (the 128-bit run, VARKA-710; five fused entries against two
    declined keep the node under VARKA-613's rule), then `assumeTrue(varka != null, "not x86:
    the refusal does not apply");` and, for each `n` of `""` and `"n"`, the query

        "SELECT dt" + n + " / 24 AS a, make_timestamp_ntz(d" + n + ", t" + n + ") AS b, dt" + n
            + " / 1.5 AS c, dt" + n + " / 2 AS e, dt" + n + " * 1.5 AS f, CASE WHEN dt" + n
            + " > dt2 THEN dt" + n + " ELSE dt2 END AS g, t" + n + " + dts AS h"
            + " FROM two_lane_checks"

    run on both sessions with the sorted answers compared, and the node found, as the sibling
    does; then assert `partial.declines().keySet()` is `Set.of(0, 1)`,
    `partial.declines().get(0).reason()` is `VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON` and
    `partial.declines().get(1).reason()` is `VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON`;
    `partial.specs().get(k) instanceof VarkaOutputSpec.FusedOutput` for `k` from 2 to 6; the
    `EXPLAIN` (`FormattedMode$.MODULE$`) contains both reasons; and `numVarkaBatches` is
    positive. A second query in the same loop,

        "SELECT CAST(t" + n + " AS TIMESTAMP_NTZ) AS a, t" + n + " + dts AS b, CASE WHEN dt" + n
            + " > dt2 THEN dt" + n + " ELSE dt2 END AS c FROM two_lane_checks"

    is collected on the Varka session only (its answer reads the current date, risk 6) and
    asserts: one projection node; `partial.declines().isEmpty()`; `partial.specs().get(0)
    instanceof VarkaOutputSpec.FusedOutput`, the cast; `numVarkaBatches` positive; and an
    `EXPLAIN` that contains neither new reason. (Use the class's helpers `sorted` and
    `collectProjections`, as the sibling does.) The class javadoc's sentence on projections, "a
    boolean output over a decimal column (VARKA-596) and a checked day-time interval entry
    (VARKA-612)", becomes "a boolean output over a decimal column (VARKA-596), a checked day-time
    interval entry (VARKA-612), and a day-time quotient that divides twice and {@code
    make_timestamp_ntz} over a date column (VARKA-710)".
11. The plan: row 710 of `sql/varka/plans/m8/PLAN.md` opens with `**Filed**`; insert before it,
    after the row's `| 710 | `, the text: **Started** (<date>, 710a built on
    `varka-710a-two-lane-declines`, not pushed; `VARKA-710.md` 9.1), the state word in bold and
    the names in backticks as shown, then a space; the lead adds the pull request's number once
    it opens and "merged as #<n>" once it merges. In this file's section 9, replace the line "Empty until the parts land. ..." by
    "6.1's predictions are scored here one by one, part by part." and add under it a heading
    `### 9.1 Part 710a`, saying what was built, each command's result, 6.1's prediction 6 scored
    (the added time is the sum of the new tests' durations in the `testOnly` logs of commands 3
    and 4, `- <test name> (<n> milliseconds)`), and anything that went differently.

Hand-kept lists (rules 4 and 8): the prose that lists what the refusal declines is step 4, and in
the two benchmark classes and the queries suite every passage that names "the checked three" or
what fuses is in steps 6 to 9 (the day-time class javadoc at `:33-36`, `:44-46`, `:60-61` and
`:75-77`, its `sections` javadoc at `:172-177`, the queries suite's comment at `:144-149`, the NTZ
class's `:62-63`). The tables of `ADDING_AN_EXPRESSION.md` and `ADDING_AN_OPTION.md` stay (no
expression, option or IR record is added, and the setting is not an emit option); `VarkaFamily`'s
descriptions and the docs' math paragraph stay (what fuses is the same at wide lanes);
`skips.tsv` stays (no test pins a default).

**The commands, in order.**

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `dev/varka_regen_generated.sh --all` (bare), exit status 0. With `--all` its first line says
   whether the JVM steps run: it must read `varka regen: running the JVM steps: ...`. A first line
   `varka regen: skipping the JVM steps: ...` (`dev/varka_regen_generated.sh:79`) means it found
   no input changed, and a line `skipping width_audit.json` means the wrong CPU: either is a stop.
   ("no JVM regeneration owed", `:132`, is printed second, after a skip; `m8/BUILD_SHEETS.md` 5,
   `:77`, looks for it on the first line, which a skip under `--all` never prints, and another
   pull request fixes that.) Then `git diff --stat` lists `sql/varka/width_audit.json`,
   `docs/sql-varka.md`, `sql/varka/plans/m8/results/VARKA-612-refused.txt`; in `width_audit.json`
   only the `128` entries of `dt / 24` and `make_timestamp_ntz(d, t)` move, each to a single
   `declined: ...` line with the new reason; in the census file two lines are added, `Day-time
   interval arithmetic` `dt / 24` and the time family's `make_timestamp_ntz(d, t)`, and its
   header reads `33 of 555`; in the docs the two rows' last cell reads `not emitted: <the
   reason>`. `coverage.json`, `emitted_bytes.json`, `types.tsv` and the casts files do not move.
   Anything else: stop.
3. `catalyst/testOnly *VarkaExpressionCompilerSuite *VarkaCoverageSuite *VarkaWidthAuditSuite
   *VarkaEmittedBytesSuite *VarkaTimestampNtzCastSuite *VarkaEmitterIntervalCastSuite`: no failed
   test. (`VarkaWidthAuditSuite` and `VarkaCoverageSuite` pass only after command 2.)
4. `sql/testOnly *VarkaDayTimeIntervalBaselineQueriesSuite
   *VarkaTimestampNtzFieldsBaselineQueriesSuite *VarkaTwoLaneDefault128Suite
   *VarkaPartialDeclineSuite`: no failed test. `VarkaTwoLaneDefault128Suite` runs its tests in a
   child JVM and cancels off x86; a canceled run is a failed step.
5. The planted checks, each reverted with `git checkout --` of its file before the next: in step
   2's block replace `Long.bitCount(fraction[1]) > 1` by `fraction[1] > 1`; `catalyst/testOnly
   *VarkaExpressionCompilerSuite -- -z "a day-time quotient by a divisor"` must fail in the
   `fused` loop, its first failure naming the quotient by 2 (the power of two it now declines).
   Then in step 3's block replace `!(date instanceof Literal)` by `true`: the same test must fail
   on the literal-date line.
6. `dev/varka_bg.sh start gate -- dev/varka_ops/pre-pr-slot.sh <worktree>`, waited on as above:
   `pre-pr: passed on <sha>`.

Stop at the local commit (title above, a body, one trailer `Generated-by: <tool> (<model>)`, nothing
else, whatever a session reminder says; `python3 dev/varka_msg_check.py commit <file>` checks it)
and report the branch, the commit, each command's result and the size count. The lead reviews,
opens the pull request, and gets the owner's merge.

**Stop rules,** beside `m8/BUILD_SHEETS.md` section 8's: a B0 line that does not print what it says;
command 2 skipping its JVM steps or moving a file or a row that it does not name; a test failing
that the steps do not name; the two queries suites listing a section other than as 3.3 says; a
size count over 360.

**Done when** merged with a green Build and option matrix: both reasons appear at the two-lane
admission and only there, and `dt / 2` fuses at both; `CAST(tm AS TIMESTAMP_NTZ)` fuses at both
widths (the session test); and `dev/varka_regen_generated.sh --all` has regenerated the census,
the width audit and the docs.

**Not here.** The runner reruns (710b, which is also row 612's second 128-bit run), the second
pull request for `dt / 1.5` or `dt / 2` (710c), and row 709's `CAST(ntz AS TIME(3))`.

### 8.2 Part 710b, the reruns (the lead's, on the owner's word)

- **Branch:** `varka-710b-reruns`, from `origin/master` after 710a merged.

After 710a merges: the three dispatches of 6 on master. The day-time 128-bit dispatch is row 612's
second 128-bit run, the one `VARKA-612.md` 9.6 keeps for its step 3, so no separate run is made
for row 612. Land each run's file in the runner-named results file with its provenance (the whole
file for the day-time class at both widths, since its section list changed, as 9.6 of row 612
did; `dev/varka_bench_sections.py restore`, whose header describes it, for the NTZ file), and check
`dev/varka_quote_check.py`. Read and score 6.1's predictions 1 to 5: `dt / 24` and
`make_timestamp_ntz(d, tm)` at 1.0X within 20% at both densities (the done-when); `dt / 1.5` and
`dt / 2`, their first readings at both widths; and, in `VARKA-612.md` 9, step 3 of row 612 by the
minimums of its two 128-bit runs. A results-only pull request, merged by the lead once green. If
`dt / 1.5` reads past 20% slower by best time at either density, or `dt / 2` does, 710c.

### 8.3 Part 710c, a decline that 710b's readings ask for (only if 710b says so)

A second code pull request, `varka-710c-divide-decline`, on the lead's word. Its sheet is 8.1's
steps 2 and 5 to 7, small. *29 November 2026: its first form below is done in 710a, on the
owner's decision (option a', 3.1), made by the lead after 710a's review; 710c is now only its
second form, built if `dt / 2` loses.*

1. Done in 710a. If `dt / 1.5` lost: in 3.1's block the condition `!(l.value() instanceof Decimal)` goes, so a
   decimal divisor whose fraction's denominator is not a power of two declines too, with the same
   constant, whose text loses "integral" (a decimal `2.0`, `1 / 2`, stays fused as `dt / 2` does).
   Step 5's `dt / 1.5` moves to the declined list; step 10's entry 2 joins the declined ones.
2. If `dt / 2` lost: the condition `Long.bitCount(fraction[1]) > 1` becomes `fraction[1] > 1`,
   every integral divisor above 1, the row's wording; the reason drops "that is not a power of
   two". Step 5's `dt / 2` and `dt / -1024` move to the declined list; step 10's entry 3 joins
   the declined ones (then four declined against three fused, so the test adds a fused entry to
   stay under VARKA-613's rule).
3. Either way: the comment says which reading put the form in;
   `VarkaDayTimeIntervalBaselineBenchmark` lists the section as `checked`, and the queries
   suite's `declined` list gains it;
   `dev/varka_regen_generated.sh --all` moves `width_audit.json`, the docs and the census file
   for each newly declined row; and a further 128-bit dispatch of the day-time class by the lead
   reads the form at 1.0X.

## 9. Outcome

6.1's predictions are scored here one by one, part by part.

### 9.1 Part 710a

Built on `varka-710a-two-lane-declines` from `origin/master` `e5aed800d9c`, merged as #1882 (`6cc1a91dd66`). Both new
reasons (`TWO_LANE_DAY_TIME_DIVIDE_REASON`, `TWO_LANE_NTZ_MAKE_REASON`) are in `VarkaKernelPlan`;
`dayTimeDivide` declines an integral divisor that is not a power of two and `makeTimestampNtz` a
date that is not a literal, both only where `declinesTwoLaneChecks` holds. The day-time baseline
class lists `dt / 24` with the checked arms and gains the sections `dt / 1.5` and `dt / 2`; the
NTZ class takes `sections(boolean)`; the session suite gains a date column and the test of 5.

Results: `catalyst/Test/compile` and `sql/Test/compile` succeeded. `dev/varka_regen_generated.sh
--all` ran its JVM steps and moved exactly `sql/varka/width_audit.json` (the `128` entries of
`dt / 24` and `make_timestamp_ntz(d, t)`, each now one `declined:` line), `docs/sql-varka.md` (the
two rows' last cell reads `not emitted`) and `VARKA-612-refused.txt` (two rows added, `33 of 555`).
Command 3 passed 249 tests, none failed, 6 canceled (their opt-in sweeps and audits); command 4
passed 19, none canceled. Both planted faults failed the new test as 8.1 says: `fraction[1] > 1`
named `dt / 2`, and `true` in place of `!(date instanceof Literal)` failed on the literal-date line.

Prediction 6, the added test time: the new catalyst test took 18 milliseconds; the session test
is one of six tests of a JUnit class that reports only the class's total, so its own share is
not printed, and the whole class, six tests, ran in under the 20 seconds predicted.

*After the review, by the lead, on the owner's decision of 29 November 2026 (option a', 3.1):* the
builder's block exempted every decimal divisor, as the sheet said; the lead dropped that exemption,
so `dt / 24.0`, `dt / 1.5` and `dt / 2.5` decline with `dt / 24` and `dt / 2.0` fuses with `dt / 2`
(710c's first form, 8.3). The reason constant and the prose that listed the form no longer say
"integral"; the catalyst test gained `dt / 24.0`, `dt / 2.5`, `dt / 2.0`, `dt / -4.00` and `dt /
0.5`, the last keeping its under-one decline (3.1); the session test declines entries 0 to 2, four
fused against three; the day-time baseline lists `dt / 1.5` as `NONE` under the refusal. The lead
merged `origin/master` `f94022593fa`, taking master's side of row 612's generated census in its one
conflict, and `dev/varka_regen_generated.sh --all` moved `width_audit.json` (the `128` entry of `dt
/ 1.5`, now one `declined:` line, and `dt / 24`'s reworded), `docs/sql-varka.md` (the `dt / 1.5` and
`dt / 24` rows) and the census (`34 of 557`, three VARKA-710 rows). Commands 1, 3 and 4 then passed:
249 catalyst tests with 6 opt-in cancels, 19 sql tests. Two planted faults, each made in a
copy-restored file, failed the new catalyst test in its declined loop: `Long.bitCount(fraction[1]) >
2` first at `dt / 24`, and the decimal exemption restored at `dt / 24.0`. The review's fixes
(comments, a `dividesTwice` class in the day-time baseline, 3.4's two unmeasured forms) were
rechecked by the new catalyst test, the day-time queries suite and `VarkaTwoLaneDefault128Suite`,
all passing.

### 9.2 Part 710b, the reruns

*7 December 2026.* The three readings are committed on master. Their provenance files name an AMD
EPYC 7763 and Zulu 25.0.5.1+2-LTS, and their datapath control reads 2.00 or 2.01 for 256:128, so
the two widths behaved:

| results file | width | run |
|---|---|---|
| `VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` | 256 | 47886483784 |
| `VarkaTimestampNtzFieldsBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` | 128 | 47877730491 |
| `VarkaDayTimeIntervalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` | 128 | 47919956812 |

The two 128-bit files name `extra-java-options=-XX:MaxVectorSize=16`; the 256-bit file names none.
The two runs of the first two files are merged as #2006 and the day-time 128-bit run as #2009. The
last is row 612's second 128-bit run, whose step 3 is scored in `VARKA-612.md` 9.7. The committed
files these replace came from run 46055735411 (the day-time 256-bit file), run 46137364599 (the
NTZ 128-bit file) and run 46141665054 (the day-time 128-bit file). Every ratio below is the row
path's best time over the varka on arm's, the direction sections 1 and 6 use.

**Prediction 1, `dt / 24` and `make_timestamp_ntz(d, tm)` at 1.0X within 0.9X to 1.1X at both
densities: right.** `dt / 24` reads 1.00x without nulls (92 / 92 ms) and 1.01x with one row in ten
null (93 / 92 ms) in the day-time 128-bit file; `make_timestamp_ntz(d, tm)` reads 0.99x (193 / 194
ms) and 1.00x (171 / 171 ms) in the NTZ file. Both arms run the row path, as the declines leave
them, so the ratios are the runs' noise.

**Prediction 2, `dt / 1.5` at 1.0X within the same band: right.** It reads 1.03x (654 / 633 ms)
and 0.98x (598 / 609 ms) in the day-time 128-bit file. Its 128-bit row path is about seven times
the other sections', a property of the decimal divisor, and the same on both arms.

**Prediction 3, `dt / 2` at 0.8X or better at both densities: right.** It reads 1.12x (86 / 77 ms)
and 1.24x (89 / 72 ms) in the same file. As far as one run says, the pattern of 2 holds: a
quotient that divides by one long constant does not lose, so `Long.bitCount(fraction[1]) > 1`
stays as 3.1 chose it. Both readings clear the 0.8X bar by 0.32X and 0.44X, so the row's decision
does not turn on this run's noise; as a general tie the numbers would want a second run before
they were quoted (the 1.3x rule of `.agents/measurements.md`).

**Prediction 4: the two new sections win at 256 bits, held; its under-15% clause failed as
written, through no part of 710.** `dt / 1.5` reads 31.05X without nulls (683 / 22 ms) and 30.35X
with nulls (607 / 20 ms), and `dt / 2` 4.50X (81 / 18 ms) and 5.06X (81 / 16 ms), against the 2X
asked. Every shared section's class is unchanged from the committed 256-bit file (run
46055735411): the new header lists ten sections fused in each density, the two new ones among
them (the committed file's eight plus `dt / 1.5` and `dt / 2`), and `dt / 24`, `dt * 1.5`, the
`CASE WHEN` blend and `extract(DAY FROM dt)` are among the shared eight. The two forms
declined at two lanes keep their 256-bit wins: `dt / 24` reads 3.91x (86 / 22 ms) and 4.67x
(84 / 18 ms) in the new day-time file, and `make_timestamp_ntz(d, tm)` 10.71x (182 / 17 ms) and
11.47x (172 / 15 ms) in the committed NTZ 256-bit file (run 46055743205). The clause is read on
the varka arm, and the moves there are not all under 15%: the four-extract blend (row 613's part
613b) reads 0.98x against 0.69x without nulls and 0.98x against 0.74x with them, -30.6% at both
densities, and `extract(DAY FROM dt)` with nulls moves -17.6%; `dt * 3` and `extract(DAY FROM
dt)` without nulls sit exactly at -15.0%. The row path itself moves by up to -16.4% (`filter
extract(HOUR FROM dt) >= 12` with nulls), so 15% sits inside this pair's noise on either arm. Row
613's part 613b (#1880) merged between the two files, so the blend's move is its own; the
declines cannot fire at four lanes, where
`declinesTwoLaneChecks` is false. The clause is recorded failed as written; the class control it
shares holds.

**Prediction 5: the cast clause held; the under-15% clause failed as written, through rows 613
and 709 and the pair's noise.** `CAST(tm AS TIMESTAMP_NTZ)` still fuses and reads 1.25x without
nulls (130 / 104 ms) and 0.99x with nulls (141 / 142 ms) in the NTZ 128-bit file, within a pair's
14% of the predicted 1.17x and 0.93x. Every shared section other than the four forms predictions
1 to 3 name is within 15% of its committed file on the varka arm, with three exceptions; the four
are left out because 710 set their class by design (three declined, `dt / 2` new). The three:
the four-extract blend moves -48.1% without nulls and -45.9% with them on the day-time file (row
613's part 613b, as in prediction 4); `CAST(ntz AS TIME(3))` moves -32.3% and -27.9% on the NTZ
file, which is row 709's decline (`8fb1dce559e`, merged before the runs); and `CAST(dt AS
INTERVAL HOUR)` without nulls moves +18.2% on an arm that does not fuse at 128 bits. The pair's
own noise reaches the bar too: the row path of `dt * 1.5` moves from 128 to 151 ms (+18.0%). None
of these three is 710's: 710's declines reach `dt / 24`, `dt / 1.5` and `make_timestamp_ntz(d, tm)`
only.

**The control claim the 256-bit run exists for: the two declines moved no 256-bit section.** The
256-bit header lists the same sections fused as the committed file does, `dt / 24` among them;
both declines are gated on `declinesTwoLaneChecks`, false on a host with four long lanes. The time
moves are row 613's and the pair's noise, not the declines'. No new 256-bit NTZ run was made: its
class lists `make_timestamp_ntz(d, tm)` fused wherever the session does not decline two-lane
checks, so the committed 256-bit NTZ file stays right. At 128 bits the day-time header still lists
`dt * 1.5`, `extract(DAY FROM dt)` and the `CASE WHEN` blend fused, and the NTZ header lists ten
of the twelve sections other than `make_timestamp_ntz(d, tm)` fused; the other two,
`CAST(ntz AS TIME(3))` at both densities, are `NONE` through row 709's decline, not 710's.
`make_timestamp_ntz(d, tm)` itself is `NONE`, which is 710's.

**710c: not built.** 8.2 and 8.3 build it if `dt / 1.5` reads past 20% slower at either density
or `dt / 2` reads under 0.8X. `dt / 1.5` is declined already and reads 1.03x and 0.98x, and
`dt / 2` reads 1.12x and 1.24x, so neither form meets the condition; 710c's first form is in
710a (3.1) and its second, every integral divisor above 1, has no reading that asks for it.

The row's Filed text now spells the fraction `abs(k)` where 3.1 writes `|k|`: the literal pipes
were splitting its table row into extra cells, and this sentence is the correction.

## 10. Questions for the owner

1. **Which integral divisors decline: all above 1, or only those that are not a power of two.**
   *Answered by the owner on 29 November 2026, option a':* every literal divisor, integral or
   decimal, whose reciprocal's denominator is not a power of two declines, so `dt / 24`,
   `dt / 24.0`, `dt / 1.5` and `dt / 2.5` decline and `dt / 2`, `dt / 2.0` and `dt / -1024` stay
   fused; the rule does not depend on how the literal is spelled (3.1). That takes 710c's first
   form into 710a; its second form, every integral divisor above 1, waits for 710b's `dt / 2`.
   *First answered by the lead, the default then:* only those
   that are not a power of two, which divide by a long constant twice, and 710a adds the section
   `dt / 2` so that 710b measures one that divides once. The row words it as every integral
   divisor; but only `dt / 24` was measured, the form that divides once (`dt * 1.5`) holds 0.93x
   and 0.89x, and `hostRefusal`'s rule is that "this refusal follows the measured losses"
   (`VarkaKernelPlan.java:362-364`). If the owner wants the row's wording, it is 710c's second
   form, about ten lines, with or without 710b's number.
2. **`dt / 1.5`'s threshold.** The row's 20% (by best time, at either density) is applied as
   written, and to `dt / 2` too. Recommended: keep it. It differs from the 1.3x that states one
   run's loss, because the row follows row 612's step 3, so a form between 1.2x and 1.3x slower
   declines on a number that one run does not establish; 710b may then ask for a second run
   first. The owner's call whether a result in that band declines.
3. **The reasons name the measured pattern, not a node.** Recommended: as 3.1 and 3.2 have them,
   "divides by a long constant twice" and "guards the date's range on the long lane", the pattern
   the width audit and the two 128-bit files show (2), with no cause. The node that costs the time
   is row 709's question: its first step reads the 128-bit assembly of `CAST(ntz AS TIME(3))`
   (`dev/varka_emit.sh ... --asm --width=16`), a form whose loss carries the same second long
   divide. Whichever of rows 709 and 710 lands second reads the other's finding, so if row 709
   names the node first, its finding reaches these reasons through 710c or a follow-up, and if
   this row lands first, row 709 starts from section 2 and 710b's `dt / 2`. No `--asm` read is
   made in this row.
