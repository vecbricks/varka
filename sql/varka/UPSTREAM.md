# Upstream behaviours Varka depends on or works around

Varka's answers and tests rest on facts of Apache Spark and of the JDK that a new version can
change. Each entry below says what upstream does, which Varka code leans on it, the test that
pins it, and what to do when it changes. **Read this before a sync of apache/spark and before a
change of JDK.** A *pin* is a test that fails when the upstream behaviour changes; a test that
only holds Varka's workaround in place is not one.

Still to come, with the rows that build their tests: what row 699's storage adds to entry 8, and
item 50 (SPARK-57853, if taken).

`dev/varka_lint.py` (rule `upstream-register`) checks that every file, class and test case named
here exists. It reads these forms, so keep to them: a path in backticks starts at the repository
root; a bare capitalised name in backticks is a Scala or Java class declared in this repository
(write JDK names in full, such as `java.lang.ArithmeticException`); a test case is written as
the suite's name in backticks, the word case, and the case's whole name in double quotes.

## 1. Spark's cache leaves NaN out of a cached batch's statistics (SPARK-58482)

* **Upstream.** A batch whose only value is NaN records an empty range, so a predicate that NaN
  passes, such as `NOT (x < 1.5D)`, prunes the batch and its rows are lost, on Spark's row
  engine and on Varka alike.
* **Version.** JIRA lists 4.0.0 as affected. On 26 December 2026 the issue is open, and so is
  the fix, apache/spark#57701.
* **Issue.** https://issues.apache.org/jira/browse/SPARK-58482
* **Varka depends on it** in tests only: they turn the pruning off so that a kernel sees the NaN
  rows. `VarkaFloatingLaneSuite` (`checkFused` and its filter tests), `VarkaSparkDifferential`
  and `VarkaCoverageDifferentialSuite` (`withFloatingPruningOff`).
* **Pin.** `VarkaFloatingLaneSuite` case "Spark's cache still prunes a batch of NaN from a
  filter NaN passes (SPARK-58482), the behaviour the floating suites turn the cache's pruning
  off for". `VarkaSparkFuzzSuite` case "a NaN pivot row whose batch Spark's cache prunes on both
  sides is reported as missing (SPARK-58482), not passed as two engines agreeing" also fails on
  a fix, since it expects the pivot row to be missing with the pruning on.
* **When upstream changes it.** Both cases fail. Remove the pruning-off wraps in the three test
  classes above and the two cases, and keep the fuzzer's pivot check, which other faults need.

## 2. A hot exact-arithmetic overflow loses its message (HotSpot)

* **Upstream.** Once a `java.lang.Math.addExact` site, or another of the exact-arithmetic methods, has
  trapped often enough, C2 throws a preallocated `java.lang.ArithmeticException` with no message
  and no stack trace, under `-XX:+OmitStackTraceInFastThrow`, the default.
* **Version.** Seen on JDK 25, the JDK this repository builds with. Where it began is not
  traced.
* **Issue.** None: it is a flag's designed behaviour.
* **Varka depends on it** in tests, which take a missing message as equal to any:
  `VarkaMaybeThrows` (`sameError`), `VarkaExpressionHarness`, `VarkaAnsiForm`,
  `VarkaSuiteCheck` and `VarkaFilterRaiseOrderSuite`. The sql tests' JVM turns the flag off.
* **Pin.** `VarkaUpstreamPinsSuite` case "a hot Math.addExact overflow loses its message under
  OmitStackTraceInFastThrow, which VarkaMaybeThrows, VarkaExpressionHarness, VarkaAnsiForm and
  VarkaFilterRaiseOrderSuite accept". It runs in its own JVM with the flag on, and is skipped,
  not failed, where C2 does not run.
* **When upstream changes it.** The case fails. Drop the allowance in the classes above, the
  case of `VarkaFilterRaiseOrderSuite` that tests it, and then the pin.

## 3. C2 miscompiles a mask round trip without AVX-512 (JDK-8378968)

* **Upstream.** The Vector API's `fromLong(s, m.toLong())` round trip of a mask, compiled by C2
  on x86 below AVX-512, gives a mask a select reads as false on every true lane: a wrong answer,
  with no error.
* **Version.** JBS lists JDK 20 as affected and JDK 27 as the fix version, and on 26 December
  2026 shows no backport to JDK 25.
