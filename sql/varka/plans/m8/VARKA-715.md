# VARKA-715: Sweep Varka's kernels across stack depths before a math default

## 1. Where this came from

vecbricks/vfdlibm#202, opened on 29 November 2026: on the hosted EPYC 7763 (AVX2), in JDK
25.0.5.1, one C2-compiled vector kernel runs about twice as slowly at some positions of its frame
on the stack, with the same machine code in a slow and a fast run. The slow positions are narrow
windows, about 1% of the depths vfdlibm's `StackSweep` swept, recurring every 4 KB of stack, at a
shift that is constant for a JVM build. Every build vfdlibm swept has them, its own source build
of `jdk-25.0.5.1-ga` included; the builds it first called fast were timed at one depth only
(vfdlibm's answers on #202, the same night). vfdlibm's lead, from AMD IBS samples it has not
committed: at a slow depth, a hot 256-bit spill slot straddles a 4 KB page. vfdlibm has run no
Varka code, so it cannot say whether Varka's kernels are hit.

Varka sets two of milestone 8's math defaults from runs on that CPU and that JVM: `sinh` and
`cosh` in part 357b6 (`VARKA-357.md` 12.6) and `pow` in part 358f5 (`VARKA-358.md` 12.6), each
from two 256-bit runs of a probe at the probe's own stack depth. A kernel in a window reads slow
in both runs of one build, so the second run cannot see it. On 29 November 2026 the owner chose
how to guard those defaults and where the finding goes: "D1. b; D2. b". That is a stack-depth
sweep of the decisive kernels before each default (D1 b), and a row of milestone 8 that rules the
effect in or out on Varka's own kernels now (D2 b). Varka's questions to vfdlibm are on #202, in
the comment of the same night.

The row serves done-when item 5 of `m8/PLAN.md` 1.1: a port is the default "only where it
measures faster on the EPYC runners", and a reading that one stack position halves is not that
measurement.

## 2. The admission check, done

On master `2bd113a58c7`, 29 November 2026:

1. **Varka measures on the builds #202 names.** Of the 46 EPYC 7763 provenance files under
   `sql/*/benchmarks/`, 16 ran on Zulu25.38+201-CA (build 25.0.5.1+2-LTS), 26 on Zulu25.38+109-CA
   (25.0.5.0.3+1) and 4 on Zulu25.38+107-CA (25.0.5+8):

        for f in $(find sql -path '*/benchmarks/*' -name '*epyc7763*provenance.txt'); do
          grep -h -m1 'OpenJDK Runtime Environment' "$f"; done | sort | uniq -c

   The benchmark job gets its JDK through `.github/actions/setup-build-env` (`benchmark.yml`
   lines 326 to 329), whose `action.yml` lines 129 to 134 install `distribution: zulu` at the
   `jdk` input's version, so a run takes the newest Zulu 25 of its day.
2. **The decisive kernels have the shape #202 calls exposed.** C2's x86 register file saves no
   vector register across a call (`src/hotspot/cpu/x86/x86.ad` of `jdk-25-ga`: `reg_def XMM0
   ( SOC, SOC, ...)` through `XMM15`, save-on-call). So the per-lane call arm 357b6 decides on
   (`MathUnary(SINH)`, one `Math.sinh` call a lane, four a 256-bit vector) spills what is live
   around every call, every row, and 358f1's `MathFinish` does the same on its rare lanes. C2
   spills a 256-bit value to an aligned set of eight 4-byte slots (`RegMask::SlotsPerVecY` in
   `opto/regmask.hpp`, asserted in `opto/chaitin.cpp`) on a frame aligned to 16 bytes only
   (`StackAlignmentInBytes`, a constant 16 in `cpu/x86/globalDefinitions_x86.hpp`, not a flag).
   That is the misalignment #202's samples show at page offset `0xff0`. vfdlibm's sweeps point the
   same way, on one control: a kernel with no hot spill showed no window in 901 depths, and
   `atan2` at 256 bits, with 80 spill copies, showed 7 (its answer 4).
3. **A second run of one build does not see it.** vfdlibm's answer 3: every launch of a slow
   build it tried was slow, `tanh` in six launches of Ubuntu's JVM and the hosted Zulu runs in the
   five rounds of a pair's base side; "the state is fixed by build, depth and compiled code, not
   by the launch". The sweep reads every depth in one launch.
4. **What the check would have rejected.** A default decided at 128 bits only (if the lead is
   right, a 16-byte slot on a 16-byte-aligned frame cannot straddle a page; vfdlibm's plain
   36-vector kernel showed no depth above 1.25 at 128 bits in two launches), on Arm, or from kernels with no call and no spill. 357b6 and 358f5 decide at 256 bits, on Zulu
   25, on the EPYC 7763, between a per-lane call arm and a port.

## 3. The design

### 3.1 The sweep

`VarkaStackSweepBenchmark`, a benchmark class of catalyst's tests beside 357b3's
`VarkaHyperbolicPortBenchmark`, times each kernel of 3.2 at every depth from 0 to 511 of two
recursive helpers, in one JVM.

- **The helpers.** `descendA(int depth, long a, long b, Runnable drive, int reps)` calls itself
  `depth` times and then times `reps` drives of the kernel. `descendB` is the same with one more
  `long`. Both stay interpreted (`-XX:CompileCommand=exclude,` naming them; a timed run fails at
  setup without the flag), so each level adds one interpreter frame of a fixed size. By HotSpot's
  interpreter frame layout (reasoned, not measured: a `long` takes two 8-byte slots), the two
  sizes differ by 16 bytes, so at least one of the two steps is not a multiple of 32; the
  windows' recurrence in the data is the check of it. vfdlibm measured its own helper's step at 152 bytes, 8 mod 16,
  from the depth at which it overflows 4, 8 and 16 MB stacks; its positions modulo a page repeat
  after exactly 512 levels, as this arithmetic says. For that helper, 512 depths pass every 16-byte position of a 4 KB page, both 32-byte
  alignments included: a step that is a multiple of 8 and not of 32 has a greatest common
  divisor with 4096 of 8 or 16, so its multiples meet every 16-byte-aligned offset of a page
  within 4096 / 8 = 512 steps.
- **One timing** is the least of 4 passes. A pass times every depth of both helpers once, in
  order, so that the 4 timings of one depth are far apart in time and one burst of noise on a
  shared runner cannot hit all of them; vfdlibm's sweep with three timings back to back listed 28
  slow depths of which a second launch repeated none (its comment of 30 November on #202). A
  timing is `reps` drives of 357b3's 16384-row buffer in 4096-row chunks, as 357b3's probe drives
  it, with `reps` chosen at depth 0 so that it takes about a millisecond, reported in nanoseconds
  a row.
- **The reading**, per kernel and class: the median over the 1,024 timings (512 depths of each
  helper), the least, the greatest, and the *slow depths*, those at least 1.25 times the median.
  A *window* is a slow depth that is slow in both runs of a width (two launches); a slow depth in
  one run only is *noise*. vfdlibm's data set the 1.25: its `atan2` kernel's windows read about
  2.0 times the median, a plain kernel with 36 live vectors about 1.4, and noise reaches about
  1.2 on a shared machine, in every sweep. A kernel is *clear* at a width when no class shows a
  window, and *exposed* otherwise. 715b intersects the two runs' slow depths; the class prints
  them.
- **Settled first, the whole timing path too.** Each kernel is driven at depth 0 until its dense
  loops are C2 code, as 357b3's probe settles its kernels. Then, before its first sweep, the
  path every timing takes (`descendA` and `descendB` at depth 0, `time`, the drive) runs 20,000
  times, so that `time` and the drive are compiled before depth 0 is read and their frames stay
  one size through the sweep (8.1 step 4 checks it). After its sweep the kernel's dense loops
  must be C2 code again, or a timed run fails.
- **Not at two lanes on x86, for the ports.** There a port boxes (the JVM lowers no mask at two
  64-bit lanes on x86, `the-jit.md`, and `VARKA-357.md` 12.3.4 item 3 keeps the call there), so
  its timings would be the allocator's; vfdlibm's `atan2` at 128 bits ran boxed, about 80 times
  slower (its answer 6). The sweep reads the lane count and the architecture at run time and,
  there, sweeps the control and the per-lane calls only, with a note saying why.

### 3.2 The kernels and the classes

Six kernels over one `DOUBLE` column, emitted as 357b3's probe emits its kernels
(`VarkaLoopEmitter.emit` under `VarkaEmitOptions.DEFAULTS`, no lane override), each swept on
357b3's three classes (`VarkaHyperbolicPortBenchmark.inputs()`: `ordinary x in [-10, 10)`, `one
row in 64 special`, `every row special`):

| kernel | IR root | why |
|---|---|---|
| `sinh, the port inline` | `new VarkaMathPort(table).sinh(x)` | 357b6's port arm |
| `sinh, the per-lane call` | `new MathUnary(MathFn.SINH, x)` | 357b6's call arm: a call a lane |
| `cosh, the port inline` | `new VarkaMathPort(table).cosh(x)` | the same for `cosh` |
| `cosh, the per-lane call` | `new MathUnary(MathFn.COSH, x)` | the same for `cosh` |
| `exp, the port inline` | `new VarkaMathPort(table).exp(x)` | a port with no call (358b's) |
| `control, x * x + x` | `IntArith` `ADD` over `IntArith` `MUL`, `WRAP` | no call, few live vectors |

Part 715c adds `pow`'s two arms (the port of 358f2 with its `MathFinish`, and the per-lane
`StrictMath.pow` call) on 358f4's four classes.

**Two library arms, at vfdlibm's request** (its comment of 30 November on #202): `vfdlibm
VFdlibm.atan2` and `vfdlibm Atan2.atan2Guarded`, each a plain loop over the buffer of `y` and `x`
vectors, as 357b3's library arm loops, swept on one class of their own, `atan2 common` (`y` and
`x` uniform in `[-4, 4)`, seeded), at 256 bits only. On vfdlibm's laptop the public path read
about twice the guarded one on the same data; no hosted run has seen it, so this pair is a
candidate positive control, and the sweep gives vfdlibm its first hosted reading of its own
kernels. The public entry is in vfdlibm 0.2.0, Varka's test dependency (`VFdlibm.atan2(DoubleVector,
DoubleVector)`); `atan2Guarded` is package-private there, so the arm reaches it through a `static
final MethodHandle` from `MethodHandles.privateLookupIn` (both jars are on the classpath, one
unnamed module), which C2 inlines as a constant. Both arms need the probe's inline flag,
`-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*`, which 715b's 256-bit lines pass.
vfdlibm's other control, its old per-lane `tanh` arm, is in no released jar (`Tanh` ships first in
0.3.2, after its fix), so it is not swept. The two arms read in the report and the verdict like a
kernel, and decide no default.

### 3.3 The rule for a default

The rules of 357b6 and 358f5 (`VARKA-357.md` 12.6, `VARKA-358.md` 12.6) are read from the sweep's
medians, in each of two 256-bit sweep runs, in place of the probe's best times. For `sinh`: the
call's median is at least 1.3 times the port's on `ordinary` and on `one row in 64 special`, and
the port's is at most 1.3 times the call's on `every row special`. The probe's runs are still
committed and their verdict is written beside the sweep's. Where the two disagree, the sweep's
decides, and 12.9 of the row's plan says which arms the sweep found exposed at all. The
reason: no single stack position can move a median over 1,024 positions, and a query calls a
kernel from whatever depth its plan gives it. Question 1 of 10 asks the owner to confirm this.

### 3.4 What is deliberately unchanged

- **The emitter.** Nothing it writes changes here. If a kernel is exposed, the emitter's options
  go to `m10/SCOPE.md` as an item, unless the owner opens a row (10, question 2): fewer live
  256-bit vectors on AVX2, and rare lanes as blends where a port can compute them, as vfdlibm did
  for `tanh`.
- **357b3's and 358f4's probes.** Their tables, labels and files stay. Only their input lists
  become package-visible.
- **`tanh`'s default** (357b7, on the Neoverse N2 at 128 bits): unchanged. If 715b's 128-bit
  run finds a kernel exposed, 715b's `m10/SCOPE.md` item (8.2 step 6) also names an Arm sweep
  with a `tanh` arm; 357b7 is not held for it.
- **512 bits.** No run at 512 bits. vfdlibm's 512-bit sweeps ran on its laptop, whose 512-bit
  operations run at about 1.14 times the 256-bit rate, and found no strong window, so they do not
  say what a full 512-bit datapath (the EPYC 9V45) does. The AVX-512 runners' per-host arms keep
  their runs as they are; a 512-bit sweep there is an item for `m10/SCOPE.md` if 715b finds a
  kernel exposed.
- **The rule's margins.** The 1.3 of 12.6, and a tie keeping the call.

### 3.5 Registered op counts

None: no IR node, lowering or emitted kernel changes.

## 4. Files

| file | what |
|---|---|
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaStackSweepBenchmark.java` | new (715a): the sweep, its dry run and its self-check; `pow`'s arms (715c) |
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaHyperbolicPortBenchmark.java` | 715a: `CHUNK`, `BUFFER_ROWS`, `Inputs` and `inputs()` package-visible |
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaPowPortBenchmark.java` | 715c: its classes package-visible |
| `sql/catalyst/benchmarks/VarkaStackSweepBenchmark-jdk25-runner-epyc7763-results.txt`, `-2-results.txt`, `-128bit-results.txt`, `-128bit-2-results.txt`, each with its provenance | 715b |
| `sql/varka/skills/the-jit.md`, `SKILLS.md` | 715b: the lesson |
| `sql/varka/.agents/measurements.md` | 715b: one paragraph |
| `sql/varka/plans/m8/VARKA-357.md`, `VARKA-358.md` | this plan's pull request: 357b6 and 358f5 wait on the sweep and read it |

## 5. Tests, and what each is for

| check | what it runs | the failure it catches |
|---|---|---|
| the dry run (`-Dvarka.bench.dryRun=true`) | every kernel emitted, settled and swept at depths 0 to 3 of both helpers; the self-check of the reading first | a kernel that does not emit or settle; a reading that finds a window in a flat series, misses a repeated spike, or keeps one that does not repeat |
| the timed run's setup | fails without the exclude flag | a sweep whose helpers compile, so its depths move by steps nobody knows |
| a laptop run with `-XX:+PrintCompilation` (8.1 step 4) | no compile line of a helper | the flag's pattern missing the helpers |
| the tier check after each sweep | the kernel's dense loops still C2 code | a kernel recompiled under the reading |

No suite is added. The sweep times nothing CI runs, and its reading is checked by its own dry
run.

## 6. The measurement

Part 715b, the lead's dispatch, on the EPYC 7763 (the commands are in 8.2): the sweep twice at
256 bits and twice at 128 bits, since a window is a depth slow in both runs of its width. The
256-bit runs are what 357b6 reads; the 128-bit runs test the
lead's mechanism.

### 6.1 Predictions, registered before the run

1. `control, x * x + x` is clear at both widths.
2. At 128 bits the control and both per-lane call kernels are clear (#202's lead: a 16-byte slot
   on a 16-byte-aligned frame cannot straddle a page). The ports are not swept there (3.1).
3. At 256 bits both per-lane call kernels are exposed on `ordinary`. Each has windows at under
   3% of its depths, each between 1.25 and 2.5 times the median (#202: about 1% of depths, at
   about 1.4 to 2.0 times).
4. At 256 bits, for each of `sinh` and `cosh`, the port shows strictly fewer windows on
   `ordinary` than the per-lane call. Window values are on the timing lines.
5. 357b6 reaches the same verdict for `sinh` and for `cosh` from the sweep's medians as from
   the probe's best times: windows cover too few depths to move a median.
6. At 256 bits, `vfdlibm VFdlibm.atan2` has more windows on `atan2 common` than `vfdlibm
   Atan2.atan2Guarded`, and its median is above the guarded arm's (vfdlibm's laptop read about
   twice, at one depth).

715b scores 1 to 4 and 6 in 9, and 357b6 scores 5.

## 7. Risks

1. **A frame under the kernel changes size mid-sweep**: a helper compiles after all, or `time`
   or the drive compiles during the sweep. The setup checks the flag, the timing path is warmed
   before depth 0 (3.1), and the laptop's `PrintCompilation` run checks both (8.1 step 4).
2. **Too few positions.** If both helpers' steps were multiples of 32, the sweep would meet one
   32-byte alignment only. They differ by 16 bytes, so at least one is not (3.1).
3. **Noise read as a window** on a shared runner. A depth's timings are spread over 4 passes,
   and a window must be slow in both runs of its width, as vfdlibm found the real ones are (the
   same 8 depths of `atan2` in two launches). What one run alone lists is noise.
4. **The sweep cannot place the probe's own depth.** Its depth 0 is not the probe's, so it
   cannot say whether the probe's reading sits in a window. 3.3 does not need that, since it
   reads the medians, and claims nothing about the probe's depth.
5. **The rule's new reading changes a verdict** the probe alone would give. That is its purpose:
   the row's plan states both verdicts, and 10's question 1 asks the owner which decides.

## 8. Sequencing

| part | repository, branch, base | what | size | waits on | builder |
|---|---|---|---|---|---|
| 715a | Varka, `varka-715a-sweep`, master after 357b3 | `VarkaStackSweepBenchmark`, its dry run and self-check, vfdlibm's two `atan2` arms; 357b3's classes package-visible. *Merged as #1895 (`1d7591928bc`).* | about 470 | 357b3 (#1889) | Sonnet-class |
| 715b | Varka, `varka-715b-runs`, master after 715a | the EPYC 7763 runs, the verdict, the lesson, the measurement paragraph. *Merged as #1905 (`dcd478cdbc8`).* | about 90 | 715a | the lead dispatches; Sonnet-class |
| 715c | Varka, `varka-715c-pow`, master after 715a and 358f4 | `pow`'s two arms in the sweep, on 358f4's classes. *Built on `varka-715c-pow`, dry run green, not pushed (9 December 2026).* | about 150 | 715a, 358f4 | Sonnet-class |

357b6 waits on 715b, and 358f5 on 715c. This plan's own pull request says so in `VARKA-357.md`
12.4, 12.5.7 and 12.6 and in `VARKA-358.md` 12.4, 12.5.6 and 12.6. Every sheet follows
`m8/BUILD_SHEETS.md` (the review, the gate, the pull request).

### 8.1 Part 715a, the build sheet

- **Title:** `[VARKA-715] Time Varka's math kernels at every stack depth in one JVM`
- **Branch:** `varka-715a-sweep`, from `origin/master` after 357b3 merged. **Builder:**
  Sonnet-class.
- **Size:** about 470 counted lines (`dev/varka_msg_check.py size`): step 1 about 6, step 2
  about 450, the library arms about 50 of them, of them about 70 of Javadoc, and the plan's row and 9 about 12.

Every sbt line below runs from the worktree's root as

    export SPARK_LOCAL_IP=127.0.0.1 JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
    dev/varka_bg.sh start <name> -- flock "$VARKA_HEAVY_LOCK" build/sbt <args>
    dev/varka_bg.sh wait <name> 100      # again, in a new call, until "<name>: exited N"

with `VARKA_HEAVY_LOCK` the slot the lead gave you (`/home/max/varka-ops/locks/heavy.lock` if
none). It is done when the log (`target/bg/<name>.log`) prints `[success]`.

**B0, the premises, before any edit.** Each prints what it says, or stop and report:

1. `git log origin/master --oneline --grep 'Time sinh and cosh as ports against their per-lane
   calls' | wc -l` prints `1` (357b3 merged).
2. `grep -c -E 'private (static final int (CHUNK|BUFFER_ROWS) =|record Inputs\(|static
   List<Inputs> inputs\(\))' sql/catalyst/src/test/java/org/apache/spark/sql/VarkaHyperbolicPortBenchmark.java`
   prints `4`.
3. `grep -c -E 'public VarkaVectorIR (sinh|cosh|exp)\(VarkaVectorIR x\)'
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaMathPort.java`
   prints `3`.
4. `grep -c 'protected static VarkaFusedKernel defineKernel'
   sql/catalyst/src/test/java/org/apache/spark/sql/VarkaBenchmarkBase.java` prints `1`.
5. `git ls-files sql/catalyst/src/test/java/org/apache/spark/sql/VarkaStackSweepBenchmark.java`
   prints nothing.

**Steps.**

1. `VarkaHyperbolicPortBenchmark.java`: drop `private` from the four declarations premise 2
   counts (`CHUNK`, `BUFFER_ROWS`, `record Inputs`, `inputs()`), and end `inputs()`'s Javadoc with
   "Package-visible: `VarkaStackSweepBenchmark` sweeps the same classes." Nothing else in the file
   changes.
2. **New `VarkaStackSweepBenchmark.java`**, in catalyst's tests (`org.apache.spark.sql`), with
   the license header copied from `VarkaHyperbolicPortBenchmark.java`, `public class
   VarkaStackSweepBenchmark extends VarkaBenchmarkBase`, holding:
   1. **The Javadoc**: what it measures and why (vecbricks/vfdlibm#202 in two sentences, and
      `VARKA-715.md`), the six kernels of 3.2, the classes, the two helpers and why they differ
      by one `long`, the reading (median, window, noise, clear, exposed), the rule's inputs
      (3.3), the dry run, and the two `gh workflow run` lines of 8.2 and the laptop line of
      step 4.
   2. **Constants:** `static final String EXCLUDE_FLAG =
      "-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*";`,
      `DEPTHS = 512`, `PASSES = 4`, `SLOW = 1.25`, `ROUND_NANOS = 1_000_000L`.
   3. **`enum Arm`** with the six kernels of 3.2 in its order, each with its label (3.2's first
      column) and its root over `x = new ColumnRef(0, LaneType.DOUBLE)` and a
      `VarkaMathPort.Table`. The control is `new IntArith(IntOp.ADD, Overflow.WRAP, new
      IntArith(IntOp.MUL, Overflow.WRAP, x, x), x)`, its imports as `VarkaMathPort.java` has
      them.
   4. **The kernel**, emitted and loaded as `VarkaHyperbolicPortBenchmark.kernel` does: an id
      through `claimCaseId`, the class name `"org.apache.spark.sql.varka.execution.VarkaStackSweepBench"
      + id`, `VarkaLoopEmitter.emit(name, List.of(root), 1, lits.length, null, null,
      VarkaEmitOptions.DEFAULTS)`, then `defineKernel(loader, name, bytes)`, with one
      `VarkaGeneratedClassLoader` for the run. Call `reportCaseIds()` once all six are emitted.
      The kernel builder is this class's own instance method; only `inputs()`, `Inputs`,
      `CHUNK` and `BUFFER_ROWS` are used from the probe, statically. Copy the probe's `lanes()`
      species check too, and require every swept kernel's lane count to be the same.
   5. **The drive**: a `Runnable` that drives the kernel over a class's buffer in `CHUNK`-row
      chunks, as `VarkaHyperbolicPortBenchmark.KernelDrive.drive` does. Copy it with its buffers:
      an input segment holding the class's doubles, an output and a validity segment, and the
      scratch from `VarkaEmitterTestSupport.scratch(kernel, CHUNK)`. It throws
      `requirementFailed` when a call's status is not 0.
   6. **The helpers**, exactly:

            // Both stay interpreted (EXCLUDE_FLAG), so each level is one interpreter frame of a
            // fixed size. descendB's extra long makes its frame two 8-byte slots larger, so at
            // least one of the two steps is not a multiple of 32 bytes (VARKA-715.md 3.1).
            static long descendA(int depth, long a, long b, Runnable drive, int reps) {
              if (depth == 0) {
                return time(drive, reps);
              }
              long t = descendA(depth - 1, a + 1, b ^ a, drive, reps);
              return a + b == Long.MIN_VALUE ? t + 1 : t;
            }

            static long descendB(int depth, long a, long b, long c, Runnable drive, int reps) {
              if (depth == 0) {
                return time(drive, reps);
              }
              long t = descendB(depth - 1, a + 1, b ^ a, c + b, drive, reps);
              return a + b + c == Long.MIN_VALUE ? t + 1 : t;
            }

            /** The nanoseconds of {@code reps} drives, at the depth the caller reached. */
            static long time(Runnable drive, int reps) {
              long t0 = System.nanoTime();
              for (int r = 0; r < reps; r++) {
                drive.run();
              }
              return System.nanoTime() - t0;
            }

      `time` must keep a name `descend*` does not match, so that it compiles.
   7. **The timings.** `PASSES` passes; in each, for `d` from 0 to `depths - 1`, one call of
      `descendA(d, 1, 2, drive, reps)`, then for each `d` one of `descendB(d, 1, 2, 3, drive,
      reps)`, each divided by `reps * (double) BUFFER_ROWS`, in nanoseconds a row. A depth's
      timing is the least of its `PASSES` values. `reps` is chosen once a kernel and class, at
      depth 0: one drive timed, then `max(1, ROUND_NANOS / thatDrive)`.
   8. **The reading**, a static method that takes `depths` (512, or 4 in a dry run) and the
      `2 * depths` timings (helper A's, then B's), and returns a record of the median (of a
      sorted copy; the mean of the two middle values), the least, the greatest and the slow
      depths: every index whose timing is at least `SLOW` times the median, with its ratio to
      the median. An index reads as `A:<depth>` below `depths` and `B:<index - depths>` from
      it. Which slow depths are windows is 715b's reading of two runs, not this class's.
   9. **The report.** A `section` per class of `VarkaHyperbolicPortBenchmark.inputs()`. In it,
      after the header line `| kernel | median ns/row | least | greatest | slow depths |`,
      one table row per kernel through `note`:

            | <kernel> | median <ns> | least <ns> | greatest <ns> | <n>: <index> <ratio>, ... |

      with nanoseconds to three decimals, then the 1,024 timings in lines of 16, each line
      opening with its helper and first depth (`A 0:`, `A 16:`, ... `B 496:`). After the
      classes, a section `the rule's inputs`: for `sinh` and for `cosh` and each class, the
      per-lane call's median over the port's, to two decimals. Where the ports are skipped (step
      11), `the rule's inputs` is one note saying so, and their rows read `not swept`. The verdict
      (clear or exposed) is not printed here: it needs both runs of a width (715b).
   10. **Settle and check.** Settle each kernel once, on the `ordinary` class, before its first
       sweep, as `VarkaHyperbolicPortBenchmark.settle` does. Copy it with the constants it reads
       (`MIN_WARM_DRIVES` 8, `STEADY_FRACTION` 0.3, `WARM_WAIT_MILLIS` 30,000, and `passes` 256,
       the probe's `numRows / BUFFER_ROWS`), with the `VarkaTierWitness` watching each kernel's
       class before its first drive, and with the probe's teardown (`finally {
       VarkaTierWitness.close(); loader.release(); }`). Then warm the timing path (3.1): 20,000
       calls each of `descendA(0, 1, 2, drive, 1)` and `descendB(0, 1, 2, 3, drive, 1)`, and note
       the line `sweeping <kernel>` before the first sweep of the run. A timed run fails when the
       settle does not settle, or when, after a sweep,
       `VarkaEmitterTestSupport.allLoopsC2(VarkaEmitterTestSupport.loopLevels(kernelClass))` is
       false, naming the kernel and the class. A dry run prints the tier and never fails on it.
   11. **`runBenchmarkSuite`.** First `require(dryRun() ||
       ManagementFactory.getRuntimeMXBean().getInputArguments().contains(EXCLUDE_FLAG), "a timed
       run needs " + EXCLUDE_FLAG + " on the JVM, or the helpers compile and the depths move by
       steps nobody knows")`, as the probe checks its own flag. Then the self-check (12), the six
       kernels emitted, and per class each kernel settled (once a kernel), swept, checked and
       reported. Note the lane count once, in the first class's section, as the probe does. Where
       `DoubleVector.SPECIES_PREFERRED.length() == 2` and `os.arch` is `amd64` or `x86_64`, skip
       the three ports and note why (3.1): there they box.
   12. **The self-check of the reading**, before any kernel, in every run. A flat series (1,024
       timings of 1.0) reads no slow depth. The same series with index 5 at 1.3 reads one, `A:5`
       at 1.30; with index 5 at 1.2 it reads none; with `depths` 4 and index 6 at 2.0 it reads
       `B:2`. Any other reading fails the run.
   13. **The library arms** (3.2): after the six kernels' sections, a section `atan2 common` with
       the two arms, built only where the lane count is 4 (256 bits); elsewhere one note says
       why. The guarded arm's handle: `MethodHandles.privateLookupIn(Class.forName(
       "io.github.vecbricks.vfdlibm.Atan2"), MethodHandles.lookup()).findStatic(...,
       "atan2Guarded", methodType(DoubleVector.class, DoubleVector.class, DoubleVector.class,
       VectorMask.class))`, held in a `static final` field and called with `invokeExact` and the
       species' all-true mask. Before timing, the two arms' raw bits must agree on every row of
       the class, or the run fails. A timed run fails at setup without the inline flag, as the
       probe's does, but only where the library arms are built.
   14. **The dry run** (`dryRun()`): depths 0 to 3 of each helper, one pass, `reps` 1, and no
       flag needed. It prints the same sections.
3. **The dry run on the laptop:**

        dev/varka_bg.sh start dry -- flock "$VARKA_HEAVY_LOCK" build/sbt "project catalyst" 'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' "Test/runMain org.apache.spark.sql.VarkaStackSweepBenchmark"

   prints the six kernels' rows for each class and `[success]`.
4. **The helpers stay interpreted:** a timed run on the laptop, with `-XX:+PrintCompilation`
   beside the flag:

        dev/varka_bg.sh start timed -- flock "$VARKA_HEAVY_LOCK" build/sbt "project catalyst" 'set Test/javaOptions ++= Seq("-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*", "-XX:+PrintCompilation")' "Test/runMain org.apache.spark.sql.VarkaStackSweepBenchmark"

   Then `grep -E 'VarkaStackSweepBenchmark::descend[AB] \(' target/bg/timed.log` prints nothing
   (HotSpot prints an excluded method as `### Excluding compile:`, with no `(`), and
   `sed -n '/sweeping /,$p' target/bg/timed.log | grep -E 'VarkaStackSweepBenchmark(\$[A-Za-z0-9]+)?::(time|drive|driveChecked) \('`
   prints nothing: no frame of the timing path compiles once the sweeps begin. The laptop's
   timings are diagnosis only and are quoted nowhere.
