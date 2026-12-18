# VARKA-358: `pow`, `power` and `hypot` bit for bit, and what else row 358 holds

*Planned on 28 November 2026 for builders that have only this file and the repository's
`AGENTS.md` files. It stands alone. Its code facts were checked on master `6dafb8bd2f6`. The row
is **Started**: nine of its functions are on master since #1643. Every section of this file is
new: until today rows 356, 357 and 358 shared `VARKA-356.md`, which keeps the three rows' design
and the record of what was built. No JVM was started for this plan; section 9 lists what only a
JVM settles, each with its command.*

*Revised the same day after review 1: 5.1 (the builder's line, steps 4, 6, 7 and 9, command 2),
5.2 (steps 2 to 5), and sections 8, 9, 10 and 11 changed. Step 7 of 5.1 now holds the suite's
code itself, so no step of this file needs a branch.*

## 1. What this row is, and what is left of it

Row 358 of `m8/PLAN.md` is the exponential, logarithmic, power and root functions of Spark's math
family, exact by default. A kernel answers the bits vanilla Spark answers, under both ANSI
settings, because none of these functions reads the ANSI setting.

**Merged.** `exp`, `expm1`, `cbrt`, `ln`, `log`, `log10`, `log1p`, `log2` and `log(b, x)` fuse as
a per-lane call of the scalar method Spark's generated code calls (#1643, 23 November 2026).
The fdlibm ports of `exp`, `expm1`, `log` and `log10` exist as IR expansions in `VarkaMathPort`
(#1609, #1629, #1645), tested and timed (row 635), and wired to no SQL function.

**Left for the close.** The done-when item this row serves is item 5 of `m8/PLAN.md` 1.1, "the
math family is bit-exact to Spark by default", as the close path reads it (12.5, decision 3 of
27 November 2026): the item is met by the per-lane calls and by the ports that exist, and "the
per-lane calls the item asks for and master lacks stay owed here: `atan2` (356), the six
hyperbolic functions (357), and `pow`, `power` and `hypot` (358)". So this row owes:

| part | what | why it is owed |
| :--- | :--- | :--- |
| 358a2 | a two-operand call node, `MathBinary`, and `pow`, `power`, `hypot` on it. *Merged as #1833 (`930a0bfc3ca`).* | item 5: three of the 27 entries decline today |
| 358r | the math baseline's runner results once the family fuses, predictions scored. *Measured 9 December 2026 at both widths on an AMD EPYC 7763, runs `48235136303` and `48235146356` at master `5cfdc90c80f`, committed in this branch; section 11 scores section 7.* | `VARKA-356.md` 9; the house rule that a claim traces to a committed results file |

`power` is a second SQL name of the class `Pow` (`FunctionRegistry`), so it needs no code of its
own, only its census line and its coverage row.

**Not owed for the close, and not built from this plan.** Each is a default this plan applies;
section 10 puts each to the owner.

| piece of the row's "left" list | where it goes | why |
| :--- | :--- | :--- |
| the `pow` and `hypot` `PORT` arms (358f, 358e) | `m10/SCOPE.md` item 140 | the owner's decision 3 of 27 November 2026 (*29 November 2026*: `pow`'s arm, 358f, is back in this milestone by the owner's answer 2(b) of that day, section 12; `hypot`'s stays in item 140) |
| 358b, an emit flag per built port (`mathPortExp`, `mathPortExpm1`) | stays on branch `varka-358b-exp-port`, not a gate | a port is an option arm; row 636, the port at two long lanes, moved to item 140 on the same reading |
| the IR fuzz productions of the per-lane calls | not a gate | section 10, question 3 |
| the vectors files `sql/varka/math/<fn>.vectors` | not a gate | their format is unbuilt and their second reader, row 367, moved to milestone 10 |
| the opt-in `LIBRARY` entries | milestone 10 | they wait on row 367's measured lines |

**What it gives the rows after it.** `MathBinary` is the node row 356's `atan2` is built on
(`VARKA-356.md` section 12). Row 357 needs nothing of this row that is not merged.

**What must be merged before it starts.** Nothing. 358a2 starts from master.

## 2. What a builder must know

**Terms.** A *kernel* is the class Varka emits for one shape of expressions; it computes on
vector *lanes* and falls back to Spark's row engine when it declines. A *per-lane call* (the
plans' `LANE_CALL`) reads each lane out of the vector, passes it to a scalar Java method and
writes the result back; the work around the call stays in vectors. A *port* (`PORT`) is fdlibm
5.3's C function written as IR nodes, so that no call is made. The *word* of a node is its
validity: one bit a row, 0 for null.

**How a per-lane call is exact.** The kernel calls the same static method that Spark's generated
code calls, in the same JVM. HotSpot answers a `java.lang.Math` method from one routine in the
interpreter, C1 and C2 (`VARKA-345.md` item 0.3), so the kernel's lanes are Spark's bits.

**The names this part reads** (all on master, each checked in section 3):

| name | where | meaning |
| :--- | :--- | :--- |
| `MathFn` | `VarkaVectorIR` | the function of a call node; each member names `owner()` and `method()` |
| `MathUnary(MathFn fn, VarkaVectorIR child)` | `VarkaVectorIR` | a one-operand call, or the lanewise `SQRT` |
| `emitMathLaneCall` | `VarkaVectorWalk` | unrolls `v.lane(k)`, the static call and `v.withLane(k, r)` over the baked lane count |
| `NO_BAKED_LANES_FOR_A_CALL`, `Kind.MATH_CALL` | `VarkaKernelPlan` | the refusal of a call at a width with no baked lane count |
| `FloatingFault.MATH_OTHER_CLASS` | `VarkaEmitOptions` | the planted fault: the call names the other of `Math` and `StrictMath` |
| `VarkaSameAnswer` | catalyst main | the one rule for "the same answer"; its `Step.Arith(left, right, eitherPayload)` says a NaN made from two NaN operands may carry either payload |
| `Fma(a, b, c)` | `VarkaVectorIR` | the template for a node of several operands whose word is the AND of theirs |

**The names this part adds:**

| name | meaning |
| :--- | :--- |
| `MathFn.POW`, `MathFn.HYPOT`, `MathFn.binary()` | the two-operand members and the flag that tells them |
| `record MathBinary(MathFn fn, VarkaVectorIR left, VarkaVectorIR right, int hash)` | `fn(left, right)` over two `DOUBLE` operands, a per-lane call, null where either operand is |
| `VarkaDescriptors.DOUBLE_FN2` | the `(DD)D` method type |
| canonical form `(math2:<FN> <left> <right>)` | the node's text in `VarkaVectorIR.canonical` and `VarkaCanonicalIr` |

## 3. The admission check

Each line is a fact the design rests on and the command that prints it. Run them from the
repository root; a builder stops if one prints something else.

1. `pow`, `power` and `hypot` decline today, naming this row.

        grep -c 'Map.entry(Pow.class, new Owner("pow", 358))' sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaMathCompiler.java

   prints `1`. The same grep with `Hypot.class, new Owner("hypot", 358)` prints `1`.
2. No two-operand call node exists: `git grep -c 'MathBinary' -- sql/catalyst/src sql/core/src`
   prints nothing.
3. Spark's code: `Pow` generates `java.lang.StrictMath.pow(c1, c2)` and `Hypot` takes the base
   class's `java.lang.Math.hypot(c1, c2)`.

        grep -n 'StrictMath.pow\|extends BinaryMathExpression(math.hypot' sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/expressions/mathExpressions.scala

   prints two lines for `Pow` (its base class's argument and its `doGenCode`) and one for
   `Hypot`.
4. `Fma` is in every switch a new value node must join: `git grep -lw 'Fma' -- sql/catalyst/src`
   prints 22 files (8 under `src/main`, 14 under `src/test`). These are the sites of step 4 of
   the build sheet.
5. The emitter's helper for a two-operand word exists:
   `grep -c 'static void emitAndWord(CodeBuilder cb, Slots s, int own, int a, int b)'` on
   `VarkaVectorWalk.java` prints `1`.
6. The built copy exists and is not merged: branch `varka-358a2-r2` of
   `/home/max/proj/vecbricks-varka`, seven commits from `b25a4f3c176` to `a933f982886` on top of
   `79d36b86965`.

        git -C /home/max/proj/vecbricks-varka diff --shortstat 79d36b86965..varka-358a2-r2

   prints `33 files changed, 468 insertions(+), 75 deletions(-)`.

What could not be checked without a JVM is in section 9.

## 4. The design

### 4.1 The members, and which class each names

| member | owner (internal name) | method | Spark's generated code |
| :--- | :--- | :--- | :--- |
| `POW` | `java/lang/StrictMath` | `pow` | `java.lang.StrictMath.pow(c1, c2)` |
| `HYPOT` | `java/lang/Math` | `hypot` | `java.lang.Math.hypot(c1, c2)` |

**Decision: a member names the class Spark's generated code names.** Branch `varka-358a2-r2` and
`VARKA-345.md` 2.1 give `HYPOT` the owner `java/lang/StrictMath`, "which `Math.hypot` delegates
to". That is exact on JDK 25 and is a statement about one JDK. The evidence that it does not
last: on this laptop the JDK 26 runtime holds an intrinsic for `Math.sinh` and the JDK 25
runtime does not.

    grep -a -c '_dsinh' /usr/lib/jvm/java-26-openjdk-amd64/lib/server/libjvm.so
    grep -a -c '_dsinh' /usr/lib/jvm/java-25-openjdk-amd64/lib/server/libjvm.so

The first prints a count above 0 and the second prints `0` (run on 28 November 2026; the JDK 26
library also holds the string `StubRoutines::dsinh`). So a method that delegates on one JDK is a
host routine on the next, and a kernel that calls `StrictMath` where Spark calls `Math` would
then answer other bits than Spark, silently: the fallback cannot catch a wrong answer. Calling
the class Spark's code names is exact on every JDK and costs nothing on JDK 25, where C2 inlines
the delegation. The exact `pow` is `StrictMath.pow`, fdlibm's weak branch included, so it needs
no guard and no exact-exponent nodes: those belong to the opt-in form (`m8/PLAN.md` 2.7.1).

### 4.2 The node

    record MathBinary(MathFn fn, VarkaVectorIR left, VarkaVectorIR right, int hash)
        implements VarkaVectorIR {
      public MathBinary {
        if (!fn.binary()) {
          throw VarkaErrors.illegalArgument(fn + " takes one operand, a MathUnary's");
        }
        if (left.laneType() != LaneType.DOUBLE || right.laneType() != LaneType.DOUBLE) {
          throw VarkaErrors.illegalArgument(fn + " takes DOUBLE operands, as Spark's function "
              + "does, not " + left.laneType() + " and " + right.laneType());
        }
        hash = hashOf(fn, left, right);
      }
      public MathBinary(MathFn fn, VarkaVectorIR left, VarkaVectorIR right) {
        this(fn, left, right, 0);
      }
      @Override public int hashCode() { return hash; }

      @Override
      public VarkaNodeProps props() {
        // Two extracts and an insert a lane, at most eight double lanes at 512 bits; the scalar
        // calls between them are no vector op.
        return new VarkaNodeProps(NEVER, false, STRICT, 24,
            getClass().getSimpleName() + '/' + fn + '/' + laneType(), FILLS_NOTHING,
            RESTRICTS_NOTHING, LongNarrowReader.NONE);
      }
    }

- It is its own record and not a second child on `MathUnary`: every walk that knows `MathUnary`'s
  one child would read such a node wrongly. The arity is `MathFn.binary()`, which both
  constructors check: `MathUnary` refuses a binary member with `fn + " takes two operands, a
  MathBinary's"`.
- `laneType()` is `LaneType.DOUBLE`. Operands are in Spark's order: `pow(x, y)` is
  `MathBinary(POW, x, y)`.
- Null-intolerant: `STRICT`, the word is the AND of the operands' words, as `Fma`'s is. No input
  nulls a lane: `pow(-1.0, 0.5)` is a NaN, not a null.
- Range analysis answers `VarkaValueRange.UNKNOWN`, as for `MathUnary`.
- The branch was written before row 489 moved a node's properties into `props()`. Its arms in
  `VarkaEmitBudget` (weight 24) and `VarkaEmitCost` (the cost kind) are not copied: `props()`
  above holds both.

### 4.3 The lowering

A `MathBinary` is refused at a width with no baked lane count exactly as a one-operand call is:
in `VarkaKernelPlan`, the loop that returns `Kind.MATH_CALL` also takes
`node instanceof VarkaVectorIR.MathBinary`. The emitter, in `VarkaVectorWalk` beside
`emitMathLaneCall`, takes no local variable. A double is two stack slots, so the stack moves
are the category-2 forms; the comment on each line is the stack after it:

    private static void emitMathBinary(CodeBuilder cb, MathBinary n, boolean dense,
        Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
      emitValue(cb, n.left(), dense, analysis, s, computed);
      emitValue(cb, n.right(), dense, analysis, s, computed);
      line(cb, analysis, n);
      Lane lane = analysis.laneOf(n);
      if (lane != Lane.DOUBLE || analysis.lanes == 0 || analysis.lane.bits != Long.SIZE) {
        throw VarkaErrors.illegalState("a per-lane " + n.fn() + " needs a double vector at a "
            + "baked lane count of a 64-bit drive lane, not " + lane + " at " + analysis.lanes);
      }
      String called =
          analysis.options.floatingFault() == VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS
              ? otherClass(n.fn().owner()) : n.fn().owner();
      ClassDesc owner = ClassDesc.ofInternalName(called);
      cb.swap();                                                  // [b, a]
      for (int k = 0; k < analysis.lanes; k++) {
        cb.dup2();                                                // [b, acc, b, acc]
        cb.loadConstant(k);
        cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [b, acc, b, x]
        cb.dup2_x1();                                             // [b, acc, x, b, x]
        cb.pop2();                                                // [b, acc, x, b]
        cb.loadConstant(k);
        cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [b, acc, x, y]
        cb.invokestatic(owner, n.fn().method(), DOUBLE_FN2);      // [b, acc, r]
        cb.loadConstant(k);                                       // [b, acc, r, k]
        cb.dup_x2();                                              // [b, acc, k, r, k]
        cb.pop();                                                 // [b, acc, k, r]
        cb.invokevirtual(lane.vector, "withLane", DOUBLE_WITH_LANE);  // [b, acc']
      }
      cb.swap();                                                  // [r, b]
      cb.pop();                                                   // [r]
      if (!dense && s.ownWord.contains(n)) {
        emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.left()), s.wordRef.get(n.right()));
      }
    }

Why it is right: `acc` starts as `a` and lane `k` of `acc` is still `a`'s when it is read, since
only lanes below `k` have been replaced. Every lane is called, a null lane's too: the call is
pure and the word discards the answer. `VarkaDescriptors.DOUBLE_FN2` is
`MethodTypeDesc.of(CD_double, CD_double, CD_double)`.

### 4.4 Two NaN operands: the one place the bits are not fixed

fdlibm's `pow` and `hypot` answer the sum `x + y` where both operands are NaN. Which payload a
sum of two different NaNs keeps is the processor's rule over the order the JIT gives the
operands, and the interpreter and C2 do not agree on it. The branch measured it on one JVM:
`hypot(0xffffffffffffffc0, 0xffffffffffffffff)` gave `0x7fffffffffffffc0` in the kernel and
`0x7fffffffffffffff` in the suite's scalar call of the same method (`VARKA-356.md`, the branch's
record of 358a2). So Spark's own answer there is either NaN, by how its code was compiled, and
no kernel can match one of them on every run.

The rule, in `VarkaSameAnswer` and nowhere else (the pre-commit lint refuses a hand-written NaN
comparison in a suite):

- IR front: `case VarkaVectorIR.MathBinary m -> new Step.Arith<>(m.left(), m.right(), true);`
- Catalyst front, beside the test for `Rint`: an expression that is a `Pow` or a `Hypot` answers
  `new Step.Arith<>(p.left(), p.right(), true)`.

`eitherPayload = true` means: where both operands are NaN with different bits, the answer is a
NaN and either payload passes; every other lane is compared bit for bit. One NaN operand, or two
with equal bits, stays bit for bit.

### 4.5 The compiler

In `VarkaMathCompiler.arm`, two arms and one helper; nothing declines by name beyond what
`operand` already declines (a value computed on another lane):

    case Pow f -> () -> call2(MathFn.POW, f.left(), f.right(), inputs, literals, sink);
    case Hypot f -> () -> call2(MathFn.HYPOT, f.left(), f.right(), inputs, literals, sink);

    /** {@code fn(x, y)}, a per-lane call over the two double operands in Spark's order. */
    private static Optional<VarkaVectorIR> call2(MathFn fn, Expression x, Expression y,
        VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
      Optional<VarkaVectorIR> left = operand(x, inputs, literals, sink);
      if (left.isEmpty()) {
        return left;
      }
      return operand(y, inputs, literals, sink).map(r -> new MathBinary(fn, left.get(), r));
    }

A literal exponent (`power(x, 3.0D)`) is a literal slot through `operand`, so two queries that
differ in the exponent share one class.

### 4.6 Edge cases