* **Issue.** https://bugs.openjdk.org/browse/JDK-8378968
* **Varka depends on it** in the emitter: `VarkaVectorWalk` ANDs every word it hands `fromLong`
  with `VarkaMaskGuard` (`ones | OPEN`), which C2 cannot fold where `OPEN` is zero.
* **Pin.** None, by the owner's decision of 26 December 2026: a test of the miscompile would
  depend on the compiler's timing, and the check is the manual one below. What holds the workaround, and passes
  on a fixed JDK too, is `VarkaMaskOfWordSuite` (no emitted kernel hands `fromLong` an unguarded
  round trip) and `VarkaAvx2SelectSuite` (the shrunk failing shapes, under `-XX:UseAVX=2`).
* **When upstream changes it.** Nothing turns red, so **at each JDK upgrade, check by hand**: item
  114 of `sql/varka/plans/m10/SCOPE.md` runs
  `sql/varka/plans/m8/results/VARKA-396/Fold396.java` and the shrunk case with the guard off on
  the new JDK. If they pass, open the guard for that JDK (`VarkaMaskGuard.openFor`).

## 4. Spark casts the operands of division and the math functions to double

* **Upstream.** Where `/` would be neither a double nor a decimal, the analyzer's
  `DivisionTypeCoercion` casts both numeric or null operands to double, so two integral operands
  are divided as doubles. The math functions (`UnaryMathExpression` and its
  binary kin) declare double inputs, so an operand of another type reaches them under a cast.
* **Version.** The behaviour of the Spark this repository holds (5.0.0-SNAPSHOT). Where it
  began is not traced.
* **Issue.** None: it is Spark's type coercion by design.
* **Varka depends on it** in the compiler: `VarkaFloatingCompiler` and `VarkaMathCompiler` take
  only an operand on the double lane and decline any other, and `VarkaFloatingCastCompiler`
  lowers the cast.
* **Pin.** `VarkaCoverageSuite` case "every documented expression compiles to a fused kernel"
  (its rows such as `s1 / i`, `x / i` and `sqrt(i)`) and `VarkaMathCompilerSuite` case "the built
  functions fuse, with the contract off and on" (`sin(i)`, `exp(i)`). If Spark gave one of these
  its integral operand with no cast, the compiler would decline it and the case would fail.
  Neither case looks for the cast itself.
* **When upstream changes it.** Read the new analyzed form and either lower the operand's own
  type in the family named above, with Spark's rounding, or let the row decline and say so in
  `sql/varka/coverage.json`'s source table, `VarkaCoverageSuite`.

## 5. An interval error keeps its query context (SPARK-61352)

* **Upstream.** An interval division raises with its `== SQL ==` block also where an executor
  builds the projection from a deserialized copy of the expression. Before, the copy lost it.
* **Version.** JIRA lists the fix in 4.2.2, 4.3.1 and 4.4.0; this repository holds it (commit
  `8621489fe80`).
* **Issue.** https://issues.apache.org/jira/browse/SPARK-61352
* **Varka depends on it** in the fused `ym / x` and `dt / x` by a floating divisor
  (`floatingQuotient` in `VarkaIntervalCompiler`): a zero divisor declines the batch, and the
  fallback, compiled on the executor, must raise with the query's context. So must that of
  `make_ym_interval` over int columns (`makeInterval` there) and of `make_dt_interval`
  (`makeDayTime`). So must that of `ym / -1`, `dt / -1` and `dt / k` for a decimal `k` under one
  (`negatedQuotient` and `dayTimeDivide`), whose batch declines where the quotient leaves the type.
* **Pin.** `VarkaFloatingLaneSuite` case "ym / x by a zero divisor raises
  INTERVAL_DIVIDED_BY_ZERO with the query's context, and past the int Guava's error, as the row
  engine does", and `VarkaFloatingLaneSuite` case "dt / x by a zero divisor raises
  INTERVAL_DIVIDED_BY_ZERO with the query's context, and past the long
  INTERVAL_ARITHMETIC_OVERFLOW, as the row engine does (VARKA-342, 342f)", and
  `VarkaYmDivideSuite` case "make_ym_interval over int columns raises
  INTERVAL_ARITHMETIC_OVERFLOW with the query's context, as the row engine does, after the kernel
  declines its batch", and its twin for `make_dt_interval` over an int column,
  and `VarkaYmDivideSuite` case "ym / -1 raises INTERVAL_ARITHMETIC_OVERFLOW with the query's
  context, as the row engine does, alone, beside a fused entry and under a cast", and
  `VarkaYmDivideSuite` case "a residual ym / 0 beside a fused entry raises
  INTERVAL_DIVIDED_BY_ZERO with the query's context, as the row engine does", and
  `VarkaDayTimeArithmeticSuite` case "dt / -1 and dt by a decimal under one raise
  INTERVAL_ARITHMETIC_OVERFLOW with the query's context, as the row engine does, after the kernel
  declines its batch". Each requires `== SQL` in the error of the fallback and compares it with
  Spark's.