5. **The plan.** Row 715 of `m8/PLAN.md` opens with `**Started**` and says "715a built on
   `varka-715a-sweep`, PR #<n> open", and section 9 says the same (the lead writes "merged as
   #<n>").

**Not here:** no run on a runner (715b), no `pow` (715c), no default.

### 8.2 Part 715b, the runs and the verdict

The lead's to dispatch (`m8/BUILD_SHEETS.md` section 7: a builder dispatches nothing). It opens
a plan-only pull request first, so that the runs have a number `<n>`, and registers 6.1's
predictions in 9 as "registered". Then:

1. At each of 256 and 128 bits twice, on the EPYC 7763:

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaStackSweepBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend* -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaStackSweepBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16 -XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"

   Each is dispatched again after it has finished; the two copies 715b sent of one width went
   at once instead, since they run in separate JVMs on separate runners and share nothing (9
   records this). A run that drew another CPU fails at the CPU probe; do not dispatch again
   (`VARKA-358.md` 5.2 step 2's rule).
2. Each run's artifact goes into a new empty directory, as `VARKA-358.md` 5.2 step 3, then under
   `sql/catalyst/benchmarks/` as `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-results.txt`,
   `-runner-epyc7763-2-results.txt`, `-runner-epyc7763-128bit-results.txt` and
   `-runner-epyc7763-128bit-2-results.txt`, each with its provenance file. Read every provenance's `cpu:` and `jdk:` lines before committing.
3. **The verdict, in 9:** a window is a slow depth (helper and depth) listed in both files of
   its width for the same kernel and class; the rest is noise, counted. Each swept kernel is
   `clear` or `exposed` at each width (at 128 bits the control and the per-lane calls; the ports
   read `not swept` there), with its windows, their ratios and the jdk of the runs; 6.1's
   predictions 1 to 4 scored. A check of the frame step: helper A's windows, if any, recur at a
   fixed spacing of depths, as vfdlibm's do at 27 (its 152-byte frame, one page plus 8 bytes);
   write the spacing seen.
4. **The lesson.** A new `##` section of `sql/varka/skills/the-jit.md`, after "A bimodal kernel is
   usually the register allocator, and here is how to prove it": "A kernel can run twice as
   slowly at some stack depths on AVX2, with the same code". It holds the effect
   (vecbricks/vfdlibm#202), how it differs from that section's case (the same machine code here,
   at 256 bits, where that one had different code and ran at 128 bits), the check (this sweep,
   since one run cannot see it), and the verdict with its files. Then
   `dev/varka_toc.py SKILLS.md --from sql/varka/skills`.
5. **The rule**, as a paragraph of `sql/varka/.agents/measurements.md` after the one that opens
   "To show that a change made a kernel no slower": a default set from a 256-bit reading on an
   AVX2 host reads a stack-depth sweep of its arms, by their medians, since one stack position
   can halve a kernel's speed with the same code (`plans/m8/VARKA-715.md` 3.3).
6. **If a kernel is exposed**, an item in `m10/SCOPE.md`'s catalogue, numbered 646 or the next
   free after `grep -o -E '^\| [0-9]+ \|' sql/varka/plans/m10/SCOPE.md | sort -n | tail -1`,
   for the emitter's options of 3.4 measured by this sweep, unless the owner opened a row (10,
   question 2). The item also names the cheap exposure check vfdlibm's answer 4 suggests: a
   count of spill copies in the loop, from the disassembly `VarkaAssemblySuite` already reads.
