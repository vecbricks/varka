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


# VARKA-722: Give the matrix run a terminal verdict, not a queued one

## 1. Where this came from

Row 722 of `m8/PLAN.md`, filed 5 December 2026 from the round's reading of the option matrix.
The row records two sightings: a fork matrix run that showed `queued` with 195 of 200 jobs done
and none failed, and #1952's Build, the same at 18 of 26. Every lead in that round merged on the
jobs evidence instead of a verdict. The row read the cause as the reader's, and proposed to teach
the `dev/varka_ops/` helpers to read `jobs[]`; the task's direction moved the fix to the workflow:
the matrix should publish a terminal verdict from its own job results, and the reader should
never have to assemble one.

## 2. The admission check, done

The check is the run-level status against the jobs, read through the Actions API on 12 December
2026. It shows the status is GitHub's aggregate, not the matrix's answer:

- Fork Build run 48912634266 (`varka-731`, 01:24Z): run `status` **queued** beside **44 jobs -
  21 completed, 20 in progress, 3 queued** (`pyspark-pandas-connect`,
  `pyspark-pandas-slow-connect`, `pyspark-pandas-slow`). A non-Varka workflow, the same status.
- Fork matrix run 48913779104 (`varka-732`, 01:35Z): run `status` **queued** beside **252 jobs -
  33 completed, 15 in progress, 204 queued**. The queued jobs are bins waiting for a runner, not a
  bin that failed to start.
- #1965's matrix run 47544625116 (vecbricks, 5 December): the last bins b130-b139 were created at
  17:02 and started at 19:04-19:17, waits of 7,400 to 8,100 s, while ~195 of the run's jobs had
  finished. The queued jobs at the row's sighting were those bins, the run's own tail behind
  `max-parallel` and the pool, not a job the workflow lost.
- #1952's Build run 47496456312 (`varka-651b-complete-arm`, 5 December): the last jobs to start
  are `pyspark-pandas-slow` (created 08:27, started 09:07), `pyspark-pandas-connect` (09:12) and
  `pyspark-pandas-slow-connect` (09:15, finished 10:24): 40 to 48 minutes of waiting for a runner.

GitHub's run shows `queued` for as long as any job in it waits; it is not the matrix misreporting
and not a stuck job. **What the check rejected:** a final job alone does not change the run-level
status (a job waiting for the bins *is* one of the waiting jobs), so the row cannot close as
`Done` by the workflow; and there is no never-started cell or `max-parallel` starvation to repair.
The workflow can give one check that names the answer, which is what this change builds.

## 3. The design

### 3.1 A verdict job the run's checks name

`.github/workflows/varka-option-matrix.yml` gains a final job, `Option matrix: verdict`, after
`report`, with the build job's admission condition and `always()`:

- it reads `needs.build/first/rest/report.result` and `needs.gate.outputs.tests`, and turns them
  into one green or red check: red when the build failed, when a stage ended `failure` or
  `cancelled`, when the gate found a failed unit, or when the report failed; skipped stages are
  neutral, so a green first stage with an empty second stage is green;
- it names the run's failed jobs from the Actions API (best effort - a lookup failure changes
  neither the verdict nor the exit status) so a red check says which bins failed, naming every
  conclusion the verdict counts as red, `cancelled` and `timed_out` among them, since a bin cut
  by its 90-minute timeout ends `cancelled`;
- it writes the verdict to the step summary and annotates it, and exits 1 on red, so the run's
  conclusion and the check agree.

The two readers that classify a run's failed jobs are taught the job is derived, not a test:
`dev/varka_ops/watch-infra.sh` skips it as it skips the report, so a bin's runner fault still
classifies as infrastructure and the automatic rerun still fires, and it now lists a job
cancelled by its own 90-minute timeout, which a slow bin ends as; `dev/varka_ci_ledger.py` lists
it in `REPORTING`, so its failure becomes no step line and does not displace the report's line.

The condition repeats the build job's `github.repository != 'apache/spark'` and
`github.event_name == 'workflow_dispatch'`, so on a schedule or on upstream the job is skipped as
every other job is and does not turn a skipped run green or red.

### 3.2 What is deliberately unchanged

The `report` job keeps its declining check; the `gate` keeps its stage decision; `first` and `rest`
keep their matrices. The `dev/varka_ops/` readiness and push readers (`matrix-link.sh`,
`watch-any-ready.sh`) are unchanged; only the two tools that would otherwise misclassify the new
job's failure are taught it.

### 3.3 Registered op counts

Not an emitter change; no kernel or op counts move.

## 4. Files

| file | what |
|---|---|
| `.github/workflows/varka-option-matrix.yml` | the `verdict` job and the header paragraph that says why |
| `dev/varka_bin_units_test.py` | the verdict step's test: the needs results to green or red |
| `dev/varka_ops/watch-infra.sh` | the verdict's failure is derived, as the report's is |
| `dev/varka_ci_ledger.py` | the verdict is a reporting job, not a step line |
| `sql/varka/plans/m8/PLAN.md` | row 722's state and outcome |
| `sql/varka/plans/m8/VARKA-722.md` | this plan |

## 5. Tests, and what each is for

