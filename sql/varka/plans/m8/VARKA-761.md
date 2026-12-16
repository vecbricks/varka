# VARKA-761: cosh's small range from the unreduced lines of s_expm1.c

*Planned and begun on 16 December 2026 on `varka-761`, from `origin/master` `86460904fa2`.*

## 1. Where this came from

Row 761 of `PLAN.md`, filed 11 December 2026 from the shape-dispatch preview (#2103, run
48751654951 on an AMD EPYC 9V45): removing the path selection recovers 1.4x of `cosh`'s gap,
but 3.5 ns/row against vfdlibm's 1.6 is the polynomial's cost. The row's addition of 12
December reads `VarkaMathPort.cosh` beside vfdlibm's `Cosh`: both run one `exp` in every lane,
and the difference is the `expm1`. The port evaluates `expm1(|x|)` with its reduction and
reconstruction in every lane; vfdlibm's `Cosh` computes the small range with `s_expm1.c`'s
unreduced lines 177-189, the `k == 0` path, which is the whole `expm1` below `0.5*ln2` (the only
range where `cosh` reads `t`), so the change is bit for bit. The row names that move first.
The owner (16 December 2026) wants every part that improves performance or the numbers in the
blog posts finished in milestone 8.

Merged since the row was filed: 760a (#2166, `sinh`'s shape dispatch) and 775 (#2162, `cosh`
builds `t` on `expm1Core(ax)`, shared with `sinh` under CSE). This part replaces 775's `t` for
`cosh`; `sinh` and `tanh` are untouched.

Baselines, committed, both before 775 and this part. 512 bits, `cosh`, ordinary `x` in
`[-10, 10)`: `VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-2-results.txt` reads vfdlibm
1.6 ns/row, the port inline 5.0. 256 bits:
`VarkaHyperbolicPortBenchmark-jdk25-runner-epyc7763-atan2-2-results.txt` reads vfdlibm 7.1, the
port inline 38.3. The decision comes from new EPYC runs (section 6).

## 2. The admission check, done

**Bit identity of the transformation.** For `|x| < 0.5*ln2` (`hx <= 0x3fd62e42`) the reduction
of `expm1Core` blends `k = 0` before its cast, so `t = +0`, `hi = x`, `lo = +0`, `c = (hi-r)-lo
= +0`, and `expm1Core`'s `x - ((x*(e-c) - c) - hxs)` is `x - (x*e - hxs)` with `e - (+0) = e`
and `x*e - (+0) = x*e` exactly (a `-0` stays `-0`: `-0 - (+0) = -0`). That is s_expm1.c's
line 189. The lanes at or above `0.5*ln2` compute a value `cosh` never reads (775's comment at
`t`). The tiny return (`|x| < 2^-54`) stays blended over it.

**Size** (`dev/varka_emit.sh "cosh(x)" --columns x:double --options mathPortCosh=true`, the
laptop's 256-bit width), bytes and node counts, `origin/master` against this part:

| method | bytes before | bytes after | LongVector | DoubleVector | convert |
|---|---|---|---|---|---|
| `loopDense0` | 2622 | 1782 | 86 to 44 | 166 to 120 | 16 to 9 |
| `loopMasked0` | 4759 | 2844 | 86 to 44 | 166 to 120 | 16 to 9 |

Both are far under the 8000-byte method budget. The check would have rejected the part had the
unreduced polynomial cost more nodes than the reduction it replaces; it costs 46 fewer double
and 42 fewer long operations.

**Allocation and `isa=avx2`.** `VarkaMathDispatchSuite`'s new test builds the `cosh` port's kernel
and runs it warmed, a session's level on the host (level 2, where `D2L` has its integer form,
on a host without AVX512DQ, as the laptop under `-XX:UseAVX=2`): 0 bytes a row on the ordinary
and the one-in-64 classes at the defaults and under `isa=avx2`. Left at the test's own unknown
level, the same kernel boxes 56 bytes a row (one `D2L`, the exp's); before this part it held two.
The emitted size at `-XX:UseAVX=2 -XX:MaxVectorSize=32` is 1781 bytes in `loopDense0` and 2843
in `loopMasked0`, the defaults' within one byte; no `D2L` is in the hot path at level 2.

## 3. The design

### 3.1 The mechanism

`VarkaMathPort.expm1Unreduced(x)`, next to `expm1Core`: s_expm1.c lines 184-189 for `k == 0`,
`hfx = 0.5*x; hxs = x*hfx; r1 = one + hxs*(Q1 + ...); t = 3 - r1*hfx; e = hxs*((r1-t)/(6 -
x*t)); return x - (x*e - hxs)`, with the library's operand order. `cosh` builds `t` as
`blend(|x| < 2^-54, expm1Tiny(ax), expm1Unreduced(ax))`. No option: the form is bit for bit the
same, so no live reference variant is kept (the matrix's `isa` and width runs and the fixed
vectors prove it).

### 3.2 What is deliberately unchanged

`sinh`, `tanh`, `expm1` and `exp` (rows 760, 357); 775's finding that `cosh` and `sinh` share
one `expm1Core` under CSE is given up for the composite `sinh(x) + cosh(x)`: `cosh` now holds
its own unreduced polynomial (about 25 operations) beside `sinh`'s core. The row's other moves
stay out: a shorter polynomial or an Estrin reordering changes bits, and the math family is
exact by default (`PLAN.md` 1).

### 3.3 Registered op counts

`cosh(x)` alone, `loopDense0`: LongVector 44, DoubleVector 120, convert 9 (before: 86, 166, 16).

## 4. Files

| file | what |
|---|---|
| `VarkaMathPort.java` | `expm1Unreduced`; `cosh` builds `t` on it |
| `VarkaMathPortSuite.java`, `VarkaMathDispatchSuite.java` | the sharing test says what is shared and what is not; the allocation test |
| `plans/m8/PLAN.md`, this file | row 761 and the dated line |

## 5. Tests, and what each is for

- The port suites' sampled sets and edges (`VarkaMathPortSuite`, `VarkaMathDispatchSuite`,
  `VarkaMathExactSuite` where it covers `cosh`): bit identity with `StrictMath.cosh`, including
  the words either side of `0.5*ln2` and `2^-54`, at the defaults and under `isa=avx2`.
