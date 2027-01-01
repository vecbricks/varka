# VARKA-713: The two-lane shapes measured on Arm against the row path

*Planned on 29 November 2026, by the owner's word of that day, as a plan only: milestone 9 has
not started (`m9/PLAN.md` section 1, decision 18), and no part is built before the owner's word.
Its code facts were checked on master `580cde992ba`. No JVM was started for this plan; the
scoring script of 8.2 was run on a committed Arm results file, with Python alone.*

## 1. Where this came from

On x86 at two 64-bit lanes C2 lowers no mask, so Varka declines there the shapes measured slower
than the row path: a filter's condition on a 64-bit lane (row 503), a decimal condition written as
a `BOOLEAN` output (row 596) and a decimal output of the lane pair (row 359), each a `TWO_LANE_*`
reason of `VarkaKernelPlan.hostRefusal`; and, through `DeclineSink.declinesTwoLaneChecks`, the
checked `BIGINT` operations (row 104), the day-time arithmetic of row 612, the decimal casts, and
row 710's `dt / k` and `make_timestamp_ntz` over a date column. The test is
`twoLaneMasksFallBack`, `host.x86() && preferredLongLanes <= 2`
(`VarkaKernelPlan.java:267-292`), so on aarch64 at 128 bits nothing is refused: every one of
those shapes fuses there, and no committed reading times one of them against the row path but
one, below. The plan of the weekly Arm run (VARKA-712, #1874, open; its section 2 and its
question 3) found this gap, and the owner answered its question 3 on 29 November 2026: an Arm
benchmark of the two-lane shapes is wanted, as a row of its own. This is that row.

G7 (`m9/PLAN.md` 1.1) is the bar: "No fused shape is slower than the row path on a measured host;
a shape that would be declines there." An Arm host is a host Varka runs on, and the row measures
it. It changes no code: what a reading asks for is a later row's change (3.3).

The owner chose the shape on 29 November 2026: GitHub's free Arm runners first; then a rented AWS
Graviton4 session only where the first step shows a loss, a ratio within the noise, or once for
a published number.

## 2. The admission check, done

Checked on `origin/master` `580cde992ba`, with `git grep`, `gh` and the committed files; no JVM.

**1. Varka has benchmarked on Arm before, four times, all through `benchmark.yml` but one:**

| record | what it timed | run | file |
|---|---|---|---|
| row 332 | the integral casts, 3.1X to 6.4X over the row path | fork run 42177946163, 6 November 2026 | `m8/results/VARKA-332-arm-measurement.txt` |
| row 359 | the decimal lane pair's hand loops (no row path) | fork run 42437050350 | `VarkaDecimalPairSpikeBenchmark-jdk25-runner-arm-128bit-results.txt` |
| row 587 | not a timing: whether `Math` differs from `StrictMath` on the runner | `varka-canary.yml` run 42612190576 | `m8/results/VARKA-587-math-host-arm.txt` |
| row 584 | `VarkaFloatingCastBaselineBenchmark`, the whole class at master `241125b2f37` | vecbricks run 45125874275, 23 November 2026, one job of 16 minutes | `VarkaFloatingCastBaselineBenchmark-jdk25-runner-arm-128bit-results.txt` |

Row 584's file holds the one reading of a two-lane shape on Arm: `DOUBLE filter
coalesce(CAST(x AS BOOLEAN), false)`, a `TWO_LANE_CONDITION` shape that the x86 two-lane host
declines, fused at 2.1X and 2.2X of the row path. The same file holds the run's noise: its
section `DOUBLE time_from_seconds(s), no nulls` runs the row path on both arms and reads 88 against
104 ms by best time, so one run of the N2 runner moves a section's ratio by up to about a sixth
with no change between the arms.

**2. `benchmark.yml` runs on Arm by dispatch, and checks the CPU.** Its `runner` input
(`benchmark.yml:63-67`, row 575) takes `ubuntu-24.04-arm`, "a Neoverse N2 with 128-bit vectors
only"; the benchmark job runs on `${{ inputs.runner || 'ubuntu-latest' }}` (`:283`). The step
"Probe the machine's CPU and vector datapath" runs `dev/varka_datapath.sh --expected-cpu`
(`:336-342`), which on aarch64 reads the model from `lscpu`, prints the annotation `Runner CPU:
<model>` (`varka_datapath.sh:72-81`), fails the job on another model, and skips the width probe
(`:112-121`). With `expected-cpu=Neoverse-N2` a job that ran is on an N2. GitHub's free Arm
runner is a Cobalt 100 VM with 4 vCPUs, CPU part `0xd49`, `UseSVE=2`, `MaxVectorSize=16`
(`m8/results/VARKA-587-math-host-arm.txt`, and VARKA-712's section 2). A dispatch of Varka
classes alone skips the TPC-DS data job (`skills/benchmarking.md`, "A dispatch of Varka classes
only skips the TPC-DS data job").

**3. What an Arm run records, and what it does not.** The workflow writes a provenance file
beside each results file (`benchmark.yml:407-447`) whose `cpu:` line is read from `model name` in
`/proc/cpuinfo`, which an aarch64 kernel does not have: both committed Arm provenance files hold
`cpu:` and spaces alone, and the harness prints `Unknown processor` in each section. The CPU is
the probe's annotation, as row 584's record took it. Row 689's part c premise (`VARKA-689.md`
section 3, fact 10) greps that `cpu:` line as it is, so this row does not change it; row 714
does, after that part (question 4).

**4. Where the files go.** `dev/varka_bench_sections.py restore` splices only into a runner file
of a CPU in its `RUNNER_SLUGS`, which holds the EPYC 7763 alone (`:147`), and refuses a run of a
runner-named class whose CPU check passed against another model (`:182-187`). So an Arm run is
dispatched without `sections`, its files come back as the artifact
`benchmark-results-<slug>-25-2.13-1` (`benchmark.yml:479-483`), and the files are named by hand:
`<Class>-jdk25-runner-arm-128bit-results.txt`, the spelling `skills/benchmarking.md` "Start
here" point 1 lists, and `-runner-arm-128bit-2-` for one more stored run. A run on another host
takes a name of its own (3.2).

**5. Which classes time a two-lane shape.** Eleven benchmark classes read the session's refusal
today (`git grep -l declineTwoLaneConditions -- 'sql/*Benchmark*.java'`). Two pass it to no section:
`VarkaIntArithmeticBaselineBenchmark` and `VarkaIntegralDivisionBaselineBenchmark` take the flag
and never read it (`:138`, `:155`). `VarkaBooleanOutputBenchmark` writes no note of what fused,
so its controls cannot be told from its row-path sections; its decimal outputs are also in
`VarkaTwoLaneLongBenchmark` and `VarkaDecimalBaselineBenchmark`. That leaves eight, and 710a
makes `VarkaTimestampNtzFieldsBaselineBenchmark` the ninth (item 7): the nine of 3.1.
`VarkaTimestampNtzArithmeticBaselineBenchmark` fuses nothing yet and is left out with them.

**6. How a fused section is told from the row path in a file.** `VarkaSqlBenchmarkBase` writes
a note before the first section for each section that fuses (`:636-690`): `fuses whole on the
varka on arm, so it times a kernel there` once every batch ran as a kernel, other texts for a
fallback; `VarkaTwoLaneLongBenchmark` notes each section's arm as `runs a Varka kernel` or `runs
Spark's row path` (`:192-195`, `:228`). A section with no note runs the row path on both arms.
So a script can read which sections time a kernel, and which are an in-run A/A, from the file.

**7. Row 710's sections.** 710a (`m8/VARKA-710.md` 8.1, not merged) adds the day-time sections
`dt / 1.5` and `dt / 2`, and makes `VarkaTimestampNtzFieldsBaselineBenchmark.sections` take the
refusal; on aarch64 the refusal is false, so `dt / 24`, `dt / 1.5`, `dt / 2` and
`make_timestamp_ntz(d, tm)` are `WHOLE` there and time a kernel. Step 1 waits for 710a.

What this check would have rejected: a step 1 on the laptop (x86 only); a run spliced into the EPYC
files; and reading the boolean-output class, whose file cannot say what it timed.

## 3. The design

### 3.1 Step 1: the nine classes on the N2 runner, twice

The lead dispatches `benchmark.yml` on master twice, the same nine classes in each, back to back so
that both runs read one commit (8.1). Each class is one job; the workflow runs six at a time. Every
class is in `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/`:

