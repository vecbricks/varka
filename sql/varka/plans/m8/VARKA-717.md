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

# VARKA-717: Give a bin a deadline that fits its host

## 1. Where this came from

Row 717 of `m8/PLAN.md`, filed on 2 December 2026 by the owner's word of that day, from the
option matrix of #1927 (MaxGekk/spark run 46844334964): bin b172 straggled twice, "planned 581 s,
deadline 1920 s, stopped at 1920 s", first on an AMD EPYC 9V74 and then an EPYC 7763, both with
four cores, where two of its units each finished correctly in 703 s. #1922's matrix
(vecbricks/varka run 46832313523) hit it the same day in bin b020. The row names the fix: scale
the deadline by the runner's core count against the plan's reference host, or cut the unit set
for a host below some core count.

## 2. The admission check, done

The row's first option was checked against b172's own record and rejected. The run's straggler
record and unit logs (run 46844334964's `varka-option-matrix-b172` artifact) name the host as
"AMD EPYC 7763 64-Core Processor, 4 cores" - the count the planner sizes bins for, "two JVMs at a
time on the runner's four cores" (`dev/varka_matrix_bins.py`) - so a deadline scaled by the
runner's cores is 1920 s on that host too. What the record shows is the plan low: the bin's nine
units took 692, 682, 479, 471, 472, 80, 475, 57 and 3 s, 3,411 s in all, about 1,750 s of wall
time on two lanes plus setup, against a plan of 581 s. A stop computed from the plan cannot be
right when the plan is low, and the second option (cutting the unit set below some core count)
meets the same four cores. The check points at a stop that moves with the units that finish,
which no plan estimate can undercut.

## 3. The design

### 3.1 The stop moves with the units that finish

The bin runner writes its stop as an epoch second to `target/varka-units/<bin>/<bin>.deadline`,
initially `STARTED + max(1920, 3 x PLAN_SECONDS)`, the stop it had. `run_unit`, after a unit
writes its seconds, moves that stop to `now + max(PROGRESS_GRACE, 2 x the unit's seconds)`, never
past `STARTED + 2 x the planned stop`, and never earlier than the stop already there. The
watchdog no longer sleeps the deadline once: it reads the file every second and stops the units
when the stop has passed.

A bin whose units all hang has no finishes, so its stop stays the planned one - the straggler
detection is unchanged for the case it was built for. So does a bin whose first unit outlives the
planned stop: no finish has moved the stop by then, and that bin is still cut at the plan's
stop, which is the limit this design has. A bin whose units end, slowly, is not cut
mid-way. A hung unit behind finished ones is still cut within the extension of the last finished
unit's time, since every extension is bounded by twice that unit's time past its finish.

### 3.2 What is deliberately unchanged

- The initial stop's formula and floor, the planted-straggler input, the TERM/KILL grace, and the
  straggler record's fields. The record's deadline field now prints the stop the bin reached,
  which is the planned stop unless a unit finished.
- No JVM, compiler or IR code is touched; a slow bin costs wall time, not answers.

### 3.3 Registered op counts

None: no emitter change, so no count moves.

## 4. Files

- `.github/workflows/varka-option-matrix.yml` - the bin runner's stop, its extension and the
  watchdog's poll, and the step's `PROGRESS_GRACE`.
- `dev/varka_bin_units_test.py` - the workflow text's tests: `PROGRESS_GRACE` joins the step's
  environment, and one test is added.
- `dev/varka_matrix_bins.py` - the planner's comment about the 90-minute timeout, which the
  moving stop changes the terms of.
- `dev/varka_ci_ledger.py`, `dev/varka_matrix_stragglers.py` and `sql/varka/.agents/ci-triage.md` -
  the straggler record's readers and the triage note, which the new record field touches.

## 5. Tests, and what each is for

- `test_the_step_declares_the_progress_grace` (new): the step's own environment declares
  `PROGRESS_GRACE`, which the extension reads; a rename in the workflow that the test's copy of
  the environment did not follow would silence the extension in every real bin.
- `test_a_finished_unit_is_listed_with_its_exit_and_seconds` (extended): the record now reads
  "planned 1 s, deadline 6 s" for the bin whose instant unit moved the stop, so the printed stop
  is not silently the planned one again.
- `test_a_bin_whose_units_finish_moves_its_stop` (new): two units, one instant and one 5 s long,
  under a stop of 5 s. The instant one moves the stop to 10 s (twice the planned stop, the cap),
  so the bin ends by its units with status 0, with room for the watchdog's second of poll. Planted check: with the extension disabled the test
  fails - "3 != 0", the bin is stopped as a straggler at 3 s - and it passes with the extension.
- `test_a_bin_past_its_deadline_is_stopped_named_and_starts_nothing_more` (unchanged): a bin whose
  units hang still stops at its planned stop, is named and starts nothing more.
- The step's environment is held to the harness's: `PROGRESS_GRACE` and `DEADLINE_FLOOR` must
  carry the same values in the workflow and in the test's copy, so a workflow that changed either
  cannot silence the difference.
- The file's other tests are unchanged; after the merges of master the file runs 34.

## 6. The measurement

Not a benchmark: the test's own wall time (the new test runs in 5-6 s against its 3 s stop) is
the measure that the extension works, and the planted check is the measure that it is needed.
The review of 5 December measured the same in code: with the extension removed the bin stops at
the planned stop and the test fails with status 3.

## 7. Risks

- A bin that is progressing but far past its plan now runs longer: its stop is bounded by twice
  the planned stop, and the runner's job timeout remains the outer bound.
- A bin whose first unit outlives the planned stop is cut as before, since no finish has moved
  its stop; the design answers bins that make progress, not a host whose first unit alone
  exceeds the plan's stop.
- The stop file is written through a temporary and renamed, and read with a numeric check, so a
  poll that races a write cannot read an empty file and stop a healthy bin.
- Concurrent units extend the file: each write is a monotone increase, and the last writer wins
  with a later stop, never an earlier one.
- The watchdog polls once a second instead of sleeping: 3,600 wake-ups an hour, which costs
  nothing measurable beside the units it watches.

## 8. Sequencing

One commit: the workflow change, the test file's change and this plan, with row 717 moved from
`Filed` to `Started` in `m8/PLAN.md`.

## 9. Outcome

Built on `varka-717-deadline`. `dev/varka_bin_units_test.py --selftest` runs **34 tests, all
passing** at this head; the planted check (the extension disabled) fails the new test with
"3 != 0" while the rest pass, and with the extension restored the whole file passes. The row's own estimate - b172's
3,411 s of units against a plan of 581 s on the plan's four cores - is what the design answers:
the stop of a bin that is making progress follows its units, and the planned stop still ends a
bin whose units all hang.