* **When upstream changes it.** The cases fail. The fused forms then raise an error that is
  not Spark's: decline them until the context is kept again.

## 6. Special datetime strings cast to nanosecond timestamps (SPARK-61538)

* **Upstream.** A foldable cast of `epoch`, `now`, `today`, `tomorrow` or `yesterday` to a
  nanosecond timestamp type is replaced by its value, as for the microsecond types.
* **Version.** JIRA lists the fix in 4.4.0 and 4.5.0; this repository holds it (commit
  `9cfdfbd4603`).
* **Issue.** https://issues.apache.org/jira/browse/SPARK-61538
* **Varka depends on it** nowhere: no shape it fuses holds a cast from a string, which declines by
  name. A special string reaches a kernel as the literal upstream made of it.
* **Pin.** None in Varka. Upstream's `TimestampNanosSpecialValuesSuiteBase` case
  "SPARK-61538: foldable casts of special strings equal the micro value" checks the behaviour.
* **When upstream changes it.** Nothing in Varka changes: `VarkaNanosCompilerSuite.stringsAreOut`
  holds the cast itself to decline.

## 7. Every zone of the JDK's time-zone data fits a sorted array of changes

* **Upstream.** `java.time.zone.ZoneRules` allows more than the JDK's data uses: yearly rules out
  of order, a change that falls in another year than the one it is read for, a gap or an overlap
  that shares local times with the next one. No zone of the JDK's data has one of these.
* **Version.** The time-zone data of the running JDK, which an update of the JDK replaces.
* **Issue.** None: it is a property of the data.
* **Varka depends on it** in `VarkaChronoZoneChanges`, which lays a zone out as one ascending array,
  compares itself with `java.time` when it is built, and is not served if it differs.
  `VarkaChronoZone` then has no data for the zone.
* **Pin.** `VarkaChronoZoneChangesSuite` case "every set of rules of this JVM builds and equals
  java.time", and `VarkaChronoZoneSuite` case "every zone id of the JVM, each short id and each
  spelling Spark accepts is served".
* **When upstream changes it.** Both cases fail and name the zone. Its queries stay right, since a
  zone with no data runs on Spark's row path. Read the reason that the entry's `check()` gives, and
  decide whether the layout is to hold such rules.

## 8. The Arrow cache's bounds of a timestamp or date column hold every live value

* **Upstream.** `ArrowCachedBatch` keeps five statistics a column, in the order lower bound, upper
  bound, null count, row count and size. For `TIMESTAMP` and `TIMESTAMP_NTZ` the bounds are the
  least and the greatest live value, in microseconds and not rounded, and for `DATE` the least and
  the greatest day, as ints, from both of the cache's writers. Spark reads them only to skip
  batches, where a looser bound would be right too.
* **Version.** The behaviour of the Spark this repository holds (5.0.0-SNAPSHOT).
* **Issue.** None: it is how the cache computes them.
* **Varka depends on it** in `VarkaRangedArrowColumnVector`, which reads the row by position, and
  `VarkaColumnRange`, which hands the bounds to the time zone kernels in place of a pass. A bound
  that left out a live value would be a wrong answer that nothing reports.
* **Pin.** `VarkaCachedRangeSuite` case "a column written from rows carries each batch's own range"
  and `VarkaCachedRangeSuite` case "a column written from columnar batches carries each batch's own
  range", and for `DATE` `VarkaCachedRangeSuite` case "a DATE column carries each batch's own
  range, from either writer". With the memory sanitizer on, every batch of every suite is compared
  too.
* **When upstream changes it.** These cases fail. Set the default of
  `spark.sql.codegen.varka.cachedRange.enabled` to false until the reader follows the new row.

## 9. The nanosecond timestamps are a preview behind a flag (SPARK-56822)

* **Upstream.** `TIMESTAMP_NTZ(p)` and `TIMESTAMP_LTZ(p)` with `p` from 7 to 9 exist only while
  `spark.sql.timestampNanosTypes.enabled` is on, which it is under tests and not in production.
  The preview may change in any release.