7. The lead posts the verdict on vecbricks/vfdlibm#202, with the pull request's link.

**Done when** the four files are committed from runs on the EPYC 7763, 9 holds the verdict and
the scores, and the lesson and the paragraph are in.

### 8.3 Part 715c, `pow` in the sweep

- **Title:** `[VARKA-715] Sweep pow's port and its per-lane call across stack depths`
- **Branch:** `varka-715c-pow`, from `origin/master` after 715a and 358f4. **Builder:**
  Sonnet-class. **Size:** about 150: a two-column drive and buffers are new.

**B0.** 715a's class is on master (`git ls-files` prints it); `git grep -c -E 'record
PairInputs\(|static List<PairInputs> inputs\(\)|static final int (CHUNK|BUFFER_ROWS) ='
sql/catalyst/src/test/java/org/apache/spark/sql/VarkaPowPortBenchmark.java` prints `4` (the
names `VARKA-358.md` 12.5.5 fixes for 358f4); `git grep -n 'public VarkaVectorIR pow(' --
sql/catalyst/src/main` prints the port's entry, whose signature step 2 uses.

1. `VarkaPowPortBenchmark.java`: drop `private` from those four, as 715a's step 1 did for
   357b3's.
2. `VarkaStackSweepBenchmark`: two arms after the six, `pow, the port inline` (the port's entry
   over `x = new ColumnRef(0, LaneType.DOUBLE)` and `y = new ColumnRef(1, LaneType.DOUBLE)`)
   and `pow, the per-lane call` (`new MathBinary(MathFn.POW, x, y)`), emitted with
   `numInputs` 2 (`VarkaLoopEmitter.emit(name, List.of(root), 2, ...)`). They are swept on
   358f4's four classes in a section of their own, with a drive of its own that passes two
   input addresses in `src` (`new long[2]`), as `VarkaPowPortBenchmark`'s drive does.
3. The section `the rule's inputs` gains `pow`'s three ratios, read on the three classes
   `VARKA-358.md` 12.6 names.
4. The dry run, as 715a's step 3.

358f5 then dispatches the sweep twice at 256 bits beside its probe's runs (`VARKA-358.md`
12.5.6, as this plan amends it).