- `VarkaMathPortSuite`, the planted faults of `cosh` (`SPLIT_MOVED`, `DROP_CORRECTION`,
  `CONSTANT_OFF_BY_ONE_ULP`): each still fails the kernel.
- The sharing test of row 775, replaced: `cosh`'s tree holds no `expm1Core` node and `sinh`'s
  still does. Row 775's purpose (a smaller `cosh`) is met more strongly; the sharing it asserted
  is what this part gives up.
- `VarkaMathDispatchSuite`, "a warmed cosh port kernel allocates nothing a batch": the gate of
  section 2; it would catch a cast the level's form does not cover.
- `VarkaEmittedBytesSuite`: no registered shape holds `cosh`; it ran green.

## 6. The measurement

`VarkaHyperbolicPortBenchmark`, section `cosh(x): vanilla Spark, vfdlibm 0.3.2, and Varka's call
and port`, on the EPYC 7763 (256 bits, and 128), and the 9V45 (512 and 256 bits), the vfdlibm
inline flag as committed runs use. Control: arm 2 (vfdlibm), arm 3 (the per-lane call).
Commands: in the pull request's description.

### 6.1 Predictions, registered before the run

1. 9V45 at 512 bits, ordinary `x`: the port arm falls from 5.0 (before 775 and this part) to
   2.9 to 3.6 ns/row. Basis: 775 took about 14% (5.0 to about 4.3); this part takes 35% of the
   kernel's vector operations (252 to 164, section 2) and 32% of the dense loop's bytes; the two
   divisions and the `exp`'s polynomial do not shrink with the operation count, so the time
   falls by 20 to 30% of 4.3, not 35%. It does not reach the done-when of 1.5x vfdlibm (2.4
   ns); the ratio is expected near 2. The remainder is the `exp` run in every lane.
2. 7763 at 256 bits: the committed 38.3 ns (vs vfdlibm 7.1) is read at the benchmark's level;
   whether it carries boxing is read from the run's allocation line; the port arm falls with
   the operation count, by 25 to 35%.
3. Allocation: zero a batch where it was zero; the 7763's committed 1.8 MB a pass reads again
   in the new run and is explained there.

## 7. Risks

1. A tree a CSE pass shared before is now two trees in a composite `sinh(x) + cosh(x)`: bytes up
   by the polynomial's size there (section 3.2), not measured here; 770's probe read 5,555 bytes
   for that pair with the core shared, against the 8,000-byte budget.
2. The `exp`'s `D2L` remains: at level 2 it is the integer form (section 2), at the unknown level
   a test compiles at it boxes, as it did.

## 8. Sequencing

One part: the plan, `expm1Unreduced`, the tests, the row's dated
line, the dispatch commands.

## 9. Outcome

*Filled when the EPYC runs land.*
