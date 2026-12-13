# VARKA-777: Count `dec` as fused for the entries that lack only it

## 1. Where this came from

Row 777 (filed 13 December 2026 from the census gap read on master `685273a9b52`): of 184
in-scope entries 95 are fused for every type they admit, and 24 of those short are short only of
`dec`. Each of the 24 records `dec^` (fused in part) and ties its pair band (precision 19 to 38)
to rows 359, 360, 362, 363 or 337b. The census counts such an entry as unfused; the band's
coverage is 40 of 68 entries over a lane pair, 44 of 68 up to 18 digits. This file holds the
parts of the row; part 777a is `+` and `-`, whose notes tie the band to row 360, which is Done.

## 2. The admission check, done (part 777a)

The check: does every shape of `+` and `-` over a decimal above 18 digits fuse, as a projection
output and under a comparison, at more than one scale, so `dec^` may become `dec`? Evidence on
master `379acc25095` plus #2158.

Fused, with a coverage row that compares the fused answer to the row engine in every mode
(`VarkaCoverageSuite`, families "DECIMAL wide add" for comparisons and "DECIMAL wide add values"
for outputs, the lane pair's store):

- scale 2: `d19 + d19 < d38`, `d19 - d18b >= d38`, `d19 + d19`, `d19 - d18b`; the 38-digit cap
  with the scale kept: `d38 - d38b < d38` and `d38 + d38b`, null under LEGACY, a declined batch
  under ANSI with a TRY domain;
- scale 4 and a rescaled operand: `d19 + d9s4 < d19`, `d19 - d9s4`, `d38 + d9s4` (capped at
  DECIMAL(38, 4)), `d38 - d9s4 < 0`;
- scales 9 and 10, the cut forms: `d3810 + d3810b > d3810 - d3810b`, `d3810 + d3810b`, the split
  form `d30s2 + d38s10` and `d38s10 - d30s2`, the digit form `d38s9 + d38s10` and
  `d38s10 - d38s9`; `try_add` and `try_subtract` beside each.

Declined, and it is not covered: `DECIMAL(38, 0) + DECIMAL(38, 10)`, typed DECIMAL(38, 6), whose
rescaled operand can pass 38 digits. `VarkaDecimalCompiler.splitSum` declines it with "a decimal
sum whose rescaled operand can pass 38 digits is row 363's guarded split form", and
`VarkaDecimalPairSuite.splitFormsDecline` holds that. The form is part 363c3 (PR #2132, open),
so `+` and `-` do not fuse at every scale yet and the claim stays `dec^`. (A sum whose scale is kept,
`d38 + d9s4`, also rescales an operand and fuses behind 360c2's `rescaleGuard`; only the cut
form of two scales is guarded by 363c3.) The row's premise that
`+` and `-` tie to 360 alone is short by row 363: class C of 360's own table names it.

Two further limits stay as notes, not blockers: at two long lanes (128-bit vectors) every pair
shape declines and the row engine answers (`VARKA-360.md` 11.6), and the capped forms need four
long lanes or more by the chain cap.

## 3. The design

### 3.1 What changes

`census_curated.txt`: the notes of `+`, `-`, `try_add` and `try_subtract` said "but a pair
rescaled past 18 digits" without naming the case; they now name it and 363c3. No type claim
moves, so no count moves.

### 3.2 What is deliberately unchanged

The 22 other entries of the row's 24, and every claim of `dec^`. `try_add` and `try_subtract`
(not among the 24: they miss `ym` and `dt` too) share the compiler path and the note's text, so
their notes follow `+` and `-`. `VARKA-363.md` gives the flip of `+`, `-`, `try_add` and
`try_subtract` to 363c3's own census edit; row 777 verifies it afterwards (one coverage row for
the guarded form at two scales).

### 3.3 Registered op counts

None; no emitter change.

## 4. Files

| file | what |
|---|---|
| `sql/varka/plans/m8/VARKA-777.md` | this plan |
| `sql/varka/plans/m8/census_curated.txt` | four notes name the blocking case |
| generated census and docs | regenerated; no count moves |

## 5. Tests, and what each is for

No test is added: the coverage rows and `splitFormsDecline` above are the evidence. They were
rerun for this part on master `379acc25095` plus #2158 (section 9).

## 6. The measurement

None.

## 7. Risks

1. A note text a test reads: grep of tests for the old clause finds none (section 9).

## 8. Sequencing

One commit for the plan, one for the notes and the regenerated files.

## 9. Outcome

Rerun on 13 December 2026: `VarkaCoverageSuite` "every documented expression compiles to a fused
kernel" and "every predicate row compiles as a projection entry" (2 passed),
`VarkaCoverageCompositionFuzzSuite` "every coverage row" (2 passed, 20 in the family run) and
`VarkaDecimalPairSuite` whole (57 passed, `splitFormsDecline` among them).

Census before and after: 184 in-scope entries, 95 fused for every admitted type, 155 for at
least one; the lane-pair band 40 of 68 entries and the long band 44 of 68. Unchanged: `+` and
`-` keep `dec^`. Which of the 24 could flip now: only the tie rows 360 and 362 are Done (359 and
363 are Started, 337b is in `m10/SCOPE.md` item 140), and no entry's ties are all Done, so none
flips: `abs` and `negative` wait on 359's remainder, `*` on 363, the comparisons and
conditionals on 359 and 363, `hash` and `xxhash64` on 337b.
