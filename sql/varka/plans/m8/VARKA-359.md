# VARKA-359: The 128-bit decimal lane pair

## 0. What exists now (admission check)

From master at `4e09c1ecfce` and from row 347's two local branches, which hold the code this row
builds on and are not merged: the leaf (step 3, `varka-347-leaf`) and the first reader (step 5,
`varka-347-reader` at `95e8e7fba90`); line numbers below are the reader branch's (27 October
2026; Varka paths under `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/
codegen/` unless named). The row's text is the milestone plan's 2.8 and its 10.3 item 2. Spark's
facts were read in the fork's sources, Arrow's in `arrow-vector-19.0.0-sources.jar`, the JDK's in
`/home/max/proj/openjdk-build/jdk25`.

1. **Spark's reader checks the precision and nothing else above 18.** `ArrowColumnVector` picks
   `DecimalAccessor` for precision above 18 (`ArrowColumnVector.java:207-213`), whose `getDecimal`
   is `Decimal.apply(getObject(rowId), p, s)` (`:496-499`). Arrow's `getObject` turns the sixteen
   bytes into a signed `BigInteger` with no validation (`DecimalUtility.java:46-65`), and
   `Decimal.set(BigDecimal, p, s)` raises `NUMERIC_VALUE_OUT_OF_RANGE` when the value has more
   than `p` digits (`Decimal.scala:119-136`). Every 128-bit pattern is a value, so there is no
   high-word check: the load's one decline is a valid slot with `|u| >= 10^p`, which raises in
   every mode, as 347 found below 19 (`VARKA-347.md` 0, item 3).
2. **The comparisons, choice, negation and `abs` are exact and cannot overflow.** A comparison
   is `Decimal.compare`, by value (`Decimal.scala:482-488`); `=` and `IN` are `equals`, which is
   `compare == 0` (`:490-495`; `predicates.scala:528`, `:570`); `<=>` adds the null rule
   (`:1177-1209`). `UnaryMinus` is `unary_-` (`arithmetic.scala:70`), which rebuilds the value
   through `set` (`Decimal.scala:554-560`) and so cannot fail on a value within its precision,
   since `|-u| = |u|`; `abs` is the same (`:562`). The census's note for `abs` and `negative`,
   "the minimum value overflows", is true for the integral types and false for a decimal.
