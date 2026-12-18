# VARKA-784: hoist per-lane library calls out of the vector loop into a scalar strip

## 1. Where this came from

Row 784 of `m8/PLAN.md`, filed 13 December 2026 from part 770b's haversine runs and the lead's
diagnosis of them (`m8/results/VARKA-789-chained-lane-calls.md`). Row 789 (merged as #2182)
removed the chain between a vector's calls: each lane is read from the untouched source vector.
What is left is the cost around each call: an extract, an insert, a spill and a `vzeroupper` per
lane, inside a loop whose other vectors are live across every call. Row 785's ceiling arm
`scalar strip prototype` (`VarkaHaversineBenchmark`, `stripPass`) shows the form's reach: it ran
at 51.5 ns a row against stock Spark's 89.8 on the EPYC 7763 and 29.9 against 59.1 on the 9V45,
bits equal (`VarkaHaversineBenchmark-jdk25-runner-*-ceilings-results.txt`).

## 2. The admission check, done

The prototype is the check, and it is committed: per strip of 512 rows the vector parts write the
arguments of `sin`, `cos` and `atan2` to `double[]`, tight scalar loops of `Math` calls run over
them, and the next vector part loads the results. It would have rejected the row had it read at
or above the `scalar loop, Math` arm. The emitted form is what 3 below builds; the prototype's
`STRIP` of 512 is a hand-picked size, and 3.3 derives the emitter's from the plane count.

What the emitter has today (read from `origin/master`, `ee7180d9a8c`):

- `VarkaVectorWalk.emitMathUnary` calls `emitMathLaneCall` for a `MathFn` with `laneCall()`;
  `emitMathBinary` is the two-operand form, with its operands in `Slots.binaryTmp`; both unroll
  over the baked lane count (`VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL`) and honour
  `FloatingFault.MATH_OTHER_CLASS`. `MathFinish` is a third site and keeps its own form.
- The main loop is `VarkaBodyEmitter.emitVectorLoop`: one `for (i < loopBound)` over
  `emitLaneGroup`, which is the whole lane group's walk and stores. The epilogue runs the same
  body once, masked, over the rows past `loopBound`.
- The scratch is `VarkaFusedKernel.scratchBytesPerRow()` times the batch's length, from the
  evaluator's task allocator or, off a task, `VarkaScratch.forRows`; a body maps it once as one
  segment (`emitScratch`) and a plane of it is `dataBytes` bytes, addressed
  `byteOffset + plane * dataBytes` (`VarkaChronoLowering.emitScratchOffset`). Today only a
  materialized calendar prefix (`Analysis.materialized`, `SCRATCH_VECTORS` planes a prefix) uses it.

## 3. The design

### 3.1 The mechanism: loop fission by call depth

Behind the new emit option `stripCalls` (default `true` from 784c), a dense loop body that holds per-lane
calls runs its rows in chunks of `CH`, and per chunk, in stages:

1. A call's **level** is 1 plus the highest level of a call below it (`sin(x)` 1,
   `atan2(sqrt(sin(x)), ...)` 2). For each level `L`, one *argument loop* walks the chunk's lane
   groups and, for each call of level `L` the body reaches, walks its operand(s) and stores the
   vector to the call's plane (`intoMemorySegment` at the chunk's origin plus `plane` strides, 3.3). A call of a
   lower level met inside an operand is a load of its result (below), so a chain of calls needs
   one stage a level.
2. Then, for each call of that level, one *scalar loop* over the chunk's rows:
   `seg.set(D, off, fn(seg.get(D, off)))` for a unary call, `fn(get(a), get(b))` written to `a`'s
   plane for a binary one; a plain `int` row index, `off = base + (long) row * 8`, no lane
   extract, no insert, no vector live across it. The same `Math` (or, under the planted fault,
   `StrictMath`) method on the same value, so the bits are the lane form's.
3. The *final loop* is the existing `emitLaneGroup` over the chunk, in which a call node is
   `fromMemorySegment` of its plane: the call's operand is not walked at all in the dense body,
   since the dense body keeps no validity word and the operand's vector is not read.

Every call is made on every lane, a padding lane's too, as the lane form does (the call is pure
and the answer of a lane the validity word discards is not read).

### 3.2 Where the pieces live

