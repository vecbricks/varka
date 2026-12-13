<!--
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements.  See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License.  You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# VARKA-743: Check and bound a wide cut product by its result type

## 1. Where this came from

Row 743 of `m8/PLAN.md`, filed 9 December 2026 from the review of #2032. `wideCutProduct` in
`VarkaDecimalCompiler.java` is the one product builder that skips `ResultType.ofProduct` and
`mistyped(...)`, which `wideningProduct`, `pairProduct`, `checkedProduct` and the long `product`
call, and its live check, `wideCutOver`, compares the quotient's words with
`DecimalWords.bound(DecimalType.MAX_PRECISION())` whatever type the caller passes.

## 2. The admission check, done

The change is worth building only if no well-typed product changes. Every cut product Spark
builds has precision 38 (the rule's digits are at least 40, so both the loss-allowed and the
strict rule cap at 38), so `bound(type.precision())` is `bound(38)` and the live check is the
same words. The scale is `max(38 - (p - S), min(S, 6))` where precision loss is allowed and
`min(S, 38)` where not; the compiler reads the types and never the setting
(`VARKA-363.md` 11.4.5), so the mistyped check accepts either scale and declines every other
type. What the check would have rejected: a hand-built product typed other than those two, which
today reaches `Cut.ofProduct(...).orElseThrow()` and builds at the declared type.

## 3. The design

### 3.1 The mistyped check

`wideCutProduct` computes the two types Spark gives the product (precision 38 and the two
scales above) and, before reading an operand, declines through `mistyped(m, "product", rule,
type)` where the node's type is neither; the rule it names is the one the node's scale matches,
else the one of the node's own `allowPrecisionLoss`, read for the message alone.

### 3.2 The bound

`wideCutOver` takes the product's `DecimalType` and compares with `DecimalWords.bound(
type.precision())`; `wideCutProduct` passes its `type`.

### 3.3 What is deliberately unchanged

`Cut.checked` already compares against the result type's digits. `cutProduct`, `cutSum` and the
split sum are other forms; `cutProduct` and `cutSum` have no mistyped check either (the review
found it), which this row does not cover. Past the mistyped check `wideCutOver`'s type is always
the 38-digit one, so its precision parameter is generality, pinned at 30 by a test of the
function alone.

## 4. Files

| file | what |
|---|---|
| `VarkaDecimalCompiler.java` | the check and the bound |
| `varka/VarkaDecimalArithmeticSuite.java` | a hand-built mistyped cut product declines |
| `VarkaDecimalCutSuite.java` | the guard at a type's bound and one past it |

## 5. Tests, and what each is for

- Mistyped: a spy `Multiply` of two `DECIMAL(38, 10)` typed at a wrong precision and at a wrong
  scale declines with "typed ... where Spark's rule gives ...", as the other forms' test does.
- Guard: `wideCutOver` at precisions 38 and 30: not set at `10^p - 1`, set at `10^p`, set at
  `2^128`, the quotient's upper words.
- No behaviour change for a well-typed product: the existing cut suite, product suite and
  `emitted_bytes.json` (regenerated, no diff) as the oracles.
- Fails before: the tests land first against the old body (commit one), then the fix.

## 6. The measurement

None: a compile-time check and a constant that equals the old one at the only precision Spark
types a cut product.

### 6.1 Predictions, registered before the run

1. The two new tests fail on the first commit and pass on the second.
2. `emitted_bytes.json` does not move.

## 7. Risks

1. A scale Spark gives that neither formula yields would decline a well-typed product; the
   cut suite's census of every ordered pair of the 779 types over both settings would show it.

## 8. Sequencing

1. The plan and the row. 2. The tests and the `wideCutOver` signature, body unchanged (red).
3. The check and the bound (green).

## 9. Outcome

Built on `varka-743` in three commits: the plan, the two tests with `wideCutOver`'s new `type`
parameter ignored (red), and the check and the bound (green). Prediction 1 held: on the red commit
`mistypedCutProductDeclines` failed with the DECIMAL(30, 6) product `fused` (the defect: a
mistyped product built at its declared type) and `wideCutGuardFollowsTheType` failed at p = 30
(the guard stayed set at `10^30`'s neighbour of `10^38 - 1`); on the green commit both pass, with
`VarkaDecimalCutSuite`, `VarkaDecimalProductFormSuite`, `VarkaDecimalProductSuite`,
`VarkaDecimalPairSuite` and `VarkaDecimalArithmeticSuite` (99 tests, 0 failed). No behaviour change
for a well-typed product: its type is the 38-digit one, whose bound is the constant the guard had,
and the cut census of `VarkaDecimalCutSuite` (every ordered pair of the 779 types under both
settings) still passes, so no well-typed scale is declined. The review's fix round adds the node's
own setting to the message, a strict-setting case and well-typed controls under both settings.
Left for later: `cutProduct` and `cutSum` have no mistyped check (section 3.3).
