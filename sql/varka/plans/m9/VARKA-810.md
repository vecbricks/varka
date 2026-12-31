# VARKA-810: A comparison of two decimals whose common type drops fraction digits fuses again

*Written on 29 December 2026, before the code. Built on `varka-810-decimal-bound`, and brought to
master's state of 31 December on `varka-810-decimal-bound-r`, where row 671's cap of 32 for a tree
of the int and the long lane changed prediction 1.*

## 1. Where this came from

Row 810 (`rows/810.md`), filed by the sync of row 808. SPARK-62676 changed the comparison of two
decimals whose common type passes 38 digits. Spark rounded the operand of the finer scale to the
common scale, so `0.5 = 1` held for `DECIMAL(38, 38)` against `DECIMAL(38, 0)`. It now compares
such a pair exactly, by `ExactDecimalBound`, the floor or the ceiling of the finer operand at the
common scale. Varka compiles no decimal floor or ceiling, so the row engine runs `d38s38 = d38s0`,
and `BETWEEN`, `nullif` and `nvl2` over such a pair.

## 2. The admission check, done

Read again on master at `7851da5fbac`.

- **What Spark builds** (`DecimalPrecisionTypeCoercion`). `a` is the finer operand, `b` the other,
  `s` the common scale, and the common type is `DECIMAL(38, s)`:

  | comparison | exact form |
  | :--- | :--- |
  | `a < b`, `a >= b` | `floor(a) < b`, `floor(a) >= b` |
  | `a > b`, `a <= b` | `ceil(a) > b`, `ceil(a) <= b` |
  | `a = b` | `floor(a) >= b AND ceil(a) <= b` |
  | `a <=> b` | `coalesce(` the form of `a = b` `, a IS NULL AND b IS NULL)` |

  The operands mirrored take the mirrored bound. The rounded comparison stays beside the exact one,
  joined by `AND`, but for a constant `a` of an inequality, a subquery and a correlated equality.
  `ExactDecimalComparison` holds both, a `RuntimeReplaceable`, which the compiler unwraps already.
- **The node.** Over a literal scale `0 <= target < s` its type is `DECIMAL(38, target)`. The
  bound of a `DECIMAL(p, s)` value has at most `p - s + 1 + target <= 38` digits, so it is NULL
  only for a NULL input and raises in neither ANSI mode.
- **What refuses it today.** `VarkaDecimalCompiler.pair` has no arm for the node, and
  `VarkaConjunctOrder.errorFreeNode` does not list it. Nothing else stands in the way: the rounded
  comparison, its `coalesce` and its null tests fuse.
- **The form of section 3**, as a Python model of the emitted network with 64-bit words: 24380
  values, the floor and the ceiling, for every `1 <= k <= p <= 38`, at 0, the precision's ends, the
  multiples of `10^k` and one either side of them, and seeded values of both signs. All agree with
  the integer floor and ceiling. The check would have rejected a dividend past `2^128` and a long
  dividend past `2^52`; it found the second at twelve `(p, k)`, those of the rounding cut's guard.

## 3. The design

### 3.1 The bound

`k = s - target` digits go, `1 <= k <= p`. No new IR node: the sums are `IntArith`, the divisions
`ScaleDown` with `ScaleRound.DOWN` and `ConstDivide`, whose proofs stand.

**An operand past 18 digits** (a pair of words), with `c = 0` for the floor and `10^k - 1` for the
ceiling:

    m = v + 10^p + c                    both words, >= 0 and below 2^128
    q = floor(m / 10^k)                 ScaleDown, DOWN, bound 2 * 10^p - 1 + c
    bound = q - 10^(p - k)

`10^p` is a multiple of `10^k`, so adding it moves the quotient by exactly `10^(p - k)` and leaves
no sign to handle. `ceil(v / d) = floor((v + d - 1) / d)`. `m` can pass `2^127`, which is why it is
read unsigned, as `ScaleDown` reads its magnitude.

**An operand within 18 digits** (one long):

    y = (u + c) >> k                    arithmetic, so floor((u + c) / 2^k)
    q = ConstDivide(y + ((y >> 63) & (1 - 5^k)), 5^k)
    bound = (q, q >> 63)

`ConstDivide` truncates, and `1 - 5^k` below zero makes the truncation the floor. It is exact below
`2^52`. At the twelve `(p, k)` that can pass it (`p` of 16 to 18, `k` up to 7) `u + c` is guarded to
`[(5^k - 2^52) * 2^k, 2^(52 + k) - 1]`, and a batch past the guard goes to the row engine. The
rounded comparison beside the bound has the same guard to within `10^k`. The wide form over the
sign-extended long would need none and was dropped: the batch declines for the cut anyway, and the
form is past two long lanes' cap of 16 levels.

The bound's validity is its operand's.

### 3.2 What is deliberately unchanged

- The rest of `floor` and `ceil` over a decimal: row 351 of milestone 8. The arm takes
  `ExactDecimalBound` alone, and only in the shape of section 2.