| class | the two-lane shapes it times | x86 128-bit file |
|---|---|---|
| `VarkaDayTimeIntervalBaselineBenchmark` | row 612's checked `abs(dt)`, `dt * 3`, `dt + dt2 - dt`; row 710's `dt / 24`, `dt / 1.5`, `dt / 2`; the filter control | EPYC 7763 |
| `VarkaTimestampNtzFieldsBaselineBenchmark` | row 710's `make_timestamp_ntz(d, tm)` | EPYC 7763 |
| `VarkaBigintArithmeticBaselineBenchmark` | row 104's checked `BIGINT` `+`, `-`, `*`, negation, `abs` in ANSI and TRY | EPYC 7763 |
| `VarkaDecimalBaselineBenchmark` | the decimal casts to `BIGINT` and between decimals, the `CAST(x AS BOOLEAN)` filter, the filters, the projected `x < y` (rows 350, 596, 359) | EPYC 7763 |
| `VarkaTimestampNtzBaselineBenchmark` | the `TIMESTAMP_NTZ` comparison filter (row 503) | EPYC 7763 |
| `VarkaTwoLaneLongBenchmark` | row 503's own probe: the `BIGINT` and `DOUBLE` filters, the boolean outputs, the ANSI sum, the decimal values | none (`m8/results/VARKA-503/` holds laptop runs) |
| `VarkaSplitFilterBaselineBenchmark` | the long conjunct of a split filter | none |
| `VarkaFloatingBaselineBenchmark` | the `DOUBLE` filters | EPYC 7763 |
| `VarkaFloatingCastBaselineBenchmark` | the `DOUBLE` filter of row 584's reading, again at one commit with the rest | EPYC 7763 |

The whole class runs, not the two-lane sections alone: every fused section on the N2 is a G7
reading, and the sections that run the row path on both arms are the run's own A/A.