- **Analysis** (`Analysis.java`): `stripCalls`, a `LinkedHashMap<VarkaVectorIR, StripCall>` of the
  kernel's `MathUnary` and `MathBinary` calls with `laneCall()`, in topological order, each with
  its level and its first plane (a binary call has two, the result written over the first). It is
  empty unless the option is on and the kernel is baked-lane, 64-bit lane, not `mixed()` and
  `narrowGroups() == 1`. `scratchBytesPerRow()` adds `planes * lane.byteStride` after the
  materialized prefixes' planes, and `hasScratch()` is true for either, so the kernel's runtime
  scratch contract (`VarkaFusedKernel`, the evaluator, the warm-up) needs no new path: the size is
  the one method.
- **Slots** (`Slots.java`): for a dense LOOP body whose outputs reach a strip call, `strip` is
  true and three locals are allocated last (`stripStart`, `stripEnd`, `stripRow`), with
  `scratchSeg` allocated for the body as the materialized prefix's is; nothing is allocated for
  any other body, so with the option off no kernel's local numbering moves.
- **VarkaBodyEmitter** (`emitVectorLoop`): the chunk loop of 3.1 replaces the plain loop when
  `s.strip`. The per-group prologue and walk-state resets of `emitLaneGroup` are factored into
  `beginLaneGroup`, which the argument loop calls too, so each stage starts with fresh `computed`,
  shared-node locals and arm conditions (a node shared by two stages is walked again in each; C2
  drops the dead copies). `emitScratch` maps `materialized.size() * SCRATCH_VECTORS + planes`
  planes.
- **VarkaVectorWalk**: `emitMathUnary` and `emitMathBinary` emit the load of the result plane when
  `s.strip` and the node is a strip call; otherwise, as today, the lane form.
- **Option**: `stripCalls` in `VarkaEmitOptions` (six places) and `VarkaEmitOption.TABLE`
  (`Reason.REFERENCE`, the lane form being the reference the strip is checked against; `FlagTag`),
  test-only, no SQL configuration and no line in `docs/sql-varka.md` (`ADDING_AN_OPTION.md` step 7).

### 3.3 The chunk and the scratch layout

A chunk's planes are one block of the strip's region of scratch (784c). The region is
`planes * dataBytes` bytes after the materialized prefixes', as it was, so a short batch costs
`planes * length * 8` bytes and never `CH`-sized planes it cannot fill, and `scratchBytesPerRow`
is unchanged. Inside it the chunk of rows `[start, end)` is the block of `planes * (end - start) *
8` bytes at `start * planes * 8`, its planes `(end - start) * 8` bytes apart: plane `p` of row `r`
is at `start * planes * 8 + p * (end - start) * 8 + (r - start) * 8`
(`VarkaStripEmitter.emitChunkLayout`, two long locals a chunk). `CH` is baked at emit: the largest
power of two with `planes * 8 * CH` at most 16 KiB (half of a 32 KiB L1, the prototype's 16 KB),
at least 64 and at least the lane count; haversine's six planes give 256. So the planes a chunk
touches are one contiguous block of at most 16 KiB, whatever the batch's length: the working set
is the chunk's, and no more than four lines of it fall in one set of an 8-way L1 (sixteen KiB
holds four lines of every set). Before 784c a plane was `dataBytes` from the next, so at a length
that was a multiple of 512 rows a row's planes were a multiple of 4 KiB apart and every plane's
row `r` was in one set, with the loads and stores of the stages passing for each other's address
(4 KiB aliasing); a chunk's stride is its own length, which for a full chunk can still be a 4 KiB
multiple (two planes of 1024 rows, 8 KiB), where the bound above is what holds. The padded
alternative (a stride of `dataBytes` plus a line) was not taken: it needs scratch beyond the
`scratchBytesPerRow * length` that every caller allocates (`VarkaScratch.forRows`, the task's
own buffers), where the block layout needs none.

### 3.4 What is deliberately unchanged

Each is its own part or is left, and the lane form stays for it:

- **The masked body** (a batch with a null in a referenced column): a call's validity word is its
  operand's, written by the walk into a per-group local, and a later stage reading a word stored
  in an earlier stage's loop is stale (the verifier's complaint at the top of `emitVectorLoop`).
  784b carries each call's word across stages or recomputes it. In 784a the masked body keeps row
  789's lane form.
- **The epilogue** (the rows past `loopBound`, under one mask): lane form. Its rows are fewer
  than one lane group.
