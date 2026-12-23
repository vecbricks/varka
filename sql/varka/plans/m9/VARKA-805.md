# VARKA-805: Give each practice of milestone 8 its check

## 1. Where this came from

Milestone 7 left five practices for milestone 8, and the four without a check were not kept
(`m8/PLAN.md` 14.1). The review at milestone 8's close proposed practices that each have a check
(14.6), and the owner took all six, with the review stamp's findings file (14.7 answer 6(a), 21
December 2026). **Done when** each check has a test that fails on a planted violation. The six
are (a) row 802's merge check, (b) old pull requests listed with what holds them, (c) a late row
says why it is in the milestone, (d) accepted failures carry a row and an expiry, (e) a flipped
emit option names committed runs, (f) a warning when the post has no draft at the midpoint; and
(g) the review stamp carries the findings.

## 2. The admission check, done

Commands run on `b9236404ffb` (this branch's base), 24 December 2026.

**Sites, by what each needs.**

(g) The stamp: one writer, one checker, three callers, five documents.
`git grep -nE 'mark-reviewed|review-covers' -- dev sql/varka/.agents ':(glob)sql/varka/*.md'`:
30 lines in 11 files.

* Change: `dev/varka_ops/mark-reviewed.sh:25` (the argument is optional),
  `review-covers.sh:27-31` (reads the first field only).
* Unchanged callers: `open-pr.sh:38`, `push-ci.sh:30`, `push-no-ci.sh:28`.
* Text: `dev/varka_ops/README.md:43`, `INDEX.md:12`, `AGENTS.md:17,45`,
  `sql/varka/.agents/review.md:13` (says to pass a summary string).
  `ADDING_AN_EXPRESSION.md:246` is already right.

(b) The report. There is no merge-round report and no merge script in the repository
(`ls dev/varka_ops`: 20 entries, none merges). `ops-status.sh` prints "== open PRs" through inline
`gh` calls, with no age and no test. `git ls-files 'dev/varka_ops/*test*'` prints nothing: the
directory has no test at all.

(c), (f) The plan lint. `dev/varka_plan_lint.py` (291 lines) runs in the `varka-docs` job
(`build_and_test.yml:1887`), the commit hook (`varka_precommit.sh:713`) and the push check
(`varka_push_check.py:551`). It has no self-test, and its exit status is its finding count.

* `git show b9236404ffb:sql/varka/plans/m9/PLAN.md | grep -cE '^\| [0-9]+ \|'`: 68 rows; the
  same at the plan's merge `2fea7020a8f`: 34. So 34 rows were filed late.
* `grep -c 'Why now' sql/varka/plans/m9/PLAN.md`: 0. A bare rule fails all 34 on day one.
* Posts: `ls sql/varka/plans/m9/POST*.md` finds nothing. Section 1.2 has 11 numbered items.

(d) The accepted failures.

* `grep -cvE '^(#|$)' sql/varka/matrix/skips.tsv`: 1188 entries.
  `grep -vE '^(#|$)' <file> | cut -f1 | sort -u | wc -l`: 19 configurations.
  `grep -vE '^(#|$)' <file> | cut -f5 | grep -c 'VARKA-[0-9]'`: 768 name a row, 420 do not.
  By (configuration, first row named in the reason, or none) there are 48 groups:
  `grep -vE '^(#|$)' <file> | awk -F'\t' '{r="-"; if (match($5,/VARKA-[0-9]+/))`
  `r=substr($5,RSTART+6,RLENGTH-6); print $1":"r}' | sort -u | wc -l`.
* The readers of the five-field form:
  `git grep -nE 'parseSkips\(|def skip_lines|def rule_skips|^SKIPS = "|^skips=sql' -- dev`
  `sql/catalyst/src/test/java`:
  `VarkaMatrixRuns.java`, `varka_matrix_report.py:83`, `varka_lint.py:430`,
  `varka_matrix_scope.py:162`, `varka_ops/pre-pr.sh:492`, `varka_ops/decl-gate.sh:92`.
* `dev/varka_scoped_suites.sh:135-139`: one flaky entry, `VarkaWarmupEndToEndSuite`, no date.
* `sql/varka/fuzz/known_failures.tsv`: no entries.
* Accepted-failure rules ("this red counts green") have no file in the repository. One is live
  by the lead's notes: the `pyspark-ml` job failing only on `torch.jit.script` (22 December);
  `git merge-base --is-ancestor bf0248fd763 origin/master` fails, so the fix is not synced.
* `varka_lint.py`'s `skips-tsv` rule reads only the lines a change writes, so it cannot hold
  a date on an untouched line, and no CI step runs it over the tree.

(e) The default flips.

* The table `VarkaEmitOption.java:463` holds 86 options; a regex that allows explicit type
  arguments (`new Choice<X>(`) reads all 86. One without them silently reads 83.
* Replaying it over first-parent merges since 1 December 2026 that touched that file or
  `VarkaEmitBudget.java`: 29 merges, 6 flipped a default (#2198, #2216, #2241, #2261, #2279,
  #2295). In 2 of the 6 (#2241, #2279) the merge's own diff holds no results file
  (`git diff --name-only <h>^1 <h> -- 'sql/*/benchmarks/*-results.txt'`); their descriptions
  could not be read (no network). No flag arrived already on. The count of flips, run as is
  (`O` is `VarkaEmitOption.java`, `B` is `VarkaEmitBudget.java`, both by full path; prints 6):

```
defs() { git show $1:$O | tr '\n' ' ' \
  | grep -oP 'new (Flag|Count|Choice)(<[^>]*>)?\(\s*"\w+",\s*Reason\.\w+,\s*'\
'([\w.]+\.class,\s*)?[\w.]+' \
  | awk -F'"' '{v=$0; sub(/.*[ ,]/,"",v); print $2, v}' | LC_ALL=C sort -k1,1; }
for h in $(git log --first-parent --since=2026-12-01 --format=%h b9236404ffb -- $O $B); do
  LC_ALL=C join <(defs $h^1) <(defs $h) | awk '$2!=$3{f=1} END{exit !f}' && echo $h
done | wc -l
```

* No flip's merge diff held an AVX-512 or Arm run. So the check cannot demand a run for each
  instruction set; it demands a declaration for each.

(g), counts from the ops home, not reproducible from the tree: of 551 review stamps, 204 name
a file that exists, 36 have no fourth field, 305 hold a summary string there (what
`review.md:13` asks for), and 6 name a path that is gone.

**What this would have rejected.** A check of (d) by inline columns: 1188 changed lines, over
the cap, and six readers to change. A check of (c) by git history: once a table moves to
`rows/` (row 646) every row file is "added" by the split.

**Not checked (no network).** Today's open pull requests and their ages; the flip pull requests'
descriptions; the JSON that `gh pr list` returns for `comments` and `statusCheckRollup`; whether
the fork's Build shows as a check on the pull request.

## 3. The design

### 3.1 The six checks and the stamp

| | runs in | reads | existing, day one | cost a run |
|---|---|---|---|---|
| (a) | merge step (802) | diff scope, matrix run | only later merges | one `gh` call |
| (b) | report (`ops-status.sh`) | open pull requests | lists all of them | one `gh` call |
| (c) | plan lint: docs job, hook | the plan table | rows up to 806 exempt | under 1 s |
| (d) | lint job, hook | dated table, lists | every group dated | under 1 s |
| (e) | `open-pr.sh`, lint job | base and head table, body | past flips unread | under 1 s |
| (f) | with (d), warning only | the dates, `POST*.md` | silent until the date | none |
| (g) | push scripts | the stamp | stamps naming no file refused | none |

Today, measured here: the plan lint offline 0.5 s, `varka_msg_check.py --selftest` 1.2 s.

**(a) Row 802's.** Its plan (`VARKA-802.md` on branch `varka-802`, commit `97edcb0dfdb`) holds
the design and the test; 805 adds no code for it. It runs in a new `merge-pr.sh`, reads the
matrix runs of both repositories, prints one `Varka-Matrix:` trailer or a refusal, leaves past
merges alone, and costs a few API calls a merge. Its exceptions are
`dev/varka_ops/merge-exceptions.tsv` (`id row granted expires pr words`), named by a
`Matrix-Exception:` line. It refuses an expired entry at merge time and leaves the lint that
fails on the date to 805 (d).

**(b) Old pull requests.** New `dev/varka_ops/stale_prs.py`, called by `ops-status.sh`, which
802's merge step may call too.

```
stale_prs.py [--input prs.json] [--now ISO] [--self-test]
def holds(pr: dict) -> list[str]
```

It reads `gh pr list --json number,title,createdAt,isDraft,mergeStateStatus,body,comments,
statusCheckRollup`, keeps those created more than 72 hours ago, and prints:

```
== open more than 3 days: 2
#2314 9d  held: waits for the owner's answer on 1.2 item 3
#2300 4d  draft; conflicts with master
```

The reasons, all that apply: a `Held: <text>` line of the description; draft; conflicts
(`DIRTY`); behind; failing check names; the matrix comment's `failure`, `cancelled` or none;
`CLEAN` as "waiting for a merge". None of these: "nothing recorded: add a Held: line". It is a
report: exit 0, non-zero only if `gh` fails.

**(c) Why now.** In `varka_plan_lint.py`, a row of the default plan numbered above the plan's
floor holds `Why now:` followed by `1.2 item <n>`, with `<n>` an item under "Done when", or
`the owner's word of <date>`.

```
MILESTONES = {DEFAULT_PLAN: Milestone(floor=806, start=date(2026, 12, 23),
                                      close=date(2027, 2, 10), posts="m9/POST*.md")}
```

Row numbers are handed out in order (the last is 806, and 807 is filed on a branch), so the
floor is "filed after this check". A default plan with no entry is a finding, so the milestone
close cannot drop the check by moving `DEFAULT_PLAN`. It prints:

```
.../m9/PLAN.md:788: row 807 was filed after the plan merged and has no "Why now:" clause
naming "1.2 item <n>" or "the owner's word of <date>"
```

The row says 1.2; 14.6 says 1.1. The row is followed. A row moved in from another milestone
keeps a low number and is not asked.

**(d) Dates.** One new file, `sql/varka/ci/accepted.tsv`; no list it dates changes.

```
# kind<TAB>key<TAB>row<TAB>expires<TAB>why
skips    cse=false:363                  363  2027-02-10  ...
skips    cse=false:-                    248  2027-03-31  by design
flaky    VarkaWarmupEndToEndSuite       389  2027-02-10  ...
rule     torch-jit                      <n>  2027-01-31  job name; the failure's text
```

A `rule` line is for an accepted Build failure; the torch one is recorded in
`m8/VARKA-354.md` 14.8 answer 1. Matrix rules are 802's registry, not this file.

* A skip entry's key is `<configuration>:<first row in its reason, or ->`. Every entry of
  `skips.tsv` (and of `skips.d/*.tsv` once row 653 lands) must have a line; a line with no entry
  is a finding. About 48 lines cover 1188 entries. `row` is who answers for the group.
* A flaky line per head of the `flaky=(...)` array, both ways. A `known_failures.tsv` entry
  takes the key `fuzz` `<row in its reason>`; an entry naming none is a finding.
* `merge-exceptions.tsv`, once 802b lands, is read where it is: its `expires` and `row`.
* `row` must exist in a milestone's table. A date past fails; 14 days before, it warns.

`varka_plan_lint.py --dated [--today D]` checks this and (f), reads the tree only and runs in
the `lint` job, which every change and master's run have, and in the hook, whose trigger is
widened from plan and row files to these lists. A `skips.tsv` change alone does not
start `varka-docs`, so that job cannot host it. It prints:

```
sql/varka/ci/accepted.tsv:7: skips cse=false:363 (14 entries) expired on 2027-02-10
(row 363): fix them and remove them, or re-date this line
sql/varka/matrix/skips.tsv:31: no line of accepted.tsv dates cse=false:751
```

The one who renews is whoever next needs a green run; a by-design skip is renewed by reading
it and saying it still is by design.

**(e) Defaults.** In `varka_msg_check.py`: `flips(base, head)` parses `TABLE` at both commits,
resolving `VarkaEmitBudget` constants. A flip is an existing option whose default text or value
changed, or a new `Flag` that is on. It fails closed: an entry count that differs from the
count of `new (Flag|Count|Choice)` is a finding. For each flip the description holds four lines:

```
Default run: <option> <isa> <path under sql/<module>/benchmarks/ ending -results.txt>
Default run: <option> <isa> unchanged: <reason>
```

`<isa>` is `avx2`, `avx512`, `w128` or `arm`, each once. A path must exist at the head and
come from a runner: its `-provenance.txt` sibling has a `where:` line naming a GitHub-hosted
runner (`measurements.md` and `skills/benchmarking.md` take runner files; a laptop's numbers
are exploration). Its class must match: `-arm` in the name is `arm`; else `-128bit` in the name
or `MaxVectorSize=16` in `inputs:` is `w128`; else the `cpu:` line, 7763 is `avx2`, 9V45, 9V74
and Xeon are `avx512`. An unknown CPU or a missing sibling is a finding (12 of 168 files
named `-runner-` have none: `ls sql/*/benchmarks/Varka*-runner-*-results.txt`).

```
pull request body: mathPortSin's default changes (false -> true) and no "Default run:" line
covers arm
```

`pr --title/--body-file` (what `open-pr.sh` runs) and `pr --number` include it. CI gets a step
in the `lint` job, `varka_msg_check.py flips --base "$VARKA_DIFF_BASE" --this-branch`: the
`lint` job runs on every change and has the base. With no open pull request yet it says so and
passes; with flips and an unreadable description it fails. It does not see a default resolved
in code (an `AUTO` form, a per-width cap), nor whether the run is of the affected workload;
the review does.

**(f) The post.** Under `--dated`: when today is past `start + (close - start) / 2` (16 January
2027) and no file matches `posts`, print, and leave the finding count alone:

```
warning: the milestone's midpoint 2027-01-16 has passed and m9/POST*.md has no draft
```

In CI it is a `::warning` annotation.

**(g) The stamp.** `mark-reviewed.sh <worktree> <level> <findings-file>`: the file is required
and non-empty ("no findings" is content). It is copied to
`$VARKA_OPS_HOME/reviews/stamp-<dir>-<sha11>.md` and the stamp names the copy, so a deleted
scratch file cannot void it. `review-covers.sh`, the one point all three push scripts pass,
refuses a stamp with no file or an empty one:

```
review-covers: the stamp for <dir> has no findings file; run mark-reviewed.sh <dir> high <file>
```

A branch in flight re-marks; no new review. The file is still written by the author, so this
records the output and does not prove a review ran.

**Rejected alternatives.**

* Two columns on every skip line: the row and date sit on the entry, but 1188 changed lines,
  six readers, a matrix run over every suite, and a conflict with every open skip change.
* Row and date from `git blame`: a rewrite of the line moves ownership (163 of the rowless
  lines blame to `[VARKA-735]` commits), and shallow clones have no blame.
* (e) by a generated `option-defaults.tsv`: independent of the Java layout, but one more
  generated file that appends at its end, which is row 642's conflict.
* A new tool for all six: each check sits in the tool that already reads its input.

### 3.2 What is deliberately unchanged

* `skips.tsv`, `known_failures.tsv`, the `flaky=` array and all their readers.
* `watch-infra.sh`'s reruns and the CPU retry of benchmarks: they redraw a runner after an
  infrastructure fault or a wrong CPU; no test result is accepted. `retries=2` stays.
* `expected_errors.tsv`: Spark's expected errors, part of the oracle.
* `dev/varka_quote_allowlist.txt` and `dev/varka_nullaway_pending.txt`: lists of old findings
  in prose and annotations, not failures, skips or retries; each may only shrink.
* `SKIPS` at `varka_tier_split.py:81`: two suites whose subject is the JIT, left out of a run
  that holds the JIT down; a fact about the tool, not an accepted failure.
* The `draws` lines of `skips.tsv` are not a case of their own: (d) dates them with the rest,
  which matters most for them, since they never go stale.
* `open-pr.sh:30`'s grep of the body for the review; `.github/PULL_REQUEST_TEMPLATE`.
* The posts and plan tables of milestones 2 to 8, and `BUILD_SHEETS.md` (a closed record).
* The merge matrix check (row 802) and CPU classes for verdicts (row 801).

### 3.3 Registered op counts

None: no emitted byte changes.

## 4. Files

| part | what | counted lines |
|---|---|---|
| 805a | the stamp: the two scripts, `review-covers.sh --self-test`, four documents | 100 |
| 805b | `stale_prs.py` with recorded JSON cases, `ops-status.sh`, `INDEX.md`, `README.md` | 160 |
| 805c | plan lint: `MILESTONES`, `Why now`, `--self-test`, `plans.md` | 180 |
| 805d | `accepted.tsv`, `--dated` with (f), `lint` step, hook trigger, `option-matrix.md` | 280 |
| 805e | `flips` in `varka_msg_check.py`, its cases, `lint` job step, `pull-requests.md` | 190 |

Each pull request is far under 1000. New CI steps go into the house-rules step (`:1904`):
the self-tests of 805a, 805b and 805c.

## 5. Tests, and what each is for

No JVM, both widths not applicable. Every test plants on a temporary copy or in-memory input.

| plant | expected | part |
|---|---|---|
| a stamp with no file; with an empty file; with the file deleted | exit 1; then copy kept | a |
| a pull request 4 days old, one 2 days old, a `Held:` line | only the first, then its text | b |
| row 807 with no clause; with item 12; with `1.2 item 4` | finding, finding, none | c |
| a default plan with no `MILESTONES` entry | finding | c |
| `--today` past a line's date; 10 days before; a skip with no line | fail, warn, fail | d |
| a table line with no entry; a flaky head with no line | finding each | d |
| `--today` 2027-01-17 with and without `POST.md` | warning, none; count 0 both | f |
| a flipped `Flag`, a changed constant, a new on `Flag` | finding each | e |
| four good lines; a missing isa; a path absent; an `avx512` file named `avx2` | 0, 1, 1, 1 | e |
| a laptop file; a runner file with no provenance | finding each | e |
| a table the parser cannot count | finding | e |

**Undone later.** Each self-test has one case that reads `build_and_test.yml` (and
`ops-status.sh`, `review-covers.sh`) and fails if its own invocation is gone. 805e's self-test
also parses the committed `VarkaEmitOption.java` and fails on a count mismatch.

Commands: `python3 dev/varka_plan_lint.py --self-test`, `... --dated`, `... --check --offline`,
`python3 dev/varka_msg_check.py --selftest`, `python3 dev/varka_ops/stale_prs.py --self-test`,
`dev/varka_ops/review-covers.sh --self-test`, `dev/varka_precommit.sh --selftest`,
`dev/varka_tools_lint.py`, `dev/varka_quote_check.py`.

## 6. The measurement

No benchmark.

### 6.1 Predictions, registered before the run

1. The new CI steps add under 10 s in total to a Build (under 5 s of work, at the factor of
   about 2 the calibration table shows for estimates that forget setup).
2. `accepted.tsv` starts with 45 to 55 lines.
3. Within a month of 805d, at least one group reaches its 14-day warning and is re-dated, not
   fixed.

## 7. Risks

1. A date turns every build red with no commit behind it, master's included. Mitigation: the
   14-day warning, and two day-one dates, not one (open question 2).
2. A new skip under an existing group inherits its date without anyone reading it. The group
   is small for new debts and the date still ends it.
3. `TABLE` changes shape (rows 642 and 804). The count check and the self-test fail, so the
   parser is updated in that pull request; nothing passes silently.
4. The `lint` step reads the description over the network. A description edit starts no run:
   rerun the job.
5. (b) is only read if the lead reads it. No check can force that.

## 8. Sequencing

805a and 805b are independent and go first. 805c before 805d (both edit the plan lint).
805e is independent but edits `build_and_test.yml` as 805a to 805d and 802b do, so merge them
one at a time. 805d does not wait for 802b: it reads `merge-exceptions.tsv` if the file is
there.

| row | shared files | parts that wait or must be told |
|---|---|---|
| 642 | `VarkaEmitOption.java`'s layout | 805e's parser, whichever lands second |
| 646 | none (the lint reads through `varka_plan_rows`) | none |
| 653 | `build_and_test.yml`, `varka_msg_check.py`, `varka_precommit.sh`, `skips.d/` | 805d, 805e |
| 801 | the CPU classes and results file names | 805e, whichever lands second |
| 802 | `build_and_test.yml` (house rules), `INDEX.md`, `README.md`, the registry | 805a-d |
| 803, 807 | none | none |
| 804 | `VarkaEmitOption.java` (the port flags), `skips.tsv` | 805e; 805d only reads |
| 806 | `build_and_test.yml` | 805c, 805d, 805e |

A skip added after `accepted.tsv` is written, under a new group, turns that branch red until it
adds the line: that is the check working, and the message names the file.

### Open questions, each with a recommendation

1. A table by group, or a row and date on each of 1188 lines? **The table.**
2. Day-one dates. **Open rows' groups 10 February 2027 (milestone 9's close), by-design groups
   31 March 2027**, so the two do not fall on one day.
3. Who answers for a by-design group? **The row that added the option**, named by the builder
   from `git log -S` and checked by the lead.
4. The `torch-jit` rule's row and date, and are other rules live? **The next upstream sync's
   row (file one if none), 31 January 2027**; the lead lists the live rules.
5. Does a new flag that is on count as a flip? **Yes**; none since 1 December, so it costs
   nothing.
6. Start and close of milestone 9 for (f). **23 December 2026 and 10 February 2027** (the
   seven weeks of prediction 9, counted from the rows' start). The owner's word changes them.
7. Should `known_failures.tsv` be dated, though the row does not name it? **Yes**: it is empty,
   so it costs a few lines.
8. Row 807, filed on a branch, is above the floor. **Its row gets a `Why now:` clause**, or
   the floor is set to 807.
9. One registry of exceptions or two? 802 has `merge-exceptions.tsv` for the matrix; 805 adds
   `rule` lines for Build failures. **Two files, one lint over both dates.** One file would
   let a Build rule's id waive the matrix.

## 9. Outcome
