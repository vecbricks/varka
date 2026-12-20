# VARKA-357: the six hyperbolic functions, bit for bit

*Planned on 28 November 2026 for builders that have only this file and the repository's
`AGENTS.md` files. It stands alone. Its code facts were checked on master `6dafb8bd2f6`. The row
is **Started**: its baseline is merged, no function fuses. Every section of this file is new:
until today rows 356, 357 and 358 shared `VARKA-356.md`, which keeps the three rows' design.
No JVM was started for this plan; section 9 lists what only a JVM settles, with its command.*

*Revised the same day after review 1: 4.3's paragraph on depth, 5.1 command 2, 5.2 (steps 4 and
5, the paragraph after the steps, commands 3 and 4, the done-when) and sections 6, 9, 10 and 11
changed. No step of 5.2 ends in "stop and report" any more.*

*Section 12 added later the same day, by the owner's word of 28 November 2026: part 357b, the
`sinh`, `cosh` and `tanh` ports, back in milestone 8; section 1's tables say so.*

## 1. What this row is, and what is left of it

Row 357 of `m8/PLAN.md` is `sinh`, `cosh`, `tanh`, `asinh`, `acosh` and `atanh` over `DOUBLE`,
exact by default: a kernel answers the bits vanilla Spark answers. None of the six reads the
ANSI setting, so one answer serves both.

**Merged.** The baseline: `VarkaMathBaselineBenchmark` holds the six functions' sections (#1576)
and their row-path results from the EPYC 7763 runners at both widths are committed (section 3,
line 5). The row's note in `PLAN.md` still says the baseline is "open as a pull request"; that
is stale.

**Left for the close.** Item 5 of `m8/PLAN.md` 1.1, "the math family is bit-exact to Spark by
default", is read by the close path (12.5, decision 3 of 27 November 2026) as met by the
per-lane calls and the ports that exist, and "the per-lane calls the item asks for and master
lacks stay owed here: ... the six hyperbolic functions (357)". The row's own done-when asks
that each fuses bit for bit, "the compositions reproduced branch by branch, `tanh`'s saturation
bit for bit". So the row owes two parts, and, by the owner's word of 28 November 2026, a third,
357b (section 12):

| part | what | counted lines |
| :--- | :--- | ---: |
| 357a1 | `sinh`, `cosh` and `tanh` as per-lane calls. *Merged as #1847 (`d6fbabec0a4`).* | about 220 |
| 357a2 | `asinh`, `acosh` and `atanh` as Spark's own expressions over nodes that exist. *Merged as #1912 (`9f681dd32dd`).* | about 480 |
| 357b | `sinh`, `cosh` and `tanh` as fdlibm ports in IR, one emit flag each, with two paired `vfdlibm` parts (section 12.4). *In parts: 357b1 #1878, 357b2 #1890, 357b3 #1889, 357b5 #1914 and 357b6 #2053 merged; 357b0 and 357b4 merged on vfdlibm (#197 and #195); 357b7 built on `varka-357b7-work`, PR #2063 open.* | about 1,600 in six Varka parts |

The runner measurement of the six sections is part 358r of `VARKA-358.md`, one run for the
whole family after its last fusing part merges; section 7 here registers this row's predictions.

**Not owed for the close, and not built from this plan** (defaults; section 10 asks the owner):

| piece | where it goes | why |
| :--- | :--- | :--- |
| "one call a lane" for `asinh` and `acosh` (`VARKA-356.md` 2.4) | not a gate | it needs a per-lane call that skips lanes, which no part builds; the bits do not depend on it |
| the opt-in `LIBRARY` entries | milestone 10 | they wait on row 367 |
| IR fuzz productions, vectors files | not a gate | `VARKA-358.md` section 10, questions 3 and 4 |

*Until 28 November 2026 this table's first line was "the `sinh` and `cosh` `PORT` arms (357b) |
`m10/SCOPE.md` item 140 | the owner's decision 3 of 27 November 2026". The owner brought them
back into milestone 8 on 28 November 2026, with a `tanh` port: "Yes, I want this in m8. That's
why I spend time and effort to build vfdlibm as a ref vec implementation." They are part 357b of
the owed table above, planned in section 12, and leave item 140.*

**What must be merged before it starts.** Nothing. Both parts use nodes that are on master:
`MathUnary` with `LOG` and `LOG1P` (#1643), the lanewise `SQRT`, the IEEE arithmetic and
compares, `IntNeg` and `IfElse`. 357a2 starts after 357a1 merges, since both edit the same lists.

## 2. What a builder must know

**Terms.** A *kernel* is the class Varka emits for one shape of expressions; it computes on
vector *lanes* and Spark's row engine answers whatever it declines. A *per-lane call* reads each
lane out of the vector, passes it to a scalar Java method and writes the result back. A kernel
has no branch: a branch of Spark's code becomes a *blend*, `IfElse(cond, then, otherwise)`,
with every branch computed in every lane. The *word* of a node is its validity, one bit a row.

**What Spark computes** (`mathExpressions.scala`, `ExpressionImplUtils.java`):

| function | Spark's generated code |
| :--- | :--- |
| `sinh`, `cosh`, `tanh` | `java.lang.Math.sinh(c)`, `cosh(c)`, `tanh(c)` |
| `asinh` | `ExpressionImplUtils.asinh(c)`: five branches over `StrictMath.log`, `StrictMath.log1p` and `Math.sqrt`, then `Math.copySign(w, c)` |
| `acosh` | `ExpressionImplUtils.acosh(c)`: five branches over the same three |
| `atanh` | `0.5 * (java.lang.StrictMath.log1p(c) - java.lang.StrictMath.log1p(- c))` |

Each is null only where its operand is null. `atanh` calls the bare `log1p`, with no domain
null: `atanh(1)` is `+inf`, `atanh(2)` is a NaN.

**The names the parts read** (all on master):

| name | where | meaning |
| :--- | :--- | :--- |
| `MathFn`, `MathUnary(MathFn fn, VarkaVectorIR child)` | `VarkaVectorIR` | the call node; a member names `owner()` and `method()` |
| `MathFn.LOG`, `LOG1P`, `SQRT` | `VarkaVectorIR` | `StrictMath.log`, `StrictMath.log1p` per lane, and the lanewise IEEE square root |
| `IntArith(IntOp op, Overflow.WRAP, a, b)` | `VarkaVectorIR` | IEEE `+ - * /` at the double lane |
| `IntNeg(Overflow.WRAP, x)`, `IntNeg(Overflow.WRAP, x, true)` | `VarkaVectorIR` | the sign flip, and `abs`: both are bit operations, so a NaN keeps its payload |
| `Compare(CompareOp.IEEE_LT / IEEE_LE / IEEE_EQ, a, b)` | `VarkaVectorIR` | Java's `<`, `<=`, `==` on doubles: false where either side is a NaN |
| `IfElse(Cond cond, then, otherwise)` | `VarkaVectorIR` | the blend; where `cond` is unknown (a null operand) the lane takes `otherwise` and that arm's validity |
| `VarkaNodeCompiler.doubleSlot(double, DeclineSink)` | catalyst main | a `DOUBLE` literal slot of the kernel's table |
| `FloatingFault`, `DeclineSink.floatingFault()` | `VarkaEmitOptions`, `DeclineSink` | the planted faults of the floating family, read by the compiler |
| `VarkaMathDomain` | catalyst main | the precedent: a tree builder shared by the compiler and `VarkaMathExactSuite` |

**The names the parts add:**

| name | part | meaning |
| :--- | :--- | :--- |
| `MathFn.SINH`, `COSH`, `TANH` | 357a1 | `java/lang/Math`'s `sinh`, `cosh`, `tanh` |
| `VarkaMathHyperbolic.asinh`, `acosh`, `atanh` | 357a2 | the three trees of section 4.3 |
| `FloatingFault.MATH_EDGE_2P28` | 357a2 | the plant: the `2^28` test of `asinh` and `acosh` one double low |

## 3. The admission check

Run from the repository root; stop if a line prints something else.

1. The six decline today, naming this row.

        grep -c 'new Owner("[a-z]*", 357)' sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaMathCompiler.java

   prints `6`.
2. Spark's branches are as section 4.3 restates them.

        grep -n 'ax < 1.0 / (1 << 28)\|ax > (1 << 28)\|x >= (1 << 28)\|Math.copySign(w, x)' sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/ExpressionImplUtils.java

   prints four lines.
3. The nodes exist: `grep -c 'LOG1P("java/lang/StrictMath", "log1p")'` on `VarkaVectorIR.java`
   prints `1`, and `grep -c 'public IntNeg(Overflow mode, VarkaVectorIR child, boolean abs)'`
   on the same file prints `1`.
4. No class of this plan exists: `git ls-files | grep -c VarkaMathHyperbolic` prints `0`, and
   `git branch --list 'varka-357a1*' 'varka-357a2*'` prints nothing.
5. The baseline is committed: `grep -c 'DOUBLE asinh(x), no nulls over'` on
   `sql/core/benchmarks/VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-results.txt` prints
   `1`, and the same on the `-128bit-results.txt` file prints `1`.
6. The built copy exists and is not merged: commit `ad79d576ef9` of branch
   `varka-357-math-family-b` in `/home/max/proj/vecbricks-varka` (20 November 2026, ten files,
   320 added lines). It stands on a stack that master no longer has (`VarkaMathFault`, an older
   `MathBinary`), so no part starts from it: read it with `git show`, do not cherry-pick it.

## 4. The design

### 4.1 The three calls (357a1)

| member | owner (internal name) | method | on JDK 25 |
| :--- | :--- | :--- | :--- |
| `SINH` | `java/lang/Math` | `sinh` | delegates to `StrictMath.sinh`, fdlibm |
| `COSH` | `java/lang/Math` | `cosh` | delegates to `StrictMath.cosh`, fdlibm |
| `TANH` | `java/lang/Math` | `tanh` | the host's routine: an Intel stub on x86, fdlibm on aarch64 |

**Decision: each member names `java/lang/Math`, the class Spark's generated code names.**
`VARKA-345.md` 2.1 and the branch give `SINH` and `COSH` the owner `java/lang/StrictMath`,
"which `Math` delegates to". That is true of JDK 25 only. On this laptop:

    grep -a -c '_dsinh' /usr/lib/jvm/java-26-openjdk-amd64/lib/server/libjvm.so
    grep -a -c '_dsinh' /usr/lib/jvm/java-25-openjdk-amd64/lib/server/libjvm.so

The first prints a count above 0, the second `0` (28 November 2026): JDK 26 answers `Math.sinh`
from a routine of its own on x86. A kernel that called `StrictMath.sinh` there would answer
other bits than Spark's row engine, and no fallback catches a wrong answer. Calling `Math.sinh`
is Spark's bits on every JDK, because HotSpot answers one `Math` method from one routine in the
interpreter, C1 and C2 (`VARKA-345.md` item 0.3).

Each lowers through `emitMathLaneCall` with no emitter change beyond the list of members in
`emitMathUnary`'s operator switch. `tanh`'s saturation (`+-1.0` from about `abs(x) >= 22`) is
the method's own answer and is held by the fixed vectors at `+-22.0`.

### 4.2 The planted other class, per function

`FloatingFault.MATH_OTHER_CLASS` makes a call name the other of `Math` and `StrictMath`. On x86
with JDK 25 the suite expects, and asserts on x86 only:

| function | plant changes answers | why |
| :--- | :--- | :--- |
| `sinh`, `cosh` | no | `Math` delegates to `StrictMath` |
| `tanh` | yes | `Math.tanh` is the stub, `StrictMath.tanh` is fdlibm |
| `asinh`, `acosh` | yes | their `LOG` call becomes `Math.log`, a stub |
| `atanh` | no | `Math.log1p` delegates |

The branch's run of 20 November 2026 saw exactly this (`VARKA-356.md`, the branch's record of
357a: "failing `tanh`, `asinh` and `acosh`, leaving `sinh`, `cosh` and `atanh` unchanged").
The "no" lines are facts of JDK 25, which the build requires.

### 4.3 The three trees (357a2)

New file `VarkaMathHyperbolic.java` in
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/`. The
compiler and the suite build the same tree through it, so the suite checks the tree the compiler
emits and not a copy. `lit` makes a `DOUBLE` literal node of a value.

    public final class VarkaMathHyperbolic {
      private VarkaMathHyperbolic() { }

      /** {@code 1 << 28} as Spark's code compares it, or the double below it under the plant. */
      private static double twoP28(FloatingFault fault) {
        return fault == FloatingFault.MATH_EDGE_2P28 ? Math.nextDown(0x1p28) : 0x1p28;
      }
      private static VarkaVectorIR add(VarkaVectorIR a, VarkaVectorIR b) {
        return new IntArith(IntOp.ADD, Overflow.WRAP, a, b);
      }
      // sub, mul and div the same over IntOp.SUB, MUL and DIV.
      private static VarkaVectorIR sqrt(VarkaVectorIR a) {
        return new MathUnary(MathFn.SQRT, a);
      }
      private static Cond lt(VarkaVectorIR a, VarkaVectorIR b) {
        return new Compare(CompareOp.IEEE_LT, a, b);
      }
      private static Cond le(VarkaVectorIR a, VarkaVectorIR b) {
        return new Compare(CompareOp.IEEE_LE, a, b);
      }

      public static VarkaVectorIR asinh(VarkaVectorIR x, DoubleFunction<VarkaVectorIR> lit,
          FloatingFault fault) {
        VarkaVectorIR ax = new IntNeg(Overflow.WRAP, x, true);
        VarkaVectorIR one = lit.apply(1.0);
        VarkaVectorIR t = mul(x, x);
        Cond over2p28 = lt(lit.apply(twoP28(fault)), ax);
        Cond over2 = lt(lit.apply(2.0), ax);
        VarkaVectorIR farArg = add(mul(lit.apply(2.0), ax), div(one, add(sqrt(add(t, one)), ax)));
        VarkaVectorIR log = new MathUnary(MathFn.LOG, new IfElse(over2p28, ax, farArg));
        VarkaVectorIR log1p = new MathUnary(MathFn.LOG1P,
            add(ax, div(t, add(one, sqrt(add(one, t))))));
        VarkaVectorIR w = new IfElse(over2p28, add(log, lit.apply(StrictMath.log(2.0))),
            new IfElse(over2, log, log1p));
        VarkaVectorIR signed = new IfElse(lt(x, lit.apply(0.0)), new IntNeg(Overflow.WRAP, w), w);
        Cond computed = new And(le(lit.apply(0x1p-28), ax),
            lt(ax, lit.apply(Double.POSITIVE_INFINITY)));
        return new IfElse(computed, signed, x);
      }

      public static VarkaVectorIR acosh(VarkaVectorIR x, DoubleFunction<VarkaVectorIR> lit,
          FloatingFault fault) {
        VarkaVectorIR one = lit.apply(1.0);
        VarkaVectorIR two = lit.apply(2.0);
        Cond atLeast2p28 = le(lit.apply(twoP28(fault)), x);
        VarkaVectorIR farArg = sub(mul(two, x), div(one, add(x, sqrt(sub(mul(x, x), one)))));
        VarkaVectorIR log = new MathUnary(MathFn.LOG, new IfElse(atLeast2p28, x, farArg));
        VarkaVectorIR t = sub(x, one);
        VarkaVectorIR log1p = new MathUnary(MathFn.LOG1P,
            add(t, sqrt(add(mul(two, t), mul(t, t)))));
        VarkaVectorIR rest = new IfElse(new Compare(CompareOp.IEEE_EQ, x, one), lit.apply(0.0),
            new IfElse(lt(two, x), log, log1p));
        return new IfElse(lt(x, one), lit.apply(Double.NaN),
            new IfElse(atLeast2p28, add(log, lit.apply(StrictMath.log(2.0))), rest));
      }

      public static VarkaVectorIR atanh(VarkaVectorIR x, DoubleFunction<VarkaVectorIR> lit) {
        return mul(lit.apply(0.5), sub(new MathUnary(MathFn.LOG1P, x),
            new MathUnary(MathFn.LOG1P, new IntNeg(Overflow.WRAP, x))));
      }
    }

**`asinh`, branch by branch** (`ax = abs(x)`, Spark's order; each test excludes the lanes an
earlier test took):

| Spark's branch | lanes | Spark's `w` | in the tree |
| :--- | :--- | :--- | :--- |
| `isInfinite(ax) or isNaN(ax)` | not `computed` | `ax` | the answer is `x` itself |
| `ax < 1.0 / (1 << 28)` | not `computed` | `ax` | the answer is `x` itself |
| `ax > (1 << 28)` | `over2p28` | `log(ax) + log(2.0)` | `add(log, log(2.0) folded)` |
| `ax > 2.0` | `over2`, not `over2p28` | `log(2.0 * ax + 1.0 / (sqrt(x * x + 1.0) + ax))` | `log` over `farArg` |
| otherwise | the rest | `log1p(ax + t / (1.0 + sqrt(1.0 + t)))`, `t = x * x` | `log1p` |

Then Spark returns `copySign(w, x)`. In the first two branches `copySign(abs(x), x)` is `x`'s own
bits, a NaN's payload and a zero's sign included, so the tree answers the operand and needs no
sign operation. In the other three `x` is finite and not zero and `w` is positive, so
`copySign(w, x)` is `-w` where `x < 0` and `w` elsewhere. The two `log` branches share one call:
its argument is the blend of `ax` and `farArg`. `x * x` squares `x`, not `ax`, as Spark does.
`StrictMath.log(2.0)` is folded when the tree is built; it is the double Spark computes a row.

**`acosh`, branch by branch:**

| Spark's branch | lanes | Spark's answer | in the tree |
| :--- | :--- | :--- | :--- |
| `x < 1.0` | `lt(x, one)` | `Double.NaN` | the literal, bits `0x7ff8000000000000` |
| `x >= (1 << 28)` | `atLeast2p28` | `log(x) + log(2.0)` | `add(log, log(2.0) folded)` |
| `x == 1.0` | `IEEE_EQ` | `0.0` | the literal |
| `x > 2.0` | `lt(two, x)` | `log(2.0 * x - 1.0 / (x + sqrt(x * x - 1.0)))` | `log` over `farArg` |
| otherwise | the rest | `log1p(t + sqrt(2.0 * t + t * t))`, `t = x - 1.0` | `log1p` |

A NaN `x` fails all four tests and takes the last branch, as in Spark: every compare is written
so that a NaN makes it false (`twoP28 <= x`, `2.0 < x`).

**Special values** (the fixed vectors hold each; the bits are the methods' own):

| input | `asinh` | `acosh` | `atanh` |
| :--- | :--- | :--- | :--- |
| a NaN | the same NaN, payload and sign kept | `log1p` of a NaN: a NaN | a NaN |
| `+inf` | `+inf` | `+inf` (`log(inf) + log(2.0)`) | a NaN |
| `-inf` | `-inf` | `NaN` | a NaN |
| `+0.0`, `-0.0` | the same zero | `NaN` | the same zero |
| a subnormal, `abs(x) < 2^-28` | `x` | `NaN` | `0.5 * (log1p(x) - log1p(-x))` |
| `1.0` | by `log1p` | `+0.0` | `+inf` |
| `-1.0` | by `log1p` | `NaN` | `-inf` |
| `x > 1` | by its branch | by its branch | a NaN |
| `x < -1` | by its branch | `NaN` | a NaN |
| `2^28` | the `ax > 2.0` branch | the `log(x) + log(2.0)` branch | a NaN |
| a null | null | null | null |

**Nulls.** A null operand makes every test unknown, so its lane takes each `IfElse`'s last arm.
In all three trees that chain ends in a value computed from the operand (`x` itself, or `log1p`
of it), which is null with it. The two literal answers of `acosh` are taken only under a test
known true. This is the rule `VarkaMathPort.blend`'s comment states for a port.

**What it costs.** Every lane is called, so `asinh` and `acosh` make two calls a lane (`log` and
`log1p`) where Spark's row makes one, and `atanh` two as Spark does. The bits are Spark's either
way: the calls are pure and a lane's other value is discarded. Section 7 registers what this
does to the time.

**Depth, and what happens past the cap.** The emitter counts a tree's height as `Analysis`
(`analyzeOp`) and `VarkaLoopEmitter.budgetWalk` do: a column or a literal slot is 0, and every
other node, a condition too, is 1 plus its tallest child. A tree fuses where its height is at
most the cap `VarkaEmitBudget.chainDepthCap` gives it: the `maxChainDepth` emit option where
one is set, and by default 64 for a tree of the int lane alone or one that holds a port, and
`MAX_CHAIN_DEPTH`, 16, for any other. These three are double-lane trees, so their cap is 16.
Counted by that rule (the script of section 9, item 3):

| function | height over a column | fuses over an operand of height | first height that declines |
| :--- | ---: | :--- | ---: |
| `asinh` | 13 | 0 to 3 | 4 |
| `acosh` | 12 | 0 to 4 | 5 |
| `atanh` | 4 | 0 to 12 | 13 |

The height over an operand is the column's figure plus the operand's own height: a column is
0, `x + y` is 1, `(x + y) * x` is 2. `asinh`'s 13 is the far argument (six levels: `x * x`, the
add, the root, the add, the divide, the add), then the blend under the `log` call, the call,
the add of `log(2.0)`, the blend `w`, the negation, the sign's blend and the last blend:
6 + 7 = 13. `abs` and the compare with `2^28` are not on the tallest path.

Past the cap nothing new is needed. `VarkaExpressionCompiler` asks
`VarkaLoopEmitter.fitsBudgets` before it accepts an entry, and an entry that does not fit is
left to Spark with the reason `exceeds the emitter's fused budget`. So `asinh` over an operand
of height 4 declines by that reason and the row engine answers it: a decline, not an error.
Two tests of 5.2 step 4 hold the table and the reason. The cap is a measured policy
(`VARKA-620.md`) and no part of this plan raises it.

