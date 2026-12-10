# VARKA-716: Find why the math ports' kernels answer wrong bits on some runners

## 1. Where this came from

Two option matrix runs of 29 November 2026 failed the same test of `VarkaMathPortSuite`, "each
port's kernel answers StrictMath's and vfdlibm's bits on every sampled input", on a port's kernel
that answered other bits than `StrictMath`:

| run (MaxGekk/spark) | branch | bin and unit | what the kernel answered |
|---|---|---|---|
| 46286674032 | `varka-358f1-finish` at `38ba7ef7f` | b206, `useAVX=3` | `sinh`: 66 mismatches, `sinh(-1.5070394008089365)` read `-0.4262812850981404` against `StrictMath`'s `-2.1458919024913055` |
| 46292517441 | `varka-352b-spark-narrow` at `ed9bd44fe` | b178, `truncDate=RECOMPOSE` | `expm1`: 11 mismatches, `expm1(12.491731026757769)` read `3983.561348885083` against `266126.56134888506` |

Both bins ran on an AMD EPYC 9V74 (Zen 4, `MaxVectorSize=64`, `UseAVX=3`: eight double lanes),
by each bin's platform record. The suite's draws are seeded (`new SplittableRandom(0x345bL)`), so
the inputs were the same as in every run that passed. Neither configuration touches the math
family. Bin b178's rerun of 30 November passed. On master `3a8f778e817` the test passes on the
laptop (a Zen 5 core, AVX-512) under the defaults, `useAVX=2`, `useAVX=3` and
`truncDate=RECOMPOSE`, and in eight fresh JVMs under the AVX2 platform flags. The owner, on 30
November 2026, agreed to file it as a row of milestone 8 and to start a repeat on the runners.

It serves done-when item 5 of `m8/PLAN.md` 1.1: the math family is bit-exact to Spark by default,
and a port that answers other bits on some hosts is not, whatever its flag's default.

## 2. The admission check, done

1. **It is not the inputs.** The draws are fixed by seed, so the same rows passed and failed.
2. **It is not one branch's change.** The two branches share no math change beyond master: the
   first holds 358f1's `MathFinish` (no port uses it), the second only the fuzzer's narrow columns.
3. **It is a kernel's answer, not the oracle's.** The differences are large (`expm1` off by a
   factor of about 67), not an ULP, and the `StrictMath` value is the JDK's.
4. **What the check would have rejected.** A failure every run (a plain bug, found by any run), or
   one on a host the laptop matches. Neither: two failures in some hundreds of runs, both on the
   EPYC 9V74.

## 3. The design

### 3.1 Part 716a: the repeat on the runners (diagnosis, the lead's)

A throwaway workflow on the fork branch `varka-716-port-repeat-diag` (never to merge) runs the
one test in 24 runner jobs, each recording its CPU and vector width with
`.github/actions/record-runner-platform`, and in each job three fresh JVMs of each of the
defaults, `useAVX=3` and `truncDate=RECOMPOSE`. Its first run is MaxGekk/spark 46380605245, at
master `6cc1a91dd66`. It reads: how many runs fail, on which CPUs, under which configurations,
and on which ports and inputs. If the failures follow the EPYC 9V74 at eight lanes, the next run
adds `-XX:+PrintCompilation`, a JIT log of the failing kernel's class, and `-XX:UseAVX=2` beside
the default, to tell a C2 code-generation fault on that CPU from an emitter fault that only eight
lanes reach. What 716a finds goes in 9, and the fix is planned there as part 716b.

### 3.1b Part 716b: the test records a failure's evidence (30 November 2026)

716a's two runs did not reproduce it: 144 isolated runs and 192 runs beside a heavy unit, on 24
runner jobs each, 132 of them on the EPYC 9V74, all passed (9). The failures themselves say
more: 66 and 11 wrong lanes of the 16,777,216 a port's differential checks (1,024 batches of
16,384), so one kernel in one JVM answered right on all but a few batches. That points to a
state that changes during a run, such as the kernel's compiled tier, more than to a wrong
emission. The owner chose, on 30 November 2026, to make the next natural failure diagnosable
rather than repeat blind: `sampledDifferential` keeps failing exactly as it does, and on a
mismatch it also prints, into the run's log the matrix uploads:

1. **Is it transient?** Each batch with a wrong lane is run twice more on the same inputs; for
   each wrong lane, whether each re-run answered `StrictMath`'s bits.
2. **Where?** The draw, the batch index and the lane index of each wrong lane, the first 64.
3. **The kernel's compile history:** every `jdk.Compilation` and `jdk.Deoptimization` event of
   the kernel's class during the test, from a `jdk.jfr.consumer.RecordingStream` started before
   the kernel is loaded, with each event's time against the batch it fell in.
4. **The context:** the CPU model (`/proc/cpuinfo`'s first `model name`), `java.vm.version`, the
   JVM's input arguments, the lane count, and the emitted class's bytes as one base64 line.

A passing run prints nothing more and costs only the recording stream. 716b decides nothing; 9
reads the first failure it catches.

### 3.2 What is deliberately unchanged

No default is set from a port's measurement (357b6, 358f5) before 716a reads. The ports' flags
are off, so production runs the per-lane calls, which this failure has not touched.

## 4. Files

| file | what |
|---|---|
| `.github/workflows/varka-716-port-repeat.yml` | 716a, on the diagnostic branch only |
| `sql/varka/plans/m8/VARKA-716.md` | the reading, in 9; 716b's plan |

## 5. Tests, and what each is for

716a is the test: the suite's own differential, repeated where it failed.

## 6. The measurement

None: this row is about answers, not speed.

### 6.1 Predictions, registered before the run

1. The repeat fails only on EPYC 9V74 jobs, and on some of them.
2. Each failure is of an `exp`-family port (`exp`, `expm1`, `sinh`, `cosh`) at eight lanes, under
   any configuration, the defaults included.

## 7. Risks

1. **The repeat finds nothing** in 24 jobs: the failure is rarer, or the pool draws few EPYC
   9V74. Then 716a reruns with more jobs before any conclusion.
2. **A C2 fault on one CPU** is not Varka's to fix, but its default is: 716b would then keep the
   ports off on that host or shape, and report the fault upstream with a reproducer.

## 8. Sequencing

| part | where | what | waits on | builder |
|---|---|---|---|---|
| 716a | fork branch `varka-716-port-repeat-diag` | the repeat and its reading. *Never merged: a diagnostic branch (checked 5 December 2026).* | nothing | the lead |
| 716b | Varka, `varka-716b-diagnostics`, master | the differential records a failure's evidence (3.1b), about 150 lines. *Merged as #1897 (`9ca6b57ca20`).* | 716a's two runs | Sonnet-class |
| 716c | planned in 9 from what 716b catches | the fix. *Not on master (checked 5 December 2026).* | 716b | to be decided |

357b6 and 358f5 are held until this row names the cause: the owner's word of 30 November 2026,
asked whether two unexplained failures are enough to hold them, was "Hold".

### 8.1 Part 716b, the build sheet

- **Title:** `[VARKA-716] Record a port differential's failure in enough detail to diagnose it`
- **Branch:** `varka-716b-diagnostics`, from `origin/master`. **Builder:** Sonnet-class.
- **Size:** about 150 counted lines, nearly all in `VarkaMathPortSuite.java`.

Every sbt line runs as `sql/varka/CLAUDE.md` says: `dev/varka_bg.sh start <name> -- flock
/home/max/varka-ops/locks/heavy.lock build/sbt ...`, then `dev/varka_bg.sh wait <name> 100` until
"<name>: exited N", with `SPARK_LOCAL_IP=127.0.0.1` and `JAVA_HOME` the JDK 25.

**B0, the premises.** Each prints what it says, or stop and report:

1. `grep -c 'private static long sampledMismatches(Fn fn, Built built, List<String> firstFew)'
   sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaMathPortSuite.java`
   prints `1`.
2. `grep -c 'public record Loaded(VarkaFusedKernel kernel, VarkaGeneratedClassLoader loader)'
   sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaEmitterFixtures.java`
   prints `1`.

**Steps,** all in `VarkaMathPortSuite.java` unless said:

1. `Kernel` keeps its `Emitted` (the class name and bytes) beside `loaded`, so step 5 can print
   them; `VarkaEmitterFixtures.emit` returns it already.
2. A small record `Evidence` collects, for one function: the wrong lanes (draw, batch, lane,
   input bits, the kernel's bits, `StrictMath`'s bits), the re-run results, the JFR events, and
   the kernel's `Emitted`. `sampledMismatches` takes it as a parameter (the other callers pass
   none, so give it an overload) and fills it; the count and `firstFew` stay as they are.