- **`MathFinish`**: its calls are conditional on a mask and its vector is the accumulator; lane
  form, with its own row (the condition's lanes are few).
- **Kernels with a condition** (`IfElse`, a `Cond` root or operand): taken since 784b, in the
  dense body (3.6); the masked body and the epilogue keep the lane form.
- **The planes' stride and the budget**: 784c lays a chunk's planes out as one block (3.3) and
  prices the stages' re-walks in the grouping's weights: a node that two walks emit (the final
  loop and a stage, or two stages) weighs once for each (`VarkaEmitBudget.stripWalks`,
  `GroupOps.stripWalks`). The cost model's per-method byte and call-site prediction is not
  repriced; row 783's refit with the strip (784d) does that.
- **Kernels with `mixed()` lanes or `narrowGroups() > 1`**: the loop steps differently, and a
  kernel with both a call and a calendar prefix is one of them; lane form.
- **The default**: `stripCalls` was `false` through 784a and 784b, so no committed shape hash,
  byte count or audit line moved (`ADDING_AN_OPTION.md`, "What the default must satisfy"). 784c
  flips it, in its last commit, after the EPYC runs of 17 December 2026 (section 9); the lane form
  stays the value `stripCalls=false` of the matrix and the fuzzer.
- **The cost model** (row 335) and its per-lane-call term: row 783 refits it with the strip
  (784d); the strip changes no price in 784a.

### 3.5 Registered op counts

Asserted in the new suite from the emitted bytes, not counted by hand: with the option on, a
dense loop method holds no `Vector.lane` or `Vector.withLane` invocation for a strip call, one
`intoMemorySegment` a call operand and one `fromMemorySegment` a call result, and one
`Math` invocation a call; with it off the bytes are the committed ones.

### 3.6 784b: a kernel with a condition

A stage walks a call's operand and not the `IfElse` above it, and the review of 784a found the two
ways that goes wrong. Values do not: a blend is computed in the final loop, a call is made on
every lane and a lane its arm does not select is never read. Guards do. (1) A guard under an arm
(a checked division, say) condemns the batch only where the arm's condition holds, and the
condition's mask is a local the walk of the `IfElse` stores before its arms; a stage that walks the
guard without the `IfElse` read an unset local. So each stage first emits the conditions of every
chain of every guard it walks, a one-chain guard's too (`VarkaBodyEmitter.emitStageConditions`,
`Analysis.stripGuardsOf`), the same `emitChainConditions` the multi-chain guards already use.
(2) A condition holding a call of the stage's level or above would be computed from a plane its
scalar loop has not filled yet. `Analysis.stripPlan` checks that for every guard of every stage
(`stripConditionsAvailable`) and, where one fails, declines the strip for the whole kernel, which
then answers in the lane form; a condition holding a call of a lower level is a load of a plane an
earlier stage filled, and the haversine kernel with the `atan2` port (its branches are conditions on
values that hold `sin` and `cos`, calls of level 1) is taken. The final loop is the ordinary walk,
in which each call is a load: its conditions, blends and arm conditions are emitted as in the lane
form. The masked body keeps the lane form (the word of a call's operand is not carried across the
stages), so a batch with a null in a referenced column runs as before.

## 4. Files

| file | what |
|---|---|
| `VarkaEmitOptions.java` | `stripCalls` component, builder, `withStripCalls` |
| `VarkaEmitOption.java` | the table entry, with its reason |
| `Analysis.java` | the strip calls, levels, planes; `scratchBytesPerRow`, `hasScratch` |
| `Slots.java` | `strip`, the three locals, `scratchSeg` for a strip body |
| `VarkaBodyEmitter.java` | the chunk loop, `beginLaneGroup`, the scratch segment's size |
| `VarkaVectorWalk.java` | the result load in `emitMathUnary`, `emitMathBinary` |
| `VarkaStripCallsSuite.java` (test) | the new suite of 5; 784c adds the layout and the re-walk pricing |
| `VarkaEmitOptionSuite.scala`, `VarkaMatrixSuite.scala`, `VarkaMatrixRuns.java` | the reason line, `C2_OPTIONS`, `changesC2` |
| `sql/varka/matrix/option-classes.tsv` | the option's row |

