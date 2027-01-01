# VARKA-95: The checked int multiply over a column, and `i % k`

*Moved to milestone 9 on 25 November 2026 with row 95 (`m9/PLAN.md` 3). A bare `PLAN.md`,
`results/` path or other `VARKA-<n>.md` below names milestone 8's, in `m8/`, unless that plan
moved too.*

## 0. What exists now (admission check)

From master at `fa698652fd2` (30 October 2026; Varka paths under `sql/catalyst/src/main/java/org/
apache/spark/sql/catalyst/expressions/codegen/` unless named, Spark's under `sql/catalyst/src/main/
scala/org/apache/spark/sql/catalyst/` unless named, `arithmetic.scala` being `expressions/
arithmetic.scala`). The row's text is the milestone plan's row 95, from the catalogue's item 39
table (`m10/SCOPE.md`) and `m5/PLAN.md` 2.30. The JDK was read in
`/home/max/proj/openjdk-build/jdk25`. The scalar, vector and solver checks below are in
`results/VARKA-95-admission.txt`, with the program, its commands and its output.

**Spark's answers.** Each is what the kernel reproduces.

1. **`int * int` is an `INT`, wrapping under LEGACY.** `Multiply` (`arithmetic.scala:608-658`) keeps
   the left operand's type (`BinaryArithmetic.internalDataType`, `:218-222`); its integral arm is
   `numeric.times` when `failOnError` is off (`:655`), and its codegen `a * b` (`:345-351`), Java's
   wrapping multiply.
2. **ANSI raises `ARITHMETIC_OVERFLOW`.** `failOnError` is `ANSI | TRY` (`:224-228`); under it the
   `IntegerType` arm calls `MathUtils.multiplyExact(a, b, context)` (`:645-649`, codegen
   `:336-343`), which is `withOverflow(Math.multiplyExact(a, b), hint = "try_multiply", context)`
   (`sql/api/src/main/scala/org/apache/spark/sql/catalyst/util/MathUtils.scala:54-56`, the catch at
   `:141-147`). The error is `ExecutionErrors.arithmeticOverflowError`
   (`sql/api/src/main/scala/org/apache/spark/sql/errors/ExecutionErrors.scala:124-151`): class
   `ARITHMETIC_OVERFLOW`, template "<message>.<alternative> If necessary set <config> to \"false\"
   to bypass this error.", SQLSTATE `22003` (`common/utils/src/main/resources/error/
   error-conditions.json:129-134`), with `message` the JDK's "integer overflow" canonicalised to
   `overflow` (`:128-139`), `alternative` " Use 'try_multiply' to tolerate overflow and return NULL
   instead." (`:140-142`) and `config` the ANSI key. Varka never builds this text: the batch
   declines and the row engine raises it.
3. **TRY nulls the row.** `try_multiply` over numerics is `Multiply(l, r, EvalMode.TRY)`
   (`expressions/TryEval.scala:268-274`); `eval` catches to null (`arithmetic.scala:376-397`) and
   codegen wraps the exact call in a `try` that sets the result null (`:356-374`). A null operand
   is a null result in every mode (`:377-383`).
4. **`int % int` is Java's truncated remainder, typed by the dividend.** `Remainder`
   (`arithmetic.scala:1045-1110`) is a `DivModLike`; its integral arm is `integral.rem`
   (`:1101-1103`): `-7 % 2 = -1`, `7 % -2 = 1`, `Int.MinValue % -1 = 0`. `failOnError` is ANSI only
   (`:1058`), and `try_mod` is `Remainder(_, _, TRY)` (`TryEval.scala:179-191`).
5. **A zero divisor is null under LEGACY and TRY and raises `REMAINDER_BY_ZERO` under ANSI**,
   after the dividend's null (`DivModLike.eval`, `arithmetic.scala:701-727`): "Remainder by zero.
   Use `try_mod` to tolerate divisor being 0 and return NULL instead. If necessary set <config> to
   \"false\" to bypass this error.", SQLSTATE `22012` (`error-conditions.json:7054-7059`).
6. **A non-zero literal divisor makes the three modes one.** `divisorIsNonZero` (`:696-699`) drops
   the zero test from the generated code when the divisor is a non-null non-zero literal, and
   `Int.MinValue % -1` is 0 in Java with no exception, so for a literal `k != 0`, `i % k` is null
   exactly where `i` is, and never raises, in LEGACY, ANSI and TRY alike.

**Varka today.**

7. **A checked int multiply declines unless its operands' bounds rule overflow out, a literal
   factor included.** `case Multiply a when isInt(a)` (`VarkaNodeCompiler.java:496-497`) goes
   through `arithOver`, which declines a non-`WRAP` int `MUL` that `cannotOverflow` does not
   clear (`:1101-1129`, the decline at `:1121`). The coverage table states it: "`i * 2` over a
   bare int column declines" (`sql/varka/coverage.json:592`). So `m5/PLAN.md` 2.30's "multiplying
   by a *literal* is fine" holds only for a bounded operand; `i * 3` under ANSI, Spark's default,
   declines as `i * j` does. LEGACY `i * j` fuses today as a `WRAP` `IntArith`.
8. **The emitter refuses a checked int multiply too.** `emitIntArith` throws "a checked multiply
   has no int-lane overflow test" (`varka/VarkaVectorWalk.java:661-662`), `Analysis` gives a
   checked `MUL` no `INT_OVERFLOW` refusal unless it is narrow (`varka/Analysis.java:670-684`), and
   the IR fuzz grammar draws a `MUL` only as `WRAP` (`VarkaIrGrammar.java:701-704`, test tree).
   The reference evaluator already answers a checked `MUL` at the int lane, empty where the exact
   product leaves the range (`VarkaReference.java:276-298`, test tree).
9. **The pieces of both forms exist.** `WidenLane` and `NarrowLane` (`varka/VarkaVectorIR.java:563`,
   `:605`, row 28), a `GuardedRange` at the long lane (`:536`), a long `WRAP` multiply (row 39), a
   `NULL`-mode `IntArith` that narrows its own word (`Analysis.java:324-331`), and the int lane's
   `ConstDivide` (`VarkaVectorIR.java:764`) with its multiply-high lowering
   (`varka/VarkaDivisionLowering.java:309-342`), which converts each int half with `I2L`
   (`convertShape`, part 0 and 1), multiplies in long lanes, and narrows back with `L2I`.
10. **`ConstDivide` at the int lane is exact for every int divisor but 0 and -1.** Its pair comes
    from `signedMagic`, which every magnitude from 2 to `2^31` has (`VarkaDivisionLowering.java:
    230-275`), and `MulHiMagic` refuses a pair that misses Granlund and Montgomery's Theorem 5.1
    (`:185-194`), so a pair that reaches the emitter is exact by the theorem;
    `int_mulhi_divide.smt2` re-proves the lanes' arithmetic for the divisors in use. -1 is refused
    by `Analysis` (`:1363`) and 0 by the record. `Integer.MIN_VALUE` divides by the magnitude
    `2^31`.
11. **A tree holding a long node drives at the long lane.** `emissionLane`
    (`varka/VarkaKernelPlan.java:166-195`) returns `LONG` for any tree with a long node; its int
    values then sit in the low half of the int species, one row a long lane per iteration (row 28,
    `VARKA-28.md` 9), and an int root beside a long one takes a kernel of its own (`kernelLane`,
    `:203-210`). At 128 bits on x86 a long lane's mask is the Vector API's Java fallback
    (`VARKA-376.md` 9).
12. **The record already gives both halves of this row to other rows.** `VARKA-104.md` 3.3 and its
    sequencing step 5 plan "the int32 checked multiply through VARKA-28's widening, once 28 has
    landed", and `VARKA-481.md` 3.3 repeats it ("that row builds it, this one does not"), as
    `NarrowLane(GuardedRange(IntArith(MUL, WRAP, WidenLane(x, LONG), WidenLane(y, LONG)), INT_MIN,
    INT_MAX, mode))`. `VARKA-30.md` 2.4 builds `%` by a literal at the int lane as `a - q * c`
    over `ConstDivide`, and its section 7 calls row 95's `i % k` "the constant-divisor
    specialisation that this row's kernel takes for a literal". Row 104 is in wave 0 and row 30
    and row 95 in G1 (`PLAN.md` 4.1's wave table, "104 under 30, 95 and 361"). The lead settled
    both owners as the record has them (section 8), and 2.1 says what row 95 builds if it lands
    first.

**The JDK.**

13. **No multiply-high on any lane type.** `VectorOperators` has no `MULHI` or `UMULH` (grep of
    `jdk.incubator.vector/VectorOperators.java`), so an int product's high word comes from long
    lanes.
14. **A long multiply of two sign-extended ints is one `vpmuldq`.** `MulVLNode::has_int_inputs`
    holds when both inputs are `VectorCastI2X` to long or an arithmetic right shift by 32 or more
    (`src/hotspot/share/opto/vectornode.cpp:2213-2232`), and `vmuldq_reg` matches it at
    `UseAVX > 0` with cost 100 (`src/hotspot/cpu/x86/x86.ad:6108-6118`), against 500 for
    `evpmullq` (`:6017-6031`) and for the three-multiply `vmulL_reg` sequence AVX2 otherwise takes
    (`:6076-6094`). The admission's probe (check 6) compiled the halves form of 2.2 and found,
    in the steady C2 method at 256 bits, `vpmuldq` and neither `vpmullq` nor `vpmuludq`, under the
    laptop's default level and under `-XX:UseAVX=2`; only the on-stack-replacement compile, which
    a kernel's loop method does not use once warm, took the general multiply.
15. **The int conversions are intrinsic everywhere the census reads.** `I2L` and `L2I` read `I` at
    every width on the three hosts (`results/VARKA-376-census-epyc-7763.json`, `-neoverse-n2.json`),
    which is what `emitMulHiDivide` already relies on.

### What differs from the row text and the milestone plan

- **The gap is not "a right operand that is a column".** A checked multiply of a bare int column
  declines with a literal factor too (item 7); the row's multiply half is every ANSI and TRY int
  `*` whose bounds do not clear it. `m5/PLAN.md` 2.30's "multiplying by a literal is fine" is
  wrong for an unbounded operand; the correction is dated in row 95's line of `m8/PLAN.md`, and
  `m5/PLAN.md`, being history, is not edited.
- **`i % k` has no modes and no zero test** (item 6); the row's "checked-multiply rule" does not
  apply to it, and what it needs is the exactness of `ConstDivide` (item 10) and one identity.
- **Both halves are owned elsewhere** (item 12), and stay there: the int32 checked multiply is
  row 104's and `%` by a literal row 30's (section 8). Row 95 builds them under those rows' names
  when it lands first, and the owner row extends or takes over what it built (2.1).

## 1. Goal and non-goal

Under the settled split of 2.1: an `INT` multiply in ANSI and TRY fuses whatever its operands, a
column or a literal, raising nothing in a kernel (an overflowing lane declines its batch under ANSI,
and is null under TRY, as Spark's row is); LEGACY keeps today's wrapping multiply. And `i % k`,
`mod(i, k)` and `try_mod(i, k)` for an `INT` dividend and a non-zero `INT` literal `k` fuse in every
mode. Not this row: a column divisor and every other type's `%` (30), `pmod` (30), `BIGINT` multiply
(104), the narrow multiply (481, 330), decimals (349), floating `%` (346).

## 2. Design

### 2.1 Ownership, as settled

- **The int32 checked multiply is row 104's.** `VARKA-104.md` 3.3 and its step 5 plan it, and
  `VARKA-481.md` 3.3 says "that row builds it". If row 95 lands first, row 95 builds `HALVES`
  (2.2) and row 104 extends it later: one owner and nothing blocked, the settlement row 103 has
  with row 332 over the truncation helper (`VARKA-103.md` 8 item 1). 104's plan names no option
  and no API for the int32 form: its 3.3 names the mechanism, the widened product range-checked,
  which is `LONG_TREE` here, and its options A to C are the `BIGINT` multiply's. So this plan
  proposes the option `checkedIntMultiply`, a record component of `VarkaEmitOptions` with the
  enum `CheckedIntMultiply { HALVES, LONG_TREE }` in the shape of `Division` and `FloorMod7`, as
  the name row 104 adopts; the emitter arm is the existing `IntArith(MUL, FAIL | NULL)` node, so
  there is no new IR API to agree. `LONG_TREE` stays the measured arm it is in 2.2.
- **`i % k` is row 30's.** `VARKA-30.md` 7 says row 30 owns `%` as an operator, over a column
  divisor and a literal one alike, and that row 95's `i % k` is the constant-divisor
  specialisation 30's kernel takes for a literal (its 2.4). If row 95 lands first, row 95 builds
  the `INT` literal form under 30's naming and row 30 takes it over: the quotient is `ConstDivide`
  and `%` is `a - q * c` wrapping (30's 2.4 first bullet), `% 1` and `% -1` are 0 (30's 2.4
  edges), and a literal zero declines at compile time with 30's reason, "all null or all raising,
  a shape not worth a kernel" (30's 2.4 and 2.5). A non-zero literal never raises and never nulls
  past its dividend (item 6), so the literal form needs none of 30's run-time refusal
  `Refusal.DIVIDE` (`Family.SELF`, 30's 2.5) and does not create it; that refusal is 30a's, for a
  column divisor. The power-of-two shift form (2.4) is a form 30's 2.4 does not list for `%`;
  row 95 builds it as one more constant form of 30's family, and 30 keeps or drops it on the
  measurement.

### 2.2 The checked multiply: two forms, both built

The overflow test needs the 64-bit product (item 13). Two lowerings, built and measured against
each other, under the option `checkedIntMultiply` (`HALVES`, `LONG_TREE`, 2.1), the losing arm
kept. Which is the default is not an owner's decision: both arms are built and the default is
picked by measurement on the EPYC 7763 runners, under the repository's rule that option winners
are measured (section 4, section 8 item 3).

**`HALVES`: an int-lane lowering of `IntArith(MUL, FAIL | NULL)`.** No new IR node. The emitter
gains the arm `emitIntArith` refuses today (item 8), in the shape of `emitMulHiDivide`:

    for part in 0, 1:
      p   = I2L(a, part) * I2L(b, part)          // one vpmuldq a part (item 14), exact: |p| <= 2^62
      hi |= L2I(p >>> 32, -part)                 // the product's high word, in this part's lanes
    lo  = a * b                                   // the wrapped product, the node's value
    ovf = hi != (lo >> 31)                        // set exactly where the product leaves the int

`ovf` is an int-lane mask, so it goes to the existing `emitOverflowMask`: `FAIL` ORs it into the
`INT_OVERFLOW` accumulator, `NULL` clears the node's own word (item 9). The shift before `L2I`
is logical, which AVX2 has for longs (`vpsrlq`), since only the low 32 bits of it are kept. About
fourteen lane operations against the wrapping multiply's one: four `I2L`, two long multiplies, two
shifts, two `L2I`, an `or`, the int multiply, a shift and a compare. The kernel stays int-driven,
so nothing else in it changes width. In a long-driven kernel only part 0 holds live lanes, and
part 1 is skipped. At a width with no long species to convert into (`divider.canConvert()`,
`VarkaDivisionLowering.java:89-91`) the shape declines as today.

**`LONG_TREE`: the composed tree** of item 12, `NarrowLane(GuardedRange(IntArith(MUL, WRAP,
WidenLane(x, LONG), WidenLane(y, LONG)), INT_MIN, INT_MAX, mode), INT)`, which needs no emitter
change but 481's `NULL` mode for TRY and its marked guard (`VARKA-481.md` 3.2) for the
`checkIntOverflow` rule. Its cost is item 11: the whole kernel drives at the long lane, half the
rows an iteration for every node in it, an int root beside it splits into its own kernel, and at
128 bits on x86 the guard's mask is the Java fallback.

**Not built now: the double-lane test**, `(double) a * (double) b` against
`[-2^31, 2^31 - 1]`. It is exact as a test (admission check 3: rounding is monotonic and both ends
are representable, so a product inside is exact and one outside rounds to outside), but its mask
is formed in double lanes of half the int count and would have to cross from double lanes to int
lanes, which is not built: `VARKA-341.md` 2.4 gives a root of the other width a kernel of its own
and declines it in a filter, and the crossing is row 343a's (`VARKA-343.md` 2.2). It would also
convert with `I2D` where `HALVES` converts with `I2L`, for no fewer operations. It is a possible
third arm of `checkedIntMultiply` after row 343a's mixed-lane rule lands, recorded in section 7.

The compiler builds the form the option names: `arithOver` (`VarkaNodeCompiler.java:1101-1129`)
keeps its bound rule, so a multiply the bounds clear still emits `WRAP` with no check, and the
decline at `:1121` becomes the option's form. The compiler already takes the options
(`VarkaExpressionCompiler.java:121`).

### 2.3 The modes

| mode | today | `HALVES` | `LONG_TREE` |
|---|---|---|---|
| LEGACY | `IntArith(MUL, WRAP)` | unchanged | unchanged |
| ANSI | declined if unbounded | `IntArith(MUL, FAIL)`, `INT_OVERFLOW` | marked `FAIL` guard |
| TRY | declined if unbounded | `IntArith(MUL, NULL)`, own word | 481's `NULL` guard |

Under `checkIntOverflow=false` an ANSI multiply wraps under both forms, as every other int check
does and as the owner's choice B on row 481 keeps for the narrow multiply (`VARKA-481.md` 3.2):
for `HALVES` through the existing `INT_OVERFLOW` gate (`Analysis.java:676-680`, the `MUL`
exclusion lifted), for `LONG_TREE` through 481's marked guard. A TRY multiply does under the
option what `try_add` does today, under both forms; the gate reads `FAIL` only, so the build
reads the `NULL` path's handling of the option and states it in the outcome.

### 2.4 `i % k`

`Remainder` over an `INT` dividend and an `INT` literal `k` (folded by the optimizer from any
constant expression), in any mode, compiles to existing nodes:

- **`k = 0`** declines at compile time naming row 30: every row is null or raises.
- **`k = 1` or `-1`** is `IntArith(MUL, WRAP, x, 0)`: zero with the dividend's validity.
- **`|k| = 2^j`, `1 <= j <= 31`** (`Integer.MIN_VALUE` is `j = 31`), the shift form:
  `x - ((x + ((x >> 31) >>> (32 - j))) & -2^j)`, as `IntArith` and `BitOp` nodes. The bias makes
  the mask round toward zero, so the result has the dividend's sign, and `% -2^j` is `% 2^j`.
  Five lane operations. Exhaustively equal to Java's `%` for every int, every `j` and both signs
  (admission check 5b).
- **Any other `k`**: `IntArith(SUB, WRAP, x, IntArith(MUL, WRAP, ConstDivide(x, k), k))`. Java
  defines `a % k` as `a - (a / k) * k` (JLS 15.17.3), `ConstDivide` is `a / k` exactly (item 10),
  and with `|k| >= 2` the product `q * k` is at most `|a|` in magnitude, so neither wrapping
  operation wraps. Sampled against Java's `%` over 587 divisors (admission check 5a).

The magic-number remainder of Lemire, Kaser and Kurz ("Faster Remainder by Direct Computation",
2019), which skips the quotient, is not used: for a 32-bit dividend it needs a 64-bit multiplier
and the high half of a 64 by 32-bit product, two general long multiplies a part where the quotient
form has one `MulVL` by a 32-bit constant, a `vpmulld` and a subtraction. Recorded in section 7.

The shift form against the multiply-high form for a power of two is a performance fork, so both
trees are timed (section 4) and the measurement on the EPYC 7763 runners picks the default; if
the winner differs by host, the choice becomes an option arm, otherwise the losing tree stays as
the benchmark's and the differential's reference.

The range analysis sees the composed tree, not a remainder, so `(i % 7) * 1000` under ANSI keeps
its multiply's check: correct, and a bound a remainder node of row 30's would give.

### 2.5 What declines and what raises

Nothing raises in a kernel. Per batch under ANSI: a valid lane whose product leaves the int range
(`INT_OVERFLOW`, or `VALUE_RANGE` under `LONG_TREE` before 481's marked guard). Never a decline:
LEGACY; TRY, which nulls; `i % k` for `k != 0`. At compile time: `% 0`, a non-literal divisor
(row 30), a non-`INT` operand (the rows of section 1), `HALVES` at a width with no long species.

### 2.6 Compiler, reference, cost, warm-up, census

`VarkaNodeCompiler` gets the `Remainder` arm beside the arithmetic ones and the option's form in
`arithOver`; the reference evaluator needs nothing new (item 8). `VarkaEmitBudget` gets a weight
for a checked int `MUL` under `HALVES`; the cost model's features `IntArith/MUL/FAIL/INT` and
`/NULL/INT` join row 352's awaiting-refit list. The warm-up's blocks reach the halves form
(`VarkaWarmupReachSuite`). The census's `*`, `try_multiply`, `%`, `mod` and `try_mod` rows gain
`int` (section 6).

## 3. Tests and proofs

1. **The differential at the edges.** Coverage rows for `i * j`, `i * 3`, `try_multiply(i, j)`,
   `datediff(d2, d) * i` (the shape 2.30 opened on), `i * j > 0` as a filter, `i % 7`, `i % -7`,
   `i % 16`, `i % Int.MinValue`, `i % 1`, `mod(i, 7)` and `try_mod(i, 7)`, each in the three
   modes, through `VarkaCoverageDifferentialSuite` and `VarkaMaybeThrows` for the raising rows
   (the error with its `== SQL ==` context, row 414's symptom), over fixture columns holding
   `Int.MinValue`, `Int.MaxValue`, `-1`, `0`, `1`, `46340`, `46341`, `65536` and nulls; each row
   names its verification for row 490's check.
2. **The edge pairs in the emitter suite** (`VarkaEmitterArithmeticSuite`, Scala, as the file is):
   the 187 edge values of the admission program, every one of the 34969 pairs in one batch, at
   512, 256 and 128 bits, each mode, both arms, against `Math.multiplyExact` and a mixed-null
   pattern; the same for `i % k` over the 187 dividends and the divisor list of check 5a. Then a
   long-driven kernel holding a checked multiply, `CAST(i * j AS BIGINT) + l`, where `HALVES`
   skips part 1.
3. **The power-of-two form over every int**, an opt-in 2^32 sweep a `j` as the existing
   `ConstDivide` sweeps are, run by hand in the gate's sweep step (no workflow sets `varka.sweep`,
   `VARKA-30.md` 3.2), the scalar form of it already in the admission (check 5b).
4. **SMT, in two files, by what the gate's time allows.** The gate's file,
   `sql/varka/proofs/int_checked_multiply.smt2`, over bit-vectors (`QF_BV`, as `leap_hash.smt2`
   is), run per pull request by the linters' `dev/varka_prove.sh --lint`: the low word is the int
   `bvmul`; `hi != lo >>a 31` holds exactly where the 64-bit product leaves the int range; that
   last over any 64-bit value with no multiply at all; the 64-bit product of two sign-extended ints
   never overflows, if its time allows (below); the planted `>>>` refuted by a sampled witness, a
   fixed pair whose product fits with a negative low word, decided on constants; and the
   power-of-two form per `j`. The spike decided the symbolic checks under Z3 5.1.0 in 0 to 17 s
   on the laptop (admission check 7, `results/VARKA-95-admission.txt`): the low word, the range
   test and the lemma in at most 0.03 s each, the product's exactness in 9.29 s, and the planted
   fault, symbolic, in 16.95 s. The gate's limits are tighter than those times:
   `dev/varka_prove.sh` gives each check `VARKA_PROVE_LIMIT_MS`, 10000 ms by default, and a check
   past it answers `unknown`, a failure; the linters' job allows a minute for every proof file
   together, `long_divide.smt2` among them; and the runner takes about twice the laptop's time
   (the proofs README, "Adding a proof" 3). So the symbolic planted fault leaves the gate for its
   sampled witness, and the exactness check stays only if its runner time under one solver is
   inside the per-check limit, read under both solvers before the file lands (cvc5 through
   `CVC5_IN_LINT` if it is the faster); otherwise it moves to the second file. The file's lint
   time is read against the job's minute before the pull request says so.

   The second file, `sql/varka/proofs/slow/int_checked_multiply_exact.smt2`, is run by hand. It
   holds the `multiplyExact` equivalence, that the range test is the negation of `bvsmulo` at 32
   bits, which is where `Math.multiplyExact` throws (about 488 s under Z3 on the laptop,
   admission check 7), the symbolic planted fault, and the exactness check if it left the gate.
   The nightly cannot take it: it calls `dev/varka_prove.sh --solver both` with the same defaults,
   10 s a check and 300 s a file, over the folder's own `.smt2` files, a glob that does not reach
   `slow/`. The by-hand run raises both limits, `VARKA_PROVE_LIMIT_MS=900000
   VARKA_PROVE_RUN_LIMIT=1200 dev/varka_prove.sh --solver both
   sql/varka/proofs/slow/int_checked_multiply_exact.smt2`, its output and times committed in row
   95's results file; the proofs README gains both files' rows and that command. The gate does not
   rest on the slow statement: `Math.multiplyExact` throws exactly when the exact product leaves
   the int range, by its specification, which the gate's range test states over the 64-bit
   product. The quotient form's exactness is `int_mulhi_divide.smt2` and Theorem 5.1 (item 10);
   nothing new is proved there.
5. **Planted faults** (row 504), each planted on the branch, seen failing, reverted, and listed
   in the pull request with the test that caught it: the halves compare with `>>>` for `>>` (the
   admission's check 4 finds 8382 of the 34969 edge pairs wrong, so test 2 must fail); part 1
   skipped in an int-driven kernel (the upper lanes unchecked, test 2's pairs past the first half
   of a vector); the `NULL` arm disposing nothing (test 1's `try_multiply` rows); the sign tail of
   `emitMulHiDivide` dropped (`VarkaDivisionLowering.java:336-337`, test 1's `i % 7` on negative
   dividends); the bias's `>>>` as `>>` in the shift form (test 3); and the proof file's check
   changed to the logical shift, which must come back `sat`, or `unknown` past the gate's
   per-check limit; either fails the run, so the fault is caught.
6. **The fuzzers.** No new node, so no new production: the IR grammar's `MUL` draws `FAIL` and
   `NULL` beside `WRAP` (`VarkaIrGrammar.java:701-704`), its comment going, in a sequence of its
   own seed as 481's nulling draw does (`VARKA-352.md`), with operand bounds that overflow on some
   draws; the Spark-level fuzzer's int columns draw `*` under ANSI and TRY and `%` by a literal;
   352's cross-mode property "TRY is null exactly where ANSI raises" for `try_multiply`.
7. **The matrix and the bytes.** The option matrix dispatched on the branch, `checkedIntMultiply`
   in its table and both arms fuzzed; `emitted_bytes.json` adds rows and moves no existing shape.

**Test time**, at the calibration table's ratios: the twelve coverage rows in three modes about
20 s in the differential (VARKA-336's 0.75 to 1.25 over the same kind of rows); the edge-pair
tests a few seconds (VARKA-460's 0.07 for short emitter tests); the gate's proof file seconds
without the exactness check and about twice its laptop time more with it (3.4); the by-hand proof
and the opt-in sweeps outside the build. The step budget
(`sql/varka/ci/step-budget.tsv`) is read before the pull request says so.

## 4. The baseline, and predictions

**The baseline first, its own pull request on the unchanged code:** a sql/core class on the row
path, as 377's are, `VarkaIntArithmeticBaselineBenchmark`, over `i * j` and `i * 3` under ANSI,
`try_multiply(i, j)`, `datediff(d2, d) * i` under ANSI, `i * j` under LEGACY (fused today, the
control), `i % 7` and `i % 16`, as projections and as filters (`i * j > 0`, `i % 7 = 0`), over
data where no product overflows; run on the EPYC 7763 through `benchmark.yml` at 256 and 128 bits
and committed beside the class. The `%` shapes, `i % 7` and `i % 16` as a projection and as a
filter, go to row 30's baseline class, `VarkaIntegralDivisionBaselineBenchmark`, which already
lists `a % 7` (`VARKA-30.md` 4): row 30 owns `%` (2.1). If row 95's baseline lands first, it
creates that class under 30's name with the `%` shapes only, and 30's baseline adds its own.

**The kernel benchmark:** `VarkaArithmeticBenchmark` (catalyst) gains a section "the checked
multiply": LEGACY `WRAP`, ANSI `HALVES`, ANSI `LONG_TREE`, ANSI with `checkIntOverflow` off, TRY
under each arm, and a mixed-null case. The remainder by a literal goes to row 30's kernel class,
`VarkaIntegralDivisionBenchmark` (catalyst, Java on `VarkaBenchmarkBase`, `VARKA-30.md` 4), as its
constant-divisor arms: `i % 7`, `i % 16` by the shift tree and by the multiply-high tree,
`i % -16`, created under that name by 95a if it lands first. Its javadoc's "there is no third arm
with the multiply checked, because there is no such kernel" is rewritten. Laptop runs label
themselves as such; the numbers the default rests on come from the EPYC 7763 at 256 and 128 bits.

Predictions, registered before the build:

1. `HALVES` under ANSI runs at 0.3 to 0.6 of the LEGACY wrapping rate at 256 bits in L1 and L2.
2. `LONG_TREE` runs at 0.5 to 0.9 of `HALVES` at 256 bits, and under 0.2 of it at 128 bits on
   x86, where its guard's long mask falls back to Java.
3. TRY costs within 10% of ANSI under each arm, the disposal being one AND against one OR.
4. Every fused multiply form beats the row path at 256 bits by at least 2 times.
5. `i % 7` beats the row path at 256 bits by at least 4 times; the shift tree beats the
   multiply-high tree for `i % 16` by 1.5 to 3 times.
6. No existing shape's bytes move: every checked int multiply declined before.

## 5. Order, files and size

1. **The baseline** (4), its own pull request.
2. **95a, `i % k`** (2.4): the `Remainder` arm, the coverage rows, the census lines, tests 1 to 3
   and 5 for it, the remainder arms of 30's kernel benchmark class. Built under row 30's names
   (2.1), and row 30 takes it over. Needs nothing unmerged.
3. **95b, `HALVES`** (2.2, 2.3): the emitter arm, the `Analysis` exclusion lifted, the compiler's
   form, the option `checkedIntMultiply` with its `HALVES` arm (2.1), the budget weight, the two
   proof files, the grammar, the remaining tests, the multiply section of the kernel benchmark.
   Built under the name row 104 adopts, and row 104 extends it. Needs nothing unmerged.
4. **95c, `LONG_TREE` and the verdict**: the option's `LONG_TREE` arm, the tree, the pair on
   the runners, the default picked by the measurement. After row 481's `NULL` mode and marked
   guard merge. *Settled, the lead, 30 October 2026:* 95c is row 104's extension, since the tree
   is 104's own 3.3 mechanism; 95b adds the option with its `HALVES` arm only, and the `proofs/
   slow/` folder for the by-hand statement is kept as the plan proposes.

| file | what |
|---|---|
| `VarkaNodeCompiler.java` | the `Remainder` arm, the option's form in `arithOver` |
| `varka/VarkaVectorWalk.java` | the halves lowering in `emitIntArith` |
| `varka/Analysis.java`, `Slots.java` | `INT_OVERFLOW` for a checked `MUL`; the halves' scratch |
| `varka/VarkaEmitOptions.java`, `VarkaEmitOption` table | `checkedIntMultiply` |
| `varka/VarkaEmitBudget.java`, the warm-up, the cost register | weight, reach, features |
| `VarkaIrGrammar.java` (test) | the checked `MUL` draw |
| `sql/varka/proofs/int_checked_multiply.smt2`, `proofs/slow/`, `VarkaProofFiles.java` | test 4 |
| tests | `VarkaEmitterArithmeticSuite`, coverage rows, the sweep |
| benchmarks | the baseline classes, `VarkaArithmeticBenchmark`'s and 30's sections, results |
| generated | `coverage.json`, `docs/sql-varka.md`, `census.tsv`, `emitted_bytes.json` |

**Size: medium, against the row's small**, the split with rows 104 and 30 (2.1) not shrinking
it while row 95 lands first, in four pull requests: the baseline half a day, 95a a
day, 95b two to three days, 95c a day after 481.

## 6. What it unlocks in the census

`*` and `try_multiply` gain `int` in every mode (`m8/census.tsv`: `*` is fused for `int` under
LEGACY only, `try_multiply` for `byte` and `short`), and `%`, `mod` and `try_mod` gain `int` for a
literal divisor, which the census counts as a form of the pair, not the pair, until row 30's
column divisor lands. The `rows` column needs no change: `try_multiply` already names 104 and
`try_mod` 30, the owners (2.1), and `*` and `%` name 95 beside them.

## 7. Out of this row, and declines that stay

Out: a column divisor and `%` over other types (30), `pmod` (30), `BIGINT` multiply (104),
narrow multiply (481), decimal (349), floating `%` (346).

Kept for later, not built: the double-lane overflow test (2.2), which needs a mask crossing from
double to int lanes (`VARKA-341.md` 2.4), a possible third arm of `checkedIntMultiply` after row
343a's mixed-lane rule; the magic-number remainder (2.4), more multiplies than the quotient form at
vector width; a remainder node that ranges its result (2.4's last paragraph), which row 30's
`IntDivide` can carry.

Declines that stay: `i % 0`; a checked multiply at a width with no long species; under ANSI a
batch with an overflowing lane, by design.

## 8. Settlements

None of the owner's. The lead settled the admission check's four points on 30 October 2026:

1. **The int32 checked multiply is row 104's.** `VARKA-104.md` 3.3 and its step 5 plan it, and
   `VARKA-481.md` 3.3 says "that row builds it"; the recorded owner decides. The earliest-wave
   rule agrees: row 104 is in wave 0 and row 95 in G1 (`PLAN.md` 4.1). If row 95 lands first, it
   builds `HALVES` under the option name and API row 104 adopts, and 104 extends it later: one
   owner and nothing blocked, as row 332's truncation helper is with row 103 (`VARKA-103.md` 8
   item 1). Row 104's plan names no option or API for the int32 form, so this plan proposes
   `checkedIntMultiply` (`HALVES`, `LONG_TREE`) as that name (2.1). `LONG_TREE` stays the measured
   arm it is.
2. **`i % k` is row 30's.** `VARKA-30.md` 7 owns `%` as an operator, over a column divisor and a
   literal one alike, and calls row 95's `i % k` the constant-divisor specialisation its kernel
   takes for a literal (its 2.4). If row 95 lands first, it builds the `INT` literal form under
   30's naming, `ConstDivide`, 30's edges and its compile-time reason for a literal zero, and row
   30 takes it over; the `%` baseline and kernel shapes go in 30's benchmark classes, which 30's
   section 4 names (section 4).
3. **The default form of the checked multiply is not an owner decision.** Both arms are built and
   the default is picked by measurement on the EPYC 7763 runners, under the repository's rule that
   option winners are measured; prediction 2 leans to `HALVES`.
4. **The double-lane test is not built now.** Its mask would have to cross from double lanes to
   int lanes, which `VARKA-341.md` 2.4 says is not built; it is recorded as a possible third arm
   of `checkedIntMultiply` after row 343a's mixed-lane rule (`VARKA-343.md` 2.2).

## 9. Done when

Row 95's text holds, with section 0's corrections and section 8's settlements: an
`INT` multiply fuses under ANSI and TRY over a column and a literal alike, with overflow declining
the batch under ANSI and nulling the lane under TRY, and `i % k` fuses in the three modes for every
non-zero `INT` literal, each built under its owner's names (2.1); tests 1 to 3 pass at every
width under both arms, `int_checked_multiply.smt2` holds under both solvers inside the gate's
limits and the by-hand file's run is committed (3.4), every planted fault of 3.5 is
caught, the measurement is committed at both widths on the EPYC 7763 with its predictions scored and
the default chosen, the bytes oracle is unchanged for every existing shape, and the PR build and the
option matrix pass. Or, for a half its owner row lands first, the record names that row's pull
request and row 95 builds no second copy.

## 10. Outcome

(Written when the work lands.)

**The baseline, its multiply half** (19 November 2026): `VarkaIntArithmeticBaselineBenchmark`
(sql/core, Java) and `VarkaIntArithmeticBaselineQueriesSuite`, as the build sheet's 1.2 and 1.5 give
them, with #1486 merged: six sections a density, twelve in all, every one `NONE` but the LEGACY
control `i * j`, `WHOLE`, the filter `i * j > 0` included (VARKA-598 leaves it to Spark whole). The
`%` half of the baseline, the five sections of the build sheet's 1.3 in row 30's
`VarkaIntegralDivisionBaselineBenchmark`, is not built: that class was row 30's baseline, which had
not merged (premise 1 of the build sheet was 0, its stop rule 7.1). *23 November 2026:* it merged as
#1570 with `i % 7` and the column forms timed, and row 30's part 30a4 builds the constant forms of a
literal divisor that 95a would have built, so 95a is superseded and the `%` half stays row 30's. The
EPYC 7763 results at 256 and 128 bits are owed by the owner's dispatch, of this class only: build
sheet 9's dispatch of the division class waits for that class. *23 November 2026:* this class's
results at both widths landed and are committed (the runner results at the end of the build sheet).
No dispatch of the division class is owed by this row: its `%` sections were never added to it. Of
section 4's six predictions, 4 is scored against this baseline's row-path rows once the kernel
lands, 5's `i % 7` half against row 30's baseline (#1570) and its shift-against-multiply-high half
against row 30's kernel arms, and the others against the kernel and the bytes oracle. The build
sheet's dry run (4.3) was not made; the queries suite plans each section under both settings of the
two-lane refusal at the laptop's width, and every section is on the int lane, whose classes no width
moves. The planted faults of build sheet 3 were not run.

*Noted 23 November 2026, to the two notes of that date above and in the decisions below:* 30a4,
row 30's constant-divisor part (`VARKA-30.md` 2.4), is local and not yet a pull request. Row 30 owns
`i % 16` and the filter `i % 16 = 0` (its 2.4) and `try_mod(i, k)` (its 2.2), their baseline
sections included; #1660 built none of them.

**95b, the checked multiply by `HALVES`** (built on 20 and 23 November 2026 on `varka-95b-r2`,
never a pull request; re-applied on `varka-95b-checked-mul` on 26 December 2026): an `INT`
`Multiply` or `try_multiply` whose bounds do not clear it compiles to `IntArith(MUL, FAIL)` or
`IntArith(MUL, NULL)` (`arithOver`), and `emitIntArith` lowers it by 2.2's halves form
(`emitIntMultiplyOverflowMask`): per half two `I2L`, the long multiply, `LSHR 32` and `L2I`, the
halves ORed, compared `NE` with `r >> 31`, and the mask to `emitOverflowMask`, so `FAIL` joins
`INT_OVERFLOW` (the `MUL` exclusion lifted for the int lane in `Analysis`) and `NULL` clears the
node's word. A long-driven kernel skips part 1; a width with no long species is refused in
`Analysis`; `checkIntOverflow` off makes it wrap, as a checked add does. The node's weight is 14.
Tests: `VarkaEmitterLongLaneSuite`'s "a checked int multiply nulls or condemns exactly where
multiplyExact throws", every pair of 186 edge values (34596 lanes) under `NULL`, the fitting pairs
under `FAIL`, and single overflowing lanes, not under a null, and wrapping with the check off; the
reference is held to `Math.multiplyExact` first. Coverage rows `i * 3`, `i * i`,
`try_multiply(i, i)`, `datediff(d2, d) * i` and `CAST(i * i AS BIGINT) + l`; the compiler suite's
bound tests assert the kept mode instead of a decline; the baseline's sections move to `WHOLE`.

*What changed in the re-application (26 December 2026).* Row 104 landed its `BIGINT` half only, so
the int form was still this row's to build. (1) The weight moved from `VarkaEmitBudget` to
`IntArith.props()`, where the IR states its weights now. (2) Decision 8's refusal of an ANSI int
multiply in a long-driven kernel on a two-lane host is dropped, with its reason constant and its
compiler test: the kernel plan refuses no check since `VARKA-612.md` 9 (the owner's decision 8a),
only the families measured slower at 128 bits are declined, and this one is unmeasured, as the
checked int add in the same position is. Its 128-bit measurement is owed
(`results/VARKA-95-128bit-probe.txt` shows the long mask operations C2 refuses there). (3) The
emitter test moved from `VarkaEmitterArithmeticSuite` to `VarkaEmitterLongLaneSuite`: the kernel
holds an int and a long species, which `VarkaSpeciesGuard` refuses in the shared test JVM. (4) The
coverage rows, the harness's declined list and the `checkIntOverflow=false` skips were written onto
today's files; the generated files were not regenerated on the laptop.

*Re-applied again on `varka-95b-checked-mul-r` (29 December 2026),* onto the refactored compiler and
emitter. Only the harness's list of ANSI forms conflicted. The emitter and compiler changes apply
as written. `VarkaEmitterMixedLaneSuite` gained the long-driven case, where one half is emitted.
The Java and Scala were compiled and checked statically on the laptop; no suite was run.

With the generated files goes one hand edit, held back because the pre-commit hook refuses it
without the regenerated `census.tsv`: in `plans/m9/census_curated.txt`, `*` marks `int` whole
rather than `int~`, `try_multiply` lists `int` among its fused types, and both notes name the
high-word test and row 95. `VarkaIntConformanceSuite` fails until it is made.

*Checked on the laptop (26 December 2026, JDK 25, 512, 256 and 128 bits):* a driver over the 34596
edge pairs, int-driven and long-driven, with and without nulls, `FAIL` and `NULL`, the check on and
off, against Java's arithmetic: no difference. `VarkaExpressionCompilerSuite` and
`VarkaEmitterArithmeticSuite` (235 tests), `VarkaEmitterLongLaneSuite` (13) and `VarkaEmitCostSuite`
passed in small JVMs at the preferred width; `VarkaCoverageSuite` failed its three checks of
generated files and nothing else. `sql/core`'s suites were not run or compiled. The planted faults
of November (the compare's `>>` as `>>>`, and part 1 skipped) were not repeated.

*The default is provisional.* `HALVES` is the only form built: `LONG_TREE` is 95c, row 104's
extension, so there is nothing to choose between and no option. Section 4's rule stands for 95c:
the default is the form that measures faster on the EPYC 7763 at 256 and 128 bits.

Not built in 95b, owed: the option `checkedIntMultiply` (decision 4), the two proof files of 3.4,
the grammar's checked `MUL` draws and the Spark-level fuzzer's (3.6), the multiply section of
`VarkaArithmeticBenchmark`, a two-lane measurement of `CAST(i * j AS BIGINT)`, the opt-in sweeps and
the runner measurements of section 4.

**95c is built (31 December 2026), the verdict is owed.** The option is
`checkedIntMultiply`, with `HALVES` its default as before and `LONG_TREE` the tree of 2.2. The
compiler reads it (`VarkaNodeCompiler.arithOver`), since the two forms are two trees and the
emitter needs no arm. Row 481's guard carries no mark for `checkIntOverflow`, so with that off the
compiler builds the `IntArith` under either value, which wraps. A batch `LONG_TREE` declines has
the range guard's status, not `STATUS_INT_OVERFLOW`; the row path raises Spark's error either way.
`int_checked_multiply.smt2` holds both tests to `Math.multiplyExact`, in seconds rather than the
minute decision 6 feared: only the first check is nonlinear. `VarkaCheckedIntMultiplySuite` runs
both forms against Spark, and `VarkaArithmeticBenchmark` has the section of 4. Owed: that section
on an EPYC 7763 at 256 and at 128 bits, by which the default is chosen; until then `HALVES` stays
provisional. Speed is not all the choice costs: a kernel at the long lane has no lowering for
narrow arithmetic or a narrow choice beside the product, so `CASE WHEN y1 > 0Y THEN i * j ELSE 0
END` stays on the row path under `LONG_TREE` and fuses under `HALVES`.

**95d: the fuzz draws and the widened case (1 January 2027)**, on `varka-95d-fuzz-census-bench`.

- **The IR grammar** draws a checked int multiply in one position in four of a sequence of its own
  (`CHECKED_PRODUCT_FUZZ_SEED`), so no pinned block moves. Where the operands' bounds let the
  product overflow it is `NULL` three times in four and else `WRAP`: the reference spells the
  first as a null. `FAIL` is drawn where they do not, against 3.6, which wanted it to overflow
  too: a batch it declines has no answer to compare. `VarkaCheckedIntMultiplySuite` holds that
  firing. The draw is of the `HALVES` form alone, since `LONG_TREE` is a tree the compiler builds.
- **The SQL grammar** draws `i * month(d)`, `try_multiply` of any two ints and `i % 7`, under ANSI
  on and off. A product of any two ints would raise under ANSI on data drawn to raise nothing. Its
  recorded seeds draw other queries from here on, as after every new production.
- **The benchmark** has a section "the checked multiply widened: CAST(i * j AS BIGINT)": the
  wrapping product and both forms, with and without nulls. Such a kernel runs at the long lane
  under either form.
- **The census** needs nothing: 95b's hand edit was made with its generated files, and the `*` line
  marks `int` whole, with the high word named, and `try_multiply` lists `int`.

Owed to `benchmark.yml` on an EPYC 7763, at 256 and at 128 bits: both multiply sections of
`VarkaArithmeticBenchmark`, by which `checkedIntMultiply` gets its default.

**95e: the sweeps and the property (1 January 2027)**, on `varka-670e-small-debts`, tests alone. They
are in `VarkaIntArithmeticSweepSuite`, which compiles Spark's own expressions and has a JVM of its own.

- **352's property,** in every build: over 4144 pairs of non-null ints, and 24 with a null,
  `try_multiply` is null exactly where ANSI raises. Spark's two evaluations are held to it first. Then
  under each form the `TRY` kernel must give Spark's nulls and products, and the ANSI kernel must
  decline a batch of 33 rows exactly where its one row under test raises in Spark.
- **The power-of-two sweep of 3.3,** opt-in: `i % c` and `pmod(i, c)` for `c` of `+-2^j`, `j` from 1 to
  31, over every int, against Java's `%` and `MathUtils.pmod`. A build runs the same 122 kernels over
  the corners alone. Row 30's sweep does not cover them: it runs `IntDivide`, the kernel of a divisor
  column, and a literal divisor is compiled to other nodes.
- **The checked product's sweep,** opt-in, which 3.3 does not ask for: every int by twelve factors under
  each form, `TRY` row by row and ANSI by the batch's status.

Both sweeps are one row of `sql/varka/ci/sweeps.tsv`, so `varka-sweeps.yml` runs them. Neither has run
yet, and no time is recorded.

## Decisions taken while the owner was away (20 November 2026)

1. **The baseline is built without its `%` half.** The build sheet's premise 1 reads 0: row 30's
   baseline class has not merged, and its stop rule 7.1 says the lead's order puts it first. The
   brief keeps this row off row 30's work, so the multiply half, which needs nothing of row 30's,
   is built on its own branch and the five `%` sections wait for row 30's class; the plan's own
   fallback (section 4, "creates that class under 30's name with the `%` shapes only") is not
   taken, since it would start row 30's file. This works around the build sheet's stop rule, so
   the owner approves the split before the branch merges, or holds it until row 30's class lands.
   *23 November 2026:* row 30's class landed (#1570), and row 30 fuses `%` by a literal itself
   (30a4), so the split stands: this row's baseline is the multiply half.
   (The heading's date is the window's; the work was done from the evening of 19 November.)

2. **A power-of-two divisor takes the shift form** (95a's). It is row 30's with 95a, which row
   30's part 30a4 (`VARKA-30.md` 2.4) supersedes.
3. **The emitted-kernel check runs at the JVM's preferred width only.** The shared test JVM holds
   one species per lane type (VARKA-246), so the per-width loop of test 2 cannot run in one suite;
   the build's runs at 256 and 128 bits and the option matrix give the other widths.
4. **95b adds no `checkedIntMultiply` option yet.** A one-valued enum is a record component, a
   table entry and a matrix configuration that select nothing, so it is left for the change that
   gives it a second arm; that change names it `checkedIntMultiply` as 2.1 proposes, and
   `emitIntMultiplyOverflowMask` is the `HALVES` arm it switches.
5. **An interval product keeps declining.** `arithOver` serves the interval arms too; the checked
   form is admitted only where the expression is Spark's `Multiply` (and so `try_multiply`), the
   row's own scope. Opening `MultiplyYMInterval`, `MakeYMInterval` and the YEAR-unit casts is the
   same emitter arm and a test each, recorded here rather than built.
6. **The proof files are not written.** 3.4's gate file needs its runner time read under both
   solvers inside the lint job's minute before it lands; the exhaustive edge pairs stand for it
   until then.
7. **The 128-bit width audit's failures in November were load, not a fallback**
   (`results/VARKA-95-128bit-probe.txt`).
8. **Superseded on 26 December 2026** (the outcome, point 2): until then an ANSI int multiply in a
   long-driven kernel was refused on a two-lane host.

## Build sheet (11 November 2026)

The step this sheet builds is section 5's step 1, **the baseline**, and nothing else: Spark's row
path over the checked int multiply, in a new class, and the `%` shapes of section 4 added to row
30's baseline class, on the unchanged code, with their queries suites, in one pull request. Follow
`BUILD_SHEETS.md` (this directory) for the shared rules. Work in a fresh worktree off origin/master,
branch `varka-95-baseline` in `../varka-95-baseline` (the existing `varka-95-plan` branch is not a
stop for `BUILD_SHEETS.md` 1), holding nothing else, and stop at a local commit: no push, no pull
request, no benchmark dispatch. Sections 0 to 9 here are `BUILD_SHEETS.md`'s steps B0 to B9. Every
fact below was read at origin/master `c62f492fc89`, except row 30's class, which this sheet needs
merged first (premise 1).

### 0. Premise re-check

Run as `VARKA-30.md`'s build sheet 0 says: any count but the commented one is a stop (rule 7.1),
except the last line's, which only selects a column of the classes table.

```sh
B=sql/core/src/test/java/org/apache/spark/sql/execution/benchmark
Q=sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark
git ls-files $B/VarkaIntegralDivisionBaselineBenchmark.java \
  $Q/VarkaIntegralDivisionBaselineQueriesSuite.scala | wc -l  # 2: row 30's baseline merged
git grep -c '"INT i ^ j, control, fuses today"' -- $B/VarkaIntegralDivisionBaselineBenchmark.java \
  # 1: its sections are as VARKA-30.md's build sheet wrote them
git grep -c ' % 16' -- $B/VarkaIntegralDivisionBaselineBenchmark.java | wc -l  # 0
git ls-files 'sql/core/src/test/*VarkaIntArithmeticBaseline*' | wc -l  # 0
git grep -c 'public enum Fusion { NONE, NULL_TESTS, PARTIAL, WHOLE }' \
  -- $B/VarkaSqlBenchmarkBase.java  # 1
git grep -c 'public class VarkaBigintArithmeticBaselineBenchmark extends VarkaSqlBenchmarkBase' \
  -- $B/VarkaBigintArithmeticBaselineBenchmark.java  # 1: the class to copy
git grep -c 'protected def forEachTwoLaneRefusal' \
  -- sql/core/src/test/scala/org/apache/spark/sql/execution/VarkaSharedSessions.scala  # 1
git grep -c 'expression\[TryMultiply\]("try_multiply")' \
  -- sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/analysis/FunctionRegistry.scala  # 1
grep -c '^| 95 | \*\*Planned\*\*' sql/varka/plans/m8/PLAN.md  # 1
gh pr view 1486 --repo vecbricks/varka --json state --jq .state  # OPEN or MERGED: which column of 1.4 applies
```

Open pull requests on these files: #1486 and #1484 (row 104) edit the classes this sheet
copies, so copy them as `git show c62f492fc89:<path>` prints them; #1486 also changes classes
(1.4's last column), #1484 none of these sections'. `PLAN.md` is edited by #1425, #1428, #1461,
#1462, #1474, #1478, #1484, #1486, #1508, #1509 and #1510: `BUILD_SHEETS.md` 8 decides when one has merged. Copy from `c62f492fc89` even when origin/master has moved.

### 1. Scope

**1.1 Files.**

| file | change |
|---|---|
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaIntArithmeticBaselineBenchmark.java` | new: the multiply baseline |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/VarkaIntArithmeticBaselineQueriesSuite.scala` | new: its queries suite |
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaIntegralDivisionBaselineBenchmark.java` | five sections a density, 1.3 |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/VarkaIntegralDivisionBaselineQueriesSuite.scala` | its counts, 1.3 |
| `sql/varka/plans/m8/PLAN.md` | row 95's cell: the state, 1.6 |
| `sql/varka/plans/m9/VARKA-95.md` | section 10: the paragraph of 1.6 |

**1.2 The multiply class.** Copy `VarkaBigintArithmeticBaselineBenchmark.java` to
`VarkaIntArithmeticBaselineBenchmark.java` and change exactly these members; the `Section`
record, `runBenchmarkSuite` (two sessions, the fuse check before any timing, the arms `spark row
path (varka off)` and `varka on`, `VarkaSizeLadder.varkaFused` on the `WHOLE` control) stay as
the copy has them.

* Session names `varka-int-arithmetic-baseline-off` and `varka-int-arithmetic-baseline-on`;
  `NUM_ROWS = 2_000_000`; `VIEW = "varka_int_arithmetic"`.
* `tableSql(int rows)`, verbatim:

```java
  static String tableSql(int rows) {
    return """
        select i, j, d, d2,
               case when id %% 10 = 1 then null else i end as i_n
        from (select id,
                     pmod(hash(id, 1), 80001) - 40000 as i,
                     pmod(hash(id, 2), 80001) - 40000 as j,
                     date_add(DATE'2000-01-01', pmod(hash(id, 3), 20000)) as d,
                     date_add(DATE'2000-01-01', pmod(hash(id, 4), 20000)) as d2
              from range(0, %d))""".formatted(rows);
  }
```

  Its javadoc says each column's region: `i`, `j` inside `[-40000, 40000]`, so `|i * j| <=
  1.6 * 10^9`; `datediff(d2, d)` inside `[-19999, 19999]`, so `|datediff(d2, d) * i| < 8 *
  10^8`; `i_n` null at one row in ten. So no product overflows and ANSI raises nowhere.
* `sections(boolean declinesLongConditions)`, verbatim (the parameter is kept so that
  `runBenchmarkSuite` stays the copy's; no section here is on the long lane):

```java
  static List<Section> sections(boolean declinesLongConditions) {
    List<Section> out = new ArrayList<>();
    Map<String, String> legacy = Map.of(SQLConf.ANSI_ENABLED().key(), "false");
    Map<String, String> ansi = Map.of(SQLConf.ANSI_ENABLED().key(), "true");
    // The filter's inferred IS NOT NULL tests fuse on their own at the int lane under Spark's
    // Filter, while the checked multiply declines.
    Fusion nullTests = Fusion.NULL_TESTS;
    for (String nulls : new String[] {"", "_n"}) {
      String i = "i" + nulls;
      String density = ", " + (nulls.isEmpty() ? "no nulls" : "one row in ten null");
      String from = " AS a FROM " + VIEW;
      out.add(new Section("i * j, ANSI" + density,
          "SELECT " + i + " * j" + from, ansi, Fusion.NONE));
      out.add(new Section("i * 3, ANSI" + density,
          "SELECT " + i + " * 3" + from, ansi, Fusion.NONE));
      out.add(new Section("try_multiply(i, j)" + density,
          "SELECT try_multiply(" + i + ", j)" + from, Map.of(), Fusion.NONE));
      out.add(new Section("datediff(d2, d) * i, ANSI" + density,
          "SELECT datediff(d2, d) * " + i + from, ansi, Fusion.NONE));
      out.add(new Section("filter i * j > 0, ANSI" + density,
          "SELECT " + i + from + " WHERE " + i + " * j > 0", ansi, nullTests));
      out.add(new Section("i * j, LEGACY, control, fuses today" + density,
          "SELECT " + i + " * j" + from, legacy, Fusion.WHOLE));
    }
    return out;
  }
```

  Six sections at each null density, twelve in all.
* The class javadoc follows the copy's paragraphs for this class: the modes and why the data
  never overflows, the two arms, the fuse check and the classes of 1.4, the `gh workflow run
  benchmark.yml` blocks with `-f class=VarkaIntArithmeticBaselineBenchmark`, and VARKA-95 as
  the row it serves.

**1.3 Row 30's class gains the `%` shapes.** In `VarkaIntegralDivisionBaselineBenchmark.sections`,
inside the null-density loop and directly after the `INT i ^ j, control, fuses today` section,
add, verbatim (`intNullTests` is the variable row 30's sheet declares; keep master's value of it):

```java
      // Row 95's remainders by a literal (VARKA-95.md 4), beside the INT column's `% 7`.
      String i = "i" + nulls;
      out.add(new Section("INT i % 16, LEGACY" + density,
          "SELECT " + i + " % 16" + from, legacy, Fusion.NONE));
      out.add(new Section("INT i % 16, ANSI" + density,
          "SELECT " + i + " % 16" + from, ansi, Fusion.NONE));
      out.add(new Section("INT try_mod(i, 7)" + density,
          "SELECT try_mod(" + i + ", 7)" + from, Map.of(), Fusion.NONE));
      out.add(new Section("INT try_mod(i, 16)" + density,
          "SELECT try_mod(" + i + ", 16)" + from, Map.of(), Fusion.NONE));
      // Over the INT column with no null the optimizer's null test is absent and nothing fuses.
      out.add(new Section("INT filter i % 16 = 0, ANSI" + density,
          "SELECT " + i + from + " WHERE " + i + " % 16 = 0", ansi,
          nulls.isEmpty() ? Fusion.NONE : intNullTests));
```

Row 30's verbatim `sections` declares no local `i` in that loop (premise 2 checks the class is
that sheet's). Then: the
class javadoc, where it states a section count, says 36 a density, 72 in all, and names the five added
sections as row 95's; in `VarkaIntegralDivisionBaselineQueriesSuite`, the size assertion becomes
`2 * 36` and its class counts become: `sections(false)` 18 `NULL_TESTS`, 2 `WHOLE`, 52 `NONE`;
`sections(true)` 10, 2 and 60 (if `intNullTests` is `NONE`: 0, 2 and 70 for both); and the
region assertions gain `count_if(i % 16 = 0) > 0` (134 of the 2000 rows). The
suite's type rule already gives these `IntegerType`.

**1.4 The classes, as the dry run planned them.** Obtained on origin/master `c62f492fc89` two ways: the
benchmark's own dry run, this sheet's verbatim code compiled as a scratch class, at the laptop's
default width, 256 and 128 bits (refusal off at the first two, on at 128), and a scratch suite
planning each section on the shared sessions at 2000 rows with the refusal set each way:

| sections | refusal off | refusal on | after #1486 merges |
|---|---|---|---|
| `i * j, ANSI`, `i * 3, ANSI`, `try_multiply(i, j)`, `datediff(d2, d) * i, ANSI` | `NONE` | `NONE` | `NONE` |
| `filter i * j > 0, ANSI`, both densities | `NULL_TESTS` | `NULL_TESTS` | `NONE` |
| `i * j, LEGACY, control, fuses today` | `WHOLE` | `WHOLE` | `WHOLE` |
| 1.3's `% 16` and `try_mod` projections | `NONE` | `NONE` | `NONE` |
| `INT filter i % 16 = 0, ANSI, no nulls` | `NONE` | `NONE` | `NONE` |
| `INT filter i % 16 = 0, ANSI, one row in ten null` | `NULL_TESTS` | `NULL_TESTS` | `NONE` |

Open PR #1486 (row 598) declines a filter whose only fused conjuncts are the optimizer's
inferred `IS NOT NULL` tests. If premise 10 printed `MERGED`, it has merged: write `nullTests` in 1.2
as `Fusion.NONE` and drop the comment above it; 1.3 then follows `intNullTests` by itself. Use
master's behaviour as the dry run shows it either way.

**1.5 The multiply suite.** Copy `VarkaBigintArithmeticBaselineQueriesSuite.scala` to
`VarkaIntArithmeticBaselineQueriesSuite.scala` (`withSettings`, `withTable` unchanged but for
the class name) with two tests:

1. `"every section of the int arithmetic baseline runs, and both sessions answer alike"`. One
   query over the view on `spark`, then assert (the fixture's values at 2000 rows in brackets,
   for orientation only): `min(i) < 0 < max(i)` and `min(j) < 0 < max(j)`;
   `min(i) >= -40000`, `max(i) <= 40000`, the same for `j`;
   `max(abs(cast(i as bigint) * j)) < 2147483647` (1586883792);
   `min(datediff(d2, d)) < 0 < max(datediff(d2, d))`;
   `max(abs(cast(datediff(d2, d) as bigint) * i)) < 2147483647` (723612636);
   `count_if(i * j > 0)` above 0 and below `rows` (993); `count_if(i_n is null) = rows / 10`.
   Then `sections(false)`: size `2 * 6`; the non-`NONE` list is, in order,
   `("filter i * j > 0, ANSI, no nulls", "NULL_TESTS")`,
   `("i * j, LEGACY, control, fuses today, no nulls", "WHOLE")`,
   `("filter i * j > 0, ANSI, one row in ten null", "NULL_TESTS")`,
   `("i * j, LEGACY, control, fuses today, one row in ten null", "WHOLE")` (the two filters
   dropped after #1486). Then each section under `withClue(s.title)` and `withSettings(s)`:
   collect on `spark`; the schema is one column, named `a`, of `IntegerType`; `checkAnswer`
   on `varkaSpark` against the collected rows; a projection over `i` answers no null, one over
   `i_n` exactly `rows / 10`; the filter answers no null and keeps exactly the
   `count_if(i * j > 0)` rows above at no nulls, and that count less the rows where `i_n` is
   null and `i * j > 0` at one row in ten null, the region query's extra aggregate
   `count_if(i_n is null and i * j > 0)`.
2. `"each section of the int arithmetic baseline fuses as its class lists it"`, tagged
   `PinsDefaults`: the copy of `VarkaDayTimeIntervalBaselineQueriesSuite`'s second test (its `requireKernel` call replaced by `VarkaSizeLadder.varkaFused(varkaSpark, s.query)`, its result unused,
   as the bigint suite calls it: it throws when a batch falls back), with
   `forEachTwoLaneRefusal` and, for the `WHOLE` control, `VarkaSizeLadder.varkaFused(varkaSpark,
   s.query)`.

**1.6 The record.** In `PLAN.md`, row 95's cell starts `**Planned** (`; insert before it this text,
as `VARKA-30.md`'s build sheet 1.5 says (one line, one space after it, `<date>` the commit's day as `11 November 2026`):

```text
**Started** (the baseline built <date>: `VarkaIntArithmeticBaselineBenchmark` and its queries
suite, and the `%` shapes in row 30's `VarkaIntegralDivisionBaselineBenchmark`, every projection
but the controls `NONE`; their EPYC 7763 results at 256 and 128 bits owed by the owner's
dispatch; left: 95a, 95b and 95c, `VARKA-95.md` 5).
```

In this file, under
`## 10. Outcome`, below its placeholder line, add a paragraph `**The baseline** (<date>):`
naming the files, the section counts, the classes the dry run gave at each width and that the
runner results are the owner's.

**1.7 Out of scope.** Section 4's kernel-benchmark paragraph, whole: the "checked multiply"
section of `VarkaArithmeticBenchmark` names the arms `HALVES` and `LONG_TREE` and the option
`checkedIntMultiply`, none of which exists on master (`git grep -l -E
'checkedIntMultiply|LONG_TREE|HALVES' -- sql/catalyst/src | wc -l` is `0`), so it waits for 95b;
of its other arms `WRAP` (`VarkaVectorIR.Overflow.WRAP`) and `checkIntOverflow`
(`VarkaEmitOptions`) exist, but the section is not built in part. Also out: the remainder arms
of `VarkaIntegralDivisionBenchmark`, `i % -16`, any overflowing product, a `BIGINT` or narrow
multiply, results files, `suite-times.tsv`, any change to `VarkaSqlBenchmarkBase` or another
baseline, and any benchmark dispatch.

### 2. Tests

| test | asserts | oracle |
|---|---|---|
| multiply suite test 1 | regions; each section runs, is `INT`, both sessions agree, nulls only where `i_n` is null, the filter keeps the rows the aggregate counts | Spark's row path on `spark` and SQL aggregates computed in `BIGINT` |
| multiply suite test 2 | each section's class at both refusals; the control runs every batch as a kernel | `VarkaSqlBenchmarkBase.fusion` on master, untouched |
| row 30's suite, both tests | the five new sections as above, and the new counts | as for row 30 |

### 3. Planted faults

After the local commit of 4.6, as `VARKA-30.md`'s build sheet 3 says:

1. In `VarkaIntArithmeticBaselineBenchmark.tableSql`, change `80001) - 40000 as i` to
   `90001) - 45000 as i` (products still inside the int). Run 4.2: multiply suite test 1 fails
   on `min(i) >= -40000`.
2. In 1.3's block, change `INT i % 16, ANSI`'s `Fusion.NONE` to `Fusion.WHOLE`. Run 4.2: row 30's
   suite test 1 fails on its class counts and test 2 under the clue `INT i % 16, ANSI, no nulls,
   refusal false`.

### 4. Commands, in order

1. The premise block of 0.
2. The queries suites, with `BUILD_SHEETS.md` 2's exports set:

   ```sh
   flock "$VARKA_HEAVY_LOCK" build/sbt -batch "project sql" \
     "testOnly *VarkaIntArithmeticBaselineQueriesSuite *VarkaIntegralDivisionBaselineQueriesSuite"
   ```

   Expected: `Tests: succeeded 4, failed 0`.
3. The dry run at the laptop's default width, then at 256 and at 128 bits, in one sbt call
   (each `set` adds a flag, the last `MaxVectorSize` wins; under the property
   `VarkaBenchmarkBase.runCases` times nothing, while the fuse checks still run):

   ```sh
   flock "$VARKA_HEAVY_LOCK" build/sbt -batch "project sql" \
     'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' \
     "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaIntArithmeticBaselineBenchmark" \
     "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaIntegralDivisionBaselineBenchmark" \
     'set Test/javaOptions += "-XX:MaxVectorSize=32"' \
     "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaIntArithmeticBaselineBenchmark" \
     "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaIntegralDivisionBaselineBenchmark" \
     'set Test/javaOptions += "-XX:MaxVectorSize=16"' \
     "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaIntArithmeticBaselineBenchmark" \
     "Test/runMain org.apache.spark.sql.execution.benchmark.VarkaIntegralDivisionBaselineBenchmark" \
     > target/dry-95.log 2>&1; echo $?
   ```

   Expected: `0`; in the log `grep -c 'is listed as'` is `0`, `'fuses whole on the varka on arm'`
   `12` and `'fuses only its null tests'` `52` (20, 20, 12 by width; 0 after #1486).
4. No regeneration: no generated file reads these sources, and `BUILD_SHEETS.md` 5 asks for one
   only after a merge or a rebase.
5. `BUILD_SHEETS.md` 6, items 1 to 5 (pre-commit, Error Prone, the two linters, the plan lint).
6. Commit locally: subject `[VARKA-95] Benchmark the checked int multiply and i % k on the row
   path`, body and attribution as `BUILD_SHEETS.md` says.
7. The planted faults of 3, each reverted.
8. `BUILD_SHEETS.md` 6 item 6, `python3 dev/varka_push_check.py`, which reads the commits and so
   runs once they hold the final tree. Expected: exit 0, its size line under 900.

### 5. Done when

`testOnly` of the two suites reports `succeeded 4, failed 0`; 4.3 exits 0 at all three widths
with no `is listed as` line; `dev/varka_push_check.py` exits 0; `git status --short` is empty and
`git log -1 --format=%s` is 4.6's subject.

### 6. Size

About 200 lines of new benchmark, 150 of its suite, 26 in row 30's two files, 8 of plans: about
385 counted, under the cap.

### 7. Stop rules

Stop and report, without working around it, when:

1. a premise line of 0 differs from its expected result (premise 1 at `0` means row 30's
   baseline has not merged: the lead's order puts it first);
2. the dry run or a suite's fuse test plans a section at a class that neither 1.4's column for
   its refusal nor, after #1486, its last column gives;
3. a section raises or the two sessions answer it differently;
4. a region assertion of 1.5 fails on the verbatim `tableSql`;
5. row 30's suite fails on a section this sheet did not add;
6. 4.4 changes a generated file, or the push check fails on a rule this change cannot reach.

### 8. Decisions already taken

* The lead, 11 November 2026: "95's baseline after it [30's], adding its `%` shapes to 30's
  class as VARKA-95.md 4 says, and VarkaIntArithmeticBaselineBenchmark for the multiply shapes."
* The lead, 11 November 2026: "the kernel-benchmark paragraph (VarkaArithmeticBenchmark's
  "checked multiply" arms) is OUT OF SCOPE for this sheet if any arm it names does not exist on
  master"; `HALVES` and `LONG_TREE` do not (1.7).
* The lead, 11 November 2026, on the classes: determined by the laptop dry run against
  origin/master, with #1486's change stated and master's behaviour used at build time.
* The lead, 11 November 2026: "EPYC 7763 runs at 256 and 128 bits are the owner's dispatches."
* Section 8 of this plan, settlement 2: "`i % k` is row 30's", so its shapes go in row 30's
  class.

### 9. What the owner must do afterwards

Push, open the pull request, and dispatch each of the two classes at both widths as
`VARKA-30.md`'s build sheet 9 does. Commit `VarkaIntArithmeticBaselineBenchmark`'s two
artifacts whole (`-jdk25-runner-epyc7763[-128bit]-results.txt` and provenance, under
`sql/core/benchmarks/`), and replace the division class's two files and provenance whole: its
row 30 sections are re-measured on the same unchanged code, and its notes stay complete. If #1486
merges after this, it must list both classes' `NULL_TESTS` sections as `NONE` too.

*Corrected 23 November 2026:* the division class's dispatch and the replacement of its files are not
owed by this row, since its `%` sections were never added to it (section 10).

### Runner results (23 November 2026)

`VarkaIntArithmeticBaselineBenchmark` ran on the GitHub runners through `benchmark.yml` with
`pr=1660` and `create-commit=false`; the files are committed as the runs wrote them, and each CPU
is the one its provenance names:

| run | file label | extra JVM options | CPU | commit measured |
| ---: | :--- | :--- | :--- | :--- |
| 45152524903 | `runner-epyc7763` | `<none>` | AMD EPYC 7763 64-Core Processor | `fd667f924bb` |
| 45152539860 | `runner-epyc7763-128bit` | `-XX:MaxVectorSize=16` | AMD EPYC 7763 64-Core Processor | `fd667f924bb` |
