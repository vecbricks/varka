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

# VARKA-723: Scope the matrix to the proof-files suite when a proof changes

## 1. Where this came from

Row 723 of `m8/PLAN.md`, filed 5 December 2026: #1965's diff was the renderer `VarkaProofFiles.java`,
`decimal_scale.smt2` and a results file, and `suites()` of `dev/varka_matrix_scope.py` names a suite
only when a changed file's own name ends in `Suite`, so it named nothing and the run fell back to
the whole plan (98 bins on the fork, 238 on vecbricks) although `VarkaProofFilesSuite` covers the
change and costs 3.1 s. The row names the file `VarkaMatrixScope.suites()`; the function is
`suites()` in `dev/varka_matrix_scope.py`.

## 2. The admission check, done

The rule is worth adding only if the suite the rule names is the one that reads what the rule
matches. `VarkaProofFilesSuite` (`sql/catalyst/src/test/scala/.../codegen/varka/`) renders and
compares every file of `sql/varka/proofs/` through `VarkaProofFiles.java` (same directory, java
test tree), so a change to either is that suite's. What the check would have rejected: a helper
whose suite is not named after it, which still falls back to the whole sweep, the safe default.

## 3. The design

### 3.1 A `PROOF_FILES` rule

Beside `OPTIONS` and `OPTIONS_SUITE`: `PROOF_FILES` matches
`codegen/varka/VarkaProofFiles\.java$` and a path under `sql/varka/proofs/`, and `suites()` adds
`VarkaProofFilesSuite` once for any match. The docstring says so.

### 3.2 What is deliberately unchanged

The `SUITE` rule, `OPTIONS`, and the fallback to the whole plan when nothing is named.
`dev/varka_ops/pre-pr.sh`'s `pick_suites` is the local gate's own picker and is not the matrix's
scope; it is not touched.

## 4. Files

| file | what |
|---|---|
| `dev/varka_matrix_scope.py` | the rule, and a case in `SuitesSelfTest` |

## 5. Tests, and what each is for

`SuitesSelfTest.test_a_proof_change_adds_the_proof_files_suite_once`: the renderer and two files
under `sql/varka/proofs/` name the suite once; a later diff with a suite and two look-alike paths
names only the suite. Planted on a copy (the rule replaced by one that matches nothing), it fails.

## 6. The measurement

None.

### 6.1 Predictions, registered before the run

1. The self-test passes with the rule and fails with the rule disabled.

## 7. Risks

1. A look-alike path scoping a run too narrowly: the regexes are anchored (`^sql/varka/proofs/`,
   `VarkaProofFiles\.java$`), and the self-test pins a look-alike.

## 8. Sequencing

1. The plan and the row. 2. The rule and its case.

## 9. Outcome

Correction to 2 and 3.1, from the review: `VarkaProofFilesSuite` compares only the files
`VarkaProofFiles.render()` returns (top-level `*.smt2`), not the proofs' `README.md` or `spec/`,
which `VarkaStandardExamplesSuite`, `VarkaStandardDeltasSuite` and `VarkaCoverageSuite` read; and
the suite is Scala under `src/test/scala` while the renderer is Java under `src/test/java`. The
rule is therefore `sql/varka/proofs/<name>.smt2` and `VarkaProofFiles.java`, not the whole
directory. `VarkaProofFiles` is also called by five suites (`VarkaChronoSuite`,
`VarkaDivisorProofSuite`, `VarkaEmitterDivisionSuite`, `VarkaEmitterYmDivideSuite`,
`VarkaSmtTermSuite`), so a renderer change names them with `VarkaProofFilesSuite`
(`PROOF_FILES_USERS`); the sibling renderers fall back to the whole plan. Built on `varka-723`:
`PROOF_FILES`, `PROOF_FILES_SUITE` and `PROOF_FILES_USERS` in `dev/varka_matrix_scope.py` and two
cases in `SuitesSelfTest`. Prediction 1 held: the self-test (11 cases) passes, and with the rule
replaced by a pattern that matches nothing, on a copy, the new case fails. `dev/varka_ops/pre-pr.sh`'s
`pick_suites` is unchanged and still names no suite for a proof-only diff.