## 9. Outcome

Planned (29 November 2026).

**Started** (30 November 2026): 715a merged as #1895. It holds
`VarkaStackSweepBenchmark`, with its dry run and its self-check, and vfdlibm's two `atan2` arms;
357b3's `CHUNK`, `BUFFER_ROWS`, `Inputs` and `inputs()` are package-visible. 715c's build is
recorded below.

**715b, the runs** (30 November 2026): 6.1's predictions 1 to 4 and 6 are registered as written
there, before any run. The runs are dispatched on this plan's pull request at `3b825388183`
(`refs/pull/1905/head`): twice at 256 bits with the exclude and inline flags, twice at 128 bits
with the exclude flag (8.2 step 1). Each width's two copies were dispatched at once rather than
one after the other, and each pair is that width's two dispatches of 8.2 step 1.

*1 December 2026:* the four runs drew the EPYC 7763 and are committed, each with its provenance
(`cpu: AMD EPYC 7763 64-Core Processor`, Zulu25.38+201; the 128-bit pair's `inputs:` line also
names `-XX:MaxVectorSize=16`):

| run | width | file |
|---|---|---|
| 46606921114 | 256 bits | `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-results.txt` |
| 46606933292 | 256 bits | `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-2-results.txt` |
| 46599313747 | 128 bits | `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-128bit-results.txt` |
| 46599326319 | 128 bits | `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-128bit-2-results.txt` |

