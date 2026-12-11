# VARKA-362: The full decimal multiply, 128 by 128 into 256 bits

*[Changed on 28 November 2026: this paragraph, the note under section 5's title and sections 11
and 12 are new; nothing else in the file is edited.] What is left of the row, cut into parts a
builder can take with nobody to ask, is section 11. Sections 0 to 10 are the plan of 30 October
2026 and the record of what was built; section 11.2 lists what in them is stale, and where they
and section 11 differ, section 11 holds.* *[E1 rework, 28 November 2026: by the owner's decision
E1 (a), part 362b3, form C's proof layers, is January 2027's, full strength, and no gate before
then; nothing waits on it, and every other part is Sonnet-class (11.6, 11.9).]* *[9 December
2026: the owner's word brought part 362b3 forward. A night spike rebuilt every claim and cut it
into separate lemmas, each decided in hundredths of a second on both pinned solvers, so the part
is built early on `varka-362b3-proof` (10.8). Nothing else of E1 changes.]*

## 0. What exists now (admission check)

From master at `7ea5b6242c7` for Spark's sources and the plans, rows 360 and 361's plans on their
unmerged branch `varka-360-361-plan` at `40adc9359f4`, rows 350 and 366's on `varka-350-366-plan`
at `6981bde9576`, row 359's plan (`VARKA-359.md`, merged) and the JDK in
`/home/max/proj/openjdk-build/jdk25` (30 October 2026). Spark paths are under
`sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/` unless named, `DecimalType.scala` and
`Decimal.scala` under `sql/api/src/main/scala/org/apache/spark/sql/types/`. The row's text is the
milestone plan's 2.8 ("362, the full multiply"), its 10.3 item 2 and waves F3 and G3 of its 4.1.

The type counts below are every ordered pair of the 779 decimal types with `1 <= p <= 38` and
`0 <= s <= p`, 606841 pairs, classed by a script (`results/VARKA-363-shapes.txt`).

