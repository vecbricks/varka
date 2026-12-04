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


# VARKA-720: Give a pull request's matrix the configurations its change can reach

## 1. Where this came from

Row 720 of `m8/PLAN.md`, filed 4 December 2026 from the first day the changed-suite scope ran in
production (row 718, repaired by #1943). Two measurements from that day:

- #1898 changed six suites and its scoped matrix planned **eight bins**, against the full sweep's
  252. The scope worked, and the run cost minutes.
- #1938 changes nine suites and would still plan about **twelve bins**, each of which runs every
  suite under every configuration; #1898's eight bins likewise sat in configurations its change -
  decimal casts - cannot reach.

The scope is per suite only. The second axis, the option matrix's configurations - the emitter's
options, the lane widths, the guards' modes - is still run whole for every changed suite, and it is
now the largest remaining multiplier of a pull request's matrix.

## 2. The admission check, to do

The planner (`dev/varka_matrix_plan.py` and its `first` list) decides which bins run; the workflow's
scope step (`dev/varka_matrix_scope.py PLAN.json --scope changed`) only empties `rest`. Before
designing, establish: (a) which configurations a suite's bins belong to, and where the planner keeps
that mapping; (b) whether a changed file's options can be read from the change itself - a compiler
file names the options it reads, `VarkaEmitOption` registers them - or whether a suite-to-options map
must be written; (c) what a wrong guess costs: a configuration a change does touch but the filter
drops would be a hole in the measurement, and the master sweep is the only backstop.

## 3. The design to decide

Not yet chosen. The candidates, to be priced in the plan's section 10 before one is built:

- A `configs` input beside `scope`, naming configurations explicitly, defaulting to all.
- A derived filter: the changed suites' options, from the option registry, keeping the bins of the
  configurations that set at least one of them.
- Leave it alone: accept twelve bins per PR and rely on the cheap scoped run.

## 4. Files

Owed once the design is chosen: the planner or the workflow's plan step, `dev/varka_matrix_scope.py`
and its selftest, the workflow's inputs and summary line.

## 5. Tests

Owed: a filter that drops a configuration the change cannot reach, keeps one it can, and leaves the
plan alone when nothing is filtered - each a unit test on a scratch plan, as `varka_matrix_scope.py`'s
selftest does today.

## 6. The measurement

The measure is a pull request's matrix before and after: bins planned, wall-clock, and no lost
coverage against the master sweep.

## 7. Risks

- A dropped configuration is a silent coverage hole; the fallback must favour running too much.
- The option registry may not say which options a suite exercises, which would make the derived
  filter guesswork - the admission check in section 2 settles that before anything is built.

## 8. Sequencing

Plan-only until the owner picks a candidate; then one change: the filter, its tests, the workflow.

## 9. Outcome

Filed, nothing built.
