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

- `dev/varka_matrix_yield.py`: `collect` reads the runs from the Actions API into a cache,
  `report` prints the results file's body, `cover` the cover (and `--check` against the committed
  list), `stale` the configurations no failed test of a whole matrix named in 60 days: listed
  for review, never dropped.
- `sql/varka/matrix/core-configs.tsv`: the cover, with `defaults` first because the report job
  compares every configuration with its run.
- `dev/varka_matrix_bins.py plan --configs LIST` plans only the configurations named, the
  defaults and platforms by name, packing the bins from them.
- `dev/varka_matrix_scope.py --select` picks the list: an explicit `configs` input wins; else the
  new input `matrix` (`auto`, `core`, `full`; default `auto`) gives the core list for a pull
  request's run (`pr` set, or a ref but master) and every configuration for master's. A list is
  split at `;` or line breaks if it has any, else at commas.
- The plan step calls `--select` and gives the list to the planner; a head whose planner lacks
  `--configs` falls back to row 720's filter after the plan.

A diff that changes the option table plans every configuration, since a new option has no line in
the core list (the review's finding).

### 3.2 What is deliberately unchanged

The plan and the stage gate (rows 637, 718), the `scope` input and its default, the reach record,
master's full matrix, and the workflow's schedule (section 7).

## 4. Files

The scripts of 3.1, the workflow's `matrix` input and plan step, `core-configs.tsv`, and
`dev/varka_bin_units_test.py`.

## 5. Tests, and what each is for

The selftests of `varka_matrix_bins.py` (a list packs its bins from the configurations named, not
left short), `varka_matrix_scope.py` (the core list for a pull request and none for master, an
explicit list winning, a missing list planning everything with a warning, a `;` list, a diff that
changes the option table), `varka_matrix_yield.py` (planted runs give the report's counts and a
cover that does not depend on input order, a silent configuration is listed, `collect` reads a
fake API once), and `varka_bin_units_test.py` (the workflow's `matrix` input and plan step).

## 6. The measurement

The planner on the committed weights, this tree's suites and the matrix's 80 configurations plus
three platforms, `--stages one`: section 9.

### 6.1 Predictions, registered before the run

1. The core matrix plans about 30% of the full matrix's seconds: 25 of 84 configurations, each
   about 1.2% of the work, so about 10 of a whole matrix's 33.8 runner-hours.
2. That misses the row's quarter: it holds only at 20 or fewer configurations.

## 7. Risks

1. The row says the full matrix runs on master on its Sunday schedule, but the build job admits
   only `workflow_dispatch` until row 522. Not changed here.
2. A configuration outside the cover can still fail only on master; the row's last clause names
   each such catch. A renamed option leaves a stale name in the list, which the plan warns of.

## 8. Sequencing

The plan; the planner, selector, list and workflow; the study script; the row.

## 9. Outcome

Planned seconds of the committed weights, `--stages one`, lane 480 s unless fit raised it:

Full: 84 configurations in 253 bins of 342,910 s. Core: 25 configurations in 197 bins of
115,629 s, 33.7%.

Prediction 1 holds: 33.7% of the bins' seconds (30.0% of the units'), so 10.1 to 11.4 of 33.8
runner-hours. Prediction 2 holds, so the row's quarter is not met by the cover whole; the first
19 configurations of the cover by branch see 238 of the 244 catches, and a quarter needs 20.
The owner decided on 13 December 2026 to keep the whole cover (every recorded catch covered) and
set the row's bound to a third; trimming is decided later from a month of master's full runs.
`dev/varka_matrix_yield.py report` on the study's cache gives the results file's counts (59,621
bins, 9,833 runner-hours, 236 whole matrices at a median 33.8, the covers of 25 and 24); it
differs only in which of two configurations tied at seven failures is the 25th of the top-25 list,
as ties now go by name.