1. **Spark's result type, read per expression.** `Multiply` over two decimals takes scale
   `S = s1 + s2` and precision `P = p1 + p2 + 1`, through `DecimalType.adjustPrecisionScale` when
   precision loss is allowed and `DecimalType.bounded` when not (`expressions/arithmetic.scala:
   630-638`). The setting is the node's own `NumericEvalContext.allowDecimalPrecisionLoss`
   (`expressions/arithmetic.scala:244`, `expressions/NumericEvalContext.scala:38-50`), fixed when
   the node is built, so the compiler reads the result type from the node's `dataType` and never
   from the session (Comet's bug #4124, `READING_ARROW_RS.md` 2). `adjustPrecisionScale` is the
   identity up to 38 and above it gives `(38, max(38 - (P - S), min(S, 6)))`, 6 being
   `MINIMUM_ADJUSTED_SCALE` (`DecimalType.scala:121`, `:175-199`); `bounded` gives
   `(min(P, 38), min(S, 38))` (`:144-146`).
2. **The product and its check.** `Decimal.*` multiplies two `BigDecimal`s under
   `MathContext(39, DOWN)` (`Decimal.scala:523-524`, `:597`), exact for a product of 39 digits or
   fewer; then `checkDecimalOverflow` and the generated code call `changePrecision` with
   `ROUND_HALF_UP` (`expressions/arithmetic.scala:273-275`, `:294-310`; `Decimal.scala:387-470`),
   which sets the result scale and fails where the rounded value has more than `p` digits
   (`:463`, `:470`). Where the result scale is `s1 + s2` nothing rounds and the check is the
   precision alone; that is this row's domain. A cut scale is row 363's.
3. **The three modes.** `changePrecisionExact` under ANSI and TRY, `changePrecisionOrNull` under
   LEGACY (`expressions/arithmetic.scala:294-310`, `expressions/CastUtils.java:107-115`); TRY
   catches to null (`expressions/arithmetic.scala:356-374`, interpreted `:376-397`), and
   `try_multiply` over numerics is `Multiply(l, r, EvalMode.TRY)` (`expressions/TryEval.scala:
   268-274`). ANSI raises `NUMERIC_VALUE_OUT_OF_RANGE.WITH_SUGGESTION` with the value, precision,
   scale and the ANSI key (`errors/QueryExecutionErrors.scala:106-120`,
   `common/utils/src/main/resources/error/error-conditions.json:6638-6655`). So LEGACY and TRY
   null and ANSI raises, each only where the product has more than `38 - S` integral digits.
4. **Where the product needs 256 bits, and where the check is live.** With `|x| <= 10^p1 - 1` and
   `|y| <= 10^p2 - 1`, `|x * y| <= (10^p1 - 1)(10^p2 - 1) = 10^(p1 + p2) - 10^p1 - 10^p2 + 1`.
   That is below `10^38 - 1`, and so below `2^127`, for every `p1 + p2 <= 38`, and the bound at
   `p1 + p2 = 39` passes `2^127` (`results/VARKA-362-shortcut.txt`; `(10^19 - 1)^2` is
   `10^38 - 2 * 10^19 + 1`). So:
   - **`p1 + p2 <= 37` (`P <= 38`)**: uncapped, the exact product fits its type and 128 bits; the
     check is dead in every mode. This is the row's static shortcut.
   - **`p1 + p2 = 38` (`P = 39`)**: capped to `(38, S)` when `S <= 6` (scale kept) and to
     `(38, S - 1)` otherwise (cut by one, 363's). The product is still below `10^38`, so the
     kept shapes fit 128 bits with the check dead, one step past the row's shortcut: 966 pairs with
     an operand above 18 digits, beside 9616 cut ones whose dividend 363 gets in 128 bits.
   - **`p1 + p2 >= 39` (`P >= 40`)**: the product needs up to 253 bits, and where the scale is kept
     the `10^38` check is live.
5. **The shapes this row owns.** Of the 606841 pairs under `allowPrecisionLoss = true`: 5644 are
   64-bit (349's), 30077 have both operands within 18 digits and a kept scale (361's), 64068 have an
   operand above 18 digits and `P <= 38` (the shortcut, this row), 21574 are capped with the scale
   kept (this row, 966 of them at `P = 39`), and 485478 cut the scale (363's). Under
   `allowPrecisionLoss = false` the kept capped shapes are 405782 and the cut ones 101270: `bounded`
   cuts the scale to 38 wherever `s1 + s2 > 38`, so the setting false is not "the exact type" at
   every pair (`results/VARKA-363-shapes.txt`; 363 takes those). An integral operand under its
   `(20, 0)` coercion cast is a 64-bit value whatever its precision says, and 361 keeps it so.
6. **The vector multiply, as C2 selects it.** `MUL` on a `LongVector` keeps the low 64 bits; there
   is no multiply-high on any lane type (the milestone plan's 2.8). A `MulVL` becomes one
   `vpmuludq` (cost 100) only where `MulVLNode::has_uint_inputs` holds, both inputs an `AndV` with
   a replicated constant at most `0xFFFFFFFF` or a `URShiftVL` by a constant of 32 or more
   (`src/hotspot/share/opto/vectornode.cpp:2189-2237`, `src/hotspot/cpu/x86/x86.ad:6096-6106`);
   otherwise `evpmullq` on AVX-512DQ or the emulation `vmulL_reg`, both cost 500. The constraints
   row 361's plan draws from this (branch `varka-360-361-plan`, its 0 item 7) hold here unchanged:
   every limb product unsigned with the sign handled apart, masks and shift counts as emitter
   constants, a zero constant limb dropped and a `0xFFFFFFFF` one at risk of GVN folding the
   pattern away. A lanewise leading-zero count on longs is one `vplzcntq` with AVX-512CD and a
   multi-instruction sequence with three vector temporaries and a general register on AVX2
   (`x86.ad:1905-1909`, `:2077-2080`, `:9634-9648`).
7. **The scalar products.** `Math.multiplyHigh` and `unsignedMultiplyHigh` are C2 intrinsics,
   `imulq` and `mulq` on x86_64 (`src/hotspot/share/classfile/vmIntrinsics.hpp:181-182`,
   `src/hotspot/share/opto/library_call.cpp:2101-2109`, `src/hotspot/cpu/x86/x86_64.ad:8715`,
   `:8728`), never vectorized; a 128 by 128 product is four of each pair plus the sign
   correction, the S arm of `VARKA-359.md` 2.1.
8. **What the prerequisites give.** 359 plans the pair as two long words in a compile-time
   `Pair(lo, hi, type)`, the unsigned compares `ULT` to `UGE`, negation and `abs` with their
   borrow, and the `10^p` check `gt128` per lane group (`VARKA-359.md` 2.2, 2.4, 2.5). Row 360b
   lands `WideMul(left, right, Word word, boolean rightOneLimb)` with constant multipliers, row 361a
   adds the column-by-column 64 by 64 product to it, one node per output word with the network
   parked once (row 361's plan, 2.2 and 2.3; row 360's, 5). Row 481's `GuardedRange` `NULL` mode
   nulls a lane, `FAIL` declines the batch (`VARKA-481.md` 3.1), and row 360c disposes class K's
   `10^38` check through it (row 360's plan, 2.5).
9. **The bounds are SMT lemmas.** `VarkaRangeAnalysis` is int-only, so "no intermediate passes
   `2^64`" is proven, not analysed (the milestone plan's 2.8, "Where the bounds live").
10. **The baseline reaches this row once, inside a chain.** `VarkaDecimalBaselineBenchmark`'s
    `(38, 10)` chain `(x + y) * z - x` costs the row path 1188.8 ns a row on the EPYC 7763
    (`sql/core/benchmarks/VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`), but
    its product, `(38, 9) * (38, 10)`, cuts the scale and is 363's; no section multiplies a pair
    with the scale kept.
11. **359's spike holds this row's main loop.** Its loop 2 is the 128 by 128 product into 256
    bits, P by sixteen `vpmuludq` and S by the scalar products, with the product's `10^38` check
    (`VARKA-359.md` 2.1); it has not run, so no verdict exists to take a form from.

### What differs from the row text and the milestone plan

- **The shortcut reaches one step further than the row, a departure from its text** (item 4): the
  product fits 128 bits with the check dead for every `p1 + p2 <= 38`, `P <= 39`, where the row says
  `p1 + p2 + 1 <= 38`. The compiler uses the sharp bound (decided by the lead on 30 October 2026,
  from `results/VARKA-362-shortcut.txt`): 966 more kept-scale pairs take N, and 363 gets a 128-bit
  dividend for 9616 cut ones. The SMT line the row asks for states all three bounds, Velox's
  `P < 38`, the row's `P <= 38` and the sharp `P <= 39`.
- **The planted carry fault is live for every sign pair at 128 bits.** Row 361's plan found it
  live for one negative operand as well as two at 64 bits and never for two non-negative ones
  (its 0, "What differs"). Over 128-bit operands a non-negative value's three low limbs take any
  value, so two limb products of one column pass `2^64` for two non-negative operands too: in
  500000 draws the planted column-1 sum is wrong for 9117 non-negative pairs, 18211 with one
  negative operand and 9103 with two, in the two's complement form
  (`results/VARKA-362-planted-carry.txt`). The row's named draw `(2^64 - 1) * (2^34 - 1)` detects
  the column-1 plant, and `2^112 * 2^112`, one limb product, detects no carry plant: it is the
  test that the product's top word is kept, QuestDB's second defect (`READING_QUESTDB.md` 9,
  item 2). Row 362's text names no sign class, so nothing in it changes; test 3 states the
  finding.
- **Under `allowPrecisionLoss = false` some products cut the scale** (item 5): `s1 + s2 > 38`
  rounds to scale 38, 101270 pairs, which are 363's and decline here naming it.
- **A pair times a 64-bit value is this row's** (row 361's plan, 7), as 4 by 2 limbs.
- **A node of its own, not 360b's grown** (2.2, decided by the lead on 30 October 2026): 360b and
  361a land `WideMul` first and own it; this row shares their partial-product helper.

## 1. Goal and non-goal

`x * y` and `try_multiply(x, y)` for two decimals, at least one a lane pair, whose resolved result
scale is `s1 + s2`: the exact product as the lane pair where it fits 128 bits (the shortcut), and
otherwise the exact 256-bit product by a column sum of 32-bit limb products, compared with `10^38`
at full width before narrowing, nulling or declining by mode. The forms are measured against each
other and against the row engine first, and the product is declined with its measured reason only
if it loses (owner's decision A2). Not this row: a cut scale (363, which takes this row's 256-bit
words as its dividend), two 64-bit-valued operands (361), a product of precision 18 or less
(349), the pair's load and store (359), decimal division (out of the milestone).

## 2. Design

### 2.1 The forms, and the measurement that picks

The forms below come from 359's spike and stay option arms until it has run; the verdict per
width and host names each default, and the losing arms stay behind their options, as the house
rule has it.

- **N, the narrow product (the shortcut).** The low 128 bits of the product of the two words'
  patterns, which is the product itself when it fits: `lo = (x.lo * y.lo) mod 2^64`,
  `hi = umulhi(x.lo, y.lo) + x.lo * y.hi + x.hi * y.lo` modulo `2^64`. The unsigned 64 by 64 high
  word is row 361's network without its sign correction (four `vpmuludq`); each cross term's low
  word is three `vpmuludq` (`l * l + ((l * h + h * l) << 32)`) or one `MulVL`, row 361's option
  `decimalWideMulLow`. Ten `vpmuludq`, no compare, no sign word: the two's complement product
  modulo `2^128` is exact because the true product fits.
- **C, the column sum.** Four 32-bit limbs per operand, sixteen `vpmuludq`; each product's low
  half added to column `i + j` and its high half to column `i + j + 1`, the carries propagated once
  at the end (`acc[c + 1] += acc[c] >>> 32`), the four result words assembled from the columns'
  low halves. A column holds at most four low halves, four high halves, its carry and the sign
  addends below, and the widest seen in the replay is 35 bits
  (`results/VARKA-362-planted-carry.txt`), so no column wraps. No compare, no Karatsuba.
- **The sign, two ways** (option `decimalWideSign`, `TWOS` or `MAGNITUDE`, `Reason.MACHINE`):
  - `TWOS`: the operands' patterns multiplied unsigned, and `X * Y = Xu * Yu - 2^128 ([X < 0] Yu +
    [Y < 0] Xu)` modulo `2^256` folded into columns 4 to 7 as the limbs of `~Yu` masked by `x`'s
    sign word and of `~Xu` by `y`'s, plus each sign's `1` in column 4. Exact because
    `|X * Y| <= 2^254`. Eight more limb addends, no borrow chain.
  - `MAGNITUDE`: `|x|` and `|y|` by 359's `abs` (its borrow), the unsigned product, and the sign
    restored on the 256-bit result by a negation with a four-word borrow. Dearer here; cheaper for
    363, whose division wants a magnitude anyway (row 363's plan, 2.3).
  The sign word is row 361's `decimalSignWord` (`ASHR`, `NEG_LSHR`, `BLEND`).
- **128 by 64.** A pair times a 64-bit value (348's `Scaled`, or an integral under its cast) is
  4 by 2 limbs, eight `vpmuludq`, the sign folded as above over the 64-bit operand's two limbs;
  under the shortcut it is N with `y.hi` the sign word.
- **G, the gate (Velox's leading-zero test, an option arm).** Velox sends a row to its 256-bit
  path only when the operands' leading zeros sum to 128 or fewer (`READING_DECIMAL_ENGINES.md` 2,
  item 1). In lanes, a per-lane-group test chooses N where every lane's product fits 128 bits and
  C otherwise, taken when the test's mask is all true, as row 366's arm is taken per batch
  (`varka-350-366-plan`, its 2). Two tests: `LZ`, `clz(|x|) + clz(|y|) >= 130` over 128 bits, one
  instruction per word on AVX-512CD and an emulation on AVX2 (item 0.6); and `HIGH`, both
  magnitudes below `2^64`, which sends the group to row 361's unsigned four-product network and the
  check on its 128-bit magnitude. Option `decimalWideGate`
  (`NONE`, `LZ`, `HIGH`). The gate never decides an answer: N and C agree wherever N is chosen.
- **S, the scalar loop**: four `multiplyHigh` and `unsignedMultiplyHigh` pairs per row, the
  reference arm under 359's answered question 3 (a), measured, not emitted.

**The spike** is loops added to 359's `VarkaDecimalPairSpikeBenchmark` beside rows 360 and 361's,
each checked against `BigInteger` and driven to level-4 code, over 359's L2, L3 and past-L3 ladder,
at 512, 256 and 128 bits on the laptop (its 512-bit numbers double-pumped and labelled so) and 256
and 128 on the EPYC 7763 through `benchmark.yml`:

1. 359's loop 2, the `(38, 2) * (38, 2)` product with its `10^38` check, in C under both signs, G
   in its three settings over columns of small and of full-width values, and S;
2. the shortcut, `(20, 2) * (17, 2)`, in N with both `decimalWideMulLow` arms, and in C, to price
   what the shortcut saves;
3. 128 by 64, `(20, 2) * l` with `l` a `BIGINT`, in its eight-product form and in C.

### 2.2 The node

    PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
            int words, int word, Sign sign)

a node beside 360b's `WideMul`, not that node grown: 360b and 361a land `WideMul` first and own it,
and this node's sixteen-product lowering, budget weight and evaluator path differ from its four.
What the two share is the emitter's partial-product helper - the limb split with the masks and
shift counts as emitted constants, the unsigned limb product and the half split - which 361a
writes for `WideMul` and this row calls, so there is one copy of the code C2's `vpmuludq` rule
constrains. `xHi` or `yHi` is empty for a 64-bit operand, whose sign word is computed inside;
`words` is 2 for N and 4 for C, `word` the output word, rendering `pmul<words>:<word>(...)`. The
words of one product share one network: the first word a body emits computes all of them and
parks the rest in a slot keyed by the children, which its siblings load, as 361's two words do; a
budget split recomputes it per group. The reference
evaluator answers the words of the `BigInteger` product; the IR fuzzer draws it in a sequence of
its own seed over every 128-bit pattern, since the network is exact for every pattern pair and not
only for values below `10^38`; `VarkaCanonicalIr` gains its parse arm.

### 2.3 The compiler

`VarkaDecimalCompiler`'s `Multiply` arm (row 349's, with 361's case) gains, ahead of its decline
naming 362, the pairs where an operand is a lane pair or a 64-bit value meets a pair, and the
resolved scale is `s1 + s2`:

| condition | form | check |
|---|---|---|
| `p1 + p2 <= 38` | N (2 words), or 128 by 64 under N | none: dead, item 0.4 |
| `p1 + p2 >= 39`, scale kept | C (4 words), G before it | `10^38` at full width (2.4) |
| scale cut | declines naming 363 | 363's |

A widening cast under a multiply is not widened: 359's `stripWidening` and row 360's 2.6 leave
the narrower operand at its own width, as StarRocks strips the casts before its narrow product
(`READING_DECIMAL_ENGINES.md` 2, item 5), so `d18 * d38` is 128 by 64 and not 128 by 128.

### 2.4 The check at full width, and its disposal

A product that may pass `10^38` is checked on all four words before any is dropped: arrow-rs's
unchecked multiply keeps the low 128 bits, and a product near `10^61` wraps into range and passes
(`READING_ARROW_RS.md` 3, item 1). Under `TWOS` the product fits exactly where `w2` and `w3` both
equal `w1`'s sign word and 359's `gt128` pair of compares holds `(w0, w1)` within
`+-(10^38 - 1)`; under `MAGNITUDE`, where `w2 | w3` is zero and `(w0, w1)` is at most
`10^38 - 1` unsigned, before the sign goes back. The disposal is row 360c's, from row 481's node:
`GuardedRange(CondValue(ovf), 0, 0, mode)` added into both kept words, `NULL` under LEGACY and TRY
and `FAIL` under ANSI, whose declined batch the row engine raises on (row 360's plan, 2.5). LEGACY
and TRY share a kernel; ANSI has its own.

### 2.5 At 128 bits, and on aarch64

N and C are lanewise arithmetic with no mask, so the two-lane fallback that sinks the pair's
compares on x86 (`VARKA-359.md` 0, item 9) does not reach the product **[I]**; the full-width check,
the gate and the `MAGNITUDE` sign do carry masks. A condition root declines at two long lanes on
x86 by row 503's rule; a projection fuses where the spike's 128-bit column says it beats the row
path, and declines with its measured reason otherwise (`VARKA-359.md` 2.6). On aarch64 each limb
product is a scalar multiply under NEON and one `sve_mul` under SVE (row 361's plan, 0 item 7), so
C's sixteen products cost what S's eight scalar multiplies do or more; the Neoverse N2 reading is
the census cells only, `benchmark.yml` having no Arm runner.

### 2.6 Compiler, reference, cost, warm-up

`try_multiply` is the same node. The budget weighs the node by its lane calls, one weight per
word with the shared network counted once (about 120 lane calls for C as 2.1 describes it:
sixteen products, eight limb splits, 32 half splits, 32 adds, the carry pass and the assembly;
written down by `dev/varka_emit.sh` when built); the cost model gets a feature on row 352's
awaiting-refit list; the warm-up's long block gains N and C, held by `VarkaWarmupReachSuite`.

## 3. Tests and proofs

1. **The product table**, against `BigInteger`, at 2, 4 and 8 long lanes, lengths 1, 3, 37 and 64,
   both bodies: `+-(10^p - 1)` at `p = 19, 20, 30, 38` against `+-(10^q - 1)` at `q = 1, 17, 18,
   19, 38` in every sign pair; limbs of 0, 1, `2^31` and `2^32 - 1` in each position; the shortcut's
   edge `(10^19 - 1)^2` at `p1 + p2 = 38`; every null pattern.
2. **The random cross-check** of every arm (N, C under both signs, 128 by 64, each gate) against
   `BigInteger`: at the IR level over every 128-bit pattern, arrow-rs's 29 carry corners crossed
   (`READING_ARROW_RS.md` 3, item 4) and Trino's 128-bit products, `(10^38 - 1)^2` with its
   eight expected limbs among them (`READING_TRINO_DECIMAL.md` 10, item 2); at the SQL level within
   `10^38 - 1`. Named draws: `(2^64 - 1) * (2^34 - 1)` and `2^112 * 2^112` as the row asks, and a
   witness of the planted fault from each sign class of `results/VARKA-362-planted-carry.txt`.
3. **The planted fault** for row 504, under a test flag: column 1 summed as `x0 * y1 + x1 * y0` in
   one 64-bit word before its halves are taken, QuestDB's `a0 * m1 + a1 * m0`
   (`READING_QUESTDB.md` 9): refuted by the carry layer as row 506 renders it and failed by test 2.
   At 128 bits the fault is live for every sign pair, two non-negative operands included (9117,
   18211 and 9103 wrong of 500000 draws for none, one and two negative operands,
   `results/VARKA-362-planted-carry.txt`), unlike 64 bits, where row 361's plan found it never live
   for two non-negative ones; so test 2's witnesses include one of each class. The row's two named
   draws test different things: `(2^64 - 1) * (2^34 - 1)` catches the carry of column 1, and
   `2^112 * 2^112`, a single limb product, only checks that the product's top word is kept.
4. **The type rule against Spark's own**: `Multiply.resultDecimalType` over every `(p1, s1, p2,
   s2)` under both settings holds the compiler's form to 2.3's table, naming 349, 361 or 363 where
   it declines, and its counts to `results/VARKA-363-shapes.txt`. A pure function, under a second.
5. **One kernel where it should be**: `VarkaEmittedBytesSuite` holds one shape hash for a shortcut
   row under LEGACY, ANSI and TRY, and for a checked row one for LEGACY and TRY and another for
   ANSI.
6. **Named tests**: spark-rapids' opposite-sign product overflow,
   `577694938495380589068894346.7625198736 * -1258508260891400005608241690.15647`, whose
   type rounds and so declines here naming 363 (`READING_RAPIDS.md` 3, item 1), and Polars's grid,
   scales 0, 1, 6, 18, 37 and 38 cubed, against Spark's `Decimal` (`m7/READING_POLARS.md` 7), the
   kept-scale cells here and the cut ones with 363.
7. **The SMT proofs**, a section of 359's `sql/varka/proofs/decimal128.smt2` under Z3 and cvc5,
   over integers in 2.8's two layers at full width. The ring layer: with each operand the sum of
   its four limbs in `[0, 2^32)` weighted by `2^(32 i)`, the sixteen products' weighted sum is
   `Xu * Yu`, a polynomial identity; a solver that answers `unknown` on it fails the run, so the
   identity is also stated row by row, `Xu * y_j` for each limb `y_j`, which the proof file tries
   first if the whole is slow. The carry layer, linear: every limb product free in
   `[0, (2^32 - 1)^2]` and split into halves by division and remainder by `2^32`, the column sums
   and the one carry pass as emitted give the four words of the weighted sum with no column past
   `2^64`; N's two words equal the product modulo `2^128`; the `TWOS` addends, stated with
   `ite(x < 0, ~Yu, 0)`, give `X * Y` modulo `2^256`; the full-width check holds exactly when
   `|X * Y| <= 10^38 - 1`. The shortcut line: for each `(p1, p2)` the ground bound
   `(10^p1 - 1)(10^p2 - 1)` against `2^127` and `10^38 - 1`, below both up to `p1 + p2 = 38` and
   past `2^127` at 39, with Velox's `P < 38` and the row's `P <= 38` as named weaker lines; the step
   from the operands' bounds to the product's is the one nonlinear lemma, stated by sign case. The
   planted order as a `sat` witness; a 16-bit-limb version as the reduced-width cross-check only.
   The file's times stated before and after.
8. **Coverage rows**, a "DECIMAL full multiply" family: `d20 * d17s2` (the shortcut),
   `d19 * d19b` (`P = 39`, scale kept, the sharp shortcut), `d20 * l` (128 by 64, checked),
   `d38s2 * d38s2b` (checked), `d18 * d38` (the cast stripped), `try_multiply(d38s2, d38s2b)`, as
   filters now and projections after 359b's store, each naming its verification for row 490's
   check; the differential, the matrix and both fuzzers; the generated files in
   `ADDING_A_TYPE.md`'s order, no existing shape's bytes moving.

The sweeps - the random `BigInteger` cross-check of every arm at volume and the type sweep - run
by hand in the gate, as the milestone plan's section 10.3 item 5 budgets sweeps, and their times
are stated in the pull request; no CI workflow runs them. The suites' fixed tables and the proof
section run where the existing ones do.

## 4. The baseline, and predictions

**The baseline first, on the unchanged code**, in the pull request of rows 360 and 361's additions
if it has not merged, its own otherwise: `VarkaDecimalBaselineBenchmark` gains `DECIMAL(20, 2)`,
`DECIMAL(17, 2)` and `DECIMAL(38, 2)` columns beside their `BIGINT`, and the sections
`x20 * y17s2` (shortcut), `x20 * l` (128 by 64, checked) and `x38s2 * y38s2` (checked) as
projections and `x20 * y17s2 < z` as a filter, on the EPYC 7763 at 256 and 128 bits.

Predictions, registered before the spike and the build:

1. **C against S** at 256 bits on AVX2: S ahead by up to 2 times, C's 120 or so lane calls per
   four rows against S's eight scalar multiplies per row; at 512 bits on the laptop C within 1.5
   times of S either way.
2. **N against C**: N 1.5 to 2.5 times faster; the gate `HIGH` recovers most of that over columns of
   small values and costs under 10% over full-width ones.
3. **`TWOS` against `MAGNITUDE`** for the checked product: `TWOS` ahead by 1.1 to 1.4 times, the
   difference the four-word borrow.
4. **The build against the baseline** at 256 bits: the shortcut 10 to 40 times faster than the row
   path, the checked product 5 to 20 times, the row path multiplying two `BigDecimal`s under a
   `MathContext` and allocating three.
5. **At 128 bits on x86** the shortcut projection beats the row path by 3 to 10 times; the checked
   product carries masks and is measured, not predicted to win.
6. **No existing shape's bytes move**; the `option_arms` digests move with the three options.

## 5. Order, files and size

*[Added on 28 November 2026.] The order and the parts below are superseded by section 11.6; the
table of files still says where each piece lives.*

1. **The baseline addition** (4).
2. **The spike loops** (2.1), in 359's spike pull request or after it; the verdict in section 10.
3. **362a, the shortcut**: the node's two-word form (2.2), N and 128 by 64 under it, the
   compiler's first row of 2.3, the shortcut and N proofs, tests 1, 2, 4 and 5 for it, the filter
   coverage rows. Needs 359a and 361a (the partial-product helper).
4. **362b, the column sum**: the four-word form, both signs behind `decimalWideSign`, the
   full-width check and its disposal (after row 481 and 360c), the gate's options, the planted
   fault, the rest of tests 1 to 7.
5. **362c, after 359b's store**: the projections, the measurement against the baseline at both
   widths and 512 bits on the laptop, the predictions scored.

| file | what |
|---|---|
| `varka/VarkaVectorIR.java`, `varka/VarkaVectorWalk.java`, `varka/Slots.java` | `PairMul`, N, C |
| `varka/VarkaEmitOption.java`, `varka/VarkaEmitOptions.java` | the two options of 2.1 |
| `VarkaDecimalCompiler.java` (row 349's) | 2.3's table |
| `varka/VarkaEmitBudget.java`, the cost register, the warm-up | weight, feature, reach |
| `sql/varka/proofs/decimal128.smt2`, `VarkaProofFiles.java` | 3 item 7 |
| tests | product table, cross-check, type sweep, one-kernel test, named tests, coverage rows |
| benchmark | the baseline sections, the spike loops, their results files |
| generated | `coverage.json`, `docs/sql-varka.md`, `emitted_bytes.json`, `census.tsv` |

**Size: large, in four pull requests after the baseline**: the spike loops about a day beside
360 and 361's, 362a about three days, 362b about four, 362c one. Test time: the product table and
the cross-check are pure kernels of the slot table's size, seconds; the type sweep under a second;
the proof section is priced from its spiked form at VARKA-245's observed ratio in the calibration
table, under ten seconds per solver for the linear layer, the ring identity's time to be measured
first, since sixteen products is the largest polynomial the proofs have stated. It rests on 347,
348 and 349, 359 (the pair, the compares, the check, the proof file and the store), 360b and 361a
(the partial-product helper), 481 and 360c (the disposal) and 503 for the 128-bit rule.

## 6. What it unlocks in the census

None alone. Under the milestone plan's 2.8 and 359's answered question 2 (a), `*` and
`try_multiply` count only when they fuse at every precision pair to 38, which needs 361's widening
product, this row's and 363's cut shapes; the two pairs count with the last of the three.

## 7. Out of this row, and declines that stay

Out: a cut scale (363); two 64-bit-valued operands (361); the pair's load and store (359, 157); a
truncated product that skips low columns, which would need its own error bound since nothing
cancels (`READING_M8_PAPERS.md` 2); decimal division (out of the milestone).

Declines that stay, each naming its row: a cut scale (363), a decimal in an int-driven kernel, a
negative scale (2.8), and at two long lanes on x86 a condition root (503) and any projection the
measurement shows losing there.

## 8. Open points for the lead

All three answered by the lead on 30 October 2026 and folded in above: the compiler uses the sharp
shortcut `p1 + p2 <= 38`, recorded as a departure from the row's text (0, "What differs"); row 362's
text has no "two negative operands" clause, so it needs no amendment, and test 3 states that the
planted fault is live for every sign pair and what each named draw tests; and the pair products are
a node of their own, `PairMul`, sharing 361a's partial-product helper rather than growing 360b's
`WideMul` (2.2).

## 9. Done when

Row 362's text holds, with the corrections above: the spike's verdict is committed per width
before the build; the product fuses for every precision pair whose result scale Spark keeps, in
every mode, with one kernel for the shortcut and the full-width check nulling through row 481's
mode and declining under ANSI, or carries its measured reason to decline; the cut shapes decline
naming 363; the ring identity and the carry network proven by SMT over integers at full width in
`decimal128.smt2` under both solvers, the shortcut line stating Velox's, the row's and the sharp
bound, a reduced width as a cross-check only; arrow-rs's carry corners, Trino's products and a
random `BigInteger` cross-check of every arm as tests; rapids' and Polars's named tests; the
planted fault refuted by the proof and failed by the cross-check with a witness of each sign
class; the measurement against the baseline committed at both widths with its predictions scored;
and the PR build and the option matrix pass.

## 10. Outcome

### 10.1 Step 1, the baseline addition (20 November 2026)

Built on branch `varka-362-decimal-multiply-256` from master at `0b8be5a33e4` and brought to
master `a5c8d1f0972` on 27 November 2026 as branch `varka-362-363-baseline`, with row 363's
sections (`VARKA-363.md` 10), after row 350's casts had joined the baseline: a pull request of
its own, since rows 360 and 361's additions merged in #1460. `VarkaDecimalBaselineBenchmark` gains
eight sections, four shapes at both null densities, after every existing one so that no committed
section's values move:

| section | result type | class of 2.3 |
|---|---|---|
| `x20 * y17s2` as a value | `DECIMAL(38, 4)`, uncapped | the shortcut |
| `w20 * l` as a value, `l` the `BIGINT` | `DECIMAL(38, 2)`, capped, scale kept | 128 by 64, checked |
| `x38s2 * w38s2` as a value | `DECIMAL(38, 4)`, capped, scale kept | checked |
| `x20 * y17s2 < z20` as a filter | compares at `DECIMAL(38, 4)` | the shortcut |

Every section is `NONE`: no lowering computes a product past a long, and of the filter only the
null tests Spark infers would fuse, which VARKA-598 leaves on the row path. The three new columns
come after `l16`, the last column of row 350's casts: `y17s2`, a `DECIMAL(17, 2)`, and `w20` and `w38s2`, a `DECIMAL(20, 2)` and a
`DECIMAL(38, 2)` with narrower integer parts than `x20` and `x38s2` (the decisions below). The
queries suite pins the new columns' types, the sections' result types, the filter's comparison
type and the product's freedom from nulls. The runner results at 256 and 128 bits are owed: this
window is local only, so the two dispatches of `benchmark.yml` the class's javadoc names are left
to the next CI window.

### 10.2 Step 1, the runner's readings (27 November 2026)

The step merged as #1793 on 27 November 2026. The class's two runner files,
`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and
`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`, were replaced on 27
November 2026 from `benchmark.yml` runs 46057445085 (256 bits, no `MaxVectorSize`) and 46057448792
(`-XX:MaxVectorSize=16`) of vecbricks/varka. Both ran at master `e103a4c548a`, dispatched with
`pr=1793`, so they measured `refs/pull/1793/head`, `6d1f14ae33a`, each on an AMD EPYC 7763 by its
provenance and by the job's probe. Best times in ms, Spark's row path / varka on, without nulls and
then at one row in ten null:

| section | 256 bits | 128 bits |
|---|---|---|
| `x20 * y17s2` as a value | 744 / 755, 665 / 667 | 749 / 744, 658 / 661 |
| `w20 * l` as a value | 723 / 723, 651 / 636 | 709 / 705, 639 / 644 |
| `x38s2 * w38s2` as a value | 999 / 1002, 886 / 883 | 995 / 1008, 892 / 889 |
| `x20 * y17s2 < z20` as a filter | 1208 / 1211, 1013 / 1005 | 1191 / 1195, 999 / 1005 |

Every section prints 1.0X at both widths. The arms plan alike, so they tie: 0.99x to 1.02x by best
time at 256 bits and 0.99x to 1.01x at 128 bits. None of section 4's predictions is scored, since
each is about the spike or the build; these are the row-path times its predictions 4 and 5 are read
against when 362a lands. The baseline step is complete. The spike (step 2) and the kernels, 362a to
362c, are not built.

### 10.3 362a1: the pair product's node

Part 362a1 added `PairMul`, form N: the low 128 bits of the product of two pairs, word 0 or word 1,
over four long-lane operand words, with `rightLong` for a pair by a long. It is a composite like
`WideMul`: `VarkaDecimalLowering.lower(PairMul)` builds the `productWord` network over the low words
and, for word 1, the two cross terms `(hi + (lo >>> 63)) * other`, and a word is null where any of
its four operand words is, a child the word does not read being ANDed with zero and ORed in. No SQL
shape fuses through it yet; no generated file moved. The commands of 13.3, in the order run:

1. `catalyst/Test/compile`, the null rule's loop left out: `[success]`.
2. `catalyst/testOnly *VarkaPairMulSuite`, loop left out: Total 4, Failed 1, in the null test
   alone, "word 0, null in column 1 (output validity pre-filled 0x00): validity of output 0 row 0
   differs": a kernel that answered a value where the node says null. With the loop added: Total 4,
   Passed 4 (the emitter keeps `x & 0`, as 13.4 asked).
3. The registry and node-walking suites (`VarkaNodePropsSuite`, `VarkaLaneTypeSuite`,
   `VarkaIrFuzzSuite`, `VarkaWithChildrenSuite`, `VarkaSmtNodesSuite`, `VarkaEmitCostSuite`,
   `VarkaEmitterBudgetSuite`, `VarkaRangeAnalysisSuite`, `VarkaReproductionSuite`,
   `VarkaVectorIRSharingSuite`, `VarkaFuzzTypesSuite`, `VarkaWideMulSuite`): Total 194, Passed 194,
   Canceled 2 (the two opt-in tests).
4. `dev/varka_push_check.py`: R1 names no registry missing the node; its suites passed.
5. `dev/varka_regen_generated.sh --all`: `varka regen: done`; `coverage.json`, `emitted_bytes.json`,
   `width_audit.json`, the census and the proof files did not move.
6. The second planted check, on a copy of the lowering with the `yHi` cross term dropped: "form N's
   two words are the product modulo 2^128, a pair by a pair" fails with "lowered word 1 at 1 *
   18446744073709551616 ==> expected: <1> but was: <0>"; the file was copied back.

### 10.4 362b1: form C's column sum

Part 362b1 gave `PairMul` its `words = 4`, form C (`VARKA-362.md` 11.4.3): the exact 256-bit
product of two pairs by the column sum of the operands' sixteen 32-bit limb products. Each limb
product's low half goes to column `i + j` and its high half to column `i + j + 1`; the signs fold
into the upper columns as the two's complement correction `~v + 1` masked by the other operand's
sign word, or as the 192-bit sign extension of X for a long right; one carry pass runs low to high;
and each word is the low halves of two columns. No column passes `2^36`, so none wraps.
`VarkaDecimalLowering.columnSum` builds it and `lower(PairMul)` keeps part 362a1's null rule over
all four operand words: a word the graph does not reach is ANDed with zero and ORed in, so form C's
word 0, which reads neither high word, is null where either is (and under a long right, word 1's
`yHi` too). `PlantedFault.COLUMN_ONE_ONE_WORD`
sums column 1's two products in one word before their halves, QuestDB's defect, and
`results/VARKA-362-planted-carry.txt`'s first witness of each sign class catches it. The reference
evaluates form C's four words, the canonical parser reads `pmul4`, and the wide products' grammar
draws form C under the long lane's cap of 64. No SQL shape fuses through it yet: the checked
product is part 362b2's. The commands, in order:

1. `catalyst/Test/compile`: `[success]`.
2. `catalyst/testOnly *VarkaPairMulSuite`: `Passed: Total 9`, after a first compile error in the
   suite (a loop variable read from a lambda), fixed. The five new tests are form C's four words
   over the existing 20000 patterns and a long right, `(10^38 - 1)^2`'s eight limbs, the carry
   corners and Trino's products, the planted column, and the heights (form C's top word 22 by the
   analysis's count, past the cap of 16; form N's high word 10). The null test also emits form C's
   shallowest and deepest words.
3. The registry and node-walking suites (part 362a1's list plus `VarkaDecimalPairSuite`):
   `Passed: Total 237, Failed 0, Errors 0, Passed 237, Canceled 2` (the two opt-in tests).
4. `catalyst/testOnly *VarkaDecimalArithmeticSuite`: `Passed: Total 12`; the other decimal suite
   of this row, `VarkaDecimalProductSuite`, is part 362a2's and is not on master.
5. `dev/varka_regen_generated.sh --all`: `varka regen: done`; `coverage.json`,
   `emitted_bytes.json`, `width_audit.json`, the census and the proof files did not move, since no
   SQL shape draws form C yet.

### 10.5 362a2: the shortcut product in the compiler

Part 362a2 fused the shortcut, form N (`VARKA-362.md` 11.4.2), into the compiler.
`VarkaDecimalCompiler` gains `ProductForm` with its `of` in 11.4.1's order (the cut test before
the widening test), `pairShortcut`, `pairProduct`, `productWords` and `signExtension`, the `pair`
arm ahead of its default, the per-form `productReason` (the column sum's "row 362's column sum"
and row 363's cut text), and the shortcut in `wideReason` and `wideArithmeticBelow`; a product as
an output is `InterleaveDecimal`'s store. A product whose scale Spark keeps and whose operands'
digits sum to 38 or fewer fuses under a comparison and as a projection, in LEGACY, ANSI and TRY,
and declines at two long lanes with `TWO_LANE_WIDE_REASON`. The two coverage families "DECIMAL
full multiply" (four predicate rows) and "DECIMAL full multiply values" (one projection) document
it; the census's `*` and `try_multiply` notes name the shortcut, `dec^` already in their types
cells. The baseline's two shortcut sections move from `Fusion.NONE` to `fusedFilter`; the queries
suite's VARKA-598 and VARKA-601 tests read the column-sum product instead, since the shortcut no
longer declines. The shortcut's four predicate rows measure 14 chain levels (14 compiles, 13
declines) and its projection 11, all within the 128-bit cap of 16, so no matrix skip was
declared. The commands, in order:

1. `catalyst/Test/compile`: `[success]`.
2. `VarkaDecimalProductFormSuite` (2 tests), `VarkaDecimalProductSuite` (6),
   `VarkaDecimalArithmeticSuite` (12), `VarkaDecimalPairSuite` (42),
   `VarkaExpressionCompilerSuite` (6), `VarkaCoverageSuite` (17, one opt-in canceled) and
   `VarkaWarmupReachSuite` (5): all pass. The pair suite first failed its two-lane test, which
   passed a `CondValue` root the plan does not refuse, and the queries suite first failed its
   NULL_TESTS witness, a filter of column null tests that now fuses whole; both were fixed in the
   tests.
3. The registry and node-walking suites (`VarkaNodePropsSuite` through `VarkaPairMulSuite`):
   `Tests: succeeded 147, failed 0, canceled 2` (the two opt-in tests).
4. `sql/testOnly *VarkaDecimalBaselineQueriesSuite *VarkaDifferentialHarnessSuite`: 13 and 74
   pass.
5. `dev/varka_regen_generated.sh --all`: `varka regen: done`; `coverage.json` gains the five rows,
   `docs/sql-varka.md` the two families, `emitted_bytes.json` the five shapes and the option
   arms' digests, `width_audit.json` the five rows, and `results/VARKA-612-refused.txt` the
   projection as its 617th value row; the census's two notes move.
6. `dev/varka_emit.sh "x * y" --columns x:dec20s2,y:dec17s2`: `FusedOutput(0)`;
   `python3 dev/varka_census.py --check`: nothing.

The review found one gap outside this part's files: `VarkaDecimalLowering.sharedWords` pairs
only `WideMul`, so under `cse=false` form N's two `PairMul` words emit their limb network twice
instead of sharing it (the default `cse=true` dedups equal nodes). The fix is a `PairMul` arm of
`collectProducts`; `VarkaDecimalLowering` is part 362a1's file and not this part's, so the gap
is recorded here for a follow-up row rather than changed.

### 10.6 362a3: the shortcut's proof layer

Part 362a3 added `decimal128.smt2`'s shortcut layer, copied from the branch
`varka-362a-shortcut` (`4ca896e0295`) with nothing else of its file: `VarkaProofFiles` gains
`decimal128Shortcut`, its Javadoc and body (119 lines on the branch, 122 lines re-pointed, 143
after the review's fix), and its call after `decimal128Check` in `decimal128()`. Two
re-pointings: the Javadoc names `PairMul`'s form N and the lowering that builds it (11.4.2), and
the SMT comment says the same. The `decimal128.smt2` entry in `sql/varka/proofs/README.md` gains
the layer's sentence. The commands, in order:

1. Before: `dev/varka_prove.sh --solver both sql/varka/proofs/decimal128.smt2`: 283 checks,
   z3 1.87 s and cvc5 1.21 s, both `holds`.
2. `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`: rewrote
   `decimal128.smt2`.
3. After: the same prove line: 336 checks, z3 2.64 s and cvc5 2.02 s, both `holds` (the laptop
   was loaded by other agents, about 15 of 24 cores).
4. `build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`: `[success]`.

The fifty-three checks added are the four steps' claims (the pair's split, its high part modulo
`2^64`, the ring identity, and the words modulo `2^128` with each wrap a named quotient), the
dropped cross term's `sat` witness, the congruence in `[-2^127, 2^127)` and its sharpness at
`2^127`, the bound by sign case, the bounds at `p1 + p2` = 36, 37, 38 and 39 - Velox's `P < 38`,
the row's `P <= 38`, the sharp `P <= 39`, and one digit past it - and the review round's ground
checks: `10^38 - 1` below `2^127`, and every partition at each `p1 + p2 <= 38` with its bound at
most `10^38 - 1`. No check answered `unknown` or took over 60 s, so none moves to part 362b3's
January text.

The review found the copied bound lines covered only the balanced partition at sums 36 to 38
and never the constant `10^38 - 1 < 2^127`, which the exactness chain needs; the fix adds the
ground checks above. It also found the SMT comment's "digits are at most 38" and the congruence
message's "below 2^127 in magnitude" misstating their claims, both reworded. The other nits are
wording only and stay as the branch wrote them: the SMT messages' `P <= 39` names the result
precision, whose `p1 + p2` is 38 (the Javadoc now spells the digit sum as `p1 + p2 = 39`), and
the README's "past `2^127` at 39" is the brief's verbatim sentence.

### 10.7 362b2: the checked product in the compiler

Part 362b2 fused form C and its check (`VARKA-362.md` 11.4.3 and 11.4.4) into the compiler:
`VarkaDecimalCompiler` gains `pairChecked` and `checkedProduct`, the operands' pairs with a 64-bit
one on the right by the shortcut's own lines, the four `PairMul` words at `words = 4`, and the
guard `upper | outside` through the existing `outside38` and `guardedPair` with
`decimalOverflow(m.evalMode())` - LEGACY and TRY null the lane, ANSI declines the batch. The pair
switch gains the form's arm; `wideReason`, `wideArithmeticBelow` and `valid` treat the checked
product as the pair it is, so a null test, `coalesce` or pick over it declines to the row engine.
The plant the part exists for - `upper` dropped from the guard, arrow-rs's defect - is caught by
the wrapped-product witness, whose low 128 bits fall inside `10^38 - 1`: it answered `1` where
Spark answers null until the guard was restored.

The eight tests in `VarkaDecimalProductSuite` (`maxChainDepth(64)`, the method budget and `cse`
pinned through `VarkaDecimalPairSuite.DEEP`) cover the bound `(10^19 - 1) * (10^19 + 1)` and one
past it, the witness, `DECIMAL(20, 2) * BIGINT` at the long's extremes, Polars's grid in its
six kept-scale cells, the mode's two shapes, 5,000 in-range seeded draws in the three modes, the
16-level cap and the two-lane refusals. 362a2's test (6) line became the value check the fix
round names, as did the two other suites' column-sum decline assertions.

Measured chain depths: the 128 by 128 product and both 128 by 64 forms are 28 levels each
(maxChainDepth measured: compiles at 28, declines at 27) - not the model's 29 and 30. The
128-bit long lane's cap is 16, so
the four coverage rows (`d38 * d38b`, `d20 * l`, `try_multiply(d38, d38b)` and `d18 * d38`, all
values; `d20` is a column the table gains, since a 19-digit pair times any BIGINT cannot pass the
bound) and the baseline's
two checked sections decline at two long lanes; the former are declared on `isa=w128` and
`isa=arm` in `sql/varka/matrix/skips.tsv`, the latter's test too. At 256 bits and wider they fuse.
The cap's own words, `chain deeper than MAX_CHAIN_DEPTH=16`, are `Analysis.analyzeRoot`'s and
surface when the emitter runs; the compiler's recorded decline is `exceeds the emitter's fused
budget`, so test (7) pins the text at the emitter and the decline at the compiler.

The sql harness needed three consequences, none an assertion weakened: `VarkaGuardSpecs` lowers
the roots it reads a guard's liveness from (a guard above a lowered composite is a new node, and
without this its verdict never rose past `may` on an outside batch); `VarkaAnsiForm`'s declined
list names the checked product under a COALESCE and the right side of a false AND, and its
raising-rows table names `d38 * d38b` for `NUMERIC_VALUE_OUT_OF_RANGE`; and `VarkaDomains`' edges
fixture gains a row with both bigints zero, so a checked product has a row inside its bound.
`VarkaCoverageHarnessSuite` passes all 3,162 of its tests.

The option matrix's configurations found two test-side consequences, both pinned rather than
weakened: `wideArithmeticReasons` compares the two operand orders' decline under `DEEP`, since
with `cse=false` the two orders' methods differ by a few bytes, which the reason records; and
`VarkaCoverageDifferentialSuite`'s raised-condition rows are `PinsDefaults`, since under
`cse=false` or `methodByteBudget=0` the checked product's body is over the budget and the plan
keeps no Varka node - the configuration decides, not the error and its schema.
`VarkaSparkFuzzSuite`'s column count moves to 36 with `d20`. One Build failure is not this part's:
`VarkaMaskOfWordSuite`'s matrix scan meets a second known cap - with `methodByteBudget=0` the
analysis refuses more than `MAX_FUSED_NODES=64` ops with an `IllegalArgumentException`, and the
scan's catch, which 360c2 added for `MAX_CHAIN_DEPTH=`, does not accept it; the scan is that
part's file, and its fix is one clause beside the chain cap.

### 10.8 362b3: form C's proof layers (built early, 9 December 2026)

Part 362b3 added form C's proof layers to `decimal128.smt2`, rendered from `VarkaProofFiles`:
`decimal128FormC` and its seven layer methods (`decimal128FormCRing`, `decimal128FormCCarry`,
`decimal128FormCFolds`, `decimal128FormCComposition`, `decimal128FormCCheck`,
`decimal128FormCPlant`, `decimal128FormCGrounds`), called after `decimal128Check` in
`decimal128()`. They prove the four-limb pair network of `columnSum` (`PairMul` with
`words = 4`, not right-long). The direct statement - the four words are `X * Y` modulo `2^256`,
over the sixteen limb products, the fold terms and the carries - does not decide: Z3 answered
`unknown` at the 60 s per-check limit (61.07 s) and cvc5 at 60.32 s, so a free cut does not
rescue it (timings in `results/VARKA-362-362b3-proofs.txt`). The part states the plan's own
layers - the carry and folds linear in the products' named low and high halves, the ring one
polynomial identity - and composes them by the human proof (11.4.3): ring, carry and fold
algebra give the words; the congruence lemma turns the words into the product; the check reads
the words alone. The 29 checks hold under both solvers, none over 0.03 s:

| group | checks | Z3 | cvc5 |
| :--- | ---: | ---: | ---: |
| ring | 5 | 0.01 s | 0.01 s |
| carry | 2 | 0.01 s | 0.02 s |
| fold embed | 1 | 0.01 s | 0.02 s |
| fold algebra | 2 | 0.03 s | 0.02 s |
| check + 8 grounds | 9 | 0.02 s | 0.03 s |
| plant + control | 2 | 0.01 s | 0.01 s |
| composition | 2 | 0.01 s | 0.03 s |
| product grounds | 6 | 0.01 s | 0.01 s |

The plant, `PlantedFault.COLUMN_ONE_ONE_WORD` at the plan's witness `(2^64 - 1)(2^34 - 1)`, is
the concrete claim the linear cut makes decidable: the planted words' value is
`237684487524346268689742430209`, the product is `316912650038610606283286380545`, so the
planted words differ from the product (`sat`, 0.01 s under each solver) while the unplanted
network at the same operands is the product (the control, `unsat`, 0.01 s). The same plant
stated with `mod` and `div` leaves cvc5 `unknown` at 60 s; the linear halves form decides in
0.01 s, so the `mod`/`div` form is not used.

The layers cover the four-limb pair only. The checked product also builds form C with a long
right (`rightLong`, the 128 by 64 shape of `d20 * l` in 10.7), whose folds sit on different
columns (`nxl` on 2 and 3, `top` on 6 and 7, `VarkaDecimalLowering` lines 428 to 438); no layer
here states it, so the long-right column sum is not covered and its proof is open. The
`UNSIGNED` sign arm is built by the tests, not the compiler, and is equally not covered. A
follow-up row owes both.

The product grounds compare the generator's own model with the product as constants: a ground
fails if the words' value or the top carry disagrees, so it catches the generator's model
contradicting itself, while the network's form is stated by the symbolic layers above. Two of
the five cases, `-1 * (B + 1)` and `1 * (-B - 1)`, swap which operand is negative; the network
is symmetric, so their constant assertions coincide.

The commands, in order:

1. Before: `dev/varka_prove.sh --solver both sql/varka/proofs/decimal128.smt2`: 336 checks,
   z3 1.47 s and cvc5 0.91 s, both `holds`.
2. `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`: rewrote
   `decimal128.smt2`.
3. After: the same prove line: 365 checks, z3 1.54 s and cvc5 1.09 s, both `holds`.
4. `build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`: `[success]`, 1 test.

A check-by-check comparison of the rendered form C section against the night spike's files
caught one transcription error before the final numbers: the planted sum added the wrapped
64-bit low half to column 1 whole instead of splitting it into its two 32-bit halves at columns
1 and 2. The fix corrected the planted value above. The eight check groups, split into eight
files, and their times were measured by splitting the rendered section, each file run under both
solvers.

### 10.9 362c: the measurement and the close (10 December 2026)

Part 362c adds no code. The row's eight sections in the class's two runner files still hold the
reading of 27 November 2026 (10.2), taken before any product fused, and time the row path on
both arms; the 256-bit file's other sections were spliced by rows 350 and 360, and the
128-bit file's by rows 350, 360 and 361, and none of them is this row's. The parts that fuse
those shapes are on master (362a2, 10.5; 362b2, 10.7), so the class was measured again, at
the branch's base at dispatch. The dispatches were `benchmark.yml` with
`class=VarkaDecimalBaselineBenchmark`, `jdk=25` and `expected-cpu="AMD EPYC 7763"`: run
48634727630 at 256 bits, at master `48f9cb690b4`, and run 48641574855 with
`-XX:MaxVectorSize=16`, at master `4e98ec95763`, since master advanced during the reads by
#2086, whose delta is results and plan text only and no source. The branch's own commits, on
top of `4e98ec95763`, change this plan text and the two results files with their provenance
sidecars. Both runs landed on an AMD
EPYC 7763 by the job's probe, and their provenance files record
`inputs: jdk=25 scala=2.13 num-splits=1 extra-java-options=<none>` and the same with
`-XX:MaxVectorSize=16`. Three 128-bit dispatches before 48641574855 are left out and named,
each failed at the probe: run 48634742773 drew an Intel Xeon 6975P-C, run 48637831908 an AMD
EPYC 9V45, and run 48639738405 an AMD EPYC 9V74, each on the line "CPU mismatch! Expected 'AMD
EPYC 7763' but got ...". The class's `requireBaseline` check pins each section's fusion class
before it is timed, so the green 256-bit run is also the assertion that the four shapes plan
whole there, and the green 128-bit run that they decline to the row path. The sections are
spliced with `dev/varka_bench_sections.py`, so every section another row measured keeps the
number its own part committed.

**The reading.** Best time (ms), Spark's row path / varka on, at both densities; the ratio
divides the two displayed best times, as 10.2's table does. From the two runner files,
`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and its `-128bit` companion:

| section | 256 bits, no nulls | 256 bits, one in ten null | 128 bits, no nulls | 128 bits, one in ten null |
|---|---|---|---|---|
| `x20 * y17s2` as a value (shortcut) | 815 / 25 (32.6x) | 708 / 30 (23.6x) | 726 / 735 (0.99x) | 643 / 652 (0.99x) |
| `w20 * l` as a value (checked) | 744 / 34 (21.9x) | 663 / 40 (16.6x) | 714 / 700 (1.02x) | 639 / 639 (1.00x) |
| `x38s2 * w38s2` as a value (checked) | 1049 / 40 (26.2x) | 939 / 46 (20.4x) | 979 / 989 (0.99x) | 886 / 888 (1.00x) |
| `x20 * y17s2 < z20` as a filter | 1247 / 103 (12.1x) | 1045 / 84 (12.4x) | 1208 / 1221 (0.99x) | 1018 / 1009 (1.01x) |

At 256 bits every section of this row reads faster than the row path: the shortcut projection
23.6 to 32.6 times, the checked products 16.6 to 26.2, the filter 12.1 to 12.4, so the part
sheet's decision rule holds. At 128 bits every section ties, 0.99x to 1.02x, which
is expected by design and not a regression: at two long lanes on x86 every arm of this row
declines (11.3 decision 8), and both arms time the row engine.

**The predictions, scored.** One line each, by number; "run" names the run whose file supplies
the reading, and a prediction with no run says why. Predictions 1 and 3 are scored from the
committed spike reading, and 2's arms were decided in 11.3.

| # | prediction | reading | verdict |
|---|---|---|---|
| 1 | C against S: S ahead by up to 2 times at 256 bits; C within 1.5 times of S either way at 512 on the laptop | run 48169336724 (`VarkaDecimalPairSpikeBenchmark-jdk25-runner-epyc7763-results.txt`): C 5.3 to 5.6 ns a row against S 7.1 to 10.9, C ahead 1.3 to 2.0 times; the laptop's 512-bit run (`VarkaDecimalPairSpikeBenchmark-jdk25-laptop-results.txt`): C 34 to 44 against S 55 to 94, 1.6 to 2.4 times faster | **missed as written** in both halves: C is ahead at 256, not behind, and more than 1.5 times ahead at 512 |
| 2 | N 1.5 to 2.5 times faster than C; the gate HIGH recovers most of it and costs under 10% on full-width columns | no run: N and C serve disjoint type pairs (the check is dead for N, live for C), so no section can pair them; the gate is not built (11.3 decisions 4 and 6) | **held in part**: N is the built shortcut form and C the checked one; the ratio was never measured and the gate's clauses are void |
| 3 | `TWOS` 1.1 to 1.4 times ahead of `MAGNITUDE` | run 48169336724 times C under `TWOS` alone; `MAGNITUDE` is not built, its 1.1 to 1.4 lying inside the 1.3 tie rule on a kernel fifty times under the row path (11.3 decision 5) | **held in part**: `TWOS` is the single built sign form; the ratio is unmeasured and the arm moved to m10 |
| 4 | at 256 bits the shortcut 10 to 40 times faster than the row path, the checked product 5 to 20 | run 48634727630: the shortcut projection 23.6x and 32.6x, its filter 12.1x and 12.4x, the checked products 16.6x, 20.4x, 21.9x and 26.2x | **held in part**: the shortcut is inside its band; the checked product is under-predicted at the top, above 20x in three of its four cells |
| 5 | at 128 bits the shortcut projection beats the row path by 3 to 10 times; the checked product is measured, not predicted to win | run 48641574855: the shortcut projection 0.99x in both density cells, the checked products 0.99x to 1.02x | **missed as written**: the shortcut does not beat the row path there, since every arm of the row declines at two long lanes (11.3 decision 8); the checked product's measured half ties |
| 6 | no existing shape's bytes move; the `option_arms` digests move with the three options | 10.5 and 10.7: `emitted_bytes.json` gains the shapes and moves the option arms' digests, and no existing shape's stored value moves; no emit option was added | **held in part**: the first half holds; the digests moved with the added shapes, not with three options, none of which was added (11.3 decisions 6 and 9) |

**Row 362's state.** The measurement is committed at both widths with every prediction scored,
so section 9's measurement clause holds, and row 362 opens **Done** in `PLAN.md`; this section
holds the reading and the scores, the row the state. Part 362b3 was built early (10.8): its
four-limb pair network's ring, carry, folds, check and plant layers hold under both solvers,
while the long-right (128 by 64) column sum's proof and the `UNSIGNED` sign arm are still open
and are a follow-up row's; by the owner's decision E1 of 28 November 2026 the proof part does
not gate this row. The pull request's Build and option matrix are the last of the done-when's
clauses and gate the merge, not this record.

## Decisions taken while the owner was away (20 November 2026)

1. **The checked sections read narrower columns than section 4 names.** Section 4 names
   `x20 * l` and `x38s2 * y38s2`, but over the table's columns both products overflow their
   types: `x20`'s integer parts reach `5 * 10^17` and `l` reaches `2^63`, past the 36 integer
   digits of `DECIMAL(38, 2)`, and `x38s2 * y38s2` reaches `25 * 10^34`, past the 34 of
   `DECIMAL(38, 4)`. An overflow raises under ANSI and stops the timed run, and the baseline's rule
   is that no section's value overflows. So the sections read two new columns, `w20` with integer
   parts to `10^17` and `w38s2` with integer parts below `2 * 10^16`, which keep every product
   inside its type (the bounds are in `PRODUCT_COLUMNS`'s javadoc), rather than narrowing `x20` or
   `x38s2`, whose values earlier sections' committed results were timed over. What the checked
   product costs does not depend on its values in forms N and C; only the gate G does, and the
   spike, not the baseline, measures it over small and full-width columns.
2. **The filter compares with `z20`**, the existing `DECIMAL(20, 2)` column, which coercion casts
   to the product's `DECIMAL(38, 4)`, as row 360's `x20 + y20 < z20` does, rather than adding a
   `z` of the product's type.

## 11. The build plan for what is left (28 November 2026)

*[Added on 28 November 2026. Sections 0 to 10 above are the record and stay word for word; where
this section and they differ, this section holds. Code facts were read on master `6dafb8bd2f6`;
the unmerged branches were read with `git show` and `git diff`, nothing was built or run but
Python. The checks named "the model" are `/home/max/varka-ops/m8-row-plans/scratch-362/model.py`
and `verify362.py`; a builder does not need them, their results are quoted here.]*

### 11.1 What exists, and what does not

On master (each line is a command and what it prints):

| fact | command, from the repository root | prints |
|---|---|---|
| no product node, no lowering file | `grep -rl -e PairMul -e WideMul -e WordConst -e VarkaDecimalLowering sql/catalyst/src sql/core/src` | nothing |
| the products decline naming this row | `grep -c 'rows 362 and 363' sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaDecimalCompiler.java` | `1` |
| the baseline's eight sections | `grep -cF -e 'x * y as a value, y a DECIMAL(17, 2)' -e 'w * l as a value' -e 'DECIMAL(38, 2) x * w' -e 'x * y < z filter, y a DECIMAL(17, 2)' sql/core/benchmarks/VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` | `16` (two lines a section) |
| the pair's store takes every pair form | `grep -c 'new InterleaveDecimal(p.lo(), p.hi())' sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaDecimalCompiler.java` | `1` |
| the two-lane refusal of a pair output | `grep -c 'TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON' sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaKernelPlan.java` | `2` |
| 359's spike ran loops 5, 6 and 7 on the runner | `grep -cF '5. x * y into 256 bits' sql/catalyst/benchmarks/VarkaDecimalPairSpikeBenchmark-jdk25-runner-epyc7763-results.txt` | `6` |

Steps 1 (the baseline, #1793) and its readings (#1797) are done, sections 10.1 and 10.2. Nothing
else of the row is on master. The local branches of `/home/max/proj/vecbricks-varka`, all cut
from master `767dcddce50` of 20 November 2026 and 537 commits behind today's master, so none
merges (row 489's node descriptor, #1692 to #1696, replaced the switches they edit):

| branch | holds | against master | a part starts from it |
|---|---|---|---|
| `varka-362-decimal-multiply-256`, `-256-r` | the baseline sections, first cut and rebased | merged as #1793 in a later form | no: dead |
| `varka-362-363-baseline` | the baseline as merged, with row 363's sections | merged (#1793) | no: done |
| `varka-362-spike` | spike loops 5, 11, 12, 13 (644 counted lines), never run, four review findings open | behind, not merged | no: not landed, 11.3 decision 1 |
| `varka-362a-shortcut` | the shortcut from `WideMul` and two long multiplies, `ProductForm`, two suites, the shortcut proof layer, four coverage rows | behind, not merged | yes: parts 362a2 and 362a3 copy its compiler arm, suites and proof renderer |
| `varka-362a2-pairmul` | the same product under a `PairMul` node, form N, in every registry | behind, not merged | yes: part 362a1 re-ports its node onto `props()` |
| `varka-362b-column-sum` | form C in the lowering, `VarkaPairMulSuite`, the planted column 1 | behind, not merged | yes: part 362b1 copies its `columnSum` and suite |

The branches' own record of 20 November 2026 (their sections 10.2 to 10.5 and thirteen decisions)
is not on master. A part that lands a branch's code brings that branch's paragraphs of
`VARKA-362.md` section 10 with it, read with
`git -C /home/max/proj/vecbricks-varka show varka-362b-column-sum:sql/varka/plans/m8/VARKA-362.md`.

### 11.2 What in sections 0 to 10 is stale or wrong today

1. **0 item 11 and 2.1, "it has not run".** 359's spike ran on the EPYC 7763 at both widths
   (#1250) and on the laptop and the Arm runner (`VARKA-359.md` 10.1). Its loop 5 is this row's
   form C under `TWOS`, its loop 6 the product's `10^38` check. 11.3 reads the decisions from it.
2. **2.3, 3 item 8 and 5 item 5, "as filters now and projections after 359b's store".** The store
   merged (#1610, #1710): `VarkaDecimalCompiler.output` stores every form `pair` builds. Each
   part's shapes are outputs the day it lands, so 362c is a measurement only.
3. **2.2 and 5, "361a's partial-product helper".** The helper is row 360's, not 361a's: row
   360b's `WideMul` takes two variable operands and its lowering is the whole signed 64 by 64
   network, `VarkaDecimalLowering.productWord` in `VARKA-360.md`'s cut. Form N calls it for its
   low words, and form C has its own sixteen products (section 10.3 of the branch's record).
   11.5 lists what this row needs by name.
4. **2.4, "the disposal is row 360c's".** Row 481's `GuardedRange` has its `NULL` mode on master
   (#1176). This row builds its own guard (11.4.4) and waits on no part of row 360c.
5. **2.5, "the two-lane fallback does not reach the product".** It does: every pair's load is a
   two-vector `rearrange`, which C2 does not lower at two long lanes on x86, and the spike's
   product reads 142.9 ns a row there against 5.4 at 256 bits (the two runner files). 11.3
   decision 8.
6. **2.6 and 10.5 of the branch, the height.** The cap is an option now (`maxChainDepth`, rows
   620 and 629), 16 on the long lane today; row 697 (#1798, merged as `2a503c6da45`) makes it 64 for a tree of the
   long lane alone at 256 bits and wider. Form C's top word is 22 levels and the checked product
   30 (11.4.5), so parts 362b2 on need row 697 merged; nothing else in the row does.
7. **6, "None alone".** The census has a mark for a cell fused in part, `dec^`. Part 362a2 sets
   it on `*` and `try_multiply`; 11.7.
8. **The row's note in `PLAN.md`**, "362a after 361a's partial-product helper": read item 3.

### 11.3 The decisions, each with its evidence

1. **The spike of step 2 is closed, and its loops are not landed.** What it was to decide is
   decided below from committed readings or from counts, and `varka-362-spike` carries four
   unfixed findings (its gate arms time the wrong thing, `decimal-chain.md` section 2). The
   readings used, AMD EPYC 7763, ns a row, in L2 to past L3
   (`sql/catalyst/benchmarks/VarkaDecimalPairSpikeBenchmark-jdk25-runner-epyc7763-results.txt`
   as committed at `9c9f6ef5895`):
   form C under `TWOS` 5.4 to 5.6 against the scalar loop's 7.1 to 10.9, and the product's check
   0.8 to 1.0 against 2.1 to 6.2. Spark's row path pays 499.7 ns a row for
   `DECIMAL(38, 2) x * w as a value` and 372.1 for `DECIMAL(20, 2) x * y as a value, y a
   DECIMAL(17, 2)`, both in
   `sql/core/benchmarks/VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`.
2. **Prediction 1 of section 4 is scored: wrong.** It had S ahead of C by up to 2 times at 256
   bits; C leads at every rung (5.4 against 7.1 in L2, 5.6 against 10.9 past L3).
3. **Form C is built whatever it costs against S**: S is measured and not emitted (2.1), and C is
   near a hundredth of the row path's cost, so the row's exit "declined with its measured
   reason" is not taken at 256 bits.
4. **The shortcut is form N, with no measurement**: it is the same answer in fewer operations (33
   against 134 after sharing, by the model; 11 levels against 23), and it is the only form whose
   check is dead.
5. **One sign form, `TWOS`. No option `decimalWideSign` in this milestone.** `TWOS` is the form
   the spike measured and the branch built. `MAGNITUDE` was predicted 1.1 to 1.4 times slower
   (section 4, prediction 3), a ratio the house rule calls a tie under 1.3, on a kernel fifty
   times under the row path. The unsigned product that row 363 needs for its division is a
   third `Sign` value, `UNSIGNED`, added by row 363's part 363b1; it is not an option arm.
6. **No gate. No option `decimalWideGate` in this milestone.** The most a gate can save is form
   C's whole cost, 5.4 to 5.6 ns of a row that pays its load, check and store beside it, and a
   gate adds a pass over the batch and two more kernels to warm. It goes to `m10/SCOPE.md` with
   the loop that would reopen it (PRODUCT_SMALL of `varka-362-spike`).
7. **N's cross terms are one long multiply each**, as the branch built them
   (`VarkaDecimalLowering.cross`). Row 361's option `decimalWideMulLow`, if it lands, is about
   `WideMul`'s low word alone (its branch says so in `lowerAll`'s javadoc) and changes nothing
   in `PairMul`.
8. **At two long lanes on x86 every arm of this row declines in the compiler**, as row 360's
   plan decides for its arms (`VARKA-360.md` 11.3): each new arm first asks
   `sink.declinesTwoLaneChecks()` and declines with `VarkaDecimalCompiler.TWO_LANE_WIDE_REASON`,
   the constant row 360's rescale part adds. Behind it stand the refusals of the roots that
   exist: a filter's conjunct (`VarkaKernelPlan.TWO_LANE_CONDITION_REASON`), a pair output
   (`TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON`), a comparison written as a value
   (`TWO_LANE_DECIMAL_VALUE_REASON`). The arm's own test closes the one form the roots leave, a
   choice with branches that are not decimals over a decimal condition, `IF(x * y < z, l, 0)`.
   Row 597's second half then writes the decline once over the readers and removes these uses
   (*28 November 2026:* the owner's answer to `VARKA-597.md` 11.7 question 1; a part built after
   597b merged writes no such test and expects `TWO_LANE_READ_REASON`, by `VARKA-360.md` 11.7,
   "The two-lane rule once row 597's part 597b merges"); row 698 measures whether a pair can
   win there. On aarch64 at 128 bits the cap is 16, so form N
   (13 levels under a comparison) fuses and form C declines with the cap's reason.
9. **No new emit option in this row.** A new shape is a new kernel where the row path ran,
   under the family switch its expression has already (`VarkaFamily`), as the shapes of rows
   359 and 360 are; an option is for a second lowering of one shape, and decisions 5 to 7 leave
   none.
10. **The checked product is `NULL` under LEGACY and TRY and `FAIL` under ANSI**, and the mode
    comes from `VarkaDecimalCompiler.decimalOverflow(m.evalMode())`, the helper row 360's part
    360c1 adds for the whole chain (`VARKA-360.md` 11.4, "The overflow mode of the whole
    chain"), never from `VarkaNodeCompiler.overflowOf` alone: `overflowOf` maps LEGACY to
    `WRAP`, the integral rule, and `GuardedRange`'s constructor throws on `WRAP`.

    | eval mode | Spark's `Multiply`, on a product past its type | `decimalOverflow` | the kernel |
    |---|---|---|---|
    | LEGACY (`spark.sql.ansi.enabled` false) | NULL (`toPrecision` with `nullOnOverflow` true) | `NULL` | the lane is null |
    | ANSI | raises `NUMERIC_VALUE_OUT_OF_RANGE.WITH_SUGGESTION` | `FAIL` | the batch declines; the row engine raises on the row Spark names |
    | TRY (`try_multiply`) | NULL (the node catches its own raise) | `NULL` | the lane is null |

    LEGACY and TRY share a kernel; ANSI has its own.
11. **`PairMul` is null where any of its four operand words is null**, the rule the owner set
    for `ScaleDown` on 27 November 2026, and not the narrowed rule of the branch's last commit
    (`b4d6e14e166`). `VarkaNodeProps` has `STRICT` for it and no kind for "the words read". The
    lowering ORs `w & 0` in for each operand word the lowered word does not reach (form N's
    word 0 reaches neither high word). Under `rightLong` the fourth child `yHi` is the
    long's sign extension, `yLo >> 63` by a slot, which the compiler's `signExtended` pair
    already holds as its high word: it is valid exactly where `yLo` is, so the rule gives the
    same validity whether a word reads it or not. Decision D5 of 11.9.

### 11.4 The algorithms, written out

All words are 64-bit and every operation wraps. `M = 2^32 - 1`. A pair is `(lo, hi)`, the value
`hi * 2^64 + lo` with `hi` signed and `lo` unsigned. `>>` is the arithmetic shift, `>>>` the
logical one.

#### 11.4.1 The type rule (`ProductForm`)

For `x * y` over `DECIMAL(p1, s1)` and `DECIMAL(p2, s2)`, typed `(p, s)` by Spark (read from the
node's `dataType`, never from the session), in this order:

| test | form | built by |
|---|---|---|
| `p <= 18` | `LONG` | row 349, on master |
| `s != s1 + s2` | `CUT` | row 363 |
| both operands are 64-bit values (precision 18 or less, or a `BIGINT` under its cast to a decimal of scale 0) | `WIDENING` | row 361 |
| `p1 + p2 <= 38` | `SHORTCUT`, form N, no check | part 362a2 |
| otherwise | `COLUMN_SUM`, form C, the check | part 362b2 |

`CUT` is asked before `WIDENING`, unlike the branch's `of`: a `BIGINT` times a
`DECIMAL(18, s)` with `s > 6` is two 64-bit values and a cut scale, and it is row 363's
(`VARKA-361.md` 0 item 5).

Counts over the 606841 ordered pairs of the 779 types, the 64-bit test read as "both
precisions 18 or less" (the model, equal to `results/VARKA-363-shapes.txt` and
`results/VARKA-362-shortcut.txt`): with precision loss allowed `LONG` 5644, `WIDENING` 30077,
`SHORTCUT` 65034 (64068 and the 966 at `p1 + p2 = 38`), `COLUMN_SUM` 20608, `CUT` 485478; with
it off 5644, 30077, 74650, 395200 and 101270.

Spark's `adjustPrecisionScale(P, S)` is `(P, S)` for `P <= 38` and
`(38, max(38 - (P - S), min(S, 6)))` above; `bounded(P, S)` is `(min(P, 38), min(S, 38))`. A
product has `P = p1 + p2 + 1` and `S = s1 + s2`.

#### 11.4.2 Form N, `PairMul` with `words = 2`

    WideMul(x, y), the signed 64 by 64 product of two words (row 360b's lowering):
      xl = x & M;  xh = x >>> 32;  yl = y & M;  yh = y >>> 32
      p0 = xl * yl;  p1 = xh * yl;  p2 = xl * yh;  p3 = xh * yh
      t = p1 + (p0 >>> 32);  u = p2 + (t & M)
      low  = (u << 32) | (p0 & M)
      high = p3 + (t >>> 32) - ((y & (x >> 63)) + (x & (y >> 63))) + (u >>> 32)
    PairMul word 0 = WideMul(xLo, yLo).low
    PairMul word 1 = WideMul(xLo, yLo).high + (xHi + (xLo >>> 63)) * yLo
                     + (yHi + (yLo >>> 63)) * xLo        (the last term dropped under rightLong)

It is the product modulo `2^128`, so it is the product where `p1 + p2 <= 38`:
`|x * y| <= (10^p1 - 1)(10^p2 - 1) <= 10^38 - 1 < 2^127`. A 64-bit operand goes on the right
with `rightLong`. The model: 114432 pattern pairs over every 128-bit pattern class, none wrong.

#### 11.4.3 Form C, `PairMul` with `words = 4`, sign `TWOS`

    x[0..3] = xLo & M, xLo >>> 32, xHi & M, xHi >>> 32;  y[0..3] likewise (y[0..1] under rightLong)
    c[0..7] = 0
    for i, j:  p = x[i] * y[j];  c[i + j] += p & M;  c[i + j + 1] += p >>> 32
    sx = xHi >> 63;  sy = (yHi, or yLo under rightLong) >> 63
    nxl = ~xLo & sy;  nxh = ~xHi & sy;  nyl = ~yLo & sx;  nyh = ~yHi & sx
    two pairs:    c[4] += (nyl & M) + (nxl & M) - sx - sy
                  c[5] += (nyl >>> 32) + (nxl >>> 32)
                  c[6] += (nyh & M) + (nxh & M);   c[7] += (nyh >>> 32) + (nxh >>> 32)
    a long right: top = ((~sx & sy) & M) + (sx & M)
                  c[2] += (nxl & M) - sy;          c[3] += nxl >>> 32
                  c[4] += (nxh & M) + (nyl & M) - sx
                  c[5] += (nxh >>> 32) + (nyl >>> 32);   c[6] += top;   c[7] += top
    for k = 1..7:  c[k] += c[k - 1] >>> 32
    word w = (c[2w] & M) | (c[2w + 1] << 32)

The folds are `X * Y = Xu * Yu - 2^128 ([X < 0] Yu + [Y < 0] Xu)` modulo `2^256`, each negation
written `~v + 1`; subtracting a sign word (0 or -1) adds its 1. A column holds at most twelve
halves below `2^32`, two ones and a carry below `2^4`, so it stays below `2^36` and none wraps
(35 bits is the widest seen). The planted fault, `PlantedFault.COLUMN_ONE_ONE_WORD`, sums
`x[0] * y[1] + x[1] * y[0]` in one word before taking its halves. The model: 64368 pattern pairs
for a pair and for a long right, none wrong; the plant is caught by `(2^64 - 1) * (2^34 - 1)`,
missed by `2^112 * 2^112` and by `-(2^64 - 1) * (2^34 - 1)`, and wrong in 351, 698 and 338 of
20000 draws for none, one and two negative operands.

#### 11.4.4 The check at full width, and the guard

With `w0..w3` form C's words, `B = 10^38 - 1`, its pair `(Blo, Bhi)` and `-B`'s `(Nlo, Nhi)` four
long literal slots (`0x098a223fffffffff`, `0x4b3b4ca85a86c47a`, `0xf675ddc000000001`,
`0xb4c4b357a5793b85`):

    s       = w1 >> 63
    upper   = (w2 ^ s) | (w3 ^ s)                    0 exactly where the product fits 128 bits
    outside = CondValue(Or(DecimalWords.compare(GT, w0, w1, Blo, Bhi),
                           DecimalWords.compare(LT, w0, w1, Nlo, Nhi)), LONG)
    g       = GuardedRange(upper | outside, 0, 0, mode)
    result  = (w0 + g, w1 + g)

`upper | outside` is 0 exactly where `|x * y| <= 10^38 - 1`: the model's 80017 products, among
them `B`, `B + 1`, `-B - 1`, `2^127`, `10^61` and 20000 draws straddling `10^38`, none wrong. `g`
is 0 on every live lane, so the sum is the word; under `NULL` the lane is null in `g` and so in
both words, under `FAIL` the batch declines. The check reads all four words before any is
dropped. `mode` is `decimalOverflow(m.evalMode())` (11.3 decision 10), and the last two lines
are one call of row 360's helpers: `guardedPair(new BitOp(BitOpKind.OR, upper, new
CondValue(outside38(w0, w1, sink), LaneType.LONG)), w0, w1, mode, type)`; `outside38` builds
the two compares and their four slots. Against Spark (`MathContext(39, DOWN)`, then
`changePrecision` `HALF_UP`, modelled with Python's `decimal`): 55318 draws of kept-scale products
at random types, none wrong, and no shortcut draw fails the check.

#### 11.4.5 Heights, by the model (a leaf counts 0, as `Analysis` counts)

The model reproduces every height of `results/VARKA-630-decimal-shapes.txt` (which counts a
leaf 1): 9 and 11 for form N's words, 9, 13, 19 and 23 for form C's, 10 and 22 for a long right.
Whole shapes, the taller of an output root and a comparison with a column: the shortcut 13 (12
by a long), the checked product 30 (29 by a long). So the shortcut fits today's cap of 16 on
the long lane, and the checked product needs row 697.

### 11.5 What the parts need from rows 360, 361 and 697, by name

Rows 360 and 361 are cut in `VARKA-360.md` and `VARKA-361.md`. **The table of every shared name
with its signature, the part that creates it and the parts that use it is `VARKA-360.md` 11.7,
"The names the four rows share"; the order of the whole chain is `VARKA-360.md` 11.2, "The
whole decimal chain, in order", where this row's parts are steps 9 to 13.** Where a spelling
here and there differ, that table holds. What this row takes, with the part that creates it:

| name | created by | what this row uses it for |
|---|---|---|
| `record WordConst(long value, LaneType lane)`, and `WordConst(long value)` for the long lane | 360b1 | masks and shift counts of a lowering; the null rule's `& WordConst(0)` |
| `record WideMul(VarkaVectorIR left, VarkaVectorIR right, Word word, boolean rightOneLimb, int hash)` with two variable operands | 360b1 | form N's low words |
| `VarkaDecimalLowering`: `lowerAll(outputs, options, faults)`, `lower(WideMul, VarkaEmitOptions, Set<PlantedFault>)`, `productWord(options, x, y, word, rightOneLimb, xSigned, ySigned, faults)`, `laneCalls`, `enum PlantedFault`, the private `bit`, `mul`, `add`, `sub` | 360b1 | `PairMul`'s lowering goes in this file, with the same parameter order: `lower(PairMul n, VarkaEmitOptions options, Set<PlantedFault> faults)` |
| `VarkaWideMulSuite` and the wide-product draw in `VarkaIrGrammar` | 360b1 | where `PairMul`'s draw joins |
| `widePair`, `signExtended`, `carry(a, s)`, `borrow(a, b)` | the waiting branch `varka-360a-sums`, merged by the lead | operands of a product as pairs |
| `bigintPair(Cast c, DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink)` | the waiting branch `varka-360a-bigint-cast` only (it is not on `varka-360a-sums`) | a `BIGINT` under its cast as a pair (362a2) |
| `TWO_LANE_WIDE_REASON` | 360b2, unless 597b merged first (`VARKA-360.md` 11.7's two-lane rule); 597b removes it | the two-lane decline of each new arm |
| `decimalOverflow(Object evalMode)`, `outside38(lo, hi, sink)`, `guardedPair(over, lo, hi, mode, type)` | 360c1 | the checked product's mode and guard (362b2) |
| `longValued`, `pairWidening`, `wideningProduct` | 361a | `ProductForm.WIDENING` is exactly `pairWidening`; the shortcut reads `longValued` |
| `VarkaEmitBudget.LONG_LANE_MAX_CHAIN_DEPTH` (64) | row 697, pull request #1798, branch `varka-long-lane-chain-cap`, merged as `2a503c6da45` | 362b2: the checked product is 29 or 30 levels |

The three waiting branches of row 360 are merged by the lead before any part here starts; no
part starts from one, and each part's B0 greps the names on master. Row 361 lands before this
row (`PLAN.md` 12.5, and `VARKA-361.md` 11.3 decision 1), so its arm takes
`ProductForm.WIDENING`'s shapes and this row adds the enum around its predicates. Row 361's
options `decimalWideMulLow` and `decimalSignWord` are not read by `PairMul`'s own terms (11.3
decision 7); where `productWord` reads `decimalSignWord`, form N's low words follow it. The
checked product's guard is not written a second time: 362b2 waits on 360c1 and calls its three
helpers; there is no "if it is on master" case.

### 11.6 The parts

Each part is one pull request under 1000 counted lines (`python3 dev/varka_msg_check.py size`).
The rules every part follows are in `sql/varka/AGENTS.md` ("Pull requests", "Java code", "A new
bounded lowering comes with its proof file"), `sql/varka/ADDING_AN_EXPRESSION.md` ("Closing a
row", "Regenerating the generated files") and `VARKA-489.md` ("Adding a node, after 489c"). Paths:
`C` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/`, `T` the
same under `src/test/java`, `TS` under `src/test/scala`. A test of a shape taller than 16 levels
sets `maxChainDepth(64)`, `methodByteBudget` and `cse` explicitly in its options, so that it
fuses at every width and under every matrix configuration (#1798's fix of the same fault).
*[Fix round 3, 28 November 2026.]* So does every other kernel test of a `PairMul` shape,
whatever its height (form N's 13 levels included): the cap on 64 distinct ops under the matrix
configuration `methodByteBudget=0` does not read the height. The options are
`VarkaDecimalPairSuite.DEEP` (`VARKA-360.md` 11.3 decision 5, which writes it and the
evidence), or a set built from it with `toBuilder()`; a test that asserts a decline only keeps
`VarkaMatrixRuns.BASE`.

*[Fix round 3, 28 November 2026.]* **A decline an earlier part asserts, which this part turns
into a fuse.** Before the change, `grep -rn '<a fragment of each reason this part retires>'
sql/catalyst/src/test sql/core/src/test`. Each assertion of a shape this part now fuses
becomes a value check of the same shape (`checkStored`, or `storedOrDeclined` for a live
check) under `VarkaDecimalPairSuite.DEEP`, or the cap's reason where the shape declines at
the cap; it is never deleted, and the pull request names each. The ones known now are
named in the parts.

| part | what | counted lines | builder | starts from | waits on |
|---|---|---|---|---|---|
| 362a1 | `PairMul`, form N, as a node | about 480 | Sonnet-class | master, code from `varka-362a2-pairmul`, merged as #1917 (`3954ab574b4`) | 360b1; 361b in the lowering file's queue |
| 362a2 | the shortcut in the compiler, its outputs, the baseline's two shapes | about 750 | Sonnet-class | master, code from `varka-362a-shortcut`; not on master (checked 5 December 2026) | 362a1, 361a, 360b2, the waiting branches merged |
| 362a3 | the shortcut's proof layer | about 200 | Sonnet-class | master, code from `varka-362a-shortcut`; not on master (checked 5 December 2026) | 362a2 |
| 362b1 | form C in the lowering, the planted column | about 420 | Sonnet-class | master, code from `varka-362b-column-sum`, merged as #1962 (`60df2cf1991`) | 362a1 |
| 362b2 | the checked product in the compiler, the guard | about 600 | Sonnet-class | master; not on master (checked 5 December 2026) | 362b1, 362a2, 360c1, row 697 (#1798) |
| 362b3 | the ring, carry and check layers of the proof | about 520 | **Built 9 December 2026 on the owner's word** (E1, 11.9; 10.8); the long-right arm is open | master; built on `varka-362b3-proof` | 362b1; nothing waits on it |
| 362c | the runner's readings, predictions scored, the row closed | under 100 and results | Sonnet-class | master; not on master (checked 5 December 2026) | 362b2 |

The order: the node before its caller, so that each pull request is green alone; the shortcut
before the checked product, because it moves the census mark and two benchmark shapes with no
dependency on row 697; the proofs beside the code they prove, never ahead of it.
*[E1 rework, 28 November 2026.]* One proof comes after its code: 362b3, January 2027, by the
owner's decision E1 (11.9). Form C ships before it in 362b1 and 362b2 with the differential
tests the sheets name (362b1's 20000 patterns, the carry corners, the plant and the IR
grammar's form C draw; 362b2's 5000 seeded draws against Spark's `Decimal` in the three modes
and the coverage rows). Until January: no part writes a placeholder, a marker line or an empty
check for 362b3 into `decimal128.smt2` or `VarkaProofFiles`; a part that regenerates
`decimal128.smt2` (362a3, and rows 360 and 361's proof parts) expects no form C layer in it;
and the pull requests of 362b1 and 362b2 say in their bodies, in one sentence, "Form C's proof
layers are part 362b3, January 2027, by the owner's decision E1 of 28 November 2026", since
`sql/varka/AGENTS.md`'s rule "A new bounded lowering comes with its proof file" is met for
form C only then. *[9 December 2026: the owner brought 362b3 forward; form C's pair layers are
in `decimal128.smt2` from that day (10.8), and the sentence above is the 28 November record.]*
In every
command below that reads a branch, `C/` and `T/` are not expanded by `git`: the commands are
written with whole paths.

#### Part 362a1, `[VARKA-362] Add the pair product's node, the low 128 bits of two pairs`

Branch `varka-362a1-pairmul-node`.

**B0, the premises** (stop and report if one does not hold):

    grep -c 'record WideMul(' C/varka/VarkaVectorIR.java                  -> 1
    grep -c 'record WordConst(' C/varka/VarkaVectorIR.java                -> 1
    grep -c 'static VarkaVectorIR lower(WideMul' C/varka/VarkaDecimalLowering.java   -> 1 or 2
    grep -c 'record PairMul(' C/varka/VarkaVectorIR.java                  -> 0

**Steps.**

1. `VarkaVectorIR`: `record PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo,
   VarkaVectorIR yHi, int words, int word, boolean rightLong, int hash)`, beside `WideMul`, in
   the `permits` list. The compact constructor: the four children on the long lane; `words` is
   2 (4 is refused with "form C is part 362b1's" until that part); `0 <= word < words`. A public
   constructor without `hash`, `hashCode()` returning it, as `WideMul` has. **Under `rightLong`
   the caller passes as `yHi` the sign extension of `yLo`** (`new BitOp(BitOpKind.SHR, yLo,
   sink.longSlot(63))`, the high word of the `signExtended` pair it already holds), never a
   constant and never another node: the lowering reads no bit of it, and its validity is
   `yLo`'s, so the null rule below changes nothing for it. The javadoc says so. The branch's
   record has no `props()` (it predates row 489); write it as `WideMul`'s:

       return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
           getClass().getSimpleName() + words + (rightLong ? "/l" : ""), FILLS_NOTHING,
           RESTRICTS_NOTHING, LongNarrowReader.NONE);

   The canonical text is `pmul<words>:<word>(xLo, xHi, yLo, yHi)`, with `:l` after the word
   under `rightLong`; all four children are printed and parsed in both cases.
2. `VarkaDecimalLowering`: `lower(PairMul n, VarkaEmitOptions options, Set<PlantedFault>
   faults)` as 11.4.2, copied from the branch (the command at the end of this step) with the
   `options` parameter added and passed to `productWord`, and its arm in the private
   `lowered`. Then the null rule of 11.3 decision 11: after the word is built, for each of the
   four children the word's graph does not reach (walk it, stopping at the children),
   `word = word | (child & WordConst(0))`. `laneCalls(PairMul)`, under
   `VarkaEmitOptions.DEFAULTS`, counting the lowered children and never calling `props()`.

       git -C /home/max/proj/vecbricks-varka show varka-362a2-pairmul:sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaDecimalLowering.java

3. **The files the node goes into: a command, not a list kept by hand.** `git grep -lw HashStep
   -- sql dev | grep -v '\.md$'` prints every file that names a composite value node of master
   (`HashStep`: value operands on one lane and a lowering class of its own; `InterleaveDecimal`
   is the wrong model, a store's root). On master `6dafb8bd2f6` it prints 24 files; after row
   360's 360b1 each of them but the last row's names `WideMul` too, so `git grep -lw WideMul --
   sql dev | grep -v '\.md$'` is the second check. **The rule: every file the command prints
   either gets `PairMul` or is in the last row, with the reason.**

| files the command prints | what `PairMul` gets there |
|---|---|
| `VarkaVectorIR.java` | the record and `permits` (step 1) |
| `Analysis.java` | `collectRefusals`: an empty arm; `analyze`: throws, the node is lowered first (as `WideMul`) |
| `Slots.java` | *[Fix round 3.]* One place: in the one exhaustive switch of `WordWalk.visit` (the demand walk; on master `6dafb8bd2f6` from line 1625, holding `case HashStep x -> demand(...)` at 1729, and after 360b1 also `WideMul`'s arm), `case VarkaVectorIR.PairMul x -> throw VarkaErrors.illegalState("PairMul is lowered before the analysis");` beside `WideMul`'s: a lowered node never reaches it. The CSE condition at line 1014 is a leaf's rule and does not get the node. |
| `VarkaVectorWalk.java` | throws, as `WideMul`: a lowered node never reaches the walk |
| `VarkaKernelPlan.java`, `VarkaChronoCompiler.java` | the exhaustive list that holds `WideMul _` |
| `VarkaRangeAnalysis.java` | `VarkaValueRange.UNKNOWN` |
| `VarkaSameAnswer.java` | beside `WideMul`, by its value children |
| `VarkaReference.java` | the words of the `BigInteger` product modulo `2^128`; null where any of the four operands is null |
| `VarkaCanonicalIr.java` | the `pmul` render and parse arms |
| `VarkaIrGrammar.java` | its bounds, and a draw one time in five inside row 360b's wide-product sequence, over any four long leaves |
| `VarkaSmtNodes.java` | `REFUSED`, as `WideMul` |
| `VarkaGuardSpecs.java`, `VarkaWordCensus.java` | the arm `WideMul` has there |
| `VarkaLaneTypeSuite.scala`, `VarkaRangeAnalysisSuite.scala` (`admissible`), `VarkaReproductionSuite.java`, `VarkaWithChildrenSuite.scala`, `VarkaIrFuzzSuite.scala`, `VarkaEmitCostSuite.scala`, `VarkaEmitterBudgetSuite.scala` | each suite's register of nodes |
| `VarkaHashCompiler.java`, `VarkaHashLowering.java`, `VarkaEmitterHashSuite.java` | **nothing**: `HashStep`'s own compiler, lowering and suite; `PairMul`'s own are `VarkaDecimalCompiler` (part 362a2), `VarkaDecimalLowering` and `VarkaPairMulSuite` |

   Two files the command cannot print: `VarkaDecimalLowering.java` (step 2) and
   `VarkaEmitCostTable` (a price for the feature `PairMul2`, as `VarkaEmitCostSuite` asks). The
   old branch also edited `VarkaEmitBudget`, `VarkaEmitCost` and `VarkaOperandPosition`: do not
   port those hunks, `props()` answers them (`VARKA-489.md`, "Adding a node, after 489c").
   **Stop rule:** if `build/sbt catalyst/Test/compile` passes while a file of the table's
   other rows does not name `PairMul`, or fails in a file the table does not hold, stop and
   report. `python3 dev/varka_push_check.py` (rule R1) names a fixture still missing.
4. `T/varka/VarkaPairMulSuite.java`, JUnit 5 under `@VarkaSuite`. The suite exists on one branch
   only, `varka-362b-column-sum`, in its form C shape, with four tests (`narrowWords`,
   `columnSumWords`, `plantedColumnOne`, `columnSumHeight`); read it with the command at the
   end of this step. Take from it `narrowWords` and the helpers it calls (`checkForm`, `node`, the
   value lists), cut to `words = 2`; leave its other three tests to part 362b1. Four tests here: (1)
   form N, a pair by a pair (`narrowWords`'s first half): the lowered words and the reference
   against `BigInteger` over every pair of the values `0, 1, -1, 2^31, 2^32 - 1, 2^32, 2^63 - 1,
   2^63, 2^64 - 1, 2^64, 2^96 - 1, 2^112, 2^127 - 1, -2^127, 10^19 - 1, 10^38 - 1` and the negation
   of each where the negation is in `[-2^127, 2^127 - 1]` (the negation of `-2^127` is not: leave it
   out, it would wrap to `-2^127` and read as a failure of the lowering), and 20000 seeded patterns
   of every bit length; (2) the same by a long right (`narrowWords`'s second half), with `yHi` the
   sign extension; (3) new, the null rule: `PairMul` word 0 with `xHi` a `NullValue` is null in the
   kernel and in the reference; (4) new, the canonical text parses back, with and without `:l`.

       git -C /home/max/proj/vecbricks-varka show varka-362b-column-sum:sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaPairMulSuite.java

**The failure only it catches.** Test 3: a kernel that answers a value where the node's rule says
null. Run it once before step 2's null rule is added: it must fail there.

**Commands, in order.**

    build/sbt catalyst/Test/compile                                   -> [success]
    build/sbt 'catalyst/testOnly *VarkaPairMulSuite'                  -> Passed: Total 4, Failed 0
    build/sbt 'catalyst/testOnly *VarkaNodePropsSuite *VarkaLaneTypeSuite *VarkaIrFuzzSuite
        *VarkaWithChildrenSuite *VarkaSmtNodesSuite *VarkaEmitCostSuite *VarkaEmitterBudgetSuite
        *VarkaRangeAnalysisSuite *VarkaReproductionSuite *VarkaVectorIRSharingSuite
        *VarkaFuzzTypesSuite'                                         -> [success]
    python3 dev/varka_push_check.py                                   -> its R1 names no missing fixture
    dev/varka_regen_generated.sh --all                                -> varka regen: done

**Done when** the commands print that, `git diff` of `emitted_bytes.json` shows no existing
shape's bytes moved, and the gate passes. **Not here:** `VarkaDecimalCompiler`, `words = 4`, a
coverage row, the census.

#### Part 362a2, `[VARKA-362] Fuse a decimal product that always fits 128 bits`

Branch `varka-362a2-shortcut`.

**B0.**

    grep -c 'record PairMul(' C/varka/VarkaVectorIR.java                          -> 1
    grep -c 'rows 362 and 363' C/VarkaDecimalCompiler.java                        -> 1
    grep -c 'Optional<Pair> widePair' C/VarkaDecimalCompiler.java                 -> 1 or more
    grep -c 'boolean pairWidening(' C/VarkaDecimalCompiler.java                   -> 1
    grep -c 'TWO_LANE_WIDE_REASON' C/VarkaDecimalCompiler.java                    -> 1 or more
    grep -c 'Optional<Pair> productWords(' C/VarkaDecimalCompiler.java            -> 0
    grep -cF 'x * y as a value, y a DECIMAL(17, 2)' sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaDecimalBaselineBenchmark.java   -> 1

**Steps.**

1. `VarkaDecimalCompiler`: `enum ProductForm` with `of(t1, t2, result, bothLongValued)` in the
   order of 11.4.1 (the cut test first; its `WIDENING` test is row 361's `pairWidening`, and
   `longValued` is on master), `pairShortcut`, `pairProduct`, `productWords` and
   `signExtension`,
   copied from the branch (the command at the end of this step). `pair`'s switch gains
   `case Multiply m when pairShortcut(m) -> pairProduct(m, type, inputs, literals, sink)` ahead of
   its default. `productReason` takes the `Multiply` and switches over the form: `LONG` and
   `WIDENING` keep master's text; `COLUMN_SUM` is "a decimal product of N digits, capped at 38
   with its scale kept, is row 362's column sum"; `CUT` is "a decimal product of N digits,
   capped at 38 with its scale cut, is row 363's". The branch's reason "as a value is row 359's
   two-word store" is not copied: a shortcut product is an output now (11.2 item 2), and
   `wideArithmeticBelow` must let `pair` reach a shortcut product under a cast, a negation, a
   choice or a pick.
       git -C /home/max/proj/vecbricks-varka show varka-362a2-pairmul:sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaDecimalCompiler.java

   **`productWords` is on another branch.** *[Fix round 3, 28 November 2026.]*
   `varka-362a2-pairmul` holds `pairProduct` whole (its lines 718 to 745, with the operand code
   inline) and no `productWords`; the split into the two methods is on `varka-363a2-callers`
   only, its lines 874 to 911 (`pairProduct`'s signature to `productWords`'s closing brace;
   the javadoc above them, from line 855, is the same on both branches). Take those 38 lines
   from the second command below, as they stand: `pairProduct` keeps the type check and ends
   `return productWords(m, type, inputs, literals, sink);`, and `private static
   Optional<Pair> productWords(Multiply m, DecimalType type, VarkaSlotTable inputs,
   VarkaSlotTable literals, DeclineSink sink)` holds the two `pair` calls, the 64-bit operand
   moved to the right, `rightLong` and the two `PairMul` words. Against the first branch the
   text differs only by the split (`diff` of its lines 718 to 745 and the second branch's 874
   to 911 shows the ten added lines 886 to 895 and nothing else). The split is this part's;
   part 363a3 of `VARKA-363.md` adds `productWords`'s second caller, `cutProduct`, and copies
   nothing of lines 874 to 911.

       git -C /home/max/proj/vecbricks-varka show varka-363a2-callers:sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaDecimalCompiler.java | sed -n 874,911p

2. Before rewording a reason: `grep -rn 'rows 362 and 363' sql/catalyst/src/test sql/core/src/test`
   and change each test that quotes it.
3. `T/VarkaDecimalProductFormSuite.java` (the type sweep, one test): `ProductForm.of` over every
   `(p1, s1, p2, s2)` with Spark's `Multiply` typing it under both settings, held to the counts
   of 11.4.1. `T/varka/VarkaDecimalProductSuite.java`, six tests through kernels at 2, 4 and 8
   long lanes, lengths 1, 3, 37 and 64: (1) the shortcut's table, `+-(10^p - 1)` at `p = 19, 20`
   against `+-(10^q - 1)` at `q = 1, 17, 18` and `(10^19 - 1)^2` at `p1 + p2 = 38`, in LEGACY,
   ANSI and TRY; (2) 5000 seeded draws; (3) every null pattern; (4) a pair times a 64-bit value
   and the named draw `(2^64 - 1) * (2^34 - 1)` as a `DECIMAL(20, 0)` by a `DECIMAL(11, 0)`; (5)
   one shape hash in the three modes; (6) the declines: a kept-scale product past 38 operand
   digits names the column sum, rapids'
   `577694938495380589068894346.7625198736 * -1258508260891400005608241690.15647` names row
   363. Two more in `VarkaDecimalPairSuite` (the suite that holds the pair's outputs): the product
   as a projection output equals Spark's in the three modes (`checkStored`); and the two-lane
   refusals, each by the call that exists for it. The roots: `VarkaKernelPlan.admit(List.of(
   root), VarkaMatrixRuns.BASE, true)`, as `VarkaTwoLaneConditionSuite`'s private `admit(root,
   true)` does, refuses the stored product with `TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON` and the
   filter with `TWO_LANE_CONDITION_REASON`. The arm itself: the sink's two-lane setting is the
   second component of `VarkaAdmission(Set<VarkaFamily> familiesOff, boolean
   declineTwoLaneConditions)`, so the test calls `VarkaExpressionCompiler.declines(entries,
   columns, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true))` (the call
   `VarkaDecimalValueSuite` and `VarkaMathCompilerSuite` make with `false`) and holds the one
   decline's reason to `TWO_LANE_WIDE_REASON`; with `false` the same call returns no decline
   (`pairProduct` asks `sink.declinesTwoLaneChecks()` first).
4. `VarkaCoverageSuite`: a family "DECIMAL full multiply" with `d19 * d18b < d19`,
   `d19 * d19 > d19`, `d19 * d9 <= d9b`, `try_multiply(d19, d18b) >= d19` and one projection,
   `d19 * d18b`. `census_curated.txt`: `dec^` in the types cell of `*` and of `try_multiply`,
   the note's "the pair counts with 361 and 362" kept. Then the regeneration.
5. `VarkaDecimalBaselineBenchmark`, in `addFullProducts`, at both null densities. The class
   of a section that turns is `fusedFilter` (the local that file already has: `Fusion.WHOLE`,
   and `Fusion.NONE` on a session that refuses a 64-bit condition), for a value section and a
   filter section alike, since every arm of this row declines at two lanes. By title:

| section | before | after this part |
|---|---|---|
| "DECIMAL(20, 2) x * y as a value, y a DECIMAL(17, 2)" | `Fusion.NONE` | `fusedFilter` |
| "DECIMAL(20, 2) x * y < z filter, y a DECIMAL(17, 2)" | `Fusion.NONE` | `fusedFilter` |
| "DECIMAL(20, 2) w * l as a value, l a BIGINT" | `Fusion.NONE` | `Fusion.NONE` (part 362b2 turns it) |
| "DECIMAL(38, 2) x * w as a value" | `Fusion.NONE` | `Fusion.NONE` (part 362b2 turns it) |

   `addFullProducts` gains the `fusedFilter` parameter as `addCasts` has its `fused`. The class
   javadoc's sentence on these sections follows. `VarkaDecimalBaselineQueriesSuite` holds the
   classes.
6. The warm-up: add the shortcut to the long block as `VarkaWarmupReachSuite` asks.

**Commands.** The regeneration of step 4 runs first: `VarkaCoverageSuite` and the census check
compare the generated files with what they render, and fail until it has run.

    dev/varka_regen_generated.sh --all                                -> varka regen: done
    build/sbt 'catalyst/testOnly *VarkaDecimalProductFormSuite *VarkaDecimalProductSuite
        *VarkaDecimalArithmeticSuite *VarkaDecimalPairSuite *VarkaExpressionCompilerSuite
        *VarkaCoverageSuite *VarkaWarmupReachSuite'                   -> [success]
    build/sbt 'sql/testOnly *VarkaDecimalBaselineQueriesSuite *VarkaDifferentialHarnessSuite'
                                                                      -> [success]
    grep -c 'Optional<Pair> productWords(' C/VarkaDecimalCompiler.java            -> 1
    dev/varka_emit.sh "x * y" --columns x:dec20s2,y:dec17s2   -> ends FusedOutput(0)
    python3 dev/varka_census.py --check                               -> nothing

**Done when** those print that and the gate and the option matrix pass. **Not here:** form C,
the check, a proof file.

#### Part 362a3, `[VARKA-362] Prove the product that fits 128 bits`

Branch `varka-362a3-shortcut-proof`. `PF` is
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaProofFiles.java`.

**B0** (sheet sweep, 28 November 2026; stop and report if one does not hold):

    grep -c 'decimal128Shortcut' PF                                       -> 0
    grep -c 'private static void decimal128Product' PF                    -> 1 (360b1p merged)
    grep -c 'lower(PairMul ' C/varka/VarkaDecimalLowering.java           -> 1 or more (362a1)
    grep -c 'Optional<Pair> productWords(' C/VarkaDecimalCompiler.java    -> 1 or more (362a2)
    git -C /home/max/proj/vecbricks-varka rev-parse varka-362a-shortcut   -> 4ca896e0295...

**What is copied.** The branch is far behind master and also carries the sum and product
layers master now has, so copy from it only the method `decimal128Shortcut` (its Javadoc and
body, 121 lines: the pair's split into `H` and the signed low word, the ring identity, the words
modulo `2^128` with each wrap a named quotient, the bound by sign case, and the three lines,
Velox's `P < 38`, the row's `P <= 38` and the sharp `P <= 39`) and its one call,
`decimal128Shortcut(out, two64);`, placed after the last `decimal128...(out, two64);` call of
`decimal128()`. Nothing else of the file. Re-pointed at `PairMul`'s lowering, two edits:

1. The Javadoc's "the product of two pairs as {@code VarkaDecimalCompiler.pairProduct} builds
   it" gains ", a {@code PairMul} of two words that {@code VarkaDecimalLowering} lowers to form
   N (VARKA-362 11.4.2)".
2. The text block's comment "; The shortcut layer (VARKA-362a): x * y over two pairs" becomes
   "; The shortcut layer (VARKA-362a): PairMul's form N, x * y over two pairs", rewrapped within
   100 columns.

`sql/varka/proofs/README.md`: the `decimal128.smt2` entry, after its last layer, gains "; the
shortcut layer: `PairMul`'s form N words equal to the product modulo `2^128`, a dropped cross
term refuted, and exact at every `p1 + p2 <= 38`, past `2^127` at 39 (VARKA-362)".

Regenerate `decimal128.smt2` with
`VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`
before the commands below (`dev/varka_regen_generated.sh` does not write the proof files,
`sql/varka/proofs/README.md`).

    git -C /home/max/proj/vecbricks-varka show varka-362a-shortcut:sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaProofFiles.java

    dev/varka_prove.sh --solver both sql/varka/proofs/decimal128.smt2
        -> exit status 0, and one line a solver that ends "holds":
           "<solver> decimal128.smt2  <N> checks  <seconds> s  holds"; "FAILED" is a stop
    build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'                 -> [success]

State both solvers' times before and after in the pull request: run the `dev/varka_prove.sh` line
once on master's `decimal128.smt2` before the copy, for the "before". If a check answers `unknown`
or passes 60 seconds, stop and report: that is full-strength work (the branch's first form of the
words' layer hung cvc5 until each wrap was a named quotient). *[E1 rework, 28 November 2026.]* By
the owner's decision E1 such work is January 2027's: the claims that decide land in this part, the
ones that do not move to part 362b3's January text with their solver output quoted, and nothing
waits on them.

#### Part 362b1, `[VARKA-362] Add the 256-bit product's column sum to the pair product`

Branch `varka-362b1-column-sum`. B0: `grep -c 'record PairMul(' C/varka/VarkaVectorIR.java`
prints 1 and `grep -c 'columnSum' C/varka/VarkaDecimalLowering.java` prints 0.

1. `PairMul` admits `words = 4`. `VarkaDecimalLowering.columnSum` as 11.4.3, copied from the
   branch (the command at the end of this step), with the `options` parameter of part 362a1's
   `lower`, with `PlantedFault.COLUMN_ONE_ONE_WORD` and the null rule of part 362a1 (form C's words
   2 and 3 reach every operand; words 0 and 1 may not). The branch's `PairMul` record is the old one
   with no `props()`: keep part 362a1's record and change only what admits `words = 4`.

       git -C /home/max/proj/vecbricks-varka show varka-362b-column-sum:sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaDecimalLowering.java

2. `VarkaReference`: the four words of the `BigInteger` product. `VarkaIrGrammar`: form C joins
   the draw, each emitting option set with `maxChainDepth(64)`.
3. `VarkaPairMulSuite` gains five tests, from the branch's `columnSumWords`, `plantedColumnOne`
   and `columnSumHeight`: form C over part 362a1's values and 20000 patterns, a
   pair and a long right; `(10^38 - 1)^2` with its words `0xecebbb8000000001`,
   `0xe0ff0ca0bc87870b`, `0x0764b4abe8652978`, `0x161bcca7119915b5`; arrow-rs's carry corners
   (`READING_ARROW_RS.md` 3, item 4) and Trino's products (`READING_TRINO_DECIMAL.md` 10, item
   2); the plant, caught by `(2^64 - 1) * (2^34 - 1)` and by the first witness of each sign
   class of `results/VARKA-362-planted-carry.txt`, missed by `2^112 * 2^112`; and the heights,
   form C's top word 22 by `Analysis` and past a cap of 16, form N's within it.

    build/sbt 'catalyst/testOnly *VarkaPairMulSuite'                  -> Passed: Total 9, Failed 0
    (the registry suites and the regeneration of part 362a1)

**Not here:** the compiler, the check.

#### Part 362b2, `[VARKA-362] Fuse the decimal product checked against 38 digits`

Branch `varka-362b2-checked-product`.

**B0.**

    grep -c 'LONG_LANE_MAX_CHAIN_DEPTH' C/varka/VarkaEmitBudget.java   -> 1 or more (row 697 merged)
    grep -c 'columnSum' C/varka/VarkaDecimalLowering.java              -> 1 or more
    grep -c 'COLUMN_SUM' C/VarkaDecimalCompiler.java                   -> 1 or more
    grep -c 'static Overflow decimalOverflow' C/VarkaDecimalCompiler.java   -> 1 (360c1 merged)
    grep -c 'static Pair guardedPair' C/VarkaDecimalCompiler.java      -> 1

**Steps.**

1. `VarkaDecimalCompiler.checkedProduct(Multiply m, DecimalType type, ...)`: the two-lane test
   of part 362a2 first; the operands as pairs, a 64-bit one on the right (*[fix round 3]*: by
   the lines `productWords` has for it, the `signExtension` test, the swap and `rightLong`,
   copied); the four `PairMul` words
   with `words = 4`; the guard of 11.4.4 through `guardedPair` and `outside38`, with
   `mode = decimalOverflow(m.evalMode())` (11.3 decision 10; never `overflowOf` alone, whose
   LEGACY is `WRAP` and makes `GuardedRange` throw); the two slots of `upper` need nothing.
   `pair`'s switch gains the arm for `ProductForm.COLUMN_SUM`.
   `try_multiply` is the same node in TRY mode.
2. Tests, in `VarkaDecimalProductSuite`, each option set with `maxChainDepth(64)`,
   `methodByteBudget` and `cse` pinned: (1) `DECIMAL(38, 2) * DECIMAL(38, 2)`:
   `(10^19 - 1) * (10^19 + 1)` is `10^38 - 1` in every mode; `10^19 * 10^19` is null under
   LEGACY and TRY and declines the batch under ANSI; (2) the witness of a wrapped product,
   `77175736680830244327067381487379067960 * 20939809963070202291280` (61 digits, its low 128
   bits within `10^38 - 1`): null, never a value; (3) `DECIMAL(20, 2) * BIGINT` at the long's two
   extremes; (4) Polars's grid, scales 0, 1, 6, 18, 37 and 38 cubed, the kept-scale cells here,
   against Spark's `Decimal` (`m7/READING_POLARS.md` 7); (5) two shape hashes: LEGACY and TRY
   one, ANSI another; (6) 5000 seeded draws against Spark's `Decimal` in the three modes; (7) at
   `maxChainDepth(16)` the shape declines, and the decline's reason contains `chain deeper
   than MAX_CHAIN_DEPTH=16` (the text `Analysis.analyzeRoot` throws, the only place master
   words the cap; if the compile reports another text, stop and report it); (8) the two-lane
   refusals, as in part 362a2.
3. Coverage rows `d38s2 * d38s2b`, `d20 * l`, `try_multiply(d38s2, d38s2b)`, `d18 * d38`, each
   with a `domain` (the kernel can decline a batch under ANSI). The baseline's sections
   `DECIMAL(20, 2) w * l as a value, l a BIGINT` and `DECIMAL(38, 2) x * w as a value`, both
   densities, change from `Fusion.NONE` to `fusedFilter` (part 362a2 step 5's table). The
   warm-up gains form C.

*[Fix round 3.]* An earlier decline this part turns into a fuse (11.6's rule): 362a2's test
(6) holds "a kept-scale product past 38 operand digits names the column sum"; that product
fuses here, so its line becomes a value check under `VarkaDecimalPairSuite.DEEP`.

**The failure only test 2 catches:** a check that reads the low pair alone (arrow-rs's defect).
Plant it once (drop `upper` from the guard) and see test 2 fail.

    dev/varka_regen_generated.sh --all     -> varka regen: done (step 3's coverage rows first)
    build/sbt 'catalyst/testOnly *VarkaDecimalProductSuite *VarkaCoverageSuite'   -> [success]
    build/sbt 'sql/testOnly *VarkaCoverageDifferentialSuite *VarkaDecimalBaselineQueriesSuite'
                                                                      -> [success]
    dev/varka_emit.sh "x * y" --columns x:dec38s2,y:dec38s2   -> ends FusedOutput(0)

**Not here:** a cut scale, an option, the gate.

#### Part 362b3, the proofs of form C (January 2027, full strength; not a gate before then)

`decimal128.smt2` gains, rendered from `columnSum` by `VarkaProofFiles`: the ring layer (the
sixteen products' weighted sum is `Xu * Yu`, stated whole and row by row); the carry layer (each
product free in `[0, (2^32 - 1)^2]`, the columns and the one carry pass give the four words, no
column past `2^64`); the `TWOS` folds; the check, `upper | outside = 0` exactly where
`|X * Y| <= 10^38 - 1`; and the plant as a `sat` witness. **What makes it hard:** the ring
identity over sixteen products is the largest polynomial the proof files have stated and may
answer `unknown`; the four-word carry layers took Z3 47 seconds in the branch's hand
transcription; choosing how to cut the claims so that both solvers decide them is a judgement, not
a transcription.

*[E1 rework, 28 November 2026.]* By the owner's decision E1 (a) this part waits for a
full-strength builder in January 2027; the text above is kept for that day. It starts from the
master of that day, after 362b2 and whatever proof parts of rows 360, 361 and 363 have merged,
and adds its layers to `decimal128.smt2` beside theirs. Nothing waits on it: 362c scores and
marks the row without it.

#### Part 362c, `[VARKA-362] Score the full product against its baseline`

After 362b2 merges: dispatch `benchmark.yml` for `VarkaDecimalBaselineBenchmark` at 256 bits and
with `-XX:MaxVectorSize=16`, as section 10.2 records the runs 46057445085 and 46057448792 of
#1793 that #1797 committed; splice the row's sections into the two runner files; score section
4's predictions in section 10, 1 to 3 already scored or decided in 11.3; mark the row in
`PLAN.md`. The
decision rule: a section of this row whose `varka on` best time is not under its row path's at
256 bits is reported to the lead before anything is committed; at 128 bits every section ties,
since each declines (11.3 decision 8). *[E1 rework, 28 November 2026.]* Part 362b3 does not
count as left when the row is marked: the note adds "part 362b3, form C's proof layers, is
January 2027's, by the owner's decision E1 of 28 November 2026; not a gate".

### 11.7 Declines, census cells and benchmark sections, by part

| part | decline reasons that change | census | baseline sections that leave the row path |
|---|---|---|---|
| 362a1 | none | none | none |
| 362a2 | "rows 362 and 363's" splits into the column sum's and row 363's; the shortcut declines no more | `*` and `try_multiply` gain `dec^` | `DECIMAL(20, 2) x * y as a value, y a DECIMAL(17, 2)`; `DECIMAL(20, 2) x * y < z filter, y a DECIMAL(17, 2)` |
| 362b2 | the column sum's reason is gone; past the cap, the cap's own | none | `DECIMAL(20, 2) w * l as a value, l a BIGINT`; `DECIMAL(38, 2) x * w as a value` |
| row 363's 363b2 | (see `VARKA-363.md`) | `*` and `try_multiply` become `dec` by that plan's rule | (row 363's) |

### 11.8 What only a JVM can settle, with the command for the lead

1. That `PairMul`'s `props()` and fixtures are complete: `build/sbt catalyst/Test/compile` and the
   registry suites of part 362a1.
2. The heights on master against 11.4.5: `dev/varka_emit.sh "x * y" --columns
   x:dec38s2,y:dec38s2` after row 697; `FusedOutput(0)` means the checked product is
   within the cap.
3. Whether C2 folds `w & 0` and what the null rule costs: `dev/varka_emit.sh "x * y" --columns
   x:dec20s2,y:dec17s2 --asm`.
4. The proofs' solver times (part 362a3; part 362b3's in January 2027, E1): `dev/varka_prove.sh
   --solver both`.
5. Every speed: part 362c.

6. Whether a compile that stops at the cap reports `chain deeper than MAX_CHAIN_DEPTH=16` word
   for word: part 362b2's test 7.
7. That `VarkaExpressionCompiler.declines(..., new VarkaAdmission(Set.of(), true))` reaches the
   arm's own decline before a root's refusal: part 362a2's two-lane test.

### 11.9 Decisions for the owner

The decimal chain's owner decisions are numbered across its four plans: D1 to D3 in
`VARKA-360.md` section 12, D4 in `VARKA-361.md` section 12, D5 to D7 here, D8 in `VARKA-363.md`
11.9. All three below were answered by the owner on 28 November 2026 with the default.
*[E1 rework, 28 November 2026.]* E1, last below, is the owner's decision of the same day on
the proof parts of rows 346, 362 and 363; it carries no D number, being no question of this
chain alone.

- **D5. When is a 128-bit product null.** Answered: (a). The node `PairMul` multiplies two
  values of two 64-bit words each. One of its output words (the low word of the short form)
  is computed from the two low input words alone. (a) Every output word is null where any of
  the four input words is null, the rule the owner set on 27 November 2026 for `ScaleDown`,
  the node that divides by a power of ten; the lowering adds one AND and one OR for each word
  not read, and the node description needs nothing new. (b) An output word is null only where
  a word it reads is null: no extra operation, but a new validity kind in `VarkaNodeProps` and
  a second rule to keep beside `ScaleDown`'s. In every SQL shape the two agree, since a
  column's two words are null together. Applied: (a).
- **D6. A second way to handle signs in the 256-bit product, and a gate that skips it.**
  Answered: (a). The plan of 30 October proposed two emit options: `decimalWideSign` (multiply
  the magnitudes and put the sign back, against multiplying two's complement words, which is
  built) and `decimalWideGate` (a pass over the batch that takes a cheaper kernel when every
  value is small). The built form costs 5.4 to 5.6 ns a row on the EPYC 7763 where Spark's row
  path costs 372.1 to 499.7. (a) Neither is built in milestone 8; both go to `m10/SCOPE.md`
  with the spike loop that would reopen each: 0 lines. (b) Build the magnitude form as an arm
  after part 363b1 and measure it: about 300 lines and a runner dispatch. Applied: (a).
- **D7. The unfinished spike branches.** Answered: (a). `varka-362-spike` (644 counted lines of
  benchmark loops for this row, never run, four review findings open: its gate loops time the
  wrong thing) and row 363's `varka-363a3-spike` (one loop, never run). What they were to
  decide is decided in 11.3 from readings that are committed. (a) Neither is landed or run: 0
  lines. (b) Fix the findings, land and run them for the record: about 700 lines and two
  runner dispatches, changing no decision. Applied: (a).
- **E1. The proof parts that need a full-strength builder.** *[E1 rework, 28 November 2026.]*
  From 1 December 2026 the project is built by Sonnet-class agents only, for one or two months.
  (a) Move those parts to January 2027, when a full-strength builder is back, and ship the
  parts they prove before them with their differential tests and fuzz coverage; (b) build them
  before 1 December; (c) hold the parts they prove until the proofs land. **Answered on 28
  November 2026: (a).** Here: part 362b3, "January 2027, full strength; not a gate before
  then" (11.6). The same decision moves 363b3 (`VARKA-363.md` 11.9) and claim C of row 346's
  proofs (`VARKA-346.md` section 12, question 5). Every other part of this row is Sonnet-class.
  *[9 December 2026: 362b3 was built early on the owner's word; its pair layers are in
  `decimal128.smt2` (10.8), and the long-right arm remains open.]*

## 12. What this row leaves rows 363, 351, 364 and 366 (28 November 2026)

Row 363 gets `productWords` (a cut product's exact 128-bit words), `PairMul` with `words = 4`
and its `Sign` slot, the guard of 11.4.4 and `ProductForm.CUT`. Rows 351, 364 and 366 of
`m9/PLAN.md` take nothing from this row directly: their multiplies are row 360b's `WideMul`.

## 13. Part 362a1, the build sheet of the later form (30 November 2026)

*Written on 30 November 2026 by a planner that built nothing, on master `1d7591928bc`. It replaces
11.6's older text for 362a1, "Part 362a1, `[VARKA-362] Add the pair product's node, the low 128
bits of two pairs`", which stays as the record; where the two differ this sheet holds. What it
adds: every site is read off master as it is today (the node descriptor of row 489 moved the
budget, cost and operand-position arms into `props()`, and 360b1 gave `WideMul` a smaller set
of sites than the old branch had); two sites 11.6 does not name (13.3, items 1 and 2); and the
code of the node, the lowering and the suite written out. No JVM was started; 13.4 lists what
only one settles.*

### 13.1 Part 362a1

- **Title:** `[VARKA-362] Add the pair product's node, the low 128 bits of two pairs`
- **Branch:** `varka-362a1-pairmul-node`, from master. **Builder:** Sonnet-class.
- **Waits:** 360b1, merged as #1829. **The file queue is waived, by the owner's decision of 30
  November 2026:** `VARKA-360.md` 11.2 puts 361b before this part in the queue of
  `VarkaDecimalLowering.java` and `VarkaVectorIR.java`, and 361b waits on 361a, which waits on
  360b1p and 360c1 (none merged); this part starts now. The wait was for the queue alone: 361b's
  options are read by `productWord`, which this part calls with its existing signature, and
  `PairMul` does not read them (11.3 decision 7). Whichever of 362a1 and 361b merges second
  merges master into its branch and hand-merges `VarkaDecimalLowering.java`.
- **Open pull requests on these files** on 30 November 2026: #1896, #1901, #1902 and #1903 edit
  `VarkaVectorIR.java`; #1896 and #1902 also `Analysis.java`, `Slots.java`, `VarkaVectorWalk.java`
  and some of the test registries named below. Each adds arms beside the ones this part adds, so
  a merge of master into the branch conflicts on adjacent lines: keep both sides, then
  `catalyst/Test/compile`.
- **Size:** about 470 counted lines (`dev/varka_msg_check.py size`): step 1 about 64, step 2
  about 64, step 3 about 12, step 4 about 77 (fixtures and the sharing suite), step 5 about 35,
  step 6 about 190, step 7 about 30.

Every sbt line below runs from the worktree's root as

    export SPARK_LOCAL_IP=127.0.0.1 JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
    dev/varka_bg.sh start <name> -- flock "$VARKA_HEAVY_LOCK" build/sbt '<task>'
    dev/varka_bg.sh wait <name> 100      # again, in a new call, until "<name>: exited N"

with `VARKA_HEAVY_LOCK` the slot the lead gave you (`/home/max/varka-ops/locks/heavy.lock` if
none), done when the log (`target/bg/<name>.log`) prints `[success]`. Call
`dev/varka_regen_generated.sh` bare, never under `flock`. Read `m8/BUILD_SHEETS.md` sections 1 to
6 and 8 first; this sheet stops at the local commit (13.3, last paragraph).

Paths: `C` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`,
`TJ` the same under `sql/catalyst/src/test/java` and `TS` under `sql/catalyst/src/test/scala`.
`git grep` and `git show` read from the worktree; the old branches are read as
`git show <branch>:<whole path>`.

**B0, the premises, before any edit.** Each prints what it says, or stop and report:

1. `grep -c 'record PairMul(' C/VarkaVectorIR.java` prints `0`, and
   `git grep -l 'PairMul' -- sql dev ':!sql/varka/plans'` prints nothing.
2. `grep -c 'record WideMul(' C/VarkaVectorIR.java` and `grep -c 'record WordConst('
   C/VarkaVectorIR.java` print `1` each.
3. `grep -c 'static VarkaVectorIR productWord' C/VarkaDecimalLowering.java` prints `1`;
   `grep -c 'static VarkaVectorIR lower(WideMul' C/VarkaDecimalLowering.java` prints `1`;
   `grep -c 'private static boolean holdsComposite(VarkaVectorIR node' C/VarkaDecimalLowering.java`
   prints `1`.
4. `git grep -lw HashStep -- sql dev | grep -v '\.md$' | wc -l` prints `24` and
   `git grep -lw WideMul -- sql dev | grep -v '\.md$' | wc -l` prints `33`: the sites 13.2 lists
   were read at these counts. A different count means a node or a site was added since: stop,
   and report the files that differ from 13.2's table.
5. `grep -c 'if (type == BoundedDivide.class)' TJ/VarkaVectorIRSharingSuite.java` prints `1`.
6. `git cat-file -t varka-362b-column-sum` and `git cat-file -t varka-362a2-pairmul` print
   `commit` (the old branches, local only).

### 13.2 Steps

1. **`C/VarkaVectorIR.java`**, the record and its sites (one file, in this order):
   - `permits`: `VarkaVectorIR.PairMul,` directly after `VarkaVectorIR.WideMul,` in the list
     (line 97 on `1d7591928bc`: the line reads `VarkaVectorIR.IntArith, VarkaVectorIR.IntNeg,
     VarkaVectorIR.WideMul,`).
   - `laneType()`: `case PairMul n -> LaneType.LONG;` after `case WideMul n -> LaneType.LONG;`.
   - The two switch lists that hold `WideMul _` (lines 383 and 434): add `PairMul _` after it in
     each.
   - `pairMulTag`, directly after `mulTag`:

         /** A {@link PairMul}'s head: {@code pmul<words>:<word>}, then {@code :l} for a long
          *  right. */
         private static String pairMulTag(PairMul n) {
           return "pmul" + n.words() + ":" + n.word() + (n.rightLong() ? ":l" : "");
         }

     (break the javadoc line at 100 columns).
   - `canonical` and the DAG line renderer (the two `case WideMul n -> "(" + mulTag(n) ...`
     arms, lines 3453 and 3584): after each, an arm of the same shape over four children,
     `case PairMul n -> "(" + pairMulTag(n) + " " + kid.apply(n.xLo()) + " " + kid.apply(n.xHi())
     + " " + kid.apply(n.yLo()) + " " + kid.apply(n.yHi()) + ")";` and, in the second,
     `lineOf.applyAsInt(...)` for `kid.apply(...)`.
   - `childrenOf`: `case PairMul n -> new VarkaVectorIR[] {n.xLo(), n.xHi(), n.yLo(), n.yHi()};`
     and `withChildren`: `case PairMul n -> new PairMul(children[0], children[1], children[2],
     children[3], n.words(), n.word(), n.rightLong());`.
   - **The record**, directly after `WideMul`'s closing brace and before `IntNeg`'s javadoc.
     Take its javadoc and constructor checks from the old branch (`git show
     varka-362a2-pairmul:C/VarkaVectorIR.java`, the record `PairMul`), with these changes: the
     javadoc says the node is a composite lowered by `VarkaDecimalLowering` before the analysis
     (as `WideMul`'s does); it is **null where any of its four operand words is null**, the
     rule of `VARKA-362.md` 11.3 decision 11, and **not** the narrowed rule of the old branch's
     last commit `b4d6e14e166`; and under `rightLong` the caller passes as `yHi` the sign
     extension of `yLo`, `new BitOp(BitOpKind.SHR, yLo, new WordConst(63))`, never a constant and
     never another node, since its validity is then `yLo`'s. The old javadoc's last sentences,
     "Null-intolerant over the words a word reads; it never overflows" or the like, become the
     one sentence "Null where any of its four operand words is null, whether the word reads it or
     not; it never overflows." The record's body:

         record PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo,
             VarkaVectorIR yHi, int words, int word, boolean rightLong, int hash)
             implements VarkaVectorIR {
           public PairMul {
             for (VarkaVectorIR w : new VarkaVectorIR[] {xLo, xHi, yLo, yHi}) {
               if (w.laneType() != LaneType.LONG) {
                 throw VarkaErrors.illegalArgument("a pair product's words are on the long "
                     + "lane, not " + w.laneType());
               }
             }
             if (words != 2) {
               throw VarkaErrors.illegalArgument("a pair product has two words, form N; form C "
                   + "is part 362b1's, not " + words);
             }
             if (word < 0 || word >= words) {
               throw VarkaErrors.illegalArgument("a pair product of " + words
                   + " words has no word " + word);
             }
             hash = hashOf(xLo, xHi, yLo, yHi, words, word, rightLong);
           }

           public PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo,
               VarkaVectorIR yHi, int words, int word, boolean rightLong) {
             this(xLo, xHi, yLo, yHi, words, word, rightLong, 0);
           }

           @Override public int hashCode() { return hash; }

           @Override
           public VarkaNodeProps props() {
             // Null where any operand word is; the weight is its lowered network's lane calls,
             // for a caller weighing the composite, since the grouping runs on the lowered graph.
             return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
                 getClass().getSimpleName() + '/' + words + '/' + word + (rightLong ? "/l" : ""),
                 FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
           }
         }

     Do not port the old branch's hunks of `VarkaEmitBudget`, `VarkaEmitCost` and
     `VarkaOperandPosition`: `props()` answers them (`VARKA-489.md`, "Adding a node, after
     489c").
2. **`C/VarkaDecimalLowering.java`**, the lowering:
   - The import `org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.PairMul;`
     after `Overflow`'s; the class javadoc's "{@link WideMul}, the one composite so far," becomes
     "{@link WideMul}", and a paragraph after the first `</pre>` block's closing text, from the old
     branch's javadoc of this class: "{@link PairMul}'s two words, form N, are the low 128 bits
     of the product of two pairs ..." (`git show varka-362a2-pairmul:C/VarkaDecimalLowering.java`,
     the paragraph that opens with `{@link PairMul}'s two words`), with the sentence about
     `decimal128.smt2`'s shortcut layer left out: that layer is part 362a3's.
   - `holdsComposite(VarkaVectorIR node, ...)`: `if (node instanceof WideMul)` becomes
     `if (node instanceof WideMul || node instanceof PairMul)`. This is a hunk the old branch did
     not have: without it `lowerAll` returns a tree holding only a `PairMul` unlowered.
   - `lowered(...)`: the line `VarkaVectorIR out = rebuilt instanceof WideMul m ? lower(m,
     options, faults) : rebuilt;` becomes
     `VarkaVectorIR out = rebuilt instanceof WideMul m ? lower(m, options, faults)
         : rebuilt instanceof PairMul p ? lower(p, options, faults) : rebuilt;`.
   - Directly after `lower(WideMul n, ...)`, the node's lowering, its cross term and its null
     rule, in this order:

         /**
          * {@code n}'s word as primitive long-lane nodes, every operation wrapping: the network
          * of {@link #productWord} over the low words, and for word 1 the cross terms added into
          * its high word (`VARKA-362.md` 11.4.2). The word is null where any of the four operand
          * words is (11.3 decision 11): a child the word's graph does not reach is ANDed with
          * zero and ORed in, which changes no bit and joins its validity.
          */
         static VarkaVectorIR lower(PairMul n, VarkaEmitOptions options,
             Set<PlantedFault> faults) {
           VarkaVectorIR word;
           if (n.word() == 0) {
             word = productWord(options, n.xLo(), n.yLo(), Word.LOW, false, true, true, faults);
           } else {
             word = add(productWord(options, n.xLo(), n.yLo(), Word.HIGH, false, true, true,
                 faults), cross(n.xHi(), n.xLo(), n.yLo()));
             if (!n.rightLong()) {
               word = add(word, cross(n.yHi(), n.yLo(), n.xLo()));
             }
           }
           Set<VarkaVectorIR> reached = new HashSet<>();
           reach(word, reached);
           for (VarkaVectorIR child : new VarkaVectorIR[] {n.xLo(), n.xHi(), n.yLo(), n.yHi()}) {
             if (!reached.contains(child)) {
               word = bit(BitOpKind.OR, word, bit(BitOpKind.AND, child, new WordConst(0)));
             }
           }
           return word;
         }

         /** The low word of {@code (hi + (lo >>> 63)) * other}: a pair's high part times a word. */
         private static VarkaVectorIR cross(VarkaVectorIR hi, VarkaVectorIR lo,
             VarkaVectorIR other) {
           return mul(add(hi, bit(BitOpKind.USHR, lo, SIGN)), other);
         }

         /** Every node of the graph under {@code node}, each once. */
         private static void reach(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
           if (seen.add(node)) {
             for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
               reach(child, seen);
             }
           }
         }

     The cross term is `x.hi + (x.lo >>> 63)` times `y.lo`: `H = hi + [lo < 0]`, and modulo
     `2^128` the product is `lx * ly + 2^64 (Hx * ly + Hy * lx)` with `lx`, `ly` the low words
     read signed (11.4.2). The null rule applies to all four children under `rightLong` too, `yHi`
     included: it is `yLo >> 63`, valid exactly where `yLo` is, so it costs two operations and
     changes no answer.
   - `laneCalls`, after `laneCalls(WideMul)`:

         /**
          * The lane calls {@code n}'s word lowers to, each operator once and its four children
          * not counted: its budget weight. It lowers under the default options and never asks a
          * node for its properties, since {@link PairMul#props} calls this.
          */
         static int laneCalls(PairMul n) {
           Set<VarkaVectorIR> seen = new HashSet<>(List.of(n.xLo(), n.xHi(), n.yLo(), n.yHi()));
           return calls(lower(n, VarkaEmitOptions.DEFAULTS, Set.of()), seen);
         }

     (`List.of`, not `Set.of`: two children may be equal.) `ArrayList`, `HashSet`, `List` and
     `Set` are imported already.
3. **The registries of `C/`**, one arm each, beside `WideMul`'s (lines on `1d7591928bc`):

| file | where | `PairMul` gets |
|---|---|---|
| `VarkaChronoCompiler.java` (`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/`, one level above `C`) | the list ending `VarkaVectorIR.HashStep _, VarkaVectorIR.WideMul _, VarkaVectorIR.WordConst _ ->` (970) | `VarkaVectorIR.PairMul _,` after `WideMul _` |
| `Analysis.java` | `collectRefusals`, `case VarkaVectorIR.WideMul n -> { }` (1045) | `case VarkaVectorIR.PairMul n -> { }` after it |
| `Analysis.java` | `analyze`, the throwing arm (1801) | `case VarkaVectorIR.PairMul n -> throw VarkaErrors.illegalArgument("a pair product reaches the analysis unlowered (VarkaDecimalLowering.lowerAll): " + node);` |
| `Slots.java` | the demand walk, `case VarkaVectorIR.WideMul x -> throw ... illegalState("WideMul is lowered before the analysis")` (1788) | the same with `PairMul` |
| `VarkaVectorWalk.java` | `case VarkaVectorIR.WideMul n -> throw VarkaErrors.illegalState("a wide product reaches the walk unlowered ...")` (282) | the same, "a pair product" |
| `VarkaKernelPlan.java` | the list `VarkaVectorIR.WideMul _, VarkaVectorIR.WordConst _, VarkaVectorIR.IfElse _,` (885) | `VarkaVectorIR.PairMul _,` after `WideMul _` |
| `VarkaRangeAnalysis.java` | `case VarkaVectorIR.WideMul n -> VarkaValueRange.UNKNOWN;` (417) | `case VarkaVectorIR.PairMul n -> VarkaValueRange.UNKNOWN;` |
| `VarkaSameAnswer.java` | the list `VarkaVectorIR.LiteralSlot _, VarkaVectorIR.WordConst _, VarkaVectorIR.WideMul _,` (297) | `VarkaVectorIR.PairMul _,` after `WideMul _` |

   Every line stays within 100 columns: break the lists where they are broken. The other sites
   of the old branch (`andOwner`, `pureWord`, `wordRef` and the like in `Analysis` and `Slots`)
   are not on master: the node's validity is `STRICT` in `props()`.
4. **The fixtures of `TJ/`**, beside `WideMul`'s (the two sites 11.6 does not name are items 1
   and 2 below):
   1. `VarkaVectorIRSharingSuite.java`, `anyNodeOf(Class<?> type)`: it builds a node of each
      record type by reflection with every `int` component `1`, which `PairMul`'s `words != 2`
      refuses on every lane, so "refuses leaves on every lane" fails the suite. After the
      `BoundedDivide` special case add

          // A pair product takes the two-word form: the reflective build below gives each int 1.
          if (type == VarkaVectorIR.PairMul.class) {
            VarkaVectorIR column = new ColumnRef(0, LaneType.LONG);
            return new VarkaVectorIR.PairMul(column, column, column, column, 2, 0, false);
          }

   2. `VarkaLaneFuzz.admitsLane` builds the same way, so it answers `false` for `PairMul` on
      every lane (its `words` is 1): that is the answer the suites below are written for, since
      the node is drawn by the wide products' sequence alone. Nothing to change; the sheet names
      it so that a builder who meets `admitsLongLanes(PairMul)` false does not take it for a
      fault.
   3. `VarkaCanonicalIr.java`, the parser: after the `case "wmul" -> { ... }` arm add

          case "pmul2" -> {
            boolean rightLong = parts.length == 3 && parts[2].equals("l");
            if (!(parts.length == 2 || rightLong)) {
              throw new IllegalArgumentException("a pair product is pmul2:<word>, then :l for a "
                  + "long right, not '" + head + "'");
            }
            yield new VarkaVectorIR.PairMul(node(), node(), node(), node(), 2,
                Integer.parseInt(parts[1]), rightLong);
          }

   4. `VarkaGuardSpecs.java` (567): `VarkaVectorIR.PairMul _` after `VarkaVectorIR.WideMul _` in the
      list that throws "no guard spec".
   5. `VarkaIrGrammar.java`: the import `...VarkaVectorIR.PairMul;` directly after `Overflow`'s (line 83); in
      `boundsOf`, after the `case WideMul n -> new Bounds(Long.MAX_VALUE, guard(n.left(),
      n.right()));` arm: `case PairMul n -> new Bounds(Long.MAX_VALUE, guard(n.xLo(), n.xHi(),
      n.yLo(), n.yHi()));` (`guard(VarkaVectorIR... ns)` is variadic);
      in `wideProduct(int depth)`, `switch (rnd.nextInt(4))` becomes `switch (rnd.nextInt(5))`
      and, after the `case 1` block and before `default`, the old branch's draw:

          case 2: {
            // A pair product over any four words, so every 128-bit pattern of either operand;
            // with a long right, its high word the low word's sign, as the flag promises.
            boolean rightLong = rnd.nextBoolean();
            VarkaVectorIR yLo = leaf().node();
            VarkaVectorIR yHi = rightLong
                ? new BitOp(BitOpKind.SHR, yLo, new WordConst(63)) : leaf().node();
            return new Gen(new PairMul(leaf().node(), leaf().node(), yLo, yHi, 2,
                word == Word.LOW ? 0 : 1, rightLong), Long.MAX_VALUE);
          }

      and the javadoc of `drawWideProductShape` gains "a {@code PairMul} word over any four
      leaves,". The draw changes the sequence of seed `WIDE_PRODUCT_FUZZ_SEED`, which nothing pins
      (its javadoc says so); the committed corpora do not draw the node.
   6. `VarkaReference.java`: in the int-lane `case VarkaVectorIR.WideMul m -> throw
      IllegalArgumentException("a wide product is on the long lane: " + m)` (105), add the same
      for `PairMul` ("a pair product is on the long lane"); in the long-lane evaluation (525),
      before the `WideMul` arm, the old branch's arm, with `import java.math.BigInteger;` added
      to the file's imports:

          // The words of the two pairs' BigInteger product modulo 2^128, the low one unsigned.
          // Null where any of the four operand words is (11.3 decision 11).
          case VarkaVectorIR.PairMul m -> {
            long[] w = new long[4];
            VarkaVectorIR[] in = {m.xLo(), m.xHi(), m.yLo(), m.yHi()};
            for (int i = 0; i < 4; i++) {
              var v = longValue(in[i], row, isNull, lits);
              if (v.isEmpty()) {
                yield v;
              }
              w[i] = v.getAsLong();
            }
            BigInteger x = new DecimalWords(w[0], w[1]).value();
            BigInteger y = m.rightLong() ? BigInteger.valueOf(w[2])
                : new DecimalWords(w[2], w[3]).value();
            yield OptionalLong.of(x.multiply(y).shiftRight(64 * m.word()).longValue());
          }

      `DecimalWords(long lo, long hi)` and its `value()` are on master (`C/DecimalWords.java`).
   7. `VarkaReproductionSuite.java`: after the `WideMul` entry of the node list (129), the old
      branch's tree: `new VarkaVectorIR.PairMul(new VarkaVectorIR.DecimalWord(2,
      VarkaVectorIR.Word.LOW, 38), new VarkaVectorIR.DecimalWord(2, VarkaVectorIR.Word.HIGH, 38),
      x, new BitOp(BitOpKind.SHR, x, new VarkaVectorIR.WordConst(63)), 2, 1, true),` with the
      comment "A pair product's high word over a pair and a long (VARKA-362a)."
   8. `VarkaSmtNodes.java` imports `VarkaVectorIR.*` (line 43): no import to add. In `REFUSED`,
      after `entry(WideMul.class, ...)`:

          entry(PairMul.class, "a composite, whose lowering (VarkaDecimalLowering) the printer "
              + "renders in row 506c, as WideMul's"),

      and `PairMul _` after `WideMul _` in the arm list ending
      `-> throw refused(node)` (286). Write the name unqualified: rule R1 of
      `dev/varka_push_check.py` finds it only as `entry(PairMul.class` (`VARKA-360.md` 15, item 1).
   9. `VarkaWordCensus.java`, after the `WideMul` arm (165): `case VarkaVectorIR.PairMul x ->
      andW(andW(pure(x.xLo(), coalesce, absorb), pure(x.xHi(), coalesce, absorb), absorb),
      andW(pure(x.yLo(), coalesce, absorb), pure(x.yHi(), coalesce, absorb), absorb), absorb);`.
5. **The Scala registries of `TS/`:**
   - `VarkaEmitCostSuite.scala`: `"PairMul"` after `"WideMul"` in the set `awaitingRefit` (98),
     whose comment gains "the pair product's two words" (the node is unpriced, as `WideMul` is:
     the grouping walks its lowered network).
   - `VarkaEmitterBudgetSuite.scala`: two rows of the register after the two `WideMul` rows
     (477), the second of which reads word 0, whose children `xHi` and `yHi` the null rule ORs in:

         // A pair product's two words (VARKA-362a): the lowered network, the cross terms and, for
         // word 0, the null rule's AND and OR for the two high words it does not read.
         (new PairMul(lc, new BitOp(BitOpKind.SHR, lc, new WordConst(63)), lc,
           new LiteralSlot(0, LaneType.LONG), 2, 1, false), 1, 1, VarkaMatrix.base),
         (new PairMul(lc, lc1, lc, new LiteralSlot(0, LaneType.LONG), 2, 0, false), 2, 1,
           VarkaMatrix.base),

   - `VarkaLaneTypeSuite.scala`: in the equality at 136, `classOf[PairMul]` after
     `classOf[WideMul] + classOf[WordConst]` with the comment "long-lane only (362a)"; the recipe
     `case "PairMul" => new PairMul(c, c1, c1, c, 2, 1, false)` after `case "WideMul"` (546);
     `- "PairMul"` after `- "WordConst"` in the set at 576, and the message's list gains "the pair
     product"; `"PairMul"` after `"WordConst"` in the set `atLong` (622).
   - `VarkaRangeAnalysisSuite.scala`: after the `WideMul` arm of `admissible`'s walk (421 to 423)
     `case x: PairMul => Seq(x.xLo(), x.xHi(), x.yLo(), x.yHi()).foreach(value(_, Kind.INT))`, and
     after the arm at 580 `case x: PairMul => go(x.xLo(), armed) && go(x.xHi(), armed) &&
     go(x.yLo(), armed) && go(x.yHi(), armed)`. (The file imports `VarkaVectorIR._`.)
   - `VarkaIrFuzzSuite.scala`: `- "PairMul"` after `"WideMul" - "WordConst"` in the set `missing`
     is built from (1283) and `"PairMul"` after `"WideMul", "WordConst"` in `outOfTheLongCorpora`
     (1301), each with a comment "in the wide products' draw (VARKA-362a)"; and in the test
     "random long-lane IR trees with wide products match the reference evaluator", the old
     branch's counter: `var pairProducts = 0`, `if (text.contains("(pmul")) pairProducts += 1`,
     `assert(products > 0 && pairProducts > 0 && constants > 0, s"drew $products products,
     $pairProducts pair products and $constants constants")`, and `t.contains("(pmul")` in the
     `committed.exists` check: on master the lines to edit are `var constants = 0` (2445, add
     `var pairProducts = 0` before it), `if (text.contains("(wmul:")) products += 1` (2449, add
     the `pmul` line after it), `assert(products > 0 && constants > 0, s"drew $products products
     and $constants constants")` (2454) and `assert(!committed.exists(t =>
     t.contains("(wmul:") || t.contains("wconst:")),` (2457). `VarkaWithChildrenSuite.scala` needs nothing: it draws
     `drawWideProductShape`, which now draws the node, and R1 finds `new PairMul(` in the grammar.
6. **`TJ/VarkaPairMulSuite.java`**, new, JUnit 5 under `@VarkaSuite` (no `ownJvm`: the kernel
   test emits at the default lane count only; `git grep -c 'ownJvm' -- <the file>` prints
   nothing). The old branch holds a form C version, `git show
   varka-362b-column-sum:TJ/VarkaPairMulSuite.java` (219 lines). Take from it, cut to
   `words = 2`: the class comment (reworded to form N and to no form C), `TWO64`, `edges()`,
   `draw`, `signed`, `operands()`, `words(...)`, `eval(...)`, with the Apache licence header.
   The imports: static `assertEquals` and `assertTrue`; `java.math.BigInteger`,
   `java.util.ArrayList`, `java.util.List`, `java.util.Random`, `java.util.Set`;
   `org.junit.jupiter.api.DisplayName` and `Test`; and, from `...codegen.varka.VarkaVectorIR`,
   `BitOp`, `BitOpKind`, `ColumnRef`, `LaneType`, `PairMul` and `WordConst`.
   Leave out `columnSumWords`, `plantedColumnOne`, `plantCaught` and `columnSumHeight`, and the
   import of `PlantedFault`: they are part 362b1's. Then write:

       /** The node's word over columns 0 to 3, {@code y}'s high word its sign under a long
        *  right. */
       private static PairMul node(int word, boolean rightLong) {
         VarkaVectorIR yLo = new ColumnRef(2, LaneType.LONG);
         VarkaVectorIR yHi = rightLong ? new BitOp(BitOpKind.SHR, yLo, new WordConst(63))
             : new ColumnRef(3, LaneType.LONG);
         return new PairMul(new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG), yLo,
             yHi, 2, word, rightLong);
       }

       private static void checkForm(boolean rightLong) {
         for (int word = 0; word < 2; word++) {
           PairMul n = node(word, rightLong);
           VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
           for (BigInteger[] xy : operands()) {
             BigInteger y = rightLong ? BigInteger.valueOf(xy[1].longValue()) : xy[1];
             long want = xy[0].multiply(y).shiftRight(64 * word).longValue();
             long[] row = words(xy[0], y);
             int w = word;
             assertEquals(want, eval(n, row), () -> "reference " + n + " at " + xy[0] + ", " + y);
             assertEquals(want, eval(lowered, row), () -> "lowered word " + w + " at " + xy[0]
                 + " * " + y);
           }
         }
       }

   and four tests: (1) "form N's two words are the product modulo 2^128, a pair by a pair":
   `checkForm(false)`;
   (2) "... and a pair by a long": `checkForm(true)`; (3) the null rule, in the kernel:

       @Test
       @DisplayName("a word is null where any of the four operand words is, read by it or not")
       void nullWhereAnyOperandWordIsNull() {
         for (int word = 0; word < 2; word++) {
           for (int nullAt = 0; nullAt < 4; nullAt++) {
             List<VarkaVectorIR> roots = List.of(node(word, false));
             int length = 24;
             boolean[][] nulls = new boolean[4][length];
             long[][] data = new long[4][length];
             var random = new Random(word * 4L + nullAt);
             for (int i = 0; i < length; i++) {
               for (int col = 0; col < 4; col++) {
                 data[col][i] = random.nextLong();
               }
               nulls[nullAt][i] = i % 3 != 2;     // null on two rows in three, valid on the rest
             }
             var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
             var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
             assertTrue(VarkaKernelChecks.runAndCompareLong("word " + word + ", null in column "
                 + nullAt, e.className(), e.bytes(), roots, 4, new long[0], batch, false, null));
           }
         }
         // A long right: word 1, the null rule over yHi = yLo >> 63 (valid where yLo is), with the
         // null in each of the three real columns in turn.
         for (int nullAt : new int[] {0, 1, 2}) {
           List<VarkaVectorIR> roots = List.of(node(1, true));
           int length = 24;
           boolean[][] nulls = new boolean[4][length];
           long[][] data = new long[4][length];
           var random = new Random(100 + nullAt);
           for (int i = 0; i < length; i++) {
             for (int col = 0; col < 4; col++) {
               data[col][i] = random.nextLong();
             }
             nulls[nullAt][i] = i % 3 != 2;
           }
           var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
           var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
           assertTrue(VarkaKernelChecks.runAndCompareLong("long right, null in column "
               + nullAt, e.className(), e.bytes(), roots, 4, new long[0], batch, false, null));
         }
         // And the reference: one null operand word nulls the word, whichever it is.
         for (int nullAt = 0; nullAt < 4; nullAt++) {
           boolean[] isNull = new boolean[4];
           isNull[nullAt] = true;
           assertTrue(VarkaReference.longValue(node(0, false), new long[] {5, 7, 11, 13}, isNull,
               new long[0]).isEmpty(), "reference, null in column " + nullAt);
         }
       }

   (4) "the canonical text parses back, with and without a long right":

       for (boolean rightLong : new boolean[] {false, true}) {
         for (int word = 0; word < 2; word++) {
           PairMul n = node(word, rightLong);
           String text = VarkaVectorIR.canonical(n);
           assertTrue(text.startsWith("(pmul2:" + word + (rightLong ? ":l" : "") + " "), text);
           assertEquals(n, VarkaCanonicalIr.parse(text), text);
         }
       }

   The suite's comment says why form N needs no check (it is the product modulo `2^128`, which is
   the product where `p1 + p2 <= 38`: `VARKA-362.md` 11.4.2) and that its proof layer is part
   362a3's.
7. **The plan.** `sql/varka/plans/m8/VARKA-362.md`: after "### 10.2 Step 1, the runner's readings
   (27 November 2026)" and directly above the heading "## Decisions taken while the owner was away
   (20 November 2026)", add "### 10.3 362a1: the pair product's node", saying what was built and
   each command of 13.3 with its numbers; no prediction of the row is scored by this part.
   `sql/varka/plans/m8/PLAN.md`, row 362: inside its opening parenthesis, before the first italic
   date, "*30 November 2026*: part 362a1, the `PairMul` node, form N, with its lowering, its
   null rule and its suite, no SQL shape fuses through it yet, built on `varka-362a1-pairmul-node`, `VARKA-362.md` 10.3;". The lead adds the pull request's
   number; do not write "merged". A number with two integer digits and a decimal point in the
   text goes in as an integer or not at all (`dev/varka_quote_check.py`).

**Hand-kept lists (rules 4 and 8 of `plans/README.md`).** A new IR record: the suites that walk
every node type are item 4.1, 4.7, 4.8 and step 5 (`git grep -l -E 'getPermittedSubclasses|a
node type was added' sql/catalyst/src/test` prints nine files: `VarkaLaneFuzz` and
`VarkaNodePropsSuite` need nothing, as their draws and reflective walks reach no `PairMul`;
`VarkaReproductionSuite`, `VarkaSmtNodesSuite`, `VarkaVectorIRSharingSuite`, `VarkaEmitCostSuite`,
`VarkaEmitterBudgetSuite` and `VarkaLaneTypeSuite` are edited; `VarkaWithChildrenSuite` needs
nothing, as above). The tables of `ADDING_AN_EXPRESSION.md` and `ADDING_AN_OPTION.md` stay (no
expression or option is added). `VarkaFamily` and the docs' math paragraph stay: nothing new
fuses. `coverage.json`, `emitted_bytes.json`, `width_audit.json`, the census and the proof files
stay unchanged: after the last run `git diff --exit-code -- sql/varka/coverage.json
sql/varka/emitted_bytes.json sql/varka/width_audit.json sql/varka/plans/m8/census.tsv
sql/varka/proofs` exits 0 (`decimal128.smt2` moves only with part 362a3).

### 13.3 The commands, in order

Write steps 1 to 6 with the loop over the four children left out of `lower(PairMul ...)` (step
2): compile, run command 2 and expect its one failure; then add the loop and continue from
command 1 onward.

1. `catalyst/Test/compile`: `[success]`. **Stop rule:** if it passes while a file of 13.2's
   tables does not name `PairMul`, or fails in a file those tables do not hold, stop and report.
2. **With the null rule's loop left out** (see above), `catalyst/testOnly *VarkaPairMulSuite` must fail in the test "a word is
   null where any of the four operand words is, read by it or not" and in it alone, its message
   naming `word 0, null in column 1` or `column 3` (the high words word 0 does not read); add
   the loop, and it passes. This is the part's planted check, for the one failure
   only this test catches: a kernel that answers a value where the node's rule says null.
3. `catalyst/testOnly *VarkaPairMulSuite`: `Passed: Total 4`.
4. `catalyst/testOnly *VarkaNodePropsSuite *VarkaLaneTypeSuite *VarkaIrFuzzSuite
   *VarkaWithChildrenSuite *VarkaSmtNodesSuite *VarkaEmitCostSuite *VarkaEmitterBudgetSuite
   *VarkaRangeAnalysisSuite *VarkaReproductionSuite *VarkaVectorIRSharingSuite
   *VarkaFuzzTypesSuite *VarkaWideMulSuite`: `[success]`, no failure. If the wide products' fuzz
   test fails under the option matrix's `methodByteBudget=0` or `cse=false` with a size decline,
   set `methodByteBudget` and `cse` in its options as `VarkaDecimalPairSuite.DEEP` does and say
   so in the pull request; never a skip (`VARKA-360.md` 11.5, step 7).
5. `python3 dev/varka_push_check.py` (bare), once the compile passes: its rule R1 names no
   registry missing the node.
6. `dev/varka_regen_generated.sh --all` (bare, through `dev/varka_bg.sh`): `varka regen: done`
   (or the width audit's "owed on its host" line off the laptop); `git diff --exit-code` over the
   files of 13.2's last paragraph exits 0. `emitted_bytes.json` shows no existing shape's bytes
   moved.
7. A second planted check, once, on a copy: `cp C/VarkaDecimalLowering.java <scratch>/`; in
   `lower(PairMul ...)` drop the `cross(n.yHi(), n.yLo(), n.xLo())` term; `catalyst/testOnly
   *VarkaPairMulSuite` must fail in "form N's two words are the product modulo 2^128, a pair by a
   pair" on some pair, the message naming a `lowered word 1`; copy the file back.
8. The checks of `m8/BUILD_SHEETS.md` section 6, steps 1 to 5 (the Java lints, the Scala lint,
   `dev/varka_errorprone.sh`), the commit, `python3 dev/varka_push_check.py` and
   `dev/varka_ops/pre-pr-slot.sh <worktree>` through `dev/varka_bg.sh`.

**Stop rules,** beside `m8/BUILD_SHEETS.md` section 8's: a B0 line that does not print what it
says; the sites of 13.2 differing from master's (B0 line 4); a size count over 705 (the estimate
and a half) or 900; a generated file that moves; a planted check that does not fail as written;
`VarkaVectorIRSharingSuite` or `VarkaLaneTypeSuite` failing in a way step 4.1 or 5 does not
explain.

**Done when** the commands pass and the option matrix passes on the pull request:
`VarkaPairMulSuite` is Total 4, every registry names the node, and no generated file moved.

**Not here:** `VarkaDecimalCompiler`, `words = 4`, a coverage row, the census, a proof layer (362a3
and 362b3), `PlantedFault.COLUMN_ONE_ONE_WORD` (362b1).

The commit: title above, a body, exactly one `Generated-by: <tool> (<model>)` line with your own
tool and model. Stop at the local commit, and report the branch, the commit, each command's
result and the size count. The lead opens the pull request.

### 13.4 What only a JVM settles

- That `x & WordConst(0)` is kept by the emitter's folding and so joins the validity of `x` to
  the word's: command 2 above settles it. If the emitter folds the AND away and the test passes
  without the loop, the loop is dead: stop and report, do not delete it.
- That the register's second row (word 0, two high children ORed in) equals its emitted lane
  calls: `catalyst/testOnly *VarkaEmitterBudgetSuite`. A mismatch of two or four calls is the
  null rule's operations: report it with the numbers; do not change `laneCalls` to fit.
- That form N's word 1 over four columns fuses under `VarkaDecimalPairSuite.DEEP` (13 levels with
  a comparison above it, 11 as a root): command 3's test 3.