### 4.4 The compiler

In `VarkaMathCompiler.arm` (357a1 adds the first three, 357a2 the rest):

    case Sinh f -> () -> call(MathFn.SINH, f.child(), inputs, literals, sink);
    case Cosh f -> () -> call(MathFn.COSH, f.child(), inputs, literals, sink);
    case Tanh f -> () -> call(MathFn.TANH, f.child(), inputs, literals, sink);
    case Asinh f -> () -> operand(f.child(), inputs, literals, sink).map(v ->
        VarkaMathHyperbolic.asinh(v, d -> VarkaNodeCompiler.doubleSlot(d, sink),
            sink.floatingFault()));
    case Acosh f -> () -> operand(f.child(), inputs, literals, sink).map(v ->
        VarkaMathHyperbolic.acosh(v, d -> VarkaNodeCompiler.doubleSlot(d, sink),
            sink.floatingFault()));
    case Atanh f -> () -> operand(f.child(), inputs, literals, sink).map(v ->
        VarkaMathHyperbolic.atanh(v, d -> VarkaNodeCompiler.doubleSlot(d, sink)));

Nothing new declines by name: `operand` declines a value computed on another lane, and a call at
a width with no baked lane count declines in the kernel plan, as for every per-lane call.

## 5. The parts

Every sbt line below is run as

    JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1 build/sbt '<task>'

and is done when sbt prints `[success]`. JDK 25 is required: section 4.2's table is JDK 25's.

### 5.1 Part 357a1

- **Title:** `[VARKA-357] Fuse sinh, cosh and tanh bit for bit`
- **Branch:** `varka-357a1-calls`, from master. **Builder:** Sonnet-class.

**B0.** Section 3's lines 1, 3 and 4 print what they say.

**Steps.**

1. `VarkaVectorIR.MathFn`: after `CBRT`, add `SINH("java/lang/Math", "sinh")`,
   `COSH("java/lang/Math", "cosh")` and `TANH("java/lang/Math", "tanh")`. Add to the enum's
   Javadoc: the three are the methods Spark's code names; `sinh` and `cosh` are fdlibm's on JDK
   25, where `Math` delegates, and `tanh` is the host's answer.
2. `build/sbt catalyst/Test/compile` now fails and names the switches that lack the members:
   `VarkaVectorWalk.emitMathUnary` (add the three to the arm that throws "is a per-lane call"),
   `VarkaReference.mathDouble` (`case SINH -> Math.sinh(v);`, `COSH`, `TANH` the same, by name)
   and `VarkaReference.mathFloat` (add them to the arm that throws).
3. `VarkaMathCompiler`: the three arms of 4.4; the class Javadoc says the three fuse.
4. `VarkaMathExactSuite`: a `Domain.HYPER` member whose `ownDraw` is
   `rnd.nextBoolean() ? rnd.nextDouble(-720.0, 720.0) : rnd.nextDouble(-30.0, 30.0)` (overflow
   is past 710, saturation at 22); three cells after `cbrt`:

        call("sinh", MathFn.SINH, (c, b) -> Math.sinh(c), Domain.HYPER, false),
        call("cosh", MathFn.COSH, (c, b) -> Math.cosh(c), Domain.HYPER, false),
        call("tanh", MathFn.TANH, (c, b) -> Math.tanh(c), Domain.HYPER, true),

   and four more values in `fixedVectors()`'s `edges`: `22.0, -22.0, 710.4758600739439,
   -710.4758600739439`. Extend the comment of `otherClassIsCaught` with section 4.2's lines for
   the three.
5. `VarkaMathCompilerSuite`: move `sinh`, `cosh` and `tanh` from the loop that fills `FUNCTIONS`
   to the stream that fills `FUSED`. `VarkaCoverageSuite`, family "Math functions":

        Row("sinh(x)", "exact: a per-lane Math.sinh call, as Spark's code makes",
          math = Some(MathCell(exactForms(2), operator = Some(VarkaMathBinding.Operator.SINH)))),
        Row("cosh(x)", "exact: a per-lane Math.cosh call",
          math = Some(MathCell(exactForms(2), operator = Some(VarkaMathBinding.Operator.COSH)))),
        Row("tanh(x)", "exact: a per-lane Math.tanh call, the host's answer as Spark's",
          math = Some(MathCell(exactForms(2), operator = Some(VarkaMathBinding.Operator.TANH)))),

6. `sql/varka/matrix/skips.tsv`: for each of the three rows two lines, copied from the two lines
   of `Math functions: expm1(x) matches the row engine under both consumers`
   (`validityByWidth=false` and `lanesOverride=16`), the SQL replaced, the reason's list of
   functions reading `(sinh, cosh, tanh)` and its row `(VARKA-357)`.
7. `VarkaMathBaselineBenchmark`: `sinh(X)`, `cosh(X)` and `tanh(X)` become `Fusion.WHOLE`.
8. `census_curated.txt`, three lines replaced:

        sinh|double|double|double|done|357|exact: a per-lane Math.sinh call, as Spark's code makes (VARKA-357)
        cosh|double|double|double|done|357|exact: a per-lane Math.cosh call, as Spark's code makes (VARKA-357)
        tanh|double|double|double|done|357|exact: a per-lane Math.tanh call, the host's answer as Spark's (VARKA-357)

9. The plan: add this file as `sql/varka/plans/m8/VARKA-357.md` with section 11's first entry
   filled, and open row 357's text in `PLAN.md` as section 11 gives it.

**The commands, in order.**

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `catalyst/testOnly *VarkaMathExactSuite *VarkaMathCompilerSuite`: the JUnit summary reads
   `Failed 0, Errors 0`, and each suite runs as many tests as before the part: 357a1 adds
   cells and no test method. Read each count before the first edit with
   `grep -c '^  @Test$' <the suite's file>` (on master `6dafb8bd2f6`: `5` and `8`).
3. The planted check, run once and reverted: give `TANH` the owner `java/lang/StrictMath`; the
   sampled differential must fail naming `tanh` on an x86 host.
4. `catalyst/testOnly *VarkaCoverageSuite`: `All tests passed.`
5. `dev/varka_matrix.sh --config validityByWidth=false --config lanesOverride=16 --suites
   VarkaCoverageHarnessSuite,VarkaCoverageDifferentialSuite`: no failing test, no stale line.
6. `dev/varka_ops/pre-pr-slot.sh <worktree>`: `pre-pr: passed on <sha>`. In the regenerated
   files only the three rows, their shapes and the three census lines move.

**Done when** merged with a green Build and a green option matrix, and
`python3 dev/varka_census.py --summary` reads three more entries fused.

**Not here.** `asinh`, `acosh`, `atanh`. No new node, no emitter method, no port, no fuzz draw.

### 5.2 Part 357a2

- **Title:** `[VARKA-357] Fuse asinh, acosh and atanh as Spark writes them`
- **Branch:** `varka-357a2-inverse`, from master after 357a1 merged. **Builder:** Sonnet-class.

**B0.** `grep -c 'SINH("java/lang/Math", "sinh")'` on `VarkaVectorIR.java` prints `1`; section
3's lines 2 and 4 print what they say; and the check script of section 9 prints its last line
with three zeros.

**Steps.**

1. `VarkaEmitOptions.FloatingFault`: a member `MATH_EDGE_2P28` after `MATH_DOMAIN_LT`, with the
   comment "The `2^28` test of `asinh` and `acosh` (`VarkaMathHyperbolic`) one double low: at
   `2^28` itself the neighbouring branch answers one step away, which the fixed vectors hold."
2. `VarkaMathHyperbolic.java`: section 4.3's class, whole, with the licence header of
   `VarkaMathDomain.java`, a class Javadoc that restates 4.3's two branch tables in words, and
   the Javadoc of each method giving Spark's branches as a `<pre>` block. Explain no mock: there
   is none.
3. `VarkaMathCompiler`: the three arms of 4.4. After this part the `default` arm of `arm`
   declines only what other rows still own; leave it, and leave the `OWNERS` table as it is:
   its six row-357 entries stay (the done-when counts them).
4. `VarkaMathExactSuite`:
   - a helper that builds a cell from a tree builder, with a literal table of its own:

            private static Fn tree(String name,
                BiFunction<VarkaVectorIR, DoubleFunction<VarkaVectorIR>, VarkaVectorIR> build,
                Code spark, Domain domain, boolean classesDiffer) {
              var values = new ArrayList<Long>();
              DoubleFunction<VarkaVectorIR> literal = v -> {
                long raw = Double.doubleToRawLongBits(v);
                int at = values.indexOf(raw);
                if (at < 0) {
                  at = values.size();
                  values.add(raw);
                }
                return lit(at);
              };
              VarkaVectorIR root = build.apply(X, literal);
              return new Fn(name, root, values.stream().mapToLong(Long::longValue).toArray(), 1,
                  spark, domain, classesDiffer, false);
            }

   - three cells, built under the `fault` that `functions(fault)` receives:

            tree("asinh", (x, l) -> VarkaMathHyperbolic.asinh(x, l, fault),
                (c, b) -> ExpressionImplUtils.asinh(c), Domain.ASINH, true),
            tree("acosh", (x, l) -> VarkaMathHyperbolic.acosh(x, l, fault),
                (c, b) -> ExpressionImplUtils.acosh(c), Domain.ACOSH, true),
            tree("atanh", (x, l) -> VarkaMathHyperbolic.atanh(x, l),
                (c, b) -> 0.5 * (StrictMath.log1p(c) - StrictMath.log1p(- c)), Domain.UNIT,
                false),

   - `Domain.ASINH`, own draw, one of four by `rnd.nextInt(4)`: a sign times
     `0x1p-28 * (1.0 + (rnd.nextDouble() - 0.5) * 1e-6)`; `rnd.nextDouble(-3.0, 3.0)`; a sign
     times `0x1p28 * (1.0 + (rnd.nextDouble() - 0.5) * 1e-6)`; a sign times
     `Math.scalb(1.0 + rnd.nextDouble(), rnd.nextInt(-40, 41))`.
   - `Domain.ACOSH`, one of four: `rnd.nextDouble(1.0, 3.0)`; `0x1p28 * (1.0 +
     (rnd.nextDouble() - 0.5) * 1e-6)`; `1.0 + Math.scalb(rnd.nextDouble(), -rnd.nextInt(53))`;
     `rnd.nextDouble(-2.0, 1.0)`.
   - `fixedVectors()`'s `edges` gain `0x1p28, -0x1p28, -0x1p-28, -2.0` (`0x1p-28` and `2.0` are
     there).
   - a new test, after `domainAtLessThanIsCaught` and in its form: over
     `functions(FloatingFault.MATH_EDGE_2P28)`, `fixedVectorFailures(f).size()` is above 0 for
     `asinh` and `acosh` and 0 for every other function.
   - a new test of 4.3's depth table, after that one (imports: `java.util.LinkedHashMap`,
     `java.util.function.UnaryOperator`, `java.util.function.DoubleFunction`):

            @Test
            @DisplayName("each inverse hyperbolic tree fits the chain cap up to the operand "
                + "height the plan counts, and no further")
            void inverseTreesFitTheChainCap() {
              // The cap is pinned: the option matrix also runs maxChainDepth=32, which admits
              // deeper trees.
              VarkaEmitOptions options =
                  VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH);
              assumeTrue(Lane.emitLanes(options, Lane.DOUBLE) != 0, "no baked lane count");
              // Height does not depend on a literal's value, so one slot serves every literal.
              DoubleFunction<VarkaVectorIR> slot = v -> lit(0);
              var trees = new LinkedHashMap<String, UnaryOperator<VarkaVectorIR>>();
              trees.put("asinh", x -> VarkaMathHyperbolic.asinh(x, slot, FloatingFault.NONE));
              trees.put("acosh", x -> VarkaMathHyperbolic.acosh(x, slot, FloatingFault.NONE));
              trees.put("atanh", x -> VarkaMathHyperbolic.atanh(x, slot));
              var deepest = new ArrayList<String>();
              trees.forEach((name, build) -> {
                // The operand grows one sum a step: height 0, 1, 2 and so on.
                VarkaVectorIR operand = X;
                int height = 0;
                while (height <= 20 && VarkaLoopEmitter.fitsBudgets(
                    List.of(build.apply(operand)), 1, options)) {
                  operand = new IntArith(IntOp.ADD, Overflow.WRAP, operand, X);
                  height++;
                }
                deepest.add(name + " " + (height - 1));
              });
              assertEquals(List.of("asinh 3", "acosh 4", "atanh 12"), deepest);
            }

     A function that does not fit even over the bare column prints `-1`.
   - in `VarkaMathCompilerSuite`, a new test of the reason, after `callNeedsBakedLanes`:

            @Test
            @DisplayName("asinh and acosh over an operand past the chain cap decline naming "
                + "the emitter's budget")
            void inverseHyperbolicPastTheCapDeclines() {
              // Pinned to the default cap of a double-lane tree, 16, and to a width that bakes
              // a lane count: the matrix also runs maxChainDepth=32, validityByWidth=false and
              // lanesOverride=16, each of which gives another outcome.
              VarkaEmitOptions options = VarkaMatrixRuns.BASE.withMaxChainDepth(16)
                  .withValidityByWidth(true).withLanesOverride(0);
              // Eight sums: an operand of height 8, past both functions' room (3 and 4).
              String deep = "x + y + x + y + x + y + x + y + x";
              for (String f : List.of("asinh", "acosh")) {
                String why = reason(f + "(" + deep + ")", Set.of(), options);
                assertTrue(why.contains("exceeds the emitter's fused budget"), why);
              }
            }
5. Print the trees' depth and node counts, for the outcome:

        dev/varka_emit.sh "asinh(x)" --columns x:double --table
        dev/varka_emit.sh "acosh(x)" --columns x:double --table

   Each entry's line ends `FusedOutput(0)`, by 4.3's table: copy the depth and the node counts
   it prints into section 11. A line that ends `ResidualOutput` is case 2 of the paragraph
   after these steps.
6. `VarkaMathCompilerSuite`: move the three names to `FUSED`. `VarkaCoverageSuite`:

        Row("asinh(x)", "Spark's five branches as blends over StrictMath.log, log1p and sqrt, "
          + "the sign the operand's", math = Some(MathCell(exactForms.head))),
        Row("acosh(x)", "Spark's five branches as blends; NaN below 1.0, as Spark answers",
          math = Some(MathCell(exactForms.head))),
        Row("atanh(x)", "0.5 * (StrictMath.log1p(x) - StrictMath.log1p(-x)) as Spark writes "
          + "it, with no domain null", math = Some(MathCell(exactForms.head))),

7. `skips.tsv` (six lines, as 5.1 step 6, the functions `(asinh, acosh, atanh)`); the baseline's
   `asinh(X)`, `acosh(C)` and `atanh(U)` become `Fusion.WHOLE`; `census_curated.txt`:

        asinh|double|double|double|done|357|exact: Spark's branches as blends over per-lane StrictMath.log and log1p calls and sqrt (VARKA-357)
        acosh|double|double|double|done|357|exact: Spark's branches as blends over per-lane StrictMath.log and log1p calls and sqrt (VARKA-357)
        atanh|double|double|double|done|357|exact: 0.5 * (log1p(x) - log1p(-x)) over per-lane StrictMath.log1p calls, as Spark writes it (VARKA-357)

8. The plan: section 11's second entry, with step 5's counts.

**When a function does not come out as planned.** No JVM was started for this plan, so three
outcomes are possible that the plan cannot exclude. Each has a set answer; none stops the part.

1. *`inverseTreesFitTheChainCap` fails and every number it prints is 0 or more.* The failure
   message shows the list the emitter gave. Put that list in the test and in 4.3's table, and
   record both lists in section 11. This is not a test bent to pass: the list is the emitter's
   count of a tree, which the Python model of section 9 predicted, and no answer depends on it.
2. *A function cannot fuse as written*: it prints `-1` in that test (its tree over a bare
   column is over the cap, and step 5 shows `ResidualOutput`), or it is `atanh` and the fixed
   vectors fail at NaN inputs and nowhere else (section 9, item 2). Leave that function out of
   the part and merge the others: no arm for it in `VarkaMathCompiler` (it goes on declining
   "is row 357's"), its name stays in `FUNCTIONS` of `VarkaMathCompilerSuite`, its cell is
   taken out of `functions(fault)`, and it gets no coverage row, no `skips.tsv` line, no
   `Fusion.WHOLE` and no new census line. Its tree builder stays in `VarkaMathHyperbolic`.
   Section 11 names the function and holds the failing lines; `PLAN.md`'s row text says
   "left: <function>". Do not raise the cap and do not compare NaNs by hand in the suite: the
   repair is the lead's, as a part of its own.
3. *`inverseHyperbolicPastTheCapDeclines` fails.* Its message is the reason the compiler gave,
   or "fused". Leave that one test out, keep `inverseTreesFitTheChainCap`, which holds the
   numbers, and record the message in section 11.

**The commands, in order.**

1. `python3 /home/max/varka-ops/m8-row-plans/scratch-357/hyperbolic_tree_check.py` (no JVM):
   its line reads `mismatches asinh 0, acosh 0, atanh 0`. It is the check that the trees of 4.3
   select Spark's branch on every input; read it before changing a compare.