Every provenance's `commit:` line reads `3b825388183`, so both widths were built from one tree.
The first 256-bit pair, 46495134006 and 46494810073, is superseded: it was built at
`b173f40272a`, before master's merge at `b9517f0dba7` brought #1896's emitter changes, so its
readings would not have been comparable with the 128-bit pair's. Runs that drew another CPU
failed at the probe and are not committed: 46606368289, 46606380539 and 46606909222 at 256 bits,
and 46494899492, 46494928508 and 46599340771 at 128 bits.

**The verdict, 1 December 2026.** A window is a slow depth listed in both runs of a width for the
same kernel and class (8.2 step 3); the runs are Zulu25.38+201 on the EPYC 7763. At 256 bits:

| kernel | class | verdict | windows | ratios to the median |
|---|---|---|---|---|
| `sinh, the port inline` | all three | clear | none | |
| `sinh, the per-lane call` | `every row special` | exposed | 8: A:81, 209, 337, 465; B:27, 120, 283, 376 | 1.35 to 1.37 |
| `cosh, the port inline` | all three | clear | none | |
| `cosh, the per-lane call` | `ordinary` | exposed | 8: A:82, 210, 338, 466; B:28, 121, 284, 377 | 1.40 to 1.41 |
| `cosh, the per-lane call` | `every row special` | exposed | 6: A:56, 184, 312, 440; B:237, 493 | 1.51 to 1.71 |
| `exp, the port inline` | all three | clear | none | |
| `control, x * x + x` | all three | clear | none | |
| `vfdlibm VFdlibm.atan2` | `atan2 common` | exposed | 16: A:31, 56, 82, 159, 210, 287, 338, 415, 440, 466; B:121, 191, 237, 377, 447, 493 | 1.26 to 1.47 |
| `vfdlibm Atan2.atan2Guarded` | `atan2 common` | clear | none | |