**The reading** (the same as row 689's 4.10, by `Best Time(ms)`): a section's ratio is the least
best time of `spark row path (varka off)` over the two runs, divided by the least best time of
`varka on` over the two runs, the house's "run again and compared by minimums" applied to every
section, so that no one chooses which to run again. A class's **noise** `n` is the largest `|1 -
ratio|` of its sections that time the row path on both arms, and never less than 0.05 (the house
reads a tie as within 1.05, `VARKA-689.md` 4.10). The script of 8.2 prints both.

**The verdict of a fused section:** `win` at 1.3 or more (a gain one run could state, under
`.agents/measurements.md`'s rule); `clear` from `1 + n` up to 1.3 (a gain the two runs' minimums
state); `tie` above `1 - n` and under `1 + n`; `loss` at `1 - n` or less.

**The provenance.** Each committed file keeps the workflow's provenance, and the builder appends
one line: the probe's `Runner CPU: Neoverse-N2` annotation and the run's id, since the `cpu:` line
above it is blank on aarch64 (2, item 3).

**The files.** `sql/core/benchmarks/<Class>-jdk25-runner-arm-128bit-results.txt` for the first
run and `-runner-arm-128bit-2-results.txt` for the second, each with its `-provenance.txt`;
for `VarkaFloatingCastBaselineBenchmark`, which holds row 584's file under the first name, the
next two numbers, `-2-` and `-3-`, so row 584's quoted file stays as it is. The scored table is
`sql/varka/plans/m9/results/VARKA-713-arm-n2.txt`.

### 3.2 Step 2: two runs on a Neoverse V3, only on step 1's word

*Changed on 31 December 2026 by the owner's answer to question 6, which was written before the runs
were dispatched.* Step 2 is two runs of the split filter's class and of its control on GitHub's
Neoverse V3 runners, 128 bits, at step 1's commit `674eae7c474`: 53034993933 and 53035003560 of
MaxGekk/spark, from the branch `varka-713-v3-runs`. No machine is rented. The files are in
`results/`, as `VARKA-713-v3-<class>[-2]-results.txt` with a provenance file each, and their scored
table is `results/VARKA-713-arm-v3.txt`. They stand there and not beside the N2's in
`sql/core/benchmarks`, so that this change to a plan needs no option matrix. "When" below stands,
and so do the classes and the two runs of each. The rest is the Graviton4 session as it was planned,
and is not run. Where this plan says that the V2 decides, the V3 does.

**When.** Only if step 1 scores a fused section `loss` or `tie`, or once for a published number
(the post, row 676, on the owner's word). A step 1 of wins and clears ends the row without it.

**The host.** An AWS `c8g` instance: Graviton4, Neoverse V2, 128-bit SVE2, one thread a core (no
SMT). A virtualized size first, with at least 16 vCPUs and 32 GB for the build; a bare-metal size
(`c8g.metal-24xl` or `-48xl`) when the session's own noise `n` comes out above step 1's for the
same class. Region and size are the owner's, and so are the prices: this plan quotes none.

**How it runs** (8.3 is the runbook): a fresh instance of the Ubuntu release the runner runs
(`ubuntu-24.04-arm`), for arm64; the same JDK 25 build step 1's provenance names (Azul Zulu 25 for
aarch64), its archive checked against Azul's published SHA-256; an anonymous `git clone` of the
public `vecbricks/varka` at step 1's commit; `build/sbt sql/Test/compile`; each class run the
documented way, `dev/varka_bench_regen.sh core <Class> --no-narrow`, twice (a 128-bit host needs no
narrow companion, and the second run gives the minimums). The classes: each that holds a section
step 1 scored `loss` or `tie`, plus `VarkaFloatingCastBaselineBenchmark` as the control whose wins
must hold on the V2 too. The files come back to the laptop by `scp`, pulled from the laptop; then
the instance is terminated, not stopped, and its root volume goes with it.

**What is never on the instance:** a GitHub runner, a GitHub token, an AWS credential or an
instance role, and any key but the login key's public half. Nothing is pushed from it.

**The provenance:** the regeneration script's file (commit, date, JDK, kernel, load, canary, the
command), plus, by hand, the instance type from the instance metadata service, `lscpu`'s model
name (`Neoverse-V2`), the CPU part from `/proc/cpuinfo`, the threads per core, the AMI's name,
and the line `where: a rented AWS instance, run by hand; no GitHub runner; terminated after`.

**The files, named so that no one takes them for a runner's:**
`sql/core/benchmarks/<Class>-jdk25-graviton4-results.txt` and `-graviton4-2-results.txt`, each
with its `-provenance.txt`; no `runner-` in the name, so `dev/varka_bench_sections.py`, which
splices only into `-runner-<slug>-` files, never touches them. The scored table is
`sql/varka/plans/m9/results/VARKA-713-graviton4.txt`, from the script of 8.2 with the class's
`-runner-arm-` file as its third column's source. 713d adds the spelling to the list of
names in `skills/benchmarking.md`, "Start here", point 1, which is hand-kept.

### 3.3 The decision rule

What follows from each outcome. This row measures; every change below is a later row's, filed
when the reading asks for it, and none is built here.

| step 1 on the N2 | step 2 on the V2 | what follows |
|---|---|---|
| every fused section `win` or `clear` | not run | Nothing. G7 holds on the N2 for every shape read; the record says so in row 713's state. The `TWO_LANE_*` reasons' "on an x86 host" stays true. |
| a section `tie` | `win`, `clear` or `tie` | Nothing: a tie is not "slower" (G7), and a decline would trade nothing for nothing. |
| a section `loss` | `loss` too | A later row adds an aarch64 arm to the refusal of that section's family alone, at the site that declines it on x86 (`hostRefusal`'s kind, or the `declinesTwoLaneChecks` site), keyed by `VarkaHostIsa.Reading.arch()` (it has `x86()` and no aarch64 test yet), with its own reason text, a test on a planted aarch64 reading, and the class's section list taking it, as row 612's did. *31 December 2026, by question 6:* not for a shape that loses on x86 too. For that one no Arm decline is filed. |
| a section `loss` | `win`, `clear` or `tie` | No decline: the V2 decides (question 3, answered), and the shape loses on the free runner alone, not on the host Spark users rent. A note in the class's javadoc says so; a decline by CPU part would need a key no Varka code has. |
| any | `loss` on a shape the N2 scored `win` or `clear` | The same as row 3, read on the V2 alone: a later row declines it on aarch64, since the V2 decides (question 3). |

*31 December 2026:* the second column is read on the Neoverse V3 (3.2), which decides by the owner's
word. The reason that the fourth line gives, the host Spark users rent, is the V2's and was not
carried over.

A family is the reason that declines a section on x86: one of `TWO_LANE_CONDITION_REASON`,
`TWO_LANE_DECIMAL_VALUE_REASON`, `TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON`, `TWO_LANE_CHECK_REASON`,
the decimal casts' `TWO_LANE_REASON`, and row 710's two. The lead maps a losing section to its
family from the class's section list when the later row is filed.

The 1.3X rule ties in through the verdicts: a gain under 1.3X is stated from the minimums of two
runs, never one, and a ratio within `n` of 1 is called a tie and not a gain or a loss. Row 680's
gate is the EPYC 7763's, and takes no Arm arm unless this row reads a `loss` (question 5); a loss
puts that arm to row 680's plan.

### 3.4 What is deliberately unchanged

- Every compiler arm, the refusal and the session's default: this row emits nothing.
- `benchmark.yml`'s provenance `cpu:` line on aarch64 (2, item 3): row 689's part c greps it as
  it is; row 714 changes it after that part (question 4), and until then 3.1's hand line names
  the CPU.
- The x86 files of the nine classes, and row 584's Arm file.
- The zone conversions' Arm reading: row 689's part d, over classes this row does not run.
- The option matrix's `isa=arm` platform, which checks the answers, not the speed.

### 3.5 Registered op counts

None: no emitted code changes.

## 4. Files

| file | part | what |
|---|---|---|
| `sql/core/benchmarks/<Class>-jdk25-runner-arm-128bit[-2]-{results,provenance}.txt`, nine classes | 713b | the two N2 runs (3.1) |
| `sql/varka/plans/m9/results/VARKA-713-arm-n2.txt` | 713b | the scored table |
| `sql/varka/plans/m9/results/VARKA-713-v3-<class>[-2]-{results,provenance}.txt` | step 2 | the V3 runs (3.2) |
| `sql/varka/plans/m9/results/VARKA-713-arm-v3.txt` | step 2 | their scored table (until 31 December 2026 these two were the Graviton4's files, with a line in `sql/varka/skills/benchmarking.md` for their names) |
| `sql/varka/plans/m9/rows/713.md` (`PLAN.md` when 713b was built) | 713b, step 2 | row 713's state |
| `sql/varka/plans/m9/VARKA-713.md` | 713b, step 2 | section 9 |

## 5. Tests, and what each is for

No test: the row changes no code. The checks are the scoring script's own refusals (8.2: a section
missing from a run, or a class whose two runs name different commits, stops the builder), and
`dev/varka_quote_check.py`, which holds every number section 9 quotes to the committed files.

## 6. The measurement

Step 1: the nine classes, two runs each, on `ubuntu-24.04-arm` with `expected-cpu=Neoverse-N2`, JDK
25, at the defaults (no JVM option), at one master commit after 710a. The controls are each class's
sections that run the row path on both arms, which give `n`, and row 584's two `DOUBLE` filter
sections, read again. Step 2, if it runs: the classes 3.2 names, twice, on a `c8g` (since 31
December 2026 a Neoverse V3 runner, 3.2).

### 6.1 Predictions, registered before the run

1. **Every condition section wins on the N2**: each fused filter over a 64-bit lane, of the
   `BIGINT`, `DOUBLE`, `TIMESTAMP_NTZ` and day-time classes and of `VarkaTwoLaneLongBenchmark`,
   scores `win` at both densities. The x86 loss is the mask's Java fallback, which aarch64 does
   not take, and the one such shape read on Arm, row 584's `DOUBLE` filter, won at 2.1X and 2.2X.
2. **The checked forms of rows 104 and 612 win**, each at both densities: the same mechanism.
3. **At least one decimal section scores under `win`**: a decimal cast, a filter over a decimal
   or a projected `x < y` over one. Every decimal is read from Arrow's sixteen-byte slots by
   rearranges of two vectors, and row 359's Arm spike ran its form with those rearranges at about
   a fifth of the plain form's rate (section 1 of
   `VarkaDecimalPairSpikeBenchmark-jdk25-runner-arm-128bit-results.txt`). This is the prediction
   most likely to start step 2.
4. **`dt / 24` and `dt / 1.5` score `clear` or `win`, below the class's other fused sections**:
   each divides by a long constant twice, the pattern that lost at x86's two lanes. NEON has no
   64-bit multiply-high and SVE2 has one; which C2 uses at 128 bits is what the reading shows. A
   guess.
5. **`make_timestamp_ntz(d, tm)` wins at both densities.**
6. **The noise:** every class's `n` is under 0.20 (row 584's file read one A/A section a sixth
   off), and at least six of the nine are under 0.10.
7. **The jobs:** each under 90 minutes, the decimal class the longest; on the EPYC 7763 at 128
   bits that class took 59 minutes (run 46057448792), the day-time one 21 (run 46141665054), and
   row 584's Arm job 16. A measured analogue, so ratio 1 (`dev/varka_calibration.py`'s table has
   no row of this kind).
8. **Step 2 is started**, by prediction 3. If it runs, the V2 reads every section the N2 scored
   `win` as `win` too, and the decimal sections at least as well as the N2: the V2 has four
   128-bit vector pipes against the N2's two.

## 7. Risks

1. **A class's fuse check fails on Arm,** a section planned at four lanes that plans otherwise at
   two native lanes: the job fails with the check's message and no file. That is a finding, not
   a broken run; the builder stops and reports it, and the lead decides whether to dispatch that
   class again with `-f extra-java-options=-Dvarka.baseline.fuseCheck=false`.
2. **The two runs read two commits,** if a merge lands between the dispatches. The builder
   compares the provenance commits (8.2, B0); runs whose commits differ in `sql/*/src/main` are
   dispatched again.
3. **A noisy runner** makes `n` wide and a tie of every close section. Prediction 6 bounds it;
   a class with `n` above 0.20 is dispatched once more, and the minimums taken over three runs.
4. **The Graviton session leaves something behind.** 8.3's last steps terminate the instance and
   check that it and its volume are gone; nothing on it holds a credential to begin with.
5. **A Graviton file taken for a runner file.** The name has no `runner-` and its provenance says
   where it ran (3.2).

## 8. Sequencing

Four parts. 713a, the dispatches, is the lead's; 713b, the results and the scoring, a Sonnet-class
builder's, a results-only pull request the lead merges once green; 713c, the Graviton session, the
owner's or the lead's on the owner's word, and only on 3.2's condition; 713d, its results, a
Sonnet-class builder's. 713b waits on 713a, 713c on 713b's merge, 713d on 713c. The later row that
a loss asks for (3.3) is filed by the lead after 713b or 713d, and is not a part.

*31 December 2026:* 713c and 713d are not run. The V3's two runs stand in for the first, and 9.2 and
9.4 hold their record.

**The waits of 713a.** Milestone 9 has started (`sql/varka/plans/README.md`, "The milestone in
flight", names milestone 9, or the owner's word names this row), and row 710's part 710a has
merged:

    git fetch -q origin master
    git grep -c TWO_LANE_DAY_TIME_DIVIDE_REASON origin/master -- sql/catalyst/src/main  # 1 or more
    git grep -c -F 'new Section("dt / 2" + density' origin/master -- sql/core/src/test    # 1

### 8.1 Part 713a, the dispatches (the lead's)

From any checkout, twice, the second right after the first:

    C=VarkaDayTimeIntervalBaselineBenchmark,VarkaTimestampNtzFieldsBaselineBenchmark
    C=$C,VarkaBigintArithmeticBaselineBenchmark,VarkaDecimalBaselineBenchmark
    C=$C,VarkaTimestampNtzBaselineBenchmark,VarkaTwoLaneLongBenchmark
    C=$C,VarkaSplitFilterBaselineBenchmark,VarkaFloatingBaselineBenchmark
    C=$C,VarkaFloatingCastBaselineBenchmark
    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f jdk=25 \
      -f runner=ubuntu-24.04-arm -f expected-cpu=Neoverse-N2 -f class="$C"

No `sections`, no `create-commit`, no `extra-java-options`: the files come back as artifacts. A
job that fails the CPU check is rerun by `varka-bench-cpu-retry.yml`. Hand the builder of 713b
the two run ids, first run first.

### 8.2 Part 713b, the build sheet

- **Title:** `[VARKA-713] Record the two-lane shapes on GitHub's Arm runner` (61 characters).
- **Branch:** `varka-713b-arm-results`, from `origin/master`. **Builder:** Sonnet-class.
- **Size:** about 45 counted lines (`dev/varka_msg_check.py size`): the row's state about 5 and
  section 9 about 40; the results files do not count. Stop at 120.

No sbt and no JVM: this part downloads, renames, scores and writes. `<S>` below is your scratch
directory, `R1` and `R2` the two run ids the lead gave you, first run first.

**Step 0.** From the main checkout, `/home/max/proj/vecbricks-varka`: `git fetch -q origin master`;
stop if `git branch --list 'varka-713b*'` prints a branch. Then `git worktree add --no-track -b
varka-713b-arm-results ../varka-713b-arm-results origin/master`, and in it `dev/varka_precommit.sh
--install-hook`. Run everything below from that worktree's root.

**B0, the premises.** Each prints what it says, or stop and report:

1. `git grep -c 'TWO_LANE_DAY_TIME_DIVIDE_REASON' origin/master -- sql/catalyst/src/main`
   prints a count of 1 or more (710a merged).
2. For each of `R1` and `R2`: `gh run view <R> -R vecbricks/varka --json
   conclusion,headBranch,headSha --jq '"\(.conclusion) \(.headBranch) \(.headSha[0:11])"'` prints
   `success master <sha>`. Note both shas, and `git fetch -q origin <sha>` each. If they differ,
   `git diff --stat <sha1> <sha2> -- sql/catalyst/src/main sql/core/src/main` must print nothing;
   anything else is a stop (7, risk 2).
3. For each run: `gh run view <R> -R vecbricks/varka --log | grep -o 'Runner CPU: [^ ]*' | sort
   -u` prints the one line `Runner CPU: Neoverse-N2`, and `gh run view <R> -R vecbricks/varka
   --json jobs --jq '[.jobs[] | select(.name | startswith("Run benchmarks")) | .conclusion] |
   unique'` prints `["success"]`. A job the CPU retry reran is a later attempt of the same run
   id, so its provenance's `run:` link is the same; note the run's attempt count
   (`gh run view <R> -R vecbricks/varka --json attempt --jq .attempt`) in step 5's header.
4. `git ls-files 'sql/core/benchmarks/*-runner-arm-128bit*-results.txt'` prints the one line
   `sql/core/benchmarks/VarkaFloatingCastBaselineBenchmark-jdk25-runner-arm-128bit-results.txt`.

**Steps.**

1. Download each run into a new empty directory, and unpack each class's archive into one of
   its own:

        for k in 1 2; do
          R=$([ "$k" = 1 ] && echo "$R1" || echo "$R2")
          mkdir "<S>/run$k" && gh run download "$R" -R vecbricks/varka -D "<S>/run$k"
          for t in "<S>/run$k"/*/benchmark-results-25-2.13.tar; do
            d="${t%.tar}.d"; mkdir "$d" && tar -xf "$t" -C "$d"
          done
        done
        ls <S>/run1/*/*.d/sql/core/benchmarks/*-jdk25-results.txt | wc -l    # 9; run2 the same

2. Copy each class's two files into the tree under its Arm name. For each class `C` of 3.1's
   table, `F` = 1 and `G` = 2 except `VarkaFloatingCastBaselineBenchmark`, where `F` = 2 and `G`
   = 3; a suffix of 1 is no suffix:

        sql/core/benchmarks/C-jdk25-runner-arm-128bit-results.txt          (run 1, F = 1)
        sql/core/benchmarks/C-jdk25-runner-arm-128bit-2-results.txt        (run 2, G = 2)

   and each `-provenance.txt` beside its results file under the same suffix. Take them from
   `<S>/runK/*/*.d/sql/core/benchmarks/C-jdk25-results.txt` and `...-provenance.txt`; the
   directory name holds the class's slug. Copy nothing else from the archives.
3. Append one line to each of the 18 provenance files, with its own run id:

        cpu check:   Neoverse-N2, the "Runner CPU" annotation of run <R> (cpu: is blank on aarch64)

4. Write the scoring script, exactly as below, to `<S>/ratios.py`, and run it for each class:
   `python3 -I <S>/ratios.py <X> <run-1 file> <run-2 file> > <S>/C.txt`, where `<X>` is
   `sql/core/benchmarks/C-jdk25-runner-epyc7763-128bit-results.txt` when `git ls-files` lists it,
   and `-` when it does not (`VarkaTwoLaneLongBenchmark`, `VarkaSplitFilterBaselineBenchmark`). A
   line with `missing` in its second column is a stop: a section one run lacks.

        import re, sys
        RULE = re.compile(r"^={20,}\s*$")
        KERNEL = re.compile(r"times a (null-test )?kernel|runs a Varka kernel")
        ROW = re.compile(r"runs Spark's row path")
        ARMS = ("spark row path (varka off)", "varka on")
        def read(path):
            lines = open(path, encoding="utf-8").read().splitlines()
            notes, best, title = {}, {}, None
            for i, l in enumerate(lines):
                if RULE.match(l) and i + 2 < len(lines) and RULE.match(lines[i + 2]):
                    title = lines[i + 1].strip()
                    continue
                if title is None and ": " in l:
                    t, _, text = l.partition(": ")
                    kind = "row" if ROW.search(text) else "other"
                    notes[t] = "kernel" if KERNEL.search(text) else kind
                m = re.match(r"^(spark row path \(varka off\)|varka on)\s+(\d+)\s", l)
                if title and m:
                    best.setdefault(title, {})[m.group(1)] = int(m.group(2))
            return notes, best
        x86_notes = read(sys.argv[1])[0] if sys.argv[1] != "-" else None
        runs = [read(p) for p in sys.argv[2:]]
        out, noise = [], 0.05
        titles = list(dict.fromkeys(t for _, b in runs for t in b))
        for t in titles:
            if any(len(b.get(t, {})) != 2 for _, b in runs):
                out.append((t, "missing", "", 0, 0, 0.0)); continue
            kind = runs[0][0].get(t, "row")
            row = min(b[t][ARMS[0]] for _, b in runs)
            var = min(b[t][ARMS[1]] for _, b in runs)
            r = row / var
            if kind == "row":
                noise = max(noise, abs(1 - r))
            x86 = "n/a" if x86_notes is None else x86_notes.get(t, "row")
            out.append((t, kind, x86, row, var, r))
        print(f"# noise n = {noise:.2f}: the largest |1 - ratio| of the sections that time"
              " the row path on both arms, at least 0.05")
        print("# section | on Arm | x86 two lanes | row path best ms | varka on best ms"
              " | ratio | verdict")
        for t, kind, x86, row, var, r in out:
            if kind != "kernel":
                verdict = "-"
            elif r >= 1.3:
                verdict = "win"
            elif r >= 1 + noise:
                verdict = "clear"
            elif r > 1 - noise:
                verdict = "tie"
            else:
                verdict = "loss"
            print(f"{t} | {kind} | {x86} | {row} | {var} | {r:.2f} | {verdict}")

   Its check, before the real runs (zsh and bash alike):

        B=sql/core/benchmarks/VarkaFloatingCastBaselineBenchmark-jdk25-runner
        python3 -I <S>/ratios.py - $B-arm-128bit-results.txt $B-arm-128bit-results.txt | head -1

   prints `# noise n = 0.15: ...`, and the line of `DOUBLE filter coalesce(CAST(x AS BOOLEAN),
   false), no nulls` ends `| 82 | 38 | 2.16 | win`.

   A section with no note is one the class plans `NONE`: `VarkaSqlBenchmarkBase` notes every
   section that fuses (2, item 6), so it runs the row path on both arms and its ratio is noise.

   A section is a **two-lane shape** where the second column reads `kernel` and the third does
   not. The third column is the committed x86 file's, which may predate 710b: `dt / 24`, `dt /
   1.5`, `dt / 2` and `make_timestamp_ntz(d, tm)` (both densities) are two-lane shapes whatever it
   reads, since 710a declines them at x86's two lanes.
5. Write `sql/varka/plans/m9/results/VARKA-713-arm-n2.txt` (a results file, so it does not count
   toward the size): a header of what it is (row 713, step 1), the two run links and their attempt
   counts, the `commit:` line of a provenance file, `Neoverse-N2`, the JDK line of a provenance
   file, the dispatch command of 8.1 and the script's command; then, for each class in 3.1's order,
   a line `== <Class>` and the script's output; then a summary, per class: `n`, and the count of
   `win`, `clear`, `tie` and `loss` over its `kernel` sections, the same counts over its two-lane
   shapes, and every `tie` and `loss` line again. Use no character outside ASCII.
6. `sql/varka/plans/m9/VARKA-713.md` section 9: a subsection "9.1 Step 1, the N2 runner (713b)" with
   the summary's counts, each `tie` and `loss` by its title and ratio, 6.1's predictions 1 to 7
   scored one by one against the file (prediction 8 stays open), and the row of 3.3's table the
   reading falls in. How each prediction picks its sections: prediction 1's are the kernel sections
   whose query in the class's source has a `WHERE` (`grep -n 'WHERE'
   sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/<Class>.java`) in the day-time,
   `BIGINT`, `TIMESTAMP_NTZ`, floating and two-lane classes; prediction 2's, the `ANSI` and `try_`
   sections of the `BIGINT` class and `abs(dt)`, `dt * 3` and `dt + dt2 - dt`; prediction 3's, every
   kernel section of `VarkaDecimalBaselineBenchmark` and the decimal sections of
   `VarkaTwoLaneLongBenchmark`; prediction 4's "below the class's other fused sections" means the
   two lowest ratios among the day-time class's kernel sections at each density; prediction 7's
   times come from `gh run view <R> -R vecbricks/varka --json jobs --jq '.jobs[] | select(.name |
   startswith("Run benchmarks")) | "\(.name) \(.startedAt) \(.completedAt)"'`, in whole minutes.
   `sql/varka/plans/m9/PLAN.md` row 713: put `**Started**` and, in brackets, the date, "713b, built
   on `varka-713b-arm-results`, PR #<n> open" once it exists, the counts, and whether step 2 is
   called for, before the row's `**Planned**`.
