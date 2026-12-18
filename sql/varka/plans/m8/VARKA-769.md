# VARKA-769: the fuzz suite's headroom under the test timeout

## 1. Where this came from

Row 769 of `PLAN.md`: `VarkaSparkFuzzSuite`'s main test (200 compositions, seed 20261008) took 534
to 993 s in the sql shard's runs and was cut by `SparkFunSuite`'s `failAfter(20 minutes)` on a slow
runner, which failed master's own run `48995800251` ("Varka suites: sql 3 of 3") on 12 December
2026. Row 744 had raised the suite's watchdog to twenty minutes, the same line again.

## 2. The admission check, done

The lead's view was that a fixed 20-minute cap meets a runtime that varies 2x with the runner,
and that an own JVM adds no headroom. Read from the code:

- `SparkFunSuite.test` (`core/.../SparkFunSuite.scala:42`) reads `spark.test.timeout` (default
  20) *when a test is registered* and wraps the body in `failAfter` of that many minutes. A suite
  cannot override it other than through that property.
- `VarkaTestWatchdog.test` wraps the body in `VarkaWatchdog.guard(watchdogMinutes)`, which the
  suite overrides (row 744). It interrupts at the cap and halts the JVM after a grace period.
- `VarkaOwnJvm` only moves the suite to a JVM of its own; the caps are the same two properties,
  and `dev/varka_scoped_suites.sh` runs own-JVM suites two at a time beside the two shared JVMs,
  so the suite would still share four cores. Confirmed: it adds no headroom.
- So both caps move together, and the choice is where. A scoped run that passes
  `-Dspark.test.timeout=40 -Dvarka.test.watchdog.minutes=40` widens every suite's hang detection
  from ten minutes to forty. The suite raising its own caps leaves the other suites' ten.

Chosen: the suite raises both for itself, to 40 minutes. The mechanism has a precedent in
`VarkaMethodSizeCensus` (raise the property around the registration, put it back). 40 is 2.4x the
slowest green run (993 s) and 3x the 677 s of the green runs of #2130.

## 3. The design

### 3.1 The mechanism

`VarkaSparkFuzzSuite` overrides `watchdogMinutes` to `max(40, super)` and overrides `test` to
register each test under `VarkaTestWatchdog.withSparkTimeoutAtLeast(watchdogMinutes)`, a helper
that raises `spark.test.timeout` to at least that many minutes for the registration and restores
it, even on a throw. A larger value (the nightly's 170) is kept.

### 3.2 What is deliberately unchanged

The compositions, iterations and expected values; `SparkFunSuite` (core); the scoped script; the
other suites' caps; the shard's job limit (150 minutes).

### 3.3 Registered op counts

None: no emitter change.

## 4. Files

| file | what |
|---|---|
| `sql/core/.../execution/VarkaSparkFuzzSuite.scala` | the 40-minute caps |
| `sql/catalyst/.../varka/VarkaTestWatchdog.scala` | `withSparkTimeoutAtLeast` |
| `sql/catalyst/.../varka/VarkaTestWatchdogSuite.scala` | a test of the helper |

## 5. Tests, and what each is for

- `VarkaTestWatchdogSuite`, "the Spark timeout is raised for a registration and put back": the
  value inside, restored after, a larger prior value kept, restored on a throw. Catches a leak
  into the next suite's registrations.
- The main fuzz test under a pinned-core run (section 9) is the evidence that the cap holds.

## 6. The measurement

No benchmark. Timings of the one test, pinned to two cores (`taskset -c 0,1`) and unpinned, in
section 9. Cost against `sql/varka/ci/step-budget.tsv`: none, since a cap adds no time to a run
that finishes inside it.

### 6.1 Predictions, registered before the run

1. Pinned to two cores the test takes at least 2x the unpinned time, so more than 20 minutes,
   and passes under the 40-minute caps.
2. The step-budget cost is 0 s: no test is added, none lengthened.
3. The job log's test line for the main test shows a time under 40 minutes.

## 7. Risks

1. The property is process-global: a suite registered concurrently in the same JVM would read the
   raised value. ScalaTest registers a suite's tests in its constructor, one suite at a time per
   JVM in the matrix runner; the helper's test shows the restore.
2. A hang in this suite is now reported after 40 minutes, not 20: the shard's limit is 150.

## 8. Sequencing

One commit: the helper, the suite's override, its test and this plan.

## 9. Outcome

Laptop, JDK 25, the main test alone (`sql/testOnly *VarkaSparkFuzzSuite -- -z "random compositions
agree with the row engine"`), 200 compositions, nothing dropped:

| run | time | result |
|---|---|---|
| unpinned, 24 cores | 62 s | pass |
| `taskset -c 0` (2.1x slower) | 129 s | pass |
| `taskset -c 0`, the fix, external `spark.test.timeout=1` and `varka.test.watchdog.minutes=1` | 129 s | pass: the suite's own 40 minutes win over the lower properties |
| the same, the suite as on master | 129 s | FAIL: "The code passed to failAfter did not complete within 1 minute." (`VarkaSparkFuzzSuite.scala:213`, the signature of the CI failure) |

The laptop is too fast for a pinned run to pass 20 minutes (it would need 19x), so the 2x slower
runner is shown by the pair at a 1-minute cap, which is the same mechanism at a scale the laptop
reaches: the fix passes 129 s where master's suite fails at the external cap. The CI job log's
own line for the test is still to read on the first Build after the merge.

6.1 scored: 1 not reproduced as stated (2.1x slower, but 129 s, far under 20 minutes; the pair
above replaces it); 2 held (no test added to a step beyond one sub-second unit test, and the
step budget's "Run the Varka suites of sql" row, 947 s median, moves by nothing measurable);
3 open until a Build runs it.

Review (`/code-review high`), triaged:

- Fixed: the failAfter cap is the watchdog's plus one minute, so a hang in an interruptible
  region ends in the watchdog's report of every stack, not a bare ScalaTest timeout; the helper's
  doc names its one-suite-at-a-time assumption.
- Kept deliberately: the cap covers every test of the suite (a hang is reported after 40 minutes,
  inside the 150-minute job limit) and wins over a lower external setting, as row 744's did.
- The margin over the failing attempts is unmeasured: they were cut at 1,210 s. The row stays
  Started until a Build's log line for the main test is read.
- Not done, for the lead: `VarkaDecimalBaselineQueriesSuite` (844.8 to 999.4 s in `sql 1 or 2`)
  has the same 20-minute `failAfter` with 1.2x headroom, and the two censuses hand-roll the
  property swap that `withSparkTimeoutAtLeast` now does. Both are rows of their own.

Closed 17 December 2026, scoring 6.1's third prediction from the uploaded JUnit reports of master's
own Builds: run `49470273573` (job `152289660785`, `sql 3 of 3`, a four-core Intel Xeon Platinum
8573C) passes the main test in 1421.1 s, past the old 20-minute cap and inside the new 40-minute
one; run `49475343791` (job `152307318911`) passes it in about 26 minutes. Prediction 3 held, read from
the report, because a scoped run prints no per-test line.