Size, in counted lines (`dev/varka_msg_check.py size`): the plan 160, the option 45, the emitter
and analysis 260, the suite 190, the lists 15: about 670 for 784a, under 1000.

## 5. Tests, and what each is for

- `VarkaStripCallsSuite` (JUnit 5, `@VarkaSuite(ownJvm = true)`, 2, 4 and 8 lanes), the oracle
  being the scalar `Math` method per row, evaluated by the suite on the shape's own tree:
  1. bits and validity equal at lengths on both sides of every chunk size the shapes have (512
     to 2048 rows), with a remainder past `loopBound`, over `tanh(x)`, `atan2(x, y)`,
     `sin(cos(x))`, `atan2(sin(x), cos(y))` and two outputs sharing `sin(x)`, each with no nulls
     (the dense body) and with every fifth row null in each column (the masked body, in lane
     form), which also crosses a chunk boundary and a partial chunk;
  2. the structure: with the option on the dense loop method holds one library call a call node
     and no `lane` or `withLane`, and stores each operand with `intoMemorySegment`; the masked
     loop keeps one call a lane; without the option the dense loop holds `withLane`;
  3. `scratchBytesPerRow()` is 8 a plane (the shapes' planes: 1, 2, 2, 4 and 2) under the option
     and 0 without, and every batch of length 1 runs through `VarkaScratch.forRows`.
  A kernel that holds both a strip call and a materialized calendar prefix does not exist today:
  a call is a `DOUBLE` operand and a prefix is `INT`, so the kernel is `mixed()` and takes the
  lane form. 3.2 lays the strip's planes after the prefixes' all the same, and the first row to
  build such a kernel owes the test. `MathFinish` kernels are the masked body's in 784b.
- The planted fault: the existing math suites' `MATH_OTHER_CLASS` plant, run under the option,
  must still fail where the classes differ (the strip calls the other class).
- Under the option, by `dev/varka_matrix.sh --config stripCalls=true`: `VarkaMathExactSuite`,
  the emitter and IR fuzz suites, `VarkaEmittedBytesSuite`, the option suites, and every suite
  that names `mathPort`, `VarkaMath` or `Math.` (the list in 784a's commit message). At the
  defaults the same suites run in the gate.

## 6. The measurement

(Landed early, 16 December 2026, on `varka-784-haversine-arms`: the arms are the two labelled
`Varka kernel, stripCalls, atan2 the per-lane call` and `..., atan2 the fdlibm port`, at the
host's own species only; the 9V45's 256-bit reading comes from its `-XX:MaxVectorSize=32` run,
not a `lanesOverride` strip arm. What follows is the first plan.)
784c: `VarkaHaversineBenchmark` gains the arm `Varka kernel, stripCalls` beside its lane-form arms
(both named by what they are, so the labels outlive the default), dispatched on the EPYC 7763 and
the 9V45 (`skills/benchmarking.md`), bits checked by the benchmark's own exactness line. The
control rows are the `scalar loop, Math` and the `scalar strip prototype` arms of row 785. No
number is taken on the laptop.

### 6.1 Predictions, registered before the run

1. The default haversine kernel under `stripCalls` reads at or under stock Spark's time a row on
   both hosts, between 0.8 and 1.1 times the prototype's rate: the kernel's strip differs from the
   prototype in one thing, the chunk loop's own validity-free stores.
2. `VarkaHyperbolicPortBenchmark`'s per-lane `tanh` row, one call a row, moves toward `Math`'s
   own loop (its committed ratio is 2.06 and 1.85 times, row 789's file), by half or more.
3. No allocation a pass: the benchmark's allocation line reads 0 B, as the lane form's.

## 7. Risks

1. A stage reading walk state an earlier stage set (a shared node's local, an arm condition, a
   guard accumulator) reads a stale or unset local: the verifier fails the class, which test 2
   of the suite and the fuzzer's option draw show at once.
2. The strip's planes overrun the scratch: `scratchBytesPerRow` and `emitScratch` disagree. Test 5
   and the sanitizer's checked mapping (the matrix passes `-Dvarka.sanitizeMemory=true`) show it.
3. An option changing the loop nest changes what C2 compiles, so it joins `C2_OPTIONS`; the
   JIT-measuring suites then run it only under it.

## 8. Sequencing

- **784a** (`varka-784`, from master): the option and the strip behind it, dense LOOP bodies, the
  suite; default off; no generated file moves except what the option's table entry moves
  (`emitted_bytes.json` `option_arms` only if the entry is `Subject`-limited; expected none).
- **784b** (after 784a): the dense body of a kernel with a condition (3.6), which the haversine
  kernel with the `atan2` port needs. Re-scoped on 16 December 2026 from "the masked body, which
  carries each call's validity word across the stages; `MathFinish`": neither is built, since no
  benchmark kernel runs them; a kernel with a null in a referenced column keeps the lane form.
- **784c** (after 784b, a Sonnet-class part with the EPYC dispatches): the benchmark arm, the two
  committed runs, and the default flip in its last commit with the regenerated generated files.
- **784d** (after 784c): row 783's fit refitted with the strip form; the row's done-when lists it.
- **784e** (`varka-784e`, from master, independent of 784a to 784d; owner's word of 17 December
  2026): `atan2`'s special cases behind a guard. `VarkaMathPort.atan2Dispatched` is the general
  path of e_atan2.c (lines 67-122) in every lane and a `MathFinish` over the lanes with a zero, an
  infinity or a NaN in either operand, built under `mathPortDispatch` as `sinh`'s is
  (`VarkaMathCompiler.dispatchesAtan2`); arm 6 of `VarkaHyperbolicPortBenchmark` times it on the
  EPYC 7763 and the 9V45. An honest no-win closes the part.

## 9. Outcome

Filled in as the parts land. 784a: built on `varka-784`.

16 December 2026: `VarkaHaversineBenchmark` holds the two arms `Varka kernel, stripCalls, atan2
the per-lane call` and `..., atan2 the fdlibm port` (each bits-checked against stock Spark before
timing). The dry run: the call kernel takes the strip (48 scratch bytes a row, bits equal on both
classes); the port kernel does not (0 bytes, its arm is left out with a note), because the port
blends its branches with `IfElse` and `Cond` nodes, which 3.4 leaves in lane form until 784b. Owed:
the runs of 784c on the EPYC 7763, the 9V45 at 512 and at 256 bits and Arm, of which the port arm
waits for 784b. The strip arms exist at the host's own species only (no `lanesOverride` 4 strip
arm), so the 9V45's 256-bit reading is its `-XX:MaxVectorSize=32` run.

16 December 2026 (later): 784b built on `varka-784b`. `Analysis.stripPlan` no longer declines a
kernel holding a `Cond` or `IfElse`; it declines (whole kernel) only where a guard's arm condition
holds a call the guard's stage has not filled (3.6), and each stage emits the conditions its guards
need before its operands (`VarkaBodyEmitter.emitStageConditions`). The masked body, the epilogue
and `MathFinish` keep the lane form, as 3.6 says; the masked-body strip (a call's validity word
carried across stages) is left to a row of its own if a benchmark kernel needs it, and none does
(the benchmarks run the dense body). `VarkaStripCallsSuite` holds nine shapes with a condition
(a call under an arm, a blend between two levels, a condition holding calls, a guard under an
arm, the decline) at 2, 4 and 8 lanes against the lane form and `Math`, and the guard's status
against the lane form's. The dry run of `VarkaHaversineBenchmark`: the strip arm of the call kernel
takes the form (6 planes, 48 scratch bytes a row) and now also the port kernel (4 planes, 32
bytes a row), each bits
equal to stock Spark's on both classes; the call arm had been built under the defaults, where the
port is on since row 750, and is built with `mathPortAtan2` off. Owed: the runs of 784c.

17 December 2026: the runs of the strip with 784b on the runners, `VarkaHaversineBenchmark` on
`world, any two points`, ns a row (best of the iterations), committed beside the earlier runs:

| Runner and width | Stock Spark | Kernel, `atan2` call | Kernel, `atan2` port | Strip, call | Strip, port | Run |
| :--- | ---: | ---: | ---: | ---: | ---: | :--- |
| EPYC 7763, 256 bits | 90.2 | 62.2 | 61.2 | 57.9 | 51.3 | `benchmark.yml` 49860826986, `-runner-epyc7763-784b-` |
| EPYC 9V45, 512 bits | 69.5 | 45.1 | 39.1 | 36.8 | 36.4 | 49906255482, `-runner-epyc9v45-784b-` |
| EPYC 9V45, 256 bits | 57.2 | 39.9 | 34.1 | 30.6 | 31.6 | 49915482553, `-runner-epyc9v45-256bit-784b-` |

The strip is the fastest kernel on all three: 1.76, 1.91 and 1.87 times stock Spark. With the
strip, `atan2`'s port gains on the 7763 (51.3 against 57.9) and is level with the call on the 9V45.
These are the runs 784c reads before it turns `stripCalls` on by default.

17 December 2026: 784c built on `varka-784c` (no pull request yet): (1) the planes' stride: a
chunk's planes are one contiguous block of the strip's region, `(end - start) * 8` bytes apart
(3.3), the region and `scratchBytesPerRow` unchanged; (2) the grouping prices a stripped kernel's
re-walks (3.4); (3) the default flip, in the last commit: `stripCalls` is on by default, the lane
form is the matrix configuration `stripCalls=false` and the tag `|laneCalls`. The committed runs
that justify it are the three of the table above, `benchmark.yml` 49860826986 (EPYC 7763, 256
bits: stock 90.2 ns a row, lane form 62.2 with the call and 61.2 with the port, strip 57.9 and
51.3), 49906255482 (EPYC 9V45, 512 bits: 69.5; 45.1 and 39.1; 36.8 and 36.4) and 49915482553
(9V45 at 256 bits: 57.2; 39.9 and 34.1; 30.6 and 31.6): the strip is the fastest kernel on each,
1.76 to 1.91 times stock Spark, with the bits of stock Spark's, as each arm's exactness line
checks. The kernels the flip moves are every one with a per-lane `MathUnary` or `MathBinary` call
in a 64-bit lane at a baked lane count and one lane an iteration; the benchmarks' lane-form arms,
`VarkaPerLaneCallSuite`, the budget suite's per-lane weight rows and the cost corpus are pinned to
`withStripCalls(false)`, the last until 784d refits the prices.
The three runs are x86 at 256 and 512 bits and predate 784c's layout and pricing; 128-bit x86 and
Arm take the strip by default with no committed run of it, which the first dispatch after the merge
owes. The other benchmarks' per-lane call arms (hyperbolic, pow port, stack sweep) are pinned to the
lane form their committed results measured.

17 December 2026 (784c, after CI's first Build): a dense body answers `isNull`/`isNotNull` of a
condition constant and does not emit it, so a call held only by such a condition was planned as a
strip call whose stage read an operand column no dense body maps ("data segment is read but not
built"; `Math functions as conditions: sin(x) < 0.5D under IS NULL ...`). `Analysis.stripPlan` now
declines the strip whole for such a kernel (`callsReachedDense`), and `VarkaStripCallsSuite` holds
the shapes; `option-classes.tsv` also names `VarkaLoopEmitter.java` as a reader of `stripCalls()`.

The matrix then found two more (784c, `shareWholeNodes=false` and `guardUnderArm=false`). Without
whole-node sharing a kernel splits into several groups, and `Slots.plan` gave a group every strip
call of the plan that its output tree held, though the dense body skips the condition under a null
test; it now takes the calls of the body's emitted set. Without `guardUnderArm` no arm condition
qualifies a guard, so the strip is taken where the plan declined it, and a zero divisor condemns
the batch in the lane form and the strip alike; `VarkaStripCallsSuite` states both expectations
by the configuration.

784e: built on `varka-784e`, 17 December 2026, not yet measured. The form: `atan2Dispatched` is the
shared general path (`atan2General`: the quotient's `atan`, the shortcuts of lines 112-113 and the
quadrants of lines 115-122, which the blended form and this one build from the same code, so the
blended tree and its literal table do not move) under a finish whose rare condition is four
compares and three ors (`|x|` or `|y|` at or above the infinity's bits, or either zero), where the
blended form carries twelve blends of constants. The finish calls `Math.atan2` per rare lane, so a
lane of two NaNs of different payloads answers Spark's payload, not the port's. The compiler builds
it where `mathPortDispatch` is on (the option stands for `mathPortAtan2`, as for `sinh`), the width
bakes a double lane count, and no operand literal is a zero, an infinity or a NaN
(`atan2FinishesEveryLane`: the finish would call in every lane, so the blended port stays). The body
has no double-to-long cast, so no level keeps the call (nor does any for `sinh`'s since
VARKA-761c). A tree holding a binary
finish takes `pow`'s chain-depth cap (`holdsFinish`), 128, in place of the port cap. Data with a
special operand in every row still pays the body and the calls, which no compile-time test can
tell. Tests: `VarkaAtan2DispatchSuite` (every class, the edge pairs in every lane position, nulls,
shape, method size, allocation) and two cases in `VarkaMathCompilerSuite`. Owed: the EPYC 7763 and
9V45 reading of arm 6 against arm 4 and vfdlibm's `Atan2` (predicted at most 1.3x on common data, no
gain or a loss on the every-special class); the part closes as a no-win if the ordinary class does
not move.
The option is shared: `mathPortDispatch` builds `sinh` and `atan2` both as their dispatched forms
and overrides `mathPortAtan2=false`, so a default flip in 784c on `sinh`'s reading alone would
flip `atan2`; 784c reads the two functions' tables apart, and splits the option if they differ.

18 December 2026: part 784f, a fix on master after #2228 (`varka-784f`). Two things broke under the
option matrix (run 50058383601). (1) `stripCalls=true`: a dense body answers a null test over a
condition constant and does not enter what is under it (`Slots.emittedNodes`), but `Slots.plan`
listed the strip calls of the body's full subtrees, so `(isNull (sin(x) < y))` got a stage that
walked a column the body maps no data segment for (`elideUnreadLocals`), and emission failed; the
plan now lists the calls in the body's emitted set. In the merged code 784c's
`Analysis.callsReachedDense` supersedes the rest: a call no output's dense body reaches makes the
plan decline the strip whole, and the plane of a call that another group reaches
(`shareWholeNodes=false`) is still counted, scratch a plane more than the body uses. (2) `guardUnderArm=false`:
three `VarkaStripCallsSuite` tests assume guards qualified by their arms, as the default has them.
With the option off a guard condemns wherever it fails, in the lane form and the strip alike, and
no arm condition is left for the stage-level check to decline on. The emitter is right there: the
tests pin `guardUnderArm` on, and `guardUnderArmOff` holds the off form (status and bits against
the lane form). `nullTestOverCallCondition` holds the first.

18 December 2026: the runs of part 784c (made on 17 December), `VarkaHaversineBenchmark` at #2241's head `a74b46b679d`
(the strip's per-chunk layout), on `world, any two points`, ns a row (best of the iterations),
committed beside the 784b runs as `-784c-` (the runs are in each `-provenance.txt`):

| Runner and width | Stock Spark | Strip, call | Strip, port | Hand strip | Call / hand | Port / hand | `benchmark.yml` run |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :--- |
| EPYC 7763, 256 bits | 88.0 | 52.7 | 49.9 | 48.2 | 1.09 | 1.04 | 50004448004 |
| EPYC 9V45, 512 bits | 63.9 | 34.8 | 32.2 | 31.7 | 1.10 | 1.02 | 50017071678 |
| EPYC 9V45, 256 bits | 59.4 | 31.9 | 32.0 | 30.2 | 1.06 | 1.06 | 50174673449 |
| Arm Neoverse N2, 128 bits | 83.4 | 64.4 | 57.1 | 58.0 | 1.11 | 0.98 | 50004465741 |

The hand strip is the `scalar strip prototype` arm. Against 784b's runs the strip with the call
moved, on the 7763 from 1.19 times the hand strip (57.9 over 48.5) to 1.09, on the 9V45 at 512
bits from 1.02 (36.8 over 36.2) to 1.10, and at 256 bits from 1.03 (30.6 over 29.6) to 1.06.
The 784b runs are of #2228's heads and these of #2241's, so each move mixes the layout with the
runs' spread on shared runners, and only the spread is measured here: the 7763's stock Spark
row differs by 2.2 ns from 784b's (88.0 against 90.2). On the 7763 the strip with the call is
5.2 ns a row faster than in 784b and the hand strip 0.3. On the 9V45 at 512 bits the ratio rose
because the hand strip got 4.5 ns faster and the kernel 2.0; at 256 bits because the kernel got
1.3 ns slower and the hand strip 0.6. On Arm the strip with the port, 57.1 ns, is under the hand
strip's 58.0 and stock Spark's 83.4. The runs were made on 17 December (the 9V45 256-bit run
at 22:50 UTC, the others by 09:43). #2241 must merge, or these be read again on master, before
784d fits row 783 against them.