3. **Two operands of one scale compare as their unscaled values; other scales are rescaled, up
   or down.** `DecimalPrecisionTypeCoercion` casts both sides of a comparison, and the branches of
   a choice, to `widerDecimalType` (`DecimalPrecisionTypeCoercion.scala:138-144`, `:195-205`;
   `TypeCoercionHelper.scala:261-272`): the larger scale, and above 38 digits
   `boundedPreferIntegralDigits` (`DecimalType.scala:148-158`), which keeps the integral digits
   and cuts the scale. So `DECIMAL(38, 10) < DECIMAL(38, 2)` compares at `(38, 2)`, a `HALF_UP`
   rescale down of the first operand (363's division), and `DECIMAL(20, 2) < DECIMAL(20, 4)` at
   `(22, 4)`, a rescale up by `10^2` of a 128-bit value (a 128 by 64 multiply, 361's limbs). Two
   precisions at one scale widen by a cast that keeps the unscaled value, which 347's reader
   already reads as its child (`VarkaDecimalCompiler`, `stripWidening`, line 153).
4. **The IR is one long vector per node, left on the operand stack.** `emitValue` is a post-order
   walk "leaving the node's vector on the operand stack", a shared node parked in one local
   (`VarkaVectorWalk.java:150-170`). The nodes this row needs exist on the long lane: `Compare`
   (`VarkaVectorIR.java:1027`, its ops `LT, LE, GT, GE, EQ` at `:388`, no unsigned one), `IfElse`
   (`:1260`), `IsNotNull` (`:1174`), `IntNeg` with its `abs` flag (`:752`), `IntArith` in `WRAP`
   (`:723`), `BitOp` (`XOR`, `SHR`) and `CondValue`, a condition as 1 or 0 (`:1224`).
5. **347's leaf already loads both words.** `emitDecimalLoad` (`VarkaVectorWalk.java:539-614`)
   loads `a` and `b` at sixteen bytes a row, under `indexInRange` masks in the epilogue, parks them
   in `Slots.decimalTmp` (`Slots.java:302`, keyed by the leaf node), takes the low words by
   `a.rearrange(EVEN, b)` and the high words by the odd shuffle (both built once a body,
   `VarkaBodyEmitter.java:250-263`), and drops the high words after its check. The check folds
   into the body's accumulator through `emitGuardCollect` under `Refusal.DECIMAL_SLOT`
   (`Analysis.java:344-349`), status `STATUS_DECIMAL_SLOT` (`VarkaFusedKernel.java:94`), never
   narrowed by an arm (`Analysis.java:602-610`), and is emitted under a null test as well, since
   Spark's `IS NULL` reads the column. The input is mapped at `length * 16` bytes through
   `decimalInputs` (`Analysis.java:515`, `VarkaBodyEmitter.java:1560-1580`), and the evaluator
   holds the Arrow field to 128 bits and the column's scale (`decimalFieldMatches`, sql/core
   `VarkaLaneArrow.java:168`). All of it serves the pair unchanged.
6. **The registry has one lane per type, and the decimal's storage is already separate.**
   `Info` holds `storageBits` (128 for the decimal) beside an admission
   (`varka/VarkaTypes.java:149-160`); the decimal's admission is `UpToPrecision(LONG, 18, "359")`
   (`:77-88`, `:388-392`), so `lane(DataType)` answers `LONG` for precision 18 or less and empty
   above (`:309-318`), and `declineReason` names this row (`:326-345`). `Info.lane()` answers
   `LONG` for the decimal at every precision (`:168-176`), and `VarkaTimeCompiler`'s long-column
   arm would read any `lane == LONG` column as eight-byte longs, which is why a decimal arm sits
   ahead of it (`VarkaTimeCompiler.java:159-170`), the confusion the owner's note of 27 October
   names. Twelve call sites in four main files ask `VarkaTypes.lane(DataType)`, and five test
   files read it.
7. **The literal table holds one long per slot, and a decimal literal above 18 digits declines**
   naming this row (`VarkaDecimalCompiler`, lines 178-197); so does a comparison or null test of a
   wider type (lines 82-85, `VarkaEmitBudget.java:604` weighs the leaf at 7).
8. **No decimal output exists.** `VarkaLaneArrow` maps `DECIMAL` to `DecimalVector` with a null
   allocator (sql/core `VarkaLaneArrow.java:118`); the 64-bit store is row 157's, not started.
9. **The JDK.** The unsigned long compares are `VectorOperators.ULT`, `ULE`, `UGT`, `UGE`
   (`VectorOperators.java:668-683`): on AVX2 C2 flips the sign bit of both inputs and emits
   `vpcmpgtq` (`x86.ad:7890-7915`), on AVX-512 `vpcmpuq` (`:7917-7981`), on NEON `cmhi` and `cmhs`.
   There is no lanewise multiply-high (`skills/vector-api-and-width.md`). `Math.multiplyHigh` and
   `unsignedMultiplyHigh` are C2 intrinsics (`vmIntrinsics.hpp:181-182`, `library_call.cpp:
   2101-2109`): `imulq` and `mulq` on x86_64 (`x86_64.ad:8713-8737`), `smulh` and `umulh` on
   aarch64, never vectorized by SuperWord. At two long lanes on x86 C2 refuses
   `VectorRearrange` and `VectorLoadShuffle` (`x86.ad:1726-1730`) and every mask load, store and
   cast (`:1734-1744`), so every compare, blend and two-vector rearrange of a pair is the Java
   fallback there, as `m7` row 374 found; aarch64 lowers them.
10. **The census cells say the same.** `VARKA-376.md` 9 and 9.2: the four unsigned long compares
    and `rearrange2` intrinsic and allocation-free at 512 and 256 bits on the laptop and the EPYC
    7763, the Java fallback at 128 bits on x86, intrinsic on the Neoverse N2. 347's slot cells
    (`VARKA-347.md` 10.1) read the de-interleave and its check the same way, 584 to 672 bytes a row
    allocated at 128 bits.
11. **Row 503 declines a long-lane condition at two lanes on x86** (open, branch
    `varka-503-two-lane-decline`, uncommitted there): `VarkaKernelPlan.admit` refuses a condition
    root of a long-driven kernel where `spark.sql.codegen.varka.declineTwoLaneConditions` says the
    host refuses, while projections still fuse, because its measurement found filters losing to
    the row path at two long lanes and projections winning.
12. **The baseline exists for part of the row.** `VarkaDecimalBaselineBenchmark` (row 377,
    #1055) times `DECIMAL(38, 10)` on the row path at 256 and 128 bits on the EPYC 7763: a filter
    `x < y`, a choice, an arithmetic chain and a cast to `(18, 4)`. The comparison costs the row
    path 365 ns a row and the choice 388
    (`sql/core/benchmarks/VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`), a
    `BigDecimal` per value. It has no `IN`, negation, `abs`, `<=>` or null test, no comparison in a
    projection (the form row 503 leaves fused at 128 bits) and no precision between 19 and 37.
13. **Row 489 is ordered before this row** ("Before decimal's lane pair (359)", the node
    descriptor) and is not started; row 497 (one `IN` arm keyed on the registry's lane) is open.

### What differs from the row text and the milestone plan

- **No pair node.** A pair is two long values, each an ordinary node; the pair exists in the
  compiler only (2.2). "One node, one lane" holds, and risk 4 of the milestone plan (the shape
  key, the budget and the reference evaluator learning a value that is not one lane) does not
  arise. The cost is two to five nodes per decimal operator.
- **The load's check is `|u| < 10^p` alone** (item 1): there is no high word to check.
- **Unequal scales above 18 are not this row's** (item 3): they need 360's rescale up and 363's
  rescale down, and decline naming them. Question 1.
- **The census counts nothing for the comparisons and choices when this row lands** (section 6),
  contrary to the note 347's reader wrote ("counts fused with 359's wider ones"). Question 2.
- **The scalar arm is a measured arm, not necessarily an emitted one** (2.1). Question 3.
- **Row 489 comes first in practice**: it is being built now, and 359a starts only after the
  baseline and the spike, so the order of the milestone plan holds with no wait. The design adds
  one leaf and four compare operators, so it depends little on 489 either way.

## 1. Goal and non-goal

A `DECIMAL(p, s)` column with `19 <= p <= 38` and `s >= 0` is read by a kernel from Arrow's
sixteen-byte slots as two long values per row, the low and the high word, with every batch Spark's
reader would raise on declined; compared, tested for null, chosen, negated, `abs`-ed and stored, at
one scale, with answers equal to Spark's. Before any of it, the three representations are measured
against each other (2.1). Not this row: arithmetic and `CheckOverflow` over sums and products
(360 to 363), the casts (364), unequal scales above 18 (360, 363), `hash` (337), the 64-bit store
(157), a negative scale.

## 2. Design

### 2.1 The three representations, and the measurement that picks

- **The de-interleaved pair (P).** Two long vectors per lane group, the low words and the high
  words, one row per lane; 347's load and the inverse interleave at the store. Every operator is
  lanewise, its carry or borrow a compare in the same lane.
- **Adjacent lanes (A).** The slots loaded as they lie, `(lo0, hi0, lo1, hi1, ...)`, half a row
  per lane; no shuffle at the load or the store, but every result that crosses words crosses a
  lane: a compare combines an even lane's unsigned result with its odd neighbour's (Highway's
  `Lt128`, about five operations, `READING_HIGHWAY.md` 3.5, after XORing the high lanes' sign bit
  so one unsigned compare serves both words), a borrow moves up a lane, and a row's condition is
  one bit of two lanes, compressed (`Long.compress`) to meet a long column's mask.
- **The scalar loop (S).** A per-row loop inside the kernel reading `lo` and `hi` at `16 * i` and
  computing in `long`s: `Long.compareUnsigned`, and for the arithmetic `Math.multiplyHigh` and
  `unsignedMultiplyHigh` (item 0.9), with no de-interleave.

**The admission check, step 2, before any engine code** (the milestone plan's 10.3 item 2). A
hand-written spike, as row 329's #977 was: `VarkaDecimalPairSpikeBenchmark` (catalyst, test
side, no emitter), each loop checked against `BigInteger` before it is timed and driven to level-4
code first, over the ladder of `VarkaDecimalLoadBenchmark`'s rows (in L2, in L3, past L3), at 512,
256 and 128 bits. Its loops, in P, A and S:

1. this row's operators over one column pair: the load with its `10^p` check alone; `x < y` into a
   selection word; `-x` and `abs(x)` stored; `CASE WHEN x < y THEN x ELSE y END` stored;
2. the milestone plan's three: the 128 by 128 product into 256 bits (P by sixteen `vpmuludq` of
   2.8; S by `multiplyHigh` and `unsignedMultiplyHigh`), the product's `10^38` check, and the
   `HALF_UP` rescale of a 128-bit value by `10^6` (P by 363's magic multiply; S by the same
   constants in scalar). The rescale is 363's design written twice and is the most speculative
   loop, so it is held to one `k`; the product and the check are 362's.

The verdict, per width and host, names the form each operator family takes. **P is built where
it wins** (this row's operators), A only if it beats P by the owner's margin on this row's
operators, and the arithmetic verdicts go to rows 361 to 363 as their admission readings. The
spike's loops stay committed as the reference arm; whether S is also emitted is question 3. The
runs are the laptop at 512, 256 and 128 bits (`MaxVectorSize`), whose datapath is 256 bits wide
so its 512-bit numbers are double-pumped and labelled so, and `benchmark.yml` on the EPYC 7763 at
256 and 128; `benchmark.yml` has no Arm runner, so the Neoverse N2 reading is the census's cells
only. *Corrected 8 November 2026:* it has one now, its `runner` input taking `ubuntu-24.04-arm`, a
Neoverse N2 (row 575), and a run of `VarkaDecimalPairSpikeBenchmark` there committed its results as
`2095329e157` on the fork branch `varka-359-arm-results`, now
`VarkaDecimalPairSpikeBenchmark-jdk25-runner-arm-128bit-results.txt` with its provenance file,
read in 10.1.

### 2.2 The IR: words, not pairs

A pair value is a compile-time record in `VarkaDecimalCompiler`, `Pair(VarkaVectorIR lo,
VarkaVectorIR hi, DecimalType type)`, never an IR node. Its words are long-lane nodes:

- **The leaf** `DecimalWord(int ordinal, Word word, int precision)`, `Word` being `LOW` or
  `HIGH`, precision 19 to 38, on the long lane, rendering `decw:<ordinal>:lo:p<precision>` (or
  `:hi:`), so it shares no class with 347's `dec:` leaf or a `BIGINT` column. The two words of one
  column share one load: `Slots.decimalTmp` is keyed by the ordinal for this leaf, and the first
  word a body emits loads `a` and `b`, takes both rearranges, arms the check and parks the other
  word, which its sibling loads. A body split into groups by the budget loads again in each group
  that reads the column, as 347's `perGroupBodiesUnderTheBudget` requires of the shuffles.
- **A 64-bit decimal widened to the pair** is `Pair(x, BitOp(SHR, x, 63))`: sign extension, an
  existing node. This serves an operand of precision 18 or less meeting a wider one at one scale,
  `d18 < d38`, which coercion casts to the wider type; the value-position cast stays 360's.
- **A literal** is two long-table slots, the unscaled `BigInteger`'s low and high words.
- **The one IR extension**: `CompareOp` gains `ULT`, `ULE`, `UGT` and `UGE`, lowered to the
  `VectorOperators` of the same names, evaluated by the reference with `Long.compareUnsigned`,
  drawn by the IR fuzzer's grammar in a sequence of its own seed. No SQL expression maps to them.
  Row 360's carry, `ULT(sum.lo, a.lo)`, is the same node.

Every pair kernel is long-driven; a pair in an int-driven kernel is refused, as 347's leaf is
(`VarkaVectorWalk.java:543-546`).

### 2.3 The registry: a type's lane apart from its storage

The owner's note of 27 October: a consumer must not take "long lane" to mean "an eight-byte long".
Concretely:

- `Info.storageBits` becomes `Storage`, a closed type: `Plain(int bits)` (a value in its own
  width), `Bitmap` (`BOOLEAN`) and `DecimalSlot` (sixteen bytes, low word first).
- The admission's answer for one `DataType` becomes a `Read`: `Lanes(LaneType lane, int words)`
  over a `Storage`. Every type but the decimal is `Lanes(lane, 1)` over `Plain`; the decimal is
  `Lanes(LONG, 1)` over `DecimalSlot` for precision 18 or less and `Lanes(LONG, 2)` over
  `DecimalSlot` above. `UpToPrecision` becomes `ByPrecision`, a list of `(maxPrecision, words)`
  bands with the long lane, so `declineReason` names a band's row and the negative scale.
- `VarkaTypes.lane(DataType)` answers only for `Plain` storage, so `VarkaTimeCompiler`'s long
  column arm can no longer see a decimal; the decimal compiler asks `read(DataType)`. `Info.lane()`
  becomes `Info.lanes()`, the lanes a kernel loads in, for the warm-up and `types.tsv`.
- `types.tsv` gains `storage` and `words` columns; `dev/varka_new_lane.py`, `VarkaLaneArrowSuite`,
  `VarkaTypeConformance`, `VarkaArrowSource` and `VarkaCoverageDifferentialSuite`, which read the
  table, follow. Every consumer of `lane(DataType)` and `storageBits` is listed in the step's
  pull request, in the main and the test source sets, each with the answer it now gets.

No emitted byte moves: the registry is compile-time data.

### 2.4 The load, its check, and the store

The load is 347's, item 0.5, unchanged in its loads, shuffles, epilogue masks, segment mapping,
status bit, field check and null-test rule. The check differs: a valid slot declines where
`u > 10^p - 1` or `u < -(10^p - 1)`, each a 128-bit signed compare against a constant pair
(at `p = 19` the upper bound's high word is 0 and its low word has the sign bit set, since
`2^63 < 10^19 - 1 < 2^64`, so the unsigned low compare carries the check there, and the lower
bound's high word is -1 over a low word with the sign bit clear; from `p = 20` the upper bound's
high word is positive):

    gt128(u, c) = GT(u.hi, c.hi) | (EQ(u.hi, c.hi) & UGT(u.lo, c.lo))

two such compares and one `or`, eleven lane calls against 347's six, under `emitGuardCollect`
as there.
This check is the row's "`10^p` overflow check per lane group": a condition over a lane group's
two words, folded once a body. Its first disposition is the load's decline; 360 reuses the same
condition for `CheckOverflow`, whose LEGACY answer is a null and needs the null disposal rows 332
and 343 share (`VARKA-343.md` 0, item 2).

**The store** is the inverse: `lo.rearrange(ZIP_LOW, hi)` and `lo.rearrange(ZIP_HIGH, hi)`, two
two-vector rearranges with prologue shuffles, then two stores (masked in the epilogue). An output
of a decimal type binds two roots, the two words, to one `DecimalVector` output, and the words'
validity is one word (both derive from the same inputs; `Analysis` refuses a pair whose two words
differ in it). Row 157's 64-bit store is the same interleave with `hi = lo >> 63`; whichever row
lands first builds `VarkaLaneArrow`'s decimal allocator and the output binding, and the order of
the milestone plan's 4.1 puts 157 first.

### 2.5 The lowerings

Lane calls per lane group of P, the leaves' loads and rearranges counted once per column above:

| form | lowering over words | calls |
|---|---|---|
| `x = y` | `EQ(x.hi, y.hi) & EQ(x.lo, y.lo)` | 3 |
| `x < y` | `LT(x.hi, y.hi) \| (EQ(x.hi, y.hi) & ULT(x.lo, y.lo))` | 5 |
| `x <= y` | as `<` with `ULE` | 5 |
| `>`, `>=` | the operands swapped | 5 |
| `x <> y` | `NOT(x = y)`, as 347's reader builds it | 4 |
| `x <=> y` | `NullSafeEqual` on each word, joined by `AND` | 3 |
| `x IN (c1..ck)` | an `OR` chain of `x = ci`, two slots per literal | `4k - 1` |
| `IS [NOT] NULL` | `IsNotNull` over either word, the check emitted under it | 1 |
| choice | `IfElse` on each word, one shared condition | 2 |
| `greatest`, `least` | `IfElse` on each word under `b IS NULL OR (a IS NOT NULL AND a >= b)` | 11 |
| `-x` | `lo' = -lo`; `hi' = (hi XOR -1) + CondValue(EQ(lo, 0))` | 6 |
| `abs(x)` | `IfElse(LT(x.hi, 0), -x, x)` on each word | 9 |

The borrow of the negation is the only carry here: `-u = ~u + 1`, and the `+ 1` carries into the
high word exactly where `lo = 0`. The three-valued rules hold word by word: a null row makes every
word's compare unknown, and `unknown OR (unknown AND unknown)` is unknown. A comparison by a
subtraction's sign was considered and rejected: `|x - y|` reaches `2 * 10^38 - 2`, past `2^127`.
The counts above are written from the lowerings and registered by `dev/varka_emit.sh` when built.

### 2.6 At 128 bits, under row 503's rule

At two long lanes on x86 every pair operator is the Java fallback (items 0.9, 0.10), and a pair
kernel is long-driven, so row 503's rule applies as it stands: a decimal comparison as a filter
conjunct or a selection output declines there by construction, and a projection - a choice, a
negation, `abs`, a comparison as a value - fuses and is measured against the row path, which costs
365 ns a row at `(38, 10)` (item 0.12). If a projection loses there, it declines by the same
mechanism with its measured reason, a recorded refusal with `m10/SCOPE.md` item 101 as its scope
item. On aarch64 the pair fuses at 128 bits (the N2's cells all intrinsic).

### 2.7 Compiler, reference, cost, warm-up

`VarkaDecimalCompiler` builds the pairs and the table of 2.5 in its condition and value arms,
which today decline above 18 naming this row; `VarkaTimeCompiler`'s decimal arm narrows to the
forms still owed. The reference evaluator needs nothing beyond the unsigned compares. The cost
model gets a feature for the word leaf, on row 352's awaiting-refit list, and the budget a weight
row. The warm-up's long block gains the zip shuffles and the unsigned compares, held by
`VarkaWarmupReachSuite`.

## 3. Tests and proofs

1. **The slot table** (`VarkaDecimalLoadSuite`'s pair half, `ownJvm`), at 2, 4 and 8 long lanes,
   precision 19, 20, 30 and 38, lengths 1, 3, 37 and 64, both bodies: `10^p - 1` and
   `-(10^p - 1)` pass, `10^p`, `-10^p`, `2^127 - 1` and `-2^127` decline, in the first group, a
   middle one and the last row, valid and under a null (which never declines); the oracle reads
   the same vector through `ArrowColumnVector.getDecimal`.
2. **The word edges**, through each operator of 2.5 against `BigDecimal`: a low word with its sign
   bit set under a high word of 0 (where a signed low compare is wrong), `lo = 0` under each high
   word (the borrow), equal high words with low words either side of `2^63`, `hi = -1`, and every
   null pattern of a pair.
3. **The SMT proofs**, `sql/varka/proofs/decimal128.smt2` under Z3 and cvc5, over integers in 2.8's
   two layers. The ring layer: with `v = hi * 2^64 + lo` for `hi` in `[-2^63, 2^63)` and `lo` in
   `[0, 2^64)`, the lowering of `<`, `<=`, `=` and `<=>` equals the integer comparison of the two
   values, and for each `p` from 19 to 38 the check's two compares against the constant pair hold
   exactly when `|v| <= 10^p - 1`. The carry layer: the words as emitted, Java's wrapping stated by
   `mod 2^64` and an unsigned compare as the compare of the words read `mod 2^64`, the borrow as
   `ite(lo = 0, 1, 0)`, never a bitwise operation on a negative; negation and `abs` give `-v` and
   `|v|` for every `|v| <= 10^38 - 1`, with no wrap. All linear; there is no limb product in this
   row. The file's solver times are stated before and after, against risk 5.
4. **Coverage rows**, a "DECIMAL lane pair" family over `d19` (`DECIMAL(19, 2)`), `d38` and `d38b`
   (`DECIMAL(38, 2)`) and `d3810` (`DECIMAL(38, 10)`, the baseline's type), the fixtures derived
   from `l` and `l2` so both words carry bits and both signs and every value stays within its
   precision: the six comparisons, `<>`, `<=>`, a literal wider than a long, `d18b < d38` across
   the boundary at one scale, `IN`, both null tests, `CASE`, `coalesce`, `greatest`, `least`,
   `-d38` and `abs(d38)` as outputs, each naming its verification for row 490's check
   (`decimal128.smt2`'s sections, or `differential`). The flipped tests: `VarkaTypesSuite`'s
   decline now for a negative scale only.
5. **The conformance suite.** `VarkaTypeConformance` builds four- and eight-byte batches and reads
   a value as a long (the reader branch's step 5, its departure 2), so this row teaches it
   sixteen-byte slots and a `Decimal` oracle and lands `VarkaDecimalConformanceSuite` over both
   representations, discharging the registry's `Owed("Decimal", "348")`. Question 4.
6. **The differential and the matrix**: the coverage differential over every fixture under both
   consumers, the golden suite's Varka arm, and the option matrix dispatched on the branch.
7. **The generated files** in `ADDING_A_TYPE.md`'s order. `emitted_bytes.json` adds the new rows
   and moves no existing shape; `width_audit.json`'s 128-bit column records the refusals of 2.6.

## 4. The baseline, and predictions

**The baseline first, its own pull request on the unchanged code.** Row 377's class covers this
row's filter and choice at `(38, 10)`. It gains, at `(38, 10)` and at `(20, 2)`: `x IN (c1, c2,
c3)` and `x <=> y` as filters, `x IS NULL` as a filter, `-x < y` and `abs(x) < y` as filters
(a lone negation is as fast as a copy, row 482's lesson), and `x < y` as a projected value, the
form row 503 leaves fused at 128 bits. Run on the EPYC 7763 at 256 and 128 bits, committed beside
the class's files.

Predictions, registered before the spike and the build:

1. **The spike, this row's operators:** P beats S by 2 to 4 times in L2 at 512 and 256 bits, and
   they come within 2 times of each other past L3, where reading sixteen bytes a row binds both.
   P beats A for every operator with a compare, and A ties or wins the bare choice and store.
2. **The spike at 128 bits on x86:** S beats P and A by 5 to 20 times, both of these being the
   allocating fallback.
3. **The spike's arithmetic:** for the product, S beats P at 256 bits on AVX2 (no 64-bit vector
   multiply) and P beats S at 512; the `10^38` check, P by 2 to 4 times at 512 and 256; the
   rescale, a tie at 256 and P ahead at 512.
4. **The build against the baseline** at 256 bits: the comparison filter and the choice 10 to 50
   times faster than the row path, which pays a `BigDecimal` per value.
5. **At 128 bits on x86:** the filters decline (2.6); the projections still beat the row path, by
   2 to 5 times.
6. **No existing shape's bytes move**; the `option_arms` digests move only if an option is added.

## 5. Order, files and size

1. **The baseline addition** (4), its own pull request. Done (31 October 2026): merged as
   `f0c1ab11c45`, its 24 sections' runner results committed in
   `VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` (256 bits, run 41235267549)
   and its `-128bit` companion (`-XX:MaxVectorSize=16`, run 41237311797), both on `2297f833e3b`;
   none fuses, and each section's two arms tie.
2. **The spike** (2.1), its own pull request: the benchmark, its results files, the verdict in
   section 10 of this file, and census cells for the unsigned compares over slots if the loops
   need any the census lacks.
3. **359a, the pair's reading half:** the unsigned `CompareOp` members, the registry's lane and
   storage (2.3), the word leaf, its load and check, the comparisons, `<>`, `<=>` and the null
   tests, the literal pair, the sign extension at one scale, the proof file, the slot table, the
   coverage rows of those forms, the conformance suite's sixteen-byte slots.
4. **359b, the value half:** the store and the output binding, `IN`, the choices, negation and
   `abs`, their coverage rows, the measurement against the baseline at both widths and 512 on the
   laptop, and the verdict with 503's rule applied.

| file | what |
|---|---|
| `varka/VarkaVectorIR.java` | `DecimalWord`, the unsigned `CompareOp` members, canonical form |
| `varka/VarkaTypes.java` | `Storage`, `Read`, `ByPrecision`, the entry |
| `varka/Analysis.java`, `varka/Slots.java` | the shared load by ordinal, the pair output's word |
| `varka/VarkaVectorWalk.java`, `varka/VarkaBodyEmitter.java` | the check, the store, the zips |
| `VarkaDecimalCompiler`, `VarkaConditionCompiler.java`, `VarkaTimeCompiler.java` | 2.5's forms |
| `VarkaOutputSpec.java`, `CompiledVarkaProjection.java` | an output of two roots |
| `VarkaLaneArrow.java`, `VarkaEvaluatorBase.java` (sql/core) | the allocator, the output vector |
| `varka/VarkaEmitBudget.java`, the cost register, the warm-up | weights, features, reach |
| `sql/varka/proofs/decimal128.smt2`, `VarkaProofFiles.java` | section 3 item 3's claims |
| tests | slot table, word edges, coverage rows, conformance suite, fuzz sequence |
| benchmark | the baseline addition, `VarkaDecimalPairSpikeBenchmark`, their results files |
| generated | `coverage.json`, `docs/sql-varka.md`, `width_audit.json`, `emitted_bytes.json` |
| generated | `types.tsv`, `census.tsv` |

**Size: large, in four pull requests.** The baseline addition about half a day; the spike about
two days; 359a about four (the registry change touches every reader of the table, item 0.6); 359b
about three. The test time added: the slot table and word edges at four precisions and three lane
counts are of the size of 347's, which runs in seconds; the proof file is priced from its spiked
form, at VARKA-245's observed ratio in the calibration table, under ten seconds per solver. It rests
on row 347 (steps 4 and 6 open, its branches unmerged), 348 for the unequal scales below 19, 157
for the 64-bit store, and 503 for the 128-bit rule.

## 6. What it unlocks in the census

The census counts a decimal pair fused only when it fuses at every precision up to 38, both
representations (the milestone plan's 2.8, as row 347 step 5 found), so no decimal pair counts
until this row lands; and a pair is every form a query can give it, unequal scales included.
Of the census's 68 decimal pairs:

- **4 count when this row lands**, given 347's reader for the first two and 348 and 157 for the
  64-bit half of the last two: `isnull`, `isnotnull`, `negative`, `abs`. Their forms carry no
  coercion.
- **22 fuse at one scale here and count only after 360 and 363** (the rescale up and the capped
  rescale down of item 0.3), with 348 and 157 below 19: the comparisons `=`, `==`, `<`, `<=`, `>`,
  `>=`, `<=>`, `equal_null`, `in`, `in_set` and `between` (333's rewrite), and the choices
  `coalesce`, `if`, `when`, `ifnull`, `nvl`, `nvl2`, `nullif`, `nullifzero`, `zeroifnull`,
  `greatest`, `least`. Even `nullifzero` and `zeroifnull` rescale: their literal 0 is
  `DECIMAL(1, 0)`, and over `DECIMAL(38, 38)` the wider type is capped at `(38, 37)`.
- **42 are other rows'**, to which this row gives the load, the store and the `10^p` check:
  arithmetic and its `try_` forms (360 to 363), `%`, `mod`, `pmod`, `try_mod` (363), the rounding
  functions (351, 363), the ten casts and `try_cast` (350, 364, 366), `hash` and `xxhash64` (337),
  `check_overflow` (349, 360, 363), the five functions over decimal seconds (351), the interval
  products and quotients (349), `unscaled_value` (349, precision 18 or less by Spark's own rule),
  and `positive`, `known_not_null` and `try_eval` (333, 330).

So the row moves the fused pair count by 4, and the census's notes on the 22 are corrected in
359a's pull request to name 360 and 363 instead of "counts fused with 359's wider ones".

## 7. Out of this row, and declines that stay

Out: 2.8's arithmetic (360 to 363) and the arithmetic arms of the spike, which only inform them;
the casts (364); `hash` (337); a NEON host with no SVE (not in the census); a big-endian host.

Declines that stay, each naming its row: unequal scales above 18 (360, 363), a decimal in an
int-driven kernel, a negative scale (2.8), an Arrow field of another width or scale, and at two
long lanes on x86 every decimal condition root (503) and any projection the measurement shows
losing there.

## 8. Questions for the owner

Answered by the owner on 27 October 2026: (a) to all four - unequal scales above 18 decline
naming 360 and 363, a pair counts only when its unequal scales fuse too, the scalar loop stays the
measured reference arm, and this row teaches the conformance suite sixteen-byte slots.

1. **Unequal scales above 18.** (a) Decline them naming 360 and 363, as 347 declined unequal
   scales naming 348. (b) Build the rescale up here. *Recommended: (a)*: the rescale up of a
   128-bit value is a 128 by 64 multiply and the capped rescale down is 363's division, neither of
   which this row has, and both rows own them already.
2. **The census rule at unequal scales.** The milestone plan's 2.8 already counts a decimal pair
   only when it fuses at every precision up to 38; it does not say whether unequal scales are part
   of "every form". (a) They are, so this row moves 4 pairs and the 22 wait for 360 and 363. (b) A
   pair counts at one scale. *Recommended: (a)*: a user's query at two scales would still reach
   the row path, and the done-when's share claims the row engine's answer for every form.
3. **The scalar arm.** (a) The spike's loops and the reference evaluator are the reference arm, and
   S is emitted only at a width where the spike shows it beating both P and the row path, as a
   row of its own. (b) Emit S in this row as an option arm everywhere, the default where it wins.
   *Recommended: (a)*: an emitted per-row loop is a new emission mode (a scalar subtree feeding a
   vector kernel through a scratch word), and prediction 2 places its only win at 128 bits on x86,
   where 503's rule already decides what fuses. The standing rules to build competing designs and
   keep losing option arms are met by the spike, which builds all three forms and stays committed;
   what (a) defers is a new emission mode, not an arm of an existing one.
4. **The conformance suite.** (a) This row teaches `VarkaTypeConformance` sixteen-byte slots and
   lands the decimal suite over both representations. (b) Leave it to 348. *Recommended: (a)*:
   this is the row that makes a type's lane differ from its storage, and the contract is where
   that difference is held for every check.

## 9. Done when

Row 359's text holds, with the corrections above: the spike's verdict is committed per width
before the build; at every precision from 19 to 38 the comparisons, `<>`, `<=>`, `IN`, the null
tests, the choices, negation and `abs` fuse at one scale with coverage rows, and the store writes
the pair; the slot table and the word edges pass; `decimal128.smt2` proves the comparisons, the
`10^p` check, the borrow, negation and `abs` in both layers under both solvers; the decimal
conformance suite passes under question 4's answer; the bytes oracle is unchanged for every 64-bit
shape; the measurement against the baseline is committed at both widths with its predictions
scored; and the PR build and the option matrix pass.

## 10. Outcome

(Written when the work lands; the spike's reading is below.)

### 10.1 Step 2: the spike's reading, the laptop beside the EPYC 7763

*1 November 2026, at `5c660201b35`. The laptop (AMD Ryzen AI 9 HX PRO 370, JDK 25.0.4.1, pinned
to the four fast cores, both heavy locks held, canary ok) at `-XX:MaxVectorSize=64`, `32` and
`16`, written to `sql/catalyst/benchmarks/VarkaDecimalPairSpikeBenchmark-jdk25-laptop-results.txt`
and its `-laptop-256bit` and `-laptop-128bit` companions, each with a provenance file. The EPYC
7763 columns are the two `-runner-epyc7763` files of #1250, as committed at `9c9f6ef5895` (360s replaced them on 1
December 2026). The laptop's datapath is 256 bits
wide (`dev/varka_datapath.sh` read 512:256 as 1.14 against a 256:128 control of 2.01), so its
512-bit column is eight long lanes issued as two 256-bit halves: double-pumped, not a wider
machine. The canary and the datapath probe ran once, before the three widths; each width's provenance file
records the machine's load at its own start (1.15 at 512 bits, 1.10 at 256, 1.60 at 128), so the
128-bit run, the last of the three, has no idle check of its own. Its columns are read only for
the 2x to 3x gap between A and P, which no such load explains, and decide nothing.*

Nanoseconds a row, P / A / S (the arithmetic P / S), from the files' `Per Row(ns)` column:

| section | rung | laptop 512 | laptop 256 | laptop 128 | EPYC 256 | EPYC 128 |
|---|---|---|---|---|---|---|
| the load and its 10^38 check | in L2 | 0.4 / 0.4 / 0.6 | 0.5 / 0.7 / 0.6 | 63.3 / 32.7 / 0.6 | 0.9 / 1.5 / 1.6 | 135.3 / 66.9 / 1.6 |
| | in L3 | 0.4 / 0.4 / 0.8 | 0.5 / 0.7 / 0.8 | 65.2 / 33.0 / 0.8 | 0.9 / 1.5 / 1.8 | 137.5 / 67.0 / 1.8 |
| | past L3 | 0.4 / 0.4 / 0.9 | 0.6 / 0.7 / 0.9 | 63.7 / 32.7 / 0.9 | 1.1 / 1.6 / 1.9 | 136.3 / 66.6 / 1.9 |
| `x < y` into a selection word | in L2 | 0.3 / 0.3 / 0.6 | 0.3 / 0.5 / 0.6 | 71.0 / 20.7 / 0.6 | 1.0 / 1.0 / 1.4 | 165.2 / 43.7 / 1.4 |
| | in L3 | 0.3 / 0.3 / 4.3 | 0.3 / 0.5 / 4.4 | 73.8 / 23.2 / 4.5 | 1.1 / 1.0 / 5.9 | 168.7 / 44.7 / 5.9 |
| | past L3 | 0.6 / 0.6 / 4.7 | 0.6 / 0.6 / 4.6 | 72.1 / 23.7 / 5.5 | 1.5 / 1.5 / 6.2 | 168.7 / 45.2 / 6.3 |
| `-x` stored | in L2 | 0.2 / 0.1 / 0.5 | 0.3 / 0.2 / 0.5 | 60.7 / 30.5 / 0.5 | 1.0 / 0.6 / 0.7 | 143.2 / 68.0 / 0.7 |
| | in L3 | 0.3 / 0.2 / 0.5 | 0.3 / 0.3 / 0.5 | 62.0 / 30.4 / 0.5 | 1.1 / 0.6 / 0.8 | 143.4 / 67.4 / 0.8 |
| | past L3 | 0.7 / 0.7 / 0.8 | 0.7 / 0.7 / 0.8 | 60.7 / 30.2 / 0.8 | 1.3 / 1.1 / 1.2 | 142.8 / 67.8 / 1.3 |
| `x * y` into 256 bits | in L2 | 2.0 / 3.2 | 2.2 / 3.2 | 56.8 / 3.3 | 5.4 / 7.1 | 142.9 / 7.0 |
| | in L3 | 2.2 / 5.3 | 2.4 / 5.3 | 57.9 / 5.4 | 5.5 / 10.6 | 143.1 / 10.6 |
| | past L3 | 2.6 / 5.6 | 2.8 / 5.6 | 57.6 / 6.9 | 5.6 / 10.9 | 141.8 / 11.0 |
| `HALF_UP` of `x / 10^6` | in L2 | 2.2 / 3.4 | 2.5 / 3.6 | 112.8 / 3.7 | 5.5 / 7.0 | 232.9 / 7.1 |
| | in L3 | 2.2 / 7.9 | 2.5 / 8.4 | 116.9 / 8.3 | 5.6 / 13.1 | 233.1 / 13.1 |
| | past L3 | 2.3 / 7.9 | 2.5 / 7.9 | 114.3 / 8.4 | 5.6 / 14.0 | 233.1 / 14.0 |

At the laptop's speeds the one-decimal `Per Row(ns)` column cannot separate P from A, so the rule
below is read on the `Rate(M/s)` column, which the harness derives from each arm's best time: the
comparison by minimums AGENTS.md asks for.

**The rule** (the 359a plan's 11.3, on the load and `x < y` at the in-L3 and past-L3 rungs):

- *A against P, at 512 bits:* the load is P's, 2771.8 against A's 2643.3 M rows/s in L3 and
  2565.8 against 2433.2 past it; `x < y` is A 3511.4 against P 3206.4 in L3 and a tie past it,
  1693.6 against 1698.3. Nowhere near 1.3x, and P leads the load. *At 256 bits:* P leads the load,
  1882.6 against 1417.4 and 1814.0 against 1392.6, and `x < y`, 3006.7 against 2050.5 in L3, ties
  past L3 at 1711.6 against 1655.8. Rule 2 does not hold at either width.
- *S against P, at 512 and 256 bits:* S is slower on both sections at both rungs (the load
  1205.8 against 2771.8 in L3 at 512, `x < y` 226.0 against 3006.7 in L3 at 256). Rule 3 does
  not hold.
- *At 128 bits* A beats P on both sections at both rungs by about two to three times (the load
  30.3 against 15.3 M rows/s in L3, `x < y` 43.1 against 13.6), so rule 2's words, read alone,
  are met there - as they already are by the EPYC's 128-bit column (67.0 against 137.5 ns a row
  on the load). Both are two-lane x86 columns where P and A are the Java fallback and S runs at
  the speed of the wider widths; the 359a plan's 11.4 decides that case (every 359a condition
  declines there, S is a row of its own), and its 11.3 (amended on 7 November 2026 to say so)
  limits rule 2 to widths of more than two long lanes, so neither x86 host's 128-bit column
  triggers the ask. That limit is a reading of the rule the owner has not yet confirmed; the pull
  request that merges this plan asks for it. The aarch64 128-bit column, where the pair runs
  natively, is not among those columns: it has no reading yet and 359a measures it (11.3,
  11.8 point 5).

**Verdict: build P.** Neither A nor S wins by the rule's margin at 256 or 512 bits on either host;
the laptop's 512-bit column, double-pumped on its 256-bit datapath, agrees with its 256-bit one.
The reading also shows the arithmetic travelling as section 2.1 expects: P's product and rescale
lead S at 512 and 256 bits on the laptop as on the EPYC (2.2 against 5.3 and 2.2 against 7.9 ns a
row in L3 at 512), and S leads everything at 128 bits.

**The aarch64 column at 128 bits** (8 November 2026). Run 42437050350 of `benchmark.yml` on the
`ubuntu-24.04-arm` runner (row 575; the file's processor line is empty, the job's runner label
is the source), committed as `VarkaDecimalPairSpikeBenchmark-jdk25-runner-arm-128bit-results.txt`
with its provenance file. NEON is 128 bits wide, so this is the two-lane column where the pair
runs natively (the width rule's case), the one 128-bit column the decision rule's
replan clause is applied to. By `Rate(M/s)`:

- *A against P:* the load is P's, 430.1 against 93.3 M rows/s in L3 and 410.5 against 93.1 past
  it; `x < y` is P's, 475.2 against 182.8 and 435.6 against 181.7. A is 2.4 to 4.6 times slower,
  so rule 2 does not hold and the aarch64 case asks for no replan.
- *S against P,* read for the record (rule 3 names only 256 and 512 bits): S leads the load,
  530.8 against 430.1 in L3 and 503.0 against 410.5 past it, 1.23 times, under the 1.3x margin
  and so a tie by rule 4; P leads `x < y`, 475.2 against 220.2 and 435.6 against 213.1.

**Verdict on aarch64: build P**, as on x86. The arithmetic reads as on the 128-bit x86 columns
only in part: S leads the product into 256 bits (6.4 against 12.8 ns a row in L3) and the
`HALF_UP` rescale (8.4 against 13.3), but P leads the product's `10^38` check (2.9 against 4.8),
readings that travel to rows 361 to 363 as their admission inputs on Arm.

### 10.2 359a, part 1: the layout-free base (6 November 2026)

*Branch `varka-359a-pair2`, from master at `511bb552070`; local commits only. The first local
attempt (`varka-359a-pair`, 1 and 2 November) built all of 359a in one 6000-line branch against a
master that has since moved (row 503's two-lane decline, row 157's store, row 348's rescales); this
re-lands it in parts under the 1000-line cap, ported by hand where master moved. The verdict of
10.1 stands: P is built.*

Part 1 is 11.5 items 1 to 3, which hold whatever layout carries the words and move no emitted
byte:

1. **The registry** (11.5 item 1). `Info.storageBits` is now `Storage` (`Plain`, `Bitmap`,
   `DecimalSlot`); `VarkaTypes.read(DataType)` answers a `Read.Lanes(lane, words, storage)`; the
   decimal's admission is `ByPrecision` over two `Band`s, 18 digits and one word (row 347, read)
   and 38 digits and two words (row 359, owed). `lane(DataType)` answers only for plain storage,
   so `VarkaTimeCompiler`'s long-column arm cannot take a decimal for eight-byte longs. The
   decimal compiler's column test asks `read`. Row 157's output decline keeps its messages, now
   read off the bands (`ByPrecision.oneWordPrecision`). `types.tsv` gains `storage` and `words`.
2. **The unsigned compares** (item 2). `CompareOp` gains `ULT`, `ULE`, `UGT` and `UGE`; a `Compare`
   refuses one over a floating lane and a `BoolCompare` refuses them all. The walk already emits
   a compare by its operator's name and the budget weighs them as any integral compare. The
   reference orders them by `Long.compareUnsigned`. The committed corpora draw
   `CompareOp.signed()`, so nothing they draw moves; the unsigned ones have a long-lane draw of
   their own (`UNSIGNED_FUZZ_SEED`), and their cost features are on row 352's refit list.
3. **The ring layer** (item 3), `proofs/decimal128.smt2` from `VarkaProofFiles` over
   `DecimalWords`: the word lowerings of `<`, `<=`, `=`, `>`, `>=` and `<=>` equal to the value
   comparisons, the signed low compare refuted, and for each precision 19 to 38 the check over the
   constant pairs of `DecimalWords.bound` exact, with a bound one off either way refuted. 67
   checks, holding under Z3 0.03 s and cvc5 0.07 s on the laptop.

**Departures.** `Info.lane()` is kept: it says the lane a type computes on, whatever its storage.
`types.tsv` keeps `storage_bits` beside the new columns. A band carries its row and whether its
reader is built. The unsigned draw runs a third of the corpora's iterations: at the full count it
took about three and a half minutes on the laptop, which the Build would pay on every run.
*Corrected 8 November 2026:* the three and a half minutes is the first attempt's reading at the
full count, carried over; this part did not measure it again.

**Not in this part**, owed in the following ones: the compiler's pair (11.5 item 4), the word
leaf, its shared load and check, the lowerings, the carry layer, the slot table and word edges,
the coverage rows and the conformance suite (11.5 item 5, 11.6).

### 10.3 359a, part 2: the word leaf, its shared load and its check (6 November 2026)

*Same branch, on part 1. Local commits only.* 11.6 items 7 and 8, hand-ported from the first
attempt's branch onto the master that now holds row 348 and row 157, without the planted faults
and without the lowerings, which are the next part's.

7. **The word leaf and its shared load.** `VarkaVectorIR.DecimalWord(ordinal, Word, precision)`,
   precision 19 to 38 on the long lane, rendering `decw:<n>:lo:p<p>` or `:hi:`. `Slots.decimalTmp`
   holds four locals per column under its low word's key (the two vectors of slots, then the low
   and the high words), and `Slots.pairLoaded`, cleared with `emittedUnshared` at each body, says
   whether the body has loaded the column: the first visit of either word loads, takes both
   rearranges, parks both words and checks; every later visit reads its word's local
   (`VarkaVectorWalk.emitDecimalWord`). Both words carry `Refusal.DECIMAL_SLOT`, whichever is
   visited first collecting it. `Analysis` registers the column at sixteen bytes a row
   (`decimalInputs`), and a null test over a word visits its leaf for the check, as the 64-bit
   leaf's does. The budget weighs each word the whole load (`DECIMAL_PAIR_LOAD_WEIGHT`, 9) and
   `GroupOps` takes it back from the second word of a column in a group; the cost model's feature
   `DecimalWord/<word>` joins row 352's awaiting-refit list. Every site that lists the IR's
   nodes learned the new one: the plan's switch over long-narrow roles, the same-answer walk, the
   range analysis, the operand positions, the word owners, the canonical parser, the reference
   evaluator, the lane-type, children, cost, budget and fuzz suites.
8. **The check**: `v > B` as `GT(hi, bhi) | (EQ(hi, bhi) & UGT(lo, blo))` and `v < -B` as
   `LT(hi, nhi) | (EQ(hi, nhi) & ULT(lo, nlo))`, ORed, ten lane calls and five mask calls, under
   `emitGuardCollect` and never qualified by an arm.

**Tests.** `VarkaDecimalWordSuite` (`ownJvm`, at 1, 2, 4 and 8 long lanes, both bodies): the slot
table over precisions 19, 20, 30 and 38 and lengths 1, 3, 37 and 64 (`10^p - 1`, `-(10^p - 1)`,
`2^63` and `-2^63 - 1` passing; `10^p`, `-10^p`, `2^127 - 1` and `-2^127` declining at the first,
middle and last row, valid and under a null; the oracle Spark's `ArrowColumnVector.getDecimal`), a
body reading both words loads and rearranges once, a null test still checks the slots, and the
leaf's record.

**Departures.** The pair's locals are four of their own, not `guardTmp`, because the check reads
both words and a body may hold only one of them. Each word weighs the whole shared load, since
the first visit of either emits it, not the half-and-half split the first attempt began with.

**Not in this part**, owed: the compile-time pair and the lowerings (11.6 item 9), the carry layer
(item 10), the coverage rows (item 11) and the generated files they move, the planted faults for
row 504, and the conformance suite (11.5 item 5).

**The review's fixes (8 November 2026).** `Analysis` refuses a column whose two words carry two
precisions and one read both as a `DecimalColumn` and as words; `dropDecimalBound` drops the pair's
check too, a fault test showing the slot table catches it; a repeated word takes no CSE shared slot
beside its parked local; the long-lane harness lays a word column out as sixteen-byte slots and
the reference answers its words; the shared-load test reads the epilogues as well; one precision
check in `DecimalWords`.

**Owed, as a later part of this row: one pair-load node.** The shared load is side state on two
leaves: `Slots.pairLoaded`, `decimalTmp` keyed by the low word, the `guardScratch` exemption, the
CSE exemption, `GroupOps` taking the load back from the second word and the budget suite's
`pairedColumns`, and both words carrying the refusal. One `DecimalPair(ordinal, precision)` node
that loads, checks and parks both words, which the two words project, would hold all of it in one
place. Not here: a new node is a row in every exhaustive switch this part already touched, past
this pull request's 1000-line cap, and it reopens 2.2's words-not-pairs choice, which the
lowerings of the next part are planned on. The next part decides it before its lowerings land.

### 10.4 359a, part 3: the comparisons and null tests over the words (8 November 2026)

*Branch `varka-359a-part3`, from master at `d37d1053215`, which holds parts 1 and 2 (#1392,
#1400). Local commits only.* 11.5 item 4 and 11.6 items 9 to 11, for 359a's forms alone: `=`,
`<`, `<=`, `>`, `>=`, `<>`, `<=>`, `IS [NOT] NULL`, a literal operand and `d18 < d38` at one scale.
`IN`, the choices, negation and `abs` are 359b's (section 5 item 4), so of the baseline's forms
this part fuses `<=>`, `IS NULL` and `x < y` as a filter and as a value.

**The decision 10.3 leaves to this part: no pair-load node yet.** The lowerings are built over
the two word leaves, as 2.2 plans them, and the `DecimalPair` node stays owed to a later part of
this row. From the plan's own rules: 2.5's forms are written over `x.hi` and `x.lo` as ordinary
long-lane nodes and read the same whether those are leaves or projections of a pair node; the
compiler builds a column's words in one method (`columnPair`), the one place such a node would
change; and the node is a row in every exhaustive switch part 2 touched, past this part's cap.

**Built.**

9. **The registry and the compiler's pair.** The 38-digit band is read: `VarkaTypes.read` answers
   `Lanes(LONG, 2, DecimalSlot)` above 18 digits, and `declineReason` only a negative scale.
   `VarkaDecimalCompiler.Pair(lo, hi, type)` is a value's two words: a column's two
   `DecimalWord` leaves, a constant's two long-table slots, a value within 18 digits and its sign
   extension `BitOp(SHR, x, 63)`, or a cast that keeps the scale and widens the precision over any
   of these. `DecimalWords.compare` and `nullSafeEqual` are 2.5's lines, `>` and `>=` the operands
   swapped; `<>` is the `Not` over `=` the condition compiler already builds; a null test is
   `IsNotNull` over the low word, which visits the leaf for the check. A comparison as a value is
   row 27's boolean output over the same condition, with nothing of its own.
10. **The declines.** Every other wide form keeps its reason (row 359 for negation, `abs`, the
    choices and `IN`, rows 360 to 363 for arithmetic); a rescale up into a wide type names rows
    359 and 360 as before; a cast that lowers a wide value's scale, which is the cast coercion puts
    over the larger scale of `DECIMAL(38, 10) < DECIMAL(38, 2)` at the capped common type, now
    names row 363 beside 350, by question 1's answer. Two pinned reasons of
    `VarkaDecimalArithmeticSuite` gain the 363.
11. **The carry layer** of `decimal128.smt2`: the five comparisons over the words as Java longs,
    the unsigned compare as `Long.compareUnsigned`'s compare with both sign bits flipped, and the
    sign extension's words holding the long. 73 checks, from 67; Z3 0.02 s and cvc5 0.07 s on the
    laptop, against 0.03 and 0.07 before. With the flip planted as the identity the four ordering
    claims turn `sat`.
12. **Coverage rows**, the family "DECIMAL lane pair" over `d19`, `d38`, `d38b` and `d3810`, the
    comparisons proven by `decimal128.smt2`; the differential fixtures build them from `l` and
    `l2`, so both words carry bits and both signs. The census's `isnull` and `isnotnull` count
    `dec` fused, and `dev/varka_new_lane.py` drops the census entry it held owed to this row.

**Tests.** `VarkaDecimalPairSuite` (`ownJvm`, at 1, 2, 4 and 8 long lanes): the word edges of
section 3 item 2 through the real compiler, every ordered pair of up to seventeen edge values and the
null patterns, at 19, 20 and 38 digits, a 64-bit and a 19-digit side widened into a 38-digit pair
both ways round, wide and narrow-scale literals, the null tests, and the two declines at two
scales, each answer held to Spark's own expression three-valued. Lowering `ULT` as `LT`, run by
hand, fails three of its five tests on the first sign-bit row. The baseline benchmark's fusion
classes follow: the precision-38 comparison and, at 38 and 20 digits, `<=>`, `IS NULL` and the
projected `x < y` are `WHOLE`; `-x < y` and `abs(x) < y` are `NULL_TESTS`, the null tests Spark
infers fused below the row path's condition; `IN`, under which Spark infers none, stays `NONE`.
The catalyst Varka suites at the defaults (`dev/varka_matrix.sh --module catalyst`) pass, 1290
tests; the sql ones, the golden suite's Varka arm and the literal-lift suite among them, gave
2968 passed and 4 failed, all four the baseline's classes, whose suite then passes alone, 9 of
9, as do the coverage differential and harness suites, 2216 tests, after the last row change.

**Predictions** (11.7), scored here where this part can:

1. *Op counts*: held. `dev/varka_emit.sh --table` (which now spells a decimal column `dec38s2`)
   gives the `LongVector` calls of a lane group over two `DECIMAL(38, 2)` columns: `a < b` 23,
   `a = b` 22, `a <> b` 22, `a <=> b` 22, of which the two columns' loads and checks are 20, so the
   operators add 3, 2, 2 and 2 compares, the mask calls of 2.5 (2, 1, 2, 1) on top; `a IS NULL`
   is 10, the one column's load and check, as predicted.
2. *No existing shape's bytes move*: held for every shape; `emitted_bytes.json` gains the new
   rows. The `option_arms` digests moved, contrary to the prediction: each is one digest over
   every coverage shape, so a new row moves it whatever the options do.
6. *The census moves by 2*: held, `isnull` and `isnotnull`.
7. *The width audit's 128-bit column*: held, one refusal per row of the family, all of them
   filters, under 503's rule as merged; its reason's lane list now says `DECIMAL`, not
   `DECIMAL up to 18 digits`. The projected comparison has no row of its own here: every
   predicate row also compiles as a boolean output, which the coverage suite checks.

3 to 5 wait for the measurement.

**The review's fixes (8 November 2026).**

- *Null tests read a wide value's validity alone*: a probe that needs no words passes a column,
  a constant, a cast that keeps every digit, a choice and a pick, so `IF(p, d38, d38b) IS NULL`,
  `coalesce(d38, d19) IS NULL` and `greatest(d38, d38b) IS NOT NULL` fuse. A sum, a product and
  a lowering cast still decline (each can null or raise on valid leaves), and so do `-x` and
  `abs(x)`: Spark negates a wide value through Scala's `BigDecimal`, which rounds it to 34
  digits (`Decimal.unary_-`), and near the bound raises `NUMERIC_VALUE_OUT_OF_RANGE`, as
  `VarkaDecimalPairSuite` showed; a 37-digit value's negation comes back rounded to 34 digits,
  on upstream master's `Decimal` too. **Owed to 359b:** 2.5's exact `-x` and `abs(x)` differ from
  Spark on every value of 35 or more significant digits; 359b matches the rounding or declines.
  The census note says which forms over a wide value stay owed.
- *Verification*: `decimal128.smt2` models values, not validity, so the family's `<=>` and null
  tests are marked differential.
- *Reasons*: `CAST(d38s10 AS DECIMAL(18, 2))` names rows 350, 359 and 363, as the same cast to
  38 digits does; the time compiler's reason for a wide column as a value names rows 359 and 360
  to 363, not the 64-bit ones.
- *Not changed*: `Pair`'s lane check cannot fire from `pair`, whose narrow words come from
  `Scaled`, which refuses a word off the long lane itself.
- *Deferred under the cap*, to the next part: a narrower side whose rescale up still fits 18
  digits (`p + k <= 18`, `d9s4 < d3810`) rescaled by one long multiply and sign-extended, where
  it now declines naming row 360; and four refactors (one reader of a comparison's sides for both
  arms, one constant fold, a word-leaf builder, `isWide` at the older width checks).

**Not in this part**, owed: the conformance suite (11.5 item 5), the planted faults for row 504 as
committed test flags, the op-count test, the measurement on the EPYC and Arm runners (11.8 point
5), the pair-load node, and 359b.

### 10.5 359a, part 4: the conformance suite over both representations (9 November 2026)

*Branch `varka-359a-part4`, from master at `ba2093c636e`, which holds parts 1 to 3, merged with
master at `b90e6799220` before its suites ran again. Local commits only.* 11.5 item 5's oracle half and 11.8 point 6, ported from the first attempt's branch
(`varka-359a-pair`, `08cec925bf9` and `58f155d7861`) onto the harness as master has it. The
remainder of 359a is three pieces of very different size, so it is cut in three: this part, the
pair-load node (10.3's owed node, a row in every exhaustive switch over the IR, its own pull
request, proven by `emitted_bytes.json` byte-identical), and the measurement, which is a runner
dispatch and needs no code (below).

**Built.**

1. **The census's fused-in-part marker.** The suite hit a census gap first: at one scale the
   comparisons and `IN` fuse for `dec`, while the census counts `dec` fused for them only once rows
   360 and 363 bring the rescale across two scales, and the harness calls a form that fuses
   against the register drift. The lead's answer of 2 November 2026 to the first attempt (a census
   marker, not a harness allowance) stands: a type marked `^` in `census_curated.txt` is *fused in
   part*. It goes to `census.tsv`'s new last column, `fused_in_part`, never to `fused_today`, so
   the counts and the need rule read it as unfused (the first twelve columns are byte-identical),
   and a coverage row must still show it. The seven comparisons (`<`, `<=`, `>`, `>=`, `=`, `==`,
   `<=>`), `in` and `between` carry `dec^`; `in` is new against the first attempt, since the long
   representation's `IN` fuses at every scale through row 497's arm.
2. **The harness's sixteen-byte path.** `VarkaKernelChecks.runLoadedDecimal` runs a kernel whose
   columns are decimal slots (`DecimalSlotLane`): a drawn value is an index into the suite's table
   of unscaled values, each slot is written as the value's two words, a null slot holds `2^127 - 1`
   or `-2^127`, and the reference reads each word leaf as a column of a row twice as wide (a 64-bit
   `DecimalColumn` reads the low word, its value). `VarkaSparkOracle.answerInternal` takes
   Catalyst's values, so the harness hands Spark the `Decimal` an index names; `answer` is that
   over the lane values, unchanged for every other suite.
3. **Both representations**, which the first attempt left as an open point:
   `VarkaDecimalConformanceSuite` at the registry's `DECIMAL(30, 4)` (the pair) over eleven values,
   the bounds and their neighbours, `2^63`, `-2^63 - 1`, `-2^64`, `2^64 + 5`, and zero and one each
   way; and `VarkaDecimalLongConformanceSuite` at `DECIMAL(10, 2)` (the long) over seven, the bounds
   and their neighbours and zero and one each way. One fixture form serves both
   (`VarkaTypeConformance.decimal`). The registry's entry is `Suite("Decimal")`; the
   census's check of a landed type's suite reads that name, and the second class is the same
   contract at the other band.

**What it answers.** The pair: null handling passes whole (`x < y` as the pair form, `=` and
`<=>` as conditions and values, `IS NULL`); load runs `x < y`, `x = 2^64 + 5` (a literal pair)
and `IS NOT NULL` and is cancelled on `IN` alone; ordering runs the six comparisons as conditions
and values and is cancelled on `greatest` and `least` alone. The long: null handling and load pass
whole, `IN` included; ordering is cancelled on `greatest` and `least` alone. For both, choice and
round trip are cancelled on the choices as outputs (359b above 18 digits, the decimal store's
admission naming row 348 below), the cast row on the casts (350, 364 to 366) and overflow on the
arithmetic (349, 360 to 363), each message naming every owed form. With `LT` planted for the
pair's low-word `ULT` (by hand, reverted), load, null handling and ordering fail on the first
row whose low words straddle `2^63`: the reference evaluates the faulty lowering and disagrees
with Spark.

**Cost**, against 11.7's "of the size of 347's, seconds": the pair suite took 5.3 s of test time in
its own JVM and the long one 4.0 s, the fork's start aside, and about 6 s each after the review's
fixes. Holds.

**The measurement (11.8 point 5), prepared, not dispatched.** The Arm half is done (10.1's
correction). The EPYC half needs no code: part 3 set the baseline class's fusion classes, so
the run is `VarkaDecimalBaselineBenchmark` as it stands on any head holding part 3, at 256 and
128 bits, its fourteen 359a sections spliced into the class's two runner files
(`dev/varka_bench_sections.py splice`), as #1245 did:

    gh workflow run benchmark.yml -R MaxGekk/spark --ref varka-359a-part4 \
      -f class=VarkaDecimalBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763"
    gh workflow run benchmark.yml -R MaxGekk/spark --ref varka-359a-part4 \
      -f class=VarkaDecimalBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
      -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16

The sections, `|`-separated for `--sections`: `DECIMAL(38, 10) comparison`, and at `(38, 10)` and
`(20, 2)` the `<=> filter`, `IS NULL filter` and `x < y as a value`, each at `no nulls` and `one
row in ten null`. 11.7's predictions 3 to 5 are scored from them when they land.

*Correction (10 November 2026), to the paragraph above:* the measurement does need code, and not
every head holding part 3 can run it. At `-XX:MaxVectorSize=16` the x86 long species has two
lanes, so the session refuses a filter's condition in a kernel driven at a 64-bit lane (VARKA-503,
`spark.sql.codegen.varka.declineTwoLaneConditions` unset). Part 3's classes listed the filters as
fused, so the 128-bit run failed its plan check before timing anything. It runs only on a head
holding this part's `[VARKA-359] Hold the decimal baseline's filters to the two-lane refusal`
commit, which makes every filter section `NONE` under the refusal. The 128-bit run therefore
times 359a's filter sections (the `(38, 10)` comparison, the `<=> filter` and the `IS NULL
filter`) on the row path, not on the lane pair. Which run scores which prediction:

- *Predictions 3 and 4* (the comparison, `<=>` and `x < y` as a value at 256 bits; `IS NULL`
  without nulls) are scored from the 256-bit run alone. At 256 bits the long species has four
  lanes, the refusal is off, and the filters fuse.
- *Prediction 5* is scored from the default 128-bit run, as the dispatch above stands. It predicts
  what that run measures: the filters decline and tie the row path, and `x < y` as a value,
  which the refusal leaves alone, fuses.
- *The lane pair's filters at two lanes* are not timed by either run, and no prediction covers
  them. If they are wanted, a third run forces the refusal off. `benchmark.yml` passes
  `extra-java-options` to `spark-submit` as `--driver-java-options`, the `-D` lands in the driver
  JVM's system properties, `SparkConf` reads every `spark.*` system property, and
  `VarkaArrowSessions.createSession` sets nothing for this conf, so the session resolves it from
  the property. The class then reads the refusal as off and checks each filter as fused before
  it times anything. This route is prepared, not run. Its sbt counterpart is the command at the
  head of `results/VARKA-503/two-lane-refusal-off-128bit.txt`, whose benchmark builds its sessions
  through the same `createSession`:

      gh workflow run benchmark.yml -R MaxGekk/spark --ref varka-359a-part4 \
        -f class=VarkaDecimalBaselineBenchmark -f jdk=25 -f generate-tpcds=false \
        -f expected-cpu="AMD EPYC 7763" \
        -f extra-java-options="-XX:MaxVectorSize=16 -Dspark.sql.codegen.varka.declineTwoLaneConditions=false"

  The class measures what ships, so that run is a side record under `results/VARKA-359/`, as
  503's forced-off runs are, and is not spliced into the runner files.

**The review's fixes (9 November 2026).** One `/code-review high` pass and one fix round:

- *A fused-in-part form that regresses to a decline cancelled instead of failing.* A suite now
  names the operators its fixture may see declined (`declinesInPart`, the pair's `in` alone);
  any other fused-in-part form that declines is drift and fails.
- *Spark was handed every decimal `BigDecimal`-backed.* Within 18 digits the harness builds the
  `Decimal` from its unscaled long, as Spark's column readers do, so a later cast check reads
  Spark's own rule for that representation.
- *The null slots alternated by row parity*, so a column's nulls could all sit on one side of
  the bound; they now alternate by null ordinal, as every other lane's poison does.
- *Latent paths fail loudly*: the slot lane refuses a decimal store, a narrowing root and a
  kernel of both lanes, which it does not lay out yet, and the oracle refuses a decimal output
  above 18 digits rather than reporting its `longValueExact` failure as Spark raising.
- *The fixture factory* is `VarkaTypeConformance.decimal`, beside the integral one; `between`,
  rewritten to two comparisons, carries `dec^` too. `equal_null` does not: no coverage row holds
  an `EqualNull` over a decimal, which the census requires of the marker.
- *Not changed*: the reference reads the high words through a rewrite of the word leaves to
  columns of a doubled row, not a reference overload; the per-row `BigInteger` work, which the
  suites' seconds do not need saved.

**The second review's fixes (10 November 2026).** One more pass, one fix round:

- *`declinesInPart` was not checked.* An entry that named no fused-in-part operator was ignored,
  and an entry whose forms began to fuse stayed and would have excused a later regression. Every
  check now fails unless each entry names an operator the census marks fused in part for the
  type, and a check that runs the forms of an entry fails if none of them declines, telling the
  author to drop the entry. Both were planted by hand and then reverted: `in` on the long suite,
  where it fuses, failed `load` with the drop message, and `isnull`, fused whole, on the pair
  suite failed every check. An entry no check runs a form of is not checked.
- *The measurement paragraph* is corrected above.
- *Dead code*: the slot lane's read of a narrowing root, which `runLoadedDecimal` refuses.
- *Not changed*: the efficiency, duplication and lambda findings.

**Not in this part**, owed: the pair-load node (the next part), the planted faults for row 504
as committed test flags, the op-count test, and 359b.

**The measurement, spliced (10 November 2026).** Both runs passed on an EPYC 7763 at this branch's
head `092c60d53a6` (MaxGekk/spark runs 42773199798 at 256 bits and 42773203967 at 128 bits), and
their fourteen sections are spliced into the class's two runner files, each provenance naming its
run. At 256 bits, the Varka arm against the row path by best time: the `(38, 10)` comparison 9.7x
and 9.8x; the `<=>` filter 24.9x to 30.3x; `x < y` as a value 20.1x to 28.0x; the `IS NULL` filter
1.0x and 1.1x without nulls (no null to find, both arms read the validity alone) and 14.5x and
14.7x at one row in ten null. At 128 bits every filter section ties the row path (0.96x to 1.08x),
as prediction 5 says, since the refusal sends them there; `x < y` as a value fuses but is slower
than the row path, 0.90x and 0.94x without nulls and 0.75x and 0.79x at one row in ten null. That
last is a finding the predictions did not make: the pair's comparison as a value at two long
lanes costs more than Spark's row. The third, refusal-off run stays unrun.

### 10.6 359b, part 1: the value half's conditions (20 November 2026)

*Branch `varka-359-decimal128-lane-pair`, from master at `0b8be5a33e4`, which holds 359a's four
parts. Local commits only, built while the owner was away; tests and CI are the later phase's.*
Section 5 item 4's forms that need no store: `IN`, the choices (`IF`, `CASE`, `coalesce` and the
forms replaced by them: `nvl`, `nvl2`, `ifnull`, `nullif`, `nullifzero`, `zeroifnull`), the picks
`greatest` and `least`, `-x` and `abs(x)`, each as a value under a comparison, `<=>`, `IN` or a
null test. The store and the outputs of these forms are part 2.

**A correction to 10.4, read before building.** 10.4's review found Spark negating a wide value
through Scala's `BigDecimal`, rounded to 34 digits, and owed 359b "matches the rounding or
declines". Master's `Decimal.unary_-` now negates the Java value exactly (`f6b469a7633`,
SPARK-45438, 9 November 2026), and `abs` is `unary_-` under a sign test, so 2.5's exact lowering is
Spark's answer at every precision and no decline is needed. The null-test probe's comment that
named the rounding is rewritten; `-x IS NULL` and `abs(x) IS NOT NULL` now fuse.

**Built.**

1. **The negation and `abs` over the words**, `DecimalWords.negatedLow`, `negatedHigh`,
   `isNegative` and `absWord`, 2.5's lines: `lo' = -lo`, `hi' = (hi XOR -1) + CondValue(EQ(lo,
   0))`, and `abs` the two blends under `LT(hi, 0)`. All existing long-lane nodes; no IR node is
   added.
2. **The pair's choices and picks** in `VarkaDecimalCompiler.pair`: `pairChoice` (`IF` and
   `CASE`, a missing `ELSE` the null), `pairCoalesce` and `pairPick`, each one `IfElse` per word
   under one condition, so a row's two words come from one branch. The pick keeps the running
   value `a` over the next operand `b` under `b IS NULL OR (a IS NOT NULL AND a >= b)` (`<=` for
   `least`), 2.5's line, with the running validity `valid(a) OR valid(b)` carried beside it, since
   the running pick is no expression `valid` can read. A `RuntimeReplaceable` is read through its
   replacement.
3. **The null constant as a pair**: two `NullValue(LONG)` words, where it declined naming 359b,
   so a `CASE` without an `ELSE`, `nullif`'s `NULL` and `c < CAST(NULL AS DECIMAL(20, 2))` fuse.
4. **The wide `IN`** (`VarkaConditionCompiler.compileWideDecimalIn`): the value as its pair first,
   a rescale into the wide type naming 359 and 360 as a comparison's side does, then each element
   as its unscaled `BigInteger` at the value's scale, dropped where no value of the type equals it
   (an `InSet`'s), the balanced `OR` of `x = c` over the words, two long-table slots a literal. A
   null element, a non-constant one, an empty list and the cap of 16 values decline as on every
   other lane.
5. **The carry layer's negation**, `VarkaProofFiles.decimal128Negation`: over the words as Java
   longs and `|v| <= 10^38 - 1`, `lo' = -lo` and `hi' = ~hi + ite(lo = 0, 1, 0)` are the words of
   `-v` (unsat), the same without the borrow is refuted (sat), and `abs`'s blend on `hi < 0` is
   `|v|` (unsat). Three checks; the file itself is regenerated in the later phase.
6. **Coverage rows**, eight in the "DECIMAL lane pair" family: the wide `IN`, `-d38 < d38b`,
   `abs(d38) >= d38b`, a choice, a `CASE` without an `ELSE`, `coalesce`, `greatest` and `least`
   under comparisons; the negation and `abs` take the family's `decimal128.smt2`, the other six
   are `Differential`, since the proof models values and not validity.

**Tests written.** `VarkaDecimalPairSuite` gains three: the negation and `abs` on the word edges
at 19, 20 and 38 digits (2^64 and -2^64 have a low word of 0, so the borrow is exercised, and the
bounds `10^p - 1` keep all 38 digits), a narrower side under the negation; the wide `IN` and `NOT
IN` with a literal past a long, `2^63`, 0, `-2^64` and the negated bound; and thirteen choices and
picks as compared values over a narrow-and-wide and a wide-and-wide pair of columns. Its null-test
test now holds `-b IS NULL` and `abs(b) IS NOT NULL` to Spark. Flipped where they pinned the old
declines: `VarkaDecimalInSuite` (a wide `IN` fuses; an `InSet` element no value equals is dropped;
a null element declines), `VarkaDecimalValueSuite` (the wide null family as compared values fuses;
an `IN` over columns declines on its list), `VarkaExpressionCompilerSuite` (a wide `CASE` compared
with a constant fuses), `VarkaDecimalConformanceSuite` (`declinesInPart` no longer names `in`, whose
form now fuses, as the suite's own check requires), and `VarkaDecimalBaselineBenchmark`'s classes
(the pair's `IN`, `-x < y` and `abs(x) < y` filters are `WHOLE`, `NONE` under the two-lane refusal).

**Run in this window**: `catalyst/Test/compile` passed, and `VarkaDecimalPairSuite` alone, 10 of
10 passed in 20.6 s of test time, the three new tests included. Every other suite and every
regeneration is owed to the later phase (the draft pull request's list).

**Predictions, registered before any of this runs** (scored in the later phase):

1. *Op counts* (`dev/varka_emit.sh --table` over two `DECIMAL(38, 2)` columns): `-a < b` adds the
   negation's six lane calls to `a < b`'s 23; `abs(a) < b` nine; `a IN (c1, c2, c3)` eleven
   compares and their mask calls over one column's load and check of 10.
2. *No existing shape's bytes move*: every new shape is a new row of `emitted_bytes.json`; the
   `option_arms` digests move, as 10.4 found they do whenever a coverage row is added.
3. *The census*: unchanged in this part. `negative` and `abs` count only when the store lets them
   be outputs (part 2); `in` stays `dec^` until 360 and 363 bring two scales.
4. *Width audit*: each of the eight new rows is a filter, so each gets one refusal in the 128-bit
   column under 503's rule.

**Not in this part**, owed: the store and the output binding, and outputs of the choices,
negation and `abs` (part 2); the measurement of the baseline's `IN`, `-x < y` and `abs(x) < y`
sections on the EPYC runners (part 2's, with the choice section); the pair-load node, the planted
faults for row 504 and the op-count test (below).

### 10.7 359b, part 2: the pair's store and its outputs (20 November 2026)

*Branch `varka-359b-decimal128-store`, stacked on part 1's `varka-359-decimal128-lane-pair`.
Local commits only.* 2.4's store and the outputs of every form `pair` builds.

**Built.**

1. **One IR node, `InterleaveDecimal(lo, hi)`**, a root only, rendering `(idec <lo> <hi>)`: the
   store of a value's two words into Arrow's sixteen-byte slot. 2.4 planned "an output of two
   roots bound to one output"; a root node of two children is the smaller change, since the
   output binding, `CompiledVarkaProjection` and the evaluator all keep one root an output, and it
   is the same shape as row 157's `WidenDecimal`, whose interleaved store
   (`VarkaBodyEmitter.emitInterleavedStore`) it calls with a high word of its own. The walk parks
   the high words in the store's locals and leaves the low words as a root's value; the output's
   validity is the low word's, which every producer of a pair makes the value's. Every site that
   lists the IR's nodes learned it (the analysis, the slots, the budget at 3, the cost model's
   awaiting-refit list, the plan's two switches, the operand positions, the range analysis, the
   same-answer walk, the chrono compiler's switch, and the test registries: the parser, the
   reference, which refuses it as having no one long value, the guard specs, the grammar, the SMT
   nodes, the variants' pool, the word census, the lane-type suite, the fuzz suite's lists, the
   width audit's output buffers).
2. **The admission.** `VarkaTypes.decimalOutputDeclineReason` refuses only a negative scale;
   `VarkaDecimalCompiler.output` builds a wide output as its pair under the new root, and
   `outputRoot`, the long's widening, refuses a wide type as a caller's error.
   `CompiledVarkaProjection` takes the pair's store as sixteen bytes a row, its type's size.
3. **Two long lanes on x86**: a pair output is refused there
   (`VarkaKernelPlan.TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON`), under row 596's mechanism and before
   any measurement: the store's two two-vector rearranges are the same fallback the load's split
   is, which 596 measured losing, and 597's rule is that no decimal-reading value runs slower than
   the row path there. The refusal is the plan's, so a measurement that shows a win lifts it.
4. **Coverage**: a family "DECIMAL lane pair values", seven outputs (`-d38`, `abs(d38)`, a choice,
   a `CASE` without `ELSE`, `coalesce`, `greatest`, `least`).

**Tests written.** `VarkaDecimalPairSuite.storedValues`: eleven outputs over a narrow-and-wide
and a wide-and-wide pair of columns, plus `abs` at 19 digits and a choice with a 64-bit side, each
compiled as a projection, run at 1, 2, 4 and 8 lanes over the word edges and every null pattern,
its slots read back as two words and held to Spark's own expression. `storeAdmission`: the type
admits every precision; the rendering. `VarkaTwoLaneConditionSuite.decimalPairOutput`: refused on
the two-lane host, admitted elsewhere. Flipped: `VarkaTypesSuite` (a 19-digit output is admitted),
`VarkaExpressionCompilerSuite` (a wide sum as an output names row 360; `outputRoot` refuses a
wide type), `VarkaLaneArrowSuite` (the allocator builds every precision, and asserts on a negative
scale).

**Run in this window**: `catalyst/Test/compile` passed; `VarkaDecimalPairSuite` first failed
`storedValues` on `CompiledVarkaProjection`'s width check (the pair's store counted as a long's
eight bytes), fixed as item 2 says, then passed 12 of 12; `VarkaTwoLaneConditionSuite` passed 9 of
9 in the same run. `sql/Test/compile` passed after the last change, and so did part 1's on its
own head.

**Predictions** (scored in the later phase):

1. *The store's op count*: two rearranges and two stores over the walk's words, the same as row
   157's store without its shift; `dev/varka_emit.sh "-d38"` reads the negation's six lane calls
   and the load's ten beside them.
2. *No existing shape's bytes move*: `WidenDecimal`'s store is unchanged.
3. *At 256 bits on the EPYC 7763*, the baseline's `(38, 10)` choice section (`CASE WHEN x < y THEN
   x ELSE y END`, `WHOLE` on this branch) is 10 to 30 times faster than the row
   path's 390 ns a row, as the comparison filter is; at 128 bits it declines and ties.
4. *The census*: still unchanged. `negative` and `abs` need the 64-bit decimal's outputs too
   (row 348b), since a pair counts only when it fuses at every precision.

The baseline's choice section at precision 38 is `WHOLE` on this branch (`NONE` under the
two-lane refusal), so its plan check holds what this part fuses.

**Not in this part**, owed: the EPYC measurement of every 359b
section at both widths, the reference evaluator and the generic harness for a pair output (the
suites that store one read its slots against Spark instead), `readOnlyBy`'s one class for
`decimalStore` (the option now reaches the pair's store too, so the matrix's reach under-counts
it), the pair-load node, the planted faults and the op-count test.

### 10.8 359b, part 3: the conformance suite and the fixes the first two parts owed (20 November 2026)

*Branch `varka-359c-decimal128-conformance`, stacked on part 2; local commits only. A read of
both parts before any more building found four gaps, fixed where they belong (each part's branch
gained a commit and the stack was rebased).*

1. **Part 1: the union of a wide choice's arithmetic rows.** `wideArithmeticBelow` promises that
   `IF(p, x + y, a * b)` and `IF(p, a * b, x + y)` decline alike, naming every operand's rows
   (`VarkaDecimalArithmeticSuite.wideArithmeticReasons`), but part 1's `pair` arms descended into
   the branches and stopped at the first that declined. `pair` now asks `wideArithmeticBelow`
   before its arms, so those trees decline with the reason they did before.
2. **Part 2: the harness's output buffers.** `VarkaKernelChecks`' long lanes gave a pair store's
   output the long's eight bytes a row, so a warm-up of a coverage row with one
   (`VarkaCoverageCompositionFuzzSuite`'s decimal-slot test) would have written past its
   buffer; both lanes' `outputStride` now give it the sixteen-byte slot. The budget suite's
   zip accounting counts the pair's store as it counts row 157's.
3. **This part: the conformance suite over the pair's outputs.** With part 2 the pair's value
   forms (`if`, `coalesce`, `greatest`, `least` in the round trip, choice and ordering checks)
   fuse, where they had declined and cancelled; the census owed them, which the suite calls
   drift. The census marks `dec^` on `if`, `when`, `coalesce`, `nullif`, `greatest`, `negative`
   and `abs`, and the long representation's suite names the seven in `declinesInPart`, since
   within 18 digits a decimal output is row 348b's. The slot lane's harness reads no pair output yet (its reference has no
   one long for one, and its Spark answers are longs), so the suite cancels a check whose fused
   forms store a pair, naming them and `VarkaDecimalPairSuite`, which holds the same outputs to
   Spark over the word edges.
4. **`least` is not marked yet.** The census's check that a fused type has a coverage row with
   the operator over that operand reads `coverage.json`, which holds no `Least` over a decimal
   until part 1's and part 2's rows are regenerated into it; the pre-commit hook refused the
   mark. So until that regeneration the pair suite's ordering check drifts on `least` (it fuses,
   the census owes it), and the mark and the long suite's `least` entry are owed with the
   regeneration. `census.tsv` was rewritten by `dev/varka_census.py`, the census's own
   generator, which the hook required.
5. **Not changed: the families.** A wide output's negation notes no family, as the long decimal
   value's negation does not; its choices and picks note theirs as `value` does.

**Run in this window**: `catalyst/Test/compile` passed, and the two conformance suites twice.
The first run, with three operators marked, named the rest the suite saw fuse: `when`, `nullif`,
`negative` and `abs` beside `least`. With them marked, the long suite passes, 7 of 7 (two
checks passing, five cancelled on forms owed elsewhere), and the pair suite fails only
`ordering`, on `least` (item 4), 6 of 7.

**Owed**: the harness's pair-output path (a reference over two words and a `Decimal` oracle above
18 digits), which would turn the conformance suite's cancellation into checks; `least`'s mark.

*23 November 2026, rebuilt on master after #1628 (row 348's decimal value outputs):* the long
suite's owed entries left with #1628, which made those outputs fuse, so it lists none; the pair
suite owes only the sums and differences (row 360), its choices, picks, negation and `abs` now
fusing as two-word outputs. The record above describes the tree before that rebuild.

*25 November 2026, merged with master after row 489 (#1692, #1693, #1696):* the node's arms in
the budget, the cost model, the operand positions, the long-lane reader, the ring rule and the
word rules are gone; `InterleaveDecimal.props()` states them once: ring `NEVER`, validity
`Operand(0)` (the low word's, as the old arms read it), weight 3, its record name as the cost
kind, no restricted position, `LongNarrowReader.NONE`.

*25 November 2026, review of the merged branch:* the forms the pair's conformance suite
(`VarkaDecimalConformanceSuite`, `DECIMAL(30, 4)`) leaves unchecked are every fused form whose
output is a pair store: `if`, `CASE`, `coalesce`, `greatest`, `least`, `-x` and `abs(x)` as values,
in the choice, round-trip and ordering checks. The suite counts them as unverified, neither fused
nor declined, and cancels with their list after its other cancellations. Row 359 owes the harness
that would check them (a reference over two words and an oracle answer above 18 digits);
until then `VarkaDecimalPairSuite.storedValues` holds the same shapes to Spark by reading the
sixteen-byte slots, at 20 and 38 digits rather than at 30.

### 10.9 359b's sections on the EPYC 7763 (27 November 2026)

359b merged as #1610 (the conditions) and #1710 (the store and its outputs). The class's two runner
files, `VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and
`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`, were replaced on 27
November 2026 from `benchmark.yml` runs 46057445085 (256 bits, no `MaxVectorSize`) and 46057448792
(`-XX:MaxVectorSize=16`) of vecbricks/varka. Both ran at master `e103a4c548a`, dispatched with
`pr=1793`, so they measured `refs/pull/1793/head`, `6d1f14ae33a`, each on an AMD EPYC 7763 by its
provenance and by the job's probe. Scored from the files' `Relative` column, without nulls and then
at one row in ten null:

- *The store's prediction 3* (the `(38, 10)` choice 10 to 30 times faster than the row path at 256
  bits; at 128 bits it declines and ties): right. It reads 29.3X and 22.5X (843 / 29 and 783 / 35
  ms, row path / varka on), and at 128 bits 818 / 818 and 760 / 763 ms.
- *Section 4's prediction 4* (the comparison filter and the choice 10 to 50 times faster) holds for
  the conditions of the first part too. `IN` reads 14.5X and 11.9X at `(38, 10)` and 14.4X and
  13.4X at `(20, 2)`; `-x < y` 10.7X, 10.3X, 12.3X and 11.8X; `abs(x) < y` 13.4X, 12.5X, 15.5X and
  14.3X. The `(38, 10)` comparison itself reads 9.9X and 9.8X, at the band's lower line as it was
  on 10 November 2026. At 128 bits the twelve sections decline and tie, 0.99x to 1.02x by best
  time.
- *The build plan's prediction 4* (`IS NULL` without nulls faster by 1.5 to 4 times only) was
  scored on 10 November 2026 from two sections that timed an empty scan (row 549). With the scan's
  batch pruning off (#1683) they read 16.5X (354 / 21 ms) and 15.4X (371 / 24 ms): wrong, on the
  fast side.

Found, and not explained: at 256 bits the pair's sections that already fused on 19 November 2026
read lower on the varka on arm in this run, while their row-path arms move by under a tenth. In M
rows a second, `IS NULL` at one row in ten null falls from 82.6 to 65.3 and from 86.0 to 67.5,
`x < y` as a value from 84.0 to 75.8, 75.8 to 67.8, 89.3 to 77.6 and 79.0 to 67.1, and the
`(20, 2)` `<=>` filter from 85.0 to 75.8 and 82.9 to 73.3; the `(38, 10)` `<=>` filter without
nulls reads higher, 59.2 to 75.2, and the comparison is level. No merged change is known to explain
it, and one run cannot tell a change from the runner, so a pair run on a runner is owed before it
is called a regression or noise.

Left in the row: the pair-load node (deferred), the planted faults and the op-count test.

*29 November 2026:* apache/spark `09c2936165f`, SPARK-62352 ("Compare decimals without building a
Scala BigDecimal"), makes the stock row engine's `Decimal.compare` faster with the same answers;
it is stock-side only, and Varka's answers and code are unchanged. Once an upstream sync brings it
to the fork, the row-path arm of `VarkaDecimalBaselineBenchmark` and the stock arm of 359's pair
runs (`results/VARKA-359-pair-1610/`) time the faster comparison, so a later in-fork stock
baseline of the decimal comparisons is not comparable with the runs above, and Varka's speed-up
over it on the `IN` lists and range checks reads smaller across the sync.

### Decisions taken while the owner was away (20 November 2026)

1. **359b before the pair-load node.** 10.5 names the node as the next part, but its only proof is
   `emitted_bytes.json` byte-identical, which this window does not regenerate; it changes the
   two-word-leaf interface that the unmerged local branches of rows 360 to 364 build on (11.6 item
   7), whose agents are working on them today; and the row text says "never a pair node". So the
   node stays owed, for a window that can run the oracle, and 359b's value half, which the done-when
   needs, goes first. The planted faults and the op-count test stay owed with it.
2. **No rounding match and no decline for `-x` and `abs(x)` above 34 digits**: Spark's negation is
   exact on this master (the correction above), so 2.5's lowering stands at every precision.
3. **The null constant fuses as two null words** rather than declining as a value: it is what a
   `CASE` without an `ELSE` and `nullif` need, and the 64-bit decimal's null constant already fuses
   as one `NullValue`.
4. **The pick carries its running validity** instead of a validity node over a computed word,
   since an IR null test reads only a column's word or a condition (`valid`'s rule).
5. **Branch cut from master, not from rows 360 to 363's branches**: nothing in this part uses their
   arithmetic; their stacks edit the same `pair` switch, so whichever merges second takes the
   other's arms beside its own.
6. **The pair's store is one root node of two children**, not the two roots on one output 2.4
   names: the output binding stays one root an output, and the node is `WidenDecimal`'s shape.
   It is the one IR node this row adds, against 2.2's "never a pair node", which is about a
   pair as a value inside the tree; this node is a root and nothing reads it.
7. **A pair output declines at two long lanes on x86 before any measurement**, by rows 596 and
   597's rule (the decimal slots' fallback, measured losing for the load); a measured win lifts
   it.
8. **The conformance suite cancels the pair's stored forms** rather than gaining a pair-output
   harness in this window: the harness is long-valued throughout (reference, answers, the seen
   values), and `VarkaDecimalPairSuite` already holds those outputs to Spark; the cancellation
   names both, so it cannot pass silently.
9. **A wide `IN` fuses at most eight values**, half the long's cap of 16: each leaf is three
   nodes where a long's is one, and eight keeps the 31 op nodes the long cap was sized to under
   `MAX_FUSED_NODES` for the reference form (`VarkaNodeCompiler.MAX_IN_LITERALS`).
10. **Two suite runs per part, not one.** Part 2's first run found the projection's width check
   (fixed, then rerun); part 3's first run named the operators still to mark (marked, then
   rerun); a last run of `VarkaDecimalPairSuite` on the stack's head covers the review's fixes
   (the dense bodies, the union reason, the `IN` cap).

### 10.10 The comparisons and conditionals across two scales (16 December 2026)

*Branch `varka-census-rescale`, on `varka-census-14`.* The owner's word of 16 December 2026 is
that milestone 8 closes only when 120 entries are fused for every admitted type; the census
build read 112. `VARKA-777.md` 9.1 found the lever: the eight comparisons, `equal_null`,
`coalesce`, `if` and `when` declined 260 of 1024 decimal pairs. This row owns it, since 10.5
marked those entries `dec^` for the rescale "rows 360 and 363 bring", and 360 and 363 are Done:
what they did not build is the two forms below, over a comparison's or a choice's cast.

**What Spark does.** Type coercion casts each operand to
`DecimalPrecisionTypeCoercion.widerDecimalType(p1, s1, p2, s2)` (`DecimalPrecisionTypeCoercion
.scala` 141 and 203; `TypeCoercionHelper.scala` 300 for `IF`, `CASE`, `coalesce`): scale
`S = max(s1, s2)`, range `max(p1 - s1, p2 - s2)`, precision `S + range` cut to 38 by
`DecimalType.boundedPreferIntegralDigits` (`DecimalType.scala` 152), which keeps every integral
digit and lowers the scale by the excess. So a comparison does round: the operand of the finer
scale goes through `Cast`, `Decimal.changePrecision`, `HALF_UP`, and `0.5 = 1` holds for
`DECIMAL(1, 1)` against `DECIMAL(38, 0)`. The cast cannot overflow: the operand with the most
integral digits is never the one cut (`p <= 38` gives `range + s <= 38`, so its scale is at most
the cut scale), and any other has fewer integral digits than the type, so a rounding carry fits.
The result type of a choice is that type, and its value is the cast branch: the same casts, so
ANSI, LEGACY and TRY agree, and no check is live.

**What was missing.** Two casts the pair path declined, naming rows 350, 359 and 363:

1. *A wide operand rescaled up by more than 18 digits* (`DECIMAL(19, 0)` against
   `DECIMAL(19, 19)`): `atScale` declined at `k > 18`. At `k >= 19` the product `x * 10^k` holds
   at most 38 digits, so `x` has 19, one word past a long: `pairTimesTwoWords` multiplies the
   pair by the constant's two words `ch * 2^64 + cl` (the low word of `xl * cl`; the high word the
   unsigned high half of `xl * cl`, with the two sign corrections of the signed `WideMul`, plus
   the low halves of `xh * cl` and `xl * ch`), as `longTimesTwoWords` does for a long.
2. *A cut scale* (`DECIMAL(1, 1)` against `DECIMAL(38, 0)`, `DECIMAL(38, 10)` against
   `DECIMAL(38, 2)`): `cutCast` for a cast with `to.scale < from.scale` and
   `!canOverflow(from, to)`, `cutsExactly`. A value within 18 digits is the long division of the
   cast within 18 digits (`roundedHalfUp`) and its sign extension; a wide one is `rounded`, the
   `ScaleDown` of 363's cut sum (`k` from 1 to 38). The same cast written by hand,
   `CAST(d38s10 AS DECIMAL(38, 2))`, fuses too; one that can overflow, `AS DECIMAL(18, 2)`,
   keeps its decline naming 350, 359 and 363.

**Declines, before and after** (`VarkaDecimalRescaleSweepSuite`: the 32 types of precision 1, 9,
18, 19, 20, 28 and 38 at five scales each, 1024 ordered pairs; 17 forms per pair, each as an
output and under a comparison; eight decimal-literal forms; at the census's emit level, ANSI off
and on, `allowPrecisionLoss` both ways, so four runs of 35328 forms, each of the four giving the
same count): before, on a first version of the sweep with the 17 pair forms alone, 8512 of 34816
declined per run (24.4 percent: 264 of the 1024 pairs for each of the 16 two-operand forms, as
an output and as a condition, and `nullifzero` for 32 of 32 types), 1216 under rows 350 and 359,
6608 under rows 350, 359 and 363 and 688 under "a wide decimal rescaled by more than 18
digits"; the forms beside a literal, an `INT` or a `BIGINT` column added 406 declines in 1280
(not split by kind). After, 0 of the 35328 forms of a decimal beside a decimal or a literal.
148 of 384 forms of a decimal beside an `INT` or `BIGINT` column still decline, as an output,
three ways (the probe logs `census-rescale-probe-after3.log` and `-credit.log`, kept in
`~/varka-ops/scratch/`; the probe also counts 142 declines of the same forms under a comparison,
so 290 forms a mode decline in all):

* **A, 72**: an `INT` cast straight into a wide choice type, `coalesce(a, i)`,
  `CASE WHEN c THEN i ELSE a END` and `nvl2(c, a, i)`, 24 types each (the common type is wider
  than 18 digits). The reason is "a decimal wider than 18 digits is row 359's": `pair()` in
  `VarkaDecimalCompiler` has arms for decimal and `BIGINT` children only.
* **B, 64**: `coalesce(l, a)` and `ifnull(l, a)` with a `BIGINT` head, 32 types each. The
  reason is "the validity of a cast to a decimal from a BIGINT is left to the row engine
  (VARKA-350)": `claimsIntoDecimal` holds only a target within 18 digits, so a cast into a wide
  type is not `unguardedIntoDecimal` and `valid()` reaches its `BIGINT` arm, which declines,
  though a cast that keeps all its digits cannot null a valid row.
* **C, 12**: `a = i` and `i < a` beside `DECIMAL(38, 37)` and `DECIMAL(38, 38)`, and
  `BETWEEN i AND l` over eight types. The reason is "exceeds the emitter's fused budget", which
  reads as the long lane's chain-depth cap (no `maxChainDepth` measurement yet). `a >= l`,
  `l <=> a` and `equal_null(a, l)` fuse in the forms probed.

A and B are owed by a new part 359c (an arm in `pair()` and a case in `valid()`; not the
branch `varka-359c-decimal128-conformance` of 10.8, which was 359b's third part). C is a named
residual, the chain-depth cap, recorded the way the `+` and `-` entries record "row 360's cap".
The census notes said "a choice's integral branch is VARKA-350's" for every one of the 17
entries, which is wrong for the comparison entries: for the forms probed the cause is C, and the
notes now carry the split.

**Entries moved from `dec^` to `dec`**: `=`, `==`, `<=>`, `<`, `<=`, `>`, `>=`, `equal_null`
(which gains it), `coalesce`, `if`, `when`, `ifnull`, `nvl`, `nvl2`, `nullif`, `nullifzero`,
`between`: 17 entries, 112 to 129 of 180, the target 120. `in`, `greatest`, `least`,
`zeroifnull`, `*`, `try_multiply`, `hash` and `xxhash64` keep `dec^`: not swept here.

**Tests.** `VarkaDecimalRescaleSweepSuite` fails on a decline; `VarkaDecimalRescaleSuite` holds
15 pairs (a rescale of 19 to 37 digits of a narrow and of a 19-digit operand, cuts of 1 to 38
digits, narrow and wide) to Spark's own evaluation over the word edges and either side of every
rounding tie, as 14 conditions and 5 outputs, ANSI off and on, `allowPrecisionLoss` both ways, at
1, 2, 4 and 8 lanes; dropping `pairTimesTwoWords`'s correction for a negative `cl` fails it. Two
tests of `VarkaDecimalPairSuite` that expected the decline now expect the fusion. The coverage
rows (`VarkaCoverageSuite.rescaleFamilies`) add 14 conditions and 5 outputs.

### Part 359c: an integral column beside a wide decimal in a choice (18 December 2026)

Built on `varka-census-rescale` (#2231), whose census notes split the 148 declined forms of 10.10
into A (72), B (64) and C (12). This part closes A and B. (Not 10.8's branch
`varka-359c-decimal128-conformance`, which was 359b's third part; this one is `varka-359c`.)

* **A, an `INT` cast into a wide choice type.** `pair()` had arms for a decimal child and a
  `BIGINT` child only, so `coalesce(a, i)`, `CASE WHEN c THEN i ELSE a END` and `nvl2(c, a, i)`
  declined "a decimal wider than 18 digits is row 359's". It gains `integralPair`, for a
  `TINYINT`, `SMALLINT` or `INT` child: the column widened to a long
  (`VarkaDecimalCastCompiler.integralOperand`, the arm that builds the cast within 18 digits),
  then the long's pair as `bigintPair` builds it (`longPair`: itself and its sign at scale 0,
  `wideRescale` to 18 digits of scale, `longTimesTwoWords` past that, up to 28 digits for an `INT`
  in a `DECIMAL(38, 28)`). The arm is taken only where the type's integral digits hold every
  value of the source (`integralIntoWide`: `p - s >= 3, 5, 10`), as the `BIGINT` arm holds its
  19: `pair()` meets a hand-written `CAST(i AS DECIMAL(25, 22))` too, which can overflow and
  keeps its decline. A cast that keeps every digit cannot overflow, so ANSI, LEGACY and TRY give
  one answer and no guard is emitted.
* **B, a `BIGINT` head.** `claimsIntoDecimal` holds only a target within 18 digits, so a cast into
  a wide type was never `unguardedIntoDecimal` and `valid()` reached its `BIGINT` arm, which
  declined for every cast. A new arm ahead of it takes `integralIntoWide(c)` (any integral
  column) and returns `VarkaDecimalCastCompiler.operandValid`, the column's own validity, as
  the arm of a cast within 18 digits does. A computed operand still declines (the cast
  compiler's "computed or boolean operand"): `VarkaDecimalPairSuite.bigintCastNullTestDeclines`
  expects that message now.
* **C stays, and widens.** The forms that exceed the budget are the chain-depth cap, a named
  residual: the 12 outputs (6 of them under a comparison too) of 10.10, and, measured by this
  part's sweep, the choices of a `TINYINT`, `SMALLINT` or `INT` column (`coalesce(a, i)`,
  `CASE`, `nvl2`, `coalesce(a, y)`, `if(c, s, a)`) beside `DECIMAL(38, 37)` and `(38, 38)`: 10
  more outputs and 10 more conditions a mode, 22 and 16 in all. Their tree holds the int lane
  widened into the long chain, which keeps the cap of 16 (`VarkaEmitBudget.chainDepthCap`), and
  they fuse at an explicit `maxChainDepth` of 64; a `BIGINT` head is one lane and takes 64.

**The sweep** (`VarkaDecimalRescaleSweepSuite`) asserts it: the integral forms, as an output and
under a comparison, decline only for the budget: `a = i`, `i < a` and `BETWEEN i AND l`, and the
choices above at the two widest scales, 22 outputs and 16 conditions a mode over the 32 types,
which is C; at every other type `coalesce(a, i)`,
`coalesce(l, a)`, `CASE`, `nvl2`, `ifnull`, `if`, and the new `coalesce(a, y)` and
`if(c, s, a)` over a `TINYINT` and a `SMALLINT` column fuse. Twelve coverage rows
(`VarkaCoverageSuite.rescaleFamilies`: seven conditions and five values with an `INT`, `BIGINT`,
`SMALLINT` and `TINYINT` column) hold the values to Spark's.

**Run** (18 December 2026, on the laptop): `VarkaDecimalRescaleSweepSuite`,
`VarkaDecimalPairSuite` and `VarkaCoverageSuite` pass, and `dev/varka_regen_generated.sh --all`
was run. A standalone `CAST(i AS DECIMAL(20, 5))` as an output goes through `pair()` too, so the
9 forms of `casts_fused.tsv` (a `TINYINT`, `SMALLINT` or `INT` into `DECIMAL(30, 4)`, `(20, 0)`
and `(20, 5)`, declined in all three modes) and the 18 rows of `casts_suites.tsv` (the same
sources into `DECIMAL(20, 5)` and `DECIMAL(38, 18)`, in the three suites) flipped from declined
to fused, with `casts.tsv`, the census, `coverage.json` and `emitted_bytes.json` after them. The
counts of 22 and 16 are measured by the sweep at the laptop's lane count; CI's four-lane runners
read the same.

### Part 359d: the planted faults and the op-count test (19 December 2026)

*Built on `varka-359d-faults-opcount`, from master at `56ae59172ab`; from reading, with no JVM
run, its suites owed to CI.* Two of the items every earlier part left owed ("the planted faults
for row 504 as committed test flags, the op-count test", 10.4, 10.7 and 10.9), which the owner's
answer 1(b) of 19 December 2026 keeps in milestone 8. Not in this part: the pair-load node, the
conformance suite, the runner measurements and 359b.

* **The planted faults** are 11.7's three, each a switch of `VarkaPairFaults` (a package-private
  class of the `varka` package, per thread, read while the lowering builds a node or emits a
  load and never while a kernel runs, so no kernel built without one changes):
  `ULT_AS_SIGNED` (`DecimalWords.lessThan` reads the low words with `LT` or `LE`),
  `BOUND_ONE_PAST` (the load's check bounds at `10^p`, `VarkaVectorWalk.emitDecimalWord`) and
  `HIGH_FROM_LOW_REARRANGE` (the high word parked from the low word's rearrange, the sibling
  word of 11.7). Each has a test that runs the sound shape green, then the same under the switch
  and asserts the failure: `VarkaDecimalPairSuite.plantedSignedLowCompareFails` (`<`, `<=`, `>`,
  `>=` at `DECIMAL(38, 2)`, the failure a mismatch of answers on a named row, so a shape that
  stopped fusing cannot pass it), and in `VarkaDecimalWordSuite` `plantedBoundOnePastIsCaught`
  (the slot table at four lanes, failing where Spark's reader raises) and
  `plantedHighFromLowRearrangeIsCaught`. They follow `dropDecimalBound`'s test and
  `PLANTED_RESCALE_THEN_CHECK`'s: a switch in the production lowering, set only by a test. The
  proofs' half of 11.7 (the ring layer refuting `ULT` as `LT`, the one-off bound refuted by the
  carry layer) needs a solver run and stays with the proofs' runner.
* **The op-count test**, `VarkaDecimalOpCountSuite` (`PinsDefaults`, four long lanes): the vector
  invocations of `loopDense0` on `dev/varka_emit.sh --table`'s scale over two `DECIMAL(38, 2)`
  columns, as 10.4 scored them: `a < b` 23, `a = b`, `a <> b` and `a <=> b` 22, `a IS NULL` 10,
  written as the columns' ten (load and check) plus the operator's compares. 359b's
  forms (`-a < b`, `abs(a) < b`, `IN`) are predicted in 10.5 but were never scored by a run, so
  they are not pinned; a run of `--table` on them gives numbers to add.

**Done when** the three plant tests and the op-count suite pass in CI: each sound shape is green
and each planted one fails, in the same test.

**Suites CI must run:** `VarkaDecimalPairSuite`, `VarkaDecimalWordSuite`,
`VarkaDecimalOpCountSuite`, and the option matrix's bins that hold them. No generated file moves:
no default kernel changes.

### Part 359e: the pair-load node (20 December 2026)

359e built on `varka-359e-pair-node`, from master at `21aa7e06759`. No pull request number here:
the branch finds it.

**The owner's decision (20 December 2026, answer 17(a)):** build the pair-load node as its own
pull request, on 10.3's design: one `DecimalPair(ordinal, precision)` that loads, checks and parks
both words, which the two words project. It is to hold in one place what is side state on two
leaves: `Slots.pairLoaded`, `Slots.decimalTmp` keyed by the low word, the `guardScratch`
exemption, the CSE exemption, `GroupOps` taking the load back from the second word, the budget
suite's `pairedColumns`, and both words carrying the refusal. The compiler builds a column's
words in one method (`VarkaDecimalCompiler.columnPair`), the one place the node changes. The
proof is `emitted_bytes.json` byte-identical: the node is a refactor of the IR, and any move in
that file, in `coverage.json` or in a decline (the sweep's 22 outputs and 16 conditions a mode)
is a defect.

**Why this node does not reopen 2.2's "never a pair node".** 2.2 refuses a pair as a *value
inside the tree*: a node whose result is two vectors, which every lowering, the budget and the
reference would have to carry. This node is never an operand. The lowerings of 2.5 are written
over `x.hi` and `x.lo`, ordinary long-lane nodes, and read the same whether those are leaves or
projections of the pair: 10.4 chose that order for this reason. The pair's own result is a
side effect on parked locals, and nothing consumes it as a value. Analysis refuses a pair in
any operand position by name (`Analysis.pairNotWalked`).

**The invariant.** A `DecimalWord` stays a leaf of height 0 and counts as one node, and the pair
is transparent to every walk but three. It is held by construction: `childrenOf(DecimalWord)`
stays empty, so no walk over `childrenOf` sees the pair, and the word keeps its own props (weight
`DECIMAL_PAIR_LOAD_WEIGHT`, validity `Input(ordinal)`). The about fifty `childrenOf` walks of the
varka package (the budget's node count and height, `GroupOps` weights and the cost tally, the
validity passes, liveness, the plan's decline decisions, the lowering walks, range analysis, the
same-answer walk, the canonical and shrinking walks) therefore need no skip: none of them can
read the pair, and none changed. The pair is read by the three that need it, each through
`word.pair()`:

- the refusal pass (`Analysis.collectRefusals`): the word's entry is the pair's `refusal()`;
- the slot plan (`Slots`): `decimalTmp` and `pairLoaded` are keyed by the pair, which replaces
  keying by the low word;
- the load itself (`VarkaVectorWalk.emitDecimalWord`): the first visit of either word runs it
  under `pairLoaded.add(pair)`, as before, instruction for instruction.

**What moved to the pair, and what did not.** Moved: the key of `decimalTmp` and `pairLoaded`
(`DecimalWord.low()` is gone), the ordinal and precision rules (`DecimalPair.require`, held once
for the pair and its words), the bound, the refusal and the load's weight (`props()`), and
`columnPair` builds the pair once and takes its two projections. Not moved, and why: the
`guardScratch` and CSE exemptions stay tests on the word, because they ask about walked nodes and
the pair is never walked, so it needs neither; `Analysis.refusals` still holds an entry for each
word, because twelve consumers (the slot plan, the guard collects, the chain conditions, the
arm-cycle pass, the test hooks) look a refusal up per walked node, and moving the key to the pair
would change each of them; `GroupOps` still takes the load back from a word whose sibling is in
the group, which is the same rule over the same nodes. The budget suite's `pairedColumns` groups
by `pair()`.

**Why the pair is derived, not a child.** `DecimalWord` keeps the components
`(ordinal, word, precision)`, and `pair()` builds the record. A child component would end the
record in a cached `int hash` (VARKA-559, `VarkaVectorIRSharingSuite`) and put the pair into
`childrenOf`, `withChildren`, the topological order and the line map, and into each of the walks
above, where any one of them could move a byte. The pair has no child and no component of type
`VarkaVectorIR`, so it needs no `hash`. The 43 construction sites of the word are unchanged.

**Every switch over the IR gained an arm** (main: `VarkaVectorIR` seven switches and its `permits`, `Analysis` two,
`Slots`, `VarkaVectorWalk`, `VarkaRangeAnalysis`, `VarkaSameAnswer`, `VarkaKernelPlan`,
`VarkaChronoCompiler`). The arms that cannot fire throw `pairNotWalked`; the leaf-like ones
(`laneType` LONG, `childrenOf` and `withChildren` empty, canonical `decp:<ordinal>:p<precision>`)
are written out.

**The registry suites** (`git grep -l -E "getPermittedSubclasses|concreteNodeTypes|a node type
was added|never drew" sql/catalyst/src/test`, plus the cost and fuzz suites), each told the new
record: `VarkaIrGrammar.boundsOf` (draws none), `VarkaGuardSpecs`, `VarkaReference` (both
switches), `VarkaSmtNodes.REFUSED` (with its reason), `VarkaWordCensus`, `VarkaCanonicalIr`
(parses `decp:`), `VarkaReproductionSuite.theRest` (a lone pair, round-tripped),
`VarkaEmitCostSuite.awaitingRefit`, `VarkaIrFuzzSuite` (the undrawn set),
`VarkaWithChildrenSuite` (the undrawn set), `VarkaLaneTypeSuite` (the int-tree set, the instance
recipe, which emits the word that projects the pair, and the lane tables),
`VarkaRangeAnalysisSuite`, `VarkaWidthAuditProbe`, and `VarkaEmitterBudgetSuite` (the register
row coverage counts a word's pair, and `pairedColumns` groups by it). `VarkaNodePropsSuite`,
`VarkaVectorIRSharingSuite` and `VarkaLaneFuzz` need no edit: the pair declares its props, has no
child component, and its constructor refuses the probe's leaves as the word's does.

**The review's round (20 December 2026).** Five nits, three fixed: the SMT template refuses the
pair through `REFUSED` as every untemplated node does; `valid()` builds a wide column's validity
word from the pair too; the canonical parser's javadoc names `decp:`, and a test shows the
analysis refusing a pair in a tree. Two kept: the pair is a permitted record, so the passes
that read `childrenOf` accept one until the analysis refuses it by name, which is the owner's
node and the cost of a node that no tree holds; and the lane-type recipe emits the word that
projects the pair, since a pair is no root.

**The owner's answers (20 December 2026).** By the owner's answers 19(b) and 20(a) of 20 December
2026: CI proves this part (19(b)), and the `guardScratch` and CSE exemptions and the per-word
entries of `Analysis.refusals` stay on the words in this pull request (20(a)); moving them to the
pair, which re-keys the dozen refusal consumers, is a later part only if the owner wants it.

**Proof, owed to CI** (the builder ran nothing): `emitted_bytes.json` and `coverage.json`
unchanged after `dev/varka_regen_generated.sh --all`; `VarkaDecimalWordSuite`,
`VarkaDecimalPairSuite`, `VarkaTwoLaneConditionSuite`, `VarkaEmitterBudgetSuite`,
`VarkaDecimalRescaleSweepSuite` and the registry suites above green. Part 359d's op-count suite
(#2289: 23, 22, 22, 22 and 10 lane calls) is a second check that no byte moved, and that part's
fault hooks sit in `emitDecimalWord` and `DecimalWords` on lines this part does not touch.

## 11. 359a, the build plan (1 November 2026)

Written from master at `239995f4fe4` before the laptop's reading of the spike, so that 359a can
start the moment the reading lands, and refreshed on 7 November 2026 against master at
`0b682025e09` (the line numbers, the baseline figures of item 5 and the state of rows 503 and
538). Line numbers are that master's; Varka paths are under
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/` as in section 0.
359a is section 5's step 3, the pair's reading half; nothing below changes 359b's scope.

### 11.1 What exists now

1. **Row 347's leaf and reader are on master** (#1230), so section 0's branch line numbers moved:
   `emitDecimalLoad` is `varka/VarkaVectorWalk.java:613`, `Slots.decimalTmp` is
   `varka/Slots.java:333` (keyed by the leaf node, filled at `:988`), `Refusal.DECIMAL_SLOT` is
   `varka/Analysis.java:367`, `VarkaTypes.lane(DataType)` and `declineReason` are
   `varka/VarkaTypes.java:355` and `:406`, the decimal's entry `:515`, and the reader's declines
   naming this row are in `VarkaDecimalCompiler.java` (the wide-type reason at `:342`, the
   column's at `:856`). The 64-bit load
   is already the P form: two loads, the even and odd two-vector rearranges, the check folded
   under `emitGuardCollect`.
2. **The readers of the lane question**, by a grep of `VarkaTypes.lane(` and `storageBits` over
   every source set: six main files (`VarkaConditionCompiler` 3 sites, `VarkaNodeCompiler` 4,
   `VarkaTimeCompiler` 2, `VarkaDecimalCompiler` 2, `VarkaExpressionCompiler` 1, `VarkaTypes`
   itself 4) and six test files (`VarkaTypesSuite` 7, `VarkaArrowSource` 2, `VarkaLaneArrowSuite`
   2, `VarkaTypeConformance` 1, `VarkaSparkOracle` 1, `VarkaAnsiForm` 1). Section 2.3's list
   becomes this one.
3. **The spike's EPYC 7763 readings for 359a's two operators** (ns a row, P / A / S, from
   `sql/catalyst/benchmarks/VarkaDecimalPairSpikeBenchmark-jdk25-runner-epyc7763-results.txt` and
   its `-128bit` companion, runs 41239460136 and 41264904788 on `3acae72d6df`, as committed at `9c9f6ef5895`):

   | width | rung | the load and its 10^38 check | `x < y` into a selection word |
   |---|---|---|---|
   | 256 | in L2 | 0.9 / 1.5 / 1.6 | 1.0 / 1.0 / 1.4 |
   | 256 | in L3 | 0.9 / 1.5 / 1.8 | 1.1 / 1.0 / 5.9 |
   | 256 | past L3 | 1.1 / 1.6 / 1.9 | 1.5 / 1.5 / 6.2 |
   | 128 | in L2 | 135.3 / 66.9 / 1.6 | 165.2 / 43.7 / 1.4 |
   | 128 | in L3 | 137.5 / 67.0 / 1.8 | 168.7 / 44.7 / 5.9 |
   | 128 | past L3 | 136.3 / 66.6 / 1.9 | 168.7 / 45.2 / 6.3 |

   So on this host P leads the load at every rung and ties A on the compare; A's lead on `-x`
   (0.6 against 1.0 in L2) and on the choice (1.0 against 1.6 in L2) is 359b's, and is where P
   pays its two zip rearranges at the store.
4. **The L2 rung flatters S's branches.** S's `x < y` reads 1.4 in L2 and 5.9 in L3, its `abs`
   0.9 and 4.3, its choice 1.6 and 5.5, while P and A are flat across the two rungs and S's
   branch-free `-x` is too (0.7 and 0.8). The L2 rung times 4096 rows again and again, which a
   branch predictor can learn and a query's batches do not repeat; the rule below reads the L3 and
   past-L3 rungs for that reason.
5. **The baseline's sections that 359a fuses** (row path, ns a row, at 256 and at 128 bits, from
   `sql/core/benchmarks`' two files
   `VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and
   `VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`, the "spark row path
   (varka off)" lines, as #1258 left them; the figures first quoted here were the files'
   earlier ones): at `(38, 10)` the comparison filter 365.5 and 373.9 (one row in ten null: 325.9
   and 331.8), `<=>` 358.5 and 353.6, `IS NULL` 6.7 and 5.5 (one row in ten null: 178.2 and
   158.8), `x < y` as a value 358.3 and 359.2; at `(20, 2)` `<=>` 370.9 and 373.8, `IS NULL` 6.2
   and 4.8, `x < y` as a value 411.3 and 401.6. `IN`, `-x < y`, `abs(x) < y` and the choice need
   359b's operators. The null test without nulls is the one section where the row path does not
   pay a `BigDecimal` a row, so it is where 359a's margin is smallest.
6. **What 359a leans on**: row 503's two-lane decline is merged (#1262, 2 November 2026; it has
   its row in `PLAN.md`, "Done in part"): `VarkaKernelPlan.twoLaneMasksFallBack` and the
   `emit.declineTwoLaneConditions` conf (`SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS`) are on
   master. Row 538's host reading is merged too (#1255, 1 November 2026, without its default
   flip); 359a needs none of it beyond what 503 reads, since a species' lane count needs no
   module export. Still open: row 489's descriptor ("before 359", not started), and row 506's
   note that 359a emits `gt128` from the walk (the `PLAN.md` cell).

### 11.2 One design, a gate, and two exits

Sections 2.2 to 2.7 are the P design throughout: two word leaves sharing one load, one row per
lane, the borrow lanewise. 359a builds P. The three layouts are not three branches of this plan:

- **A** holds half a row per lane, which breaks the invariant 2.2 rests on ("one node, one lane",
  a row per lane in every vector the walk leaves on the stack). Building it would mean a leaf
  geometry of its own (two vectors per lane group that are not words of one row), a row's
  condition gathered by `Long.compress` into the long kernel's mask word wherever it meets another
  column, every lowering of 2.5 rewritten as Highway's cross-lane forms, and rows 360 to 363, 337b
  and 506, whose plans write a decimal's words as ordinary long-lane nodes, replanned. If the
  reading favours A, the owner is asked; A is not built inside 359a.
- **S** is the owner's answer (a) to question 3: the reference arm, emitted only as a row of its
  own where it beats both P and the row path. The spike shows that place, x86 at two long lanes
  (11.4), and 359a builds nothing of S.

### 11.3 The decision rule

Read once, when the laptop's reading is committed, over the committed files only, by minimums,
on 359a's two sections (the load with its check, and `x < y` into a selection word), at the in-L3
and past-L3 rungs (11.1 item 4):

1. **P is built** unless 2 or 3 holds.
2. **A replan**: A is faster than P by at least 1.3x (AGENTS.md's re-run threshold) on both
   sections at both rungs at one width of more than two long lanes (256 or 512 bits) on one host,
   the laptop's 512 bits included. The 128-bit columns are two-lane x86 columns, where P and A
   are both the Java fallback and 11.4 decides the case, so they are read under 11.4 and do not
   trigger this rule. The one 128-bit column that does bear on it is aarch64's, where the pair
   runs natively (11.4) and no reading exists yet: 359a's measurement step (11.8 point 5) runs
   the pair spike on the Arm runner, and rule 2 is applied to that column as to the 256- and
   512-bit ones. A 1.3x win by A there asks the owner for a replan of the aarch64 case alone; x86
   at 256 and 512 bits stays P. Then the owner is asked (11.2).
3. **S replan**: S is faster than P by at least 1.3x on either section at 256 or 512 bits on
   either host. Then the owner is asked whether S becomes an emission mode beyond two lanes.
4. A move under 1.3x is a tie and leaves 1. The laptop's 512-bit column is eight long lanes issued
   through its 256-bit datapath (`skills/vector-api-and-width.md`, "This machine's AVX-512 is 256
   bits wide"), and the verdict says so.

On the EPYC 7763's committed numbers 1 holds already: P is faster than A on the load at both rungs
(0.9 against 1.5, 1.1 against 1.6) and A ties on the compare, and S is slower than P on both
sections at both rungs. If the laptop triggers rule 2 or 3, the EPYC's reading travels with the
ask as the counter-evidence, not as a veto: a win on one machine is a machine-dependent winner,
and whether it pays for a replan is the owner's call. The verdict is written in 10.1, with the
laptop's files named and this rule applied; the cell of row 359 is updated in the same commit.

**The laptop reading and the verdict:** 10.1. Build P.

### 11.4 The width rule: what runs at two long lanes on x86

This is the one host-dependent choice, and it is made at planning, not at emit time from a
default: a JVM whose preferred long species has two lanes on x86 (`Lane.LONG.preferredLanes`
beside the instruction set, as row 503's `VarkaKernelPlan.twoLaneMasksFallBack` reads it) runs
every compare, blend and two-vector rearrange of the pair as the Java fallback (section 0, items
9 and 10; 11.1 item 3's 128-bit rows). The fact is read once on the driver into
`VarkaSessionEmit`, as 503's `declineTwoLaneConditions` default and 538's resolved level are,
carried with the plan so that the compile at planning and the evaluator's compile agree, and
pinned off in the test sessions so the committed oracles stay host-blind. `VarkaEmitOptions` does
not learn the host (538's 2.2: a record that varied by host under one rendering would hand one
class name two bodies). Consequences for 359a:

- **Every 359a filter or selection root declines there**, by 503's rule unchanged: the
  comparisons, `<>`, `<=>` and the null tests are conditions of a long-driven kernel.
- **A comparison as a projected value still fuses** (2.6, where 503 leaves projections fused), as
  P's fallback, and is measured against the row path; if it loses it declines by the same
  mechanism with the measured reason.
- **aarch64 at 128 bits fuses** (the Neoverse N2's census cells, all intrinsic).
- **The case S wins is left to a row of its own** (11.8 point 3): at 128 bits S's `x < y` reads
  5.9 in L3 against P's 168.7 and the row path's 373.9 for the comparison.

### 11.5 What is layout-independent, built first

Each of these commits leaves `emitted_bytes.json` unchanged and survives an A or S replan:

1. **The registry** (2.3): `Storage` (`Plain`, `Bitmap`, `DecimalSlot`), `Read` (`Lanes(lane,
   words)`), `ByPrecision` bands (18 and one word naming 347; 38 and two words naming this row);
   `lane(DataType)` answers only for `Plain` storage, the decimal compiler asks `read(DataType)`;
   every reader of 11.1 item 2 with the answer it now gets, listed in the pull request;
   `types.tsv` gains `storage` and `words`, and `dev/varka_new_lane.py`, `VarkaLaneArrowSuite`,
   `VarkaTypeConformance`, `VarkaArrowSource` and `VarkaCoverageDifferentialSuite` follow.
2. **The four unsigned `CompareOp` members** (`ULT`, `ULE`, `UGT`, `UGE`): canonical form, the IR
   parser (row 502's `everyNodeTypeRoundTrips`), the reference evaluator by
   `Long.compareUnsigned`, the emitter's operator names, an IR fuzz grammar sequence of its own
   seed, a budget weight and a cost-model feature on row 352's awaiting-refit list, the warm-up's
   long block and `VarkaWarmupReachSuite`. No SQL expression maps to them yet, so no shape's bytes
   move.
3. **The proof file's ring layer**, `sql/varka/proofs/decimal128.smt2` from `VarkaProofFiles`
   over the code's constants: with `v = hi * 2^64 + lo`, the word lowerings of `<`, `<=`, `=` and
   `<=>` equal the integer comparisons, and for each `p` from 19 to 38 the check's two compares
   against the constant pair hold exactly when `|v| <= 10^p - 1`, with a bound one off refuted at
   each `p`. Value semantics, so layout-free.
4. **The compiler's front half**: the compile-time `Pair(lo, hi, type)`, the literal pair (two
   long-table slots, the unscaled value's words), the sign extension `Pair(x, SHR(x, 63))` of a
   64-bit operand at one scale, the declines above 18 renamed to the forms still owed (unequal
   scales naming 360 and 363; a decimal in an int-driven kernel; a negative scale), behind no
   switch yet since nothing emits a pair; the census's notes on the 22 pairs of section 6
   corrected to name 360 and 363.
5. **The fixtures and oracles**: the slot table's and the word edges' data (section 3 items 1 and
   2) with `ArrowColumnVector.getDecimal` and `BigDecimal` as oracles, and
   `VarkaTypeConformance` taught sixteen-byte slots and a `Decimal` oracle (question 4).
6. **The width rule's predicate** (11.4), which is 503's and is on master: nothing to build.

### 11.6 What depends on the layout (P, built after the verdict)

7. **The word leaf** `DecimalWord(ordinal, Word, precision)`, rendering `decw:`, and the shared
   load: `Slots.decimalTmp` keyed by the ordinal for this leaf, the first word emitted loading
   `a` and `b`, taking both rearranges, arming the check and parking its sibling; a body split by
   the budget loads again per group (347's `perGroupBodiesUnderTheBudget`). This interface - one
   load per column per group, two word nodes - is what 360, 361 and 337b consume.
8. **The check** (2.4): `gt128` twice and an `or` under `emitGuardCollect`, `Refusal.DECIMAL_SLOT`
   unchanged, emitted under a null test as well; emitted from the walk, as row 506's note says.
9. **The lowerings of 359a's forms** (2.5's first eight lines): `=`, `<`, `<=`, `>`, `>=`, `<>`,
   `<=>`, `IS [NOT] NULL`, a literal operand, `d18 < d38` at one scale; the comparison as a value
   through row 27's boolean output.
10. **The proof's carry layer** for those forms: the words as emitted, wrapping stated by
    `mod 2^64` and the unsigned compare as the compare of the words read `mod 2^64`. Negation,
    `abs` and their borrow are 359b's sections of the same file.
11. **Coverage rows** of a "DECIMAL lane pair" family over section 3 item 4's fixtures, for 359a's
    forms only, each naming its verification for row 490; the generated files in
    `ADDING_A_TYPE.md`'s order.

### 11.7 Tests, proofs, predictions, costs

**Tests.** The slot table (section 3 item 1, `ownJvm`, at 2, 4 and 8 long lanes through
`lanesOverride`, precisions 19, 20, 30 and 38, lengths 1, 3, 37 and 64, both bodies); the word
edges for 359a's operators (section 3 item 2: a low word with its sign bit set under a zero high
word, equal high words with low words either side of `2^63`, `hi = -1`, every null pattern); the
unsigned compares in the fuzz suite and the reference; the parser round trip; an op-count test
(`PinsDefaults`); `VarkaTypesSuite` flipped (the decline now for a negative scale only, `read`
per band); the two-lane decline of a pair condition beside 503's suite, with a projected
comparison fusing; `VarkaDecimalConformanceSuite` over both representations (11.8 point 6); the
coverage differential, the golden suite's Varka arm, and the option matrix dispatched on the
branch. **Planted faults** for row 504, each under a test flag: `ULT` lowered as the signed `LT`
(caught by the word edges' sign-bit row and refuted by the ring layer), the check's bound at
`10^p` instead of `10^p - 1` (the slot table's `10^p` row and the proof's one-off refutation),
the sibling word parked from the wrong rearrange (the word edges, every row).

**Predictions, registered before the build**, scored in section 10:

1. **Op counts** on `dev/varka_emit.sh`'s scale, per lane group, the load counted once a column:
   the check 11 lane calls against 347's 6, `x < y` 5, `x = y` 3, `x <> y` 4, `x <=> y` 3, a null
   test 1 (2.5's table).
2. **No existing shape's bytes move**: `emitted_bytes.json` gains rows and changes none, and the
   `option_arms` digests are unchanged, since 359a adds no option.
3. **The comparison filter at `(38, 10)` at 256 bits on the EPYC 7763** is 10 to 50 times faster
   than the row path's 365.5 ns a row (section 4's prediction 4, kept); `<=>` and `x < y` as a
   value in the same band.
4. **`IS NULL` without nulls** is faster than the row path by 1.5 to 4 times only, against 6.7 at
   `(38, 10)` and 6.2 at `(20, 2)`: the kernel still loads and checks sixteen bytes a row where
   the row path reads the validity alone.
5. **At 128 bits on the EPYC 7763** the filter sections decline and tie the row path within the
   family's band; `x < y` as a value fuses and is 2 to 5 times faster than the row path's 359.2
   (section 4's prediction 5; the band is kept, its anchor requoted from the files as they stand).
6. **The census** moves by 2 fused pairs, `isnull` and `isnotnull`; `negative` and `abs` wait
   for 359b.
7. **`width_audit.json`'s 128-bit column** records one refusal per 359a coverage row that is a
   filter, and none for the projected comparison. This holds only if the audit simulates the
   two-lane host as 503's merged rule does; a check of the audit's simulation is a step of the
   build.

**Costs.** The proof file's ring and carry layers for 359a are about 30 checks (four compares and
twenty bounds, each with its refutation, and the carry forms), priced at VARKA-245's observed
ratio of about 0.8 from its spiked form: under 5 s per solver, the spiked form's time stated in
the pull request (risk 5). The slot table is 96 kernels (four precisions, three lane counts, four
lengths, two bodies), about 7 ms a cold emission by VARKA-280's measurement plus the fork's start:
under 10 s; the calibration table's sessionless JUnit class (VARKA-328) ran far under its estimate,
so the measured time is reported and joins the table. The word edges and the conformance suite
are of the size of 347's, seconds. The build's CI steps are read against
`sql/varka/ci/step-budget.tsv` in the pull request.

*21 November 2026:* the negation and `abs` rows of the pair's conditions add 40 lines to
`sql/varka/proofs/decimal128.smt2` (the negation's borrow and `abs` over the words, each proven
unsat), regenerated by `VARKA_PROOFS_REGEN=true` and run through `dev/varka_prove.sh --lint`, all
verdicts as expected.

### 11.8 Open points for the lead

1. **The margin for A.** Section 2.1 says "the owner's margin" and no record names one.
   *Recommended:* 1.3x by minimums at the in-L3 and past-L3 rungs, as 11.3 writes it, and a win
   by that margin asks the owner for a replan rather than building A.
2. **Row 503 is merged (#1262).** 359a's width rule is 503's predicate and conf, both on master,
   so there is no twin to carry and no row to add; this point is settled and kept only so that
   prediction 7 can name what it rests on.
3. **S at two long lanes on x86.** At 128 bits S reads 1.8 to 6.3 ns a row on 359a's sections
   against P's fallback at 135.3 to 168.7 and the row path's 373.9 for the comparison, so it is the
   only form that fuses well there. Under the owner's answer (a) to question 3 it is a row of its
   own. *Recommended:* open that row now (a scalar subtree in the kernel's loop feeding the
   selection word), owned outside 359a, placed in this milestone only if its done-when claims x86
   hosts at 128 bits, otherwise as a scope item beside `m10/SCOPE.md` item 101.
4. **Row 489** is ordered "before 359" and not started. *Recommended:* do not wait. 359a adds one
   leaf and four compare members; 489 moves them with every other node when it lands.
5. **Measuring 359a's sections on its own head.** Section 5 puts the measurement in 359b, but
   four of the baseline's sections are 359a's forms. *Recommended:* dispatch `benchmark.yml` on
   359a's branch at 256 and 128 bits on the EPYC 7763 (runners, not the laptop) and score 11.7's
   predictions 3 to 5 in 359a; 359b measures its own. Also dispatch
   `VarkaDecimalPairSpikeBenchmark` on the Arm runner (`runner: ubuntu-24.04-arm`, row 575), whose
   128-bit column is the one reading rule 2 still lacks (11.3).
6. **The conformance suite's checks while 348 is open.** *Recommended:* the decimal suite runs the
   load, the null and the ordering checks over both representations (the reader already compares
   below 19 digits), and leaves the choice and cast checks owed to 359b and 364.
7. **One proof file.** *Recommended:* `decimal128.smt2` is one file; 359b appends the borrow,
   negation and `abs` sections.

### 11.9 Order, files and size

Commits 1 to 6 of 11.5 in that order, then 7 to 11 of 11.6 after 11.3's verdict, each green
alone, with the switch-free front half first because nothing emits a pair until 7.

| file | what (layout) |
|---|---|
| `varka/VarkaTypes.java`, its readers (11.1 item 2) | `Storage`, `Read`, `ByPrecision` (none) |
| `varka/VarkaVectorIR.java`, parser, reference | unsigned compares (none); `DecimalWord` (P) |
| `VarkaDecimalCompiler`, `VarkaConditionCompiler` | pair, literal, sign extension (none) |
| the same, `VarkaTimeCompiler` | 359a's lowerings (P) |
| `varka/Analysis.java`, `Slots.java`, `VarkaVectorWalk.java` | the shared load, the check (P) |
| `varka/VarkaEmitBudget.java`, cost register, warm-up | compares (none); the leaf (P) |
| `proofs/decimal128.smt2`, `VarkaProofFiles.java` | ring layer (none); carry layer (P) |
| tests | slot table, word edges, fuzz, conformance, coverage rows, planted faults |
| generated | `types.tsv`, `coverage.json`, `docs/sql-varka.md`, `width_audit.json` |
| generated | `emitted_bytes.json`, the census |

**Size**: about four days, as section 5 said, of which the layout-independent half is about one
and a half and can start before the reading; one pull request, or two if the lead wants the
registry change (11.5 item 1) reviewed alone, since it touches every reader of the table.