- The rounded comparison beside the exact one, its batch guard at those twelve `(p, k)` included.
- `VarkaConjunctOrder` still counts the rounding cast as one that can raise, as it does every
  decimal cast that is no widening.
- Two long lanes (128 bits): the caps and the refusals of the neighbouring decimal forms hold. A
  bound past 16 levels declines there, as the rounding cut beside it does.

### 3.3 Costs

A bound is at most 30 levels high in the model of section 2, and the rounding cut beside it 33, so
the bound moves no comparison past the default cap of 64. An equality holds two bounds and one cut,
where the rounded comparison held one cut.

## 4. Files

| file | what |
| :--- | :--- |
| `VarkaDecimalCompiler` | the arm of `pair`, and the node's validity and null test |
| `VarkaConjunctOrder`, `VarkaFamily` | the node cannot raise; the family's text names it |
| `VarkaDecimalBoundProofFile`, `decimal_bound.smt2` | the proof |
| the suites of section 5 | the tests |
| `matrix/skips.tsv`, `accepted.tsv` | the arms whose caps refuse the nine rows, and their count |

## 5. Tests, and what each is for

- `decimal_bound.smt2`, under Z3 and cvc5: section 3.1's identities for every `k`, and the ranges
  for every `(p, k)`; and that a guard one wider, a sum one off, or the truncation with no bias, is
  wrong.
- `VarkaDecimalCutSuite`: the two words of the bound against `BigDecimal`'s FLOOR and CEILING, for
  each form, at the ends, the multiples and seeded values of both signs, and the twelve guards. It
  alone reads the bound apart from the comparison.
- `VarkaDecimalRescaleSuite`: every condition over every pair of types as Spark coerces it, beside
  the cast form that holds the rounding cut, in both ANSI modes, with nulls; and an 18-digit operand
  cut by one digit, inside the guard and past it.
- `VarkaDecimalPairSuite`: `a < b` and `a = b` at `DECIMAL(38, 10)` beside `DECIMAL(38, 2)`.
- `VarkaConjunctOrderSuite`: a conjunct over the bound cannot raise.
- `VarkaDecimalRescaleSweepSuite`: no form declines for the exact comparison any more.
- `VarkaCoverageSuite`: the nine rows as Spark coerces them, beside the nine with a cast.

## 6. Predictions, registered before a run

1. At four or more long lanes the sweep declines none of its 35328 main forms a mode. Of the
   integral ones 22 outputs and 16 conditions decline for the cap, the counts before the sync. By
   reasoning; CI confirms it.
2. At two long lanes 6931 forms a mode decline for the cap: the 6898 before the sync, and 33 which
   the exact form's conjunctions take past 16 levels, `<=>` 8, `equal_null` 8 and `nullif` 17, where
   an 18-digit operand meets one that is itself rescaled. By a model of the tree heights in Python.
   That model reads 886 of the exact forms as fused before the sync where the pinned counts give
   960, so this is the likeliest of the three to be wrong. `VARKA-810`'s review found the `<=>` and
   `equal_null` ones; the first text said 6898.
3. At `maxChainDepth=32` the row checks of `d38s38 <=> d19` and `equal_null(d38, d38s38)`, which
   fused there before the sync, decline: the `coalesce` over the exact form is about 34 levels.

**Corrected on 31 December 2026, still before a run.** Row 671 raised the cap of a tree of the int
and the long lane from 16 to 32 where a long vector has 256 bits, so prediction 1's integral
counts become **20 outputs and 14 conditions**. The heights are read off `VarkaDecimalLowering` by
a model in Python: at a cut of 9 or 10 digits from 38 the rounding cut is 31 levels and the bound
29.

| form | as an output, held to the cap whole | as a condition, by conjunct |
| :--- | :--- | :--- |
| the five choices at scales 37 and 38 | 33: 10 decline | 34 and more: 10 decline |
| `a = i` at scales 37 and 38 | 35: 2 decline | 32: both fuse |
| `i < a` at scales 37 and 38 | 36: 2 decline | 34: 2 decline |
| `a BETWEEN i AND l` | 32 at `DECIMAL(19, 19)` and `(20, 19)`, which fuse; 35 and more at the other 6, which decline | 34 at scales 37 and 38: 2 decline |

Four of the forms are at exactly 32, so a level missed in the model moves a count. The model agrees
with what a run has read: the 10 outputs master pins, and the skips of `maxChainDepth=32`, where
`d38s38 = d38s0` fused as a filter and declined as an output. Predictions 2 and 3 do not change:
no form of theirs has an int column.

No benchmark is asked for: the comparison ran on the row engine, and the row's "Done when" names no
speed.

## 7. Risks

1. An equality beside a deep operand passes the method byte budget and declines. The sweep would
   show it over columns; over a product or a sum nothing here does.
2. The regenerated files (coverage, emitted bytes, width audit) move by the nine rows.

## 8. Outcome

To be filled in when CI has run.
