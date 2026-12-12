# VARKA-770: composite and narrow classes of the hyperbolic benchmark

## 1. Where this came from

Row 770 of `m8/PLAN.md`, filed on 12 December 2026 from the post "Eight lanes at once" (row 754,
`POST_AVX512.md`): for one function the port's ceiling is vfdlibm's entry, since both run
fdlibm's arithmetic, and the fused kernel's own advantage, one pass over `x` that shares `|x|`,
the range words and the `exp` across functions, is not measured by any committed run. The row
has two halves. **770a** (this plan, built here) adds two input classes to
`VarkaHyperbolicPortBenchmark`: the composite `sinh(x) + cosh(x) + tanh(x)` in arms 1 to 4, and a
narrow class `|x| < 1`, so that a shape dispatch's win (row 760) is not an artifact of a range
whose vectors mostly sit in one path. **770b**, the haversine query class in a benchmark of its
own, waits on row 750's `atan2` port (#2105, not merged) and is a later part.

## 2. The admission check, done

What has to be true: each new arm answers the bits of its reference before it is timed, on every
class, at the host's own width, and the composite's arms are the form the row names.

1. The harness already holds each arm to a reference (`checkBits`): the stock projection to the
   per-lane call kernel, and `StrictMath`, vfdlibm and the port kernel to each other. The
   composite's references are the three `StrictMath` calls added in Spark's order, which is what
   `Add(Add(Sinh, Cosh), Tanh)` and the kernel's `IntArith(ADD)` pair compute, so the check is
   not weakened: no tolerance, raw bits, NaN payloads included.
2. A dry run (`-Dvarka.bench.dryRun=true`, `-XX:MaxVectorSize=64` on the laptop, which has a
   256-bit datapath and so runs at 256 bits; the result is in checks 3 and 4 and section 9) builds all thirteen
   kernel pairs and runs that check over every class of every function, the composite and the
   four hyperbolic classes included. Had the check rejected the composite (a differing bit on
   some class), the row's premise, that the fused kernel answers what three calls answer, would
   be false and the class would not be timed.

3. **The first dry run rejected the premise as written.** The three ports in one kernel are a
   9,016-byte `loopMasked0` and a 9,049-byte `epilogueMasked0` at the emitter's defaults, over
   `HugeMethodLimit`'s 8,000 bytes, so `VarkaLoopEmitter.emit` declines with "output [0] cannot
   be regrouped smaller": at the shipping options no fused composite of the three ports exists,
   and HotSpot would never compile one. A byte budget of 0 is capped at 64 ops and fails
   earlier ("more than MAX_FUSED_NODES=64 distinct ops"). Max's decision of 13 December 2026:
   the composite keeps arms 1 to 3, and arm 4 is built only if a future default lets the
   emitter accept it; the tables print the emitter's own reason meanwhile (3.1).
4. **The sizes** (laptop, 8 lanes, `loopMasked0` bytes, `cse` on, which is the default; with
   `cse` off none of these fits the class file, `loopDense0` 1.5 to 5.1 million bytes): sinh
   4,642, cosh 5,507, tanh 2,826 alone, 12,975 summed; sinh + cosh 6,267, which fits; sinh +
   cosh + tanh 9,016, so CSE already saves 3,959 bytes and 267 of 702 nodes. sinh and cosh share
   225 nodes, among them the 131-node `expm1Core(ax)` result and, most likely, the 107-node
   `exp(blend(belowFilter, ax, 0.5*ax))` result; tanh shares only literals, `|x|` and two
   compares, since its core runs over `blend(2|x|, -2|x|)`. A cosh that builds `expm1Core(ax)`
   plus expm1's tiny form only (the wrapper's early returns never hold below 22, where `t` is
   read) measured 5,507 to 4,758 alone and 9,016 to 8,267 in the composite (`epilogueMasked0`
   9,049 to 8,302), in a probe whose bit-exactness was not checked.

## 3. The design

### 3.1 The mechanism

- `Fn` gains `COMPOSITE`, last, so the other functions' ordinals, which seed their inputs, do not
  move. `Fn.hyperbolic()` is true for the three functions and the composite.
- Arm 1: `Add(Add(Sinh(x), Cosh(x)), Tanh(x))` through `UnsafeProjection`.
- Arm 2: `libraryComposite`, three `VFdlibm` entries a vector summed with `DoubleVector.add`, in
  one loop with a direct call each, as every other library loop.
- Arm 3: one kernel of `MathUnary(SINH|COSH|TANH, x)` summed by two `IntArith(ADD, WRAP)`.
- Arm 4: one kernel of `VarkaMathPort`'s `sinh`, `cosh` and `tanh` over one table, summed the
  same way, emitted at the defaults. The emitter declines it (check 3), so the composite's
  tables carry a note with the emitter's reason, computed at run time, in place of the arm; if
  a default ever builds the kernel it is timed as arm 4 with no edit to the class.
  `portDecline` for the composite is the first non-empty line of its three parts, so on x86 its
  tables carry the same "not a form the compiler selects" note as `tanh`'s.