* **Version.** The flag's definition says 4.3.0.
* **Issue.** https://issues.apache.org/jira/browse/SPARK-56822
* **Varka depends on it** in the type registry, `VarkaTypes`, whose two nanosecond entries say how
  a kernel reads the types, in `VarkaInputVectors`, which reads the struct Spark's cache writes for
  them, recognised by `ArrowUtils.isTimestampNanosStructField`, and in the census, `dev/varka_census.py`: its types `NS`, and `PRECISION` and
  `reads_precision`, which list where Spark's answer depends on `p`.
* **Pin.** `VarkaNanosAdmissionSuite` case "the flag and ANSI are the ones this suite sets, and a
  broken call is no answer" for the flag, and `VarkaTimestampNanosSuite` for the struct: its forms
  fuse only where a batch of the cache is admitted. The two lists have no pin.
* **When upstream changes it.** The case fails if the flag goes or changes its meaning: set the
  types up as Spark then does. **After each sync, check the two lists by hand** with the three
  commands of `sql/varka/plans/m9/VARKA-660.md` 4.4, "The upkeep of the list".

## 10. Spark does not narrow a nanosecond timestamp to fit a function (SPARK-60335)

* **Upstream.** A function with no nanosecond support rejects such an argument in the analyzer.
  Before, the argument was cast to microseconds without a word. Which functions have the support
  moves from release to release.
* **Version.** This repository holds it (commit `ec58b58440a`).
* **Issue.** https://issues.apache.org/jira/browse/SPARK-60335
* **Varka depends on it** in the census: `sql/varka/plans/m9/nanos_admission.tsv` holds Spark's
  answer for each entry, and `dev/varka_census.py` admits the two types from it.
* **Pin.** `VarkaNanosAdmissionSuite` case "nanos_admission.tsv is Spark's answer for every entry
  the census asks".
* **When upstream changes it.** The case fails and names the entries. Follow
  `sql/varka/skills/working-in-this-repo.md`, "Spark's nanosecond surface is asked, not listed".

## 11. C2 does not compile Long.compress and Long.expand to an instruction (JDK-8350896)

* **Upstream.** C2 could give `java.lang.Long.compress` a wrong type and so a wrong answer. The
  update release turns the intrinsics of `compress` and `expand` off, for `int` and `long`, on every
  CPU. The answers are right, and each call is a loop of six rounds in Java where it was one
  instruction (`PEXT`, `PDEP`).
* **Version.** Off in 25.0.5.1 (commit `86b58b61cf` of the JDK 25 update tree); on in 25.0.5 and
  before, and in the main line, which has the real fix.
* **Issue.** https://bugs.openjdk.org/browse/JDK-8350896
* **Varka depends on it** for speed alone. `SelectionVectorOps` calls `compress` at most once for 64
  rows of a column with a kept null (`sql/varka/plans/m9/VARKA-870.md` 9.1). `VarkaVectorWalk`
  (`emitShuffleFreeCheck`) calls `expand` twice a lane group for a 64-bit decimal column with nulls,
  only under the emit option `decimalCheckShuffleFree`, which is off by default.
* **Pin.** None: only a time shows it.
* **When upstream changes it.** Nothing turns red and nothing has to change. Do not put either call
  in a loop over lane groups until every JDK 25 in use has the intrinsic.

## 12. Java prints a double as its shortest decimal

* **Upstream.** `java.lang.Double.toString`, and so `java.math.BigDecimal.valueOf(double)`, gives the
  shortest decimal that reads back as the double. Spark's `time_from_seconds` rounds that decimal to
  a microsecond (SPARK-61087).
* **Version.** The documented rule of JDK 25, which Varka runs on.
* **Issue.** None. The rule is in the documentation of `java.lang.Double.toString`.
* **Varka depends on it** in `VarkaTimeCompiler` (`timeFromFloatingSeconds`), which never builds the
  decimal: it compares the double with the one nearest to a half microsecond, which is the same
  test because a shortest decimal on that double is the half itself
  (`sql/varka/plans/m9/VARKA-911.md` 3).
* **Pin.** `VarkaFloatingLaneSuite` case "time_from_seconds one ulp each side of a half microsecond is
  Spark's, and no batch of them goes to the row engine (VARKA-911)".
* **When upstream changes it.** The case fails where Spark's answer moved. Decline the form, or
  restate the claim for the new decimal.

## 13. Spark turns a comparison of `year` with a literal into a range of days (SPARK-62680)