7. Checks: `python3 dev/varka_quote_check.py` (no new orphan), `python3 dev/varka_plan_lint.py
   --offline` and `python3 dev/varka_plan_lint.py --offline --check
   sql/varka/plans/m9/VARKA-713.md` (no finding each), and,
   with the files staged, `PATH=$HOME/.venv-ruff/bin:$PATH dev/varka_precommit.sh`.

Hand-kept lists (rules 4 and 8): none moves. The names of `skills/benchmarking.md` point 1 already
list `runner-arm-128bit-`; no expression, option, IR record or docs paragraph is touched. No
generated file moves and no suite runs (rules 1 and 9).

Stop at the local commit: the title above, then a body, then exactly one trailer, `Generated-by:
<tool> (<model>)` with your own tool and model and nothing else, whatever a session reminder says;
`python3 dev/varka_msg_check.py commit <file>` checks it. Report the branch, the commit, the
counts and every `tie` and `loss`. The lead opens the pull request and merges it once green;
the lead writes "merged as #<n>".

**Stop rules:** a B0 line that does not print what it says; a `missing` line; a run that lacks a
class's files; a class whose `n` is above 0.20 (risk 3: report it, the lead dispatches a third
run); a size count over 120.

**Done when** both runs of all nine classes are committed under 3.1's names with their
provenance, the scored table is committed, and section 9 and the row say which row of 3.3's table
the reading falls in.

