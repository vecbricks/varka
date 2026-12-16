# VARKA-760: emit the shape dispatch from the compiler

*Planned and begun on 13 December 2026 on `varka-760`, from `origin/master` `b6142f05db6`.*

## 1. Where this came from

Row 760 of `PLAN.md`, filed by #2107 from row 759's measured answer (#2103, run 48751654951 on
an AMD EPYC 9V45, committed as
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-2-results.txt`):
a hand-written preview that took the slim ordinary body when every lane of a vector was ordinary
read `sinh` at 2.9 ns/row against vfdlibm's 2.7 and the blended port's 4.9, so the path
selection, not the polynomial, is `sinh`'s cost; `cosh` read 3.5 and `tanh` 2.9
(`VARKA-355.md` 9). The preview's fallback was arm 4's whole kernel a vector at a time, which
read 1.49x to 1.55x the blended port on the every-row-special class. Row 760 (added 12 December
after the post "Eight lanes at once") changes the fallback to vfdlibm's shape, the slim body in
every lane and only the lanes the test flags recomputed per lane by the library's call, and asks
for the emitted size of both bodies before the design is fixed.

## 2. The admission check, done

**Size.** `dev/varka_emit.sh "<fn>(x)" --columns x:double --options <flag>=true` at the
laptop's preferred width, bytes of the dense loop method (`loopDense0`) against the 8000-byte
`HUGE_METHOD_LIMIT` of `VarkaEmitBudget`; the masked loop and the two epilogues are within 3% of
their loops:

| form | `loopDense0` | `loopMasked0` | DoubleVector calls | LongVector calls |
|---|---|---|---|---|
| `sinh`, blended port (`mathPortSinh`) | 2568 | 4642 | 160 | 88 |
| `sinh`, slim body and a per-lane finish (this task) | 1788 | 2701 | 107 | 54 |
| `cosh`, blended port (`mathPortCosh`) | 2916 | 5507 | 182 | 94 |

The two forms the row feared would not fit one drive loop are not two bodies here. The fallback
is not a second blended body but the library's call over the flagged lanes, which the emitter
already writes for `pow`'s port (`MathFinish`, an unrolled test of one bit per lane and one
`Math.sinh` call), so the dispatch costs the slim body plus one compare, one mask-to-long and
one branch, and is **smaller** than the blended port it replaces (1788 against 2568 dense bytes,
2701 against 4642 masked). One drive loop holds it with three quarters of the budget to spare: the
design is **one drive loop, no loop methods of their own and no per-chunk choice**. The check
would have rejected the one-loop design had the dense method read over 8000 bytes, or had the
finish's unrolled calls pushed it there; neither is near.

`tanh`'s port is built only where `answersSparksCall(TANH)` holds, aarch64, so its blended size
is not read on this x86 host; `cosh`'s is read above and 760b's.

**The range test.** Row 760 names a min/max reduction over the vector's lanes. The finish
reads the same decision from one lanewise compare of `|x|`'s bits against `fromHi(0x40360000)`,
its mask moved to a long (a `kmov` on AVX-512) and tested against zero, so no reduction runs
(the preview paid two `reduceLanes`). The flagged lanes are those with `|x| >= 22`, infinite or NaN: the only lanes where the
ordinary body of e_sinh.c lines 62-66 is not the answer. The tiny blend (`|x| < 2^-28` returns
`x`, line 62) stays in the slim body as one compare and one blend, so a column full of zeros is
not a column full of calls; the preview left it out and sent such a vector to the fallback.

## 3. The design

### 3.1 The mechanism

- `VarkaVectorIR.MathFinish` accepts a one-operand `fn` (a `laneCall` function): the operand is
  both `left` and `right` (`MathFinish.unary`), the lane call is `fn(left[k])`, and the node's
  four children and every reader of them (the analysis, the walk, the range analysis, the word
  census, the canonical text, the reference evaluator) are as the binary node's. No new node
  type, so no suite that walks the node types gains a case. `holdsFinish`, which gives `pow`'s
  tree its 128-level cap, reads binary finishes only.
- `VarkaMathPort.sinhDispatched(x)`: `sinhBelow22`, the lines of `sinh` that answer
  `|x| < 22` (extracted, built in the same order, so `sinh`'s tree and shape hash do not move),
  finished by `Math.sinh` where `|x| >= 22` or `x` is not finite.
- The emit option `mathPortDispatch` (`MACHINE`, default false, tag `portDispatch`): where on,
  `VarkaMathCompiler.mathValue` builds `sinh` as `sinhDispatched` whether or not `mathPortSinh`
  is on (the option stands for the port flag, so a matrix configuration of it builds the form),
  gated as every port is (`portAllowed`: JDK 25, no boxing, `cse`, the budgets), and kept on the
  blended port where the width bakes no double lane count, which the finish's calls are unrolled
  over. A row in `option-classes.tsv`, and `C2_OPTIONS`, since the finish's calls add `lane` and
  `withLane` at constant indices to a kernel (`mathPortPow` is there for the same reason).

### 3.2 What is deliberately unchanged

- `cosh` and `tanh` (part 760b): `cosh` needs `exp` on its non-small ordinary lanes, so its slim
  body is not `sinh`'s minus a path, and `tanh` has no x86 port to dispatch; each is measured
  and scored against its blended body before a flag is added.
- The blended ports and the default of every port flag; `mathPortDispatch` flips only on an
  EPYC 9V45 run (6.1).
- An every-row-special vector still computes the slim body in every lane before it calls: the
  finish takes the ordinary body as the vector it rebuilds, so a vector with every lane flagged
  pays the body and eight calls, against the per-lane arm's eight calls. Skipping the body when
  every lane is flagged needs the emitter to compute a subtree on one side of a branch, which
  the walk's `computed` set does not model; it is left for the measurement to ask for (7, item
  2), and row 760's third Done-when clause is scored by it.

### 3.3 Registered op counts

`loopDense0` of `sinh(x)`: 1788 bytes, 107 `DoubleVector` and 54 `LongVector` invocations,
against the blended port's 2568, 160 and 88 (section 2's table). Asserted by section 5's size
test as a bound under the method budget; the counts are not pinned, as the port's other suites
leave them.

## 4. Files

| file | what |
|---|---|
| `VarkaVectorIR.java` | `MathFinish` takes a one-operand fn; `unary`; `holdsFinish` reads binary finishes |
| `VarkaVectorWalk.java` | the finish's lane call for one operand |
| `VarkaMathPort.java` | `sinhBelow22`, `sinhDispatched` |
| `VarkaEmitOptions.java`, `VarkaEmitOption.java` | `mathPortDispatch` |
| `VarkaMathCompiler.java` | the gate: `dispatches`, `portOf` |
| `VarkaReference.java`, `VarkaSmtNodes.java` | the reference answers a one-operand finish |
| `VarkaMathDispatchSuite.java` | new: bit identity, shape, size, allocation |
| `VarkaMathCompilerSuite.java`, `VarkaEmitOptionSuite.scala`, `VarkaMatrixRuns.java`, `VarkaMatrixSuite.scala`, `option-classes.tsv` | the option's registry rows and the compiler's gate test |

## 5. Tests, and what each is for

- `VarkaMathDispatchSuite`, "the dispatched sinh kernel answers StrictMath's bits, and the
  blended port's, on every input class": five classes (ordinary, one row in 64 special, every
  row special, tiny and subnormal, uniform bits) of 262144 rows each, the kernel against
  `StrictMath.sinh` and against the blended port's kernel, raw bits, NaN payloads included. It
  would catch a flagged lane the call misses or a lane the body answers wrongly.
- "... exact at the thresholds and under null rows": three words either side of 22, `2^-28`, 1,
  zero, the normal and subnormal limits, the overflow threshold and the infinities, in both
  signs and in every lane position; and a null row beside special and ordinary ones, which must
  stay null with no call on its poison.
- "the dispatched sinh is a finish of the ordinary body ...": the tree's root and that no call
  is below it; "every method stays under the method byte budget".
- "a warmed dispatched sinh kernel allocates nothing a batch", on the ordinary, one-in-64 and
  every-row-special classes: the row 759 failure (a helper that boxes) must not return.
- `VarkaMathCompilerSuite`: the option builds the finish with and without `mathPortSinh`, keeps
  the call where it is off, and leaves `cosh` alone; `portBase` turns the option off, as it
  does every port flag a matrix configuration could turn on.
- The option suites (`VarkaEmitOptionSuite`, `VarkaEmitOptionClassSuite`, `VarkaMatrixSuite`,
  `VarkaShapeCacheSuite`): the table equals the record, the tag renders empty at the defaults.
- Both vector widths: the matrix runs the suite under `lanesOverride` and `isa` configurations;
  the allocation test asserts only at the host's own lane count, as the port's windows do. No
  pinned fixture moves: the default keeps every kernel as it was.

## 6. The measurement

`VarkaHyperbolicPortBenchmark`'s arm 5 is replaced, in part 760b, by the
compiler's own kernel under `mathPortDispatch=true` (the preview's hand-written body is kept as
arm 6 so the measured gap between the preview and the emitted code is on the page), on an
AMD EPYC 9V45 at `-XX:MaxVectorSize=64`, class `VarkaHyperbolicPortBenchmark`, the section and
dispatch of row 759's run, runner `expected-cpu="AMD EPYC 9V45"`. Control: arm 2 (vfdlibm 2.7),
arm 4 (the blended port, 4.9), arm 3 (the per-lane call).

### 6.1 Predictions, registered before the run

1. `sinh`, ordinary: 2.9 to 3.2 ns/row, so over row 760's 3.0 limit by a hair or under it: the
   emitted body is the preview's plus the tiny blend and one mask test, and the preview read
   2.9. The rule: the default flips only at 3.0 or under.
2. `sinh`, every row special: 1.3x to 1.6x the per-lane arm (body plus eight calls against
   eight calls), over row 760's clause; so a second part skips the body when every lane is
   flagged, or the clause is scored missed.
3. `sinh`, one row in 64: 1.0x to 1.15x the ordinary class, about 12% of vectors taking a call.
4. Allocation 0 B a pass on all three classes.

## 7. Risks

1. C2 may keep the finish's accumulator vector boxed across the rare branch; the allocation test
   measures it.
2. The every-row-special class (3.2).
3. The calls of the finish read `Math.sinh`, which is `StrictMath.sinh` on JDK 25 and not on 26
   (its own x86 routine): `answersSparksCall` gates the form to 25, as it does the port.

## 8. Sequencing

- **760a** (`varka-760`): the plan, the one-operand finish, `sinhDispatched`, the option off by
  default, the suite; no benchmark change, no timing.
- **760b**: the benchmark arm over the emitted kernel and the EPYC dispatch; `cosh` and `tanh`
  measured and scored; the every-row-special skip if 6.1 item 2 asks for it; the default.

## 9. Outcome

*Filled when the measurement lands.*

**16 December 2026, part 760b, built on `varka-760b-770` (no timing committed).** The class
gains arm 6, `sinhDispatched` emitted under `mathPortDispatch=true`, held bit for bit to
`StrictMath` on every class and left out with a note where the compiler would not build it (no
AVX512DQ, so the 7763 and any AVX2 host; a JDK other than 25). Arm 5, the preview, keeps its
label and place instead of being replaced as 6 says: renaming it would move a committed case
name. `-Dvarka.bench.functions=sinh,cosh,tanh` limits a run to those functions, drawn as the
whole run draws them; with the workflow's `sections` input the three sections splice into the
committed 9V45 file, past `exp`'s unsettled section (m10 item 145). `cosh` and `tanh` have no
emitted form, so their scoring (arm 5 against arm 4, per section 6.1) comes from the same run.
Left: the 9V45 runs at 512 and 256 bits (the dispatch commands in the pull request), the scoring, and the
default.
