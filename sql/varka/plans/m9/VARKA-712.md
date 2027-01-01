# VARKA-712: The Varka suites on Arm every week, and what Arm still lacks

*Planned on 29 November 2026, by the owner's word of that day, as a plan only: milestone 9 has
not started (`m9/PLAN.md` section 1, decision 18), and no part is built before the owner's word.
Its code facts were checked on master `580cde992ba`. No JVM was started for this plan; section 7
lists what only a run settles.*

## 1. Where this came from

The owner asked, on 29 November 2026, for a row that runs Varka's suites on Linux arm64 to find
what breaks on Arm before any Arm benchmarking, on the premise that Varka had only ever run on
x86-64. **The premise is wrong, and this plan corrects it before planning anything.** Varka's
suites have run on GitHub's Arm runner since 5 November 2026, and its kernels earlier still:

- **Every option matrix runs the catalyst and sql Varka suites on Arm.** Row 505 (#1369, 5
  November 2026) added the platform `isa=arm`, the defaults on `ubuntu-24.04-arm`, every test,
  never cut by the reach record (`dev/varka_matrix_bins.py:132-136`,
  `skills/testing-and-debugging.md`, "A platform bin runs the defaults"). In run 46198141970
  (#1847's matrix, 28 November 2026) the six Arm bins, b001 and b041 to b045, were green: the
  report reads `isa=arm 0 516 5741 0 230` (exit, seconds, ok, failed, cancelled) against
  `defaults 0 571 5747 0 224`, so the same 5,971 tests ran, none failed, and six more cancelled
  on Arm (section 2, item 3). Their runner recorded `CPU: Neoverse-N2, 4 cores`, the flags
  `asimd ... sve sve2 ... svebitperm`, and `JVM: MaxVectorSize=16 UseSVE=2`.
- **The Build runs the engine module's suites on aarch64** in every pull request that touches
  them: the job `varka-engine`, matrix `aarch64` on `ubuntu-24.04-arm`
  (`.github/workflows/build_and_test.yml:1385-1407`, since 24 August 2026, `1cf964c9abe`).
- **The sweeps run on Arm every Saturday.** `varka-sweeps.yml:134` sets both runners; scheduled
  run 46132935727 (28 November 2026) ran 18 sweep jobs on `ubuntu-24.04-arm`, all green, from a
  classpath built on x86 (`varka-sweeps.yml:145-153`, the build job's archive).
- **The width audit, the operator census and the math binding** run on aarch64 on every push
  that touches them (`varka-width-audit.yml:57-58`; last green run 46239976715, 29 November
  2026). The canaries run on both (`varka-canary.yml:57-58`).
- **Benchmarks have run on Arm**: `benchmark.yml:65` takes `runner=ubuntu-24.04-arm` with
  `expected-cpu=Neoverse-N2` (row 575, #1375), and `m8/results/VARKA-332-arm-measurement.txt`
  and `m8/results/VARKA-587-math-host-arm.txt` are committed readings from it.

What is missing is narrower. The catalyst and sql suites run on Arm only inside a pull request's
option matrix, which is dispatched by hand (`varka-option-matrix.yml:31-37`) and has no weekly run
until row 522; a merge without a matrix, an upstream sync, or a new Arm runner image or JDK
update reaches master unseen on Arm. Six tests are x86-only with no Arm reading. The nightly
fuzzer runs on x86 alone (`varka-fuzz.yml:56`). And no measurement says the shapes that fuse on
Arm at two 64-bit lanes beat the row path there (section 2, item 2). This row closes the first,
then the second as its first run sizes it, and leaves the rest to the owner (section 10).

## 2. The admission check, done

Checked on `origin/master` `580cde992ba`, with `git grep`, `gh` and the artifacts of run
46198141970; no JVM.

**1. The runner.** GitHub's reference lists `ubuntu-24.04-arm`, `ubuntu-22.04-arm` and
`ubuntu-26.04-arm` for public repositories, 4 processors, 16 GB of memory, 14 GB of SSD, and
"Use of the standard GitHub-hosted runners is free and unlimited on public repositories"
(docs.github.com, "GitHub-hosted runners"). The preview's changelog of 16 January 2025 says
"Powered by the Cobalt 100-based processors, these 4 vCPU runners"; the runners went generally
available on 7 August 2025. GitHub's pages name no core; this project's own runs do: CPU part
`0xd49`, Neoverse N2, SVE2, `UseSVE=2`, `MaxVectorSize=16` (the platform record of run
46198141970's b041, and `m8/results/VARKA-587-math-host-arm.txt`, Zulu 25.0.5). So the belief
holds: Cobalt 100, Neoverse N2, 128-bit SVE2. The concurrency limits of GitHub's "Actions limits"
page are one total per plan (20 on Free, 40 on Pro) with no separate Arm count, so an Arm job
takes one of the same slots as an x86 one: of vecbricks/varka's 20 and the fork's 40
(`varka-option-matrix.yml:412-421` counts the 4 Arm platform bins among the fork's 40). The fork
runs the Build, so `varka-engine (aarch64)` takes a fork slot; vecbricks/varka runs the matrices,
the sweeps and the benchmarks, so their Arm jobs take vecbricks slots.

**2. Where Varka keys on x86 or on the lane count.** Every host test is `VarkaHostIsa`'s
(`VarkaHostIsa.java:59-63`, `isX86` at `:131`, `os.arch` read at `:185`); `dev/varka_lint.py`'s
`arch-list` check (`:52-56`, `:725-731`) refuses a second list of `os.arch` names.

| site | what it keys on | on aarch64 at 128 bits |
|---|---|---|
| `VarkaKernelPlan.twoLaneMasksFallBack` (`VarkaKernelPlan.java:267-292`) | `host.x86() && preferredLongLanes <= 2` | false: aarch64 lowers two-lane masks, so `hostRefusal` (`:373-390`) refuses nothing |
| `spark.sql.codegen.varka.declineTwoLaneConditions` (`SQLConf.scala:3609-3626`), resolved by `VarkaSessionEmit.java:187-205` | unset: the answer above | false, so `DeclineSink.declinesTwoLaneChecks` (`DeclineSink.java:100`, `:138`, `:163`) is false |
| `twoLaneMeasured` (`VarkaIntervalCompiler.java:227-243`, `:666-671`), row 612's day-time declines | `declinesTwoLaneChecks` | fused: `abs(dt)`, `dt * 3`, `dt + dt2 - dt` |
| `twoLaneChecked` (`VarkaNodeCompiler.java:1497`), row 104's checked `BIGINT` | `declinesTwoLaneChecks` | fused |
| `VarkaDecimalCastCompiler.java:211`, `:225`, `:242` | `declinesTwoLaneChecks` | fused |
| row 710's two declines (`m8/VARKA-710.md` 3.1, not built; its 3.4 keeps aarch64 fused) | `declinesTwoLaneChecks` | will fuse; its plan says so |
| row 340 | none in code: its 128-bit run fed row 710 (`m8/VARKA-340.md` 10.5) | - |
| `VarkaSessionEmit.resolve` (`VarkaSessionEmit.java:261-277`) | `conversionsAreInstructions` (`VarkaHostIsa.java:108-127`) | the AVX-512 level, where the feature read succeeded: `L2D` and `L2F` are single instructions on aarch64 |
| `VarkaEmitBudget.capOf`, `longVectorBits` (`VarkaEmitBudget.java:341-383`) | the session's long width | 128 bits: the long-lane cap below `LONG_LANE_DEEP_MIN_BITS`, a width measured on x86 |
| `VarkaMathBinding.java:91-92` | x86 against `aarch64` or `riscv64` | the SLEEF binding, under the ulp contract only |

So a host that is natively 128 bits runs every two-lane shape the x86 two-lane host declines.
Its answers are checked: the matrix's `isa=arm` emits at the host's own two long lanes and four
int lanes, and the suites that pin a width (`lanesOverride` in `VarkaMatrixRuns.BASE` and the
emitter suites) still run as answer checks, since the refusal reads the preferred species and
never `lanesOverride` (`VarkaKernelPlan.java:285-289`). Their speed is not checked: no committed
reading times a `TWO_LANE_*` shape on Arm.

**3. The tests that hold an x86-only fact.** The six tests that cancel on Arm and not on the
defaults in run 46198141970 (the 230 against 224), each by its message:

| test | site | on aarch64 |
|---|---|---|
| `VarkaTwoLaneDefault128Suite`, 4 tests | `VarkaTwoLaneDefault128Suite.java:95`, `:219`, `:265`, `:313` | cancel, "not x86: the refusal does not apply"; the Arm answer, false, is asserted by `VarkaTwoLaneHost128Suite` and `VarkaTwoLaneConditionSuite.java:83-93`, which pass there |
| `VarkaDecimalRemainderAllocationSuite.staysWithinTheAllowance` | `VarkaDecimalRemainderAllocationSuite.java:84` | cancels, "UseAVX is an x86 flag"; the host is natively at two long lanes, which `:85` asks for, so the test could run there, but its allowance is an x86 reading |
| `VarkaHostIsaSuite.realRead` | `VarkaHostIsaSuite.java:137` | cancels; nothing asserts that the feature read succeeds on aarch64, which `conversionsAreInstructions` needs |

Four more pass on Arm by a branch that asserts less: `VarkaAvx2SelectSuite.runsUnderAvx2`
(`VarkaAvx2SelectSuite.java:136-137`), `VarkaShapeCacheSuite` (`VarkaShapeCacheSuite.scala:316-
323`), and the two x86-only readings of `VarkaWidthAuditSuite` (`:465`, `:593`), each by design.
Outside the matrix: `VarkaOperatorCensusSuite.java:641` assumes x86 for its `UseAVX` cells, and
`VarkaMathBindingProbe.java:46` reads the arch to print it.

**4. Exact math.** `VarkaMathExactSuite.otherClassIsCaught` (`VarkaMathExactSuite.java:538-569`)
derives which `Math` and `StrictMath` methods differ on the running JVM from the very inputs it
draws (`sampled`, `:315-366`) and asserts the planted differential fails exactly there; its
javadoc's list of x86 facts (`:543-548`) is prose, not an expectation. On aarch64 JDK 25 only
`Math.sin` and `Math.cos` have stubs (`stubGenerator_aarch64.cpp`, `generate_dsin_dcos`), and the
runner's probe agrees: `sin` and `cos` differ from `StrictMath` by one ulp, `tanh`, `tan`, `cbrt`
and the rest by nothing (`m8/results/VARKA-587-math-host-arm.txt` part A). So `Math.tanh`'s x86
stub (`stubGenerator_x86_64_tanh.cpp`) has no aarch64 twin, `classesDiffer` is 0 for `tanh`
there, and the test expects no mismatch, which it found: `VarkaMathExactSuite` passed 5 of 5 in
b001 of run 46198141970. `UseLibmIntrinsic` is an x86 flag (`m8/READING_JDK.md`) that no Varka
code sets.

**5. The JDK.** `project/SparkBuild.scala:116-126` and `pom.xml:2715` refuse any JDK but 25
(#1854, row 357). Every Arm job installs `actions/setup-java` `distribution: zulu`,
`java-version: '25'` (`varka-sweeps.yml:248-252` is the model); Zulu 25 for aarch64 ran in
every run above.

**6. The assembly gate and hsdis.** The gate runs on `ubuntu-latest` only
(`build_and_test.yml:1470-1492`). `VarkaAssemblySuite` cancels on any arch but x86 at
`requireSupportedArch` (`VarkaAssemblySuite.scala:499-503`: "no instruction-family table for
$arch; see VARKA-31.md 3.1"; `m4/VARKA-31.md` 3.1), and without hsdis anywhere (`:481-495`). `dev/varka_hsdis_build.sh:57-
60` builds the Capstone disassembler for aarch64 as well (`CS_ARCH_ARM64`). The weekly run leaves
the suite out, as the x86 job does (`varka-sweeps.yml:281`, the `timing` pattern, with the two other suites that measure the JIT), so nothing
about it changes. `dev/varka_datapath.sh:112-114` says "not run on aarch64" and is not called
here.

**7. The vfdlibm oracle.** A test dependency, `vfdlibm` 0.2.0 (`sql/catalyst/pom.xml:175-177`),
read by `VarkaMathPortSuite` and `VarkaMathPortBenchmark` on `DoubleVector.SPECIES_PREFERRED`
(`VarkaMathPortSuite.java:354`): no arch test and no width of its own, so two double lanes on
Arm. `VarkaMathPortSuite` ran in the Arm bins of run 46198141970 with nothing failed.

What this check would have rejected: a new Arm job for pull requests, which the matrix already
is; and a part that "finds what breaks", since run 46198141970 found nothing broken.

## 3. The design

### 3.1 712a: the Varka suites on Arm, every Saturday on master

A twin of the sweeps workflow's `avx2-128` job (`varka-sweeps.yml:228-312`, row 564): the same
catalyst and sql shares by the committed weights, from the same x86-built classpath, at the
defaults, with no JVM flags, on `ubuntu-24.04-arm`. It runs on the schedule beside the sweeps
(Saturday 02:00 UTC, vecbricks/varka only, `varka-sweeps.yml:76-78`) and on dispatch under a new
input `arm_defaults` (`no`, `also`, `only`; `arm` alone is a value of the existing `runners` input), and a scheduled failure opens an issue through the existing
`report-failure` job. It blocks nothing.

Weekly and not nightly: the suites' answers change only with the code, every code change that the
owner runs a matrix for has had the Arm run, and the sweeps' week (`varka-sweeps.yml:27-29`) is the
standing cadence for a master-only check. Nightly is question 1.

**Alternative: one job over a platform axis.** The `avx2-128` job would take `platform:
[avx2-128, arm]` with the runner and flags from the matrix. GitHub evaluates a job's `if` before
its matrix, so each platform's gate would move into its steps, and a skipped platform would still
start six runners; or into a planned list from the build job, which renames `avx2-128` and its
step that `dev/varka_bin_units_test.py:650-658` reads. The twin costs about 90 lines of YAML and
keeps the tested step as it is. The twin is chosen.

### 3.2 712b: what 712a's first run finds, and the Arm readings

Sized after the first run (prediction 1 says it finds nothing). Two items are known now:

- `VarkaHostIsaSuite.realRead` gains its aarch64 half: where `os.arch` is `aarch64` the read
  succeeds and `conversionsAreInstructions()` is true, the fact `VarkaSessionEmit.resolve` turns
  into the AVX-512 level. Without it a lost export on Arm would leave `BIGINT` to `DOUBLE`
  declined and nothing red.
- `VarkaDecimalRemainderAllocationSuite.staysWithinTheAllowance` on Arm: its own reading at
  natively two long lanes, or the reason it stays x86-only, in its comment.

### 3.3 What is deliberately unchanged

- The option matrix's `isa=arm` platform and its slots (row 505); the Build's `varka-engine` job.
- The two-lane declines: x86-only by `twoLaneMasksFallBack`'s mechanism (C2's `x86.ad` refuses
  masks at `vlen == 2`). Whether Arm needs declines of its own is a speed question, item (c),
  question 3.
- `VarkaAssemblySuite` and the assembly gate: x86 only (2, item 6); an aarch64 table is question 4.
- The nightly fuzzer: x86 only, question 2.

### 3.4 Registered op counts

None: no emitted code changes.

## 4. Files

| file | part | what |
|---|---|---|
| `.github/workflows/varka-sweeps.yml` | 712a | the `arm_defaults` input, the `arm` job, the sweep job's gate, `report-failure`'s needs, the header |
| `dev/varka_bin_units_test.py` | 712a | the Arm step's test beside the AVX2 step's |
| `sql/varka/plans/m9/PLAN.md` | 712a | row 712's state |
| `sql/varka/plans/m9/VARKA-712.md` | 712a, 712b | section 9 |
| `sql/catalyst/src/test/java/.../varka/VarkaHostIsaSuite.java` | 712b | the aarch64 read |
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaDecimalRemainderAllocationSuite.java` | 712b | the reason it stays on x86 |
| `sql/catalyst/src/test/java/.../varka/VarkaLongRangeAllocationSuite.java` | 712b, 712c | the Arm run |
| `.github/workflows/varka-sweeps.yml`, `dev/varka_matrix_report.py`, `dev/varka_bin_units_test.py` | 712b | a share's summary, its real failures only |
| `.github/workflows/varka-width-audit.yml`, `VarkaWidthAuditSuite.scala` | 712b | a failure named in the summary, every check run |

## 5. Tests, and what each is for

- `dev/varka_bin_units_test.py`, `ArmStep`: the Arm step's `run:` text against the stub runner;
  the three shares run every suite once but the JIT-measuring ones, pass no `--jvm-arg`, write to
  `target/varka-arm`, and a failing share fails its step. It catches a step that runs a share
  twice, drops one, or forces an x86 flag on Arm.
- The first dispatch, `arm_defaults=only` on 712a's branch: the run itself (6.1).
- 712b's two tests: the aarch64 read; the allocation reading. Each runs in the matrix's
  `isa=arm` bins and in 712a's job.

No pinned fixture moves.

## 6. The measurement

No benchmark. The measured quantities are the first run's job times and results.

### 6.1 Predictions, registered before the run

1. The first `arm_defaults=only` dispatch is green: 0 failures, and the only Arm-only cancels the six of
   section 2, item 3 (as `isa=arm` in run 46198141970, which ran the same suites).
2. Its six jobs take about what the `avx2-128` jobs of run 46132935727 took, 4.9 to 30.3 minutes
   and about 76 job-minutes in all, within a factor of 1.5 either way: the same suites on the
   same 4-core, 16 GB shape, and the matrix's `isa=arm` read 516 s against the defaults' 571.
   Ratio 1, since it is a measured analogue and not an estimate (`dev/varka_calibration.py`'s
   table has no row of this kind).
3. The Saturday run grows by 6 jobs on vecbricks/varka's 20 slots; its 43 jobs (the build, 36
   sweeps, 6 AVX2 shares in run 46132935727) already queue past 20, so the run's wall time moves
   by under 30 minutes.

## 7. Risks

1. **A green run that ran nothing.** The step lists the suites and refuses an empty share
   (`varka-sweeps.yml:283-288`); `ArmStep` checks that each share runs.
2. **The x86-built classpath on Arm.** Settled by the Arm sweep jobs, which run from the same
   archive (run 46132935727).
3. **A slow Arm runner.** The job's 90-minute timeout is the `avx2-128` job's; the longest share
   took 30.3 minutes there.
4. **The same test cancels on Arm that a reader then takes for a pass.** The summary prints each
   share's `FAILED` lines only; 712b's section 9 lists the cancels against prediction 1.

## 8. Sequencing

Two parts. 712a first; 712b after its first run, on its result. Question 3 (an Arm benchmark) is
not a part. *31 December 2026:* a third, 712c, after 712b: the guard of a test that row 811 added
to a suite of 712b's (section 9).

### 8.1 Part 712a, the build sheet

**Sheet refresh, 26 December 2026** (master at `a33e9ed4b1f`). Steps B0 1 to 6 print what the
sheet says, and the `avx2-128` job still reads as step 2 quotes it. What moved: the branch is
`varka-712a`, in the lead's worktree (the branch line below and step 0); milestone 9 has started,
so the wait for the owner's word is over; row 712 is the file `rows/712.md`, not a line of
`PLAN.md` (section 4 and step 8), written with no pull request number. Step 9's dispatch names `-R vecbricks/varka`, while branches are pushed to the
fork only, so the lead picks the repository; the workflow takes a dispatch on either.

One fact of sections 1, 2 and 6.1 is narrower than written. The matrix plans its `isa=arm` bins
from `--list-suites` without `--defaults`, so it leaves out the suites of `dev/varka_matrix.sh`'s
`EXCLUDED`. This job lists with `--defaults`, as `avx2-128` does, and leaves out the four of
its `timing` pattern and `VarkaWidthAuditSuite`, which is red on this runner by design:
`varka-width-audit.yml` takes that census there and lets it fail, for `CAST(y1 AS FLOAT)`. So it
also runs the other eleven excluded suites, which `isa=arm` never ran. Two of them (the operator
census, the math binding) have a workflow that runs on aarch64; prediction 1 has no earlier Arm
reading for the rest.

- **Title:** `[VARKA-712] Run the Varka suites on Arm every week on master`
- **Branch:** `varka-712a-arm-weekly`, from `origin/master`. **Builder:** Sonnet-class.
- **Size:** about 145 counted lines (`dev/varka_msg_check.py size`): step 1 about 6, step 2
  about 90 (the `avx2-128` job is 88 lines with its comment, `varka-sweeps.yml:228-313`), step 3
  about 2, step 4 about 2, step 5 about 4, step 6 about 38, the row's line of step 8 about 2.
  Section 9 is the lead's, after the dispatch of step 9.
- **Commit trailer:** exactly `Generated-by: Claude Code (<model>)` and no other trailer;
  `python3 dev/varka_msg_check.py commit <file>` checks it.
- **No JVM, no generated file.** Nothing here reads or writes a file of
  `dev/varka_regen_generated.sh`; no sbt line runs. The hand-kept lists it touches are named in
  step 5; it adds no IR node, option, expression or suite.

**Step 0, the worktree.** `git fetch -q origin master`, then
`git worktree add --no-track -b varka-712a-arm-weekly ../varka-712a-arm-weekly origin/master`, and
in it `dev/varka_precommit.sh --install-hook`.

**B0, the premises, before any edit.** Each prints what it says, or stop and report:

1. `grep -c '^  avx2-128:$' .github/workflows/varka-sweeps.yml` prints `1`.
2. `grep -c -E '^  arm:$|arm_defaults' .github/workflows/varka-sweeps.yml` prints `0` (grep exits
   1 on a count of 0; that is expected).
3. `grep -c '    needs: \[build, sweep, avx2-128\]' .github/workflows/varka-sweeps.yml` prints `1`.
4. `grep -c "    if: inputs.avx2_128 != 'only'" .github/workflows/varka-sweeps.yml` prints `1`.
5. `grep -c '^AVX2_STEP = "Run this share under AVX2 at 128 bits"$' dev/varka_bin_units_test.py`
   prints `1`, and `grep -c 'def run_avx2_step(part, suites, module="catalyst"):'
   dev/varka_bin_units_test.py` prints `1`.
6. `python3 dev/varka_bin_units_test.py --selftest` ends `varka_bin_units_test selftest: ok`.

**Steps.**

1. `varka-sweeps.yml`, the dispatch inputs: directly after the `avx2_128` input's last line
   (`default: 'no'`, line 68), add, indented as `avx2_128:` is (8 spaces):

          arm_defaults:
            description: 'The suites at the defaults on the Arm runner (ubuntu-24.04-arm): no, also (beside the sweeps) or only. A scheduled run always runs them beside the sweeps.'
            type: choice
            options: ['no', 'also', 'only']
            required: false
            default: 'no'

2. `varka-sweeps.yml`, the new job: copy the whole `avx2-128:` job, from its comment block
   (`# The Varka suites at the defaults under AVX2 at 128 bits (VARKA-564), ...`) through the
   last line of its `Upload the reports` step (`retention-days: 30`), and paste the copy
   directly after the original, one blank line between. In the copy only:
   - the comment block becomes

         # The same Varka suites at the defaults on the Arm runner (VARKA-712), with no JVM flag,
         # so at the width the runner's JVM chooses, which the platform record below prints;
         # aarch64 lowers two-lane masks, so nothing is refused for the host there
         # (VarkaKernelPlan.twoLaneMasksFallBack). The same shares as the job above, by the
         # committed weights (dev/varka_suite_shards.py --job), each over two JVMs. The option
         # matrix's `isa=arm` platform runs these suites for each pull request it is dispatched
         # for; this is master's run.

   - `avx2-128:` becomes `arm:`;
   - `name: "AVX2 at 128 bits: ${{ matrix.module }} ${{ matrix.part }}"` becomes
     `name: "On Arm: ${{ matrix.module }} ${{ matrix.part }}"`;
   - the `if:` becomes

         if: >-
           github.event_name == 'schedule' || inputs.arm_defaults == 'also'
           || inputs.arm_defaults == 'only'

   - `runs-on: ubuntu-latest` becomes `runs-on: ubuntu-24.04-arm`;
   - the two comment lines above `Record the CPU and the vector width` become
     `# The runner's CPU and the JVM's own vector width, which the summary's reader needs.`;
   - every `target/varka-avx2-128` becomes `target/varka-arm`, in 7 places: the platform `dir`,
     `--out`, the summary's `grep` and the four upload paths;
   - `- name: Run this share under AVX2 at 128 bits` becomes `- name: Run this share on Arm`;
   - in that step's `run:`, the line
     `--platform isa=w128 --jvm-arg -XX:UseAVX=2 --jvm-arg -XX:MaxVectorSize=16 || status=$?`
     becomes `--platform isa=arm || status=$?`, so `skips.tsv`'s `isa=arm` lines apply as they
     do in the option matrix's `isa=arm` bins (the x86 job's `--platform isa=w128` came on
     19 December 2026, after its runs ignored the `isa=w128` lines);
   - in the run step's comment, the closing sentences about `VarkaEmittedBytesSuite` and
     `--platform isa=w128` become: `VarkaEmittedBytesSuite is left out too: it pins the
     production bytes at the host's width, which on this runner is two long lanes. --platform
     isa=arm names the run as the matrix's isa=arm bins do, so skips.tsv's isa=arm lines apply.`;
   - `echo "## AVX2 at 128 bits: $MODULE $PART, exit $status"` becomes
     `echo "## On Arm: $MODULE $PART, exit $status"`;
   - `name: varka-avx2-128-${{ strategy.job-index }}` becomes
     `name: varka-arm-${{ strategy.job-index }}`.
   Then `sed -n '/^  arm:$/,/^$/p' .github/workflows/varka-sweeps.yml | grep -c 'avx2\|AVX2\|UseAVX'`
   prints `0` (and exits 1, which is expected), and `diff <(sed -n '/^  avx2-128:$/,/^$/p' .github/workflows/varka-sweeps.yml)
   <(sed -n '/^  arm:$/,/^$/p' .github/workflows/varka-sweeps.yml)` shows only the changes above
   (the comment block sits above each job's key, so the diff starts at the key). The comment
   inside the run step about the suites that measure the JIT stays as it is in the copy.
3. `varka-sweeps.yml`, the `sweep` job: `if: inputs.avx2_128 != 'only'` becomes
   `if: inputs.avx2_128 != 'only' && inputs.arm_defaults != 'only'`. (With both `only`, no sweep
   runs; that is meant.)
4. `varka-sweeps.yml`, `report-failure`: `needs: [build, sweep, avx2-128]` becomes
   `needs: [build, sweep, avx2-128, arm]`. Its action reads `toJSON(needs)` and takes any key,
   so nothing else changes there.
5. `varka-sweeps.yml`, the header: after line 42, the paragraph that ends `either checks the
   same lowering.`, and before `name: Varka sweeps`, with no blank line, add one comment line
   `#` and

       # And every Saturday, by the owner's word of 29 November 2026 (VARKA-712): the same suites at
       # the defaults on the Arm runner, whose answers the option matrix's `isa=arm` platform checks
       # only for the pull requests it is dispatched for.

   That header and the comments above the `avx2-128` and `arm` jobs are the only prose lists of what the workflow runs;
   `sql/varka/.agents/tools.md` and `skills/` name the workflow without its jobs (check:
   `git grep -n 'AVX2 at 128 bits' -- sql/varka/.agents sql/varka/skills` prints nothing).
6. `dev/varka_bin_units_test.py`:
   - after `AVX2_STEP = ...` add `ARM_STEP = "Run this share on Arm"`;
   - `def run_avx2_step(part, suites, module="catalyst"):` becomes
     `def run_avx2_step(part, suites, module="catalyst", job="avx2-128", step=AVX2_STEP):`, and
     in its body `doc["jobs"]["avx2-128"]["steps"]` becomes `doc["jobs"][job]["steps"]` and
     `if s.get("name") == AVX2_STEP` becomes `if s.get("name") == step`;
   - `run_avx2_step` keeps its name, so the AVX2 tests stay as they are; only its two new
     parameters serve the Arm step. After the class `Avx2Step`'s last test (before `def main`,
     two blank lines on each side), add the class below, written at column 0 for `class` and 4
     for `def` (it is shown indented by this list):

         class ArmStep(unittest.TestCase):
             SUITES = Avx2Step.SUITES

             def run_arm(self, part, suites):
                 return run_avx2_step(part, suites, job="arm", step=ARM_STEP)

             def test_the_three_shares_run_every_suite_once_with_no_flags(self):
                 ran = []
                 for part in ("0/3", "1/3", "2/3"):
                     status, args = self.run_arm(part, self.SUITES)
                     self.assertEqual(status, 0, args)
                     self.assertNotIn("--jvm-arg", args)
                     self.assertTrue(has_run(args, "--out", "target/varka-arm"), args)
                     ran.extend(args[args.index("--suites") + 1].split(","))
                 expected = sorted(s.rsplit(".", 1)[-1] for s in self.SUITES if "Assembly" not in s)
                 self.assertEqual(sorted(ran), expected)

             def test_a_failing_share_fails_the_step(self):
                 statuses = [
                     self.run_arm(part, self.SUITES + ["p.FAILSuite"])[0]
                     for part in ("0/3", "1/3", "2/3")
                 ]
                 self.assertEqual(sorted(statuses), [0, 0, 3])

   - in the module docstring, after `fail its job.` (line 37), add, wrapped under 100 characters:
     And for its Arm twin, `Run this share on Arm` (VARKA-712), which must pass no JVM flag.
7. Checks: `python3 dev/varka_bin_units_test.py --selftest` ends `ok`;
   `python3 -c "import yaml,sys; yaml.safe_load(open('.github/workflows/varka-sweeps.yml'))"`
   exits 0; with the files staged, `PATH=$HOME/.venv-ruff/bin:$PATH dev/varka_precommit.sh`
   passes; `ruff format` may rewrap the class, which is fine.
8. Once the pull request exists, a second commit: the row (`m9/PLAN.md` row 712) gets "712a built on `varka-712a-arm-weekly`, PR #<n> open";
   the lead writes "merged as #<n>". The words go in the row's state, directly before
   `**Done when**`.
9. After the push, the lead dispatches `gh workflow run varka-sweeps.yml -R vecbricks/varka
   --ref varka-712a-arm-weekly -f arm_defaults=only` only on the owner's word (CI is the owner's
   to start), reads its six Arm jobs (the build job runs on x86 beside them) and fills section 9 with the run's id, each job's minutes and its cancels,
   scored against 6.1.

## 9. Outcome

**712a**: built on `varka-712a`. `varka-sweeps.yml` has the `arm` job and the `arm_defaults`
input, and `dev/varka_bin_units_test.py` has `ArmStep` for the job's step, run against the stub
runner. No Arm run of the job has been made: the predictions of 6.1 are not scored.

**712b**: built on `varka-712b-arm-tests`, below.

*29 December 2026.* 712a merged as #2362. The first scheduled run with the `arm` job is
[51921295888](https://github.com/vecbricks/varka/actions/runs/51921295888) (26 December, master
`f274d3fccf6`). Before it, on 25 December, the branch was dispatched on MaxGekk/spark with
`arm_defaults=only`
([51860937079](https://github.com/MaxGekk/spark/actions/runs/51860937079), `950f5550e97`); 6.1
names that dispatch, so it is read too. This corrects the sentence above that no Arm run has been
made. Both ran on Neoverse N2 with `MaxVectorSize=16 UseSVE=2`.

The scheduled run's six jobs, by their matrix tables and job times:

| job `On Arm:` | tests ok | cancelled | failed | minutes |
|---|---|---|---|---|
| catalyst 0/3 | 516 | 60 | 0 | 17.0 |
| catalyst 1/3 | 907 | 74 | 0 | 13.0 |
| catalyst 2/3 | 570 | 104 | 0 | 12.9 |
| sql 0/3 | 3403 | 144 | 0 | 3.2 |
| sql 1/3 | 670 | 4 | 0 | 8.1 |
| sql 2/3 | 976 | 24 | 0 | 15.9 |
| all | 7042 | 410 | 0 | 70.0 |

The dispatch ran 272 suites to the scheduled run's 276: 7023 ok, 410 cancelled, none failed, the
same cancelled tests, 71 job-minutes, 2.9 to 17.3 minutes a job.

### 6.1, scored

The run has no x86 job at the runner's own flags, so "Arm-only" here means against the same run's
six `avx2-128` jobs, which run the same suites on x86.

1. **Half right.** No test failed. The Arm-only cancels are 25, not six. Thirteen are of the six's
   three suites: `VarkaTwoLaneDefault128Suite` has 11 where section 2 counted 4. Of the other
   twelve, eleven are not in section 2 and one, the census's `UseAVX` cancel, it names as outside
   the matrix. They are `VarkaLongRangeAllocationSuite` and `VarkaLongRangeWideAllocationSuite`, one each
   ("UseAVX is an x86 flag"); `VarkaSinCosPortSuite` and `VarkaMathCompilerSuite`, three each
   (`SIN`'s port is not exact on this host); `VarkaMathExactSuite`, two (`Math.pow` is an x86
   stub, `Math.tanh` is fdlibm there); `VarkaOperatorCensusSuite`, two ("UseAVX is an x86 flag",
   "a host of 128 bits prefers one of the two").
2. **The total held, the range did not.** 70.0 job-minutes against 76, a ratio of 0.92. The
   shortest job took 3.2 against 4.9 (0.65) and the longest 17.0 against 30.3 (0.56): Arm was
   faster by more than the factor of 1.5 at both ends. The same run's `avx2-128` jobs took 110
   job-minutes, 2.9 to 46.1, so the suites have grown since run 46132935727.
3. **Six more jobs, held; the wall time is not cleanly measured.** The run had 76 jobs, against
   70 in the scheduled run of 19 December (50460692623). Its wall time was 272 minutes against
   296 there, with as many sweep jobs (62), but that run failed and was on another commit. The
   sweeps were 36 when the prediction was written. 70 job-minutes on 20 slots are 3.5 minutes.

### The tests of section 2 item 3, on Arm

| test | Arm reading, or why none |
|---|---|
| `VarkaTwoLaneDefault128Suite` | 11 tests cancel, "not x86: the refusal does not apply": they test a refusal aarch64 does not make, under flags it ignores. The answer on Arm, false, is read: the suite's `sessionDefault` and `VarkaTwoLaneHost128Suite` passed, both asserting it for the host fact and the session's default, and `VarkaTwoLaneConditionSuite`'s `hostTest` passed on a built aarch64 reading. |
| `VarkaDecimalRemainderAllocationSuite` | No reading: it cancels, "UseAVX is an x86 flag". Its reason, corrected in 712b: split F is built for x86 alone. |
| `VarkaHostIsaSuite.realRead` | **Neither.** It cancels, "the feature list is read only where the x86 matcher exists", and the passing test of an aarch64 list builds its own reading, so nothing in the suite reads the Arm host. 712b adds the test that does. |
| `VarkaAvx2SelectSuite.runsUnderAvx2` | Passed, asserting nothing: its body is under `if` x86, and its flag is x86's. The suite's five selects ran and passed. |
| `VarkaShapeCacheSuite`, the AVX level | Passed, asserting only that the level is not below "unknown": aarch64 has no `UseAVX`. |
| `VarkaWidthAuditSuite`, two x86-only readings | Not in this job. Both admit a known refusal on x86 alone, so on aarch64 they admit nothing. `varka-width-audit.yml` runs the suite there, and in its run [52017040693](https://github.com/vecbricks/varka/actions/runs/52017040693) (`165a3cc92c8`) the invariant test stopped before applying either (below). |
| `VarkaOperatorCensusSuite`, the `UseAVX` cells | `hostFactUnderAvx2` cancels, "UseAVX is an x86 flag". The reading at the host's own flags, "the host fact agrees with the conversion cells", passed. |
| `VarkaMathBindingProbe` | Not a test. `VarkaMathBindingSuite`, which runs it, passed its three tests. |

**The width audit's Arm job is green over a failed suite**: "The width audit on Arm", below.

### 712b, built on `varka-712b-arm-tests`

No Arm run of it has been made; the compile and the scripts' self-tests are what was run.

**The host read.** `VarkaHostIsaSuite` has an aarch64 test beside `realRead`: the read succeeds,
the list names `asimd`, the 64-bit conversions are instructions and do not fall back, and the
width is the preferred long species'. No answer reads a name of an aarch64 list, so `asimd` is
there to tell a list from an empty string. It is true of the runner: the operator census of run
52017040693 records its list, `fp, asimd, evtstrm, ... svebitperm, sve2`. The SVE names are not
asserted, since nothing in Varka reads them.

**The allocation tests.** The allowance all three use is not an x86 reading. It is
`VarkaAllocationSampler.suspect`, which production asks on every host: 4096 bytes a call and one a
row, 8192 for the tests' 4096 rows. One heap vector a lane group is an array of `n` longs for `n`
rows, more than 8 bytes a row and 32768 a call, so the bound tells the two apart at any width.
What was x86's is whether each loop has a reason to run on Arm.

| test | on x86 it protects | on Arm |
|---|---|---|
| `VarkaLongRangeAllocationSuite`, two lanes | the pass at the runners' narrow width, no form of it running as the Vector API's Java fallback | **Held to the allowance.** The same risk: `VarkaKernelRunner` calls the pass on every host, at two lanes here. `aarch64_vector.ad` has a rule for a long `min` and `max` on NEON and on SVE, and the operator census reads the long shift as an instruction |
| the same suite, batches of different kinds in turn | the same pass, called for a kind of batch C2 did not compile it for | **Held to its bound**, 4096 bytes for 10,000 calls: 1000 calls of a kind that made one object each would be over it, since no object is under 5 bytes |
| the same, its form that makes a mask | held at four lanes, left out at two | **Printed, not held.** The pass never picks it off x86 (`LongRangeOps.NO_MASK`), and `aarch64_vector.ad` makes a mask from a word only with `svebitperm`, which the N2 has and a Neoverse V1 or N1 has not |
| `VarkaLongRangeWideAllocationSuite`, four lanes | the masked form where it is the default | **Cancels, with the true reason**: the runner has two long lanes and no flag gives it four. It runs on an Arm host of 256 bits |
| `VarkaDecimalRemainderAllocationSuite` | split F after other vector code | **Stays on x86.** Split F is the form for a host whose two long lanes have no compare, blend, mask or rearrange (`m8/VARKA-604.md` 3.1); no main class calls its helper yet, and row 604 plans the call for x86. Its comment says that the allowance stays if that changes |

The masked form's reading is a line `VARKA-ALLOCATION-READING` in the job's summary. If the runs
read it under the allowance, the bound is the allowance and the host is one with `svebitperm`;
that is worth a test only if the pass is ever to pick the form there.

**The summary.** The `arm` and `avx2-128` steps list the failures of the JUnit reports, the aborted
suites and the JVMs that did not finish (`dev/varka_matrix_report.py --failures`), in place of
every log line that says `FAILED`. Two kinds of line showed under green shards: the failure
`VarkaSuiteHarnessSuite` plants in a child JVM, and an error condition's name
(`EXPRESSION_DECODING_FAILED`) in sql 1/3. The report that `dev/varka_matrix.sh` prints in a job's
log still lists the planted line.

### The width audit on Arm

Read from run [52017040693](https://github.com/vecbricks/varka/actions/runs/52017040693)
(26 December, `165a3cc92c8`), its artifact and the suite's source. This replaces what was written
here first, that the cause is not the one 8.1 gives: both are there, and the first hid the second.
The files are `results/VARKA-712-width-audit-52017040693-aarch64.json`,
`results/VARKA-712-census-52017040693-aarch64.json` and, for the run of 31 December,
`results/VARKA-712-width-audit-52996711274-aarch64.json`.

**When it runs.** Not weekly: on a push that touches its paths, and on dispatch. The aarch64 job's
suite passed on 23 November (run 45197749607) and failed the same test on 8, 19 and 26 December
(48160367956, 50445198114, 52017040693), each under a green job. The runs between were not read.

**Why it is green.** `continue-on-error` is not what hides it: the step ends in `| tail -60` with
no `pipefail`, so its own result is `tail`'s and even the step's outcome reads success. The tail
held the stack trace and not the message.

**Which shapes.** The compiler declines 52 of 1107 on Arm. Eight decline at the defaults' unknown
emit level, which the test admits. The other 44, all decimal, decline as "exceeds the emitter's
fused budget". The committed 128-bit column records every one of them too, with an x86 two-lane
reason (18 as a filter's condition, 17 as a decimal operand, 9 as a rescale or checked operation),
and records them as fused at 256 and 512 bits.

**The reason.** The budget is the chain cap: a tree of the long lane alone may be 64 levels high
where the long vector has 256 bits or more and 16 where it has 128
(`VarkaEmitBudget.LONG_LANE_DEEP_MIN_BITS`). On x86 the two-lane refusal comes first and hides it.
`sql/varka/matrix/skips.tsv` names each of the 44 in its `isa=arm` lines, with heights of 25 to 62
levels for those it measured, so the option matrix knew them and the audit did not. `VARKA-713.md`
9.1 met the same cap in the decimal benchmark.

**Is each decline right?** No answer is wrong: a declined shape runs on Spark's row path. It is a
lost speed-up, and a large one if the kernels run on Arm as their neighbours do. The cap at 128
bits rests on an x86 reading (`m8/VARKA-620.md` 9: the `BIGINT` chain on an EPYC 7763 at two
lanes, 6.4 to 9.3 times slower than the row path), where the masks run as Java. Arm lowers them.
Two runs on the N2 time five of the 44 shapes, all on the row path:

| `VarkaDecimalBaselineBenchmark`, a value, no nulls | EPYC 7763, 256 bits | Neoverse N2, two runs |
|---|---|---|
| `DECIMAL(20, 2)` times `BIGINT` | 21.9X | 1.0X, 1.0X |
| `DECIMAL(38, 2) x * w` | 25.9X | 1.0X, 1.0X |
| `DECIMAL(19, 8) x * y`, its scale cut | 29.9X | 1.0X, 1.0X |
| `DECIMAL(38, 10) x * y`, its scale cut | 19.7X | 1.0X, 1.0X |
| `DECIMAL(38, 10) x + y`, its scale cut | 34.6X | 1.0X, 1.0X |
| for comparison, fused on both: `DECIMAL(20, 2) x * y`, `y` a `DECIMAL(17, 2)` | 32.2X | 21.2X, 19.6X |

No run has fused one of the 44 on Arm, so the gain is not measured.

**What the first assertion hid.** Two checks of the same test follow it.

- The refusals. From the artifact it would have failed on one shape, `CAST(y1 AS FLOAT)`, with
  `not supported: arity=1 op=cast#513/4 vlen1=2 etype2=byte ismask=0`; no other shape has a
  refusal. That is 8.1's cause. It is a slow form and no wrong answer. The same line comes and
  goes on x86 with what C2 compiled before it (`m8/rows/732.md`), so whether it is the core's or
  the compile order's is not read.
- The unread feature list, which is asked on x86 alone.

One more check is empty in every regenerating run, this job's on x86 too: "a forced 128-bit census
declines exactly what the census records" reads the file that the same run has just written, so on
Arm it compared the census with itself and passed.

**Built here.** The test runs all its checks and fails once with every finding. The workflow names
a failed test and its message in the job's summary, puts a warning on the run's page, and says so
when the suite did not finish, where the census that is uploaded would be the committed one. The
census's summary counts the declines apart from the lines that are no verdict. The job stays green.

**The ways to make it visible**, with what each costs:

| way | for | against |
|---|---|---|
| 1. The summary and a warning (built) | no new file; a reader of the run sees it | nobody is told; the same 44 are named on every run, so a 45th is easy to miss |
| 2. A committed Arm list, the declines and refusals of the N2 runner | the test compares with it, so only a change fails, and a stale line fails too | one more generated file, taken from a runner's artifact; each deep decimal row moves it, as it moves `skips.tsv` |
| 3. The job red on a finding | cannot be missed | red from the first day and on every push without 2 |
| 4. An issue on a finding, by the sweeps' `report-failure` | reaches someone, blocks nothing | without 2 it opens on every push for the known set |

Way 2, and what may follow it, is filed as `m10/SCOPE.md` item 176. The cause, the cap itself, is
item 175: measured on the N2, and then set for aarch64. Neither is built in this milestone.

The operator census's step has the same `| tail` without `pipefail`. Its suite passed in this run.

### 712b, read on Arm

*31 December 2026.* 712b merged as #2551 on 30 December. This replaces "No Arm run of it has been
made" above. Its head was in the test branch of that day's batch, whose full matrix is
[52783554114](https://github.com/MaxGekk/spark/actions/runs/52783554114) of the fork (`e85f16dbe1b`).
Read from the JUnit files of its nine `isa=arm` bins: 7422 tests passed, 472 cancelled, none failed.
Six bins ran on a Neoverse N2 and three on a Neoverse V3, each with `MaxVectorSize=16 UseSVE=2`, so
GitHub's Arm runner is no longer one core. The suites below ran on the N2, but for
`VarkaTwoLaneConditionSuite` and `VarkaAvx2SelectSuite`, which ran on the V3.

| suite | bin | on Arm |
|---|---|---|
| `VarkaHostIsaSuite` | b004 | the read of the Arm host passed; the x86 read cancels, as meant |
| `VarkaLongRangeAllocationSuite` | b004 | the allowance and the batches of different kinds passed; the third test cancelled (712c) |
| the same, the form that makes a mask | b004 | `at most 0 bytes a call of 4096 rows, 2 long lanes on aarch64` |
| `VarkaLongRangeWideAllocationSuite` | b065 | three cancel: two long lanes and not four, and 712c's guard |
| `VarkaDecimalRemainderAllocationSuite` | b003 | cancels, "split F is the form built for x86 at two long lanes" |
| `VarkaTwoLaneDefault128Suite`, `VarkaTwoLaneHost128Suite`, `VarkaTwoLaneConditionSuite` | b065, b065, b060 | 11 of the first cancel, "not x86"; its session default and the other two passed |
| `VarkaAvx2SelectSuite`, `VarkaShapeCacheSuite` | b063, b059 | passed |

Section 2 item 3 names two suites outside the matrix. `VarkaOperatorCensusSuite` ran on the N2 in
the width audit's run below, 7 passed and 2 cancelled: its `UseAVX` cells hold x86's levels ("UseAVX
is an x86 flag", a true reason there), and "a host of 128 bits prefers one of the two" for the call
site of two species. `VarkaWidthAuditSuite` passes its two x86-only readings by design. Other suites
cancel on Arm too, such as `VarkaMathExactSuite` and `VarkaSinCosPortSuite`, where HotSpot's `Math`
is not the x86 stub; they are not item 3's.

The masked form read no allocation at all, so on this core C2 compiles it. Whether the pass should
take it there is a question of speed, which the Arm run of `VarkaLongRangeBenchmark` that row 811
still owes can answer (`VARKA-811.md` 9.7).

The width audit's Arm job says now what it hid. In run
[52996711274](https://github.com/vecbricks/varka/actions/runs/52996711274) (31 December,
`ca296d99ae5`) the page has the warning "The width audit's suite failed 1 test(s)", and the summary
"1 of 1286 shapes have a refusal, the compiler declines 57". They were 52 of 1107 on 26 December;
what the five more are was not read. The job is still green, by way 1 above.

So each test of section 2 item 3 has an Arm reading or its reason, and the row is **Done**. The
weekly run of 2 January 2027 is the first with 712b in it.

### 712c, built on `varka-712c-default-pass-arm`

Row 811 added a third test to `VarkaLongRangeAllocationSuite` after 712b was written: the default
pass over words all live, all null and mixed. It cancels off x86 with "UseAVX is an x86 flag", the
reason that 712b took from the other two. Of the suite's flags `UseAVX` alone is ignored on Arm;
`MaxVectorSize=16` gives a wider host two long lanes, and the runner's hosts have two. The guard is
now the suite's own, on the width alone. On Arm the default pass
skips nulls without a mask, the form that the batches of different kinds hold to the same bound
there, so I expect it to pass. No Arm run of it has been made: the `isa=arm` bins of its matrix are
the first, and must be green before it merges.

**Seen and not changed.** The same guard cancels more tests on Arm: the copy of 8-byte rows
(`VarkaCompactLongsAllocationSuite` and its wide twin) and the two of
`VarkaZoneBatchAllocationSuite`. The wide twin and the zone suite ask for four long lanes and would
cancel there on the width. The copy at two lanes could run, and whether C2 lowers it on Arm is not
known, so taking that guard away is a test of its own. And the third test above makes 125 calls of
each kind of batch in a round, against 1000 in the test of the mixed batches, so an object of 32
bytes in one kind alone would stay under its bound on any architecture. Both are for the next
change of those suites.

## 10. Questions for the owner

*Answered by the owner on 29 November 2026:* 1 yes, the weekly run (712a, as planned); 3 yes, an
Arm benchmark of the two-lane shapes is wanted, its host and plan to be a row of its own (the lead
recommends Graviton4 at 128 bits first, the host Spark users run, rented for the runs); 2, 4 and 5
no. The questions stay below as asked.

1. **Is the weekly run still wanted**, given that `isa=arm` has run every test in every option
   matrix since 5 November 2026? It catches what merges without a matrix, a sync and a runner
   image's change. Nightly instead of weekly would cost about 76 job-minutes a night on
   vecbricks/varka.
2. **The nightly fuzzer on Arm.** `varka-fuzz.yml` runs the IR fuzzer and the coverage
   composition fuzzer on x86 alone; C2's aarch64 lowering is a different back end. A shard on
   `ubuntu-24.04-arm` would be a part of its own.
3. **The Arm benchmark (item c), not planned here.** Every `TWO_LANE_*` shape fuses on Arm, and
   G7 ("no fused shape is slower than the row path on a measured host") has no Arm reading: the
   committed Arm timings are row 332's integral casts (3.1 to 6.4 times the row path) and none
   at the long lane. Graviton4 (Neoverse V2) has 128-bit SVE2 as the N2 runner does; Graviton3
   (Neoverse V1) has 256-bit SVE, where the long lane has four lanes; neither is a GitHub
   runner. Which host, and whether the answer is a decline of its own for Arm, is the owner's.
4. **An aarch64 table for the assembly gate** (`m4/VARKA-31.md` 3.1 invents none): the
   disassembler builds there already.
5. **Other option configurations on Arm.** The matrix runs only the defaults on Arm; a
   `lanesOverride` configuration on a 128-bit host emits species wider than the host, which the
   Vector API runs as its Java fallback, correct and slow.

## 11. What only a run settles

- Whether the first weekly run is green, and how long its jobs take (6.1, items 1 and 2).
- Whether `staysWithinTheAllowance` holds at natively two long lanes on the N2, and with which
  allowance (712b).
- Whether a shape fused at two lanes on Arm is slower than the row path (question 3).