3. **The re-runs.** When a batch has any wrong lane, run `k.run` on the same `x`, `y` and
   `length` twice more, and for each of that batch's wrong lanes record whether each re-run's
   bits equal the reference. Keep at most 64 wrong lanes in total.
4. **The recording.** In `sampledDifferential`, before each function's kernel is built, start a
   `jdk.jfr.consumer.RecordingStream` enabled for `jdk.Compilation` and `jdk.Deoptimization`
   (with `withoutThreshold()` on `jdk.Compilation`), `startAsync()`, and keep the events whose
   method's type name is the kernel's class name (the `method` field's `type.name`); record the
   batch counter at the time of each event through a volatile field the loop updates. Close the
   stream after the function's differential. A stream that cannot start (JFR off) is noted in the
   evidence, not a failure.
5. **The print.** Only when `n != 0`, before the `assertEquals`, print to `System.out` one block
   that opens with the line `VARKA-716 EVIDENCE <fn>` and closes with `VARKA-716 END <fn>`: the
   CPU model (the first `model name` line of `/proc/cpuinfo`, or `os.arch` where there is none),
   `System.getProperty("java.vm.version")`, `ManagementFactory.getRuntimeMXBean().getInputArguments()`,
   the lane count, each recorded wrong lane on one line, the re-run results, the JFR events in
   order with their batch, and the class name and its bytes as one base64 line
   (`Base64.getEncoder()`). Then the `assertEquals` fails as today.
6. **A planted check, run once and reverted:** in `compare`, treat the first lane of batch 3 of
   draw 1 as wrong (one line), run the test, and see that it fails with one block between the
   two marker lines, whose wrong lane is draw 1, batch 3, lane 0, and whose re-runs read right.
   Revert the line; the test passes and prints no block. Quote both outputs in the report.
7. Run `build/sbt 'catalyst/testOnly *VarkaMathPortSuite'` under the defaults: all pass.
8. The plan: row 716 of `m8/PLAN.md` opens with **Started** and "716b built on
   `varka-716b-diagnostics`, merged as #1897 (`9ca6b57ca20`)"; section 9 the same.

**Not here:** no change to what the test checks, its inputs, its count or its message.

## 9. Outcome

Planned (30 November 2026). 716a ran twice on MaxGekk/spark, never to merge (branch
`varka-716-port-repeat-diag`). Run 46380605245, the test alone, three fresh JVMs per configuration
(the defaults, `useAVX=3`, `truncDate=RECOMPOSE`): 144 runs on 24 jobs (10 on the EPYC 9V74,
7 and 1 on two Intel Xeon 6900-series models, 4 on the EPYC 7763, 2 on the EPYC 9V45), all
passed. Run 46456724203, the test beside a heavy unit (`VarkaIrFuzzSuite` and
`VarkaOperatorCensusSuite`) as a matrix bin runs two JVMs on the runner's cores: 192 runs on 24
jobs (9 on the EPYC 9V74), all passed. On the laptop, with C2 off (`-XX:TieredStopAtLevel=1`)
under `useAVX=3`, the test passed too. 716b records the next natural failure (3.1b).

**Started** (30 November 2026): 716b built on `varka-716b-diagnostics`, merged as #1897 (`9ca6b57ca20`). The
sampled differential keeps failing as before and, on a mismatch, prints one block between
`VARKA-716 EVIDENCE <fn>` and `VARKA-716 END <fn>` (3.1b). A planted wrong lane (draw 1, batch 3,
lane 0) printed one block whose re-runs read right; the clean suite printed none.

*2 December 2026: 716b's record catches two failures.* The option matrices of 1 December failed
this differential in several bins; two printed 716b's block (the runs' artifacts carry them):

