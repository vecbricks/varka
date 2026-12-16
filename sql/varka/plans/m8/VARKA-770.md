# VARKA-770: the narrow class of the hyperbolic benchmark, and the haversine query

## 1. Where this came from

Row 770 of `m8/PLAN.md`, filed on 12 December 2026 from the post "Eight lanes at once" (row 754,
`POST_AVX512.md`). It has two parts. **770a** (this plan, built on `varka-770`, no PR number
yet) adds one input class to `VarkaHyperbolicPortBenchmark`: a narrow class `|x| < 1`, so that a
shape dispatch's win (row 760) is not an artifact of a range whose vectors mostly sit in one
path. **770b** is the haversine query class, the row's real-query measure, in a benchmark of its
own; it waits on row 750's `atan2` port (#2105, not merged). The filing also named a composite
`sinh(x) + cosh(x) + tanh(x)`; the owner withdrew it on 13 December 2026 as a synthetic
expression, since he wants benchmarks of real use cases. What building it measured is kept in
3.4, as the finding that led to rows 775 and 776.

## 2. The admission check, done

What has to be true: the narrow class's arms answer the bits of their references before they
are timed, at the host's own width, with no existing row or name moved.

1. The harness already holds each arm to a reference (`checkBits`): the stock projection to the
   per-lane call kernel, and `StrictMath`, vfdlibm and the port kernel to each other. A new class
   goes through the same check, raw bits, NaN payloads included, no tolerance.
2. A dry run (`-Dvarka.bench.dryRun=true`, `-XX:MaxVectorSize=64` on the laptop, which has a
   256-bit datapath and so runs at 256 bits) runs that check over every class of every function,
   the narrow class included; the result is in section 9.

## 3. The design

### 3.1 The mechanism

- `narrow()`: `x` in `(-1, 1)`, seed `0x770`, label "narrow x in (-1, 1)".
- `inputs(Fn)` appends it after the three classes for `sinh`, `cosh` and `tanh`. `inputs()`,
  which `VarkaStackSweepBenchmark` reads, is unchanged, and the three existing classes keep their
  rows and names. The three tables gain one class, and arm 5 runs on it.

### 3.2 What is deliberately unchanged

The twelve functions' other classes and rows, `inputs()`, arm 5, the compiler and every
main-source file. The haversine class is 770b.

### 3.3 Registered op counts

Not applicable: no emitter or IR change.

### 3.4 The finding from the withdrawn composite

A first form of 770a timed the composite `sinh(x) + cosh(x) + tanh(x)`, arms 1 to 3. Its fused
arm 4 did not exist: the three ports in one kernel are over HotSpot's 8,000-byte method limit.
The sizes (laptop, 8 lanes, `dev/varka_emit.sh` builder path, `loopMasked0` bytes, `cse` on,
which is the default; with `cse` off none of these fits the class file): sinh 4,642, cosh 5,507
and tanh 2,826 alone, 12,975 summed; sinh + cosh 6,267, which fits; sinh + cosh + tanh 9,016, so
CSE already saves 3,959 bytes (the `epilogueMasked0` is 9,049). `VarkaLoopEmitter.emit` declines
it with "output [0] cannot be regrouped smaller". sinh and cosh share 225 nodes, among them the
131-node `expm1Core(ax)` result; tanh shares only literals, `|x|` and two compares.

Two rows follow. **Row 775**: a cosh built on `expm1Core(ax)` plus expm1's tiny form only
measured 5,507 to 4,758 alone (`epilogueMasked0` 5,548 to 4,791), about 14% in every query that
holds cosh, in a probe whose bit-exactness was not checked. **Row 776**: one output over the
budget can only decline today; the composite's 9,016 bytes is the evidence that the limit is
reachable, and the row starts when a real query's kernel hits it. The composite itself is not
built: the owner wants real use cases (770b), not a synthetic sum.

## 4. Files

| file | what |
|---|---|
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaHyperbolicPortBenchmark.java` | the narrow class |
| `sql/varka/plans/figures/hyperbolic.py` | the class pattern knows the narrow class |
| `sql/varka/plans/m8/PLAN.md` | row 770 rewritten; rows 775 and 776 filed |
| `sql/varka/plans/m8/VARKA-770.md` | this plan |

## 5. Tests, and what each is for

The benchmark is its own check: a run fails unless every arm's bits equal its reference on every
class (`checkBits`), the narrow class included. The dry run is the test that runs here; the
timed run is the lead's, on a 512-bit host. No new suite.

## 6. The measurement

The class `VarkaHyperbolicPortBenchmark`, sections `sinh`, `cosh` and `tanh` (each gains the
narrow class), dispatched through `benchmark.yml` on a native 512-bit EPYC (and at
`-XX:MaxVectorSize=16` for the 128-bit file), with
`-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*` only. Results are committed only
from that run (`measurements.md`), not from this part.

### 6.1 Prediction, registered before the run

The narrow class leaves arm 5's win over arm 4 unchanged or larger than on `[-10, 10)`, because
every vector takes the slim body.

## 7. Risks

A new class changes the number of cases a table prints. Two readers parse the results file by
class name: the accelerator summary (`dev/varka_accel_bench.py`) reads each table's first
ordinary class by its heading, which the narrow class does not rename; and the figure script
`sql/varka/plans/figures/hyperbolic.py` (figures 75 and 78) matches a class by name, so its
pattern now knows the narrow class and a later run cannot overwrite the every-row-special
entry. Figure 78 does not draw the narrow class.

## 8. Sequencing

770a, branch `varka-770`: this plan, then the benchmark change. 770b (haversine) follows #2105.

## 9. Outcome

Part 770a, built on `varka-770`. No timing is committed.

- **The dry run** (laptop, `-XX:MaxVectorSize=64`, 8 lanes) passed the bit check on all 48
  classes of the twelve functions, the narrow class of `sinh`, `cosh` and `tanh` included, and
  arm 5 took the slim body on 2,048 of 2,048 vectors of each narrow class. The Spark-to-
  `StrictMath` count is 0 of 16,384 rows for `sinh` and `cosh` and 7,352 for `tanh`, as on its
  other classes, since `Math.tanh` is Intel's stub on x86.
- The composite class was built, then withdrawn (section 1); rows 775 and 776 hold its finding.

**16 December 2026, built on `varka-760b-770`.** What was left is the narrow class's run on a
native 512-bit host; the class is in the benchmark since 770a. No code is needed for it: the
dispatch (the dispatch commands in the pull request) runs the hyperbolic sections alone through
`-Dvarka.bench.functions=sinh,cosh,tanh`, which reaches the narrow class past `exp`'s section.