At 128 bits the ports are not swept (3.1). `sinh, the per-lane call`, `cosh, the per-lane call`
and the control are clear in all three classes: all 19 slow depths there are one-run-only and so
are noise, counted: `sinh` 0 and 1, `cosh` 3 and 7 on `ordinary`; `sinh` 0 and 1, `cosh` 0 and 7
on `every row special`. The 256-bit pair leaves 12 such noise depths beside its windows:
3 and 0 for `sinh`, 5 and 2 for `cosh` at `every row special`, and 0 and 2 for the public
`atan2`.

**The frame step.** At 256 bits helper A's windows recur every 128 levels and helper B's every
256. `4096 / 128 = 32` and `4096 / 256 = 16` are the greatest common divisors the two steps have
with the page, not the steps themselves; with `descendB`'s frame 16 bytes the larger (3.1), the
smallest pair that fits is 32 and 48 bytes. B's two alignments fall 93 and 163 levels apart where
both repeat, and only one of them (237, then 493) recurs in `cosh`'s `every row special` class.
The `atan2` arms' helper-A windows fall at 31, 56 and 82 levels modulo 128, so that kernel's own
frames add two alignments to the helper's.

**6.1's predictions, scored.** 1 holds: the control is clear at both widths. 2 holds: at 128 bits
the control and both per-lane calls are clear. 3 holds for `cosh` and not for `sinh`: on
`ordinary` its call shows 8 windows, 0.78% of the 1,024 depths, at 1.40 to 1.41 times the median,
while `sinh`'s call shows none there and is exposed on `every row special` instead (8 windows,
1.35 to 1.37), so for `sinh` the prediction named the wrong class. 4 holds for `cosh` (the port
0 windows to the call's 8 on `ordinary`) and not for `sinh` (0 against 0); no port shows a window
anywhere.
6 is half right: the public arm shows 16 windows to the guarded arm's 0, but its median is 9.797
ns a row against 16.157, so it is the faster arm by 1.65 times, where vfdlibm's laptop read the
public path about twice the guarded one at one depth.

**715c, the `pow` arms** (9 December 2026): built on `varka-715c-pow`, dry run green, not pushed.
`VarkaStackSweepBenchmark` sweeps `pow`'s port inline (358f2's expansion over `MathFinish`) and
its per-lane `StrictMath.pow` call, emitted with two inputs and driven with two input addresses
(`new long[2]`), on 358f4's four classes and in a section of their own; `the rule's inputs` gains
`pow`'s ratios on the three classes `VARKA-358.md` 12.6 names. The ports' two-lane x86 skip
covers `pow`'s port too. The dry run at the laptop's 8 lanes emits and settles all eight kernels
and sweeps every class, the reading's self-check first; no timing is quoted from it. Otherwise
than its sheet: `VarkaPowPortBenchmark`'s `PairInputs`, `inputs()`, `CHUNK` and `BUFFER_ROWS`
were already package-visible, so B0 prints the sheet's `4` and this part changes no line of that
file; the two vfdlibm `atan2` arms remain 715a's. On the special classes the 4-depth dry run
leaves the port's `loopDense0` at level 3, where the finish path first compiles; a laptop timed
run (timings quoted nowhere) recompiles it to level 4 within the sparse class's sweep, so the
post-sweep tier check passes there.

## 10. Questions for the owner

*Answered 30 November 2026:* the owner took both recommendations, (a) and (a): the sweep's
medians decide a flag, and an exposed kernel leads to an `m10/SCOPE.md` item.

1. **When the sweep's medians and the probe's best times disagree on a flag, which decides?**
   - (a) *Recommended:* the sweep's medians. No single stack position moves them, and a query
     calls a kernel from many depths. Con: the probe, the committed record of each table, no
     longer decides on its own.
   - (b) Both must say on. A window can then only keep a flag off, never turn one on. Con: a port
     that wins on the median but sits in a window at the probe's depth stays off.
2. **If 715b finds a kernel exposed, what follows in milestone 8?**
   - (a) *Recommended:* the verdict, the lesson and an `m10/SCOPE.md` item for the emitter's
     options (3.4). Con: the emitter question waits for milestone 10.
   - (b) A row of milestone 8 for an emitter change, built once #202's reproducer says what to
     avoid. Con: milestone 8's goal is new types.

## 11. Done when

The four sweep files of 715b are committed from runs on the EPYC 7763, 9 holds each kernel's
verdict at both widths and scores 6.1, `the-jit.md` holds the lesson and
`.agents/measurements.md` the rule, and 357b6's verdict reads the sweep.