| run | bin | host | the record |
|---|---|---|---|
| MaxGekk/spark 46595029738, #1917 | b185 | AMD EPYC 9V74, 8 double lanes | `sinh`: 75 mismatches, the first in draw 3 batch 246 |
| MaxGekk/spark 46583575043, #1920 | b191 | AMD EPYC 9V74, 8 double lanes | `sinh`: 52 mismatches, the first in draw 3 |

Every recorded lane prints `rerun1=true rerun2=true`: run again at once on the same inputs, each
lane answered `StrictMath`'s and vfdlibm's bits. Each block also lists the kernel's class
compiling during the run, `loopDense0` by OSR at level 3 and again at level 4. The same test
failed in three more bins that day (b169 of #1907, b168 of #1924 and b190 of #1912), whose heads
predate 716b and so print only the mismatch counts.

So the wrong answers belong to one intermediate state of the kernel's code, not to a wrong
emission: 716a's 336 isolated runs, 19 of them on this CPU model, passed, and at eight lanes the
emitter writes the same kernel on every host.

*The exclusion* (2 December 2026, the owner's word of that day: "exclude them"): until 716c names
the cause, the three port differentials, `VarkaMathPortSuite.sampledDifferential`,
`VarkaMathExactSuite.portSampledDifferential` and `VarkaPowPortSuite.sampledDifferential`, skip
themselves at eight double lanes on the AMD EPYC 9V74 through `VarkaRow716Host`, an `assumeTrue`
naming this row (branch `varka-716-host-skip`, not a part id: 716c stays the fix). The lanes it
reads are the kernel's own, `lanesOverride` or the JVM's preferred species, so a bin that bakes
another count runs its differential. A skipped test records as `*` in the reach line, so where
the Build records on that host a bin on another CPU runs the differential under every
configuration; the suite takes 30.8 s by `results/suite-times.tsv`, and the differential most of
it. The ports' flags are off, so no production path reaches these kernels there, and 357b6 and
358f5 stay held (8).

*6 December 2026: a second host class, the same fingerprint.* Row 728's bin b173
(`splitDriver=false`, master `4eaa681e368`) failed `sinh`'s differential on an AMD EPYC 9V45,
51 wrong lanes, and its record has the same shape as this section's 9V74 sightings: every wrong
lane in one draw-3 batch (batch 70), every wrong lane in the high four of its eight-lane vector
(lane mod 8 in 4 to 7), every one in the batch's upper half (lane at least 8192 of 16384), and
every re-run right. The two recorded 9V74 failures, MaxGekk/spark 46595029738 bin b185 (64 lanes
recorded) and 46583575043 bin b191 (52), have the same two properties - one batch each, lane mod
8 in 4 to 7, lane at least 8212 - so the fingerprint, not the CPU model alone, is the defect's
signature. The 9V45's JIT record puts the level-4 non-OSR `loopDense0` compile at the batch
before the wrong one, and the emitted class is one eight-lane load and one store with no lane
index but the induction variable, so the wrongness lives in one compiled form and not in the
emission. The eight-lane-specific shape row 728's fix removes is the reduction's `D2I` into the
int species of twice the long lane count - a 512-bit int vector half of it padding - followed by
`I2L`; the port's cast is now one `D2L` at every width and no int species is built
(`VarkaMathPort.reduce`, `VarkaVectorWalk.emitShapeConversion`). The failure also matches the
class JDK-8365196 names, AVX-512 register state lost across a safepoint poll, reproduced on the
EPYC 9V45 and 9V74 with `UseAVX=3` and `MaxVectorSize=64`; if b173 still fails with the shape
change, that report is the reading, and its `-XX:UseAVX=2` workaround is the fallback.

*9 December 2026: the cause is named; the two 29 November failures are the same shape.* Row 728
closed the general case: the reduction's `D2I` into the int species of twice the long lane count,
half of it padding, then `I2L`, is answered wrongly by the loop's level-4 compiled form on AVX-512
hosts, and #1981 lowers `k` to one `D2L` at every width so that no int species is built. This
row's two 29 November failures are that same shape, not a second cause:

1. **One reducer, both ports.** `sinh` is `expm1(|x|)` scaled, and `expm1` is `expm1Core`; both
   call `VarkaMathPort.reduce`, whose pre-#1981 body is the `D2I`/`I2L` shape (`new ConvertLane`
   to `INT`, then `new WidenLane` to `LONG`). `sinh` under `useAVX=3` and `expm1` under
   `truncDate=RECOMPOSE` therefore reach the same emitted lowering; the configurations differ,
   but both bins ran at eight double lanes on the EPYC 9V74 (`CPU: AMD EPYC 9V74 80-Core
   Processor` in both logs).
2. **The recorded failures carry the fingerprint.** b206's `sinh` printed 66 mismatches, its five
   printed inputs all draw 3, the first a `sinh(-1.5070394008089365)` read as
   `-0.4262812850981404`; b178's `expm1` printed 11, its five printed inputs all draw 1, the first
   an `expm1(12.491731026757769)` read as `3983.561348885083` against `266126.56134888506`. Both
   runs predate 716b and print no lane indices, but a cluster inside one draw is the one-batch
   fingerprint b185 and b191 show.
3. **The 716b blocks give the mechanism.** b185 (64 lanes recorded of 75) and b191 (52 of 52) put
   every wrong lane in one draw-3 batch (246 and 250), every one in lanes 4 to 7 of its eight-lane
   vector and at lane 8212 or above of 16384, and every re-run right. The class b185's block
   carries does `convertShape(D2I, IntVector.SPECIES_512, 0)` and then
   `convertShape(I2L, LongVector.SPECIES_512, 0)`: the 16-lane, half-padding int species of the
   old reduction, in the class that answered wrong.
4. **The compiled form, not the emission.** The JFR record puts the level-4 non-OSR `loopDense0`
   compile at draw 3 batch 243 (b185) and 248 (b191), two to three batches before the wrong batch;
   the level-4 OSR compile at batch 49 had run correctly for some two hundred batches. The emitter
   writes the same bytecode on every host, and the same inputs answer right on the re-runs and at
   four lanes, so the wrongness is one C2-compiled form of the eight-lane shape: a JIT fact, not a
   Varka emission fault and not the test's.

JDK-8365196, which the 6 December entry names, is a Windows-kernel report: a thread resuming a
hardware exception there can lose extended register state. These runners are Ubuntu. Its CPU list
matches - the EPYC 9V45 and 9V74 affected, the AVX2-only 7763 not, under `UseAVX=3` and
`MaxVectorSize=64` - so it names the class of fault, but it is not this row's cause and its fix is
not on Linux. The shape is the trigger the row can act on; the underlying C2 fault is not named
further here.

**What was tried here, and what did not reproduce.** A standalone Java 25 harness (kept in
`~/varka-ops/716/repro/D2I425.java`, not committed: section 4 gives this sheet no code path)
repeats the exact `D2I`-into-`IntVector.SPECIES_512` then `I2L` shape over 131 million lanes, with
12 safepoint-driving threads and a GC every 64 batches: no mismatch. The pre-#1981 suite itself,
run at `0632083b808^` (master before #1981) under `-XX:UseAVX=3 -XX:MaxVectorSize=64` with the
failing test's name, passed in 24 s on this host (AMD Ryzen AI 9 HX PRO 370, Zen 5, AVX-512,
eight double lanes preferred); master's earlier laptop runs had passed too. The fault needs the
EPYC 9V74's timing or load, not the shape alone, so it is not reproduced here.

**What must happen next.** The original host is still excluded: `VarkaRow716Host` skips the three
port differentials at eight lanes on the EPYC 9V74, so no bin has run the post-#1981 shape there.
Row 716 closes when a matrix bin on that CPU, with the skip removed, runs the differential green;
then the exclusion goes and the row can be Done. If that bin is red, the class bytes, the JFR
compile batches and the lane fingerprint above are the upstream report's reproducer, and
`-XX:UseAVX=2` is the fallback; the ports' flags stay off until then.

*9 December 2026: a full Build's red is not this row's.* Build run 48234418463 (MaxGekk/spark),
job 148075539500, ran the full `Build modules: api, catalyst, hive-thriftserver` sweep over
`varka-weekly-diff-base`, a tree that is master `5cfdc90c80f` plus one workflow line, and failed
all 16 tests of `VarkaMathExactSuite`. The message is the harness's, not a mismatch:
`VarkaMathExactSuite did not finish in 9 minutes in its own JVM, one test's cap for the whole
suite`, and the run prints no `VARKA-716 EVIDENCE` block. The host is an AMD EPYC 7763 at four
double lanes (`MaxVectorSize=32`, `UseAVX=2`), which the exclusion in 9 does not name (the 9V74 at
eight lanes), and the child completed 15 of 16 tests before the 9-minute budget killed it while
`portSampledDifferential` ran. The same 16 tests passed in about 636 s when the suite was run
directly on the same runner class (run 48250003975, `Varka suites: catalyst 4 of 4`), so the cap,
not an answer, is the red. It is a whole-suite time budget, recorded as row 737; this row's cause
and evidence stand.

*9 December 2026: the 9V74 run could not be made here; the skip stays.* The row's next step is a
matrix bin on the AMD EPYC 9V74 with the skip removed, and this worktree could not take it. The
option-matrix workflow has no input that requires a CPU: its inputs are `stages`, `scope`,
`configs`, `pr`, `sha`, `slots` and `plant-straggler`, and its bins run on `ubuntu-latest`
(`RUNNER`, `dev/varka_matrix_bins.py`), a pool that mixes the 9V74 with the 9V45, the 7763 and
Xeon models. The `expected-cpu` pin in `benchmark.yml`, `varka-surface-benchmark.yml` and
`varka-demo.yml` belongs to those workflows; none of them runs a test suite, and the differential
is a test, not a benchmark. The fallback, `gh workflow run varka-option-matrix.yml -R
MaxGekk/spark --ref <branch>`, tests the pushed head of a fork branch: `varka-716v-work` is not a
ref on `MaxGekk/spark` (`git ls-remote --heads fork 'refs/heads/*716v*'` printed nothing), a push
is outside this task's rules, and the dispatch was refused with `HTTP 422: No ref found for:
varka-716v-work`. No bin ran, so no 9V74 was drawn. Master already carries the shape to verify:
`VarkaMathPort.reduce` builds one `ConvertLane(kArg, LaneType.LONG)` (`VarkaMathPort.java:380`,
#1981 `0632083b808`), so no int species is built. The three port differentials still skip through
`VarkaRow716Host.skip` (`VarkaMathPortSuite.sampledDifferential` 727, `VarkaMathExactSuite`
`portSampledDifferential` 769, `VarkaPowPortSuite.sampledDifferential` 320); removing the skip
without a 9V74 run would publish an unverified removal. **What remains owed:** push the branch
with those three `assumeTrue` lines and the helper's `skip` and `MESSAGE` removed, dispatch the
matrix with `scope=full` and `configs=useAVX=3` (b206's) or `configs=truncDate=RECOMPOSE`
(b178's), find the bin whose units run `VarkaMathExactSuite`, and read its `CPU:` line in the
job's step summary or `*-platform/platform.txt` (the report job lists every bin under "Bins by
CPU"). The verdict is the fingerprint: a green counts only if that line names `AMD EPYC 9V74` and
`portSampledDifferential` actually ran rather than skipped; a green on another CPU says nothing.
716a drew the 9V74 on 10 of 24 jobs and 9 of 24, so expect a rerun or two. If the bin is red, the
class bytes, the JFR compile batches and the lane fingerprint above are the upstream report's
reproducer, and `-XX:UseAVX=2` is the fallback.

*9 December 2026: the skip is removed on `varka-716skip-work`, pending the 9V74 run.* This
corrects the two paragraphs above that left the skip in place, "What must happen next" included.
The three `assumeTrue` lines and
`VarkaRow716Host`'s `skip` and `MESSAGE` are removed; the class keeps `cpuModel`, which the
differential's evidence block prints. `VarkaMathExactSuite`'s "no port is exact on this JVM"
assumption stays, so no other guard is touched. On the laptop (AMD Ryzen AI 9 HX PRO 370, eight
double lanes) `build/sbt 'catalyst/testOnly *VarkaMathPortSuite *VarkaMathExactSuite
*VarkaPowPortSuite'` passes: `VarkaMathPortSuite` 13 tests in 45.6 s, `VarkaMathExactSuite` 16 in
252.8 s and `VarkaPowPortSuite` 7 in 11.8 s, 36 in all, 0 failed and 0 canceled in 325 s, and each
differential is logged as started. The verification is still owed: push `varka-716skip-work` with
`dev/varka_ops/push-no-ci.sh /home/max/proj/varka-716skip varka-716skip-work` and dispatch
`gh workflow run varka-option-matrix.yml -R MaxGekk/spark --ref varka-716skip-work -f scope=full -f
configs=useAVX=3` (b206's configuration), and again with `configs=truncDate=RECOMPOSE` (b178's). A
green counts only if the bin that runs `VarkaMathExactSuite` has a `CPU:` line naming
`AMD EPYC 9V74` and its `portSampledDifferential` ran rather than skipped: the report job's "Bins
by CPU" list counts the CPUs, the bin's `*-platform/platform.txt` names its own CPU, and the bin's
`run.log` names the test without a `CANCELED` marker. 716a drew the 9V74 on 10 of 24 and 9 of 24
jobs, so expect a rerun or two. A red is the known fingerprint: every wrong lane in one draw's
batch, lane mod 8 in 4 to 7, lane at least 8212 of 16384, every re-run on the same inputs right,
and the level-4 non-OSR `loopDense0` compile two to three batches before; the class bytes, that
JFR record and the lanes are the upstream report's reproducer, and `-XX:UseAVX=2` is the fallback.

*10 December 2026: the 9V74 verification is green; the row is Done.* Run 48366133678
(MaxGekk/spark, `useAVX=3` at `MaxVectorSize=64` with no `-XX:UseAVX=2` fallback, branch
`varka-716skip-work` at `496ac5b9bc9`, merged as #2051) drew 58 bins, 22 of them on an AMD
EPYC 9V74, and bin b024 on that host ran `VarkaMathExactSuite` 16 tests, 0 failed and 0
canceled, `portSampledDifferential` among them: the bin's `exit` is 0 and its `run.log` logs
the test rather than a cancel. That differential builds `asin`, `sinh`, `cosh`, `tanh` and
`pow` through the compiler, `sinh` among them, the function b206 failed on under this
configuration. The skip stayed until a host existed to verify on: the earlier 9 December
attempt was not allowed to push the branch and so could not dispatch to a host, and refused to
publish an unverified removal.