| case | answer | held by |
| :--- | :--- | :--- |
| a null in either operand | null | the fixed vectors over four null patterns, the second column nulled one row on |
| both operands NaN, different bits | a NaN, either payload | 4.4; `VarkaSameAnswer` |
| `pow(1, NaN)`, `pow(+-1, +-inf)` | NaN, Java's answer, not C99's 1 | the fixed vectors: the method itself is called |
| `pow` with `x` within `2^-20` of 1 and `abs(y)` above `2^31` (fdlibm's weak branch) | `StrictMath.pow`'s bits | the pair draw of 5.1 step 7 |
| negative `x`, integral and non-integral `y` | `StrictMath.pow`'s bits | the pair draw |
| two 64-bit lanes (128 bits), eight lanes | the same bits | the fixed vectors at `lanesOverride` 2 and 8 |
| a width with no baked lane count (`validityByWidth=false`, `lanesOverride=16`) | the compiler declines, Spark answers | `skips.tsv` lines of step 9 |
| a batch with no live row | no lane is read | the null pattern "all" |

## 5. The parts

### 5.1 Part 358a2

- **Title:** `[VARKA-358] Fuse pow and hypot bit for bit through a two-operand call`
- **Branch:** `varka-358a2-r3`, from master (`varka-358a2-pow-hypot` and `varka-358a2-r2` exist;
  do not reuse them).
- **Builder:** full strength, before 1 December, for step 6 and for 4.4 (section 8 says why
  those two and no other step).
- **Size:** about 480 counted lines (the branch's diff is 468 added and 75 removed over 33
  files, 107 of them its plan record, which is replaced by this file's section 11).
- **Starts from:** master. `git cherry-pick b25a4f3c176..a933f982886` from the main clone
  conflicts in every exhaustive switch, since master gained records and `props()` since
  23 November; resolve each by keeping master's arms and adding `MathBinary`'s. Or write the
  steps below by hand: every step is written out here and none needs the branch.

**B0, the premises.** Section 3's lines 1 to 5 print what they say, and
`git branch --list varka-358a2-r3` prints nothing.

**Steps.**

1. `VarkaVectorIR.MathFn`: a `binary` field, a three-argument constructor, the two-argument one
   passing `false`, `public boolean binary()`, and the members of 4.1 after `CBRT`. Extend the
   enum's Javadoc: `POW` is the method Spark's code names; `HYPOT` is `Math.hypot`, Spark's,
   which is fdlibm's on JDK 25.
2. `VarkaVectorIR.MathUnary`: refuse a binary member (4.2).
3. `VarkaVectorIR.MathBinary`: the record of 4.2, placed after `Fma`; add it to `permits`.
4. Every switch the compiler then names (`build/sbt catalyst/Test/compile` lists them). In each,
   `MathBinary` sits beside `Fma` and answers as this table says:

    | file | arm |
    | :--- | :--- |
    | `VarkaVectorIR` `laneType` | `LaneType.DOUBLE` |
    | `VarkaVectorIR` `childrenOf`, `withChildren` | `{n.left(), n.right()}`; `new MathBinary(n.fn(), children[0], children[1])` |
    | `VarkaVectorIR` both canonical forms | `"(math2:" + n.fn().name() + " " + left + " " + right + ")"` |
    | `VarkaVectorIR` the grouped arms that list `MathUnary _, Fma _` | add `MathBinary _` to the group |
    | `Analysis` | `case MathBinary n -> { }` in the refusal walk; `analyzeOp(node, false, n.left(), n.right())` in `analyze` |
    | `Slots` | `case MathBinary x -> { }` |
    | `VarkaVectorWalk` | `case MathBinary n -> emitMathBinary(...)`; add `POW, HYPOT` to the "is a per-lane call" arm of `emitMathUnary`'s operator switch |
    | `VarkaKernelPlan` | the `MATH_CALL` refusal (4.3); and the one grouped arm that holds `Fma _`, at the line that reads `VarkaVectorIR.BitCount _, VarkaVectorIR.MathUnary _, VarkaVectorIR.Fma _,` (`grep -c 'Fma _'` on the file prints `1`): add `VarkaVectorIR.MathBinary _` after `Fma _` |
    | `VarkaRangeAnalysis` | `VarkaValueRange.UNKNOWN` |
    | `VarkaSameAnswer` | 4.4, both fronts |
    | `VarkaChronoCompiler` | the grouped arm beside `Fma _` |
    | `VarkaDescriptors` | `DOUBLE_FN2` |

5. `VarkaVectorWalk.emitMathBinary` (4.3) and `VarkaMathCompiler` (4.5); rewrite the class
   Javadoc's paragraph on row 358 to say `pow` and `hypot` fuse.
6. Test fixtures of a new node, each beside `Fma`'s entry (`m8/VARKA-489.md`, "Adding a node,
   after 489c", steps 4 and 5): `VarkaReference` (a `mathDouble2(MathFn, double, double)` that
   calls `StrictMath.pow` and `Math.hypot` **by name**, never through `fn.owner()`, and a
   `MathBinary` arm that is null where either operand is); `VarkaIrGrammar.boundsOf`;
   `VarkaGuardSpecs`; `VarkaWordCensus` (pure over both operands); `VarkaSmtNodes` (an entry
   "a floating function of two operands: the prelude has no double as a value");
   `VarkaCanonicalIr` (`case "math2"`); `VarkaReproductionSuite` (one `MathBinary` in its tree
   of every node type); `VarkaVectorIRSharingSuite` (its test "every node with a child caches
   the hash its components give, last" builds one instance of every record by reflection, in
   `anyNodeOf`, trying the first six constants of each enum; `POW` and `HYPOT` come later, so
   with that bound no `MathBinary` is built and the test fails. Make the loop
   `for (int k = 0; k < 6; k++)` read `k < VarkaVectorIR.MathFn.values().length`, with the
   comment "Every constant of the IR's largest enum, MathFn, whose two-operand members come
   last and are the only ones MathBinary takes (VARKA-358)."); and in the Scala suites
   `VarkaLaneTypeSuite` (the floating-only lists, an instance recipe, an emit at `DOUBLE` with
   `withLanesOverride(8)`), `VarkaWithChildrenSuite` and `VarkaIrFuzzSuite` (the undrawn
   lists, and a rebuild test), `VarkaEmitCostSuite` (`awaitingRefit` gains `"MathBinary"`),
   `VarkaEmitterBudgetSuite` (a register row
   `(new MathBinary(MathFn.HYPOT, dc, dc), 1, 0, VarkaMatrix.base.withLanesOverride(8))`),
   `VarkaRangeAnalysisSuite` (`admissible` and the walk).
7. `VarkaMathExactSuite.java` (catalyst, `src/test/java`, package `...codegen.varka`). On
   master `6dafb8bd2f6` the file is byte for byte the one branch `varka-358a2-r2` started from
   (both compare equal to the copy at `79d36b86965`), so the branch's pieces go in as they are;
   the one thing adapted is the NaN comment of piece e (`hypot` calls `Math`, 4.1). The pieces,
   each with its place in the file. Another part may have merged first and added a member or a
   cell beside these; the places below are named by what they follow, and hold either way.

   a. Imports: `java.util.OptionalLong` after `java.util.Locale`, and
      `org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathBinary` after
      the import of `VarkaVectorIR.LiteralSlot`.
   b. A constant, after `BATCH`:

            /**
             * The sampled inputs a function under a planted fault, about 2^20: the other
             * class's method differs on thousands of inputs in a million where it differs at
             * all, so a sixteenth of the differential's draws sees it, and the suite stays
             * inside its watchdog with 20 functions.
             */
            private static final int PLANT_SAMPLES = SAMPLES >> 4;

   c. `enum Domain` gains `POW` as its last member. The comment of the column `B` becomes
      "The second column: the base of {@code log(b, x)}, or the second operand."
   d. Two cells at the end of the list that `functions(fault)` returns (on master, after the
      cell `log(b, x)`):

            new Fn("pow", new MathBinary(MathFn.POW, X, B), new long[0], 2,
                (c, y) -> StrictMath.pow(c, y), Domain.POW, true, false),
            new Fn("hypot", new MathBinary(MathFn.HYPOT, X, B), new long[0], 2,
                (c, y) -> Math.hypot(c, y), Domain.PLAIN, false, false)

      The fifth component is the domain, the sixth `classesDiffer`: `Math.pow` is a stub on
      x86 where Spark calls `StrictMath.pow`, and `Math.hypot` delegates to `StrictMath.hypot`
      on JDK 25, so the planted other class moves `pow` and not `hypot`.
   e. In `mismatch`: the text of `at` reads `", " + hex(b)` in place of `", base " + hex(b)`,
      and between the `if (!valid)` block and the last `return` goes:

            if (f.root() instanceof MathBinary && VarkaSameAnswer.sameAnswer(f.root(),
                Double.doubleToRawLongBits(want), got, operands(f.root(), want, x, b))) {
              // Two NaN operands: fdlibm's hypot and pow answer a sum of the two, and the same
              // method answered x's payload in the kernel and y's in this scalar call on one
              // JVM (VARKA-358.md 4.4), so Spark's own answer is either NaN: the open NaN of
              // VarkaSameAnswer's row level.
              return null;
            }

   f. The helper `operands`, a new method directly after `mismatch`. It is the row
      `VarkaSameAnswer` reads: the root's value is Spark's answer, the two columns' values
      are the row's inputs, any other node has no value, and no condition holds.

            /**
             * The row {@link VarkaSameAnswer}'s rule reads: Spark's answer {@code want} at
             * {@code root}, the two columns' values below it, and no condition.
             */
            private static VarkaSameAnswer.IrRow operands(VarkaVectorIR root, double want,
                double x, double b) {
              return new VarkaSameAnswer.IrRow() {
                @Override public OptionalLong value(VarkaVectorIR node) {
                  return node.equals(root) ? OptionalLong.of(Double.doubleToRawLongBits(want))
                      : node.equals(X) ? OptionalLong.of(Double.doubleToRawLongBits(x))
                      : node.equals(B) ? OptionalLong.of(Double.doubleToRawLongBits(b))
                      : OptionalLong.empty();
                }

                @Override public boolean holds(VarkaVectorIR.Cond cond) {
                  return false;
                }
              };
            }

      `VarkaSameAnswer.IrRow` and `sameAnswer(VarkaVectorIR root, long want, long got, IrRow
      row)` are on master (`grep -c 'public interface IrRow'` on `VarkaSameAnswer.java`
      prints `1`).
   g. `powDraw`, a new method directly before `ownDraw`:

            /**
             * {@code pow}'s own hard pairs: {@code x} within {@code 2^-20} of 1 with
             * {@code |y|} past {@code 2^31}, fdlibm's weak branch; a negative {@code x} with an
             * integral {@code y} and with a non-integral one; and an integral {@code y} over
             * any {@code x}.
             */
            private static double[] powDraw(SplittableRandom rnd) {
              double sign = rnd.nextBoolean() ? 1.0 : -1.0;
              return switch (rnd.nextInt(4)) {
                case 0 -> new double[] {
                    1.0 + sign * Math.scalb(rnd.nextDouble(), -20 - rnd.nextInt(33)),
                    (rnd.nextBoolean() ? 1.0 : -1.0)
                        * Math.scalb(1.0 + rnd.nextDouble(), 31 + rnd.nextInt(30))};
                case 1 -> new double[] {-rnd.nextDouble(0.0, 1e3), rnd.nextInt(-64, 65)};
                case 2 -> new double[] {-rnd.nextDouble(0.0, 1e3), rnd.nextDouble(-64.0, 64.0)};
                default -> new double[] {
                    Double.longBitsToDouble(rnd.nextLong()), rnd.nextInt(-1100, 1100)};
              };
            }

      In `ownDraw`, the arm `case UNIT, PLAIN ->` becomes `case UNIT, PLAIN, POW ->` (its
      comment gains "; pow's pairs are drawn by powDraw"): the arm only has to exist, since
      the loop of piece h never asks `draw` for `pow`'s own draw.
   h. `sampledMismatches` takes the number of inputs and draws `pow`'s pairs together. Its
      signature becomes

            private static long sampledMismatches(Fn f, VarkaEmitOptions options, int samples,
                List<String> firstFew) {

      `perDraw` reads `samples` in place of `SAMPLES`, and the loop that fills the columns,
      which on master fills one column after the other, becomes row by row:

            for (int i = 0; i < BATCH; i++) {
              if (f.domain() == Domain.POW && d == 4) {
                double[] xy = powDraw(rnd);
                cols[0].data().set(ValueLayout.JAVA_DOUBLE, i * 8L, xy[0]);
                cols[1].data().set(ValueLayout.JAVA_DOUBLE, i * 8L, xy[1]);
              } else {
                for (Col col : cols) {
                  col.data().set(ValueLayout.JAVA_LONG, i * 8L, draw(f, d, rnd));
                }
              }
            }

      `d == 4` is the last of the `DRAWS` draws, the one `draw` gives to the function's own
      domain. The two callers pass the count: `sampledDifferential` passes `SAMPLES`, and
      `otherClassIsCaught` passes `PLANT_SAMPLES`.
   i. `fixedVectors()`: the array `edges` gains `0x1p31, -0x1p31` after `0.5`.
   j. Comments, so that the file says what it does: the class Javadoc's sentence on raw bits
      gains "The one exception is a two-operand function over two NaNs, whose answer the
      same method gave as either operand's payload on one JVM; there two NaNs agree, by
      {@link VarkaSameAnswer}'s row level."; the Javadoc of `Code` and of `Fn` say "a
      two-operand function" where they say `log(b, x)` alone; the Javadoc of
      `fixedVectorFailures` says the second column is also `y` of `pow` and `hypot`; the
      Javadoc of `otherClassIsCaught` adds `Math.pow` against `StrictMath.pow` to the
      functions that must fail and `hypot` to those the plant leaves alone.
8. `VarkaMathCompilerSuite`: move `pow(x, y)` and `hypot(x, y)` from `FUNCTIONS` to `FUSED`
   (the test's count of 27 does not move). `VarkaCoverageSuite`, family "Math functions":

        Row("pow(x, x2)", "exact: a per-lane StrictMath.pow call, as Spark's code makes, "
          + "fdlibm's weak branch included",
          math = Some(MathCell(exactForms.head, operator = Some(VarkaMathBinding.Operator.POW)))),
        Row("power(x, 3.0D)", "the alias of pow; the constant exponent a literal slot",
          math = Some(MathCell(exactForms.head))),
        Row("hypot(x, x2)", "exact: a per-lane Math.hypot call, as Spark's code makes",
          math = Some(MathCell(exactForms(2), operator = Some(VarkaMathBinding.Operator.HYPOT)))),

9. `sql/varka/matrix/skips.tsv`: for each of the three rows, two lines, copied from the lines of
   `Math functions: expm1(x) matches the row engine under both consumers` (one under
   `validityByWidth=false`, one under `lanesOverride=16`) with the SQL replaced and the reason's
   list of functions reading `(pow, hypot)` and `(VARKA-358)`. The file is tab separated, five
   fields a line. The first of the six lines, with `<TAB>` standing for one tab character:

        validityByWidth=false<TAB>VarkaCoverageHarnessSuite<TAB>Math functions: pow(x, x2) matches the row engine under both consumers<TAB>fails<TAB>validityByWidth=false leaves no baked lane count, and a per-lane math call (pow, hypot) is unrolled over the baked double lanes, so the compiler declines the row (VARKA-358); the row engine answers it

   The test's name is the coverage row's SQL, exactly as step 8 writes it, between
   `Math functions: ` and ` matches the row engine under both consumers`.
10. `VarkaMathBaselineBenchmark`: `pow(P, Y)`, `hypot(X, Y)` and `pow(P, 3.0D)` become
    `Fusion.WHOLE`; correct the class comment's sentence that lists the `NONE` sections.
11. `sql/varka/plans/m8/census_curated.txt`, three lines replaced:

        pow|double|double|double|done|358|exact: a per-lane StrictMath.pow call, fdlibm's weak branch included; the guard and exact nodes are the opt-in form's (VARKA-358)
        power|double|double|double|done|358|alias of pow (VARKA-358)
        hypot|double|double|double|done|358|exact: a per-lane Math.hypot call, as Spark's code makes (VARKA-358)

12. The plan: this file replaces nothing on master, so add it as
    `sql/varka/plans/m8/VARKA-358.md` with section 11 filled; in `PLAN.md` open row 358's text
    with the part's line (section 11 gives it).

**The tests, and the failure only each catches.**

| suite | what it holds | the failure only it catches |
| :--- | :--- | :--- |
| `VarkaMathExactSuite` (JUnit, own JVM) | `pow` and `hypot` against Spark's code as scalar Java over 2^24 sampled pairs, the fixed vectors at 2 and 8 lanes over nulls, the planted other class | a call of the wrong class or with swapped operands; a word that forgets one operand |
| `VarkaMathCompilerSuite` | the fused and declined tables | a function that fuses with no test, or declines with another reason |
| `VarkaSameAnswerContractSuite` | the open-NaN rule at both fronts | a two-NaN lane compared bit for bit, which fails one run in some |
| the registry suites of step 6 | the node in every enumeration | a switch or a list that lacks the node |
| `VarkaCoverageSuite`, then the coverage differential in the gate | the three rows against the row engine | an operand cast or a null the unit suite does not build |

**The commands, in order.** Every sbt line is run as

    JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1 build/sbt '<task>'

and is done when sbt prints `[success]`.

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `catalyst/testOnly *VarkaMathExactSuite *VarkaMathCompilerSuite *VarkaReproductionSuite
   *VarkaSameAnswerContractSuite *VarkaVectorIRSharingSuite`: the JUnit summary reads
   `Failed 0, Errors 0`, and each of the five suites runs as many tests as before the part,
   since the part adds cells and cases and no test method. Read the count before the first
   edit, for each suite's file `<F>`: `grep -c '^  @Test$' <F>`. On master `6dafb8bd2f6` the
   five print `5`, `8`, `26`, `4` and `7`; a part of row 357 merged first makes the first
   larger. A suite that runs fewer tests than its count has skipped some: read why.
3. `catalyst/testOnly *VarkaLaneTypeSuite *VarkaWithChildrenSuite *VarkaIrFuzzSuite
   *VarkaEmitCostSuite *VarkaEmitterBudgetSuite *VarkaRangeAnalysisSuite *VarkaSmtNodesSuite
   *VarkaNodePropsSuite *VarkaCoverageSuite`: `All tests passed.`
4. `python3 dev/varka_push_check.py --no-jvm`: no finding of rule R1 names `MathBinary`.
5. `dev/varka_matrix.sh --config validityByWidth=false --config lanesOverride=16 --suites
   VarkaCoverageHarnessSuite,VarkaCoverageDifferentialSuite`: no failing test and no stale line.
6. The planted checks, each run once and reverted: with `HYPOT`'s arguments swapped in
   `emitMathBinary` (`x` and `y` read in the other order) the exact suite must fail `pow` and
   pass `hypot`, which is symmetric; with the `emitAndWord` call removed it must report
   "a null operand answered valid".
7. `dev/varka_ops/pre-pr-slot.sh <worktree>`: `pre-pr: passed on <sha>`. It regenerates
   `coverage.json`, the docs' blocks, `emitted_bytes.json` and `census.tsv`; read the diff and
   see that only the three rows, their shapes and the three census lines moved.

**Done when** the pull request is merged with a green Build and a green option matrix, and
`python3 dev/varka_census.py --summary` reads three more entries fused than before it.

**Not here.** No `atan2` (row 356's part). No change to `ASIN`, `ACOS` or `ATAN`'s owner
(part 356b of `VARKA-356.md` 12.6). No allocation window for a two-operand call (section 9,
item 5). No fuzz production: `MathBinary` joins the undrawn lists. No port, no
emit flag, no `LIBRARY` form. No results file: the three sections' numbers are 358r's.

### 5.2 Part 358r

- **Title:** `[VARKA-358] Refresh the math baseline's runner results with the family fused`
- **Branch:** `varka-358r-results`, from master, after 358a2, row 356's `atan2` part and row
  357's two parts are merged. **Builder:** Sonnet-class.
- **Size:** results and provenance files (not counted) and about 60 plan lines.

**B0.** This prints `0`:

    grep -c 'Fusion.NONE' sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaMathBaselineBenchmark.java

That is, every section of the class fuses. If it prints more, a fusing part is not merged:
wait for it. The one exception: a function that `VARKA-357.md` section 11 records as left out
of 357a2 keeps its `Fusion.NONE`. Then the count must equal the number of functions that
section names, 358r goes on, and its outcome says which sections are still the row path's.

**Steps.**

1. Open the pull request with the plan lines only (section 7's predictions restated in section
   11 as "registered"), so that the runs have a pull request number.
2. Dispatch the class at both widths, as `sql/varka/skills/benchmarking.md` writes it:

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaMathBaselineBenchmark -f expected-cpu="AMD EPYC 7763"
        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaMathBaselineBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16"

   A run that drew another CPU fails before the build, at the step "Probe the machine's CPU
   and vector datapath", with `CPU mismatch!`. Do not dispatch again: the workflow
   `varka-bench-cpu-retry.yml` reruns the failed job an hour later, up to six attempts of the
   one run. Wait for it (`gh run watch <run> -R vecbricks/varka`, or look again later).
   Dispatch again only after its sixth attempt failed, which the retry workflow reports as
   "gave up: attempt 6 of 6 is the cap". A second dispatch before that measures twice.
3. Bring each green run's files into the tree. A run with `pr` set commits nothing; its files
   are the run's artifact, one tar. The run's id is the first column of
   `gh run list -R vecbricks/varka --workflow benchmark.yml --limit 5`. For each of the two
   runs, into a new empty directory `<dir>` outside the worktree:

        gh run download <run> -R vecbricks/varka -n benchmark-results-1-VarkaMathBaselineBenchmark-25-2.13-1 -D <dir>
        tar -xf <dir>/benchmark-results-25-2.13.tar -C <dir>
        ls <dir>/sql/core/benchmarks

   The artifact's name is `benchmark-results-`, the class's place in the dispatch and its
   name, the JDK, the Scala version and the split. `ls` prints two files, the plain names a
   CI run always writes: `VarkaMathBaselineBenchmark-jdk25-results.txt` and
   `VarkaMathBaselineBenchmark-jdk25-provenance.txt`. Read the provenance file first: its
   `cpu:` line must hold `AMD EPYC 7763`, and its `inputs:` line tells the two runs apart
   (`extra-java-options=<none>` or `extra-java-options=-XX:MaxVectorSize=16`). Then copy each
   file over the committed runner file of its width, under `sql/core/benchmarks/`:

    | the run's `inputs:` line ends | the tar's file | is committed as |
    | :--- | :--- | :--- |
    | `extra-java-options=<none>` | `...-jdk25-results.txt` | `VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-results.txt` |
    | `extra-java-options=<none>` | `...-jdk25-provenance.txt` | `VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-provenance.txt` |
    | `...-XX:MaxVectorSize=16` | `...-jdk25-results.txt` | `VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt` |
    | `...-XX:MaxVectorSize=16` | `...-jdk25-provenance.txt` | `VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-128bit-provenance.txt` |

   The whole file is replaced, on purpose: the run did not set `sections`, every section of
   the class was measured again on one machine, and the committed provenance's `spliced:`
   notes describe sections that are gone with it. Add no file under the plain name. Then
   `git status --short sql/core/benchmarks` lists exactly the four files as modified.
4. Commit the four files, and post each run's link on the pull request.
5. Compare with the committed baseline, and the same for the 128-bit file:

        python3 dev/varka_bench_diff.py --git master sql/core/benchmarks/VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-results.txt

   Score section 7's predictions from the two outputs into
   section 11 of the three rows' plans, each as right, wrong or right in part with the numbers.

**Done when** the four files are committed from runs on an AMD EPYC 7763 and each prediction of
section 7 carries its score. **Not here:** no code; a prediction that fails is recorded, and a
repair is a new row.

## 6. Tests, proofs, fuzzing and coverage

No proof file: a per-lane call is exact by calling the method, not by a bound. The IR fuzzer
does not draw `MathBinary` (the undrawn lists; question 3). The Spark-level fuzzer draws no math
function today, and this part does not change that. Coverage: three rows, each
`"verified": "differential"` once regenerated. JaCoCo and the mutation run do not apply: the new
branches are one `if` in a constructor and one in the emitter, each with a planted check above.

## 7. Measurement, and predictions registered before any run

The sections exist and their row-path baselines are committed
(`VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and its `-128bit-` companion:
62 sections each, `pow(p, y)`, `hypot(x, y)` and `pow(p, 3.0)` among them, each with and without
nulls). No arm is added: the per-lane call has no losing arm to keep. Registered now, for 358r
to score on the EPYC 7763 at 256 and at 128 bits:

1. No existing shape's bytes move (358a2's regeneration scores it: yes or no).
2. `pow(p, y)`, `hypot(x, y)` and `pow(p, 3.0)`, with and without nulls: "varka on" within 0.8
   to 1.3 times the row path's best time, at both widths (`VARKA-345.md` section 4, prediction
   2: a lone call gains nothing on the call).
3. `VarkaMathExactSuite`'s time grows by the two new functions' share: 20 cells against 18,
   so under 1.2 times its time before the part on the same machine.

## 8. Who builds it

| part | builder | why |
| :--- | :--- | :--- |
| 358a2 | full strength, before 1 December | two reasons remain after review 1. Step 6: a new IR record's test fixtures, in fourteen test files, are lists the type checker does not name, so a missed one shows only as a red suite whose message has to be traced to its list. And 4.4: the rule about what the JIT leaves open is added to `VarkaSameAnswer` at both fronts, and a builder that "fixes" a red two-NaN lane by comparing NaNs in a suite, or by widening the rule, would get it wrong without any test saying so. Steps 1 to 5 and 7 to 12 are mechanical: their code is written out, step 7's included |
| 358r | Sonnet-class | two dispatches, four files, a diff and a table |

## 9. Risks, and what only a JVM settles

1. **The cherry-pick's conflicts hide a missed arm.** Held by step 4's compile, by
   `dev/varka_push_check.py --no-jvm` (rule R1 reads the registries as text) and by command 3.
2. **`Math.hypot` on a later JDK.** With `HYPOT` naming `java/lang/Math` the kernel follows
   Spark on every JDK. Not settled here: that `Math.hypot` and `StrictMath.hypot` agree on
   JDK 25 at every tier. `VARKA-356.md` item 0.3 measured it on 2^20 inputs; the exact suite's
   other-class plant asserts it again (`hypot` must not move). Command 2 settles it.
3. **The two-NaN rule is too wide.** It opens only lanes where both operands are NaN with
   different bits. Held by the contract suite and by the fixed vectors, whose nine NaN patterns
   meet each other in the second column.
4. **A matrix configuration this plan did not name declines the rows.** Held by the option
   matrix on the pull request; a failing configuration gets its `skips.tsv` line with the
   reason, as step 9's.
5. **Only a JVM settles:** that the kernel's bits equal Spark's (command 2); that a warmed
   two-operand kernel allocates nothing a batch. The second is not asserted by the suite: the
   allocation test runs the first function of the list, a one-operand call. **Decided: 358a2
   does not add a `hypot` window.** A red window could only be answered by a JIT diagnosis
   (why C2 boxed the vector), which is no step of this part and would hold the three
   functions' merge for a cost question; the bits do not depend on it; and the cost is
   measured anyway, by 358r's sections, where a kernel that boxes a vector a lane shows as a
   time far outside prediction 2's band. If it does, 358r files the allocation window and the
   diagnosis as one row of `m10/SCOPE.md`, citing the results line. Section 11 records the
   gap.

## 10. Questions for the owner

1. **Which class a call names where Spark calls `Math` and JDK 25 delegates to `StrictMath`.**
   (a) The class Spark's code names, `Math`: exact on every JDK. (b) `StrictMath`, as
   `VARKA-345.md` 2.1 and master's `ASIN`, `ACOS` and `ATAN` have it: exact on JDK 25, and wrong
   without notice on a JDK that gives the method an intrinsic (JDK 26 has one for `sinh`).
   *Recommended: (a).* **Default applied: (a), everywhere**: for every new member (`HYPOT`
   here, `ATAN2` in row 356, `SINH`, `COSH` and `TANH` in row 357), and for master's `ASIN`,
   `ACOS` and `ATAN`, which part 356b of `VARKA-356.md` 12.6 flips (three tokens, three
   coverage notes and a regeneration). 356b is built and does not wait for the answer. This
   is the one question of the three plans on the matter: `VARKA-356.md` 12.7 and
   `VARKA-357.md` section 10 point here. An answer of (b) reverts 356b and the five new
   members' owners, one token each.
   **Answered on 28 November 2026: (a), everywhere.** The owner first answered (b) for master's
   `ASIN`, `ACOS` and `ATAN`, then agreed with the recommendation once the five new members
   were put beside them: every member names the class Spark's code names, and 356b is built.
2. **Is 358b, the per-port emit flags, owed for the close?** (a) No: item 5 is met by the calls
   and the ports that exist; the branch stays. (b) Yes: land `varka-358b-exp-port` rebuilt on
   master, with `mathPortExp` and `mathPortExpm1` off by default. *Recommended: (a)*, since row
   636, the port at two long lanes, was moved on the reading that an option arm's speed is no
   item of 1.1, and since no port may be a default before a JDK above 25 is compared
   (`m8/PLAN.md` 2.7.1). **Default applied: (a).**
3. **The IR fuzz productions of the per-lane calls.** (a) Not a gate: the three bit-identity
   tests are the sampled differential, the fixed vectors and the coverage differential.
   (b) A gate: one part draws `MathUnary`'s call members and `MathBinary` in the floating
   sequence. It moves committed fuzz seeds and needs the open-NaN rule in the fuzzer's
   compare, so it is a full-strength part. *Recommended: (a) now, (b) as a milestone 10 row.*
   **Default applied: (a).**
4. **The vectors files.** (a) The fixed vectors stay in the suites, as built. (b) Build the
   `sql/varka/math/<fn>.vectors` format now. *Recommended: (a)*: the second reader is row 367.
   **Default applied: (a).**

## 11. Outcome

To be written by each part.

- **358a2** (29 November 2026, merged as #1833 (`930a0bfc3ca`)): `pow` and `power` fuse through
  `MathBinary`, a two-operand per-lane call, bit for bit `StrictMath.pow`, a lane of two different
  NaNs open. It left `hypot` out: section 1 and `VARKA-356.md` 12.8 record it as row 358's later
  part, the benchmark keeps `hypot(x, y)` at `Fusion.NONE`, and prediction 2 below reads it that
  way. No test holds a two-operand kernel to "allocates nothing a batch" (section 9, item 5).

- **358r** (9 December 2026, built on `varka-358r-results`, merged as #2028 (`4cf8837311a`)):
  `VarkaMathBaselineBenchmark` was measured at both widths on an AMD EPYC 7763 through
  `.github/workflows/benchmark.yml`: run `48235136303` at 256 bits (`extra-java-options=<none>`)
  and run `48235146356` at 128 bits (`-XX:MaxVectorSize=16`), both at master `5cfdc90c80f`, the
  tree this part branches from. The four files are
  `sql/core/benchmarks/VarkaMathBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and its
  `-provenance` and `-128bit-` companions; each `cpu:` line names the EPYC 7763 and each
  `inputs:` line its width. Every section was measured again on one machine, so the whole file is
  replaced and the old `spliced:` note is gone. The file is the per-lane call's baseline: if 358f5
  later turns `mathPortPow` on, its pair run is the record of what moved and a refresh is this
  part's to repeat (section 12.8.1 item 5).

  Section 7's predictions, scored on these files:
  1. **Right.** #1833's regeneration of `sql/varka/emitted_bytes.json` moved no existing coverage
     shape. It added `pow(x, x2)` and `IF(x2 IS NULL, 0.0D, pow(x, x2))` at 4 and 16 lanes, and
     moved the 46 `option_arms` digests, which fold in the whole coverage list.
  2. **Right in part.** Ten of the twelve sections are within 0.8 to 1.3 times the row path's
     best time at both widths. `pow(p, y)` with one row in ten null beats the band's fast edge:
     0.781 at 256 bits (185 against 237 ms) and 0.751 at 128 bits (178 against 237 ms), 22% to
     25% faster. No row is slower than 1.3; the two `hypot` sections tie at 1.000 because
     `hypot` still runs the row path. `pow(p, 3.0)` reads 0.886 and 0.873 at 256 bits, 0.851 and
     0.840 at 128, and `pow(p, y)` with no nulls 0.836 and 0.811.
  3. **Right in part.** The suite gained one cell, `pow`'s: 22 cells against 21 before the part,
     not the registered 20 against 18, since `hypot`'s cell did not land. The cell ratio 22/21 is
     under 1.2, but the suite's time itself was not re-measured after the part:
     `sql/varka/ci/suite-times.tsv` still holds the pre-part weight.

  The refresh's cross-run moves are read with the caution of `sql/varka/skills/benchmarking.md`
  point 5: the old file's first 24 sections were measured on 8 November, before rows 356, 357 and
  358a1 fused them, so many `varka on` rows rise by tens of per cent as much for that reason as
  for this run. One finding the refresh makes visible is the other direction: at 128 bits the
  fused `asinh`, `acosh` and `log(c, p)` arms are slower than the row path in the same run
  (2.42x, 1.97x and 1.60x by `Best Time(ms)` with no nulls), which is rows 357a2's and 358a1's
  two-lane call shape and not this part's to repair.

  The row stays **Done in part** until 358f2b, 358f3 and 358f5 land (section 12.9).

## 12. Part 358f: `pow` as its fdlibm port, behind `mathPortPow` (new, 29 November 2026)

*Planned on 29 November 2026 on master `69112e6bb8e`, for builders that have this section, the
repository's `AGENTS.md` files and `m8/BUILD_SHEETS.md`. No JVM was started for it; 12.8.1 lists
what only a JVM settles. It adds to sections 1 to 11 and changes none of their parts: 358a2's
first half is #1833 (merged as `930a0bfc3ca`, from branch `varka-358a2a-mathbinary`), and 358r stays as 5.2 writes it.
The part id is the one `VARKA-356.md` 2.6 and 11 gave this port on 27 November 2026 ("358f for
`pow`"); no branch holds it. Its sheets are of the later form and model `VARKA-357.md` 12, part
357b, which is the same work for `sinh`, `cosh` and `tanh`. Revised the same day after a cold
read of 358f1's sheet by a Sonnet-class builder: the node's meaning (a lane whose vector is null
is never called), its rule in `VarkaSameAnswer`, its weight, and each list entry the reader would
have guessed are now written out.*

### 12.1 What the owner decided, and what this section assumes

On 29 November 2026 the owner answered 2(b): a vectorized `pow` port, with `vfdlibm`'s `Pow` as
its reference and test oracle, comes into milestone 8 beside part 357b, out of `m10/SCOPE.md`
item 140. The finding behind it is on branch `varka-358-pow-alloc-w`, commit `3d8c768e425`, and its
file `m8/results/VARKA-358-pow-allocation.txt`: #1833's `pow` kernel allocates about 96 bytes a
row, all of it inside `StrictMath.pow` (three `double[]` a call, at three sites of the JDK's
routine, which C2 neither inlines nor scalar-replaces), so Spark's own row path pays the same
bytes, and no shape of the per-lane call removes them. A port computes the common lanes with no
call, so it allocates nothing there. The decisions that bind this section:

1. **Bit-exact by default** (30 October 2026). Spark's code calls `java.lang.StrictMath.pow`
   (section 3, line 3), which on JDK 25 is fdlibm 5.3's `e_pow.c` on every host. The build
   refuses any JDK but 25 (#1854, merged). So a port of the C is Spark's bits on every host of
   JDK 25, and may become the default where the EPYC 7763 runners measure it faster.
2. **One emit flag**, `mathPortPow`, off until measured, as the owner chose for every port on
   22 November 2026 (section 10, question 2) and as 357b2 builds for `sinh` and `cosh`. The
   compiler, never the emitter, picks the form.
3. **`vfdlibm` is the reference and test oracle, never a runtime dependency of a kernel.** Its
   `Pow` (`src/main/java/io/github/vecbricks/vfdlibm/Pow.java`) computes e_pow.c's common path
   in the vector and finishes every other lane per lane with `StrictMath.pow`; `PROOFS.md` L19
   proves the guard admits only lanes the common path is right for, and L20 its last two lines.
   Varka's port takes the same form (12.3), so those two lemmas carry it, and one more, L25,
   covers what Varka writes otherwise (the C's `int` words in long lanes, 12.3.2).
4. **Licence.** The port is written from `e_pow.c` (`vfdlibm`'s `reference/fdlibm-5.3/`, SHA-256
   `763b86baa63eb3518b43f7f3e44e5ed10992b62650f4a45c3a2ea6015e6d5122`, the 2004 notice
   `VarkaMathPort`'s header already quotes) and from `vfdlibm`'s own Java. Never read or translate
   the JDK's `FdLibm.java` or HotSpot's stubs; the JDK is the bit-identity oracle only.
5. **The release.** `vfdlibm` 0.3.1, on Maven Central since 27 November 2026, holds `Pow` and
   the public `VFdlibm.pow(DoubleVector, DoubleVector)`; 0.2.0, Varka's test dependency today,
   does not (`unzip -l` of the two jars). So no `vfdlibm` release is owed: 358f2 moves the oracle
   to 0.3.1 unless 357b5 has moved it to 0.3.2 first. L25 lives in `PROOFS.md` and `ProofsTest`,
   which no jar carries, so it needs no release either.

### 12.2 What a builder must know, and the admission check

**Terms.** As 357b's (`VARKA-357.md` 12.2): a *port*, a *per-lane call*, a *blend*, an *operand
blend*, a *flag*. New here: the *finish*, the per-lane call of `StrictMath.pow` on the lanes
where the guard holds, after the vector body; and the *guard*, L19's seven parts, the lanes the
common path is not right for.

**On master (after #1833 merged)** (B0 of each sheet checks them):

| name | where (tree) | meaning |
| :--- | :--- | :--- |
| `MathFn.POW`, `MathFn.binary()` | `VarkaVectorIR`, catalyst main (#1833) | `StrictMath.pow`, a two-operand member |
| `MathBinary(MathFn fn, VarkaVectorIR left, VarkaVectorIR right)` | `VarkaVectorIR` (#1833) | the two-operand per-lane call; `emitMathBinary` in `VarkaVectorWalk` |
| `VarkaMathPort` | catalyst main, `codegen/varka/` | the frame (`VARKA-357.md` 12.2's row), with `inRange`, `dk`, `hiAbove`, `COMMON_LO`, `COMMON_HI`, `DK_MAGIC_BITS`, `HI_SIGNIFICAND`, `ONE_HI` and `LOW_WORD` |
| `VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH`, `capOf` | catalyst main | 64, the auto chain cap of a tree that holds a `ReinterpretLane` |
| `VarkaNodeProps.Validity.Operand(int index)` | catalyst main | a node's word aliased to one operand's |
| `VarkaMathExactSuite` | catalyst test, `codegen/varka/` | after #1833: the `pow` cell, `powDraw`, the special pairs, `mismatch`'s two-NaN rule |
| `portOrCall`, `answersSparksCall`, `flagged`, `DeclineSink.options()`, `twoLaneMasksFallBack()` | catalyst main, after 357b2 | the port frame of the compiler (`VARKA-357.md` 12.3.4, 12.5.3) |
| `vfdlibm` | `sql/catalyst/pom.xml`, test scope | 0.2.0 on master; 0.3.1 has `Pow` |

**The admission check.** Run from the root of a worktree on `origin/master` after #1833 merged;
stop if a line prints something else.

1. #1833 is in: `grep -c 'POW("java/lang/StrictMath", "pow", true)'` on
   `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaVectorIR.java`
   prints `1`.
2. No pow port and no finish exist: `grep -c 'VarkaVectorIR pow('` on `.../codegen/varka/VarkaMathPort.java`
   prints `0`, and `git grep -c 'MathFinish\|mathPortPow' -- sql/catalyst/src sql/core/src`
   prints nothing.
3. The frame is as 12.3 uses it: `grep -c 'private Cond inRange(VarkaVectorIR b, long lo, long hi)'`
   on `VarkaMathPort.java` prints `1`, `grep -c 'PORT_MAX_CHAIN_DEPTH = 64;'` on
   `.../codegen/varka/VarkaEmitBudget.java` prints `1`, and `grep -c 'record Operand(int index)'`
   on `.../codegen/varka/VarkaNodeProps.java` prints `1`.
4. The C file is `vfdlibm`'s: `git -C /home/max/proj/vfdlibm show origin/main:reference/fdlibm-5.3/e_pow.c | sha256sum`
   prints the hash of 12.1 item 4, which `SOURCES.md` lists for `e_pow.c`.
5. The oracle: `unzip -l ~/.m2/repository/io/github/vecbricks/vfdlibm/0.3.1/vfdlibm-0.3.1.jar | grep -c 'vfdlibm/Pow.class'`
   prints `1` (after one `build/sbt catalyst/update` has fetched 0.3.1, if the directory is
   missing).

### 12.3 The design

#### 12.3.1 The expansion

`vfdlibm`'s `Pow.pow` in `VarkaMathPort`'s idiom: the guard of L19 as one condition, lines
210 to 307 of e_pow.c in every lane with the C's choices as blends, and one new node,
`MathFinish` (12.3.3), that replaces the guarded lanes by `StrictMath.pow`. The C's `int` words
are held in long lanes, sign-extended where the C's word is signed, as every Varka port holds
them (L8, L15, L17, L18); 12.3.2 says why each is the C's. The comments give e_pow.c's lines.

New constants, each with its C words in a comment: `BP1 = 1.5`, `DP_H1` (`0x3FE2B803,
0x40000000`), `DP_L1` (`0x3E4CFDEB, 0x43CFD006`), `POW_L1` to `POW_L6` (e_pow.c's `L1` to
`L6`), `LG2`, `LG2_H`, `LG2_L`, `CP`, `CP_H`, `CP_L`; e_pow.c's `P1` to `P5` are the words of
`exp`'s `P1` to `P5`, which exist on master and are reused. The words, each a `long` as
`HI_SIGNIFICAND` is: `SPLIT_LOW = 0x3988E`, `SPLIT_HIGH = 0xBB67A`, `OVERFLOW_WORD =
0x40900000`, `UNDERFLOW_WORD = 0x4090cc00`, `HALF_WORD = 0x3fe00000`; `HY_HUGE = 0x41e00000`
is an `int`, as `hiAbove` takes it. And the bits `X_ONE_BITS = 0x3ff00000_00000000L` and
`Y_SPECIAL_BITS`, the four `long`s of 1, -1, 2 and 0.5. `HIGH_WORD = 0xffffffff_00000000L` (the
mask of `__LO(v) = 0`). Six helpers, private static, for the bit operations this port writes a
hundred times: `bitAnd`, `bitOr`, `bitXor` (each `new BitOp(kind, a, b)`), `shl` and `sar` (a
shift by a node: `BitOpKind.SHL`, `SHR`; `ushr` likewise for `USHR`). `Fault` gains
`GUARD_ADMITS_NEGATIVE_X` and `GUARD_MISSES_SUBNORMAL`, `vfdlibm`'s `pow.guardAdmitsNegativeX`
and `pow.guardMissesSubnormal`; its third, `pow.dropT2`, is `DROP_CORRECTION`.

    // e_pow.c
    VarkaVectorIR pow(VarkaVectorIR x, VarkaVectorIR y, Fault fault) {
      // each operand's laneType check, as exp's, with "pow" in the message
      VarkaVectorIR xb = bits(x);
      VarkaVectorIR yb = bits(y);
      VarkaVectorIR ay = absBits(yb);
      // L19 parts 1 to 5, on the arguments (L25 a). Part 1: 0x00100000 <= hx < 0x7ff00000 for
      // the C's signed hx, one biased compare of x's bits (L9); the fault reads |x|'s bits.
      Cond common = inRange(fault == Fault.GUARD_ADMITS_NEGATIVE_X ? absBits(xb) : xb,
          COMMON_LO, COMMON_HI);
      Cond rare = new Or(new Not(common), eq(xb, X_ONE_BITS));               // part 2, x == 1
      rare = new Or(rare, eq(ay, 0L));                                          // part 3, y zero
      rare = new Or(rare, hiAbove(ay, HY_HUGE));                                // part 4, line 191
      for (long special : Y_SPECIAL_BITS) {
        rare = new Or(rare, eq(yb, special));                                   // part 5
      }
      // Lines 214-215 (line 212 is not taken on a common lane, where ix = hx > 0):
      // n = (ix>>20)-0x3ff; j = ix&0x000fffff.
      VarkaVectorIR ix = ushr(xb, lit(32L));
      VarkaVectorIR n = sub(ushr(ix, lit(20L)), lit(0x3ffL));
      VarkaVectorIR j = bitAnd(ix, lit(HI_SIGNIFICAND));
      // Lines 217-221: ix = j|0x3ff00000; k = 0, 1, or 0 with n += 1 and ix -= 0x00100000.
      VarkaVectorIR ixn = bitOr(j, lit(ONE_HI));
      Cond pastLow = new Compare(CompareOp.GT, j, lit(SPLIT_LOW));
      Cond belowHigh = new Compare(CompareOp.LT, j, lit(SPLIT_HIGH));
      Cond k1 = new And(pastLow, belowHigh);
      Cond k2 = new And(pastLow, new Not(belowHigh));
      n = blend(k2, add(n, lit(1L)), n);
      ixn = blend(k2, sub(ixn, lit(0x00100000L)), ixn);
      VarkaVectorIR ax = fromBits(bitOr(shl(ixn, lit(32L)), bitAnd(xb, lit(LOW_WORD))));
      // Lines 224-233: u = ax-bp[k]; v = one/(ax+bp[k]); ss = u*v; s_h = ss, __LO(s_h) = 0;
      // __HI(t_h) = ((ix>>1)|0x20000000)+0x00080000+(k<<18); t_l; s_l.
      VarkaVectorIR bp = blend(k1, lit(BP1), lit(ONE));
      VarkaVectorIR u = sub(ax, bp);
      VarkaVectorIR v = div(lit(ONE), add(ax, bp));
      VarkaVectorIR ss = mul(u, v);
      VarkaVectorIR sH = lowCleared(ss);
      VarkaVectorIR thWord = add(add(bitOr(sar(ixn, lit(1L)), lit(0x20000000L)),
          lit(0x00080000L)), blend(k1, lit(1L << 18), lit(0L)));
      VarkaVectorIR tH = fromBits(shl(thWord, lit(32L)));
      VarkaVectorIR tL = sub(ax, sub(tH, bp));
      VarkaVectorIR sL = mul(v, sub(sub(u, mul(sH, tH)), mul(sH, tL)));
      // Lines 235-241: r = s2*s2*(L1+s2*(...L6)); r += s_l*(s_h+ss); t_h = 3+s2+r, low cleared.
      VarkaVectorIR s2 = mul(ss, ss);
      VarkaVectorIR r = mul(mul(s2, s2), horner(s2, POW_L6, POW_L5, POW_L4, POW_L3, POW_L2,
          POW_L1));
      r = add(r, mul(sL, add(sH, ss)));
      VarkaVectorIR s2h = mul(sH, sH);
      VarkaVectorIR tH2 = lowCleared(add(add(lit(3.0), s2h), r));
      VarkaVectorIR tL2 = sub(r, sub(sub(tH2, lit(3.0)), s2h));
      // Lines 243-250.
      VarkaVectorIR u2 = mul(sH, tH2);
      VarkaVectorIR v2 = add(mul(sL, tH2), mul(tL2, ss));
      VarkaVectorIR pH = lowCleared(add(u2, v2));
      VarkaVectorIR pL = sub(v2, sub(pH, u2));
      VarkaVectorIR zH = mul(pH, lit(CP_H));
      VarkaVectorIR zL = add(add(mul(pH, lit(CP_L)), mul(pL, lit(CP))),
          blend(k1, lit(DP_L1), lit(0.0)));
      // Lines 252-255: t = (double)n by L7; t1 = (((z_h+z_l)+dp_h[k])+t), low cleared; t2.
      VarkaVectorIR t = dk(add(n, lit(DK_MAGIC_BITS)));
      VarkaVectorIR dpH = blend(k1, lit(DP_H1), lit(0.0));
      VarkaVectorIR t1 = lowCleared(add(add(add(zH, zL), dpH), t));
      VarkaVectorIR t2 = sub(zL, sub(sub(sub(t1, t), dpH), zH));
      // Lines 259-264: y1 = y, low cleared; p_l = (y-y1)*t1+y*t2; p_h = y1*t1; z = p_l+p_h;
      // j = __HI(z), the C's signed int, by an arithmetic shift (L25 a).
      VarkaVectorIR y1 = fromBits(bitAnd(yb, lit(HIGH_WORD)));
      VarkaVectorIR pL2 = mul(sub(y, y1), t1);
      if (fault != Fault.DROP_CORRECTION) {
        pL2 = add(pL2, mul(y, t2));
      }
      VarkaVectorIR pH2 = mul(y1, t1);
      VarkaVectorIR jz = sar(bits(add(pL2, pH2)), lit(32L));
      // L19 part 6: lines 266 and 272, each whole.
      VarkaVectorIR iz = bitAnd(jz, lit(0x7fffffffL));
      Cond bounds = new Or(new Compare(CompareOp.GE, jz, lit(OVERFLOW_WORD)),
          new Compare(CompareOp.GE, iz, lit(UNDERFLOW_WORD)));
      // Lines 282-293 under i > 0x3fe00000: n = j+(0x00100000>>(k+1)); k = new k for n;
      // __HI(t) = n&~(0x000fffff>>k); n = ((n&0x000fffff)|0x00100000)>>(20-k); j<0: n = -n;
      // p_h -= t. The counts are in range on the kept lanes (L25 b).
      VarkaVectorIR kz = sub(sar(iz, lit(20L)), lit(0x3ffL));
      Cond aboveHalf = new Compare(CompareOp.GT, iz, lit(HALF_WORD));
      VarkaVectorIR nz = add(jz, sar(lit(0x00100000L), add(kz, lit(1L))));
      VarkaVectorIR kn = sub(sar(bitAnd(nz, lit(0x7fffffffL)), lit(20L)), lit(0x3ffL));
      VarkaVectorIR tz = fromBits(shl(bitAnd(nz, bitXor(sar(lit(HI_SIGNIFICAND), kn),
          lit(-1L))), lit(32L)));
      VarkaVectorIR nAbs = sar(bitOr(bitAnd(nz, lit(HI_SIGNIFICAND)), lit(0x00100000L)),
          sub(lit(20L), kn));
      VarkaVectorIR nExp = blend(aboveHalf, blend(new Compare(CompareOp.LT, jz, lit(0L)),
          new IntNeg(Overflow.WRAP, nAbs), nAbs), lit(0L));
      pH2 = blend(aboveHalf, sub(pH2, tz), pH2);
      // Lines 294-303.
      VarkaVectorIR te = lowCleared(add(pL2, pH2));
      VarkaVectorIR ue = mul(te, lit(LG2_H));
      VarkaVectorIR ve = add(mul(sub(pL2, sub(te, pH2)), lit(LG2)), mul(te, lit(LG2_L)));
      VarkaVectorIR ze = add(ue, ve);
      VarkaVectorIR we = sub(ve, sub(ze, ue));
      VarkaVectorIR tt = mul(ze, ze);
      VarkaVectorIR t1e = sub(ze, mul(tt, horner(tt, P5, P4, P3, P2, P1)));
      VarkaVectorIR re = sub(div(mul(ze, t1e), sub(t1e, lit(2.0))), add(we, mul(ze, we)));
      VarkaVectorIR zr = sub(lit(ONE), sub(re, ze));
      // Lines 304-307: j = __HI(z) + (n<<20); L19 part 7, (j>>20) <= 0; __HI(z) = j (L20).
      VarkaVectorIR zrb = bits(zr);
      VarkaVectorIR jr = add(sar(zrb, lit(32L)), shl(nExp, lit(20L)));
      Cond late = fault == Fault.GUARD_MISSES_SUBNORMAL ? bounds
          : new Or(bounds, new Compare(CompareOp.LE, sar(jr, lit(20L)), lit(0L)));
      VarkaVectorIR result = fromBits(bitOr(shl(jr, lit(32L)), bitAnd(zrb, lit(LOW_WORD))));
      return new MathFinish(MathFn.POW, at(new Or(rare, late), LaneType.DOUBLE), result, x, y);
    }

`horner(t, c_n, ..., c_0)` is `c_0 + t*(c_1 + t*(... + t*c_n))` in the C's order, written as
its own private method (the two polynomials; `log`'s are written out and stay so), and
`lowCleared(v)` is `fromBits(bitAnd(bits(v), lit(HIGH_WORD)))`, `__LO(v) = 0`. `eq(a, bits)` is
`new Compare(CompareOp.EQ, a, lit(bits))`. The public `pow(x, y)` calls it with `Fault.NONE`.

**Nulls.** A null operand makes every condition unknown there, so the finish's condition is not
known true and no call is made on the lane; the `MathFinish`'s word is its vector's (12.3.3),
and the vector is a chain of strict operations from `x` and `y` (the blends' literal arms, `bp`,
`dp_h`, `dp_l`, `k<<18` and `nExp`'s zero, all flow into an add or a multiply with a value made
from an operand), so the lane is null. The fixed vectors' null patterns hold it.

**Checked without a JVM.** `/home/max/varka-ops/m8-row-plans/scratch-358f/pow_port_check.py`
transcribes e_pow.c's lines 210 to 307 over 32-bit words (L19's `commonPath`) and this
expansion over 64-bit lanes (shift counts masked to six bits, as the Vector API masks a long
lane's), with Python's IEEE doubles on both sides, so it checks words, blends and the order of
operations, not fdlibm's bits against `StrictMath`. Its line over 400000 pairs (a quarter the
baseline's ordinary range, a quarter at the C's words, a quarter aimed at line 266's, 272's and
306's thresholds, the rest random bits): `pow port: 400000 pairs, 222461 admitted; guard
mismatches 0, common-path mismatches 0`. Each of `vfdlibm`'s three faults, and `j` read by a
logical shift, makes it count mismatches (on 100000 pairs: 6152, 11820 and 25378 in the guard;
`dropT2` 1673 in the guard and 49672 in the common path).

#### 12.3.2 Why each lane is `StrictMath`'s bits

`StrictMath.pow` on JDK 25 is e_pow.c, each step one IEEE double operation correctly rounded,
with no fused multiply-add. Three lemmas of `vfdlibm`'s `PROOFS.md` carry the port, and the
blend argument L13 under them:

- **L19, the guard.** A lane where none of the seven parts holds takes no return before line
  308, takes line 208's branch and not line 212's, does not take line 306, and has `s = one`;
  every other lane is the finish's, `StrictMath.pow` of its own arguments.
- **L20.** Line 307's `__HI(z) += (n<<20)` is writing `j` as the high word, and `s*z` is `z`.
- **L25 (new, part 358f0), what Varka writes otherwise than `Pow.java`.** `vfdlibm` keeps the
  C's `int` words in int lanes of half the vector; Varka keeps them in long lanes. (a) *The
  guard as one condition*: part 1 is one biased signed compare of `x`'s bits (L9's argument:
  `hx` in `[0x00100000, 0x7ff00000)` exactly when the bits are in
  `[0x00100000_00000000, 0x7ff00000_00000000)`), part 4 is `hiAbove` on `|y|`'s bits (L3), and
  lines 264 and 304's `j` is the bits shifted right by 32 arithmetically, the sign-extended high
  word, so parts 6 and 7 compare the C's signed `int`. (b) *No word wraps*: on an admitted lane
  `ix` lies in `[0x00100000, 0x7fefffff]`, `n` in `[-1022, 1024]`, the `t_h` word below `2^31`,
  `k` and the new `k` in `[-1, 10]` where `i > 0x3fe00000`, so every shift count (`k+1`, `k`,
  `20-k`) lies in `[0, 20]` and means the same under the int's five-bit mask and the long's
  six-bit one, `|n| <= 1075` after line 290, and `j = __HI(z) + (n<<20)` stays inside the int
  range (`__HI(z)` of `z` near 1, `n<<20` at most `1075 * 2^20` in size), so each long-lane
  result is the C's `int`; `~(0x000fffff>>k)` sets the long's high 32 bits too, and only its
  low 32 bits reach `t`'s high word, through `<< 32`. (c) *`(double)n`* is L7's exact add and
  subtract of `0x1.8p52`. On a lane the guard sends to the finish the shift counts may be out of
  range; what they give is not kept (L13, H3).
- **The finish.** `MathFinish` replaces exactly the lanes where its condition is known true by
  the call of the method `MathBinary` calls, so those lanes are #1833's, Spark's bits.

**A NaN operand** is guarded (part 1 for `x`, part 4 for `y`), so every NaN lane is the call's:
a lane of two NaNs with different bits is open exactly as #1833's (`VarkaSameAnswer`, 4.4), and
the port adds no NaN rule. **`|y| > 2^31`** (owner's decision A3's weak branch) is guarded too, so
the port follows the running JDK there, as `VARKA-356.md` 11 item 4 (b) says.

The cross-check: every lane of the kernel equals `StrictMath.pow` and `VFdlibm.pow` (0.3.1) on the
same pairs, by raw bits outside the two-NaN lanes (12.7), so a slip in either rendering shows
before `StrictMath` is consulted.

#### 12.3.3 The finish node, `MathFinish`

    record MathFinish(MathFn fn, Cond rare, VarkaVectorIR vector, VarkaVectorIR left,
        VarkaVectorIR right, int hash) implements VarkaVectorIR

**Its meaning.** A lane where `vector` is null is null. A valid lane of `vector` where `rare` is
known true is `fn(left[k], right[k])`, the per-lane call `MathBinary` makes. Every other lane is
`vector`'s. Its word is the vector's (`new Validity.Operand(0)`) by that definition, and no
precondition ties `rare`'s operands to `left` and `right`: the lowering ANDs the known-true word
with the vector's word, so a lane whose vector is null is never called. In `pow`'s port the vector
is valid exactly where `x` and `y` are, so the node then answers as `IfElse(rare, MathBinary(fn,
x, y), vector)` would. The node exists so that the call is made only on those lanes. `fn.binary()`
must hold, `vector`, `left` and `right` are `DOUBLE`, and `rare` is a condition at the `DOUBLE`
lane. The constructor refuses each other case, with the messages of `MathBinary`'s and "a
finish's condition is read at the DOUBLE lane, not " + `rare.laneType()`. Its `childrenOf` order
is `vector, rare, left, right`. Its weight is 32: `MathBinary`'s 24 for the extracts and inserts
of eight lanes, and 8 for the tests of each lane's bit. Its canonical form is
`(finish:<FN> <vector> <rare> <left> <right>)`.

**The lowering** (`VarkaVectorWalk`, beside `emitMathBinary`), with a scratch of four local
slots of its own (`Slots`, as `CanonicalFloat`'s scratch is planned: a long, then two
references):

    private static void emitMathFinish(CodeBuilder cb, MathFinish n, boolean dense,
        Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
      int[] tmp = Objects.requireNonNull(s.finishTmp.get(n), "the finish's scratch locals");
      emitCond(cb, n.rare(), dense, analysis, s, computed);
      emitValue(cb, n.left(), dense, analysis, s, computed);
      cb.astore(tmp[1]);                                          // []
      emitValue(cb, n.right(), dense, analysis, s, computed);
      cb.astore(tmp[2]);                                          // []
      emitValue(cb, n.vector(), dense, analysis, s, computed);    // [acc]
      line(cb, analysis, n);
      Lane lane = analysis.laneOf(n);
      // emitMathBinary's check of the lane and the baked lane count, with "a finish of"
      ClassDesc owner = ...;                                      // emitMathBinary's, the fault
      if (dense) {
        cb.aload(s.condMask.get(n.rare()));
        cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
      } else {
        cb.lload(s.kt.get(n.rare()));                             // known true
        loadWord(cb, s, s.wordRef.get(n.vector()));               // and the vector valid
        cb.land();
      }
      cb.lstore(tmp[0]);                                          // [acc]
      Label done = cb.newLabel();
      cb.lload(tmp[0]);
      cb.lconst_0();
      cb.lcmp();
      cb.ifeq(done);                                              // no rare lane: one branch
      for (int k = 0; k < analysis.lanes; k++) {
        Label skip = cb.newLabel();
        cb.lload(tmp[0]);
        cb.loadConstant(1L << k);
        cb.land();
        cb.lconst_0();
        cb.lcmp();
        cb.ifeq(skip);                                            // [acc]
        cb.aload(tmp[1]);
        cb.loadConstant(k);
        cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [acc, x]
        cb.aload(tmp[2]);
        cb.loadConstant(k);
        cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [acc, x, y]
        cb.invokestatic(owner, n.fn().method(), DOUBLE_FN2);      // [acc, r]
        cb.loadConstant(k);
        cb.dup_x2();
        cb.pop();                                                 // [acc, k, r]
        cb.invokevirtual(lane.vector, "withLane", DOUBLE_WITH_LANE);  // [acc']
        cb.labelBinding(skip);
      }
      cb.labelBinding(done);                                      // [r]
    }

Every lane index is a constant (`VARKA-356.md` 11 item 5: a finish at a variable index boxed
in the library), the stack at each label is `[acc]` on both paths, and no word is stored (the
node's word aliases its vector's). A batch with no guarded lane pays one compare and one branch
a vector. **Why a node and not a lowering of `IfElse`**: an emitter that computed an
`IfElse`'s `MathBinary` arm only on the condition's lanes would give the IR one meaning and the
kernel another, which the reference evaluator, the range analysis and the SMT walk do not read;
a record says it where all of them see it. This is `VARKA-345.md` 2.4's rule, "blend unless the
branch is rare on ordinary data and its lane cost is large; finish its lanes per lane then", made
a node: `pow`'s guarded cases (19 special cases, the weak branch, `scalbn`) are many and rare.

#### 12.3.4 Depth and size, predicted

The Python model of 12.3.1 builds the same expansion as a DAG of equal records: **height 109**
over two columns (the vector 106, the guard 107), **201 distinct nodes**. That is over
`PORT_MAX_CHAIN_DEPTH`, 64, which every port today keeps (its Javadoc: it "only keeps a runaway
expansion from being emitted at all; the method byte budget is what bounds a port's size"). So
358f2 adds `VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH = 128`, the auto cap of a tree that holds a
`MathFinish`, which only `VarkaMathPort.pow` builds (as only a port builds a `ReinterpretLane`);
`capOf` reads it before the port cap, an explicit `maxChainDepth` still wins, and no other
tree's cap moves. Over a column `pow` then fuses with 19 levels to spare for its operands.

**Size.** The binding limit is the method byte budget, `HUGE_METHOD_LIMIT`, 8000 bytes (HotSpot
compiles no larger method), not the class file's 64 KB: the emitter splits groups of outputs,
never one output's tree, and reads the Class-File API's refusal past 65535 bytes as a measurement
(VARKA-219). `exp`'s port, deepened to the cap of 64 levels, emitted a largest method of 2070 bytes
(`VARKA-345.md` 10.2). At that rate, about 22 bytes a node, `pow`'s 201 nodes and its finish of
at most eight lanes predict a largest method of **3500 to 6000 bytes**, under the budget. If it
is over, the default emit declines the shape with its reason and the compiler's budget check keeps
the per-lane call (12.3.5 item 5), so no answer is at risk; 358f2's paragraph "When it does not
come out as planned" applies. With `methodByteBudget` 0 the 201 nodes are over `MAX_FUSED_NODES`
(64), and the port declines by that name, as `exp`'s does. With `cse` off the shared words
expand into a tree several times larger, so `cse` on is one of the compiler's conditions.

#### 12.3.5 Where the compiler picks the form

`VarkaMathCompiler`'s `Pow` arm calls a new `portOrCall2(MathFn fn, Expression x, Expression y,
...)`, written after 357b2's `portOrCall`. It builds `VarkaMathPort.pow(left, right)` in place
of `MathBinary(POW, left, right)` only where all of these hold, and the call otherwise where the
width bakes the double lane count; where it bakes none the shape declines (below).

1. `mathPortPow` is on (`flagged`'s `POW` case);
2. `VarkaMathPort.answersSparksCall(MathFn.POW)` holds: `jdk == PORTS_EXACT_ON_JDK` on every
   architecture, since `StrictMath.pow` is fdlibm everywhere on JDK 25;
3. `sink.twoLaneMasksFallBack()` is false and more than two 64-bit lanes are baked, as 357b2's
   item 3;
4. neither operand is a literal on which the guard holds whatever the other operand is
   (`VarkaMathPort.powFinishesEveryLane(Double x, Double y)`, `null` for an operand that is not
   a literal): an `x` that is not positive, normal and finite, or 1; a `y` that is a zero, 1, -1,
   2, 0.5, or above `2^31` in size (its infinities and NaNs among them). There every lane would be
   finished, so the port would cost the call and its vector body too. `pow(x, 2.0D)` and
   `pow(x, 0.5D)` keep the call; `pow(p, 3.0D)`, a baseline section, takes the port;
5. `cse` is on, and the port with its operands fits the budgets by itself, as 357b2's item 4.

Where the width bakes no double lane count (`VarkaMathPort.bakesCallLanes` false:
`validityByWidth` off, or a `lanesOverride` of 1 or 16), neither the finish nor the call can be
unrolled, so `portOrCall2` declines the whole shape first, by
`VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL`, and the row engine answers it. Every other case
keeps the call, which fuses. `VARKA-356.md` 11 item 4 (c)'s exact nodes for `y == 2`, `0.5` and
`+-1` belong to the opt-in ULP mode, not to this default.

### 12.4 The parts

| part | repository, branch, base | what | counted lines | waits on | builder |
| :--- | :--- | :--- | ---: | :--- | :--- |
| 358f0 | `vfdlibm`, `varka-pow-long-words`, `main` | `PROOFS.md` L25 and its hinge tests in `ProofsTest`, no library code. *Merged as vecbricks/vfdlibm#199 (`9e9d0d01b9b`).* | about 220 | vecbricks/vfdlibm#197 (L24) merged, for the number | Sonnet-class |
| 358f1 | Varka, `varka-358f1-finish`, master after #1833 | the node `MathFinish`: record, registries, lowering, reference, its tests. *Merged as #1883 (`7850cd18d52`).* | about 460 | #1833 | Sonnet-class |
| 358f2 | Varka, `varka-358f2-port`, master after 358f1 | `VarkaMathPort.pow`, its cap, `VarkaPowPortSuite`, the oracle to 0.3.1. *Merged as #1901 (`6848b67402c`).* | about 760 | 358f1, 358f0 merged | Sonnet-class |
| 358f2b | Varka, `varka-358f2b-cap-tests`, master after 358f2 | the four cap and depth tests of `VarkaPowPortSuite`: height, the stop at 128, the op cap without a byte budget, the reference evaluator. *Built on `varka-358f2b-cap-tests` (9 December 2026), not yet a pull request.* | about 150 | 358f2 | Sonnet-class |
| 358f3 | Varka, `varka-358f3-flag`, master after 358f2 and 357b2 | `mathPortPow`, the gate, `portOrCall2`, the literal rule, the suites, the allocation windows. *Not on master (checked 5 December 2026).* | about 430 | 358f2, 357b2 | Sonnet-class |
| 358f4 | Varka, `varka-358f4-probe`, master after 358f2 | `VarkaPowPortBenchmark`, the probe, with a dry run. *Merged as #1935 (`aed099ec921`).* | about 620 | 358f2 (beside 358f3) | Sonnet-class |
| 358f5 | Varka, `varka-358f5-default`, from master without 358f3, 715c | the probe's three EPYC 7763 runs, committed (12.9); the two stack sweeps, the rule's verdict from their medians and the default are owed, since `mathPortPow` (358f3) and the sweep's `pow` arms (715c) are not on master. *Built on `varka-358f5-default` (9 December 2026).* | about 90 | 358f3, 358f4, 715c (`VARKA-715.md`) | the lead dispatches; Sonnet-class |

The counts are what `dev/varka_msg_check.py size` counts, each the sum of its sheet's steps;
358f0 is a `vfdlibm` change counted the same way. Every part is under 900. 358f3 and 358f4 touch
no common source file. **The dependence on #1833**: 358f1 and every part after it need
`MathBinary` and `MathFn.POW` on master; 358f0 does not. **On row 357**: only 358f3 waits on
357b2, for the compiler's port frame (`portOrCall`, the gate, the sink's options); 358f0 to 358f2
and 358f4 do not, so the port and its probe can land while 357b runs. Every Varka sheet follows
`m8/BUILD_SHEETS.md` (sections 1 to 8, the `Generated-by:` line, the stop at a local commit);
358f0 follows `vfdlibm`'s `AGENTS.md` and stops at a local commit too.

### 12.5 The build sheets

Every `build/sbt` line runs as BUILD_SHEETS section 3 says, under the lock, with
`JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64`. A suite that reads a generated file runs after
`dev/varka_regen_generated.sh --all` (bare), never before.

#### 12.5.1 358f0 (`vfdlibm`): L25, pow's words in long lanes

- **Title:** `[VFDLIBM] Prove pow's words in long lanes, as Varka emits them` (with
  `[VFDLIBM-<n>]` if the lead files an issue first). **Branch:** `varka-pow-long-words` from
  `vfdlibm` `main`, in a new worktree of `/home/max/proj/vfdlibm`. Paired with Varka 358f2.
- **B0.** From the root of that worktree with `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64`:
  `grep -c '^### L24\.' PROOFS.md` prints `1` (#197 merged) and `grep -c '^### L2[5-9]'
  PROOFS.md` prints `0`. If the second prints more, take the next free number, use it wherever
  this sheet says L25, and write it in a 358f0 bullet under 12.9, which 358f2's B0 reads. And
  `grep -n 'static CommonPath commonPath(double x, double y)\|static java.util.EnumSet<Guard> guard(double x, double y)'
  src/test/java/io/github/vecbricks/vfdlibm/PowTest.java` prints two lines (both package-private).

**Steps.**

1. `PROOFS.md`, at the end of the pow section (after L20 and its "Checks" paragraph): "### L25.
   pow's words in long lanes, as Varka emits them". Hypotheses: an admitted lane of L19; the
   long lanes are 64-bit two's complement, a shift by a lane's count masked to six bits.
   Statement and proof, three parts, written as L18 is: (a), (b) and (c) of 12.3.2's L25 bullet,
   each with its bounds derived from L19's admitted set (`x` positive normal finite and not 1, `y`
   finite and `iy <= 0x41e00000`, `z` inside lines 266 and 272, a normal result), and the remark
   that on a lane the guard rejects nothing is kept (L13, H3). Its false-hinge controls: `j` by a
   logical shift (part 6 then misses negative `z`), and part 1 on `ix`'s bits (the planted
   `pow.guardAdmitsNegativeX`). **Encoding.** None, as L18.
2. `ProofsTest` (`PROOFS.md`'s header puts the lemmas of forms Varka emits there):
   `l25LongWordsAreTheCs`, a scalar transcription of 12.3.1 in `long` arithmetic
   (`commonPathInLongs(x, y)`, the guard and the result, written in `ProofsTest` from the sheet's
   code), against `PowTest.guard` and `PowTest.commonPath` on `PowTest.guardBoundaryPairs()`,
   `PowTest.guardInputs(25L, 1 << 16)` and `Inputs.cross` of `Inputs.sampled` draws: the guard
   equal on every pair, and on every admitted pair the result's bits equal; `l25FalseHingesAreCaught`,
   each control of step 1 refuted through `assertRefuted`; `l25InputsAreNotVacuous`, each guard
   part, both `k` branches and both sides of `i > 0x3fe00000` reached by some input.
3. The pow section's opening paragraph gains one sentence pointing at L25 "for Varka's form".

**Commands.** `mvn -q test -Dtest=ProofsTest`, then `mvn -B verify`, pass. The builder stops at
the local commit and reports; the lead opens and merges the pull request. **Done when** merged on
`vfdlibm` `main`. **Not here:** no change to `Pow.java`, no release.

#### 12.5.2 358f1: the finish node, `MathFinish`

- **Title:** `[VARKA-358] Add a node that finishes a vector's rare lanes by a per-lane call`.
  **Branch:** `varka-358f1-finish`, from master after #1833. Size about 460.
- **B0.** 12.2's admission check, lines 1 to 3. Then `git grep -n 'MathBinary' -- sql/catalyst/src
  sql/core/src | grep -v import | wc -l` prints the count of #1833's sites (57 on
  `varka-358a2a-mathbinary` at `812284aa32c`; a different count is not a stop, it is the list
  step 3 works from). Before the first edit, `grep -c '^  @Test$'` on `VarkaMathExactSuite.java`
  prints the count; note it.

**Steps.**

1. `VarkaVectorIR.java`: the record of 12.3.3 after `MathBinary`, in `permits` after it, with a
   Javadoc that says what 12.3.3's first paragraph says; `public MathFinish(MathFn fn, Cond rare,
   VarkaVectorIR vector, VarkaVectorIR left, VarkaVectorIR right)`; `props()` as `MathBinary`'s
   with `new Validity.Operand(0)` for `STRICT` and a comment "its word is the vector's: the
   finish calls only where the vector is valid". `childrenOf` and `withChildren` in the
   order of 12.3.3 (`withChildren` casts `children[1]` to `Cond`); `laneType` `DOUBLE`; both
   canonical forms; and the type-pattern lists of `narrowValuesIn` and `needsNarrowSpecies`,
   beside `MathBinary _`. The weight is 32 (12.3.3), with the comment "two extracts and an insert
   a lane, as a call's, and a test of each lane's bit". `holdsFinish` is 358f2's, with its caller.
2. `VarkaVectorWalk.java`: `case MathFinish n -> emitMathFinish(cb, n, dense, analysis, s,
   computed);` after `MathBinary`'s, and `emitMathFinish` of 12.3.3 after `emitMathBinary`, the
   lane check and the owner (with `MATH_OTHER_CLASS`) copied from `emitMathBinary`. `Slots.java`:
   `final Map<VarkaVectorIR, int[]> finishTmp = new HashMap<>();` beside `canonTmp`, and beside
   `CanonicalFloat`'s planning `if (node instanceof MathFinish) { s.finishTmp.put(node, new int[]
   {slot, slot + 2, slot + 3}); slot += 4; }`.
3. Every other site `MathBinary` holds after #1833 (B0's list) gets `MathFinish` beside it:

    | file (tree) | what `MathFinish` gets |
    | :--- | :--- |
    | `Analysis.java` (main) | the empty arm beside `MathBinary`'s; `analyzeOp(node, false, n.vector(), n.rare(), n.left(), n.right())`; and `!(node instanceof MathFinish)` in `analyzeOp`'s list of nodes whose condition children are legal |
    | `Slots.java` (main) | the empty arm beside `MathBinary x`'s |
    | `VarkaKernelPlan.java` (main) | `|| node instanceof VarkaVectorIR.MathFinish` after `MathBinary`'s (the `Kind.MATH_CALL` refusal), and the list entry beside `MathBinary _` |
    | `VarkaRangeAnalysis.java` (main) | `VarkaValueRange.UNKNOWN` |
    | `VarkaSameAnswer.java` (main) | IR front, after `MathBinary`'s arm (line 287 on the branch): `case VarkaVectorIR.MathFinish m -> row.holds(m.rare()) ? new Step.Arith<>(m.left(), m.right(), true) : new Step.Pick<>(m.vector());`, with the comment "a finished lane is the call's, two NaN operands open as MathBinary's; any other lane is the vector's"; the Catalyst front's comment (line 362) stays |
    | `VarkaChronoCompiler.java` (main), `VarkaGuardSpecs.java`, `VarkaSmtNodes.java` second list (test) | the type pattern beside `MathBinary _` |
    | `VarkaSmtNodes.java` `entry` (test) | `entry(MathFinish.class, ...)` after `MathBinary`'s, its text `MathBinary`'s with "a floating function of two operands" replaced by "a floating function finished per lane by a call of two operands" |
    | `VarkaReference.java` (test) | the refusal beside `MathBinary`'s first arm, its message naming `MathFinish`; the evaluation by 12.3.3's meaning: evaluate `n.vector()`; a null lane is null; where `n.rare()` holds (as the evaluator's `IfElse` arm reads its condition) the lane is `MathBinary`'s evaluation of `new MathBinary(n.fn(), n.left(), n.right())`, else the vector's |
    | `VarkaCanonicalIr.java` (test) | `case "finish" -> { VarkaVectorIR vector = node(); Cond rare = cond(); VarkaVectorIR left = node(); yield new MathFinish(MathFn.valueOf(parts[1]), rare, vector, left, node()); }` |
    | `VarkaIrGrammar.java` (test) | `throw new IllegalArgumentException("a floating node: " + n)` |
    | `VarkaWordCensus.java` (test) | `pure(x.vector(), coalesce, absorb)`, the aliased word |
    | `VarkaVectorIRSharingSuite.java` (test) | nothing: its leaf builder makes every record by reflection, a `Cond` component as a compare; it runs in command 2 |
    | `VarkaReproductionSuite.java` (test) | after the `MathBinary` entry (line 142 on the branch), the comment "// A vector finished per lane by the two-operand call (VARKA-358)." and `new VarkaVectorIR.MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, new ColumnRef(0, LaneType.DOUBLE), new ColumnRef(2, LaneType.DOUBLE)), new VarkaVectorIR.MathBinary(MathFn.POW, new ColumnRef(0, LaneType.DOUBLE), new ColumnRef(2, LaneType.DOUBLE)), new ColumnRef(0, LaneType.DOUBLE), new ColumnRef(2, LaneType.DOUBLE))`: the columns of the line above, no literal |
    | `VarkaSameAnswerContractSuite.java` (test) | after the `pow(x, x2)` line: `t.add(otherNaN("pow finished", new Pow(x, x2), new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_NE, X_IR, X_IR), new MathBinary(MathFn.POW, X_IR, X2_IR), X_IR, X2_IR), true));` (a NaN `x` is the finished lane; the vector is the call, so every lane is the call's) |
    | `VarkaEmitCostSuite.scala` (lines 83, 93), `VarkaWithChildrenSuite.scala` (81), `VarkaLaneTypeSuite.scala` (131's `classOf` sum, 570's name sum), `VarkaIrFuzzSuite.scala` undrawn list (1267) (test) | `MathFinish` beside `MathBinary`, as a name or a `classOf` |
    | `VarkaLaneTypeSuite.scala` (522, the constructor match) | `case "MathFinish" => new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, c, c), c, c, c)` |
    | `VarkaLaneTypeSuite.scala` (588-600, the emitted checks) | after `pow`: `val finish = new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, fd, new ColumnRef(1, LaneType.DOUBLE)), pow, fd, new ColumnRef(1, LaneType.DOUBLE))`, emitted as `"VarkaReachMathFinishDOUBLE"` with `pow`'s columns, literals and `powOptions` under the same `emitLanes` test, asserting it verifies; and `finish` in the `Seq` after `pow` |
    | `VarkaEmitterBudgetSuite.scala` (388) | `(new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, dc, dc1), new MathBinary(MathFn.POW, dc, dc1), dc, dc1), 2, 0, VarkaMatrix.base.withLanesOverride(8))` with the comment "A finish weighs a call's lanes and a test of each lane's bit: 32 at eight." If the suite fails it naming the weight, set the weight in `props()` to the measured one it prints and record that in 12.9 |
    | `VarkaRangeAnalysisSuite.scala` (467) | `case x: MathFinish => value(x.vector(), Kind.INT); value(x.left(), Kind.INT); value(x.right(), Kind.INT)`, and its condition as that match's `IfElse` arm treats `x.cond()` |
    | `VarkaRangeAnalysisSuite.scala` (581) | `case x: MathFinish => go(x.vector(), armed) && go(x.rare(), armed) && go(x.left(), armed) && go(x.right(), armed)`, the condition read as that match's `IfElse` arm reads its own |
    | `VarkaWithChildrenSuite.scala` (196, the swap test) | `withChildren(finish, <the same four with left and right swapped>)` equals `new MathFinish(POW, rare, vector, y, x)` |

   Then `build/sbt catalyst/Test/compile` names any switch the table missed; give it the arm its
   `MathBinary` neighbour has, and name the file in 12.9's 358f1 bullet.
4. `VarkaMathExactSuite.java`, a private helper and two tests after #1833's special-pair test.
   The helper `finishFailures(VarkaVectorIR root, long[] lits, double[] xs, double[] ys,
   DoubleBinaryOperator want)` is written from `fixedVectorFailures`'s body (#1833): for each lane
   count of `List.of(2, 4, 8)`, options `VarkaMatrixRuns.BASE.withLanesOverride(lanes)`, skipped
   where `Lane.emitLanes(options, Lane.DOUBLE) == 0` as that helper skips; emitted with 2 columns
   and `lits.length` literals; run over each of `NULL_PATTERNS`, column 0 nulled by the pattern and
   column 1 by the pattern one row on, as `fixedVectorFailures` nulls them; and each row expected
   null where either operand is null, else `want.applyAsDouble(x, y)` by raw bits (the inputs hold
   no NaN pair, so no lane needs the two-NaN rule). It returns the failing rows' descriptions; each
   test asserts the list is empty. No `Fn` record is built.
   - "a finish replaces exactly its rare lanes by the call": root `new MathFinish(MathFn.POW,
     new Compare(CompareOp.IEEE_LT, X, lit(0)), new IntArith(IntOp.MUL, Overflow.WRAP, X, B), X,
     B)` with the literals `bits(0.0)` (the suite's `lit` and `bits` helpers; a compare of two
     doubles is at the `DOUBLE` lane); over 64 rows, row `i` the pair `x = -2.0 + i / 16.0`,
     `y = 1.0 + (i % 5) * 0.5`; `want` is `x < 0 ? StrictMath.pow(x, y) : x * y` (a NaN where
     `x < 0` and `y` is not an integer, `StrictMath.pow`'s own bits).
   - "a finish with no rare lane is its vector": the same root over 64 rows `x = i / 16.0`,
     `y` as above: every row is `x * y`.
5. The plan: a bullet under 12.9, which is this section's outcome (BUILD_SHEETS section 7's
   "Outcome"), "358f1 (<date>, built on `varka-358f1-finish`, PR #<n> open):
   ...", and the dated entry at the front of row 358's parenthesis in `m8/PLAN.md` ("*<date>*:
   358f1 built on `varka-358f1-finish`: `MathFinish`, a vector whose rare lanes a per-lane call
   finishes; no SQL path yet").

**Lists this part touches.** A new IR record: the suites that walk every node type
(`git grep -l -E 'getPermittedSubclasses|a node type was added' sql/catalyst/src/test`: on
master `VarkaLaneFuzz`, `VarkaNodePropsSuite`, `VarkaReproductionSuite`, `VarkaSmtNodesSuite`,
`VarkaVectorIRSharingSuite`, `VarkaEmitCostSuite`, `VarkaEmitterBudgetSuite`,
`VarkaLaneTypeSuite`, `VarkaWithChildrenSuite`) all run in command 2; those the table does not
name need no edit if they pass. `ADDING_AN_EXPRESSION.md` "What a port touches": `VarkaVectorIR`,
`VarkaVectorWalk`, `VarkaReference`, `VarkaIrGrammar`: yes; the compiler, `VarkaCoverageSuite`,
`census_curated.txt`, the docs' math paragraph and `VarkaFamily.MATH`: stay (no SQL shape builds
the node). No generated file moves. No `ownJvm`: the node's kernels hold the double lane alone.

**Commands.**

1. `catalyst/Test/compile`.
2. Started as `dev/varka_bg.sh start f1 -- flock "$VARKA_HEAVY_LOCK" build/sbt '...'` and
   polled with `dev/varka_bg.sh wait f1 100` (`sql/varka/AGENTS.md`, "Processes"; the exact suite
   runs 2^24 samples a function and takes minutes): `catalyst/testOnly *VarkaMathExactSuite *VarkaLaneTypeSuite *VarkaWithChildrenSuite
   *VarkaEmitCostSuite *VarkaEmitterBudgetSuite *VarkaRangeAnalysisSuite *VarkaIrFuzzSuite
   *VarkaLaneFuzz *VarkaNodePropsSuite *VarkaReproductionSuite *VarkaSmtNodesSuite
   *VarkaVectorIRSharingSuite *VarkaSameAnswerContractSuite`: `Failed 0, Errors 0`, and
   `VarkaMathExactSuite` reports B0's count plus 2.
3. The planted checks, each once, then `git checkout -- <file>`: in `emitMathFinish`, write
   `1L << (k + 1)` for `1L << k`; the first test of step 4 must fail at 2, 4 and 8 lanes. Then
   delete the five instructions of the guard (the `lload`, `lconst_0`, `lcmp`, `ifeq(done)` and
   `labelBinding(done)`, with `done`'s `newLabel`); both tests must still pass (the guard is a
   speed path only). Record both in 12.9.
4. `git diff --exit-code -- sql/varka/*.json docs/sql-varka.md` exits 0. Then BUILD_SHEETS
   section 6 and `dev/varka_ops/pre-pr-slot.sh <worktree>`.

**Done when** merged with a green Build and option matrix. **Not here:** no port, no flag.

#### 12.5.3 358f2: the `pow` expansion and its cap

- **Title:** `[VARKA-358] Write pow as its exact fdlibm port in IR`. **Branch:**
  `varka-358f2-port`, from master after 358f1 and 358f0 merged. Size about 760.
- **B0.** 12.2's admission check, lines 1, 3, 4 and 5; `git grep -c 'record MathFinish' --
  sql/catalyst/src/main` prints one line, ending `:1`; `grep -c '^### L25' /home/max/proj/vfdlibm/PROOFS.md`
  on `vfdlibm`'s `main` (after `git -C /home/max/proj/vfdlibm fetch -q origin`, read with
  `git show origin/main:PROOFS.md`) prints `1` (if 358f0 recorded another number in 12.9, grep
  for that one and write it wherever this sheet says L25). `grep -n '<artifactId>vfdlibm' -A1
  sql/catalyst/pom.xml` prints the version line: note it.

**Steps.**

1. `sql/catalyst/pom.xml`: if the version is `0.2.0`, set `0.3.1`, and in
   `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaMathPortBenchmark.java` set
   `VFDLIBM_VERSION` and the Javadoc's `vfdlibm 0.2.0` to `0.3.1` (its committed results files
   stay, named for 0.2.0). If it is `0.3.1` or later, change neither.
2. `VarkaMathPort.java` (catalyst main, `codegen/varka/`): the header comment names e_pow.c among
   the files under the 2004 notice; the class Javadoc's last paragraph adds that `pow` follows
   `vfdlibm`'s `Pow.pow`, its common path in the vector and its other lanes finished per lane
   (`MathFinish`), the guard L19's and the words L25's.
3. `Fault`: `GUARD_ADMITS_NEGATIVE_X` and `GUARD_MISSES_SUBNORMAL`, each with a one-line Javadoc
   naming its `vfdlibm` fault; the enum's Javadoc names `Pow`'s three faults by name, `dropT2`
   as `DROP_CORRECTION`.
4. The constants and helpers of 12.3.1 under a section comment `// pow, from e_pow.c`, after
   `log10`'s; then `pow(x, y)`, public, and `pow(x, y, fault)`, package-private, as 12.3.1 writes
   them, with a Javadoc in the form of `exp`'s: what it follows, the lemmas (L13, L19, L20, L25,
   L7, L9, L3), the finish, and the null rule; and
   `static boolean powFinishesEveryLane(@Nullable Double x, @Nullable Double y)` (12.3.5 item 4),
   computed with the same constants (`x`: its bits outside `[COMMON_LO, COMMON_HI)` or
   `X_ONE_BITS`; `y`: its bits a zero's, in `Y_SPECIAL_BITS`, or `|y|`'s bits at or above
   `fromHiBits(HY_HUGE + 1)`).
5. `VarkaEmitBudget.java`: `POW_PORT_MAX_CHAIN_DEPTH = 128` after `PORT_MAX_CHAIN_DEPTH`, with
   the Javadoc of 12.3.4's first paragraph (its height as the suite measures it, the reason, and
   that only `VarkaMathPort.pow` builds a `MathFinish`); `capOf` gains a parameter `finish`, read
   first after an explicit cap (`if (finish) { return POW_PORT_MAX_CHAIN_DEPTH; }`), and
   `chainDepthCap` passes `VarkaVectorIR.holdsFinish(root)`, a new `static boolean
   holdsFinish(VarkaVectorIR root)` in `VarkaVectorIR` written as `holdsReinterpret` is, beside it; `chainDepthCap`'s Javadoc's last
   sentence adds "and a tree that holds `pow`'s port, a `MathFinish`, takes
   `POW_PORT_MAX_CHAIN_DEPTH`". Every other caller of `capOf` (`git grep -n 'capOf(' --
   sql/catalyst/src/main`) passes the same.
6. New file `sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaPowPortSuite.java`
   (catalyst test), `@VarkaSuite` with no `ownJvm` (the port holds the double and long lanes
   only, of one lane count), built from `VarkaMathPortSuite.java` section for section for two
   operands, `X` and `Y` both `DOUBLE` columns 0 and 1:
   - `constantsMatchTheirWords`: every new constant against its C words, as that suite's test.
   - `sampledDifferential`: `varka.math.samples` pairs (2^24 by default) over four draws,
     uniform bit pairs, the baseline's (`x` in `[1e-6, 1e6)`, `y` in `[-10, 10)`), #1833's
     `powDraw` (copy it), and negative `x` from -10 to 10 beside integer and half-integer `y`;
     each lane against `StrictMath.pow` and `VFdlibm.pow` (over `DoubleVector.SPECIES_PREFERRED`)
     by raw bits, a lane of two NaNs with different bits passing by `VarkaSameAnswer`'s rule for
     `new MathBinary(MathFn.POW, X, Y)` as `VarkaMathExactSuite.mismatch` applies it.
   - `fixedVectors`: the cross of x words `0x00100000`, `0x3fefffff`, `0x3ff00000`, `0x3ff3988e`,
     `0x3ff3988f`, `0x3ffbb679`, `0x3ffbb67a`, `0x40000000`, `0x7fefffff` (each high word with
     low words 0 and `0xffffffff`, 16 doubles either way, both signs), zeros, subnormals, both
     infinities and the eight NaN patterns of `VARKA-357.md` 12.5.1, against y values 0, -0, 1,
     -1, 2, -2, 0.5, -0.5, 3, 3.5, the doubles beside `2^31` and `2^64`, both infinities and two
     NaNs; and pairs aimed at the thresholds of lines 266, 272 and 306 (`x = 2`, `y` at 1024,
     -1075, -1022.5 and their 16 neighbours); at `lanesOverride` 2, 4 and 8, over the four null
     patterns, as that suite's fixed vectors run.
   - `everySubsetOfLanesRare`: at `lanesOverride` 4 and 8, for each mask of the lanes, the lanes
     in the mask a guarded pair (`(-2.0, 3.0)`, `(0.0, 2.5)`, `(2.0, 2.0)` in turn) and the
     others common pairs (`(1.5, 3.25)`): every lane is `StrictMath.pow`'s.
   - `depthIsWithinThePowCap`: the root's height (that suite's `depth`) in `(64, 128]`;
     `VarkaLoopEmitter.fitsBudgets(List.of(root), 2, portBase())` true; the largest emitted
     method under `methodByteBudget()`, its bytes in the assertion message (record them).
   - `powStopsAtItsCap`: that suite's `portStopsAtTheCap` for `pow`, the stop at
     `POW_PORT_MAX_CHAIN_DEPTH` and the message `MAX_CHAIN_DEPTH=128`.
   - `declinedWithoutAByteBudget`: with `methodByteBudget` 0 the message holds
     `MAX_FUSED_NODES=64`.
   - `referenceEvaluatesThePort`: `VarkaReference` over the port's tree answers `StrictMath.pow`'s
     bits on 4096 pairs of the baseline draw.
   - `plantedFaultsAreCaught`: each of the three faults fails the sampled differential.
   - `literalsTheGuardAlwaysFinishes`: `powFinishesEveryLane` true for `y` in 0.0, -0.0, 1.0,
     -1.0, 2.0, 0.5, `0x1.00001p31`, infinities, NaN and for `x` in -1.0, 0.0, 1.0,
     `Double.MIN_VALUE`, `+inf`; false for `(null, 3.0)`, `(2.0, null)` and `(null, -2.0)`.
7. The plan: 12.9's line and row 358's dated entry.

**Lists this part touches.** No new IR record (358f1's). `ADDING_AN_EXPRESSION.md` "What a port
touches": none of its rows (no compiler arm, no coverage row). No generated file moves: no SQL
shape reaches the port. `VarkaMathPortSuite`: unchanged (its unary `Fn` does not take `pow`).

**Commands.**

1. `catalyst/Test/compile`.
2. `catalyst/testOnly *VarkaPowPortSuite *VarkaMathPortSuite *VarkaEmitterBudgetSuite`:
   `Failed 0, Errors 0`; `VarkaMathPortSuite` as before, so the cap change moved no other port.
3. The planted check, once, reverted: in `pow`, use `ushr` for `sar` in `jz`; the sampled
   differential must fail. Record the mismatch count in 12.9.
4. `dev/varka_emit.sh --asm` over the port's kernel, once (`VARKA-356.md` 11 item 7): the loop
   holds no fused multiply-add and the call only behind the finish's branch; write what it shows
   in 12.9. Then `git diff --exit-code -- sql/varka/*.json docs/sql-varka.md` exits 0, then
   BUILD_SHEETS section 6 and `dev/varka_ops/pre-pr-slot.sh <worktree>`.

**When it does not come out as planned.** (1) The height is above 128, or the default emit
declines the kernel by its byte budget: stop and report the height, the bytes and the message;
the lead then plans the slimmer form (the guard's parts as fewer compares, or the log half as its
own group) before 358f3 starts. (2) The differential fails only on NaN lanes: stop and report.
(3) It fails on admitted lanes only at one width: stop and report (L25 (b) is a statement about
every width).

**Done when** merged with a green Build; `VarkaPowPortSuite` holds `pow`'s port to two oracles.
**Not here:** no flag, no compiler arm, no benchmark.

#### 12.5.4 358f3: `mathPortPow`, and the allocation windows

- **Title:** `[VARKA-358] Let pow take its fdlibm port behind one flag`. **Branch:**
  `varka-358f3-flag`, from master after 358f2 and 357b2. Size about 430.
- **B0.** `grep -c 'public VarkaVectorIR pow(VarkaVectorIR x, VarkaVectorIR y)'` on
  `VarkaMathPort.java` prints `1`; `grep -c 'mathPortSinh'` on `VarkaEmitOptions.java` prints a
  number above 0 and `grep -c 'mathPortPow'` prints `0`; `grep -n 'static boolean
  answersSparksCall(MathFn fn, int jdk, String arch)'` and `grep -n 'portOrCall('` on
  `VarkaMathPort.java` and `VarkaMathCompiler.java` print their lines. Whether the allocation
  windows are on master: `grep -c 'noAllocationPerBatchTwoOperands'` on
  `VarkaMathExactSuite.java`; note it. Before the first edit, the `@Test` counts of
  `VarkaMathCompilerSuite.java`, `VarkaMathExactSuite.java` and `VarkaPowPortSuite.java`.

**The lane count.** `MathFinish` unrolls its calls over a baked lane count, which
`lanesOverride=1 or 16` and `validityByWidth=false` leave unbaked (`VarkaMathPort.pow` emitted
there throws "a per-lane math call needs a baked lane count", VarkaPowPortSuite's matrix
failure of 30 November 2026). The per-lane two-operand call the gate would keep is unrolled over
it too, so `portOrCall2` declines the whole shape, by `NO_BAKED_LANES_FOR_A_CALL`, where
`Lane.emitLanes` for the double lane is 0 (`VarkaMathPort.bakesCallLanes`); a test runs it at
those two options.

**Steps** (the model for each is the file 357b2 changed for `mathPortSinh`):

1. The flag `mathPortPow`, at 357b2's steps 1, 2, 6 and 7: the component after the last
   `mathPort` flag (`mathPortTanh` if 357b5 merged, else `mathPortCosh`), `DEFAULTS` `false`, tag
   `new FlagTag("portPow", true)`, `Subject.DEFAULTS`, `Optional.of(MathBinary.class)`; its
   Javadoc names e_pow.c, the finish, that both forms are `StrictMath.pow`'s bits where the
   compiler builds the port, the cases of 12.3.5, and "one flag per built port (the owner,
   22 November 2026)". `VarkaMatrixRuns.C2_OPTIONS` gains `"mathPortPow"` and
   `COMPILED_NODE_KINDS` `VarkaVectorIR.MathBinary.class`; `VarkaMatrixSuite`'s `changesC2` line;
   `VarkaEmitOptionSuite`'s lists, the `"mathPort"` configurations gaining `"mathPortPow=true"`,
   and `withMathPortPow(true).canonical()` ending `|portPow)`.
2. `VarkaMathPort.java`: `answersSparksCall`'s switch gains `case POW -> jdk ==
   PORTS_EXACT_ON_JDK;`, and its Javadoc "pow on JDK 25 on every architecture, where
   `StrictMath.pow` is e_pow.c".
3. `VarkaMathCompiler.java`: the `Pow` arm calls `portOrCall2(MathFn.POW, f.left(), f.right(),
   ...)`, written after `portOrCall` with its Javadoc the five cases of 12.3.5, taking each
   operand's literal value where `x` or `y` is a `Literal` of `Double` value; `flagged`'s `POW`
   case reads `mathPortPow()`; the class Javadoc's `pow` sentence adds "and its fdlibm port under
   `mathPortPow`".
4. `VarkaPowPortSuite.java`: `answersSparksCallForPow`, planted values only: `POW` true at
   `(25, "amd64")` and `(25, "aarch64")`, false at `(26, "amd64")` and `(21, "aarch64")`.
5. `VarkaMathCompilerSuite.java`, as 357b2's step 9 with `pow(x, y)`: `portFlagSelectsTheForm`
   gains `pow(x, y)` and `pow(x, 3.0D)` (a `MathFinish` root exactly when the gate holds, else the
   `MathBinary`); `portKeepsTheCallWhereItBoxes` and `portOverTheBudgetsKeepsTheCall` gain
   `pow(x, y)`; a new test `powLiteralTheGuardFinishesKeepsTheCall`: under `mathPortPow`,
   `pow(x, 2.0D)`, `pow(x, 0.5D)`, `pow(x, -1.0D)`, `pow(x, 0.0D)`, `pow(x, 1.0E10D)` and
   `pow(1.0D, x)` build the `MathBinary`, `pow(x, 3.0D)` and `pow(2.0D, x)` the port (each
   `assumeTrue` on the gate where its assertion needs it).
6. `VarkaMathExactSuite.java`: 357b2's `ports()` gains `pow(x, y)` over #1833's `powDraw`,
   `pow(x, 3.0D)` over `x` in `[-10, 10)` (half its lanes finished) and `power(x, y)`, against
   `StrictMath.pow`, each kept only where the gate holds.
7. The allocation windows. If B0's grep printed `0`, bring in commit `3d8c768e425` (branch
   `varka-358-pow-alloc-w`): `git cherry-pick 3d8c768e425`, keeping master's side of any
   conflict and adding the commit's lines; it adds `assertNoAllocation(Fn, VarkaEmitOptions)`,
   the two-operand window `noAllocationPerBatchTwoOperands` (through the planted `Math.pow`, the
   emitter's shape) and `m8/results/VARKA-358-pow-allocation.txt`, the "before": `StrictMath.pow`'s
   call kernel at about 96 bytes a row. Then a third window, `@Order(3)`, "pow's port kernel
   allocates nothing a batch on the common path": under `mathPortPow` (the port built as
   `compiledPort` builds it, `assumeTrue` on the gate, on `lanesOverride() == 0` and on the host's
   64-bit masks not falling back, where the compiler keeps the call, VARKA-636), column 0 at
   `1.5 + i * 0.001` and column 1 at `3.25 + i * 0.001`. L19 admits every row of it: `x` in
   `[1.5, 2.53)` is positive, normal and not 1, `y` in `[3.25, 4.28)` is none of the special
   values and far below `2^31`, and `y * log2(x)` under 6 is inside lines 266 and 272 with a
   normal result; the test asserts the two ranges by a loop over the input before the window, so
   the window counts the port alone. `assertNoAllocation` holds it: the "after".
8. `VarkaCoverageSuite.scala`: the `pow` rows #1833 added (`git grep -n 'pow(' --
   sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaCoverageSuite.scala`
   prints two, `pow(x, x2)` and `IF(x2 IS NULL, 0.0D, pow(x, x2))`): both gain `portArm = true`,
   since under the flag each compiles to a tree that holds the port, and `pow(x, x2)`'s note the
   suffix "; under mathPortPow, e_pow.c's common path as IR nodes and its other lanes by a
   per-lane StrictMath.pow, the same bits on JDK 25"; the `IF` row's note stays. The port-arm
   test's options gain `.withMathPortPow(true)`.
9. Run `dev/varka_regen_generated.sh --all` (bare). Expected diff: `coverage.json` and the
   generated support table of `docs/sql-varka.md` move in the `pow` rows' `note` and `math_form`
   only; `emitted_bytes.json`, `width_audit.json` and the census do not move.
10. The plan: 12.9's line and row 358's dated entry.

**Lists this part touches, and those it leaves.** As 357b2's (`VARKA-357.md` 12.5.3, the
paragraph after step 13), with `mathPortPow` for `mathPortSinh`: `C2_OPTIONS` yes; `FULL` in
`VarkaTestReach.java`, `pairGroups`, `skips.tsv`, `streamOptions`: no; `census_curated.txt`, the
docs' math paragraph and `VarkaFamily.MATH`: stay; step 8 of `ADDING_AN_OPTION.md`: `git grep -n
-i mathPortPow` matches every hit of `git grep -n -i mathPortSinh` outside 357b's own tests.

**Commands.**

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `catalyst/testOnly *VarkaEmitOptionSuite *VarkaShapeCacheSuite *VarkaMatrixSuite`.
3. `catalyst/testOnly *VarkaMathCompilerSuite *VarkaMathExactSuite *VarkaPowPortSuite`:
   `Failed 0, Errors 0`; against B0's counts, `VarkaMathCompilerSuite` plus 1,
   `VarkaMathExactSuite` plus 2 where step 7 cherry-picked (`3d8c768e425`'s window and the
   port's) and plus 1 where it did not, `VarkaPowPortSuite` plus 1. On this x86 JDK 25
   laptop no test is cancelled but by `lanesOverride`; a cancelled one names its reason.
4. The planted check, once, reverted: in `portOrCall2`, build the port with
   `Fault.DROP_CORRECTION`; `portSampledDifferential` must fail naming `pow(x, y)`. And in the
   port's window, set column 1 to the constant 2.0 (every lane finished): it must fail, which
   shows that the finish's call is what allocates. Record both in 12.9.
5. Step 9's regeneration, then `catalyst/testOnly *VarkaCoverageSuite`, then
   `dev/varka_matrix.sh --config mathPortPow=true --suites
   VarkaMathCompilerSuite,VarkaMathExactSuite,VarkaCoverageHarnessSuite,VarkaCoverageDifferentialSuite`,
   then BUILD_SHEETS section 6 and `dev/varka_ops/pre-pr-slot.sh <worktree>`.

**Done when** merged with a green Build and a green option matrix (`mathPortPow=true` included).
**Not here:** no default turned on (358f5).

#### 12.5.5 358f4: the probe, `VarkaPowPortBenchmark`

- **Title:** `[VARKA-358] Time pow as its port against its per-lane call`. **Branch:**
  `varka-358f4-probe`, from master after 358f2. Size about 620.
- **B0.** `git ls-files | grep -c VarkaPowPortBenchmark` prints `0`; `grep -c 'public
  VarkaVectorIR pow(VarkaVectorIR x, VarkaVectorIR y)'` on `VarkaMathPort.java` prints `1`.

**The lane count (30 November 2026, from PR #1901).** `VarkaMathPort.pow` builds `MathFinish`,
which unrolls its calls over a baked lane count, and emitted at none it throws "a per-lane math
call needs a baked lane count" (`lanesOverride=16` with `validityByWidth=false` leaves the long
lane's count unbaked). The probe emits at the benchmark base's default options, where the count
is baked, so the port arm needs no gate; a dry run that throws this message means the options
were changed: stop and report them, do not catch the exception. The library arm's label names
`vfdlibm` as master pins it (`VarkaMathPortBenchmark.VFDLIBM_VERSION`, see the pom): the
probe takes that constant, not a literal, which is what keeps its label and the pom's release in
step. Part 358f2b (the four cap and depth tests, `varka-358f2b-cap-tests`) is separate
and 358f4 does not wait for it.

**Steps.**

1. New file `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaPowPortBenchmark.java`
   (catalyst test, beside `VarkaMathPortBenchmark.java`), built from it section for section
   (licence header, `VarkaBenchmarkBase`, the equal-width check, the inline flag check, the
   vfdlibm jar check, the allocation and tier notes, the dry run), for two columns. What differs:
   - Four arms a table, in this order: `StrictMath.pow, one call per row` (Spark's call, the base
     of `Relative`); `vfdlibm <VFDLIBM_VERSION> VFdlibm.pow, one call per vector`; `Varka kernel,
     the per-lane call` (`new MathBinary(MathFn.POW, X, Y)`); `Varka kernel, the port inline`
     (`new VarkaMathPort(table).pow(X, Y)`).
   - Four input classes: `ordinary` (`x` in `[1e-6, 1e6)`, `y` in `[-10, 10)`, the math
     baseline's `pow(p, y)`, where no lane is guarded but the rare `y` of part 5); `one pair in 64
     special`; `every pair special`; and `negative x, y = 3` (`x` in `[-10, 10)`, `y` the column
     of 3.0, half its lanes finished). A special pair is one of nine kinds, equally likely: a
     negative `x` with an integer `y`, a negative `x` with a non-integer `y`, a zero or subnormal
     `x`, an infinite or NaN `x`, `x = 1`, a special `y` (0, +-1, 2, 0.5), `|y|` above `2^31`, a
     pair whose `y*log2(x)` is past 1024 or -1075, and a subnormal result.
   - The bit check before timing: every arm against `StrictMath.pow` per row, a lane of two
     NaNs with different bits by `VarkaSameAnswer`'s rule; any difference fails the run.
   - The allocation note per arm and table: the per-row and call arms about 96 bytes a row on
     `ordinary`, the port's 0 there (a reading, not a check).
   - The Javadoc's dispatch commands are 12.5.6's.
2. The plan: 12.9's line and row 358's entry.

**Commands.** `catalyst/Test/compile`; the dry run, `flock "$VARKA_HEAVY_LOCK" build/sbt
"project catalyst" 'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' "Test/runMain
org.apache.spark.sql.VarkaPowPortBenchmark"` prints the bit check passing for every class; then
BUILD_SHEETS section 6 and `pre-pr-slot.sh`. **Planted check**, once, reverted: build the port
arm with `Fault.DROP_CORRECTION`; the dry run must fail at the bit check. **No pair**: the class
is new, so no base exists to pair it with; 358f5's runs are its record.

**Done when** merged with a green Build. **Not here:** no dispatch, no results file.

*Amended 29 November 2026* (`VARKA-715.md` 8.3): 358f4 names its classes `record
PairInputs(String label, double[] xs, double[] ys)`, built by `static List<PairInputs> inputs()`,
with `CHUNK` and `BUFFER_ROWS` as in 357b3's probe, so that part 715c can sweep the same classes.

#### 12.5.6 358f5: the measurement and the default

**Title:** `[VARKA-358] Decide pow's default from the runner sweeps and the probe`.
**Branch:** `varka-358f5-default`, from master after 358f3, 358f4 and 715c merged. **Unheld on 9 December 2026** by the owner's word, after row 716 named the cause: the pre-#1981 `D2I`-into-a-512-bit-int-species lowering in `VarkaMathPort.reduce`, which #1981 (row 728) replaced with a single `D2L`; the fingerprint is lanes 4-7 of an eight-lane vector and a level-4 compile two to three batches before the wrong batch, and every rerun is right (`VARKA-716.md` 9, merged as #2033). The 9V74 verification the row names as its next step is still owed, so the verdict this part writes must say whether its readings came from a host where that shape was ever exercised. The lead
dispatches the runs; the builder commits the files and writes the verdict (added 30 November 2026,
so that `dev/varka_task_new.sh 358 --part 358f5` reads it).

The lead's to dispatch (`m8/BUILD_SHEETS.md` section 7). It opens a plan-only pull request
first, so that the runs have a number `<n>`, registers 12.6's predictions in 12.9 as
"registered", then:

1. At 256 and 128 bits on the EPYC 7763, twice at 256:

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaPowPortBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaPowPortBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16 -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"

   the first dispatched again after it finished, for the re-run. A run that drew another CPU
   fails at the CPU probe with `CPU mismatch!`; do not dispatch again (5.2 step 2's rule).
   Beside them, the stack sweep of `VARKA-715.md`, with 715c's `pow` arms, twice at 256 bits:

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 -f class=VarkaStackSweepBenchmark -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend* -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"

   committed in step 2 as `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-358f5-results.txt` and
   `-runner-epyc7763-358f5-2-results.txt`, each with its provenance file.
2. Each run's artifact into a new empty directory, as 5.2 step 3, then under
   `sql/catalyst/benchmarks/` as `VarkaPowPortBenchmark-jdk25-runner-epyc7763-results.txt`,
   `-runner-epyc7763-2-results.txt` (the re-run) and `-runner-epyc7763-128bit-results.txt`, each
   with its provenance file; read every provenance's `cpu:` line before committing.
3. Apply section 12.6's rule, computing from the files (from the two sweep files' medians, as
   section 12.6's amendment reads it, with the probe's own verdict beside), and write the verdict
   and its numbers in section 12.9;
   score section 12.6's predictions, the allocation readings beside them: the call arms' bytes a
   row are the "before" of `results/VARKA-358-pow-allocation.txt` measured on the runner, and the
   port's the "after".
4. **If the rule turns the flag on**: as `VARKA-357.md` 12.5.7 item 4 (`DEFAULTS` and `TABLE` to
   `true`, the tag `new FlagTag("callPow", false)`, `VarkaEmitOptionSuite`'s lines and the
   configuration `mathPortPow=false`, the coverage rows' form to `exactForms(1)` with the note
   "e_pow.c as IR nodes by default, its guarded lanes by a per-lane StrictMath.pow; the
   per-lane StrictMath.pow call where the port would box, not fit, or finish every lane, the same
   bits on JDK 25", `census_curated.txt`'s line to the same words, `dev/varka_regen_generated.sh
   --all`, the suites of 358f3's commands). Then **the pair run** on that pull request, which
   shows what the flip does to the math baseline's `pow` sections and that no other got slower:

        gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true -f class=VarkaMathBaselineBenchmark -f rounds=5 -f expected-cpu="AMD EPYC 7763"

   read as `sql/varka/skills/benchmarking.md` point 4 says, its summary quoted in 12.9: `pass`,
   with `pow(p, y)` and `pow(p, 3.0)` faster by the median and the best. A flag the rule leaves
   off changes no file and needs no pair.

**Done when** the three results files are committed from runs on the EPYC 7763, the verdict is in
12.9 with its numbers, and the flag's default is the rule's.

### 12.6 The rule that sets the default, and the predictions

`VARKA-357.md` 12.6 item 1's rule, for `pow`, from the committed probe files by `Best Time(ms)`,
the port arm against the per-lane call arm: the flag turns on when, in both 256-bit runs, the
call's best time is at least 1.3 times the port's on `ordinary` and on `one pair in 64 special`,
and on `every pair special` the port's is at most 1.3 times the call's. Otherwise it stays off: a
reading within 1.3x is a tie, and a tie keeps the call. The 128-bit run and the `negative x, y =
3` table decide nothing: at two lanes the compiler keeps the call (12.3.5 item 3), and the
negative-x table is what 12.8.2's question 1 reads.

*Amended 29 November 2026* (`VARKA-715.md` 3.3, by the owner's word "D1. b" on
vecbricks/vfdlibm#202): the three conditions are read from the medians of the two 256-bit stack
sweeps 358f5 dispatches (12.5.6 item 1), the per-lane call's median against the port's on each
class, in place of the probe's best times, as `VARKA-357.md` 12.6's amendment reads `sinh`'s. The
port finishes its rare lanes by calls (`MathFinish`), the shape vfdlibm moved `tanh` away from.
The probe's runs are still committed and their verdict is written beside the sweep's; where the
two disagree, the sweep's decides (the owner's answer to `VARKA-715.md` 10's question 1, 30
November 2026).

**Registered predictions** (scored by 358f5):

1. `ordinary` at 256 bits: the port's best time is below half the call's (the library reads
   about five times `StrictMath` on this CPU, `VARKA-356.md` 11 item 9, on the same draw; a
   kernel pays its loads, stores and the guard), so the rule turns the flag on.
2. `every pair special`: the port within 1.3x of the call (every lane finished, plus a vector body
   at four lanes).
3. Allocation on `ordinary` at 256 bits: the call arm about 96 bytes a row, the port 0.
4. `negative x, y = 3`: the port faster than the call, by less than on `ordinary`.
5. No committed shape's bytes move in 358f1 to 358f4 (each part's regeneration scores it).
6. 358f2's largest emitted method between 3500 and 6000 bytes, and its height 109 within a few
   levels (the IR may cross a lane where the Python model does not).

### 12.7 Tests and proofs

| test | part | what it holds | the slip only it catches |
| :--- | :--- | :--- | :--- |
| `VarkaMathExactSuite`, the finish's two tests | 358f1 | `MathFinish` replaces exactly its known-true lanes, at 2, 4 and 8 lanes, over nulls | a lane index off by one; a null lane called |
| `VarkaPowPortSuite`, sampled differential | 358f2 | the port's kernel against `StrictMath.pow` and `VFdlibm.pow` over 2^24 pairs, four draws | a wrong operand or order away from the edges |
| `VarkaPowPortSuite`, fixed vectors | 358f2 | every guard word and threshold with neighbours, both signs, the special values, at three widths, four null patterns | a compare off by one double; a literal on a null lane |
| `VarkaPowPortSuite`, every subset of lanes rare | 358f2 | the finish beside common lanes in every position | a finish that writes the wrong lane |
| `VarkaPowPortSuite`, planted faults | 358f2 | `vfdlibm`'s three faults fail the differential | a check that cannot fail |
| `VarkaPowPortSuite`, depth, cap, budgets, reference | 358f2 | height in `(64, 128]`, the stop at 128, the op cap without a byte budget, the reference evaluator | a tree that silently stops fusing |
| `answersSparksCallForPow`, `powLiteralTheGuardFinishesKeepsTheCall` | 358f3 | the gate on planted JDKs; the literal rule | the port where it cannot win or is not Spark's |
| `VarkaMathCompilerSuite`, `VarkaMathExactSuite` port cells | 358f3 | which form the compiler builds; the compiled SQL against `StrictMath.pow` | a compiler that builds another tree than the suite's |
| the three allocation windows | 358f3 | the call's emitter shape and the port allocate nothing a batch; `StrictMath.pow` itself does | a port kernel that boxes or calls on common lanes |
| `VarkaCoverageSuite`, port-arm test, coverage differential | 358f3 | a row's port arm built exactly when its flag builds it | a stale coverage note |
| `vfdlibm` L19, L20 (`PowTest`) and L25 (`ProofsTest`) | 358f0 | the guard, line 307, the long words | a departure from the C with no proof |

**Registry suites.** 358f1 adds an IR record, so the suites that walk every node type run in its
command 2. No proof file under `sql/varka/proofs/`: no lowering is exact only over a bound. No
fuzz production: the IR fuzzer draws no port (question 3 of section 10).

### 12.8 Risks, what only a JVM settles, and questions for the owner

#### 12.8.1 Risks, and what only a JVM settles

1. **Depth and size.** 12.3.4's height and bytes are a Python model's. Settled by 358f2's depth
   test and the default emit; its paragraph "When it does not come out as planned" applies, and
   the compiler keeps the call anyway (12.3.5 item 5), so no answer is at risk.
2. **The finish's branch in a loop.** It is the first data-dependent branch in a value lowering;
   C2 may compile it as a branch or not inline the call path. The probe's `ordinary` table
   prices it, and 358f2's `--asm` read shows it (command 4).
3. **Null and masked lanes.** The masked body reads the condition's known-true word, so a null
   lane is never called; the fixed vectors' null patterns and the finish's own tests hold it.
4. **The oracle bump.** 0.3.1 replaces 0.2.0 for every port's tests where 358f2 lands before
   357b5; by `vfdlibm`'s contract the bits are the same, and 357b5's step 1 then starts from
   0.3.1 (`VARKA-357.md` 12.5.6, corrected the same day).
5. **358r.** If 358f5 turns the flag on after 358r has run, the baseline's `pow` rows are stale;
   358f5's pair run is then the record of what moved, and a refresh is 358r's to repeat.
6. **Only the runners settle** 12.6's rule. Only a JVM settles that the kernel's bits equal
   `StrictMath.pow` (358f2's differential).

#### 12.8.2 Questions for the owner

1. **Negative `x`.** L19 finishes every negative `x`, so `pow(x, 3.0)` over a column of both
   signs finishes half its lanes. (a) As `vfdlibm`: finished per lane. (b) A later part computes
   lines 131-144's `yisint` and the sign `s` in the vector, admitting a negative `x` with an
   integer `y`, with a `vfdlibm` lemma of its own. *Recommended: (a) now*, and (b) only if
   358f5's `negative x, y = 3` table shows the finish costing more than 1.3x of the port on
   `ordinary`, as a row of `m10/SCOPE.md`. **Default applied: (a).**
2. **The cap.** (a) A cap of its own for `pow`'s port, 128, read where a tree holds a
   `MathFinish`. (b) `PORT_MAX_CHAIN_DEPTH` raised to 128 for every port. *Recommended: (a)*: it
   moves no other port's tests or 357b's predictions. **Default applied: (a).**
3. **A literal exponent the guard finishes** (`pow(x, 2.0D)`). (a) The compiler keeps the
   per-lane call (12.3.5 item 4). (b) Exact nodes for `y == 2`, `0.5` and `+-1` in the default,
   as the opt-in mode plans them. *Recommended: (a)*: (b) needs a lemma on each NaN and signed
   zero the C's early return gives, and the call is already Spark's bits. **Default applied:
   (a).**

### 12.9 Outcome of the parts of this section

To be written by each part: the builder writes "built on `<branch>`, PR #<n> open", the lead
"merged as #<n>"; each part adds what it measured, each prediction scored, and anything that went
otherwise than its sheet.

- **358f1** (29 November 2026, built on `varka-358f1-finish`, merged as #1883 (`7850cd18d52`)): `MathFinish`, the
  node of 12.3.3, with its record, the registries `MathBinary` is in, its lowering and its
  reference arm, and two tests in `VarkaMathExactSuite` (`finishReplacesItsRareLanes`,
  `finishWithNoRareLaneIsItsVector`). The registry suites of the sheet's command 2 (13 suites)
  ran `Failed 0, Errors 0` (197 tests, 2 opt-in cancels that were there before), and
  `VarkaMathExactSuite` reports 8 tests, B0's 6 plus 2. B0 printed what the sheet says (57
  sites of `MathBinary`, 6 tests).

  Planted checks: `1L << (k + 1)` in `emitMathFinish` fails the first test at 2, 4 and 8 lanes
  and leaves the second passing; deleting the guard (the compare and branch on the calling-lanes
  word, with its label) leaves both passing, as the sheet says (a speed path only).

  Otherwise than the sheet: (1) `CompareOp` has no `IEEE_NE`; `VarkaSameAnswerContractSuite`'s
  finish uses `Not(IEEE_EQ(x, x))`, true for a NaN `x`. (2) The word-liveness walk in
  `Slots.WordWalk.visit` needs `case MathFinish x -> demand(wordOwner(x.vector()))`: the
  finish reads the vector's word to pick its calling lanes, and without the demand the
  lowering loads a word the pass killed. The sheet's table lists `Slots` only for the scratch
  and the empty arm. (3) The weight is 24, not 32: `VarkaEmitterBudgetSuite` counts 49 lane
  calls for the finish over a `MathBinary` and a compare, the sheet's own instruction to set
  the measured weight; the test of each lane's bit is a scalar `long` op that the weights do
  not count. (4) `VarkaMathExactSuite`'s `run` gained an overload taking the name and the
  literals, so the helper builds no `Fn`.
- **358f2** (30 November 2026, built on `varka-358f2-port`, merged as #1901 (`6848b67402c`)): `VarkaMathPort.pow`
  (12.3.1's expansion over `MathFinish`), `powFinishesEveryLane`, the two `Fault` values,
  `VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH` (128, read where a tree holds a `MathFinish`:
  `VarkaVectorIR.holdsFinish`), `VarkaPowPortSuite` (7 tests; the other four are 358f2b's), and
  the oracle moved from `vfdlibm` 0.2.0 to 0.3.1. B0 printed what the sheet says.

  Measured (prediction 6): height **109**; largest emitted method **4647 bytes**
  (`epilogueMasked0`), inside 3500 to 6000. The sampled differential ran 2^24 pairs against
  `StrictMath.pow` and `VFdlibm.pow`: 0 mismatches. The sheet's planted check, `ushr` for `sar`
  in `jz`, does not fail the differential: the guard then finishes more lanes, each still
  `StrictMath`'s (slower, same bits). The same slip in `late`'s `(jr>>20) <= 0` gives 93
  mismatches and fails the fixed vectors; that is the check recorded. Command 4 was read on the
  bytecode: no `fma`, the 32 `StrictMath.pow` calls all behind the finish's one `lcmp`/`ifeq`;
  C2's assembly needs `mathPortPow` (358f3).

  Otherwise than the sheet: (1) the suite is `@VarkaSuite(ownJvm = true)`: its tests run at 2, 4
  and 8 lanes (VARKA-246). (2) `LG2` is e_log.c's, so e_pow.c's ln2 terms are `POW_LG2`,
  `POW_LG2_H`, `POW_LG2_L`, and `L1` to `L6` are `POW_L1` to `POW_L6`. (3) `VarkaMathPortSuite`'s
  `plantedFaultsAreCaught` leaves the two guard faults out of its every-fault assertion; they
  are `pow`'s, listed by `VarkaPowPortSuite`. (4) The two `j` split words (`0x3988E`, `0xBB67A`)
  are taken from the C's text, which is all there is to check them against.

  The committed `VarkaMathPortBenchmark` results files still label their library arm
  `vfdlibm 0.2.0`; the next run's labels name 0.3.1 and are new cases to `varka_bench_diff`.

  Split: the part counted 1063 lines, over the cap of 1000, so its four cap and depth tests
  (`depthIsWithinThePowCap`, `powStopsAtItsCap`, `declinedWithoutAByteBudget`,
  `referenceEvaluatesThePort`) are part 358f2b, on `varka-358f2b-cap-tests` from this part's
  commit.
- **358f2b** (9 December 2026, built on `varka-358f2b-cap-tests` from master `8b323869c4c`, the
  two commits of 30 November 2026 replayed over it; merged as #2054 (`43d51638e07`)): the four
  tests split out of 358f2, and
  `VarkaPowPortSuite` now runs 11 tests green in 18.3 s (`Passed: Total 11, Failed 0, Errors
  0`). `depthIsWithinThePowCap` asserts the port's height is over `PORT_MAX_CHAIN_DEPTH` 64 and
  at most `POW_PORT_MAX_CHAIN_DEPTH` 128 (built: 109) and that its largest emitted method's
  code length is under `methodByteBudget` 8000 (built: 4647 bytes, `epilogueMasked0`); the
  cap's own values are 358f2's `powTakesItsOwnCap`. `powStopsAtItsCap` adds one
  `add(root, lit(1.0))` level at a time until `VarkaLoopEmitter.fitsBudgets` declines, asserts
  the stop at exactly `POW_PORT_MAX_CHAIN_DEPTH` 128 (the 109-level port plus 19 adds), emits
  that deepest admitted tree with its largest method under the byte budget, and reads one more
  level's emission as a failure naming `MAX_CHAIN_DEPTH=128`. `declinedWithoutAByteBudget`
  emits with `methodByteBudget` 0 and reads the op cap's name, `MAX_FUSED_NODES=64`.
  `referenceEvaluatesThePort` holds `VarkaReference.mixedValue` to `StrictMath.pow` on 4,096
  seeded draws plus every 17th fixed pair (about 2,490 more; 17 is coprime with the cross's
  32-value y block and the 33-value threshold runs, so every y value runs), and on nulls in
  either and both columns. The tests compile against today's `VarkaMathPort` and
  `VarkaEmitBudget` unchanged; the review fixes replayed with them (the cap loop bounded, the
  failure messages built from the constants, the reference reaching the rare lanes) stand.

  Review (`/code-review high`, 9 December 2026) found four, all fixed. The sampling stride of
  16 was not coprime with the 32-value y block, so only two y values ran: it is 17 now. The
  deepest tree the cap admits was emitted by no test: `powStopsAtItsCap` now emits the
  128-level tree and holds its largest method under the budget. A mismatch printed the
  reference's raw bits in decimal: it prints them in hex. And the replay date read 29 November
  for commits authored on the 30th.
- **358f3** (9 December 2026, built on `varka-358f3-flag`): `mathPortPow`, off by default, and
  the compiler's gate `portOrCall2` with 12.3.5's five cases: the flag; `VarkaMathPort`'s JDK-25
  gate, `case POW -> jdk == PORTS_EXACT_ON_JDK`; the two-lane box and `bakesLongLanes`, for the
  count `MathFinish` unrolls its calls over; the literal rule `powFinishesEveryLane` over each
  operand that is a `Literal` of a `Double`; and the budgets, `cse` among them. Its registries:
  `VarkaEmitOption.TABLE` (the `FlagTag("portPow", true)` tag, the `MathBinary` subject),
  `option-classes.tsv`, `C2_OPTIONS`, `COMPILED_NODE_KINDS`, `changesC2`, and
  `VarkaEmitOptionSuite`'s lists. The allocation commit of 29 November (`3d8c768e425`) came in by
  a clean cherry-pick: `VarkaMathExactSuite`'s window became a helper over a function's columns,
  `noAllocationPerBatchTwoOperands` came with it, and so did
  `m8/results/VARKA-358-pow-allocation.txt`, whose "before" is `StrictMath.pow` at 95.8125 bytes
  a row.

  Suites at 358f3's build: `VarkaMathCompilerSuite` 14 tests (B0's 13 plus
  `powLiteralTheGuardFinishesKeepsTheCall`), `VarkaMathExactSuite` 18 (B0's 16 plus the
  two-operand window and `powPortAllocatesNothing`), `VarkaPowPortSuite` 8 (B0's 7 plus
  `answersSparksCallForPow`), all `Failed 0, Errors 0`; and `VarkaEmitOptionSuite`,
  `VarkaShapeCacheSuite`, `VarkaMatrixSuite` and `VarkaEmitOptionClassSuite` 51, all passed. At
  the branch head after the merge and this part's matrix fix they hold 15, 19 and 12 `@Test`s
  (`powCallNeedsBakedLanes` added, and the merge's tests in the other two). B0 printed `1` for
  `VarkaMathPort.pow`, 8 sites of `mathPortSinh`, `0` for `mathPortPow` in the sources, and 13,
  16 and 7 `@Test`s on 358f3's base (the merged master's base holds 13, 17 and 11); the
  noAllocationPerBatchTwoOperands grep printed `0`, so the commit was picked.

  The three allocation windows at 2000 warmed batches of 1024 rows: the per-lane call and the
  two-operand call allocate nothing a batch, and pow's port allocates nothing a batch on its
  common path (column 0 at `1.5 + i * 0.001`, column 1 at `3.25 + i * 0.001`, every row of which
  L19 admits), all under the sampler's allowance; the "after" beside 95.8125 is in the results
  file. The planted checks, once and reverted: `portOrCall2` building the port through
  `Fault.DROP_CORRECTION` fails `portSampledDifferential` naming `pow(x, y)`; and the port's
  window with every lane finished through L19's overflow bound (`x` in `[2.05, 2.4592]`,
  `y = 1024`) fails at 96.0 bytes a row, so the finish's call is what allocates. The sheet's
  constant 2.0 does not fail on JDK 25: `StrictMath.pow`'s `y == 2` fast path allocates nothing,
  and `0.5`'s either; the results file records both windows.
  `dev/varka_regen_generated.sh --all` moved `coverage.json` and the docs' support
  table in the two `pow` rows only; `emitted_bytes.json`, `width_audit.json`, the census and the
  cast tables are unchanged, so prediction 5 holds: no shape's bytes moved, the option being off
  by default. The option matrix's defaults and `mathPortPow=true` runs over
  `VarkaMathCompilerSuite`, `VarkaMathExactSuite`, `VarkaCoverageHarnessSuite` and
  `VarkaCoverageDifferentialSuite` passed: 3306 and 3295 tests, 0 failed, the 11 cancels the
  `PinsDefaults` error tests under any configuration.

  Review (`/code-review high`, 9 December 2026) found six, all nits in the test and doc set, the
  production gate clean. Five are fixed: the one-operand `FLAGGED`/`PORTED` docs and a pow
  cross-check in `eachFlagBuildsOnlyItsOwnPort`; `assertCall`'s comment, which now says the pow
  port needs a baked count too; the pow cells' guard, which reads the lane count `compiledPort`
  compiles at (`withLanesOverride(0)`) rather than the arm's; `VarkaMathPortSuite`'s display
  name, which now says pow's gate is in `VarkaPowPortSuite`; and the window's precondition
  `z > 0.0`. The sixth, naming `mathPortPow` in the `IF` row's note, is declined: 12.5.4 step 8
  says the `IF` row's note stays.

  The pull request's first option matrix failed two units, both real and both fixed here.
  `b001`, `isa=w128` over `VarkaMathExactSuite`: `powPortAllocatesNothing` measured the port the
  compiler does not build there. At 128 bits the JVM's preferred long species has two lanes and
  C2 lowers no mask at two 64-bit lanes, so every blend the port makes boxes; the window
  allocated 3,792,896,000 bytes over 2,000 batches of 1,024 rows, 1852.0 a row (the failure
  report quotes 2032.0, the same shape under another sampler;
  `m8/results/VARKA-358-pow-allocation.txt` holds both). The compiler already declines the
  port there by `sink.twoLaneMasksFallBack` (`VarkaKernelPlan.twoLaneMasksFallBack`, VARKA-636) and
  keeps the per-lane call, so the window now assumes that host fact away, as it assumes
  `lanesOverride() == 0`, and runs only where the port is reachable; re-run under `isa=w128`, it
  cancels with that reason, 1 selected, exit 0. At 128 bits pow costs the call:
  `StrictMath.pow` at 95.8125 bytes a row (the results file's "before"), against the port's
  1,852, about nineteen times the call, so the port must decline there. `b036`,
  `validityByWidth=false` over `VarkaMathExactSuite`: `noAllocationPerBatchTwoOperands` emitted
  a `MathBinary` at a width that bakes no lane, and `VarkaLoopEmitter` raised
  `[INTERNAL_ERROR] a per-lane math call needs a baked lane count to be unrolled`. The gate was
  wrong: the call needs the count as the finish does, so `portOrCall2` now asks
  `VarkaMathPort.bakesCallLanes(options)` (the `DOUBLE` lane's `Lane.emitLanes`) first and
  declines the whole shape by `VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL`; the window asserts
  the count first, as the other windows assert the gate's, and cancels there (defaults 1 passed,
  the configuration 1 canceled, both exit 0). `powCallNeedsBakedLanes` pins the decline with the
  flag on and off. Re-run at the branch head over the two suites: the defaults and
  `mathPortPow=true` report 33 passed, 0 failed each, and `validityByWidth=false` 17 passed, 16
  canceled, 0 failed. The emitted bytes do not move: `dev/varka_bytes_moved.py origin/master
  --ignore option_arms` prints nothing.
- **358f4** (3 December 2026, built on `varka-358f4-probe`, merged as #1935 (`aed099ec921`)): `VarkaPowPortBenchmark`, the probe
  of 12.5.5, `sql/catalyst/src/test/java/org/apache/spark/sql/`: four arms over each of four
  input classes. The arms are `StrictMath.pow` per row (the base of `Relative`), `vfdlibm`
  0.3.1's `VFdlibm.pow` per vector, the per-lane call (`MathBinary`'s `POW`) and the port inline
  (`VarkaMathPort.pow`); the classes are the math baseline's `ordinary` pairs (`x` in
  `[1e-6, 1e6)`, `y` in `[-10, 10)`), one pair in 64 special, every pair special, and
  `negative x, y = 3`, whose half of negative lanes the guard finishes. Once both kernels are
  settled, all four arms are held bit for bit to `StrictMath.pow` per row, a lane of two NaNs
  with different bits by `VarkaSameAnswer`'s rule; after each table, notes read the bytes each
  arm allocated in a pass and both kernels' tiers. The dry run emits both kernels and prints the
  bit check passing for all four classes at the laptop's 8 lanes. B0 printed `0` for the new
  file's name and `1` for `VarkaMathPort.pow`'s signature.

  The dry run printed `2 cases, ids 0,1`, the four "16384 rows give the same bits by all four
  arms" lines, and the port kernel `settled after 8 drives`. No timing is quoted from the laptop:
  358f5's EPYC 7763 runs are this part's record.

  The planted check, once and reverted, fails the dry run at the bit check: with the port built
  through `Fault.DROP_CORRECTION` the port kernel's bits differ from `StrictMath.pow` on the
  ordinary class at row 0, and the run ends on the `requirement failed: pow, ordinary ...` line.

  Otherwise than the sheet: `VarkaMathPort.Fault` and `pow(x, y, Fault)` are package-private in
  `...codegen.varka`, so a benchmark in `org.apache.spark.sql` cannot build the faulted port;
  the plant made the public `pow(x, y)` pass `Fault.DROP_CORRECTION` and was reverted from a
  copy. Both kernels are timer cases and the tier notes name both, since the port's branch and
  the call are the two shapes the probe prices.

  Review (`/code-review high`, 3 December 2026) found five, all fixed. (1) The sheet's amendment
  names the inputs `PairInputs`, built by a package-visible `inputs()`, with `CHUNK` and
  `BUFFER_ROWS` package-visible, so that 715c can sweep them; the benchmark now matches, and
  715c's B0 grep prints `4`. (2) The port's bit check ran before the port settled, where the
  host row 716 names can answer wrong bits during OSR; the check now runs only on settled
  kernels, in the port's timer case and after the dry run's own settle. (3) The Javadoc's
  dispatch commands now carry `-R vecbricks/varka -f pr=<n>`, as 12.5.6's do. (4) No special
  pair had two NaN operands, so the two-NaN rule was never exercised; kind 3 now pairs a NaN
  `x` with a NaN `y` of the other sign sometimes. (5) `lanes`' messages now name the call or
  the port kernel.
- **358f5** (9 December 2026, built on `varka-358f5-default`): the probe's three
  `VarkaPowPortBenchmark` runs on AMD EPYC 7763s (Zulu25.38+201), committed under
  `sql/catalyst/benchmarks/`. The first 256-bit run is 48262418606 on master `226b3a14522`; the
  re-run is 48265578808's second attempt on master `a7d9025131c` (row 734's #2030, whose only
  Varka change is the chain-cap resolution and whose `pinnedLongBits` is unchanged at the
  defaults the probe emits under, so the kernel is the same); the 128-bit run is 48262444615's
  second attempt on `226b3a14522`. Every `cpu:` line reads `AMD EPYC 7763 64-Core Processor`,
  and the `inputs:` lines are the probe's own flags (the 128-bit one adds
  `-XX:MaxVectorSize=16`). The first attempts of two of these runs, and every ticket dispatched
  here that never drew a 7763, failed at "Probe the machine's CPU and vector datapath" and are
  not committed: 48266079304 (Xeon 6975P-C), 48266103634 (Xeon Platinum 8370C), 48266116558 and
  48262831930 (EPYC 9V74) and 48263595265 (EPYC 9V45). The fork tickets 48263496413, 48265122026,
  48265135417 and 48265594727 also reached 7763s on a later attempt or the first, and are left
  out because the master tickets' retries gave the files.

  The tables, by `Best Time(ms)` with `Per Row(ns)` beside: on `ordinary` the per-lane call
  reads 445 and 443 ms against the port's 84 and 84 (5.30x and 5.27x; 106.1 and 105.7 ns a row
  against 19.9 and 19.9); on `one pair in 64 special` 442 and 442 against 85 and 84 (5.20x and
  5.26x); on `every pair special` the port reads 288 and 287 against the call's 224 and 223, so
  1.29x in both (1.286 and 1.287), inside the 1.3x limit; on `negative x, y = 3` 462 and 461
  against 299 and 299 (1.54x), faster than the call by less than on `ordinary`. The allocation
  note on `ordinary` reads 1573824 bytes a pass, 96 bytes a row, for the call arm and 0 for the
  port (StrictMath 1572864, also 96 a row). At 128 bits the port boxes: 1566 ms against the
  call's 431 on `ordinary` and 1852 bytes a row, so that file decides nothing, as 12.6 says.

  **The default is not set and the amended rule cannot be applied.** 12.6's amendment (and
  `VARKA-715.md` 3.3) reads its three conditions from the medians of two 256-bit
  `VarkaStackSweepBenchmark` runs carrying 715c's `pow` arms; 715c is not on master, and neither
  is the flag those conditions would set, 358f3's `mathPortPow`. So production keeps #1833's
  per-lane `StrictMath.pow` call and no default exists to move. Read by 12.6's original
  best-time rule instead, the probe turns the flag on in both 256-bit runs (the call at least
  5.20x the port on `ordinary` and the sparse class, the port at most 1.29x the call on `every
  pair special`); that is the probe's verdict, recorded beside, not the rule's decision, since
  the amendment gives the sweeps the decision.

  12.6's predictions, scored from the probe: 1 holds (the port's best is below half the call's
  on `ordinary`: 84 against 445 and 84 against 443); 2 holds, narrowly (the port is 1.286x and
  1.287x the call on `every pair special`, inside 1.3x by 0.014 and 0.013); 3 holds (the call
  arm allocates about 96 bytes a row on `ordinary`, the port 0); 4 holds (on `negative x, y = 3`
  the port is 1.54x the call, against 5.30x and 5.27x on `ordinary`); 6 holds (height 109 and a
  largest emitted method of 4647 bytes, inside 3500 to 6000); 5 is owed in part, since it reads
  358f3's regeneration and 358f3 is not on master.

  **The host, and what it cannot support.** The readings are from an AMD EPYC 7763 at 256 bits:
  four 64-bit lanes on an AVX2-only host, one that row 716 never lists among the affected (its
  failures are the EPYC 9V74 and 9V45 at eight lanes). The tree measured is post-#1981, where
  `VarkaMathPort.reduce` emits `k` as one `D2L` at every width, so the pre-#1981 `D2I`-into-an-
  int-species shape is not emitted at all and this host never exercised it. The 9V74 eight-lane
  verification row 716 names as its next step is still owed, and the verdict must claim no more
  than this host: a default set from these runs would not rest on a host known to exercise the
  faulty shape.

  Otherwise than the sheet: 358f5 was dispatched with 358f3 and 715c missing, so 12.5.6's
  premise ("from master after 358f3, 358f4 and 715c") did not hold; the probe runs it could make
  were made, and the sweeps, the rule's verdict and the default are owed to the parts that bring
  the flag and the arms.
- **358f5, the sweeps** (10 December 2026, built on `varka-358f5`, from master `aa73c1fc9d4`
  after 358f3 and 715c): 12.6's predictions are registered here, quoted from 12.6. The two
  256-bit `VarkaStackSweepBenchmark` runs, dispatched on this branch's pull request for an AMD
  EPYC 7763, score the timing predictions, 1, 2 and 4: (1) "the port's best time is below half
  the call's" on `ordinary`; (2) "the port within 1.3x of the call" on `every pair special`;
  (4) "the port faster than the call, by less than on `ordinary`" on `negative x, y = 3`.
  Prediction 3's allocation is scored from the probe's allocation notes ("the call arm about 96
  bytes a row, the port 0"), prediction 5 by 358f3's regeneration ("no committed shape's bytes
  move in 358f1 to 358f4"), and prediction 6 by 358f2's emit ("its largest emitted method between
  3500 and 6000 bytes, and its height 109 within a few levels"); the first 358f5 entry above
  already scores 6 and 3, and 358f3's entry scores 5. The rule's second condition, the sparse
  class `one pair in 64 special`, is read by the sweeps but was registered by no prediction; the
  probe read 5.20x and 5.26x there, and the sweeps' ratio is recorded beside the others. The
  verdict, its three median ratios, the probe's verdict beside it and the default follow the
  runs. Otherwise than its sheet: the branch is `varka-358f5`, not the sheet's
  `varka-358f5-default`, which the earlier part of this entry used and which master took.
- **358f5, the verdict** (10 December 2026, built on `varka-358f5`): the two 256-bit
  `VarkaStackSweepBenchmark` runs on AMD EPYC 7763s (Zulu25.38+201), committed under
  `sql/catalyst/benchmarks/` as
  `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-358f5-results.txt` (run 48561108161) and
  `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-358f5-2-results.txt` (run 48561091553's fifth
  attempt; its first four drew two AMD EPYC 9V74s and two Intel Xeon 6975P-Cs and failed the
  CPU probe). Every `cpu:` line reads
  `AMD EPYC 7763 64-Core Processor`, and every `inputs:` line is 12.5.6's 256-bit command,
  without `MaxVectorSize`. By 12.6's amended rule, the per-lane call's median over the port's:
  run 48561108161 reads 5.20 on `ordinary` (103.046 against 19.825 ns a row), 5.19 on `one pair
  in 64 special` (103.967 against 20.043) and 0.75 on `every pair special` (51.467 against
  68.345, so the port 1.328 times the call); 48561091553's fifth attempt reads 5.17 (103.048
  against 19.916), 5.21 (104.531 against 20.050) and 0.75 (51.245 against 68.402, so the port
  1.335 times the call). The first two conditions hold in both runs; the third fails in both,
  over the rule's 1.3x limit, so the rule keeps the call.
  `mathPortPow` stays off and **no default moves**: this branch changes nothing but this record,
  and no pair run is needed. The probe's verdict beside it is the opposite, on by best times
  (the port 1.286 and 1.287 times the call on `every pair special`, in
  `VarkaPowPortBenchmark-jdk25-runner-epyc7763-results.txt` and
  `VarkaPowPortBenchmark-jdk25-runner-epyc7763-2-results.txt`); where the two disagree the sweep's
  medians decide (the owner's answer of 30 November 2026), and they decide against the port on
  the class where its finish runs every lane. The 128-bit probe run decides nothing (12.6); on
  `negative x, y = 3`, 48561108161 reads the port 72.982 against the call's 108.853, faster by
  1.49x, less than `ordinary`'s 5.20x.

  12.6's predictions: 1 holds in both runs (the port below half the call on `ordinary`); 2 fails
  in both (the port 1.328 and 1.335 times the call on `every pair special`, over the 1.3x limit);
  3 holds (the probe's committed allocation notes, 96 bytes a row for the call and 0 for the
  port); 4 holds (1.49x and 1.50x against `ordinary`'s 5.20x and 5.17x); 5 holds (this part changes no
  code, and 358f3's entry scores it); 6 holds (358f2's entry: height 109, largest method 4647
  bytes).

  The host: both runs are AVX2 EPYC 7763s at 256 bits; the build is post-#1981, whose `D2L` is
  the only shape the port's reduction emits, so these hosts never exercise the eight-lane `D2I`
  shape row 716 names. The 9V74 verification is still owed, and the verdict claims no more than
  these hosts.

  These files also change what the sweep reads of the other ports: the `exp` port's `ordinary`
  median is 14.075 and 13.927 ns a row in
  `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-358f5-results.txt` and
  `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-358f5-2-results.txt`, against 4.822 and 4.824
  in the pre-#1981 `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-results.txt` and
  `VarkaStackSweepBenchmark-jdk25-runner-epyc7763-2-results.txt`, and it is exposed at 27 slow
  depths in the first file and 31 in the second, 24 of them in both, where those files read
  none. `VARKA-715.md` 9's verdict and `the-jit.md`'s "no port shows a window" were read from
  the pre-#1981 files, whose citation glob `VarkaStackSweepBenchmark-jdk25-runner-epyc7763*`
  also matches these; each needs a follow-up that scopes its claim to the files it read or reads
  the post-#1981 ones. This part records the readings, not their cause.

- **358g** (17 December 2026, built on `varka-358g` from `origin/master` `8c6d129807b`; PR number
  in the pull request): a finish arm for `exp`, as vfdlibm's `Exp` has one (the comparison of
  16 December 2026, section 2.1 and fix 4). `VarkaMathPort.expDispatched` builds e_exp.c's
  common path in every lane (the far reduction, the polynomial, the tail, the exponent add and
  the `|x| < 2^-28` blend) and finishes the lanes the common path does not answer, those with
  `|x| >= 709.78...` (line 117's filter: overflow, underflow, the infinities, NaN) or
  `k < -1021` (the subnormal scale-back), per lane with `StrictMath.exp` through the
  `MathFinish` of 358f1, one `toLong` test a vector. The blended `exp` is unchanged (its tree and
  literal order are the same: both share `expBody`). It rides the existing emit option
  `mathPortDispatch` (`VarkaMathCompiler.dispatches`), which now builds `sinh` and `exp`, each
  whether or not its own port flag is on, behind the same gate: JDK 25, a baked double lane
  count, no 64-bit mask fallback, `cse` and the budgets, at level 2 as at 3 (master's VARKA-761c
  forms the reduction's k as `D2I` then `I2L` there, so the `D2L` that boxed is gone). No new
  option, so `option-classes.tsv` gains the selector `!MathFn.EXP` on the existing row.
  `exp` of a literal is folded by Catalyst before Varka sees it, so no literal guard of
  `pow`'s kind exists; a vector with every lane rare pays the common path and the calls, as
  `sinh`'s dispatch does (`VARKA-760.md` 3.2), and the benchmark's every-row-special class
  measures it. `VarkaHyperbolicPortBenchmark`'s arm 6 now covers `exp`, emitted at the level a
  session on the host resolves.

  What this part did not do: it built, ran and measured nothing locally (the owner moved
  verification to CI on 17 December 2026); the Build and the option matrix are its verification,
  and the EPYC 7763 and 9V45 benchmark runs are dispatched after merge. The compiler builds the
  finish at level 2 as at 3, and the 0 B check at level 2 is `expAllocatesNothing`'s;
  `reduce` is not touched.