`dev/varka_bin_units_test.py` runs the workflow's verdict step text with each needs combination:
all green; a failed first stage; a failed build with every later job skipped; a failed report; a
gate that found a failed unit; either stage skipped and both stages skipped (the zero-bin plan,
green); and it holds the verdict's admission condition to the build's, not merely to its own
terms. The failure they would catch that no other test would: a verdict that calls a cancelled or
failed bin green, a run of zero bins red, or an admission condition that drifts wider than the
build's. A stub `gh` runs the failed-jobs lookup and asserts a cancelled bin is named, and a test
holds the workflow's job name to the ledger's `REPORTING` and the watcher's case.
`dev/varka_ci_ledger.py`'s selftest holds the verdict in `REPORTING`, so its failure does not
become a step line.

## 6. The measurement

Two runs of the matrix on the fork, both with `configs=defaults`:

1. the green run on this pull request's branch, `scope=full`: the defaults configuration over
   every suite, 14 bins at most 612 s, and the verdict job green;
2. the red run on a scratch branch beside it, carrying one deliberately failing Varka suite that
   is never pushed to the pull request's branch, `scope=changed`: the changed suite's bins fail
   and the verdict job is red in the same run that reaches `completed`.

### 6.1 Predictions, registered before the run

1. The green run reaches `completed`/`success`, and `Option matrix: verdict` concludes `success`:
   every bin of one configuration starts at once, so no tail waits behind `max-parallel`.
2. The red run reaches `completed`/`failure`, and `Option matrix: verdict` concludes `failure`
   and names the failed bin.
3. A full-matrix run still shows `queued` while its tail waits - the platform's aggregate, which
   the verdict job cannot change.

## 7. Risks

1. A stage result the verdict does not model (a matrix job cancelled while the verdict still
   runs) is classified red, which is the safe direction; the test drives each value.
2. The Actions API lookup in the verdict job could stall; it runs under `timeout 60` and every
   failure is swallowed, so it cannot set the verdict. The test runs the lookup against a stub
   `gh` so a broken filter or pipeline fails the suite rather than silently dropping the names.

## 8. Sequencing

One commit: the workflow's verdict job, the header paragraph, and the test. The two proof runs
follow the push and their ids and states are recorded in section 9.

## 9. Outcome

Built on `varka-722` (12 December 2026). The admission check is section 2: the run-level status
was read beside the jobs of four runs, and it is GitHub's aggregate - `queued` for as long as any
job waits. Build run 48912634266 was `queued` with 23 jobs done, 18 running and 3 waiting, and
`in_progress` with 43 done, 1 running, 0 waiting once the last ones started; matrix run
48913779104 was `queued` with 33 done, 15 running and 204 waiting; #1965's last bins waited 7,400
to 8,100 s for a runner. No job was stuck, no cell was excluded at runtime and `max-parallel` was
not the limit (the observed concurrency was 16 of the declared 38), so the platform's aggregate,
not the workflow, is why the run-level status said `queued`.

- `.github/workflows/varka-option-matrix.yml` gains the `verdict` job, `Option matrix: verdict`,
  after `report`, under the build job's admission condition and `always()`: green when the build,
  the bins, the stage gate and the report passed or were skipped, red when any ended `failure` or
  `cancelled`, when the gate found a failed unit, or when the build failed; it names the run's
  failed jobs from the Actions API, every conclusion the verdict counts as red included, and fails
  the run on red. A run outside a `workflow_dispatch`, or on apache/spark, skips it as it skips
  every other job.
- `dev/varka_ops/watch-infra.sh` skips its failure as it skips the report's, so a bin's runner
  fault still classifies as infrastructure and the automatic rerun fires; `dev/varka_ci_ledger.py`
  lists it in `REPORTING`, so its failure is no step line and leaves the report's line in place.
- `dev/varka_bin_units_test.py` gains `Verdict`, which runs the step's own text: green on
  all-green, on either stage skipped and on both skipped (the zero-bin plan); red and named for a
  failed or cancelled first, second or report; red for a failed build with every later job skipped;
  red for a gate that found a failed unit; and it holds the verdict's admission condition to the
  build's own. `dev/varka_ci_ledger.py`'s selftest holds the verdict in `REPORTING`.

The two proof runs on the fork, both with `configs=defaults`:

1. Green, run 48920866568 on this pull request's branch: `completed`/`success`; 57 jobs
   succeeded and 3 were skipped, and `Option matrix: verdict` concluded `success`.
2. Red, run 48922758223 on `varka-722-red`, the same reviewed commit with the workflow's own
   `plant-straggler=b056`: `completed`/`failure`; `Option matrix: verdict` concluded
   `failure`, and its annotation read "rest ended failure; failed jobs: Option matrix: b056".
   The input makes one bin miss its deadline, so no product or test change was pushed to the
   pull request's branch. Run 48922758223 also showed the documented state live: `queued` at the
   run level with 38 bins green, 2 running and 15 waiting.

6.1's predictions scored: (1) held, the green run reached `completed`/`success` with the verdict
green; (2) held, the red run reached `completed`/`failure` with the verdict red and the bin
named; (3) held, the red run was `queued` while its tail waited, as 48913779104 and Build
48912634266 were.

What the platform still does, and why the row is **Done in part**: a run whose bins wait for
runners still reports `queued` at the run level - GitHub's aggregate, outside the workflow. The
matrix now names its answer in `Option matrix: verdict`, the check a reader reads, but the run
status alone still shows the queue until the last bin starts.