2. `catalyst/Test/compile`, then `sql/Test/compile`.
3. `catalyst/testOnly *VarkaMathExactSuite *VarkaMathCompilerSuite`: `Failed 0, Errors 0`; the
   first suite runs its count before the part plus 2 (the `2^28` plant and the depth table),
   the second its count before the part plus 1 (the decline's reason). The count before is
   `grep -c '^  @Test$' <the suite's file>`, read before the first edit: `5` and `8` on master
   `6dafb8bd2f6`, and unchanged by 357a1.
4. The planted checks, each run once and reverted; write what each did into section 11. Neither
   is an oracle, and neither outcome changes the part. In `asinh`, write `computed`'s first
   compare as `lt` in place of `le`: the suite may pass, since the two branches agree at `2^-28`
   itself. Write `over2` as `le(lit.apply(2.0), ax)`: the mutation moves exactly two inputs,
   `2.0` and `-2.0`, bits `0x4000000000000000` and `0xc000000000000000`, both among the fixed
   vectors' edges after step 4; no neighbour of them changes branch, so there is nothing to add
   to the edges. With Python's `log` and `log1p` the two branches give the same double there,
   `0x3ff719218313d087` (section 9, item 3), so the suite is expected to pass under this plant
   too: at `2.0` Spark's two formulas agree, and a compare that is off by that one double
   answers the same bits. The compare that is watched is the `2^28` one, by step 4's plant.
5. `dev/varka_regen_generated.sh --all` (bare: it takes the heavy lock itself), since the
   coverage suite reads the files it writes and fails until they are regenerated; then
   `catalyst/testOnly *VarkaCoverageSuite`, the matrix command of 5.1 step 5, then the gate,
   `dev/varka_ops/pre-pr-slot.sh <worktree>`: `pre-pr: passed on <sha>`.

**Done when** merged with a green Build and a green option matrix; the census reads three more
entries fused; and `grep -c 'new Owner("[a-z]*", 357)'` still prints `6` while no SQL function
of the six declines (`VarkaMathCompilerSuite`'s `FUNCTIONS` holds none of them). Where case 2
of the paragraph above left a function out, read "three" as the number merged; the row then
stays **Started** and section 11 says what is left.

**Not here.** No call that skips lanes (the "one call a lane" of `VARKA-356.md` 2.4). No change
to `MAX_CHAIN_DEPTH`. No port of `sinh` or `cosh`. No change to `ExpressionImplUtils`.

## 6. Tests, proofs, fuzzing and coverage

| suite | what it holds | the failure only it catches |
| :--- | :--- | :--- |
| `VarkaMathExactSuite`, sampled | each of the six against Spark's own code over 2^24 inputs | a wrong branch or operand order away from the edges |
| `VarkaMathExactSuite`, fixed vectors | the special values of 4.3's table, the edges `2^-28`, `2.0`, `2^28`, `+-1`, `+-22`, each with 64 neighbours, over four null patterns at 2 and 8 lanes | a compare off by one double; a literal answer on a null lane |
| the other-class plant | 4.2's table | a call of the wrong class |
| the `2^28` plant | `asinh` and `acosh` fail, nothing else moves | proves the edge is watched |
| `inverseTreesFitTheChainCap` | 4.3's table: the deepest operand each tree fuses over, under a cap pinned to 16 | a change to a tree that adds a level, which would silently turn a fused query into a declined one |
| `inverseHyperbolicPastTheCapDeclines` (`VarkaMathCompilerSuite`) | the reason past the cap | an over-deep entry that throws at emission instead of declining |
| `VarkaCoverageSuite` and the coverage differential | the six rows against the row engine | an operand cast, a session-level path |

No proof file: no lowering here is exact only over a bound. No fuzz draw is added.

## 7. Measurement, and predictions registered before any run

The six sections and their row-path baselines exist (section 3, line 5). Part 358r of
`VARKA-358.md` reruns the class on the EPYC 7763 at 256 and 128 bits and scores these:

1. No existing shape's bytes move (each part's regeneration: yes or no).
2. `sinh(x)`, `cosh(x)`, `tanh(x)`, with and without nulls: "varka on" within 0.8 to 1.3 times
   the row path's best time at both widths.
3. `atanh(u)`: within the same band, two calls a lane as the row path makes.
4. `asinh(x)` and `acosh(c)`: slower than 1.3 times the row path's best time at 256 bits, two
   calls a lane against the row path's one (registered on the branch on 20 November 2026 and
   kept).

**The decision rule for prediction 4**, so that the reader of the results computes and does not
judge: the functions stay fused whatever the number, since the census counts them and their
bits are Spark's. If "varka on" reads above 2.0 times the row path at 256 bits for either
function, 358r files one row in `m10/SCOPE.md` for the call that skips lanes, citing the
results line; below that, it files nothing.

## 8. Who builds it

| part | builder | why |
| :--- | :--- | :--- |
| 357a1 | Sonnet-class | three enum members and their list entries; the compiler names every switch |
| 357a2 | Sonnet-class | the trees are written out in 4.3 and checked in Python; the suite's helper is written out; nothing is new to the emitter |

Nothing of this row is marked full strength. The one decision that depends on JIT behaviour,
which class `SINH` names, is made in 4.1.

## 9. Risks, what was checked, and what only a JVM settles

1. **Checked in Python** (`/home/max/varka-ops/m8-row-plans/scratch-357/hyperbolic_tree_check.py`,
   run with 2000000 sampled inputs and 2333 edge inputs): the three trees against Spark's
   branches, bit for bit, with one `log`, `log1p` and `sqrt` on both sides. Last line:
   `hyperbolic trees: 2002333 inputs, mismatches asinh 0, acosh 0, atanh 0 []`. A mutation that
   writes `asinh`'s `2^28` test as `<=` is caught at `+-2^28`; one that writes the `2^-28` test
   as `<` is not, which is why command 4 of 5.2 calls it no oracle. The check is of structure:
   which branch, which operand order, which sign. It says nothing about `StrictMath`.
2. **Only a JVM settles:** that the kernel's lanes equal `ExpressionImplUtils`' answers on the
   JVM, NaN payloads included (command 3 of 5.2); and section 4.2's table. `atanh` of a NaN is a
   difference of two NaNs with different bits (`log1p(x)` keeps the payload, `log1p(-x)` may
   answer the canonical NaN). `VarkaSameAnswer` treats a subtraction of two NaNs as fixed, the
   left operand's on every tier. If the fixed vectors fail on `atanh` at a NaN input and nowhere
   else, do not compare NaNs by hand in the suite: `atanh` is left out of the part by case 2 of
   5.2's paragraph "When a function does not come out as planned", and the rule is the lead's.
   Also only a JVM settles: that the emitter's count equals the model's (the depth test; case
   1), that a sum of two double columns in SQL compiles to one node (the reason's test; case
   3), and that the 28 distinct operations of `asinh` at eight lanes fit the method byte
   budget, which the fixed vectors settle by emitting at `lanesOverride` 8: a kernel that did
   not emit fails them, and that is case 2.
3. **Checked in Python, the depth**
   (`/home/max/varka-ops/m8-row-plans/scratch-math-r2/depth_check.py`): the three trees built
   node for node as 4.3 writes them, their height and distinct operations counted as
   `budgetWalk` counts, over operands of height 0 to 39, against the cap 16; and the two
   branches the `over2` plant exchanges, at `2.0`. Its line:

        asinh height 13 ops 28 fuses to operand height 3; acosh height 12 ops 25 fuses to operand height 4; atanh height 4 ops 5 fuses to operand height 12; at 2.0 (0x4000000000000000) log1p branch 0x3ff719218313d087, log branch 0x3ff719218313d087, equal

   The operation counts matter only under a method byte budget of 0, where the emitter caps a
   kernel at 64 distinct operations: 28 leaves room.
4. **A matrix configuration declines a row** (a chain cap, a byte budget of 0). Held by the
   matrix on the pull request; each such configuration gets a `skips.tsv` line of kind
   `declines` with the reason the kernel plan prints.
5. **`Math.sinh` on a later JDK.** Held by 4.1's decision. The suite's "plant changes nothing
   for `sinh`" is a JDK 25 fact: on JDK 26 that assertion is expected to fail, which is the
   prompt to compare that JDK, not a defect of the kernel.

## 10. Questions for the owner

1. **The class `SINH` and `COSH` name.** This is `VARKA-358.md` section 10, question 1, the one
   question of the three plans on the matter; it is not asked twice. *Recommended and applied
   there: `java/lang/Math`, the class Spark's code names.*
2. **`asinh` and `acosh` at two calls a lane.** (a) Fuse them so, measure, and file the
   lane-skipping call for milestone 10 by section 7's rule. (b) Leave both declined until a call
   can skip lanes. (c) Build the lane-skipping call now, a full-strength part that changes what
   a per-lane call's word means. *Recommended: (a)*: the bits are Spark's, the census counts
   them, and the time is measured before anyone reads it. **Default applied: (a).**

**Decided, and not asked** (review 1: it is no question for the owner). `VARKA-356.md` section
9's "`asinh` and `acosh` making one call a lane" is not part of the close. The row's done-when
in `PLAN.md` does not ask it, and the close path (`m8/PLAN.md` 12.5, decision 3 of 27 November
2026) counts the per-lane calls as what item 5 owes. Section 1's second table lists it as no
gate, and section 7's rule files it for milestone 10 if the measured time asks for it.

## 11. Outcome

To be written by each part.

