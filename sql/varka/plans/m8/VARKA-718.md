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

# VARKA-718: Give a pull request's matrix its changed suites, and the full sweep to master

## 1. Where this came from

Row 718 of `m8/PLAN.md`, filed 3 December 2026 by the owner's word of that day, from the option
matrix's wall-clock: twelve open pull requests on 3 December each dispatched a matrix of about 250
bins, about 2,000 bin-minutes a run, while the pools that run them are 40 fork slots and 20 on
vecbricks. The owner asked for the per-pull-request matrix to run its changed suites only, with
the changed bins first, and the full sweep to be master's.

## 2. The admission check, done

The two-stage plan already computes the changed suites: the "Find the changed suites" step writes
`target/varka-bins/changed` from the merge base, the "Plan the bins" step hands it to the
planner's `--stages two --changed-suites`, which puts those suites' bins in its `first` list and
every other unit in `rest`. The
first stage gates the second (VARKA-637). What was missing is a way to stop after `first`; the
check is that the input and the filter are the whole of it, and that a pull request that changes
no suite still runs the full matrix, since its change reaches code no suite list names.

## 3. The design

### 3.1 A scope input, applied when the plan is read

The workflow gains the input `scope`, a choice of `changed` and `full`, defaulting to `full` - a
dispatch that names nothing keeps today's behavior, and the scheduled master run is `full` by its
own silence. The "Plan the bins" step reads it as `SCOPE` and gives the plan and the scope to
`dev/varka_matrix_scope.py`, which decides on the planner's **own `first` list**, not on the
changed files: the planner drops a suite it does not run, for its exclusions, its stages or its
cap, and a run whose changed files hold only dropped names would otherwise plan zero bins and
finish green. With a non-empty `first` the script empties `rest`, so the second stage's matrix has
no jobs, and the summary says how many bins run; with an empty `first` it warns and leaves the
whole plan. A changed run also skips the Build's reach-record lookup, which no bin of it reads.

### 3.2 What is deliberately unchanged

- The planner: `first` and `rest` are what they were; only the consumer of `rest` changes.
- The stage gate and the bins' own steps: a changed run is the first stage alone.
- The schedule and every dispatch that does not name the scope: full, as today.

### 3.3 Registered op counts

None: no compiler code.

## 4. Files

- `.github/workflows/varka-option-matrix.yml` - the `scope` input, the plan step's filter and its
  summary lines.
- `dev/varka_bin_units_test.py` - two tests of the input and the filter.

## 5. Tests, and what each is for

- `Scope.test_the_workflow_declares_the_scope_input`: the input exists, offers exactly `changed`
  and `full`, and defaults to `full`, so a dispatch that names nothing keeps the full matrix.
- `Scope.test_the_plan_step_drops_the_rest_and_falls_back`: the plan step reads `SCOPE`, drops
  `rest` with `jq`, and warns when no changed suite was found.

## 6. The measurement

Not a benchmark. The measure of the change is a pull request's matrix after it: the same PR
dispatched with `scope=changed` should plan the bins of its changed suites only, and the summary
should say so. The first such dispatch will be recorded here once it runs.

## 7. Risks

- A pull request whose changed suites are few but whose change reaches broader code would be
  under-measured. The mitigation is the fallback (no changed suites means the full matrix) and the
  master sweep, which keeps the exhaustive coverage.
- The default is `full`, so an operator who forgets the input spends the old time rather than
  losing coverage.

## 8. Sequencing

One commit: the workflow, the tests and this plan, with row 718 in `m8/PLAN.md`.

## 9. Outcome

Built on `varka-matrix-changed-scope`. `dev/varka_bin_units_test.py --selftest` passes with the
two new tests, and `dev/varka_matrix_scope.py --selftest` covers the three cases: a changed run
with bins drops the rest, a changed run with none keeps the whole plan, and the full scope leaves
it alone.

Owed, not in this change: the ops dispatchers (`~/varka-ops/matrix-vb.sh`, `fork-matrix-queue.sh`
and `dev/varka_ops/matrix-after-build-link.sh`) do not yet name `scope=changed`, since an input
the dispatched workflow does not declare fails the dispatch; they follow once this workflow is on
master's branches.
