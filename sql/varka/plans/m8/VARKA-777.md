# VARKA-777: Count `dec` as fused for the entries that lack only it

## 1. Where this came from

Row 777 (filed 13 December 2026 from the census gap read on master `685273a9b52`): of 184
in-scope entries 95 are fused for every type they admit, and 24 of those short are short only of
`dec`. Each of the 24 records `dec^` (fused in part) and ties its pair band (precision 19 to 38)
to rows 359, 360, 362, 363 or 337b. The census counts such an entry as unfused; the band's
coverage is 40 of 68 entries over a lane pair, 46 of 68 up to 18
digits. This file holds the
parts of the row; part 777a is `+` and `-` (settled by 363c3's own census edit, below) and
part 777b is `*` and `try_multiply`; part 777c (9.1) is `abs`, `negative` and their
`try_` forms.

## 2. Part 777a: `+` and `-`, settled by row 363

The 777a check found that `+`, `-`, `try_add` and `try_subtract` stayed `dec^` only for the
guarded split form, `DECIMAL(38, 0) + DECIMAL(38, 10)` (`VarkaDecimalCompiler.splitSum`, then
declined by name; `VarkaDecimalPairSuite.splitFormsDecline`). Part 363c3 built that form and made
the flip itself: on master the four entries read `dec` (`census_curated.txt`), their coverage
rows are the "DECIMAL wide add" and "DECIMAL wide add values" families and the cut families at
scales 2, 4, 9 and 10. Nothing is left of 777a to build, and this branch's earlier edits of the
four notes are dropped in favour of master's.

## 3. Part 777b: `*` and `try_multiply`

### 3.1 The admission check, against master

Row 363 is Done (#2186, `VARKA-363.md` 10.10) and row 362 was already. Coverage rows that read a
decimal column above 18 digits at more than one scale and fuse exist for both families
(`VarkaCoverageSuite`): scale 2 and 4 (`d19 * d18b`, `d19 * d9`, `d19 * d19`),
scale 8 and its cut (`d19s8 * d19s8b`), scale 10 (`d38s10 * d38s10b`, `d20s10 * d20s10b`),
scale 38 (`d38s38 * d38s38b`) and the checked form C (`d38 * d38b`, `d20 * l`, `d18 * d38`),
with `try_multiply` beside them. So the rows the row asks for are there, and none is added.

The census rule of `VARKA-363.md` 11.6 (part 363b2, item 3) is not "a row fuses" but "the products'
class sweep declines nothing at the cap". `VarkaDecimalProductSuite` on this branch prints
`product class sweep: 186 classes, 186 examined, 0 skipped, 4 with one shape at the cap` under
the default setting, and `178 classes, 178 examined, 0 skipped, 4 with one shape at the cap, 22
with one shape over a size bound` with `allowPrecisionLoss=false`. Row 741 made the 4 the cap's
own (they were counted as a size bound before). The rule says any such class keeps `dec^` and the
note names the count; the cap is the design of 11.3 decision 9, and no row lifts it.

### 3.2 What changes

`census_curated.txt`: the notes of `*` and `try_multiply` drop "the pair counts with 362 and 363
at every precision to 38", which named rows that are Done, and name the 4 classes at the cap and
their source. No claim moves, so no count moves.

### 3.3 Left alone

The other 21 entries of the row's 24: `abs` and `negative` wait on 359's remainder, the comparisons
and conditionals on 359, `hash` and `xxhash64` on 337b (`m10/SCOPE.md` item 140).

## 4. Files

| file | what |
|---|---|
| `sql/varka/plans/m8/VARKA-777.md` | this plan |
| `sql/varka/plans/m8/census_curated.txt` | two notes name the cap |
| generated census and docs | regenerated; no count moves |

## 5. Tests, and what each is for

Parts 777a and 777b add no test (part 777c adds `VarkaDecimalSignSweepSuite`, 9.1): the coverage rows above and the product sweep are the evidence, rerun here
(section 9).

## 6. The measurement

None.

## 7. Risks

1. A note text a test reads: grep of tests for the old clause finds none.

## 8. Sequencing

One commit for the plan and the notes, one for the regenerated files.

## 9. Outcome

Rerun on 14 December 2026 on master plus this branch: `VarkaDecimalProductSuite` and
`VarkaDecimalPairSuite` (counts in the pull request), with the sweep lines above. Census before
and after, unchanged by this row: on master at merge 180 in-scope entries (row 778 moved four
out), 107 fused for every admitted type, 162 for at least one; the lane-pair band 40 of 66 entries
and the long band 46 of 66. `+`, `-`, `try_add` and `try_subtract` are `dec` by 363c3; `*` and
`try_multiply` (not among the 24) keep `dec^` for the 4 classes at the cap, each declining in one
shape only. No row owns lifting the cap: it is 11.3 decision 9's design, so this row names the
sweep (row 741's count) as the blocker and files no part for `*`.

### 9.1 Part 777c, 16 December 2026: the sign functions, and what the probe found for the rest

The owner's word of 16 December 2026 is that milestone 8 closes only when its census target is
met (120 entries fused for every admitted type, 658 of 877 pairs). The close audit
(`results/VARKA-354-close-audit.md` section 5) named 13 entries lacking only `dec` as the
cheapest set, on the reading that the remainder of row 359 is an optimization plus tests, not a
fusion blocker. A JVM probe of that reading (every `DECIMAL(p, s)` pair over p in
{1, 9, 18, 19, 20, 28, 38} and five scales each, 32 types and 1024 ordered pairs, under both
`allowPrecisionLoss` settings, each form as an output and as a condition) found it holds for four
entries and not for the rest:

* `abs`, `negative` (the negation), `try_abs`, `try_negative` take one operand and no coercion:
  all 1024 forms fuse in both settings. `VarkaDecimalSignSweepSuite` now compiles all four over
  every one of the 779 types, as an output and under a comparison, ANSI off and on, and fails on a
  decline. These four became `dec` (the `^` mark, "fused in part", is gone), with coverage rows
  at both bands (`try_abs(d38)`, `try_negative(d38)` and the two comparison forms added; the
  `d9` `try_` rows that were `Owed(777)` are rendered into `decimal_refinement.smt2`).
  `date_minus_date`, whose coverage row `d2 - d` is differential, claims `date`.
* The eight comparisons, `equal_null`, `coalesce`, `if` and `when` decline 260 of the 1024 forms
  (25 percent): a pair whose common type needs a rescale up of a wide operand by more than 18
  digits (`DECIMAL(19, 0)` against `DECIMAL(19, 19)`), or a cast down that cuts a scale
  (`DECIMAL(1, 1)` against `DECIMAL(38, 0)`; the reasons name rows 350, 359 and 363). Both are
  code, a wide rescale up and a rescale down with Spark's rounding, not a claim, so they keep
  `dec^`. `in` as an output declines for a non-literal element. `*` keeps its four product
  classes at the chain cap (3.1), and `hash` and `xxhash64` wait on 337b.

Census on this branch: 112 entries fused for every admitted type (107 before), of 180, and 660
pairs of 877 (655 before), against the target of 120 entries and 658 pairs: the pair threshold is
met and the entry threshold is 8 short. The census counts at emit level 2, an x86 session's
(`census_curated.txt`); on an x86 host with two 64-bit lanes or fewer the lane pair's outputs are
refused for every entry (`results/VARKA-612-refused.txt`), `abs(d38)` and `+` among them. The cheapest next entries, each needing code: `between`, `ifnull`,
`nvl`, `nvl2`, `nullif`, `nullifzero` and the comparisons and conditionals (one shared build:
the wide rescale up past 18 digits and the rescale down, which closes 13 entries at once).

*16 December 2026, later:* that shared build is `VARKA-359.md` 10.10, on `varka-census-rescale`: the
wide rescale up past 18 digits and the rescale down with `HALF_UP` (Spark's comparison does round
the finer operand), and 17 entries moved to `dec`, 129 of 180.
