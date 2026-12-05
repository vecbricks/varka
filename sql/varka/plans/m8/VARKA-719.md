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

# VARKA-719: Teach the coverage harness the pair form of a wide decimal's input

## 1. Where this came from

Row 719 of `m8/PLAN.md`, filed 3 December 2026 by the owner's word of that day, from #1939's
class-K rows. `VarkaCoverageHarnessSuite.domains()` failed for `d38 - d38b < d38` and for
`d38 + d38b` with `IllegalArgumentException: no lane reads a DecimalType(38,2) input`, thrown by
`VarkaDomains.laneValue`. A first attempt dropped the two rows' domains to land #1939; the
coverage suite's own rule - every row whose kernel can decline a batch names its domain -
rejected that, which is why this row exists instead.

## 2. The admission check, done

`VarkaDomains.laneValue` reads a fixture row's value as the lane holds it: ints for the narrow
lanes, a long for the long lane, raw bits for the floats, and - since VARKA-347 - a decimal's
unscaled long when its precision is 18 or fewer. Every row of the coverage table with a domain
and a decimal input today is within those 18 digits, so the gap never showed: the first guarded
rows over a `DECIMAL(38, 2)` operand are 360c1's, and they throw. The check is therefore that the
harness's model of a value must carry a wide decimal's two words, as the guard spec's `Values`
and the kernel's own pair nodes do.

## 3. The design

### 3.1 The value a wide decimal's input holds

`laneValue` gains the wide-decimal case, carrying the two words the kernel reads; the guard
spec's `Values` reads the wide-decimal column's limits (the `10^38 - 1` check and, where a domain
names one, the TRY form's null test) from those words, as it reads a pair node's guards today.

### 3.2 What is deliberately unchanged

- The harness's long-based path for every other input.
- The class-K kernels and their guards: this is the oracle, not the code under it.

### 3.3 Registered op counts

None: test-harness code only.

## 4. Files

- `sql/core/src/test/java/org/apache/spark/sql/execution/VarkaDomains.java` - `laneValue` and the
  paths that feed the guard spec; the filter form's decimal stand-in; the edges fixture's
  wide-decimal rows.
- `sql/catalyst/src/test/java/.../varka/VarkaGuardSpecs.java` where its `Values` model needs the
  pair form.
- `sql/catalyst/src/test/java/.../varka/VarkaReference.java`, whose mixed evaluator reads a
  `DecimalWord(HIGH)` from the high-word table.
- `sql/catalyst/src/test/scala/.../varka/VarkaGuardSpec.scala`, the Scala face's high-word
  overload.
- `sql/core/src/test/scala/.../execution/VarkaCoverageDifferentialSuite.scala`, the edges view's
  wide `d38` and `d38b`.
- The harness suite's and the guard edge suite's tests.

## 5. Tests, and what each is for

- `VarkaGuardEdgeSuite`: the class-K sum's check (`outside38` over a pair's words) answers at
  `+/- (10^38 - 1)` and declines one past either end, and the planted low-word-only read passes
  `10^38`, so a reader without the high word fails the test.
- `VarkaCoverageHarnessSuite`: a wide decimal input's lane value carries both words, and a
  hand-built capped-sum kernel's verdict reads them in place over the edges fixture, inside and
  outside. No compiler arm on this base emits the class-K shape, so the verdict's own path is
  tested there.
- The class-K rows themselves are on 360c1's branch, not this base. On that branch
  (`ecc2542549f`) with this change, `VarkaCoverageHarnessSuite` ran 3,025 tests with no
  failure, both rows' `domains()` cases among them.

## 6. The measurement

Not a benchmark: the harness suite's own run is the measure, and its time should not grow beyond
the two rows it enables.

## 7. Risks

- The pair form is the kernel's own representation; the harness must read the words exactly as
  the kernel carries them, or the verdict is computed over a different value than the kernel
  sees. The guard spec's existing pair handling is the model to follow.
- The row's size estimate, "small", is optimistic: the two words reach the guard spec's value
  model, which is long-based today.

## 8. Sequencing

One commit: the harness's value model and the harness suite's tests, with the row's two class-K
rows enabled by it (`VARKA-360.md` records it when it lands).

## 9. Outcome

Built on `varka-719-harness-pair`. `VarkaDomains.laneValue` reads a 128-bit decimal as its two
words; the guard spec's `Values` carries the high word beside the low one; and `VarkaReference`
reads a `DecimalWord(HIGH)` from that table rather than the low word's sign extension.

Two harness pieces the value model alone did not cover, found by running the two rows on
360c1's branch:

- The edges fixture's `d38` and `d38b` topped out at thirty-five digits, so the capped sum could
  never leave `10^38 - 1` and the domain's outside partition was empty. The edges view
  (`wideDecimalView`) scales them by `10^19` and adds four bigint rows at the long's ends; the
  answer fixtures keep their original values.
- The filter form compared a decimal output with a typed null, which Spark folds to an empty
  relation before any kernel sees it. It now uses `VarkaAnsiForm.comparand`, the typed zero the
  FALSE-AND positions already use.

Tests: `VarkaGuardEdgeSuite` 15 passed; `VarkaCoverageHarnessSuite` 3,009 passed (its
`domains()` factory's guarded rows and the two new tests); `VarkaCoverageDifferentialSuite` 80
passed. On 360c1's branch (`ecc2542549f`) with this change, `VarkaCoverageHarnessSuite` ran
3,025 tests with no failure, both class-K rows' `domains()` cases among them. A bound on a
wide-decimal input is refused rather than read as its low word; no compiler arm records one.
