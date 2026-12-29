# Triage of a red CI run of a Varka branch

The root's runbook for a pull request's CI failures is Spark's: it reads `apache/spark`'s pull
requests. A Varka branch's runs are read so, with `<repo>` the fork for the Build and, for the
option matrix, the repository in the run link `matrix-link.sh` posts on the pull request: the fork
or `vecbricks/varka` (`sql/varka/AGENTS.md`, "A red option matrix", step 2).

## Finding the run, the job and its log

    gh run list -R <repo> -b <branch>                      # the branch's runs
    gh run view <id> -R <repo> --attempt N --json jobs \
      --jq '.jobs[] | select(.conclusion == "failure") |
            {name, id: .databaseId, steps: [.steps[] | select(.conclusion == "failure") | .name]}'
    gh api --allow-escape-sequences repos/<repo>/actions/jobs/<job id>/logs > <scratch>/job.log

The job's log is where a failed step's message is; without `--allow-escape-sequences` `gh api`
refuses a log that holds terminal colours. Each attempt is its own: `gh run view` without
`--attempt` shows the latest, as `runs/<id>/jobs` does.

- **A Build tests the branch's head merged with `vecbricks/varka`'s master** (VARKA-590), at one
  commit its `Check changes` job pins. The step summary names the head and the master merged; to
  reproduce a failure, merge that commit into the head. A run whose merge conflicted says so in a
  warning and tested the head.
- **A matrix run on vecbricks/varka is master's run.** It is dispatched on `master`, so its
  `headSha` and `headBranch` are master's, and `-b <branch>` does not find it. The commit it
  tests is in its title, "Varka option matrix of #<pr> at <sha>" (`displayTitle`), and in its `pr`
  and `sha` inputs: `gh run list -R vecbricks/varka --workflow varka-option-matrix.yml --json
  databaseId,displayTitle`.
- **Download a red bin's artifact before rerunning it.** A rerun uploads an artifact of the same
  name beside the earlier one, and `gh run download -n` takes the newest of each name (the
  comment above "Upload the bin's runs" in `varka-option-matrix.yml`). The job log does not
  replace it: the units step prints only the last 40 lines of a failed unit's log, which name no
  failed test. After a rerun, list the run's artifacts with their ids
  (`gh api repos/<repo>/actions/runs/<id>/artifacts --jq '.artifacts[] | {id, name,
  created_at}'`) and fetch the earlier one by id:
  `gh api repos/<repo>/actions/artifacts/<artifact id>/zip > <scratch>/a.zip`.
- **A failed test in `run.log`:** `grep -n 'FAILED \*\*\*' run.log`. `VarkaSuiteListener` prints
  `*** FAILED ***` for the JUnit suites as ScalaTest does for its own, and the line names the test
  in full; the message follows it.

## Not a test failure

Read the failed step's name and message before the tests. These need no change to the branch:

- **A straggler.** The units step fails with a `Straggler` error, "bNNN ran N min against a plan
  of M min on <CPU>; stopped", and exit 3, and the report's "Stragglers" block names the bin:
  a slow runner, which the watchdog stopped for making no progress against the bin's plan,
  floored at 32 minutes (VARKA-570); a unit that finishes moves that stop, so a bin that
  progressed reads a stop longer than its plan's (VARKA-717). Rerun the failed jobs once the
  run has completed:
  `gh run rerun <id> -R <repo> --failed`. Nothing reruns it for you: the automatic rerun,
  `varka-matrix-rerun.yml`, is not on master (VARKA-570 step 4, moved to `plans/m10/SCOPE.md`
  item 140).
- **A download.** An apt `5xx` (`security.ubuntu.com`), a Maven `429` or `5xx`
  (`repo1.maven.org`; a later "No plugin found for prefix" is its echo), or an sbt or coursier
  download error: the network. Rerun the failed jobs, as above.
- **A cancel.** The run or the job ended `cancelled`: by hand, by a newer run, or by its timeout.
  Rerun or dispatch it again; a cancelled run of `varka-master.yml` is rerun
  (`.agents/master-green.md`).

A bin far over its plan with no `Straggler` line may still be a slow runner: compare it with the
same bin's past runs before reading its tests: `dev/varka_matrix_stragglers.py history --repo
<repo> <run id>...`, the ids from `gh run list -R <repo> --workflow varka-option-matrix.yml`
(`.agents/tools.md`).

**"expired on <date>: re-date or remove"** in the `lint` job fails every branch and is no fault of
yours. The lead renews or removes the line in a pull request of its own (the header of
`dev/varka_ops/accepted.tsv`); once that is on master, rerun the job.

## A failed unit that a configuration breaks by design: its `skips.tsv` lines

The worked case is #1858 (part 332c; still open on 29 November 2026, so its lines are in its
diff, not yet in master's `skips.tsv`), whose matrix failed narrow-column cast tests of
`VarkaCoverageHarnessSuite` under `validityByWidth=false` with "kernel answered no batch (6
declined)". The part fused `CAST(y1 AS INTERVAL YEAR)`, `CAST(ym AS TINYINT)` and their
siblings, whose kernels read or store a narrow value, and `validityByWidth=false` bakes no lane
count, so the compiler declines them by design (VARKA-329, VARKA-332): a skip, not a bug
(`.agents/option-matrix.md`).

1. Take the unit from `units.txt`, then each failing name from its `run.log`'s `*** FAILED ***`
   lines: the test's whole display name, its group's prefix kept ("Integral casts: CAST(y1 AS
   INTERVAL YEAR) matches the row engine under both consumers").
2. Copy the reason of a neighbouring line of the same configuration and suite that skips the same
   mechanism; here the lines of `validityByWidth=false` for `CAST(y1 AS SMALLINT)`, which name
   VARKA-329 and VARKA-332. Kind `fails`: the test fails under the configuration (`declines` is
   for one the configuration leaves fusing nothing, `draws` for a seeded test the lint names;
   `VarkaMatrixRuns.Kind`). A `fails` line whose test passes is stale and fails the run.
3. Put each line beside its neighbours, tab separated:
   `validityByWidth=false<TAB>VarkaCoverageHarnessSuite<TAB><name><TAB>fails<TAB><reason>`.
4. `python3 dev/varka_lint.py sql/varka/matrix/skips.tsv` and
   `python3 dev/varka_plan_lint.py --dated` (each skip needs its group's line, or count, in
   `accepted.tsv`), then rerun the unit's test under the configuration:
   `dev/varka_matrix.sh --module sql --config validityByWidth=false --suites
   VarkaCoverageHarnessSuite --test "<name>"`, which now cancels it, "expected to fail under
   validityByWidth=false: ...". Under another configuration that fails the same tests
   (`lanesOverride=16` in #1858), each gets its own lines with that configuration's reason.
