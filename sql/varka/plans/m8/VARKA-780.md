# VARKA-780: a core matrix for pull requests, the full matrix on master

Built on `varka-780`. The row is the spec (`m8/PLAN.md` row 780); this file records the design
choices the row leaves open.

## 1. Where this came from

Row 780, filed 13 December 2026 from the lead's study of the option matrix's yield over 30 days
(`m8/results/VARKA-780-matrix-yield.txt`): 452 runs, 59,621 bins, 9,833 runner-hours, a whole
matrix at a median 33.8 runner-hours, 244 catches on 44 branches seen by 70 configurations, and a
greedy cover of 24 configurations that sees every catch whose configuration was recorded.

## 2. The admission check, done

The study is the check; its numbers are in the results file. What the build adds is two facts
about the pieces the row names:

- Row 720's `--configs` filters a plan after it is packed, so the bins it leaves hold a few units
  each and run short: it cannot be what "packed by their measured seconds" means. The planner has
  to take the list and pack from the units that run.
- Row 720's list is comma-separated, and the cover holds a configuration with a comma in its name,
  `useAVX=2,wideConversionForm=MAGIC`, which a comma split reads as two names that match nothing.

## 3. The design

### 3.1 The mechanism

- `dev/varka_matrix_yield.py` collects the runs from the Actions API into a cache directory,
  reads it, prints the results file's report and the cover, and lists the configurations whose
  full-matrix bins caught nothing in 60 days (`stale`), never dropping one.
- `sql/varka/matrix/core-configs.tsv` holds the cover, one configuration a line, `defaults` first
  because the report job compares every configuration with its run.
- `dev/varka_matrix_bins.py plan --configs LIST` plans only the configurations named, the
  defaults and the platforms by name, packing the bins from them.
- `dev/varka_matrix_scope.py --select` decides the list: an explicit `configs` input wins;
  otherwise the new input `matrix` (`auto`, `core`, `full`; default `auto`) picks the core list
  for a pull request's run (`pr` set, or a ref but master) and every configuration for master's.
  A list is split at `;` or line breaks when it has any, else at commas.
- The workflow's plan step calls `--select` and passes the list to the planner; a head whose
  planner lacks `--configs` falls back to row 720's filter after the plan.

### 3.2 What is deliberately unchanged

The plan and the stage gate (rows 637, 718), the `scope` input and its default, the changed-suite
first stage, the reach record, and the full matrix: master's dispatch plans every configuration
as before. The weekly schedule is untouched (see section 7).

## 4. Files

| file | what |
|---|---|
| `dev/varka_matrix_yield.py` | collect, report, cover, stale |
| `dev/varka_matrix_bins.py`, `dev/varka_matrix_scope.py` | `plan --configs`, `--select`, the list's separator |
| `.github/workflows/varka-option-matrix.yml` | the `matrix` input, the plan step |
| `sql/varka/matrix/core-configs.tsv` | the cover |
| `dev/varka_bin_units_test.py` | the workflow's inputs and the list's shape |

## 5. Tests, and what each is for

- `varka_matrix_bins.py --selftest`: a list plans only the configurations named, the defaults
  dropped unless named, and the bins are packed from them (fewer bins than the full plan).
- `varka_matrix_scope.py --selftest`: the core list for a pull request and none for master, the
  explicit list winning, a missing or empty core list planning everything with a warning, and a
  combined configuration kept whole in a `;` list.
- `varka_bin_units_test.py`: the workflow declares `matrix`, a pull request's run is `PR_RUN`,
  the plan step calls `--select`, the core list keeps the platforms, `useAVX=3` and `maskFromWord`.
- `varka_matrix_yield.py --selftest`: planted runs and failures give the numbers and cover the
  report prints, the same cover in any input order, and a configuration silent for 60 days listed.

## 6. The measurement

Predicted cost of a core matrix, from the planner on the committed weights and the current suites
and configurations: section 9.

### 6.1 Predictions, registered before the run

1. The core matrix plans about 30% of the full matrix's seconds: 25 of 84 configurations, each
   about 1.2% (a platform 1.4%), so about 10 of a whole matrix's 33.8 runner-hours.
2. That misses the row's quarter by about five points; the quarter holds only at 20 or fewer
   configurations, so the cover cannot reach it whole.

## 7. Risks

1. The weekly schedule: the row says the full matrix runs on master on its Sunday schedule, but
   the workflow's build job admits only `workflow_dispatch` until row 522. Not changed here.
2. A configuration outside the cover can still fail only on master; the row's last clause covers it.
3. A renamed option leaves a stale name in the core list; the plan step warns of it.

## 8. Sequencing

The plan; the planner, the selector, the list and the workflow; the study script and its report;
the row and this file's outcome.

## 9. Outcome

Filled in with the last commit.