- **357a1** (28 November 2026, branch `varka-357a1-calls`, PR #1847, 287 counted lines):
  `sinh`, `cosh` and `tanh` fuse as per-lane calls of `Math`'s methods. `VarkaMathExactSuite`
  runs the three cells (5 tests, as before) and `VarkaMathCompilerSuite` (8 tests) holds them
  fused. The planted check of command 3 (`TANH` naming `StrictMath`) failed the sampled
  differential with 1726665 `tanh` mismatches on this x86 host, JDK 25. The plan's section 5.1
  named the sheet as 220 lines; the part came to 90 counted before the review's fixes and 287
  with them, since the generated files do not count. Two things the sheet lacked: the generated
  files are regenerated with `dev/varka_regen_generated.sh --all` before command 4 can pass, and
  `VarkaReference` is in the test tree. The review found the planted check's `sinh` hard-coded
  as agreeing with `StrictMath`: true on JDK 25, but on JDK 26 `Math.sinh` is the host's own
  routine on x86 (30292 of 200000 HYPER draws differ under 26.0.2), so the check now derives
  which classes differ from the sampled inputs themselves.

- **357a2** (30 November 2026, branch `varka-357a2-inverse`, merged as #1912 (`9f681dd32dd`)): `asinh`, `acosh` and
  `atanh` fuse as Spark writes them, the trees of 4.3 in `VarkaMathHyperbolic`. The emitter's
  table (`dev/varka_emit.sh "<f>(x)" --columns x:double --table`) counts 66 operations for
  `asinh`, 63 for `acosh` and 38 for `atanh` at the defaults; it prints no depth. Section 4.3's
  depth table held as written: `inverseTreesFitTheChainCap` read `asinh 3`, `acosh 4`,
  `atanh 12` the first time, and the past-the-cap test saw the emitter's reason, so none of the
  three cases of 5.2's paragraph "When a function does not come out as planned" happened.
  The plants: `MATH_EDGE_2P28` fails the fixed vectors of `asinh` and `acosh` and of no other
  function (`edgeOf2p28IsCaught`); `asinh`'s first compare written `lt` for `le`, and `over2`
  written `le` for `lt`, each left `VarkaMathExactSuite` passing (12 of 12), as the sheet
  expected: the two branches agree at `2^-28` and at `2.0`.
  Where master's code differed from the sheet: `Fn` has a `base` call and no `classesDiffer`, so
  a tree cell carries `differsAt`, the test of whether the other class changes the answer,
  computed from Spark's own branches and not hard-coded (build-sheet rule 7); the two suites
  held 10 and 12 tests before the part, not 5 and 8; the docs paragraph said `pow` declined, and
  it now lists it among the fused.
- 357a1 opens row 357's text in `PLAN.md` with: "**Started** (*<date>*: 357a1 merged as #<n>:
  `sinh`, `cosh` and `tanh` fuse as per-lane calls of `Math`'s methods, the class Spark's code
  names, `VARKA-357.md`; left: 357a2, the three inverse functions; the baseline is merged as
  #1576 with its runner results)".
- 357a2 turns it to "**Done in part**" naming what is left (the runner measurement, part 358r)
  and what moved to `m10/SCOPE.md` item 140 (the `sinh` and `cosh` ports), and records the depth
  and node counts step 5 printed, what each of command 4's two plants did, and anything the
  paragraph "When a function does not come out as planned" of 5.2 made it do.

## 12. Part 357b: `sinh`, `cosh` and `tanh` as fdlibm ports, one emit flag each (new, 28 November 2026)

*Planned on 28 November 2026 on master `b1c2f2e943b`, for builders that have this section, the
repository's `AGENTS.md` files and `m8/BUILD_SHEETS.md`. No JVM was started for it; 12.8.1 lists
what only a JVM settles. It adds to sections 1 to 11 and changes none of their parts: 357a1
(#1847, merged as `d6fbabec0a4`) and 357a2 stay as they are, and every part below starts after #1847 merged.
Corrected later that day, as the owner approved: 357b4 merged as vecbricks/vfdlibm#195, whose
lemma is L23, so 357b0's is L24; the JDK pin is decided (#1854); the netlib fetch of `s_tanh.c`
is approved.*

### 12.1 What the owner decided, and what this section assumes

On 28 November 2026 the owner brought the `sinh` and `cosh` `PORT` arms back from
`m10/SCOPE.md` item 140 into milestone 8, with a `tanh` port beside them: "Yes, I want this in
m8. That's why I spend time and effort to build vfdlibm as a ref vec implementation." Row 345's
other six `PORT` arms stay in item 140. The decisions that bind this section:

1. **Bit-exact by default** (30 October 2026). Spark's code calls `java.lang.Math.sinh`, `cosh`
   and `tanh`. On JDK 25 `Math.sinh` and `Math.cosh` delegate to `StrictMath`, fdlibm, on every
   host, so a port of fdlibm's C is Spark's bits and may become the default where the EPYC 7763
   runners measure it faster. `Math.tanh` is an intrinsic: on x86 Intel's LIBM stub in the
   interpreter, C1 and C2 alike; on aarch64 fdlibm. So on x86 the per-lane `Math.tanh` call stays
   and the port is a measured arm only; on aarch64 the port may become the default if faster. A
   default may differ by host or width (the owner, 20 November 2026, row 600).
2. **One emit flag per port**, `mathPortSinh`, `mathPortCosh`, `mathPortTanh`, off until
   measured, as the owner chose for `mathPortExp` on 22 November 2026 (branch
   `varka-358b-exp-port`, unmerged; `VARKA-358.md` section 10, question 2). The compiler
   (`VarkaMathCompiler`), never the emitter, picks the form, and keeps the per-lane call where
   the port would box (row 636: two 64-bit lanes on x86).
3. **`vfdlibm` is the reference and test oracle, never a runtime dependency of a kernel.** A
   Varka port need not be `vfdlibm`'s node for node, but gives the same bits on every input, by a
   proof in `vfdlibm`'s `PROOFS.md` where it computes otherwise than the C.
4. **Licence.** Every port is written from Sun's fdlibm 5.3 C, `e_sinh.c`, `e_cosh.c` and
   `s_tanh.c` (`vfdlibm`'s `reference/fdlibm-5.3/`). Never translate the JDK's `FdLibm.java` or
   HotSpot's stubs; the JDK is the bit-identity oracle only, read for behaviour facts at most.
5. **`vfdlibm` has `Sinh`, `Cosh` and, on `main` since 28 November 2026, `Tanh`.** The `tanh`
   port's paired `vfdlibm` pull request is part 357b4, merged as vecbricks/vfdlibm#195 (one
   function per pull request, paired with the Varka one). No release holds it yet: the owner
   cuts 0.3.2 with it.

**What this section assumes about the JDK (12.8.2, question 1, decided).** On JDK 26
`Math.sinh` has an x86 routine of its own, so these ports are Spark's bits on JDK 25 only.
`m8/PLAN.md` 2.7.1 already rules that every `PORT` arm "is exact for JDK 25 only, so it declines
on a JDK feature version above 25". The owner decided on 28 November 2026 that the build refuses
any JDK but 25: vecbricks/varka#1854, "[VARKA-357] Refuse a JDK other than 25, which Varka's
exact math assumes" (merged as `48351333453`; Maven's enforcer `[25,26)` and SparkBuild's check). Since #1854
merged, the build enforces JDK 25. This section also implements 2.7.1's rule at compile time,
as a second guard: the compiler builds a port only where `VarkaMathPort.answersSparksCall(fn)`
holds (12.3.4), which is false on any feature version but 25, and keeps the per-lane call there.
No test hard-codes a JDK or a host: each derives its expectation from that one method.

### 12.2 What a builder must know, and the admission check

**Terms.** A *port* is fdlibm's C function written as IR nodes, expanded inline in the kernel by
`VarkaMathPort`; a *per-lane call* (357a1's form) calls the scalar method once a lane. A kernel
has no branch: every branch of the C is computed in every lane and a *blend*
(`VarkaMathPort.blend`, an `IfElse`) keeps each lane's. An *operand blend* picks one operation's
operand per lane and then computes the operation once (`vfdlibm`'s `PROOFS.md` L13, H2). A
*flag* is a boolean emit option (`sql/varka/ADDING_AN_OPTION.md`).

**On master (after #1847 merged)** (B0 of each sheet checks them):

| name | where (tree) | meaning |
| :--- | :--- | :--- |
| `MathFn.SINH`, `COSH`, `TANH` | `VarkaVectorIR`, catalyst main (#1847) | `java/lang/Math`'s three methods as per-lane calls |
| `VarkaMathPort` | catalyst main, `codegen/varka/` | the frame: `bits`, `fromBits`, `absBits`, `hiBelow`, `hiAtLeast`, `blend`, `lit`, `add`, `sub`, `mul`, `div`, and the ports `exp`, `expm1`, `log`, `log10` |
| `VarkaMathPort.Fault` | the same | `NONE`, `DROP_CORRECTION`, `CONSTANT_OFF_BY_ONE_ULP`, `THRESHOLD_MOVED`, `SUBNORMAL_THRESHOLD_MOVED` |
| `VarkaMathPortSuite` | catalyst test, `codegen/varka/` | every port against `StrictMath`, `VFdlibm` and the library's arm by raw bits; its `Fn` record and `FUNCTIONS` list |
| `VarkaMathExactSuite` | catalyst test, `codegen/varka/` | the compiled functions against Spark's code; `Domain.HYPER` (#1847) |
| `VarkaMathCompilerSuite` | catalyst test, `codegen/` | what the math compiler builds and declines |
| `VarkaMathCompiler` | catalyst main, `codegen/` | the arms; `call`, `operand`; #1847's `Sinh`, `Cosh`, `Tanh` arms call `call(MathFn.SINH, ...)` |
| `DeclineSink` | catalyst main, `codegen/` | `longSlot(long, LaneType)`, `declinesTwoLaneChecks()` |
| `VarkaHostIsa.host()` | catalyst main, `codegen/varka/` | the running JVM's `Reading(arch, ...)`; `AARCH64` is `"aarch64"` |
| `VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH` | catalyst main | 64, the auto chain cap of a tree that holds a port |
| `VarkaMathPortBenchmark` | catalyst test, `org/apache/spark/sql/` | the template of 357b3's probe |
| `vfdlibm` 0.2.0 | `sql/catalyst/pom.xml`, test scope | has `VFdlibm.sinh` and `cosh`; no `tanh` |

**The model on a branch, read and never cherry-picked:** commits `72d51617694` and
`88e8d1d2f9d` of branch `varka-358b-exp-port` in `/home/max/proj/vecbricks-varka` build exactly
this frame for `exp` (`git show 72d51617694`, `git show 88e8d1d2f9d`). Their stack is older than
master; 357b2 writes the same pieces fresh on master.

**The admission check.** Run from the repository root of a worktree on `origin/master` after
#1847 merged; stop if a line prints something else.

1. #1847 is in: `grep -c 'SINH("java/lang/Math", "sinh")'` on
   `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaVectorIR.java`
   prints `1`.
2. No port of the three exists: `grep -c 'VarkaVectorIR sinh(\|VarkaVectorIR cosh(\|VarkaVectorIR tanh('`
   on `.../codegen/varka/VarkaMathPort.java` prints `0`, and `git grep -c mathPortSinh -- sql/catalyst/src
   sql/core/src` prints nothing.
3. The frame is as 12.3 uses it: `grep -c 'public VarkaVectorIR expm1(VarkaVectorIR x)\|public VarkaVectorIR exp(VarkaVectorIR x)'`
   on `VarkaMathPort.java` prints `2`, and `grep -c 'static final long HALF_BITS = 0x3fe00000_00000000L'`
   prints `1`.
4. The C files are `vfdlibm`'s: `sha256sum /home/max/proj/vfdlibm/reference/fdlibm-5.3/e_sinh.c /home/max/proj/vfdlibm/reference/fdlibm-5.3/e_cosh.c`
   prints the two hashes `vfdlibm`'s `reference/fdlibm-5.3/SOURCES.md` lists for them.

### 12.3 The design

#### 12.3.1 The three expansions

Written in `VarkaMathPort`'s idiom; the comments give e_sinh.c's, e_cosh.c's and s_tanh.c's
lines. `ax` is `|x|` as the C's `fabs`, `fromBits(absBits)`, the sign bit cleared. Every word
is the C's `ix`, the high word of `|x|`, compared through `hiBelow` and `hiAtLeast` (L3). New
constants, each with its C words in a comment as the file's other constants have: `HX_ONE =
0x3ff00000` (`|x| < 1`), `HX_22 = 0x40360000` (`|x| < 22`), `HX_COSH_SMALL = 0x3fd62e43`
(e_cosh.c's `0.5*ln2`; exp's `HX_HALF_LN2` is `0x3fd62e42`, one word lower, and is not it),
`HX_TINY_55 = 0x3c800000` (`2^-55`), `OVERFLOW_WINDOW_BITS = 0x408633CE_8FB9F87DL` (the bits of
`710.4758600739439`, both C files' overflow threshold) and `SHUGE = 1.0e307` (e_sinh.c's
`shuge`). All are package-private `static final`: the words `int`, `OVERFLOW_WINDOW_BITS`
`long`, `SHUGE` `double`. `HX_TINY` (`0x3e300000`, `2^-28`), `HX_FILTER` (`0x40862E42`),
`HX_NON_FINITE`, `HX_HALF_LN2` (`0x3fd62e42`), `HX_TINY_EXPM1` (`0x3c900000`, `2^-54`),
`HALF_BITS`, `ONE`, `HUGE` and `TINY` exist on master and are reused. `Fault` gains `SPLIT_MOVED`.

    // e_sinh.c
    VarkaVectorIR sinh(VarkaVectorIR x, Fault fault) {
      // exp's laneType check, with "sinh" in the message
      int limit = fault == Fault.THRESHOLD_MOVED ? 0x40400000 : HX_22;       // 22 moved to 32
      int oneWord = fault == Fault.SPLIT_MOVED ? 0x40000000 : HX_ONE;        // 1 moved to 2
      long halfBits = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? HALF_BITS + 1 : HALF_BITS;
      VarkaVectorIR bits = bits(x);
      VarkaVectorIR absBits = absBits(bits);
      VarkaVectorIR ax = fromBits(absBits);
      // Lines 58-59: h = 0.5 with x's sign bit (exp's L5).
      VarkaVectorIR h = fromBits(new BitOp(BitOpKind.OR,
          new BitOp(BitOpKind.AND, bits, lit(Long.MIN_VALUE)), lit(halfBits)));
      // Line 64: t = expm1(fabs(x)), expm1's core (no early return holds below 22: 12.3.2).
      VarkaVectorIR t = expm1Core(ax, Fault.NONE);
      Cond belowOne = hiBelow(absBits, oneWord);
      // Lines 65-66 with one division: numerator t*t below 1 and t from 1, over t+one.
      VarkaVectorIR q = div(blend(belowOne, mul(t, t), t), add(t, lit(ONE)));
      VarkaVectorIR small = mul(h, blend(belowOne, sub(mul(lit(2.0), t), q), add(t, q)));
      // Lines 62-63: |x| < 2^-28 returns x.
      small = blend(hiBelow(absBits, HX_TINY), x, small);
      // Lines 70-77: one exp, over |x| below o_threshold's word and 0.5*|x| from it (L24 b).
      Cond belowFilter = hiBelow(absBits, HX_FILTER);
      VarkaVectorIR w = exp(blend(belowFilter, ax, mul(lit(0.5), ax)));
      VarkaVectorIR hw = mul(h, w);
      // Line 70 h*exp(|x|); lines 73-77 the window, t = h*w, t*w; line 81 x*shuge (L24 a).
      VarkaVectorIR large = blend(belowFilter, hw,
          blend(new Compare(CompareOp.LE, absBits, lit(OVERFLOW_WINDOW_BITS)), mul(hw, w),
              mul(x, lit(SHUGE))));
      // Line 56: x+x for a non-finite x.
      large = blend(hiAtLeast(absBits, HX_NON_FINITE), add(x, x), large);
      return blend(hiBelow(absBits, limit), small, large);
    }

    // e_cosh.c
    VarkaVectorIR cosh(VarkaVectorIR x, Fault fault) {
      int smallWord = fault == Fault.SPLIT_MOVED ? HX_ONE : HX_COSH_SMALL;   // vfdlibm's splitMoved
      double half = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(0.5) : 0.5;
      VarkaVectorIR bits = bits(x);
      VarkaVectorIR absBits = absBits(bits);
      VarkaVectorIR ax = fromBits(absBits);
      // Lines 62-66: t = expm1(fabs(x)), the whole function: its tiny return is the C's.
      VarkaVectorIR t = expm1(ax);
      VarkaVectorIR w1 = add(lit(ONE), t);
      Cond small = hiBelow(absBits, smallWord);
      // Lines 70-84: one exp, over |x| below o_threshold's word and half*|x| from it (L24 b).
      Cond belowFilter = hiBelow(absBits, HX_FILTER);
      VarkaVectorIR e = exp(blend(belowFilter, ax, mul(lit(half), ax)));
      VarkaVectorIR he = mul(lit(half), e);
      // One division: (t*t)/(w+w) in the small range, half/t up to 22.
      VarkaVectorIR q = div(blend(small, mul(t, t), lit(half)), blend(small, add(w1, w1), e));
      // Lines 76 and 79-84: half*exp(|x|), then t = half*w, t*w; line 88 huge*huge (L24 a).
      VarkaVectorIR r = blend(belowFilter, he, mul(he, e));
      r = blend(new Compare(CompareOp.GT, absBits, lit(OVERFLOW_WINDOW_BITS)),
          lit(HUGE * HUGE), r);
      // Line 72: half*t + half/t; the fault drops half/t (vfdlibm's cosh.dropHalfOverT).
      r = blend(hiBelow(absBits, HX_22),
          fault == Fault.DROP_CORRECTION ? he : add(he, q), r);
      // Lines 65-66: w below 2^-55, one + (t*t)/(w+w) above it.
      r = blend(small, blend(hiBelow(absBits, HX_TINY_55), w1, add(lit(ONE), q)), r);
      // Line 59: x*x for a non-finite x.
      return blend(hiAtLeast(absBits, HX_NON_FINITE), mul(x, x), r);
    }

    // s_tanh.c (357b5)
    VarkaVectorIR tanh(VarkaVectorIR x, Fault fault) {
      int limit = fault == Fault.THRESHOLD_MOVED ? 0x40300000 : HX_22;        // 22 to 16
      int oneWord = fault == Fault.SPLIT_MOVED ? 0x40000000 : HX_ONE;          // 1 to 2
      double twoNum = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(2.0) : 2.0;
      VarkaVectorIR bits = bits(x);
      VarkaVectorIR absBits = absBits(bits);
      VarkaVectorIR ax = fromBits(absBits);
      Cond negative = new Compare(CompareOp.LT, bits, lit(0L));
      Cond atLeastOne = hiAtLeast(absBits, oneWord);
      // Lines 71 and 74: expm1(two*fabs(x)) from 1, expm1(-two*fabs(x)) below it, as one
      // expm1 over the operand blend; -two*fabs(x) is (-2.0)*|x| (L23 a).
      VarkaVectorIR t = expm1Core(blend(atLeastOne, mul(lit(2.0), ax), mul(lit(-2.0), ax)),
          Fault.NONE);
      // Lines 72 and 75: z = one - two/(t+two), or z = -t/(t+two): one division (L23 b).
      VarkaVectorIR q = div(blend(atLeastOne, lit(twoNum), new IntNeg(Overflow.WRAP, t)),
          add(t, lit(2.0)));
      VarkaVectorIR z = blend(atLeastOne, sub(lit(ONE), q), q);
      // Line 79: from 22 up z = one - tiny, which is 1.0.
      z = blend(hiAtLeast(absBits, limit), lit(ONE - TINY), z);
      // Line 81: return (jx>=0)? z: -z.
      VarkaVectorIR result = blend(negative, new IntNeg(Overflow.WRAP, z), z);
      // Lines 68-69: |x| < 2^-55 returns x*(one+x).
      result = blend(hiBelow(absBits, HX_TINY_55), mul(x, add(lit(ONE), x)), result);
      // Lines 61-63, no division (row 791, 12.3.2): an infinity is the saturation and the
      // sign above, a NaN is its bits with the quiet bit set.
      VarkaVectorIR quieted = fromBits(new BitOp(BitOpKind.OR, bits, lit(QUIET_BIT)));
      return blend(new Compare(CompareOp.GT, absBits, lit(fromHiBits(HX_NON_FINITE))),
          quieted, result);
    }

Each has a public `sinh(x)`, `cosh(x)`, `tanh(x)` calling it with `Fault.NONE`, as `exp(x)`
does. The planted faults are `vfdlibm`'s own: `sinh.splitMoved`, `sinh.halfOneUlpOff`,
`sinh.thresholdMoved`; `cosh.splitMoved`, `cosh.halfOneUlpOff`, `cosh.dropHalfOverT`; and
`tanh.splitMoved` (1 to 2), `tanh.twoOneUlpOff` (line 72's numerator `two` one ulp up) and
`tanh.thresholdMoved` (22 to 16), three of the four #195 added to `vfdlibm`; its fourth,
`tanh.tinyMoved` (`2^-55` to `2^-28`), has no `Fault` here, since each Varka port plants three.
`VarkaMathPort` is restructured in one place. `expm1Core(x, fault)` is the present body of
`expm1(x, fault)` from its first statement through the blend under the comment "Line 189, k ==
0", returning that value; the statements under the comment "The early returns, lines 146-158
and 177-179" (four blends, which come after line 189's blend in the method) move out of it.
`expm1(x, fault)` becomes `VarkaVectorIR result = expm1Core(x, fault);`, then the `bits`,
`absBits`, `negative`, `big`, `filter`, `nonFinite` and `isTiny` it needs rebuilt the same way,
then those four blends over `result`, unchanged. The nodes are equal records, so `expm1`'s tree
is the same; the check is that every `VarkaMathPortSuite` test over `EXPM1` passes as before
(357b1, command 2).

**Nulls.** A null operand makes every condition unknown, so each blend takes its last arm, and
every chain above ends in a value computed from `x` (`mul(x, lit(SHUGE))`, `mul(he, e)`, `q`),
never in a literal alone: the rule `VarkaMathPort.blend`'s comment states. This is why `cosh`'s
overflow and `tanh`'s saturation are written as `GT` and `hiAtLeast` with the literal in the
`then` arm.

**Checked without a JVM.** `/home/max/varka-ops/m8-row-plans/scratch-357/hyperbolic_port_check.py`
holds the three trees, blend for blend, against e_sinh.c, e_cosh.c and s_tanh.c transcribed in
scalar Python, with Python's `exp` and `expm1` on both sides (so it checks branch selection,
operand blends, signs and the order of operations, not fdlibm's bits), over 305936 inputs: each C
threshold and the doubles 64 either side in both signs, NaNs, and 300000 draws. Its line:
`hyperbolic ports: 305936 inputs, mismatches sinh 0, cosh 0, tanh 0; core early returns on kept
lanes sinh 0, tanh 0 []`. The second count is 12.3.2's claim, checked on the same inputs.

#### 12.3.2 Why each lane is `StrictMath`'s bits

`StrictMath.sinh`, `cosh` and `tanh` on JDK 25 are fdlibm 5.3's C, each step one IEEE double
operation correctly rounded, with no fused multiply-add. Each port performs, in every lane, the
operations of the branch the C takes there, on the same operands in the same order; `vfdlibm`'s
L13 is the argument (H1: every mask is the C's compare on the same word, through L3; H2: the
operands, an operand blend picking the one the C's branch has; H3: every discarded operation is
total, since no integer division and no indexed load occurs; H4: a blend selects). Where the
text is not the C's, the claim rests on a lemma:

- **`h`, `0.5` with `x`'s sign**: exp's L5.
- **`expm1Core` for `sinh` and `tanh`.** `expm1(a)` is `expm1Core(a)` with four blends over it,
  under the conditions `|a| < 2^-54`, `|a| >= o_threshold`'s word, `a` non-finite, and `a <
  -56 ln 2` with `a + tiny < 0`. On a lane whose `t` the C keeps, none holds: `sinh` keeps `t`
  for `2^-28 <= |x| < 22`, so `a = |x|` is positive, finite, not tiny and below 22; `tanh` keeps
  it for `2^-55 <= |x| < 22`, so `a = 2|x|` lies in `[2, 44)` or `a = -2|x|` in `(-2, -2^-54]`,
  and `|a| >= 2^-54` because `2 * 2^-55` is `2^-54` exactly. A blend under a false condition
  returns its last arm (H4), so the value is the core's, which is `expm1(a)`. `vfdlibm`'s sinh
  section says the same of its own `Expm1.expm1Core`, and for `tanh` its L23 (a) proves it, with
  the hinge tests `TanhTest.noKeptLaneHasARareExpm1Argument` and `falseHingesAreCaught`; the
  Python check counts 0 such lanes.
- **The overflow window, L24 (a)**: the C's `ix < 0x408633CE || (ix == 0x408633ce && lx <=
  0x8fb9f87d)` is one signed compare of `|x|`'s 64 bits with `0x408633CE_8FB9F87D`.
- **One `exp` for two ranges, L24 (b)**: an operand blend, `|x|` below o_threshold's word and
  `0.5*|x|` (`half*fabs(x)`) from it, which the C's lines 70 and 75 (`sinh`) and 71, 76 and 82
  (`cosh`) pass to `exp`. `exp` is the whole `VarkaMathPort.exp`, `StrictMath.exp` in every lane
  (`VARKA-345.md` 10.2), so no exp core lemma is needed.
- **`tanh`'s operand blend and one division, L23 (a) and (b)**: #195 (357b4) proved them in
  `PROOFS.md`'s tanh section, "L23. tanh's two `expm1` calls as one, and its two forms as one
  division", with `vfdlibm`'s `Tanh`. The saturation and the sign are that section's bullets,
  not lemma parts: `one - tiny` is a constant, `1.0`, the double the C computes (Varka folds it
  when the tree is built), and the sign an exact negation of `z` under `jx < 0`, with the tiny
  lanes blended over it.
- **A NaN lane** keeps `x+x`, `x*x` (and, until row 791, `one/x +- one`) computed in the vector, not a call: as
  L22 (c), the payload is observed, not proven, and 357b0's L24 (c) records the observation for
  all three. `vfdlibm`'s `Tanh` finishes its non-finite lanes per lane with `StrictMath.tanh`
  (#195), so no `vfdlibm` test observes `one/x +- one` in the vector; 357b0's
  `l24NanLanesOfTheVectorForms` does, and the fixed vectors' eight NaN patterns hold it in
  Varka.
- **A host assumption (row 791).** `tanh`'s NaN lane is now fixed bits, `x | quiet bit`, where
  the vector used to compute `one/x +- one` on the host itself. It equals `StrictMath` wherever
  `1.0/NaN` returns the NaN quieted with its sign and payload (x86 SSE and AVX, AArch64 without
  default-NaN mode), the two hosts CI runs; a host that returns the canonical NaN would differ.
  `asin` and `acos` likewise assume `0.0/0.0` and `0.0*inf` give the same default NaN, which
  `VarkaMathPortSuite.invalidOperationsAgree` checks on the running host.
- **`tanh`'s non-finite lanes without a division (row 791, 17 December 2026).** The first
  expansion computed `recip = div(ONE, x)` for lines 61-63 and blended `recip + one` or `recip -
  one` over the lanes with `ix >= 0x7ff00000`: a second division in every vector. It is gone, and
  the lanes are answered as follows. *An infinity.* The C returns `one/x+one` for `jx >= 0` and
  `one/x-one` below: `one/+inf` is `+0`, and `+0+one` is `1`; `one/-inf` is `-0`, and `-0-one` is
  `-1`. The lane already holds those: `ix = 0x7ff00000` is at least the limit word `0x40360000`,
  so line 79's blend gives `z = one - tiny`, which is `1.0`, and line 81's blend negates it under
  `jx < 0`; the tiny blend (`ix < 0x3c800000`) does not take it. So the infinities need no
  blend of their own, and the faults that move the limit (`THRESHOLD_MOVED` to 16) keep them
  above it. *A NaN.* `one/x` has one NaN operand, `x`, and IEEE 754 returns it quieted, its sign
  and payload kept (x86 `divsd` and AArch64 `fdiv` both do, and `StrictMath.tanh` computes the
  same `one/x+one`); then `+-one` is an addition with one NaN operand, which returns it again. So
  the lane is `x`'s bits with the quiet bit `0x0008000000000000` set, an `OR` on the bits, blended
  over the lanes with `|bits| > 0x7ff0000000000000` (the NaNs alone: an infinity's bits equal the
  bound). It is the same observation as L24 (c) (a NaN's payload is the hardware's, not proven by
  the lemma), now held by Varka's fixed vectors alone: the infinities with their 64 neighbours
  each way are NaNs of both signs and payloads 1 to 64, signalling ones among them, and
  `VarkaMathPortSuite.fixedVectorsAnswerTheOracles` compares raw bits with `StrictMath.tanh`,
  `VFdlibm.tanh` and the blended arm. Nothing is kept back: no lane of `tanh` needs more than
  the one shared division.
- **`asin`'s and `acos`'s third division (row 791).** For `|x| > 1`, an infinity or a NaN, the
  C returns `(x-x)/(x-x)`; the port's `div(sub(x,x), sub(x,x))` was a third division in every
  vector, where `vfdlibm`'s `Asin` and `Acos` finish those lanes per lane with `StrictMath`. It
  is now `(x-x)*inf`, a multiplication by a literal `+infinity`, with the argument in
  `VarkaMathPort.asin`'s javadoc: `d = x-x` is `+0` for a finite `x`, the default NaN for an
  infinity and `x` quieted for a NaN; `0.0/0.0` and `0.0*inf` are both invalid operations with
  the host's default NaN, and in the other two classes the division's two operands are the same
  NaN and the multiplication's one, so each form returns that NaN quieted and no rule for two
  different NaN payloads is read. The division stays where it cannot go: `|x| < 1`'s `p/q` and
  the split range's `c` are the C's.

The cross-check: every lane of each Varka kernel equals `StrictMath.<fn>` and `VFdlibm.<fn>` by
raw bits on the same inputs (12.7), so a slip in either rendering shows before `StrictMath` is
consulted.

#### 12.3.3 Depth and size, predicted

Heights over a column, counted as `budgetWalk` counts (a column or a literal is 0, any other
node one more than its tallest child), from `exp`'s 36 and `expm1`'s 49 (`VARKA-345.md` 10.2,
10.3) and `expm1Core` at about 45: `sinh` about 56, `cosh` about 60, `tanh` about 60. Each is
predicted inside `(16, 64]`, so each fuses over a column under the port cap of 64 and declines to
the call over an operand a few levels deep. Distinct operations: about 150 to 170 each, two port
bodies (`sinh` and `cosh`) or one (`tanh`). Only the emitter settles both counts (12.8.1).

#### 12.3.4 Where the compiler picks the form

`VarkaMathCompiler`'s `Sinh`, `Cosh` and `Tanh` arms call a new `portOrCall(MathFn fn, ...)`,
written after `exp` in 358b's commit `72d51617694` and `88e8d1d2f9d`. It builds the port in
place of the per-lane call only where all of these hold, and the call otherwise:

1. the function's flag is on (`mathPortSinh`, `mathPortCosh`, `mathPortTanh`);
2. `VarkaMathPort.answersSparksCall(fn)` holds on this JVM: `SINH` and `COSH` on JDK feature
   version 25; `TANH` on JDK 25 with `os.arch` `aarch64`, where `Math.tanh` is fdlibm. It reads
   the running JVM (`Runtime.version().feature()`, `VarkaHostIsa.host().arch()`), so each compile
   chooses for the host that runs the kernel, and the planning compile and a task's compile on
   another host can differ in form, never in whether the entry fuses;
3. `sink.twoLaneMasksFallBack()` is false (the plan's reading: x86 at two 64-bit lanes, row
   636) and the options bake more than two 64-bit lanes (`lanesOverride` 0 or above 2);
4. `cse` is on, and the port with its operand fits the budgets by itself
   (`VarkaLoopEmitter.fitsBudgets` over a port built on a `VarkaMathPort.Table` of its own, so a
   port not taken leaves no literal).

Under item 2, `mathPortTanh` changes nothing on x86: there the kernel keeps `Math.tanh`, Spark's
bits, whatever the flag (owner question 2). Nothing new declines: every case keeps the call,
which fuses.

### 12.4 The parts

| part | repository, branch, base | what | counted lines | waits on | builder |
| :--- | :--- | :--- | ---: | :--- | :--- |
| 357b0 | `vfdlibm`, `varka-sinh-cosh-ranges`, `main` | `PROOFS.md` L24 and its hinge tests, no library code. *Merged as vecbricks/vfdlibm#197 (`b7a55b58bd6`).* | about 160 | nothing | Sonnet-class |
| 357b1 | Varka, `varka-357b1-ports`, master after #1847 | `VarkaMathPort.sinh`, `cosh`, `expm1Core`; `VarkaMathPortSuite`. *Merged as #1878 (`a0ae6bd0d07`).* | about 200 | #1847, 357b0 merged | Sonnet-class |
| 357b2 | Varka, `varka-357b2-flags`, master after 357b1 | `mathPortSinh`, `mathPortCosh`, the gate, `portOrCall`; the suites, coverage, matrix lists. *Merged as #1890 (`18db1cf5c6f`).* | about 450 | 357b1 | Sonnet-class |
| 357b3 | Varka, `varka-357b3-probe`, master after 357b1 | `VarkaHyperbolicPortBenchmark`, the probe, with a dry run. *Merged as #1889 (`2c25c3600c6`).* | about 570 | 357b1 (beside 357b2) | Sonnet-class |
| 357b4 | `vfdlibm`, `port-tanh`, `main` | **Merged** as vecbricks/vfdlibm#195 (28 November 2026): `Tanh` from `s_tanh.c`, its tests, four faults, benchmark, L23, the reference file | about 950 | nothing | Sonnet-class |
| release | `vfdlibm` | 0.3.2 with `tanh`, to Maven Central | none | 357b4, merged | the owner |
| 357b5 | Varka, `varka-357b5-tanh`, master after 357b2 and 357b3 | the oracle to 0.3.2, `VarkaMathPort.tanh`, `mathPortTanh`, the probe's `tanh`. *Merged as #1914 (`dd2f368cef7`).* | about 270 | 357b2, 357b3, the release (its one direct wait on `vfdlibm`) | Sonnet-class |
| 357b6 | Varka, `varka-357b6-runs`, master after 357b2, 357b3 and 715b | the EPYC runs for `sinh` and `cosh`, scored by 12.6 from the stack sweep's medians, and their defaults. *Merged as #2053 (`dd4fa29a0f9`).* | about 80 | 357b2, 357b3, 715b (`VARKA-715.md`) | the lead dispatches; Sonnet-class |
| 357b7 | Varka, `varka-357b7-work`, master after 357b5 and 357b6 | the same for `tanh`, on the Arm runner. *Built on `varka-357b7-work` (10 December 2026), PR #2063.* | about 40 | 357b5, 357b6 | the lead dispatches; Sonnet-class |

The counts are what `dev/varka_msg_check.py size` counts (hand-written source, text and data;
no results or generated file), each the sum of its sheet's steps; 357b0 and 357b4 are `vfdlibm`
changes, counted the same way. Every Varka part is under 900; vfdlibm's 357b4 came to about
950, under that repository's own rules. 357b2 and 357b3 touch no common source
file; each adds a line to 12.9 and to row 357's text, which the second to merge rebases. Every
Varka sheet follows `m8/BUILD_SHEETS.md` (its sections 1 to 8, the commit's `Generated-by:` line
and the stop at a local commit); the two `vfdlibm` sheets follow `vfdlibm`'s `AGENTS.md` and
stop at a local commit too.

### 12.5 The build sheets

Every `build/sbt` line runs as BUILD_SHEETS section 3 says, under the lock, with
`JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64`. A suite that reads a generated file runs after
`dev/varka_regen_generated.sh --all` (bare), never before.

#### 12.5.1 357b0 (`vfdlibm`): L24, the two ranges Varka blends

- **Title:** `[VFDLIBM] Prove sinh's and cosh's ranges from 22 up as blends, as Varka emits them`
  (with `[VFDLIBM-<n>]` if the lead files an issue first). **Branch:** `varka-sinh-cosh-ranges`
  from `vfdlibm` `main`, in a new worktree of `/home/max/proj/vfdlibm`. Paired with Varka 357b1.
- **B0.** Every command runs from the root of that `vfdlibm` worktree with
  `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64`. `grep -c '^### L23\.' PROOFS.md` prints `1`
  (tanh's, from #195) and `grep -c '^### L2[4-9]' PROOFS.md` prints `0` (if not, take the next
  free number, use it wherever this sheet says L24, and write it in a 357b0 bullet under 12.9,
  which 357b1's B0 reads), and `grep -n 'finished per lane by .StrictMath.sinh.' PROOFS.md` prints
  sinh's line saying its lanes from 22 up are finished per lane.

**Steps.**

1. `PROOFS.md`, after the tanh section (which ends with #195's L23): "### L24. sinh's and
   cosh's ranges from 22 up in the vector, as Varka emits them, and the three functions'
   non-finite lanes". Hypotheses: `x` any double; `ix` and `lx` the C's words of
   `|x|`. Statement and proof, three parts, written as L22 is:
   (a) *the window*: `ix < 0x408633CE || (ix == 0x408633ce && lx <= 0x8fb9f87d)` holds exactly
   when the bits of `|x|`, a signed 64-bit integer, are at most `0x408633CE_8FB9F87D`: those bits
   are `ix * 2^32 + lx` with `0 <= ix < 2^31` and `0 <= lx < 2^32`, so their order is the
   lexicographic order of `(ix, lx)`, and they are non-negative, so signed and unsigned order
   agree. Its false-hinge control: `lx` compared as a signed `int` (`0x8fb9f87d` is negative as
   one) changes the answer at `ix == 0x408633ce` for every `lx` below `2^31`.
   (b) *one exp*: lines 70 and 75 of e_sinh.c and 71, 76 and 82 of e_cosh.c pass `fabs(x)` below
   `0x40862E42` and `0.5*fabs(x)` (`half*fabs(x)`) from it; an operand blend under that mask
   passes each lane the C's argument (L13 H1, H2), and `exp`'s whole arm then answers
   `StrictMath.exp` of it.
   (c) *observed*: the non-finite lanes' `x+x` and `x*x` (sinh, cosh) and `one/x+one` and
   `one/x-one` (tanh, line 61-63's forms, which `Tanh` finishes per lane; Varka's is an integer
   OR of the quiet bit since row 791, 12.3.2) keep the NaN's payload and sign as `StrictMath` does, by the evidence pattern of
   L22 (c); Varka's fixed vectors hold its eight NaN patterns.
   **Encoding.** None, as L22.
2. `ProofsTest`: `l24WindowIsOneCompare` (the C's two-word test against the one compare on the
   64 doubles each side of `0x408633CE_8FB9F87D`, of `0x408633CE_00000000` and of
   `0x408633CF_00000000`, both signs), `l24FalseWindowHingeIsCaught` (the signed-`lx` form
   disagrees on at least one of those inputs), and `l24NanLanesOfTheVectorForms` (`x.add(x)`,
   `x.mul(x)`, and `ONE / x + ONE`, or `ONE / x - ONE` on a lane whose sign bit is set (C's
   `jx < 0`), in the vector, over the eight NaN bit
   patterns `0x7ff8000000000000L`, `0xfff8000000000000L`,
   `0x7ff8000000000001L`, `0xfff800000000beefL`, `0x7ff0000000000001L`, `0xfff0000000000001L`,
   `0x7fffffffffffffffL` and `0xffffffffffffffffL`, at every width the harness's `VectorWidth`
   runs, against `StrictMath.sinh`, `StrictMath.cosh` and `StrictMath.tanh` by raw bits).
3. The cosh, sinh and tanh sections each gain one sentence pointing at L24 "for Varka's form".

**Commands.** `mvn -q test -Dtest=ProofsTest` passes; then `mvn -B verify` passes. The builder
stops at the local commit and reports; the lead opens and merges the pull request. **Done when**
merged on `vfdlibm` `main`. **Not here:** no change to `Sinh.java`, `Cosh.java` or
`Tanh.java`, no release.

#### 12.5.2 357b1: the `sinh` and `cosh` expansions

- **Title:** `[VARKA-357] Write sinh and cosh as their exact fdlibm ports in IR`.
  **Branch:** `varka-357b1-ports`, from master after #1847 and 357b0 merged. Size about 200.
- **B0.** 12.2's admission check, lines 1 to 4, and `grep -c '^### L24' /home/max/proj/vfdlibm/PROOFS.md` on
  `vfdlibm`'s `main` prints `1`. Before the first edit, `grep -c '^  @Test$'` on
  `sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaMathPortSuite.java`
  prints the count the suite runs (11 on master `b1c2f2e943b`); note it. The oracle jar has the
  two arms the suite reaches by reflection: `git -C /home/max/proj/vfdlibm grep -c 'static
  DoubleVector sinh(\|static DoubleVector coshSlice(' v0.2.0 -- src/main` prints a line for
  `Cosh.java`, `Sinh.java` and `VFdlibm.java`. If 357b0 recorded a lemma number other than
  L24, grep for that number here and write it wherever this sheet says L24.

**Steps.**

1. `VarkaMathPort.java` (catalyst main, `codegen/varka/`): the header comment names e_sinh.c and
   e_cosh.c and quotes, beside the 2004 notice it has, the 1993 notice those two files carry
   (copy it from `/home/max/proj/vfdlibm/reference/fdlibm-5.3/e_sinh.c`). The class Javadoc's
   last paragraph adds that `sinh` and `cosh` follow e_sinh.c and e_cosh.c over `expm1` and `exp`.
2. `Fault`: `SPLIT_MOVED`, with the Javadoc "`vfdlibm`'s `splitMoved` of each function: the
   split between two forms moved to the next binade's word". Extend the enum's Javadoc with
   `Sinh`'s and `Cosh`'s faults by name, as 12.3.1 maps them.
3. The constants of 12.3.1, after `expm1`'s constants block, under a section comment
   `// sinh and cosh, from e_sinh.c and e_cosh.c`.
4. Split `expm1` (12.3.1, last paragraph). `expm1Core` is package-private, with the Javadoc
   "s_expm1.c's common path: every form of `k` blended, without the early returns of lines
   146-158 and 177-179, which `expm1` blends over it. A caller whose lanes take none of those
   returns reads `expm1`'s value here (`VARKA-357.md` 12.3.2)."
5. `sinh` and `cosh`, public and package-private as 12.3.1 writes them, after `log10`, each with
   a Javadoc in the form of `exp`'s: what it follows, the lemmas (L5, L13, L24, and for `sinh`
   12.3.2's core argument), and the null rule.
6. `VarkaMathPortSuite.java` (catalyst test, `codegen/varka/`):
   - `constantsMatchTheirWords`: `SHUGE` to `0x7fac7b1f_3cac7433L`, and
     `assertEquals(VarkaMathPort.OVERFLOW_WINDOW_BITS, Double.doubleToRawLongBits(710.4758600739439))`.
   - two fixed-vector builders in the form of `expm1FixedVectors`, each opening with its
     `double ln2 = Math.log(2.0);`:
     `sinhFixedVectors()` = `fixedVectors(fromHi(HX_TINY), fromHi(HX_22), fromHi(0x40400000),
     fromHi(0x40000000), fromHi(HX_FILTER), Double.longBitsToDouble(OVERFLOW_WINDOW_BITS),
     ln2 / 2, 3 * ln2 / 2, 39 * ln2 / 2)` and `coshFixedVectors()` = `fixedVectors(fromHi(HX_TINY_55),
     fromHi(HX_TINY_EXPM1), fromHi(HX_COSH_SMALL), fromHi(HX_HALF_LN2), fromHi(HX_22),
     fromHi(HX_FILTER), Double.longBitsToDouble(OVERFLOW_WINDOW_BITS), 1.5 * ln2)`, each with a
     Javadoc naming the C's lines (`1.0` and the special values are in `fixedVectors` already).
   - two `Fn`s: `SINH = new Fn("sinh", (p, f) -> p.sinh(X, f), StrictMath::sinh, VFdlibm::sinh,
     blendedArm("Sinh", "sinh"), sinhFixedVectors(), -711, 711, List.of(SPLIT_MOVED,
     CONSTANT_OFF_BY_ONE_ULP, THRESHOLD_MOVED))` and `COSH` the same with `StrictMath::cosh`,
     `VFdlibm::cosh`, `blendedArm("Cosh", "coshSlice")`, `coshFixedVectors()`, `-711, 711` and
     `List.of(SPLIT_MOVED, CONSTANT_OFF_BY_ONE_ULP, DROP_CORRECTION)`. Add to `Fn`'s Javadoc:
     "`sinh`'s library arm is `Sinh.sinh`, its only arm, and `cosh`'s `Cosh.coshSlice`, the arm
     that computes the small range in the vector." Both join `FUNCTIONS` after `LOG10`.
   No new test method: every test over `FUNCTIONS` now runs the two (the differential, the
   fixed vectors, the depth within the port cap, the decline without a byte budget, the
   reference evaluator, the planted faults).
7. The plan: a bullet under 12.9's text, "357b1 (<date>, built on `varka-357b1-ports`, PR #<n>
   open): ...", the date written as `28 November 2026` is, and `#<n>` left as written for the
   lead to fill (`sql/varka/plans/README.md`, a build sheet's rule 3); and the dated
   entry at the front of row 357's parenthesis in `m8/PLAN.md` ("*<date>*: 357b1 built on
   `varka-357b1-ports`: `sinh` and `cosh` as fdlibm ports in IR, no SQL path yet").

**Lists this part touches.** `sql/varka/ADDING_AN_EXPRESSION.md` "What a port touches": none
of its rows (no compiler arm, no node, no coverage row). No new IR record, so no suite that walks
every node type changes (`git grep -l -E 'getPermittedSubclasses|a node type was added'
sql/catalyst/src/test` lists them; none is edited). No generated file moves: no SQL shape
reaches the ports.

**Commands.**

1. `catalyst/Test/compile`.
2. `catalyst/testOnly *VarkaMathPortSuite`: `Failed 0, Errors 0`, and the number of tests the
   JUnit summary reports equals B0's grep count (the suite's tests are plain `@Test` methods, and
   this part adds none). The depth test passing means both depths lie in `(16, 64]`.
3. The planted check, once, then `git checkout -- <file>`: in `sinh`, write `mul(lit(0.5), ax)`
   as `ax`; the sampled differential must fail naming `sinh`. Record the mismatch count in
   12.9's 357b1 bullet.
4. `git diff --exit-code -- sql/varka/*.json docs/sql-varka.md` exits 0. Then BUILD_SHEETS
   section 6 and `dev/varka_ops/pre-pr-slot.sh <worktree>`.

**When a function does not come out as planned.** (1) The depth test fails for one function
with a depth above 64, or a kernel of it does not emit at the default budgets (the differential
or the fixed vectors throw, naming a budget): take that function's `Fn` out of `FUNCTIONS`, keep its expansion, and
record its depth and the message in 12.9, and commit the part with the other function alone;
the lead then plans the slimmer form (an exp core) as a part of its own and revises 357b2 and
357b3 for the function that is left, before they start. (2) The differential fails only on NaN lanes: stop and report (L24 (c) is
observed, and a host that disagrees is a finding for `vfdlibm`).

**Done when** merged with a green Build; `VarkaMathPortSuite` holds `sinh` and `cosh` to three
oracles. **Not here:** no flag, no compiler arm, no benchmark, no `tanh`.

#### 12.5.3 357b2: `mathPortSinh` and `mathPortCosh`

- **Title:** `[VARKA-357] Let sinh and cosh take their fdlibm ports behind one flag each`.
  **Branch:** `varka-357b2-flags`, from master after 357b1. Size about 450.
- **B0.** `grep -c 'public VarkaVectorIR sinh(VarkaVectorIR x)'` on `VarkaMathPort.java` prints
  `1`; `git grep -c 'mathPort' -- sql/catalyst/src` prints nothing; `grep -n 'chainCapLongBits)'`
  on `VarkaEmitOptions.java` prints the record header's last component (the line ending
  `int chainCapLongBits) {`). Before the first edit, read `grep -c '^  @Test$'` on
  `VarkaMathCompilerSuite.java`, `VarkaMathExactSuite.java` and `VarkaMathPortSuite.java` (8, 5
  and 11 after #1847 and 357b1); note them.

**Steps** (the model for each is the named file in commit `72d51617694`, or `88e8d1d2f9d`):

1. `VarkaEmitOptions.java` (catalyst main): two boolean components after `chainCapLongBits`,
   `mathPortSinh` and `mathPortCosh`, at the six places of `ADDING_AN_OPTION.md` step 1
   (Javadoc, header, `DEFAULTS` with `false, false` appended, `toBuilder`, `Builder`,
   `withMathPortSinh` and `withMathPortCosh`). The Javadoc of each, as `mathPortExp`'s in
   `72d51617694`, names e_sinh.c (e_cosh.c), says both forms are `Math.sinh`'s bits where the
   compiler builds the port, that the compiler keeps the call as 12.3.4 lists, and "one flag per
   built port (the owner, 22 November 2026)".
2. `VarkaEmitOption.java`: two `Flag`s at the end of `TABLE`, after `chainCapLongBits`:
   `new Flag("mathPortSinh", Reason.MACHINE, false, VarkaEmitOptions::mathPortSinh,
   Builder::mathPortSinh, new FlagTag("portSinh", true), Subject.DEFAULTS,
   Optional.of(MathUnary.class))` and `mathPortCosh` with the tag `portCosh`, under one comment
   in the form of `mathPortExp`'s; import `VarkaVectorIR.MathUnary`.
3. `DeclineSink.java` (catalyst main, `codegen/`): the field `options`, `options()` and
   `twoLaneMasksFallBack()` with `72d51617694`'s Javadoc, the class Javadoc's sentence on what
   the sink carries. `VarkaAdmission.java`: `72d51617694`'s two comment edits, naming the
   hyperbolic functions where it names `exp`.
4. `VarkaMathPort.java`: import `VarkaVectorIR.MathFn`; `public VarkaVectorIR of(MathFn fn,
   VarkaVectorIR x)` (`SINH` and `COSH` to `sinh` and `cosh`, any other member an
   `IllegalArgumentException` through `VarkaErrors.illegalArgument`); and the gate:

        /** The JDK feature version these ports were compared with Spark's methods on. */
        static final int PORTS_EXACT_ON_JDK = 25;

        /**
         * Whether the port of fn answers the bits of the method Spark's code calls on a JVM of
         * feature version jdk on os.arch arch: sinh and cosh on JDK 25, where Math delegates to
         * StrictMath (on JDK 26 Math.sinh has its own x86 routine); m8/PLAN.md 2.7.1 keeps every
         * port off any other version. VARKA-357.md 12.3.4.
         */
        static boolean answersSparksCall(MathFn fn, int jdk, String arch) {
          return switch (fn) {
            case SINH, COSH -> jdk == PORTS_EXACT_ON_JDK;
            default -> false;
          };
        }

        /** {@link #answersSparksCall(MathFn, int, String)} for the running JVM. */
        public static boolean answersSparksCall(MathFn fn) {
          return answersSparksCall(fn, Runtime.version().feature(), VarkaHostIsa.host().arch());
        }
5. `VarkaMathCompiler.java`: the arms `Sinh` and `Cosh` call `portOrCall(MathFn.SINH, ...)` and
   `portOrCall(MathFn.COSH, ...)` (`Tanh` keeps `call` until 357b5); `portOrCall` as 12.3.4 and
   `72d51617694`'s `exp` with `88e8d1d2f9d`'s `bakesTwoLongLanes`, its Javadoc the four cases;
   a private `flagged(MathFn, VarkaEmitOptions)` (`SINH` reads `mathPortSinh()`, `COSH`
   `mathPortCosh()`, any other member `false`); the class Javadoc's sentence on the three
   functions adds "`sinh` and `cosh` take their fdlibm ports under their flags".
6. `VarkaMatrixRuns.java` (catalyst test): `C2_OPTIONS` gains `"mathPortSinh"` and
   `"mathPortCosh"`, `COMPILED_NODE_KINDS` gains `VarkaVectorIR.MathUnary.class`, both comments
   extended as in `72d51617694`. `VarkaMatrixSuite.scala`: two `changesC2` lines, after
   `uncountedMainLoop`'s.
7. `VarkaEmitOptionSuite.scala`: the `readOnlyBy` list and the `Reason.MACHINE` loop gain the
   two names; `VarkaMatrixRuns.configurations()` filtered on `"mathPort"` is
   `Seq("mathPortSinh=true", "mathPortCosh=true")`; `DEFAULTS` has both off and
   `withMathPortSinh(true).canonical()` ends with `|portSinh)`.
8. `VarkaMathPortSuite.java`: a test `answersSparksCallIsTheGate` of the three-argument gate
   with planted values only: `SINH` and `COSH` true at `(25, "amd64")` and `(25, "aarch64")`,
   false at `(26, "amd64")` and `(21, "aarch64")`; `TANH` false at all four (357b5 changes two).
   No other test names a JDK number or an architecture.
9. `VarkaMathCompilerSuite.java` (catalyst test, `codegen/`), in the form of `72d51617694`'s and
   `88e8d1d2f9d`'s four tests, with the helpers those commits add to the suite (`portBase()`,
   `compiled(sql, options, admission)`, `assertCall`), none of which master has; each test over
   `sinh(x)` and `cosh(x)`:
   `portFlagSelectsTheForm` (under its flag the root holds a `ReinterpretLane` exactly when
   `VarkaMathPort.answersSparksCall(fn)` holds, and without it the root is the `MathUnary`
   call; each flag builds only its own function's port); `portKeepsTheCallWhereItBoxes`
   (`new VarkaAdmission(Set.of(), true)`, and `lanesOverride` 2); `portOverTheBudgetsKeepsTheCall`
   (`maxChainDepth` 16, `methodByteBudget` 0, `cse` false, each with no port literal left);
   `tanhIgnoresTheSinhAndCoshFlags`. A test whose assertion needs the gate true starts with
   `assumeTrue(VarkaMathPort.answersSparksCall(fn), "<fn>'s port is not exact on this JVM")`.
10. `VarkaMathExactSuite.java`: `72d51617694`'s `portOptions()` (with both flags on),
    `compiledPort`, `holdsPort` and `ports()` over `sinh(x)`, `cosh(x)` and `sinh(x) * 2.0D +
    1.0D`, against `Math.sinh` and `Math.cosh` as Spark's code, `Domain.HYPER`, `ports()`
    holding only the cells whose function's gate holds on this JVM; the tests
    `portSampledDifferential` and `portFixedVectors`, each starting with
    `assumeTrue(!ports().isEmpty(), "no port is exact on this JVM")`. `fixedVectorFailures` takes the options, as `72d51617694` changes it.
11. `VarkaCoverageSuite.scala` (catalyst test): the `sinh(x)` and `cosh(x)` rows of "Math
    functions" (as #1847 wrote them) gain `portArm = true` and the note's suffix "; under
    mathPortSinh, e_sinh.c's sequence as IR nodes, the same bits on JDK 25" (`cosh`: `mathPortCosh`,
    e_cosh.c). The test `72d51617694` adds, "a math row names a port arm exactly when its port
    flag builds the port", with `VarkaEmitOptions.DEFAULTS.withMathPortSinh(true)
    .withMathPortCosh(true)`, starting with `assume` on both gates.
12. Run `dev/varka_regen_generated.sh --all` (bare). Expected diff: `coverage.json` and the
    generated support table of `docs/sql-varka.md` move in the two rows' `note` and `math_form`
    only; `emitted_bytes.json`, `width_audit.json` and the census do not move.
13. The plan: 12.9's line and row 357's dated entry.

**Lists this part touches, and those it leaves.** `ADDING_AN_OPTION.md` step 5: `C2_OPTIONS`
yes (the port's int lanes add the half-width int species and its blends are masks, as
`72d51617694` says); `FULL` in `VarkaTestReach.java`: no (only the compiler reads the flags);
`pairGroups` in `VarkaEmittedBytesSuite.scala`: no; `sql/varka/matrix/skips.tsv`: no line is
expected, since every configuration that refuses the port keeps the call (if the pull request's
matrix fails a test under `mathPortSinh=true`, stop and report). Never add the flags to
`streamOptions` in `VarkaIrFuzzSuite`. `ADDING_AN_EXPRESSION.md` "What a port touches": the
family's compiler, `VarkaCoverageSuite`, the plan and row: yes; `VarkaExpressionCompilerSuite.scala`
and `census_curated.txt`: stay (nothing fuses or declines anew); `VarkaVectorIR`,
`VarkaVectorWalk`, `VarkaReference`, `VarkaIrGrammar`, `sql/varka/proofs/`: stay (no node, no
bound). **The prose that lists what fuses** stays: the paragraph "Math functions are exact by
default" of `docs/sql-varka.md` and `VarkaFamily.MATH`'s description, as #1847 left them, since
an emit option is no user setting (`ADDING_AN_OPTION.md` step 7) and no function's fusing
changes; check with `git diff --exit-code origin/master -- docs/sql-varka.md` outside the
generated block (`dev/varka_msg_check.py size` counts only the prose). Step 8 of
`ADDING_AN_OPTION.md`: `git grep -n -i roundToOddByShifts` and `git grep -n -i mathPortSinh`,
every hit of the first matched by the second or on that step's list.

**Commands.**

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `catalyst/testOnly *VarkaEmitOptionSuite *VarkaShapeCacheSuite *VarkaMatrixSuite`.
3. `catalyst/testOnly *VarkaMathCompilerSuite *VarkaMathExactSuite *VarkaMathPortSuite`:
   `Failed 0, Errors 0`; the counts are B0's plus 4, plus 2 and plus 1. On this x86 JDK 25
   laptop no test is reported cancelled; a cancelled one names the gate and is a stop here.
4. The planted check, once, reverted: in `portOrCall`, build `VarkaMathPort.of(MathFn.COSH, v)`
   for `SINH`; `portSampledDifferential` must fail naming `sinh(x)`.
5. Step 12's regeneration, then `catalyst/testOnly *VarkaCoverageSuite`, then
   `dev/varka_matrix.sh --config mathPortSinh=true --config mathPortCosh=true --suites
   VarkaMathCompilerSuite,VarkaMathExactSuite,VarkaCoverageHarnessSuite,VarkaCoverageDifferentialSuite`,
   then BUILD_SHEETS section 6 and `dev/varka_ops/pre-pr-slot.sh <worktree>`.

**Done when** merged with a green Build and a green option matrix (its two new configurations
included). **Not here:** no default turned on (357b6), no `tanh` port.

#### 12.5.4 357b3: the probe, `VarkaHyperbolicPortBenchmark`

- **Title:** `[VARKA-357] Time sinh and cosh as ports against their per-lane calls`.
  **Branch:** `varka-357b3-probe`, from master after 357b1. Size about 570.
- **B0.** `git ls-files | grep -c VarkaHyperbolicPortBenchmark` prints `0`;
  `grep -c 'public VarkaVectorIR cosh(VarkaVectorIR x)'` on `VarkaMathPort.java` prints `1`.

**Steps.**

1. New file `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaHyperbolicPortBenchmark.java`
   (catalyst test, beside `VarkaMathPortBenchmark.java`; the class name ends in `Benchmark`, as
   `benchmark.yml` requires to find it), built from `VarkaMathPortBenchmark.java` section for
   section (licence header, `VarkaBenchmarkBase`, the equal-width check, the inline flag check,
   the vfdlibm jar check, the allocation and tier notes, the dry run). What differs:
   - `enum Fn { SINH, COSH }` (357b5 adds `TANH`); one loop method per function and arm.
   - Four arms a table, in this order: `Math.<fn>, one call per row` (Spark's call, the base
     of `Relative`); `vfdlibm <VFDLIBM_VERSION> VFdlibm.<fn>, one call per vector`;
     `Varka kernel, the per-lane call` (`new MathUnary(MathFn.SINH, X)` emitted as the port
     kernel is); `Varka kernel, the port inline` (`new VarkaMathPort(table).of(fn, X)`).
   - The inputs, three classes as there: `ordinary x in [-10, 10)` (the math baseline's `x`),
     `one row in 64 special`, `every row special`; a special value is one of eight kinds: tiny
     below `2^-55`, from 22 to `0x1p9`, the window from o_threshold's word to
     `710.4758600739439`, past it to `1e300`, NaNs of several payloads, `+inf`, `-inf`, a zero.
   - The bit check before timing: the `Math` per-row loop and the per-lane call kernel agree;
     `StrictMath.<fn>` per row (computed once, untimed), `vfdlibm` and the port kernel agree;
     any difference fails the run. Then a note per table: how many rows the two groups differ
     on (0 is the expected reading for `sinh` and `cosh` on JDK 25), a reading and no failure.
   - The Javadoc's dispatch commands are 12.5.7's.
2. The plan: 12.9's line and row 357's entry.

**Commands.** `catalyst/Test/compile`; the dry run, `flock "$VARKA_HEAVY_LOCK" build/sbt
"project catalyst" 'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' "Test/runMain
org.apache.spark.sql.VarkaHyperbolicPortBenchmark"` prints the bit check passing for both
functions; then BUILD_SHEETS section 6 and `pre-pr-slot.sh`. **Planted check**, once, reverted:
make the port arm build `cosh` for `SINH`; the dry run must fail at the bit check.

**Done when** merged with a green Build. **Not here:** no dispatch, no results file.

#### 12.5.5 357b4 (`vfdlibm`): `Tanh`, merged as vecbricks/vfdlibm#195

**Merged** on `vfdlibm` `main` on 28 November 2026 as #195, "[VFDLIBM-162] Port tanh from fdlibm
5.3, bit for bit with StrictMath" (commit `7f0cf7f`), from branch `port-tanh`, not the
`varka-tanh-port` this sheet first named. This sheet is now the record of what was built; where
#195 went otherwise than the first sheet, the text below is #195's and says what the sheet had.
Its pull request says it pairs with 357b5 and that `Math.tanh` is this port's bits only on
aarch64 (on x86 it may be a HotSpot stub).

**What it built.**

1. **The reference file** `reference/fdlibm-5.3/s_tanh.c`, byte for byte, SHA-256
   `fcf39a7e30393ac4cae5c631c60b4fb4273f4461f3fce3af03713a2b1469f286` (1987 bytes, stamp
   `s_tanh.c 1.3 95/01/18`), with its row, hash line and 1993 notice in `SOURCES.md`. This plan
   and #195 fetched it from `https://netlib.org/fdlibm/s_tanh.c` on 28 November 2026; the owner
   approved keeping that fetch the same day. Every later part reads the committed file in
   `vfdlibm`'s `reference/fdlibm-5.3/s_tanh.c`, never netlib.
2. **`Tanh.java`**, from s_tanh.c in `Sinh.java`'s form: one arm, the finish. Every finite lane is
   computed in the vector in the C's order: one `Expm1.expm1Core` call over the operand blend
   that line 70's test picks, one division shared by the two forms (numerator `two` or `-t`,
   denominator `t+two`, then `one - q` from 1 on), line 79's constant `SATURATED` (`one - tiny`,
   `1.0`) from 22 up, line 81's sign as a negation under `jx < 0`, the tiny lanes' `x*(one+x)`
   blended over it. *Otherwise than the first sheet*, which had every lane in the vector: the
   infinities and NaNs (lines 61-63) are finished per lane by `StrictMath.tanh`, so no kept lane
   is a NaN made in the vector. Its entry is `static DoubleVector tanh(DoubleVector x,
   VectorMask<Double> live)`, which 357b5's `blendedArm("Tanh", "tanh")` reaches by reflection.
   `VFdlibm.tanh(x)` and `tanh(x, live)` beside `sinh`'s pair.
3. **Four planted faults** (the first sheet had three, with other meanings), each read once into
   a constant and sized on `2^22` draws in the Javadoc: `tanh.splitMoved` (the split at 1 moved
   to 2), `tanh.tinyMoved` (`2^-55` to `2^-28`), `tanh.thresholdMoved` (22 to 16) and
   `tanh.twoOneUlpOff` (line 72's numerator `two` one ulp up), each with its `CATCHERS` entry and
   `pom.xml` execution. 12.3.1's Varka `tanh` plants the three that are not `tinyMoved`.
4. **`PROOFS.md`'s tanh section** with **L23**, "tanh's two `expm1` calls as one, and its two
   forms as one division" (the first sheet called it L24, in five parts): (a) `t =
   Expm1.expm1Core(a)` is the C's `t` on every kept lane, because `a` (`two*|x|` from 1 on,
   `(-two)*|x|` below) is a lane `Expm1.expm1Rare` leaves clear, by its hinges T1 to T3 (the
   tiny word, the split, the limit); (b) the one division is the C's `z`. It instantiates L13 and
   rests on expm1's L10 and L11. The saturation and the sign are the section's bullets; no NaN
   part is needed, since the non-finite lanes are finished per lane (Varka's own vector forms
   of them are 357b0's L24 (c)). The hinge tests are in `TanhTest`, not `ProofsTest`:
   `noKeptLaneHasARareExpm1Argument`, `falseHingesAreCaught` and
   `coreIsStrictMathOnTheKeptArguments`.
5. **`TanhTest`, 53 tests**, against `StrictMath.tanh` by raw bits at every width and
   `SPECIES_MAX`, masked and not, over the thresholds of lines 61, 67, 68 and 70 and their
   neighbours, sampled bit patterns, dense draws, magnitudes and every subset of lanes rare;
   `scalarTranscriptionIsStrictMath` over `cTanh` and, in a JVM per JIT mode,
   `scalarTranscriptionIsStrictMathInEveryJitMode` (in place of the first sheet's
   `nanLanesAreStrictMathInEveryJitMode`).
6. **`TanhBenchmark`** (`scalarStrictMath`, `finish256`, `finish512`, `finishPreferred`,
   `finishMax`; `common` and `mixed` inputs), passing `bench/alloc-check.py`; no results file.
7. **The hand-kept lists**: `AsmProbe` and `AsmTest`, `dev/jar-check.sh`, `Fuzz`, `Sweep`,
   `Nightly`, `NightlyTest`, `dev/nightly.sh`, `PlantedFaultTest`, `pom.xml`, `CHANGELOG.md`,
   `README.md`, `PLAN.md` and `SKILLS.md`. *Not in #195*: `tanh` in `nightly.yml`'s `all`
   (a fourteenth function passes the matrix's 256-job cap; a later `vfdlibm` pull request adds
   it) and a hard-case file.

**Verified** by #195: `mvn -B verify` on JDK 25.0.5 with every fault execution,
`dev/jar-check.sh`, `bench/alloc-check.py` at this host's flags and as an AVX2 host. **Not
here:** the release, which is the owner's: `vfdlibm` 0.3.2 with `tanh` (its `pom.xml` reads
`0.3.2-SNAPSHOT`), the one thing 357b5 now waits on from `vfdlibm`.

#### 12.5.6 357b5: the `tanh` port and `mathPortTanh`

- **Title:** `[VARKA-357] Write tanh as its fdlibm port, the default call kept on x86`.
  **Branch:** `varka-357b5-tanh`, from master after 357b2, 357b3 and the release. Size about 270.
  From `vfdlibm` it now waits on the 0.3.2 release alone, which the owner cuts: `Tanh` is on
  `main` since #195 (357b4), and 357b0 comes in through 357b1.
- **B0.** The release: `curl -sSf -o /dev/null https://repo1.maven.org/maven2/io/github/vecbricks/vfdlibm/0.3.2/vfdlibm-0.3.2.pom`
  exits 0 (if the release has another number, use it throughout). The reflective arms exist in
  it: after `git -C /home/max/proj/vfdlibm fetch -q --tags origin`, `git -C /home/max/proj/vfdlibm grep -c 'static DoubleVector expBlended(\|static DoubleVector expm1Blended(\|static DoubleVector logBlended(\|static DoubleVector log10Blended(\|static DoubleVector coshSlice(\|static DoubleVector tanh(' v0.3.2 -- src/main`
  prints a line for each of `Exp.java`, `Expm1.java`, `Log.java`, `Log10.java`, `Cosh.java` and
  `Tanh.java` (and `VFdlibm.java`). `grep -c mathPortSinh` on `VarkaEmitOptions.java` prints a
  number above 0.

**Steps.**

1. `sql/catalyst/pom.xml`: `vfdlibm` `0.2.0` to `0.3.2` (or `0.3.1` to `0.3.2`, where row 358's
   part 358f2 moved it first; `VARKA-358.md` 12.5.3, added 29 November 2026).
   `VarkaMathPortBenchmark.java`: `VFDLIBM_VERSION` and the Javadoc's `vfdlibm 0.2.0` (or
   `0.3.1`) to `0.3.2`; its committed results files
   stay as they are, named for 0.2.0 (a later run's labels name 0.3.2). The probe's
   `VFDLIBM_VERSION` the same.
2. `VarkaMathPort.java`: the header names s_tanh.c; `tanh` of 12.3.1, its public `tanh(x)`,
   `IntNeg` and `Overflow` imported; `of` maps `TANH`; `answersSparksCall`'s switch gains
   `case TANH -> jdk == PORTS_EXACT_ON_JDK && VarkaHostIsa.AARCH64.equals(arch);` with the
   Javadoc's sentence "tanh on aarch64 only, where `Math.tanh` is fdlibm; on x86 it is Intel's
   stub, and the port is no answer of Spark's there".
3. `VarkaMathPortSuite.java`: `tanhFixedVectors()` = `fixedVectors(fromHi(HX_TINY_55),
   2.0, 16.0, fromHi(HX_22), ln2 / 4, 3 * ln2 / 4, 39 * ln2 / 4, 111 * ln2 / 4, 113 * ln2 / 4)`
   (s_tanh.c's words, the faults' words, and the `x` whose `2x` is at expm1's edges of `k`);
   `TANH = new Fn("tanh", (p, f) -> p.tanh(X, f), StrictMath::tanh, VFdlibm::tanh,
   blendedArm("Tanh", "tanh"), tanhFixedVectors(), -23, 23, List.of(SPLIT_MOVED,
   CONSTANT_OFF_BY_ONE_ULP, THRESHOLD_MOVED))` in `FUNCTIONS`; `answersSparksCallIsTheGate`'s
   `TANH` lines: true at `(25, "aarch64")`, false at the other three. Its oracle is `StrictMath`
   on every host: the port is fdlibm's bits everywhere.
4. The flag `mathPortTanh`, at 357b2's steps 1, 2, 6 and 7 (tag `portTanh`), `flagged`'s
   `TANH` case, and `Tanh`'s arm to `portOrCall(MathFn.TANH, ...)`.
5. `VarkaMathCompilerSuite.java`: `tanh(x)` joins `portFlagSelectsTheForm`, whose expectation is
   the gate already, so on this x86 laptop it asserts that `mathPortTanh` keeps the call;
   `tanhIgnoresTheSinhAndCoshFlags` becomes "each flag builds only its own function's port".
6. `VarkaMathExactSuite.java`: `tanh(x)` joins `ports()` against `Math.tanh`; `ports()` keeps it
   only where its gate holds, so on x86 the port tests run `sinh` and `cosh` alone and on
   aarch64 all three. And a new test, `tanhPortIsNotSparksOnX86`, derived and not hard-coded:
   where `VarkaHostIsa.host().x86()` holds, the port's tree built directly (`VarkaMathPort.tanh`
   over a `Table`) differs from `Math.tanh` on at least one input of the sampled draw and equals
   `StrictMath.tanh` on all of them; elsewhere `assumeTrue` cancels it. It is what shows that a
   gate open on x86 would be wrong.
7. `VarkaCoverageSuite.scala`: the `tanh(x)` row's note gains "; under mathPortTanh on aarch64,
   s_tanh.c's sequence as IR nodes, the same bits", `portArm` stays false (the generated table
   is an x86 reading, where the flag builds nothing); the port-arm test's options leave
   `mathPortTanh` off, with a comment saying why.
8. The probe: `Fn.TANH` with its loops; on x86 its bit-check note reads a nonzero count of rows
   where `Math.tanh` and `StrictMath.tanh` differ, and the check itself still passes (each group
   agrees within itself).
9. Regenerate as 357b2's step 12 (the `tanh` row's note only); the plan's lines.

**Commands.** As 357b2's, with `--config mathPortTanh=true` in the matrix line, and the probe's
dry run. The counts: `VarkaMathCompilerSuite` as after 357b2, `VarkaMathExactSuite` plus 1,
`VarkaMathPortSuite` as after 357b2. On this x86 laptop `tanhPortIsNotSparksOnX86` runs and
passes; any test reported cancelled is a stop. **The planted check**, once, reverted: make
`answersSparksCall`'s `TANH` case `jdk == PORTS_EXACT_ON_JDK` alone (the gate open on x86); then
`VarkaMathExactSuite`'s `portSampledDifferential` must fail naming `tanh(x)`, which shows the gate
is what keeps x86 on Spark's bits.

**Done when** merged with a green Build and option matrix. **Not here:** the default (357b7).

#### 12.5.7 357b6 and 357b7: the measurements and the defaults

**357b6.** **Title:** `[VARKA-357] Decide the sinh and cosh defaults from the runner sweeps`.
**Branch:** `varka-357b6-defaults`, from master after 357b2, 357b3 and 715b merged. **Held** by the owner's word of 30 November 2026 ("Hold") until row 716 names the cause of the ports' intermittent wrong bits (`VARKA-716.md`); the lead dispatches nothing for it before then. The lead
dispatches the runs; the builder commits the files and writes the verdicts (added 30 November
2026, so that `dev/varka_task_new.sh 357 --part 357b6` reads it).

**357b7.** **Title:** `[VARKA-357] Decide the tanh default from the Arm runner`.
**Branch:** `varka-357b7-tanh-default`, from master after 357b5 and 357b6 merged. **Held** by the owner's word of 30 November 2026 ("Hold") until row 716 names the cause of the ports' intermittent wrong bits (`VARKA-716.md`); the lead dispatches nothing for it before then. The same.

These are the lead's to dispatch (`m8/BUILD_SHEETS.md` section 7: a builder dispatches
nothing). Each
opens a plan-only pull request first, so that the runs have a number `<n>`, registers 12.6's
predictions in 12.9 as "registered", then:

1. **357b6, at 256 and 128 bits on the EPYC 7763, twice at 256** (the rule reads two runs):

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16 -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"

   the first of them dispatched again after it finished, for the re-run. **357b7** adds the Arm
   run, for `tanh`'s aarch64 default:

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaHyperbolicPortBenchmark -f runner=ubuntu-24.04-arm -f expected-cpu="Neoverse-N2" -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"

   dispatched twice as well. A run that drew another CPU fails at the CPU probe with `CPU
   mismatch!`; do not dispatch again, `varka-bench-cpu-retry.yml` reruns it (`VARKA-358.md` 5.2
   step 2 has the rule).
2. Each run's artifact into a new empty directory, as `VARKA-358.md` 5.2 step 3, then under
   `sql/catalyst/benchmarks/` as `VarkaHyperbolicPortBenchmark-jdk25-runner-epyc7763-results.txt`
   and `-runner-epyc7763-2-results.txt` (the re-run), `-runner-epyc7763-128bit-results.txt`, and
   for 357b7 `-runner-arm-128bit-results.txt` and `-runner-arm-128bit-2-results.txt`, each with
   its provenance file. Read every provenance's `cpu:` line before committing.
3. Apply the rule of section 12.6 to each function, computing from the files (for `sinh` and
   `cosh`, from the medians of 715b's two 256-bit sweep files, as section 12.6's amendment of
   29 November 2026 reads it, with the probe's own verdict beside), and write the verdict and
   its numbers in 12.9. Score section 12.6's predictions.
4. **A flag the rule turns on** (`ADDING_AN_OPTION.md`, "The default changes kernels"): its
   `DEFAULTS` argument and `TABLE` default to `true`; its tag to `new FlagTag("callSinh", false)`
   (and `callCosh`, `callTanh`), so the default renders empty; `VarkaEmitOptionSuite`'s lines to
   the new default and the configuration `mathPortSinh=false`; the coverage row's form to
   `exactForms(1)` with the note "e_sinh.c as IR nodes by default; the per-lane Math.sinh call
   where the port would box or not fit, the same bits on JDK 25", and the port-arm test's
   expectation to `portArm || form == exactForms(1)`; `census_curated.txt`'s line to the same
   words; then `dev/varka_regen_generated.sh --all` (bare), whose diff moves only the flipped
   function's shapes and rows (`emitted_bytes.json` included), and the suites of 357b2's
   commands. A flag the rule leaves off changes no file.

**Done when** the results files are committed from runs on the named CPUs, each function's
verdict is in 12.9 with its numbers, and each flag's default is the rule's.

### 12.6 The rule that sets each flag's default

Computed from the committed probe files, by `Best Time(ms)`, the port arm against the per-lane
call arm (`Varka kernel, the port inline` against `Varka kernel, the per-lane call`):

1. **`sinh` and `cosh`, decided on the EPYC 7763 at 256 bits.** The flag turns on when, in both
   256-bit runs, the call's best time is at least 1.3 times the port's on the `ordinary` table
   and on the `one row in 64 special` table, and on the `every row special` table the port's
   is at most 1.3 times the call's. Otherwise it stays off: a reading within 1.3x is a tie,
   and a tie keeps the call (`vfdlibm`'s rule for an arm, issue 30, rule 1). The 128-bit run
   decides nothing: there the compiler keeps the call on x86 whatever the flag (12.3.4 item 3),
   and the file records what the port would cost at two lanes.
2. **`tanh`, decided on the Arm runner (Neoverse N2, 128 bits)**, by the same three conditions
   over its two Arm runs, since aarch64 is the only host where the flag builds anything. Its
   x86 runs decide nothing for the default.
3. **`asin`, `acos`, `atan` and `atan2` (rows 747 to 750), decided on the EPYC 7763 at 256
   bits** by the same three conditions, over two runs of `VarkaHyperbolicPortBenchmark`'s
   twelve-function tables (thirteen with `atan2`'s), read from `Best Time(ms)` (the sweep of 715b covers none of them, so the probe is the
   rule's input, as for `tanh`). The table `threshold` classes decide nothing.
4. **A width or a host where the rule was not run** takes the default the code gives it: a
   flag that turned on is on wherever the gate and item 3 of 12.3.4 let the port be built, and
   off elsewhere by construction. This is the width- and host-dependent default the owner
   allowed on 20 November 2026, resolved by the compiler, with no per-host default in
   `DEFAULTS`.
5. **`sin` and `cos` (row 774), decided on the EPYC 7763 at 256 bits** by the same three
   conditions over the medians of `VarkaStackSweepBenchmark`'s two 256-bit files, which carry
   `sin` and `cos` arms on the three classes (`VarkaHyperbolicPortBenchmark.sinCosRuleInputs()`).
   Not decided yet: part 774d builds the flags on ahead of those runs, in its own commit, which
   they confirm or drop (`VARKA-774.md` 9); the verdict, per function, goes in 12.9. *Amended
   20 December 2026* (the owner's decision, `VARKA-774.md` part 774e): the mixed haversine query
   lost on AVX2, so the port is built only at AVX-512 or an unknown level, whatever the flags.

*Amended 29 November 2026* (`VARKA-715.md` 3.3, by the owner's word "D1. b" on
vecbricks/vfdlibm#202): item 1's three conditions are read from the medians of
`VarkaStackSweepBenchmark`'s two 256-bit files (part 715b), the per-lane call's median against the
port's on each class, in place of the probe's best times. A kernel can run about twice as slowly
at some stack depths on this CPU with the same code, in every run of one build, and a median over
1,024 depths is one no depth can move. The probe's runs are still committed, and their verdict is
written beside the sweep's in 12.9, with the arms the sweep found exposed at all. Where the two
disagree, the sweep's decides (the owner's answer to
`VARKA-715.md` 10's question 1, 30 November 2026).

**Registered predictions** (written now, scored by 357b6 and 357b7):

1. `sinh` and `cosh` at 256 bits on the EPYC 7763, ordinary table: the port's best time is below
   the call's by 1.3x or more, so the rule turns both on. The basis: `exp`'s port alone beat
   `StrictMath.exp` a row by 61 ms to 20 ms there
   (`VarkaMathPortBenchmark-jdk25-runner-epyc7763-results.txt`), and a hyperbolic port is about
   two such bodies against a call that computes the same two in scalar.
2. At 128 bits on the EPYC 7763 the port arm allocates in every pass and is slower than the
   call (row 636's reading at two long lanes).
3. `tanh` on the Neoverse N2: the port within 1.3x of the call, so it stays off (two lanes a
   vector).
4. No committed shape's bytes move in 357b1 to 357b5 (each part's regeneration scores it).

**Verdict of 357b6** (9 December 2026). Read from the medians of the two 256-bit
`VarkaStackSweepBenchmark` files (part 715b, runs 46606921114 and 46606933292), in ns/row:

- `sinh`, run 1: call/port 35.333/14.262 = 2.477 on `ordinary`, 41.304/14.563 = 2.836 on
  `one row in 64 special`, port/call 20.197/8.622 = 2.342 on `every row special`.
- `sinh`, run 2: 35.210/14.275 = 2.467, 40.344/14.553 = 2.772, 20.194/8.590 = 2.351.
- `cosh`, run 1: 26.204/14.146 = 1.852, 26.571/14.481 = 1.835, 21.041/8.788 = 2.394.
- `cosh`, run 2: 26.123/14.151 = 1.846, 26.609/14.425 = 1.845, 21.005/9.586 = 2.191.

Both functions clear the first two conditions in both runs and fail the third: with every row
special the port costs 2.19 to 2.39 times the call, over the rule's 1.3, so the rule keeps the
call for both. `mathPortSinh` and `mathPortCosh` stay off; no default moves. The sweep exposed
the per-lane calls at some depths but no port: `cosh`'s call has 8 slow depths of 1,024 on
`ordinary` at 1.40-1.41 in both runs, and both calls have 8 to 11 on `every row special`, up to
1.85; the medians are unmoved, so the rule reads them as clear.

**The probe's verdict beside it.** `VarkaHyperbolicPortBenchmark` measured best times per row at
256 bits in runs 48396117160 and 48396130094 (in ms over 4,194,304 rows, the per-lane call
against the port):

- `sinh`: run 1 call/port 160/147 = 1.088 on `ordinary`, 175/149 = 1.174 on `one row in 64
  special`, port/call 204/36 = 5.667 on `every row special`; run 2 161/147 = 1.095, 174/149 =
  1.168 and 204/36 = 5.667.
- `cosh`: run 1 116/168 = 0.690, 116/167 = 0.695 and 218/38 = 5.737; run 2 112/170 = 0.659,
  112/169 = 0.663 and 220/37 = 5.946.

The probe keeps both off as well, but it reads the ordinary and sparse classes as a tie or a
call win where the sweep reads a port win of 2.48 and 1.85, and its port allocates 1835008 B
a pass where its call allocates 640 B or 0; the sweep's medians decide, and both rules reach
the same verdict. At 128 bits in run 48396146293 the port allocates 55967744 B a pass for
`sinh` and 71172096 B for `cosh` against the call's 640 B and 0, and its best time is 21.6 to
48.2 times the call's for `sinh` and 42.7 to 121.5 times for `cosh`; that width decides
nothing.

**Verdict of 357b7** (10 December 2026). Read from the committed probe files at 128 bits on the
Arm runner (runs 48436909007 and 48436924228, the Neoverse N2), by `Best Time(ms)` over
4,194,304 rows, the port arm against the per-lane call arm:

- `tanh`, run 1: call/port 109/73 = 1.493 on `ordinary`, 108/73 = 1.479 on `one row in 64
  special`, port/call 72/20 = 3.600 on `every row special`.
- `tanh`, run 2: 110/73 = 1.507, 109/73 = 1.493 and 72/20 = 3.600.

Both runs clear the first two conditions and fail the third: with every row special the port
costs 3.6 times the call, over the rule's 1.3, so the rule keeps the call. `mathPortTanh` stays
off; no default moves. `Math.tanh` is fdlibm on aarch64, so the probe's bit-check notes read 0
differing rows on all three tables in both runs, and the port's bits are Spark's there.
Prediction 3 is right in its conclusion and wrong in its ratio: the port is not within 1.3x of
the call, but 1.48 to 1.51 times faster on `ordinary` and `one row in 64 special` and 3.6 times
slower on `every row special`.

**Verdict of rows 747 to 749** (14 December 2026). Read from the two 256-bit EPYC 7763 runs
of the twelve-function probe (49312186096, committed as `...-runner-epyc7763-twelve-results.txt`,
and 49329214971, as `...-twelve-2-results.txt`; both `cpu: AMD EPYC 7763`, both of commit `12a01001343`, the harness before this part added its `atan2` arm, whose kernels for the other functions this part leaves as they were), `Best Time(ms)` over
4,194,304 rows, the per-lane call against the port, run 1 then run 2:

- `asin`: call/port 33/17 = 1.941 then 33/18 = 1.833 on `ordinary`; 33/17 = 1.941 then 40/18 =
  2.222 on `one row in 64 special`; port/call 17/27 = 0.630 then 18/27 = 0.667 on `every row
  special`.
- `acos`: 31/16 = 1.938 then 31/16 = 1.938; 38/16 = 2.375 then 31/16 = 1.938; port/call 16/23 =
  0.696 then 16/23 = 0.696.
- `atan`: 37/23 = 1.609 then 45/23 = 1.957; 44/23 = 1.913 then 43/23 = 1.870; port/call 34/47 =
  0.723 then 34/50 = 0.680.

Each function clears all three conditions in both runs (at least 1.3 on the first two, at most
1.3 on the third), so the rule turns `mathPortAsin`, `mathPortAcos` and `mathPortAtan` on, and
their defaults are now true. Where the compiler keeps the call whatever the flag (two long lanes
on x86, a host where `answersSparksCall` is false) the flag changes nothing, by item 4. The
`threshold` class (`atan` 1.568 then 1.289) is no rule condition.

**Verdict of row 750** (14 December 2026). `atan2` was read from two 256-bit EPYC 7763 runs of
the thirteen-function probe on PR #2198's head `4f48fdf6ae2` (49360061538, committed as
`...-runner-epyc7763-atan2-results.txt`, and 49360090240, as `...-atan2-2-results.txt`; both
`cpu: AMD EPYC 7763`; two earlier dispatches drew other CPUs and failed the probe). Best times in
ms over 4,194,304 rows, call/port, run 1 then run 2:

- `ordinary`: 114/43 = 2.651 then 113/43 = 2.628.
- `one pair in 64 special`: 118/43 = 2.744 then 118/44 = 2.682.
- `every pair special`, port/call: 58/74 = 0.784 then 56/74 = 0.757.

All three conditions hold in both runs, so the rule turns `mathPortAtan2` on and its default is
now true. The `y/x` ratio class (2.372 then 2.279) is no rule condition. The bit-check notes read
0 differing rows and the arms allocate 320 B a pass each.

**Row 751 (`hypot`): the rule with the row path in the call's place** (16 December 2026).
`hypot` has no per-lane call arm, so arm 1, the row path (`vanilla Spark, stock codegen`), is
what the port is measured against, and the three conditions read as for `sinh`: the row path's
best time is at least 1.3 times the port's on `ordinary` and on `one pair in 64 special`, and
on `every pair special` the port's is at most 1.3 times the row path's. The `near the ratio 2^60`
class decides nothing, as `atan2`'s ratio class does not. The sweep of 715b covers no `hypot`
arm, so the probe's best times are the rule's input, as for `asin`. The decider is the EPYC 7763
at 256 bits; the width where the rule was not run takes the code's default (item 4).

**Verdict of row 751** (16 December 2026). Read from `VarkaHyperbolicPortBenchmark`'s `hypot`
section on the EPYC 7763 at 256 bits (run 49670993546 of `refs/pull/2207/head`, commit
`633294ee1d7`, committed as `...-runner-epyc7763-results.txt`), `Best Time(ms)` over 4,194,304
rows, row path / vfdlibm / port:

- `ordinary`: 107 / 24 / 19, row path over port 5.632.
- `one pair in 64 special`: 113 / 25 / 19, 5.947.
- `every pair special`: 119 / 36 / 31, port over row path 0.261.
- `near the ratio 2^60` (no condition): 143 / 39 / 31, 4.613.

All three conditions hold with a wide margin (5.6 and 5.9 against 1.3, 0.26 against 1.3), so the
rule turns `mathPortHypot` on and its default is now true. A second 256-bit run (49758321148,
`...-runner-epyc7763-hypot-2-results.txt`) reads 5.95, 6.30 and 0.254, so both runs the rule
reads agree; the narrowest margin, 0.25 against 1.3, is five times the threshold.
The bit-check notes read 0 differing rows on all four classes, and the port allocates 320 B a pass
(the row path and vfdlibm 0 B). At 512 bits there is no reading: the class dies in `exp`
before `hypot` is reached on the EPYC 9V45 (finding below), so by item 4 that width takes the
default the code gives it, the port wherever the gate lets it be built, and at 128 bits on x86
the compiler declines the port and the flag changes nothing.

**Finding, 16 December 2026 (not fixed in row 751).** `VarkaHyperbolicPortBenchmark` throws
`exp, every row special: the per-lane call arm did not settle: not settled after 30000 ms (the
last drive 42076 us after 42285 us, C2 idle) after 25 drives` on the EPYC 9V45 at
`-XX:MaxVectorSize=64` (run 49746748480, a dispatch of `refs/pull/2207/head` that passed the CPU
check), and the same class died at the same section at two lanes on the EPYC 7763
(`-XX:MaxVectorSize=16`) on a local run, so no `hypot` section is reached at 128 or 512 bits.
The per-lane call arm's warm-up wants a drive after which C2 is idle; `exp`'s call arm does not
reach it on the every-row-special table at those widths. No row owns it yet.

### 12.7 Tests and proofs

| test | part | what it holds | the slip only it catches |
| :--- | :--- | :--- | :--- |
| `VarkaMathPortSuite`, sampled differential | 357b1, 357b5 | each port's kernel against `StrictMath`, `VFdlibm` and the library's arm by raw bits, over 2^24 inputs a function (draw 1 over `[-711, 711]`, `[-23, 23]` for `tanh`) | a wrong operand or order away from the edges |
| `VarkaMathPortSuite`, fixed vectors | 357b1, 357b5 | every C threshold of 12.5.2 and 12.5.6 and the faults' words with 64 neighbours each way in both signs: the window at `710.4758600739439`, 22 and `tanh`'s saturation, `2^-28`, `2^-55`, `2^-54`; subnormals, both zeros, both infinities and eight NaN patterns; at 2, 4 and 8 lanes, four null patterns | a compare off by one double; a NaN payload; a literal on a null lane |
| `VarkaMathPortSuite`, planted faults | 357b1, 357b5 | each of `vfdlibm`'s three faults per function, built into the expansion, fails the differential | a check that cannot fail |
| `VarkaMathPortSuite`, depth, budgets, reference | 357b1, 357b5 | each depth in `(16, 64]`; declined without a byte budget; the reference evaluator's answers | a tree that silently stops fusing |
| `answersSparksCallIsTheGate` | 357b2, 357b5 | the gate on planted JDKs and architectures | a gate that lets a port through where it is not Spark's |
| `VarkaMathCompilerSuite`, four tests | 357b2, 357b5 | which form the compiler builds under each flag, host reading, lane count, budget and `cse` | the port where it boxes or does not fit |
| `VarkaMathExactSuite`, port cells | 357b2, 357b5 | the compiled SQL under the flags against Spark's `Math` methods | a compiler that builds another tree than the suite's |
| `tanhPortIsNotSparksOnX86` | 357b5 | on x86 the port differs from `Math.tanh` and equals `StrictMath.tanh` | a gate opened on x86 |
| `VarkaCoverageSuite`, port-arm test, and the coverage differential | 357b2, 357b5 | a row's port arm is built exactly when its flag builds it; the rows against the row engine | a stale coverage note |
| `vfdlibm` L23 (#195), L24 and their hinge tests | 357b4, 357b0 | the window compare, the operand blends, the core, the division, the sign | a departure from the C with no proof |
| `vfdlibm` `TanhTest` and the fault runs | 357b4 | the library's `tanh` against `StrictMath.tanh` at every width, masked; its scalar transcription in every JIT mode | the oracle itself wrong |

**Registry suites.** No part adds an IR record: the ports are built from nodes that exist
(`ReinterpretLane`, `BitOp`, `Compare`, `IfElse`, `IntArith`, `IntNeg`, `ConvertLane`,
`WidenLane`, `CrossLane`), so the suites that walk every node type
(`git grep -l -E 'getPermittedSubclasses|a node type was added' sql/catalyst/src/test`) need no
edit; `dev/varka_push_check.py` runs those the diff implies. No proof file under
`sql/varka/proofs/`: no lowering here is exact only over a bound. No fuzz production: the IR
fuzzer draws no port (`VARKA-358.md` section 10, question 3).

### 12.8 Risks, what only a JVM settles, and questions for the owner

#### 12.8.1 Risks, and what only a JVM settles

1. **Depth and size.** 12.3.3's heights are predictions; `sinh` and `cosh` hold two port bodies
   in one kernel. Settled by 357b1's depth test and by the emit at the default byte budget. If
   a function fails them, 12.5.2's paragraph applies and the compiler keeps its call anyway
   (12.3.4 item 4), so no answer is at risk.
2. **NaN payloads in blended NaN lanes** (`x+x`, `x*x`, and tanh's quiet-bit OR): observed, not proven
   (357b0's L24 (c)). Held by the fixed vectors' eight NaN patterns at three widths, and in
   `vfdlibm` by 357b0's `l24NanLanesOfTheVectorForms`: `vfdlibm`'s `Tanh` finishes those lanes
   per lane (#195), so no `TanhTest` observes them.
3. **A cluster of two architectures.** `tanh`'s gate reads the JVM that compiles; the planning
   compile and a task's can differ in form on an aarch64 driver with x86 executors, or the
   reverse. Both forms fuse, and each is the bits of the host that runs it, so no answer moves;
   EXPLAIN shows the driver's form.
4. **JDK 26.** Since #1854 merged, the build refuses any JDK but 25 (owner question 1, decided).
   The gate stays as a second guard: on a JVM of another feature version every port is off and
   the per-lane calls follow the running JDK. The tests derive from the gate, so such a run
   cancels the port cells, by name, and asserts the call.
5. **The oracle bump.** 0.3.2 replaces 0.2.0 for every port's tests; by `vfdlibm`'s contract
   every function gives the same bits, and 357b5's B0 checks the reflective arms exist.
   `VarkaMathPortBenchmark`'s committed files name 0.2.0 and stay; a later run's labels differ.
6. **Only the runners settle** 12.6's rule, and the Arm runner alone settles `tanh`'s default.
   Only an aarch64 JVM settles that the `tanh` port is `Math.tanh`'s bits there: the probe's
   bit-check note on the Arm runs reads 0 differing rows if it is (357b7 records it; a nonzero
   reading turns `tanh`'s gate off for aarch64 too, as a fix part of its own).

#### 12.8.2 Questions for the owner

1. **The JDK pin.** *Decided by the owner on 28 November 2026*: the build refuses any JDK but
   25, by vecbricks/varka#1854, "[VARKA-357] Refuse a JDK other than 25, which Varka's exact math
   assumes" (merged as `48351333453`: Maven's enforcer `[25,26)` and SparkBuild's check). The ports are Spark's bits
   on JDK 25 only (12.3.4 item 2, `m8/PLAN.md` 2.7.1); since #1854 merged the build enforces JDK
   25, and the compiler's gate stays as a second guard. The question asked was whether the gate
   alone was enough (a) or the build should also refuse JDK 26 until its `StrictMath` is
   compared (b, `vecbricks/vfdlibm#175`); this plan had applied (a). No part of 357b waits on
   #1854.
2. **What `mathPortTanh` does on x86.** (a) Nothing: the gate keeps `Math.tanh`, Spark's bits,
   and the port on x86 is measured in the probe only. (b) The port, `StrictMath.tanh`'s bits,
   an opt-in departure from Spark's answers: then the flag is a `CONTRACT` option, undrawn by
   the matrix, with a skip line for the coverage differential. *Recommended: (a)*: every value
   of a `MACHINE` option is Spark's bits, and the measured arm you asked for is the probe's.
   **Default applied: (a).**
3. **The `vfdlibm` release with `tanh`.** 357b5's oracle is `VFdlibm.tanh` from Maven Central, so
   it waits on a 0.3.2 you cut now that 357b4 merged (#195, 28 November 2026); that release is
   the one thing 357b5 waits on from `vfdlibm`. (a) Cut it then. (b) Let 357b5 test against
   `StrictMath` alone and bump later. *Recommended: (a)*, the cross-check is the point of the
   library. **Default applied: (a).**
4. **The host that decides `tanh`'s aarch64 default.** GitHub's Arm runner, a Neoverse N2 at
   128 bits, is the only aarch64 host the workflow reaches. *Recommended:* it decides, by 12.6's
   rule. **Default applied.**

### 12.9 Outcome of the parts of this section

To be written by each part: the builder writes "built on `<branch>`, PR #<n> open", the lead
"merged as #<n>"; each part adds what it measured, each prediction scored, and anything that went
otherwise than its sheet.

- 357b4 (28 November 2026, built on `port-tanh`, merged as vecbricks/vfdlibm#195): `Tanh` from
  `s_tanh.c`, with `PROOFS.md`'s L23 (so 357b0's lemma is L24), four planted faults, `TanhTest`'s
  53 tests and `TanhBenchmark`. Otherwise than its sheet: the branch name, the non-finite lanes
  finished per lane by `StrictMath.tanh`, a fourth fault (`tanh.tinyMoved`) and other meanings
  for `thresholdMoved` and `twoOneUlpOff`, L23 in two parts with its hinge tests in `TanhTest`,
  and no `nanLanesAreStrictMathInEveryJitMode`; 12.5.5 records each. Not yet in `nightly.yml`'s
  `all`. Left: the owner's 0.3.2 release.
- 357b1 (29 November 2026, built on `varka-357b1-ports`, merged as #1878 (`a0ae6bd0d07`)): `VarkaMathPort.sinh`,
  `cosh` and `expm1Core` from 12.3.1, `Fault.SPLIT_MOVED`, the constants and the 1993 notice;
  `VarkaMathPortSuite` gains `SINH` and `COSH` in `FUNCTIONS`, their fixed vectors and the two
  constants checks, and no test method, so its eleven tests run both. Result: `Failed 0, Errors 0`,
  11 of 11, each depth within `(16, 64]`, no generated file moved. Planted check: `0.5*|x|` in
  `sinh`'s `exp` operand written as `|x|` fails the sampled differential, naming `sinh`, with
  4101 mismatches (the fixed vectors and the reference evaluator fail as well). Otherwise than
  its sheet: nothing in the design; `task_new.sh --part` needed `--base origin/master`.
- 357b2 (29 November 2026, built on `varka-357b2-flags`, merged as #1890 (`18db1cf5c6f`)): `mathPortSinh` and
  `mathPortCosh` (`Reason.MACHINE`, off, tags `portSinh` and `portCosh`), `VarkaMathPort.of` and
  the gate `answersSparksCall`, `VarkaMathCompiler.portOrCall` with `DeclineSink.options()` and
  `twoLaneMasksFallBack()`, the matrix lists (`C2_OPTIONS`, `COMPILED_NODE_KINDS`), the four
  `VarkaMathCompilerSuite` tests, `VarkaMathExactSuite`'s two port tests, the gate test and the
  coverage port-arm test. Planted check: building `cosh`'s port for `sinh` in `portOrCall` fails
  `portSampledDifferential`, naming `sinh(x) (port)`, with 13079268 mismatches (and 13076318 for
  `sinh(x) * 2.0D + 1.0D`). Otherwise than its sheet: B0's `chainCapLongBits` grep prints a
  message line, since the record's last component is `decimalCheckShuffleFree`, after which the
  two flags are appended; `VarkaMathExactSuite` has 6 tests, not 5, and sits in `codegen/varka/`;
  `task_new.sh --part` needed `--base origin/master`.
- 357b3 (29 November 2026, built on `varka-357b3-probe`, merged as #1889): `VarkaHyperbolicPortBenchmark`
  in `sql/catalyst/src/test/java/org/apache/spark/sql/`, four arms a table (`Math.<fn>` per row,
  `VFdlibm.<fn>` per vector, the per-lane call kernel, the port kernel) over three input classes
  for `sinh` and `cosh`, with the bit check in two groups, the allocation and tier notes and a
  dry run. Dry run on the laptop (8 doubles a vector): all six tables' bit checks pass, each group
  agreeing and `Math` and `StrictMath` differing on 0 of 16384 rows in every class, and each of
  the four kernels settles. Planted check: the port arm built from `cosh` for
  `SINH` fails the dry run at row 0 of `sinh`'s ordinary class, naming the port kernel's bits. No run was dispatched and no results file is committed;
  357b6 dispatches and commits them.
  Otherwise than its sheet: the sheet's `new VarkaMathPort(table).of(fn, X)` has no such method,
  so the kernel switches on the function and calls `sinh` or `cosh`.
- 357b5 (30 November 2026, built on `varka-357b5-tanh`, merged as #1914 (`dd2f368cef7`)): the oracle to vfdlibm
  0.3.2 (`sql/catalyst/pom.xml` and both probes' `VFDLIBM_VERSION`; the committed results files
  keep their 0.2.0 names), `VarkaMathPort.tanh` with three planted faults, `SPLIT_MOVED`,
  `CONSTANT_OFF_BY_ONE_ULP` and `THRESHOLD_MOVED`, `of`'s `TANH` case, the gate's `TANH` case
  (JDK 25 on aarch64), `mathPortTanh` (`Reason.MACHINE`, off, tag `portTanh`) with
  `portOrCall` for `Tanh`, the probe's `tanh` with its loops. Tests: `VarkaMathPortSuite` 12 of
  12 (`TANH` in `FUNCTIONS`), `VarkaMathExactSuite` 11 of 11 (the new
  `tanhPortIsNotSparksOnX86` ran and passed), `VarkaMathCompilerSuite` 12 of 12, no test
  cancelled in them; the option matrix `mathPortTanh=true` over the four suites 3078 ok, 0 fail
  in the configuration and in the defaults; the probe's dry run passes, `Math.tanh` and
  `StrictMath.tanh` differing on 926 of 16384 rows of the ordinary class and 909 of the sparse
  one on this x86 laptop. Planted check: the gate's `TANH` case without the architecture test
  fails `portSampledDifferential` and `portFixedVectors`, naming `tanh(x) (port)`, with 1727545
  mismatches. The generated files moved in the `tanh(x)` row's note only. Otherwise than its
  sheet: `IntNeg` takes a third argument (`abs`), so the port writes `new IntNeg(Overflow.WRAP,
  t, false)`; `tanh` joins `portFlagSelectsTheForm` through a list of its own (`FLAGGED`), since
  `PORTED` feeds tests that `assumeTrue` the gate, which would cancel on x86; the cross-flag
  check moved into `eachFlagBuildsOnlyItsOwnPort`; the line references (the probe's `Inputs`,
  `inputs()` as package-visible) are master's.
  Fix round (1 December 2026): the matrix's `lanesOverride=16` and `validityByWidth=false` failed
  `portFlagSelectsTheForm` at `tanh(x)`, since the test insisted the flag-on tanh compile where
  x86 keeps the call, and under those options the call declines for want of a baked lane count
  (`NO_BAKED_LANES_FOR_A_CALL`), which `assertCall` allows; the test now checks the call case
  through `assertCall`. The compiler is unchanged.
- 357b6 (9 December 2026, built on `varka-357b6-runs`, PR #2053): the three EPYC 7763 probe
  runs committed (`48396117160` and `48396130094` at 256 bits, `48396146293` at 128); the first
  attempts of the two 256-bit runs and one of their retries drew an AMD EPYC 9V45 and failed at
  the CPU probe, so the failed jobs were rerun until every committed file measured on the 7763.
  The verdict in 12.6: from the 715b sweep's two 256-bit medians both flags stay off, since on
  `every row special` the port costs 2.342/2.351 times the call for `sinh` and 2.394/2.191 for
  `cosh`, over 1.3, while the ordinary and one-in-64 conditions hold in both runs. The probe's
  own best times keep both off too, though on `ordinary` they read a tie for `sinh` and a call
  win for `cosh` where the sweep reads a port win; the sweep decides, and both reach the same
  verdict. Prediction 1 names the probe's best times; on that reading it is wrong, since the
  ordinary port leads by only 1.088 for `sinh` and is behind at 0.690 for `cosh`. On the
  amended rule's sweep medians its ordinary claim holds (the port ahead by 2.48 and 1.85), but
  its conclusion that the rule turns both on is still wrong: the every-row-special condition
  fails. Prediction 2 is right (at 128 bits the port allocates 55967744 B for `sinh` and
  71172096 B for `cosh` a pass against the call's 640 B and 0, and is 21.6 to 121.5 times
  slower); prediction 4 was each earlier part's to score. 715b's prediction 5, which
  `VARKA-715.md` 3.3 assigns to this part, holds: both functions give the same verdict from the
  sweep's medians as from the probe's best times. Otherwise than its sheet: the branch name
  (`varka-357b6-runs`) and the two 256-bit runs dispatched together rather than one after the
  other. No default moved, so no generated file changes; `tanh`'s default is 357b7's.
- 357b7 (10 December 2026, built on `varka-357b7-work`, PR #2063): the two Arm runs committed
  (`48436909007` and `48436924228`, both the Neoverse N2 at 128 bits, each on attempt 1), each
  provenance carrying the `cpu check:` line its blank `cpu:` needs. The verdict
  in 12.6: from the probe's best times both runs clear the ordinary and one-in-64 conditions
  (call/port 1.493 and 1.479, then 1.507 and 1.493) and fail the every-row-special one
  (port/call 3.600), so `mathPortTanh` stays off and no default moves. The tanh bit-check notes
  read 0 differing rows on all three tables in both runs (the source note ends `and a nonzero
  count is`, truncated, a pre-existing wording bug of #1914), so `Math.tanh` is fdlibm on
  aarch64 and the port's bits are Spark's there. Prediction 3's conclusion holds; its ratio does not
  (the port is 1.48 to 1.51 times faster on ordinary and sparse, 3.6 times slower on every row
  special). The six hyperbolic functions' `Maths.ENTRIES` lines and their surface runs are not
  this row's done-when: `PLAN.md` row 633's rule gives a function's entry to the row that makes
  it fuse, and those entries stay open there; this row's functions are measured by
  `VarkaMathBaselineBenchmark` and the hyperbolic probe. Otherwise than its sheet: the branch
  name is `varka-357b7-work`, not the sheet's `varka-357b7-tanh-default`, and both runs were
  dispatched together rather than one after the other.
- Rows 747 to 750 (14 December 2026, built on `varka-747-750-defaults`): two 256-bit EPYC 7763
  runs of the twelve-function probe (49312186096, 49329214971) and two of the thirteen-function
  probe for `atan2` (49360061538, 49360090240) committed; by 12.6 item 3 all four flags turn on
  (verdicts above); `emitted_bytes.json` and the coverage files regenerated. `atan2`'s call/port
  best times, run 1 then run 2: 2.651 and 2.628 on `ordinary`, 2.744 and 2.682 on `one pair in
  64 special`, port/call 0.784 and 0.757 on `every pair special`.