* **Upstream.** A new optimizer rule replaces `year(d) = 2021` by `d >= DATE'2021-01-01' AND d <
  DATE'2022-01-01'`, and `<`, `<=`, `>`, `>=` likewise, in every operator, for years 1 to 9998. It
  leaves `IN` with several years (SPARK-62689), `<=>` and `=` over a computed day.
* **Version.** Merged on 1 January 2027 (commit `4b58c05715c`, apache/spark#61204). This repository
  does not hold it yet: the next sync brings it.
* **Issue.** https://issues.apache.org/jira/browse/SPARK-62680
* **Varka depends on it** in tests. Every suite under `sql/core/src/test` and
  `sql/catalyst/src/test` was searched on 2 January 2027 for a year beside a constant, with
  milestone 9's batches 7 to 9 in `master`. Its batch 10 (`8fd1ca0bd81`, not merged then) adds none.
  Nothing was run. In the table "fails" and "says less" are from reading. The replacements use the
  month, which no rule of Spark rewrites. `year(d) IN (...)` is no replacement: SPARK-62689 will
  take it, and it holds `year(d)` once, where most of these tests need it twice.

| suite, and the condition to look for | after the rule | put in its place |
| :--- | :--- | :--- |
| `VarkaDifferentialSuite`: `year(d) > 2000 AND year(d) < 2030`, in the tests on Spark's subexpression elimination, over `varka_cse_arr` (three tests) | `year(d)` is no longer shared, so Spark's compiled filter does not take its elimination branch. The tests that expect `INVALID_ARRAY_INDEX` from it, or other code with the elimination on, **fail**; the others say less | `month(d) > 1 AND month(d) < 12`: every `d` there is in March. The comments that name `year(d)` too |
| the same suite: `year(d) > 2020 OR year(d) < 1990 OR make_date(..)`, over `varka_cse_and_nn` | says less: the OR no longer shares a costly expression that it always evaluates | `month(d) > 5 OR month(d) < 2 OR ..`: every `d` there is in June |
| the same suite: `(i < 2 OR year(d) > 2000)` with `year(d)` shared | says less: the two conjuncts share nothing | `(i < 2 OR month(d) > 1)` with `month(d)` |
| the same suite: `year(d) > 2000 AND (s = 'y' OR ..)` | passes; the fused conjunct is a compare of `d` | `month(d) > 1` |
| the same suite: `NOT (year(d) = 2021 AND i > 0)` and `year(d) > 2022`, over `varka_null_conjunct` | passes, but `!fusedThere.exists(_.contains("year"))` is then always true | `NOT (month(d) = 3 AND i > 0)`, `month(d) > 11`, and `"month"` in that check: the rows are of March and December |
| `VarkaFusedCountSuite`: `year(d) = 2021` over day 3000000 | says less: the range holds for that day, so the kernel answers and no row path counts. The count stays 2 | `month(d) = 3`: the two days of 2021 are in March, and day 3000000 is in September |
| `VarkaCoverageDifferentialSuite`: the six rows of `coverage.json` with `= 2021` | passes, but the session runs two compares, so the kernel of the row is not what is compared with Spark | keep the rows; add to `VarkaCoverageSuite` the same six with `month(..) = 1`, and `quarter(d) = 1 OR month(d) = 3` for the one with an `OR`. Some row of a fixture must pass each |

  * **Not touched**: `VarkaFarDaySuite` (`year(d) = 275760` is past 9998); every comparison of a
    year with a column (`VarkaDifferentialHarnessSuite`, `VarkaSparkFuzzSuite`); the suites that
    compile a tree without Spark's optimizer (`VarkaConjunctOrderSuite`,
    `VarkaExpressionCompilerSuite`, `VarkaCoverageSuite`, `VarkaEmitterMixedLaneSuite`); and
    `VarkaGoldenCorpusSuite`, which has the condition as text only. Spark's own suites come with the
    commit.
  * **Times.** `VarkaNeverSlowerBenchmark` times the six rows in a session, and the year filter of
    `Surface.java` in `sql/varka/bench` runs in one: after the sync both time two compares. Their
    older times are of another kernel, so no line that compares the two means anything.
* **Pin.** None yet. The sync that brings the rule adds one, or says here why not.
* **When upstream changes it.** At the sync, search again for a year beside a constant, since tests
  were added after this list, and change the suites as above. When SPARK-62689 comes, shorten the
  list of forms that are left in `sql/varka/plans/m12/PLAN.md` 2.12.