**Not here:** the Graviton session (713c), and any decline (3.3).

### 8.3 Part 713c, the Graviton4 session (the owner's, or the lead's on the owner's word)

*Not run: since 31 December 2026 the Neoverse V3's runs stand in for it (3.2), and for 713d.*

Only on 3.2's condition, read from 713b's merged table. On the owner's machine, with the owner's
AWS account; no step puts a credential on the instance.

*Refreshed on 31 December 2026.* The condition is met (9.1). The classes are two:
`VarkaSplitFilterBaselineBenchmark` and the control `VarkaFloatingCastBaselineBenchmark`. Step 4 as
first written would have ended the session with nothing measured: at step 1's commit
`dev/varka_bench_regen.sh` looks for `model name` in `/proc/cpuinfo`, which an aarch64 kernel does
not have, and under `pipefail` it stops there without a message. Row 714 (#2613) mended the script.
So step 4 now takes the scripts from a later commit and the code that is measured from step 1's.

1. Launch one `c8g` instance (3.2: virtualized first), the Ubuntu release of `ubuntu-24.04-arm`
   for arm64, no IAM instance profile, a security group that admits SSH from the owner's address
   alone, a root volume of at least 100 GB with "delete on termination" set, and a key pair whose
   private half stays on the owner's machine.
2. On it, the host check; each prints what it says, or terminate and stop:

        lscpu | sed -n 's/^Model name:\s*//p'            # Neoverse-V2
        grep -m1 'CPU part' /proc/cpuinfo                 # the V2's part; record it
        lscpu | sed -n 's/^Thread(s) per core:\s*//p'     # 1

3. JDK 25: the Zulu version step 1's provenance `jdk:` line names, its aarch64 `.tar.gz` from
   Azul's site, checked with `sha256sum -c` against the SHA-256 Azul publishes for it, unpacked,
   with `JAVA_HOME` pointed at it and `$JAVA_HOME/bin` put first on `PATH`. Then
   `java -XX:+PrintFlagsFinal -version | grep -E ' (MaxVectorSize|UseSVE) '` prints `16` and `2`.
4. With no credential, since the repository is public:

        git clone https://github.com/vecbricks/varka.git && cd varka
        git checkout 674eae7c474          # step 1's commit for both classes
        git checkout 067a23e5c67 -- dev   # the scripts of row 714; nothing measured is in dev/
        dev/varka_bench_regen.sh --selftest    # varka_bench_regen selftest: ok
        dev/varka_datapath.sh --cpu            # Neoverse-V2

   The provenance then reads `commit: 674eae7c474 (working tree dirty)`: the scripts are what
   differs, and step 8 says so. The words do not tell it from a changed source, so before step 7,
   and again after it, `git diff --stat HEAD -- . ':!dev' ':!sql/core/benchmarks'` must print
   nothing.
5. `export SPARK_LOCAL_IP=127.0.0.1`, then `build/sbt sql/Test/compile` once.
6. `dev/varka_bench_canary.sh --record`, once: the session's own canary baseline, which stays on
   the instance, so that each later run's canary says whether the host drifted during the session.
   If the canary cannot run on the host, step 7 passes `--force` as well, and its provenance then
   reads `canary: OFF`; say so in step 8's lines.
7. For each class 3.2 names, twice: `dev/varka_bench_regen.sh core <Class> --no-narrow` (it
   refuses a load above 1.0: wait, as `skills/benchmarking.md` "A queue of benchmark arms must
   wait out the previous JVM's load average" says), then move
   `sql/core/benchmarks/<Class>-jdk25-results.txt` and `-provenance.txt` to `~/out/` as
   `<Class>-jdk25-graviton4-results.txt` (first run) or `-graviton4-2-results.txt`, with the
   provenance under the same suffix.
8. Append to each provenance file, by hand: `instance:` the type, read from the instance metadata
   service (IMDSv2: `TOKEN=$(curl -s -X PUT http://169.254.169.254/latest/api/token -H
   'X-aws-ec2-metadata-token-ttl-seconds: 60')`, then `curl -s -H "X-aws-ec2-metadata-token:
   $TOKEN" http://169.254.169.254/latest/meta-data/instance-type`); `cpu model:` and `cpu part:`
   of step 2; `threads per core: 1`; `ami:` its name; `scripts: dev/ of 067a23e5c67`; `sources:
   as committed` if step 4's `git diff` printed nothing both times; and `where: a rented AWS
   instance, run by hand; no GitHub runner; terminated after`.
9. From the laptop: `scp -r <user>@<host>:out <scratch>/graviton4/`.
10. Terminate the instance (not stop), then check that its state reads `terminated` and that no
    volume of it is left; delete the session's key pair from the account if it was made for it.

Hand 713d's builder the directory and step 1's commit.

### 8.4 Part 713d, the build sheet (only after 713c)

*Not run: since 31 December 2026 the Neoverse V3's runs stand in for the session, and 9.2 is their
record (3.2).*

- **Title:** `[VARKA-713] Record the two-lane shapes on a Graviton4 host` (58 characters).
- **Branch:** `varka-713d-graviton4-results`, from `origin/master`. **Builder:** Sonnet-class.
- **Size:** about 40 counted lines: section 9.2 about 30, the row about 5, the benchmarking
  lesson's line about 3. Stop at 100.

No sbt and no JVM. `<D>` is the directory the lead gave you.

**Step 0.** As 8.2's step 0, with the branch `varka-713d-graviton4-results`.

**B0.**

1. `git ls-files sql/varka/plans/m9/results/VARKA-713-arm-n2.txt` prints the path (713b merged).
2. `ls <D>/*-jdk25-graviton4-results.txt | wc -l` and `ls <D>/*-jdk25-graviton4-2-results.txt |
   wc -l` print the same count, the number of classes 713c ran.
3. `grep -L '^cpu model: *Neoverse-V2' <D>/*-graviton4*-provenance.txt` prints nothing, and
   `grep -l '^where: a rented AWS instance' <D>/*-graviton4*-provenance.txt | wc -l` prints twice
   that count.
4. `grep -h '^commit:' <D>/*-graviton4*-provenance.txt | sort -u` prints one line, with the sha
   `674eae7c474`, which `VARKA-713-arm-n2.txt` names for both classes, and `(working tree dirty)`
   (8.3, step 4), and `grep -L '^sources: as committed'` over the same files prints nothing.

**Steps.**

1. Copy the files from `<D>` to `sql/core/benchmarks/` under their names.
2. Write 8.2's script to `<S>/ratios.py` and run it per class: `python3 -I <S>/ratios.py
   sql/core/benchmarks/C-jdk25-runner-arm-results.txt
   sql/core/benchmarks/C-jdk25-graviton4-results.txt
   sql/core/benchmarks/C-jdk25-graviton4-2-results.txt` (the third column then reads the N2's
   class of each section; for `VarkaFloatingCastBaselineBenchmark` take its `-128bit-2-` N2
   file). A `missing` line is a stop. If the session also ran `VarkaTwoLaneLongBenchmark`, widen
   the script's `if title is None` as 9.1 says, since that class writes its notes after the tables.
3. `sql/varka/plans/m9/results/VARKA-713-graviton4.txt`, as 8.2's step 5 with the instance's
   provenance in the header, and, per class, each section's N2 verdict beside its V2 verdict.
4. `sql/varka/skills/benchmarking.md`, "Start here", point 1: after the bullet that lists
   `runner-arm-128bit-`, add the bullet "`graviton4-results.txt`, `graviton4-2-results.txt`: a
   rented AWS Graviton4 instance (`c8g`, Neoverse V2, 128 bits), run by hand with
   `dev/varka_bench_regen.sh --no-narrow`, never a GitHub runner (`plans/m9/VARKA-713.md` 3.2);
   comparable only with another run on that host." Then `dev/varka_toc.py SKILLS.md --from
   sql/varka/skills` if the pre-commit hook asks for it.
5. Section 9.2 "Step 2, the Graviton4 session (713d)": the counts, the N2 and V2 verdicts side by
   side for every section either scored `tie` or `loss`, 6.1's prediction 8 scored, and the row
   of 3.3's table that follows, word for word. Row 713, the file
   `sql/varka/plans/m9/rows/713.md`: the state as 8.2's step 6 has it, now
   `**Done**` if 3.3 asks for no later row or once the lead has filed it.
6. The checks of 8.2's step 7.

Hand-kept lists: `skills/benchmarking.md` point 1 is step 4; nothing else. Stop at the local
commit as 8.2 says. **Stop rules:** B0; a `missing` line; a size count over 100.

**Done when** the Graviton files and their scored table are committed, the names list holds the
spelling, and section 9 names the row of 3.3 that follows.

## 9. Outcome

### 9.1 Step 1, the N2 runner (713b)

*As it stood before step 2 ran. What it says of step 2 and of prediction 8 is settled in 9.2.*

Built on `varka-713b-arm-results` (seven classes) and `varka-713-decimal-arm-classes` (the other
two), on 28 December 2026. All nine classes are measured, two runs each, on a Neoverse N2. The
table of every section, each run and both runs' minimums, is `results/VARKA-713-arm-n2.txt`.

**The runs.**

- Seven classes: 52119049018 and 52119059656, both on `master` `674eae7c474` with the same inputs.
- `VarkaFloatingCastBaselineBenchmark`: the same two runs, attempt 2. Attempt 1 drew a Neoverse V3
  and failed the CPU check before the build.
- `VarkaDecimalBaselineBenchmark`: 52263127458 and 52263142333, on `master` `d6dbe68e57b`, newer
  than `674eae7c474`, with `-Dvarka.baseline.fuseCheck=false`. In the first two runs the class
  stopped on its fuse check before any timing (below). So 3.1's one commit for the nine classes is
  not met: the two commits differ in the main sources of `sql/catalyst` and `sql/core`, and no
  class has runs at both.

**Ratios of the fused sections to the row path** (row path's best time over `varka on`'s). A
fused section here is one whose kernel computes. The noise `n` of each class is 0.05, the floor.
Four classes have a section that runs the row path on both arms (`DayTimeInterval`,
`BigintArithmetic`, `Decimal`, `SplitFilter`), and by both runs' minimums none is further from 1
than that; a single run strays further. The other five have no such section, so their noise is not
measured.

| class (`Varka...BaselineBenchmark`) | fused | run 1 | run 2 | win / tie / loss |
|---|---|---|---|---|
| `DayTimeInterval` | 24 | 1.46 to 26.13 | 1.45 to 27.18 | 24 / 0 / 0 |
| `TimestampNtzFields` | 14 | 3.45 to 8.65 | 3.44 to 8.24 | 14 / 0 / 0 |
| `BigintArithmetic` | 44 | 1.67 to 9.00 | 1.68 to 8.25 | 44 / 0 / 0 |
| `Decimal` | 134 | 1.36 to 377.88 | 1.32 to 380.36 | 134 / 0 / 0 |
| `TimestampNtz` | 8 | 1.73 to 18.38 | 1.79 to 18.55 | 8 / 0 / 0 |
| `VarkaTwoLaneLongBenchmark` | 34 | 1.42 to 20.92 | 1.47 to 22.00 | 34 / 0 / 0 |
| `SplitFilter` | 12 | 0.89 to 2.27 | 0.87 to 2.62 | 6 / 4 / 2 |
| `Floating` | 30 | 1.62 to 6.72 | 1.62 to 6.21 | 30 / 0 / 0 |
| `FloatingCast` | 22 | 2.10 to 13.11 | 2.29 to 17.86 | 22 / 0 / 0 |

**Every tie and loss of a kernel**, all in `VarkaSplitFilterBaselineBenchmark`,
each a split filter whose
fused conjunct keeps about 90% of the rows:

| section (`u < 900` or `lu < 900` beside the residual) | run 1 | run 2 | both | verdict |
|---|---|---|---|---|
| int, no nulls | 0.89 | 0.87 | 0.87 | loss |
| long, no nulls | 0.90 | 0.90 | 0.90 | loss |
| int, three columns out, no nulls | 0.97 | 0.96 | 0.96 | tie |
| int, one row in ten null | 1.01 | 1.03 | 1.03 | tie |
| long, one row in ten null | 0.96 | 0.98 | 0.98 | tie |
| int, three columns out, one row in ten null | 1.03 | 1.04 | 1.04 | tie |

The int split's condition reads no 64-bit lane, and it loses as the long one does, so the loss is
not the long lane's alone. What it costs is not established: with three columns out, `varka on` is
faster than with one with no nulls (159 against 167 ms by both runs' minimums) and slower with one
row in ten null (147 against 136 ms). The class is row 601's: `VARKA-601.md` built it to time such splits and
to decline the ones that lose. 9.3 reads it on x86.

**Every section slower than the row path in both runs**, six of them. Four are the split filter's
above: int and long with no nulls, int with three columns out and no nulls, and long with one row
in ten null. Two are in the decimal class and time no kernel:

| section | run 1 | run 2 | both |
|---|---|---|---|
| `DECIMAL(18, 4) CAST(x AS DECIMAL(18, 2))`, no nulls | 0.93 | 0.93 | 0.93 |
| the same, one row in ten null | 0.88 | 0.88 | 0.88 |

They plan `WHOLE`, and the kernel's guard declines every batch of their data, so they time the
fallback, which the class lists on purpose. The committed EPYC 7763 file at 256 bits reads both
slower than the row path too, so this is not Arm's alone. 8.2's script gives them no verdict. G7
speaks of fused shapes; whether a shape that falls back on every batch counts is the lead's call.

**Predictions of 6.1.**

1. Holds: every fused filter of the five classes it names is a `win` at both densities. The long
   split, a 64-bit condition in a class it does not name, reads 0.90 and 0.98.
2. Holds for the forms that fuse. `l * 3` and `l * m` in ANSI mode and `try_multiply(l, m)` are
   on the row path on Arm, so they are not readings.
3. Fails: every fused decimal section, of the decimal class and of `VarkaTwoLaneLongBenchmark`, is
   a `win`, the lowest at 1.36 by both runs' minimums. The one decimal cast under the row path is the fallback above, which
   times no kernel.
4. Fails in its second half. `dt / 24` (4.00 and 4.38) and `dt / 1.5` (27.18 and 23.04) are
   `win`, but neither is among the two lowest fused ratios of its density, which are `extract` of
   the four fields (1.45 and 1.55) and the `dt > dt2` filter (1.71 and 1.81).
5. Holds: `make_timestamp_ntz(d, tm)` reads 8.65 and 7.76.
6. Open: the four classes that measure their noise read 0.05 or less, and the other five have no
   section that does, so "at least six of the nine under 0.10" cannot be scored.
7. Holds: each job that measured took under 90 minutes, and the decimal class's were the longest,
   49 and 50 minutes.
8. Open: step 2 has not run. Its first half rested on prediction 3; 3.2's condition is met by the
   split filter instead.

**The step of 3.3.** For eight classes every fused section is a `win` (row 1: nothing follows). The
split filter has two `loss` and four `tie` readings, so 3.2's condition for step 2 is met, and what
follows for them waits on the V2: a `loss` that the V2 repeats asks a later row for a decline
(row 3), one it does not repeat asks for a note (row 4), and a `tie` asks for nothing unless the V2
reads a `loss`. 3.3 names a family by the reason that declines it on x86. The long split's is
`TWO_LANE_CONDITION_REASON`. The int split has none, so 3.3 does not say what its loss asks for.

**Step 2, for the owner to decide.** It is not scheduled. *Answered on 30 December 2026: not now;
the owner will rent the machine later.* By 3.2 it is one `c8g` instance
(Graviton4) with at least 16 vCPUs and 32 GB, running `VarkaSplitFilterBaselineBenchmark` and the
control `VarkaFloatingCastBaselineBenchmark` twice each, by hand, by 8.3. This plan quotes no
price. The two classes' jobs took 16 to 20 minutes on the N2, build included, so an estimate is two
to three hours of instance time, plus the owner's time for 8.3's steps. It answers one question:
whether the split's two losses and four ties hold on the host 3.3 decides by. 9.3 says what that
is still worth.

**Why the decimal class stopped.** The chain's last node is a sum of two scales, built by the
split form as a tree of the long lane alone. The default chain-depth cap of such a tree is 16 where
the long vector is narrower than 256 bits (`VarkaEmitBudget.MAX_CHAIN_DEPTH`; the 64 of
`LONG_LANE_MAX_CHAIN_DEPTH` starts at `LONG_LANE_DEEP_MIN_BITS`, row 697), so a 128-bit host
declines it. On x86 at 128 bits it plans `NONE` too: the list says so there because of the
two-lane refusal, which hides the cap. Section 1's "every one of those shapes fuses there" is
therefore wrong for the trees deeper than 16. The runs with the fuse check off show which
sections plan `NONE` on the N2: 44 of 180, the 32 that the list has `NONE` at any width and twelve
deeper than the cap (the chain, the two checked products and the three cut scales, each at both
densities). `VarkaDecimalBaselineBenchmark`'s list now says so for a long vector under 256 bits,
and it agrees with both runs.

**Differences from 2 and 3.1.** Row 801 names a run's files by its CPU class, so the Arm files are
`-runner-arm-results.txt` and `-runner-arm-2-results.txt`, not `-runner-arm-128bit-`.
`VarkaFloatingCastBaselineBenchmark` is the exception: the workflow writes its runs under the name
row 584's file holds, so they are `-runner-arm-128bit-2-` and `-3-`, as 3.1 says. The
provenance's `cpu:` line now reads `Neoverse-N2`, so no line was added by hand. 8.2's script reads
notes only above the first table, and `VarkaTwoLaneLongBenchmark` writes each after its table, as
"the varka on arm runs ...": the table was scored with its `if title is None` widened to take those
lines too. 713d must do the same.

### 9.2 Step 2, the Neoverse V3 runners

*1 January 2027.* The files, all at step 1's commit `674eae7c474`:

| class | run 1 | run 2 |
|---|---|---|
| `VarkaSplitFilterBaselineBenchmark` | 53034993933, `results/VARKA-713-v3-split-filter-results.txt` | 53035003560, `results/VARKA-713-v3-split-filter-2-results.txt` |
| `VarkaFloatingCastBaselineBenchmark`, the control | 53034993933, `results/VARKA-713-v3-floating-cast-results.txt` | 53035003560, `results/VARKA-713-v3-floating-cast-2-results.txt` |

The control's second run is attempt 12 of 53035003560: each of the eleven before it drew a Neoverse
N2, and the CPU check stopped it before the build. Both runs of both classes drew a Neoverse V3, at
128 bits, the JVM's defaults and no extra option, by their logs and their provenance files.

**The split filter**, both runs, by the minimums of the two. Its residual is the old one, `hash(i) %
7 <> 0`, as in 9.1 and 9.3. The class on master has another since 29 December 2026, and the two do
not compare. The noise `n` is 0.05. The six fused sections that are not below are a `win` on both
CPUs, 2.00 or more on the V3 (`results/VARKA-713-arm-v3.txt`):

| section, 90% of rows kept | V3, run 1 | run 2 | both | V3 | N2 | line of 3.3 |
|---|---|---|---|---|---|---|
| int, no nulls | 0.90 | 0.91 | 0.90 | loss | loss | 3 |
| long, no nulls | 0.88 | 0.87 | 0.88 | loss | loss | 3 |
| long, one row in ten null | 0.94 | 0.94 | 0.94 | loss | tie | none |
| int, three columns out, no nulls | 0.96 | 0.96 | 0.96 | tie | tie | 2 |
| int, one row in ten null | 1.00 | 1.00 | 1.00 | tie | tie | 2 |
| int, three columns out, one row in ten null | 1.00 | 1.00 | 1.00 | tie | tie | 2 |

**The control**, both runs, by the minimums of the two: its 22 fused sections are each a `win`, from
2.36 to 16.30, as they are on the N2, and in each run alone, from 2.31. The
kernel's times are whole milliseconds, 6 to 26, so the rounding alone can move a ratio by 10 per
cent; none is near 1.3.

**What follows, by 3.3 with the change that question 6 wrote before the runs were dispatched.**

- **The control's 22 wins** and the split filter's six ask for nothing: no line of 3.3 files a
  decline for a win on both CPUs.
- **The three ties** ask for nothing (line 2).
- **The two losses with no nulls** repeat the N2's, which is line 3. As it was first written it asks
  for an aarch64 arm of the refusal of the section's family. Question 6 changed it: no Arm decline
  is filed for a shape that loses on x86 too, and both do in 9.3. The long split loses wherever x86
  times a kernel for it: 0.91 on the EPYC 7763 and 0.94 on the Xeon 8573C at 512 bits. The int split
  loses in two of four readings, 0.90 on the EPYC 9V74 and 0.95 on the EPYC 7763, and ties in two,
  1.00 and 0.99 on the Xeon 8573C at 512 and at 128 bits. The question does not say how many x86
  readings make a loss. It was asked with these four known, and 9.3 calls the loss not Arm's alone,
  so it is read as meaning this shape, and none is filed. Those x86 readings are single runs on a
  later commit, `9250b2b6405`, and 9.3 says that one run cannot settle a section near 1: 0.90 and
  0.91 are the clear ones.
- **The long split with nulls has no line.** It is a tie on the N2 and a loss on the
  V3. Line 2 has a tie that the second host does not lose, and line 5 a loss after a `win` or a
  `clear`. No line is added to the table now that the reading is known; the lead or the owner
  decides. *Proposal:* read it as line 5, which goes on to line 3, and file no Arm decline. Its
  support on x86 is thin: the EPYC 7763 reads 0.94 and the Xeon 8573C 0.99 at 512 bits, one run
  each, and at 128 bits x86 times no kernel for it. What speaks for the proposal is the section
  beside it: the same split with no nulls loses on x86 by more. *Decided by the lead on 1 January
  2027: no Arm decline for it.*
- **The int split's family.** 3.3 names a family by the reason that declines it on x86, and the int
  split has none (9.1). With no decline filed for it the gap does not matter here.

So none of the three losses files a decline. What to do with a filter whose fused part keeps most
rows stays with row 601's successor (9.3).

**Prediction 8 of 6.1.** Every section read on the V3 that the N2 scored `win` is a `win` there too:
the split filter's six and the control's 22, by two runs each. What it says of the decimal
sections is not scored, since step 2 does not run that class. Step 2 was started, but by the split
filter and not by prediction 3. The prediction names the V2, which was not read.

### 9.3 The split filter on x86

Four runs of `VarkaSplitFilterBaselineBenchmark` on `master` `9250b2b6405`, one a machine and
width, each in its own `sql/core/benchmarks` file: an EPYC 7763 at 256 bits (52276563279), a Xeon
8573C at 512 (52276575683), and at 128 bits, by `-XX:MaxVectorSize=16`, an EPYC 9V74 (52276586430)
and a Xeon 8573C (52276600895). **One run a machine is no pair:** 3.1 takes minimums of two, so a
ratio within a few percent of 1 here says neither loss nor tie for that section on that machine.
The ratios are best time over best time, by 8.2's script.

At 90% of rows kept, by machine (7763, 8573C, 9V74 at 128, 8573C at 128):

| split | no nulls | one row in ten null |
|---|---|---|
| int | 0.95, 1.00, 0.90, 0.99 | 0.96, 1.01, 0.90, 1.03 |
| long | 0.91, 0.94, (0.95), (1.00) | 0.94, 0.99, (0.99), (0.99) |
| int, three columns out | 0.94, 1.01, 0.91, 0.99 | 1.01, 1.05, 0.99, 1.03 |

The values in brackets time no kernel: at 128 bits on x86 the long split is declined and both arms
run the row path. So 20 readings at 90% time a kernel. They lie between 0.90 and 1.05: by the 0.05
floor, 8 are a `loss` and 12 a `tie`, and none is a gain. These are single-run verdicts, which
cannot decide a section near 1, as above. At 10% kept the 12 fused splits read
2.02 to 2.72.

**What this says.** The split that keeps most rows does not win on any host measured, and the loss
is not Arm's alone. The long split loses at 256 and 512 bits on x86, where no mask falls back, and
the int split reads no 64-bit lane in its condition. So the loss is not specific to Arm or to two
lanes; what causes it is not established. It also corrects 9.1's count: with these 128-bit files the int splits fuse on x86 at two
lanes, so only the four long split sections are two-lane shapes. 601's prediction of a 90% int
split within 10% of the row path holds on these x86 readings and not on the N2's 0.87.

**Step 2 after this.** By the letter of 3.2 its condition still holds: step 1 scored a `loss`. By
3.3 a loss the V2 repeats asks for an aarch64 arm of the refusal of the section's family. For the
split that would be the wrong change: x86 loses too, the int split has no x86 refusal to copy, and
the long split's refusal is about a mask that falls back, and the split loses on x86 where none
does. So the
paid session's answer would not change what to do next, and the recommendation is not to buy it
for this row. It would still give the V2's own reading of the split, settle by the letter which of
rows 3 and 4 applies, score prediction 8, and give a number for a publication (3.2). Whether that
is worth the price is the owner's call.

**Proposal, for row 601's successor (`m10/SCOPE.md` item 140), not filed as a row.** Do not split a
filter whose fused part keeps most rows. The numbers: 2.02 to 2.72 times the row path at 10% kept
on x86 (2.27 to 2.62 on the N2), against 0.90 to 1.05 at 90% on x86 (0.87 to 1.04 on the N2).
Declining every split would give up the first to avoid the second. The share kept is not known at
plan time for an Arrow-cached view (`VARKA-601.md` 3.2), so it takes a run-time choice
(`m10/SCOPE.md` item 119), and these readings do not say where between 10% and 90% the line lies;
a section at 50% would. `VARKA-601.md` 10.1 asks the owner the same question and recommends keeping
the split while the 90% loss is under 10%: x86's worst reading, 0.90, is at that limit and the N2's
0.87 past it. I found no recorded answer.

### 9.4 What is left

*1 January 2027:* nothing. The control's second run is read and the section with no line is decided
(9.2), so section 11 is met. The question to row 680 below, which three losses on the V3 now ask
too, stands in that plan's choices (`VARKA-680.md` 4, "an Arm arm"), with the recommendation of
none. 713c and 713d, the Graviton4 session and its record, are not run: 3.2. The text below is as it
stood the day before.

*31 December 2026.* Step 1 is whole: both runs of the nine classes are committed with their
provenance and scored (#2521, #2530), and 9.1 names the rows of 3.3 that follow. Left are step 2,
the Graviton4 session, and 713d, its record. The owner put the session off on 30 December 2026, and
no other part can stand in for it, so the row stays open. 8.3 and 8.4 were read again for that day
and mended.

A question is owed to row 680: the owner's answer to question 5 puts an Arm arm of its gate to that
row's plan once this row reads a loss, and 9.1 reads two. Recommended there: no arm for the split
filter, since the gate's x86 arms see the same shape lose; row 680's plan does not say so yet.

No decline is owed meanwhile. 9.3 found that the split filter loses on x86 as well, and what to do
with a filter whose fused part keeps most rows is row 601's successor's question.

**A free reading that did not exist when 3.2 was written.** GitHub's Arm runner now draws a
Neoverse V3 as well: attempt 1 of the control class on 28 December (9.1), and three of the nine Arm
bins of run 52783554114 of the fork on 30 December. It has 128-bit SVE2, as the N2 and the V2 have,
and row 801 keeps such a run under a name of its own (`-runner-neoverse-v3-`). It is not the V2, so
by 3.3 it decides nothing unless the owner says that it may (question 6).

## 10. Questions for the owner

*Answered by the owner on 29 November 2026:* (1) all nine classes; (2) two runs from the start;
(3) where the N2 and the V2 disagree, the V2 (Graviton4) decides; (4) yes, the blank `cpu:` line
of an Arm run's provenance is fixed in a row of its own, row 714 of `m9/PLAN.md`; (5) no Arm arm
for row 680's gate until this row shows a loss. 3.3 and 3.4 now say so; the questions stay as
they were asked.

1. **The nine classes.** Recommended: all nine, the conditions of rows 503, 596 and 359 with the
   checks of rows 104, 612 and 710 and the decimal casts, since each is a `TWO_LANE_*` shape that
   fuses on Arm. The narrower choice is the four classes of the checks alone.
2. **Two runs from the start.** Recommended: yes, so that every section's ratio is a minimum of
   two runs without a second round; it costs nine more Arm jobs on vecbricks/varka's slots.
3. **A loss on the N2 that the V2 does not repeat, or the reverse** (3.3, rows 4 and 5).
   Recommended: the V2 decides, as the host Spark users rent; a shape that loses on the V2 is
   declined on aarch64, and one that loses on the N2 alone is not.
4. **The blank `cpu:` line of an Arm run's provenance** (2, item 3). A small change to
   `benchmark.yml` could write `lscpu`'s model there; row 689's part c premise greps the line as
   it is, so the change would move with that premise. Recommended: a row of its own after row 689
   lands, and the hand line of 3.1 until then.
5. **An Arm gate.** Row 680's gate runs at 128 and 256 bits on the EPYC 7763 alone. If this
   row's step 1 is all wins, a nightly on the N2 adds little; if not, the gate's Arm arm is a
   question for row 680's plan.

6. *Asked on 31 December 2026.* **May a Neoverse V3 decide in place of the V2?** Two runs of the two
   classes on GitHub's Arm runner, pinned to `Neoverse-V3`, cost no money, only the draws that miss.
   They must run from a branch at step 1's commit, `674eae7c474`: on master the split filter's
   benchmark has another residual since, and its own Javadoc says that the two do not compare.
   Graviton4 is the host that Spark users rent, which is why the V2 was chosen. Recommended: yes,
   since 9.3 leaves nothing for the V2's answer to change. A yes changes three texts: 3.2 and
   section 11, with the row's done-when, name the V3's runs in place of the Graviton4 session, and
   3.3's third line files no Arm decline for a shape that loses on x86 too. The row then closes with
   no rented machine. *Answered by the owner on 31 December 2026: yes.*

## 11. Done when

Step 1's two runs of the nine classes are committed with their provenance and scored, section 9
names the row of 3.3's table that follows, and, where that row calls for step 2, two Neoverse V3
runs of each class of 3.2, at commit `674eae7c474`, are committed and scored the same way
(53034993933 and 53035003560), and any decline 3.3 asks for is filed as a row of its own. *Until
31 December 2026 this named the Graviton4 session's runs; question 6 changed it.*