- No arm 5 for the composite (the row asks for arms 1 to 4).
- The narrow class, `x` in `(-1, 1)`, seed `0x770`, is appended after the three classes for the
  three functions and the composite by `inputs(Fn)`. `inputs()`, which
  `VarkaStackSweepBenchmark` reads, is unchanged, and the three existing classes keep their
  rows and names. The sinh, cosh and tanh tables gain one class, and arm 5 runs on it.
- A section note says the composite's arm 2 is three calls and arm 4 one kernel, so the table
  answers the row's question (fused kernel against three library calls) as arm 4 against arm 2.

### 3.2 What is deliberately unchanged

The twelve functions' classes and rows, `inputs()`, arm 5, the compiler and every main-source
file. The haversine class is 770b.

### 3.3 Registered op counts

Not applicable: no emitter or IR change.

### 3.4 What the composite's fused arm waits on

The fused-versus-three-calls question stays open until the composite fits the 8,000-byte
budget, which needs (a) the exact cosh cut, row 775 (composite 9,016 to 8,267 bytes, still
over), and (b) a way to emit one output over the budget across methods, row 776, which no
earlier row planned. The row 770 remainder is 770b, the haversine class after #2105, and the
composite's fused arm after rows 775 and 776.

## 4. Files

| file | what |
|---|---|
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaHyperbolicPortBenchmark.java` | `COMPOSITE`, the narrow class, the composite's four arms and notes |
| `sql/varka/plans/m8/PLAN.md` | row 770's state line: 770a built on `varka-770` |
| `sql/varka/plans/m8/VARKA-770.md` | this plan |

## 5. Tests, and what each is for

The benchmark is its own check: a run fails unless every arm's bits equal its reference on every
class (`checkBits`), over the composite and the narrow class too. The dry run is the test that
runs here; the timed run is the lead's, on a 512-bit host. No new suite: a plant that makes arm 4
differ from the sum would fail the run's own check, which is the failure a suite would catch.

## 6. The measurement

The class `VarkaHyperbolicPortBenchmark`, sections `sinh+cosh+tanh`, `sinh`, `cosh` and `tanh`
(the three gain the narrow class), dispatched through `benchmark.yml` on a native 512-bit
EPYC (and at `-XX:MaxVectorSize=16` for the 128-bit file), with
`-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*` only; the composite's arm 4 is
not built, so no run needs `-XX:-DontCompileHugeMethods`. The control for the composite is
arm 2, three library calls, and arm 3, three per-lane calls. Results are committed only from
that run (`measurements.md`), not from this part.

### 6.1 Predictions, registered before the run

1. On the composite at 512 bits the per-lane call kernel (arm 3) is slower than three vfdlibm
   calls (arm 2) on every class, because it makes three `Math` calls a lane and arm 2 none.
2. No prediction on a fused arm 4: it is not built (3.4).
3. The narrow class leaves arm 5's win over arm 4 unchanged or larger than on `[-10, 10)`,
   because every vector takes the slim body.

## 7. Risks

1. NaN payloads of a sum: a sum of two NaNs returns the first operand's payload on x86, and a
   JIT may commute operands. The dry run's dense class would show it; every term's NaN has the
   same payload as `x`, so the sum is the same under either order.
2. The composite's per-lane arm on x86 calls Intel's `Math.tanh`; the Spark-to-call group agrees,
   and the port-to-StrictMath group holds, but the Spark and `StrictMath` columns differ on
   rows, as `tanh`'s do; the group note says so.
3. A larger kernel may fail the settle's C2 witness: the run's `settle` decides, and prints a
   decline line.

## 8. Sequencing

One part, 770a, branch `varka-770`: this plan, then the benchmark change. 770b (haversine)
follows #2105.

## 9. Outcome

Part 770a, built on `varka-770`. No timing is committed: the composite and narrow classes are
timed by the lead's dispatch on a 512-bit host (section 6), and 6.1's predictions are scored
then.

- **The dry run** (laptop, `-XX:MaxVectorSize=64`, 8 lanes) ran all thirteen functions' bit
  checks over every class, 52 class lines: the composite's arms 1 to 3 and the narrow class give
  the same bits in each group, and arm 5 took the slim body on 2,048 of 2,048 vectors of the
  narrow class. The Spark-to-`StrictMath` count of the composite is nonzero on x86 (3,742 of
  16,384 rows on the narrow class), as `tanh`'s is, since `Math.tanh` is Intel's stub there.
- **The composite has no arm 4** at the defaults (checks 3 and 4); 3.4 says what it waits on,
  rows 775 and 776. An earlier form of this part built it under a byte budget of 60,000 and
  `-XX:-DontCompileHugeMethods`; a smoke run showed that kernel allocating about 101 MB a pass
  (boxed vectors), and Max dropped the arm.
- The review's findings: the Javadoc recipes lacked the flag (moot now); the accelerator
  summary's heading match could read the composite's table as a single function's
  (`_varka_cell` now matches `<fn>(x): vanilla Spark`, and the composite's title is "... as one
  expression"); `compositeDecline` could be empty (the note now prints only on a decline).
