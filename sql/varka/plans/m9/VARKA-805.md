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
* Text: `pre-pr.sh:383` (a printed hint), `dev/varka_ops/README.md:43`, `INDEX.md:12`,
  `AGENTS.md:17,45`,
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

(d), the race: CI checks out the branch head, not the merge. 12 of the 27 first-parent commits
since 1 December that touched `skips.tsv` changed the set of those groups.

**Not checked (no network).** Today's open pull requests and their ages; the flip pull requests'
descriptions; the JSON that `gh pr list` returns for `comments` and `statusCheckRollup`; whether
the fork's Build shows as a check on the pull request.

## 3. The design

### 3.1 The six checks and the stamp

| | runs in | reads | existing, day one | cost a run |
|---|---|---|---|---|
| (a) | a check on the pull request, merge step (802) | diff, Build, matrix | only later merges | a few calls |
| (b) | report (`ops-status.sh`) | open pull requests | lists all of them | one `gh` call |
| (c) | lint job, hook | the plan table | rows up to 806 exempt | under 1 s |
| (d) | lint job, hook | dated table, lists | every group dated | under 1 s |
| (e) | `open-pr.sh`, lint job | base and head table, body | past flips unread | under 1 s |
| (f) | with (d), warning only | the dates, `POST*.md` | silent until the date | none |
| (g) | push scripts | the stamp | stamps naming no file refused | none |

Today, measured here: the plan lint offline 0.5 s, `varka_msg_check.py --selftest` 1.2 s.

**(a) Row 802's.** Its plan (`VARKA-802.md` on branch `varka-802`, `0eae7806ad3`) holds the
design and the test; 805 adds no code for it. A check on the pull request, `Matrix verdict`, shows
the same verdict before the owner's merge. A new `merge-pr.sh` asks for a green Build of the
head and the matrix the diff needs, prints one `Varka-Matrix:` trailer or a refusal, leaves past
merges alone, and costs a few API calls a merge. Its exceptions are
`dev/varka_ops/merge-exceptions.tsv` (tab-separated `id row granted expires pr words`), which
lands with part 802d. It refuses an expired entry at merge time and leaves the lint that fails on
the date to 805 (d).

**(b) Old pull requests.** New `dev/varka_ops/stale_prs.py`, called by `ops-status.sh`, which
802's merge step may call too.

```
stale_prs.py [--input prs.json] [--now ISO] [--self-test]
def holds(pr: dict) -> list[str]
```

It reads `gh pr list --repo vecbricks/varka --limit 200 --json number,title,createdAt,isDraft,`
`mergeStateStatus,body,comments,statusCheckRollup`, keeps those created more than 72 hours ago,
and prints:

```
== open more than 3 days: 2
#2314 9d  held: waits for the owner's answer on 1.2 item 3
#2300 4d  draft; conflicts with master
```

The reasons, all that apply: a `Held: <text>` line of the description; draft; conflicts
(`DIRTY`); behind; failing check names; the matrix comment's `failure`, `cancelled` or none;
`CLEAN` as "waiting for a merge". None of these: "nothing recorded: add a Held: line". It is a
report: exit 0, non-zero only if `gh` fails.

**Which findings fail, (c) and (d).** `varka_plan_lint.py --dated [--base REV] [--today D]` runs
in the `lint` job and the hook. It reads the tree at the head and at the base (the job's
`VARKA_DIFF_BASE`, else the merge base). A finding the base already has is a `::warning`, except
an expired date (below); only one the change adds fails. CI builds the branch head, so a branch
cut before the check can land a violation: it then warns, on master's run and on later branches,
and reds none of them.

**(c) Why now.** A row of the default plan numbered above the plan's floor holds, anywhere in
it, `1.2 item <n>` (an item under "Done when") or `the owner's word of <day month year>`. No new
label. Row 807, filed on a branch, already has the second.

```
MILESTONES = {DEFAULT_PLAN: Milestone(floor=806, start=date(2026, 12, 23),
                                      close=date(2027, 2, 10), posts="m9/POST*.md")}
```

Row numbers are handed out in order, so the floor is "filed after this check". A default plan
with no entry is a finding, so moving `DEFAULT_PLAN` cannot drop the check. It prints:

```
.../m9/PLAN.md:788: row 808 is above the floor and names neither "1.2 item <n>" nor
"the owner's word of <date>"
```

The row says 1.2; 14.6 says 1.1. The row is followed. A row moved in keeps its low number and is
not asked.

**(d) Dates.** One new file, `sql/varka/ci/accepted.tsv`, with a licence header.

```
# kind<TAB>key<TAB>answers<TAB>count<TAB>expires<TAB>why
skips   cse=false:363             lead   14  2027-03-31  by design
flaky   VarkaWarmupEndToEndSuite  lead    1  2027-02-10  ...
rule    torch-jit                 808     1  2027-01-31  job pyspark-ml...; torch.jit.script
```

* A skip entry's key is `<configuration>:<first row in its reason, or ->`. Every entry of
  `skips.tsv` (and `skips.d/*.tsv` once row 653 lands) has a line; a line with no entry is a
  finding. About 48 lines cover 1188 entries.
* `count` is the group's size. More entries than `count` fails, so a new skip cannot take the
  group's date unread.
* `answers` is an open row (not Done, Withdrawn or Moved) or `lead`. The rows the reasons name
  are Done (358 moved to milestone 10), so most lines say `lead`.
* A flaky line per head of the `flaky=(...)` array, both ways. A `known_failures.tsv` entry
  takes the key `fuzz` and the row in its reason; one naming no row is a finding.
* `rule torch-jit` is the one live accepted Build failure I know of (`m8/VARKA-354.md` 14.8
  answer 1); the owner may add others. Row 808, the next upstream sync, is not filed yet: the
  lead files it before 805d, or the line says `lead`. Matrix rules are 802's registry.
* `merge-exceptions.tsv`, once 802d lands, is read where it is: its `expires` and `row`.

**Expiry.** Past the date, the lint fails every pull request, whatever it touches, until the line
is removed or re-dated; master's own runs only warn. This is the owner's answer of 24 December
2026 (question 7): a date that failed only a change to the lists would never expire a skip that
nobody touches. So an expired date is no finding "the base already has": it is excepted from the
base rule above, which would turn it into a warning, since the base holds the same line.

The Build tests a branch's own head and merges no master into it, so a branch cut before a
re-date still holds the old line. The lint therefore reads the two lists at the tip of Varka's
master too, which `checkout-and-sync` fetches, and a line is expired only if the later of its two
dates has passed, and not if master has removed it. One merge of the new date is then enough for
every branch, at its next run. The lint
tells a pull request from master by its base: a head equal to `VARKA_DIFF_BASE` warns. The warning
starts 14 days before. The lead writes the new date with a reason in its `why`, in a pull request
of its own, which that same change turns green; the owner merges it. The lead also deletes 802's
`pre-record` line, and any grant for one pull request, before it expires, or it fails every pull
request. `accepted.tsv` joins `NONE` in
`dev/varka_matrix_scope.py` (today `kind()` says `full` for it), so re-dating needs no matrix.

The hook's trigger widens from plan and row files to these lists. A `skips.tsv` change alone does
not start `varka-docs`, so the `lint` job hosts the check. It prints:

```
sql/varka/ci/accepted.tsv:7: skips cse=false:363 expired on 2027-03-31: re-date or remove
sql/varka/matrix/skips.tsv:31: cse=false:363 holds 15 entries, accepted.tsv counts 14
```

**(e) Defaults.** In `varka_msg_check.py`: `flips(base, head)` parses `TABLE` at both commits,
resolving `VarkaEmitBudget` constants. A flip is an existing option whose default text or value
changed, or a new `Flag` that is on. It fails closed: an entry count that differs from the count
of `new (Flag|Count|Choice)(<[^<>]*>)?\(` (86; without the `\(`, 146) is a finding. For each
flip the description holds four lines:

```
Default run: <option> <isa> <path under sql/<module>/benchmarks/ ending -results.txt>
Default run: <option> <isa> unchanged: <reason>
```

`<isa>` is `avx2`, `avx512`, `w128` or `arm`, each once. At least one of a flip's four lines names
a results file the pull request itself adds or changes, so four `unchanged` lines do not pass
(#2241 and #2279 would have been refused). A path must exist at the head and come from a runner:
its `-provenance.txt` sibling has a `where:` line naming a GitHub-hosted runner (`measurements.md`
and `skills/benchmarking.md` take runner files; a laptop's numbers are exploration). Its class
must match: `-arm` in the name is `arm`; else `-128bit` in the name or `MaxVectorSize=16` in
`inputs:` is `w128`; else the `cpu:` line, 7763 is `avx2`, 9V45 and Xeon are `avx512`, and 9V74 is
read by the `datapath:` line, as in `VARKA-801.md` 3.1, since GitHub's pool holds it with AVX-512
and without. An unknown CPU or a missing sibling is a finding (12 of 168 files named `-runner-`
have none: `ls sql/*/benchmarks/Varka*-runner-*-results.txt`).

```
pull request body: mathPortSin's default changes (false -> true) and no "Default run:" line
covers arm
```

`pr --title/--body-file` (what `open-pr.sh` runs) and `pr --number` include it. CI gets a step
in the `lint` job, `varka_msg_check.py flips --base "$VARKA_DIFF_BASE" --this-branch`, with
`GH_TOKEN: ${{ github.token }}`. Its own read of the pull request raises: with flips and a read
that fails, the step fails (`pr --this-branch` returns 0 there, and is not reused). With no open
pull request yet it says so and passes. It does not see a default resolved in code (an `AUTO`
form, a per-width cap), nor whether the run is of the affected workload; the review does.

**(f) The post.** Under `--dated`: when today is past `start + (close - start) / 2` (16 January
2027) and no file matches `posts`, print, and leave the finding count alone:

```
warning: the milestone's midpoint 2027-01-16 has passed and m9/POST*.md has no draft
```

In CI it is a `::warning` annotation.

**(g) The stamp.** `mark-reviewed.sh <worktree> <level> <findings-file>`: the file is required
and non-empty ("no findings" is content). It is copied to
`$VARKA_OPS_HOME/reviews/stamp-<dir>-<sha11>.md` (805a creates `reviews/`), and the stamp names
the copy, so a deleted scratch file cannot void it. `review-covers.sh`, which all three push
scripts pass, refuses a stamp with no file or an empty one:

```
review-covers: the stamp for <dir> has no findings file; run mark-reviewed.sh <dir> high <file>
```

A branch in flight re-marks; no new review. The file is still written by the author, so this
records the output and does not prove a review ran.

**Rejected.** A check of (c) by git history (once a table moves to `rows/`, every row file is
"added" by the split). Two columns on every skip line (1188 changed lines, six readers, a full
matrix, conflicts with every open skip change). Row and date from `git blame` (a rewrite moves
ownership: 163 rowless lines blame to `[VARKA-735]` commits). For (e), a generated
`option-defaults.tsv` (one more file appended at its end, which is row 642's conflict).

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
* `open-pr.sh:32`'s grep of the body for the review; `.github/PULL_REQUEST_TEMPLATE`.
* The posts and plan tables of milestones 2 to 8, `BUILD_SHEETS.md` (closed records), and
  rows 801's CPU classes and 802's merge check.

### 3.3 Registered op counts

None: no emitted byte changes.

## 4. Files

| part, branch | what | counted lines |
|---|---|---|
| 805a `varka-805a-stamp` | the two scripts, `review-covers.sh --self-test`, documents | 110 |
| 805b `varka-805b-stale-prs` | `stale_prs.py`, recorded cases, `ops-status.sh`, documents | 160 |
| 805c `varka-805c-why-now` | `--dated` with the base rule, (c), `--self-test`, `lint` step | 240 |
| 805d `varka-805d-dated` | `accepted.tsv`, (d), (f), hook trigger, `NONE`, documents | 320 |
| 805e `varka-805e-default-runs` | `flips`, its cases, `lint` step, `pull-requests.md` | 220 |

Each is far under 1000. The self-tests of 805a to 805c join the house-rules step (`:1904`).
805d edits `varka_matrix_scope.py`, which `FULL` matches, so it needs one full matrix.

## 5. Tests, and what each is for

No JVM, both widths not applicable. Every test plants on a temporary copy or in-memory input.

| plant | expected | part |
|---|---|---|
| a stamp with no file; with an empty file; with the file deleted | exit 1; then copy kept | a |
| a pull request 4 days old, one 2 days old, a `Held:` line | only the first, then its text | b |
| row 807 naming neither; item 12; `1.2 item 4`; the owner's word | fail, fail, pass, pass | c |
| a default plan with no `MILESTONES` entry | finding | c |
| the same violation at base and head | warning, count 0 | c |
| a skip with no line; a count grown by one; an `answers` row that is Done | fail each | d |
| a table line with no entry; a flaky head with no line | fail each | d |
| `--today` past a date: list touched; untouched; on master; 10 days before | fail, fail, warn, warn | d |
| an expired `merge-exceptions.tsv` line, no list touched | fail | d |
| expired at the head, re-dated or removed at master's tip | pass | d |
| `--today` 2027-01-17 with and without `POST.md` | warning, none; count 0 both | f |
| a flipped `Flag`, a changed constant, a new on `Flag` | finding each | e |
| four good lines; a missing isa; a path absent; an `avx512` file named `avx2` | 0, 1, 1, 1 | e |
| four `unchanged`; a laptop file; a runner file with no provenance | finding each | e |
| a pull request read that fails, with a flip | finding | e |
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

1. The new CI steps add under 10 s to a Build (under 5 s of work, doubled as the calibration
   table advises for setup).
2. `accepted.tsv` starts with 45 to 55 lines.
3. Within a month of 805d, at least one group reaches its 14-day warning and is re-dated.

## 7. Risks

1. Many groups share one date, so from that day each pull request goes red at its next run. One
   that is green and has no new run stays green. The cure is one line a group in one pull request,
   and the warnings start 14 days before.
2. Two branches that add to one group both write the same `count`, which merges cleanly. The
   group then holds one more than counted: a warning until the lead corrects the line.
3. A new skip edits its group's line, a shared line row 653 is trying to remove.
4. `TABLE` changes shape (rows 642 and 804). The count check and the self-test fail, so the
   parser is updated in that pull request.
5. The `lint` step reads the description over the network. A description edit starts no run:
   rerun the job. (b) is only read if the lead reads it.

## 8. Sequencing

805a and 805b are independent and go first. 805c before 805d (both edit the plan lint).
805e is independent but edits `build_and_test.yml` as 805a to 805d, 802b and 802c do, so merge them
one at a time. 805d does not wait for 802c: it reads `merge-exceptions.tsv` if the file is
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
2. Which groups are by design and which are debt? A skip is only for an answer a configuration
   breaks by design (`sql/varka/AGENTS.md`, "A red option matrix"). **So a group says `lead`,
   31 March 2027, unless a reason names a missing lowering; for that the builder files a row and
   dates it 10 February.** The split is not counted; the builder reads the 48 groups.
3. Does a new flag that is on count as a flip? **Yes**; none since 1 December.
4. Start and close of milestone 9 for (f). **23 December 2026 and 10 February 2027** (the seven
   weeks of prediction 9, counted from the rows' start).
5. Should `known_failures.tsv` be dated, though the row does not name it? **Yes**: it is empty.
6. One registry of exceptions or two? **Two, with one lint over both dates**: in one file a
   Build rule's id would waive the matrix.
7. Does a past date fail every pull request, or only one that touches a list? **Every one**, with
   master only warning: the owner's answer of 24 December 2026.

## 9. Outcome

### 805a, the review stamp's findings file (26 December 2026)

Built on `varka-805a`. `mark-reviewed.sh` requires a findings file with text and copies it to
`reviews/`; `review-covers.sh` refuses a stamp whose file is absent or empty, before it looks at
HEAD. `dev/varka_ops/review-covers.sh --self-test` runs the cases on a temporary repository and
ops home and is in the docs job's house-rules step. It also fails if `open-pr.sh`, `push-ci.sh`
or `push-no-ci.sh` stops calling `review-covers.sh`. Planted on a scratch copy, each of these
fails it: the findings check removed, moved after the early exit or reduced to existence; the
file check removed from `mark-reviewed.sh`; the copy not made, not named or not guarded against
copying onto itself; the CI line removed or commented out; each push script's call removed.

Sheet refresh: the branch is `varka-805a`. Section 2's anchors moved (the callers are
`open-pr.sh:40`, `push-ci.sh:31` and `push-no-ci.sh:30`; the printed hint is `pre-pr.sh:378` and
needs no change; the house-rules step is in the `varka-docs` job); no design premise moved.

### 805b, the pull requests open more than three days (26 December 2026)

Built on `varka-805b-stale-prs`. `dev/varka_ops/stale_prs.py`, which `ops-status.sh` calls, lists
the pull requests older than 72 hours, the oldest first, each with every reason from its record:
`Held:` lines outside comments and fenced blocks, draft, conflicts, behind, checks that ended
red, the verdict of `dev/varka_merge_check.py`, and "waiting for a merge" or "nothing recorded"
when nothing else holds it. `--self-test` runs on recorded records and a fake API, with no
network, and is in the docs job's house-rules step. Planted on a scratch copy, each of these
fails it: the age filter dropped or made `>=`; `Held:` ignored, or read inside a fenced block; a
rerun check not replacing the first run; an unknown merge state not asked again; recent pull
requests read; a failed read that exits 0; a running matrix not said to be waited for; the call
in `ops-status.sh` removed; the CI line commented out.

On 26 December the live run printed `== open more than 3 days: 0`. With `--now` four days ahead
it listed the four open ones: one waiting for a merge, one for its Build, one for a running
matrix, and one refused for a red matrix run.

Sheet refresh: the branch is `varka-805b-stale-prs`. Row 802b and a merge script
(`dev/varka_merge_pr.py`) arrived after the sheet, so 3.1's (b) changed in how it reads, not in
what it reports:

* The report reads GitHub with 802's `GitHub` class, not one `gh pr list` call, and takes the
  Build and matrix reason from 802's `check()`, not from `statusCheckRollup` job names and the
  matrix comment: the comment can lack a state or show only a job count, and a plan-only pull
  request has none. `GitHub` takes a timeout now, 60 seconds here.
* The list of pull requests carries no merge state, so each old one is read by itself, and asked
  again while GitHub answers `unknown`: `gh pr list` answered it for all four open ones, and each
  read by itself answered `clean` or `unstable`. An old pull request costs several calls and a
  `git fetch`, a recent one none; the live run over the four, with `--now` ahead, took 27 s.
* It exits 1 when a read failed, after printing the rest.
* The review found two faults, both fixed: an answer that is no JSON ended the whole report, and
  `ops-status.sh` waited for the report before it said whether the watchers are alive. The report
  now comes last there, under a limit of 90 s.
* A record of `--input` is what `gather` returns, not `gh pr list`'s JSON.
* What section 2 left unchecked: the rollup of an open pull request holds `Build`, which is the
  fork's run shown as a check, and the waiter's check; a matrix comment ends in a state, in job
  counts or in nothing.

### 805c, a new row says why it is in the milestone (26 December 2026)

Built on `varka-805c-why-now`. `dev/varka_plan_lint.py --dated` reads the default plan in the tree
and at the base, and fails a row above 806 that names neither an item of 1.2 nor the owner's word
with its date, unless the base already has that row without one. The `lint` job runs it;
`--self-test`, on a temporary repository, is in the docs job's house-rules step and fails if either
line of the workflow is gone. Planted on a scratch copy, each of these fails it: the floor made
`<` or dropped; the base ignored or taking everything; the item's range, the owner's word's date or
the end of the 1.2 section not asked; `MERGE_HEAD` not read; a missing `MILESTONES` entry or an
unreadable base passing; the table of a base without `rows/` not read; the exit status or the
annotation lost; either workflow line removed or commented out.

On 26 December the tree has four rows that only warn, since master holds them: 809, 810, 811 and
812. Against a base of 22 December the same four fail. Rows 807 and 808 pass by the owner's word
in their provenance cell. None of the four open pull requests adds a row. A branch gets the step
only by merging master, whose rows are then in its base.

Sheet refresh: a finding names the row file (`m9/rows/<n>.md:1`), not `m9/PLAN.md`, since each row
is now a file, and the base is read from those files. The owner's word needs its date, and an item
must be one that 1.2 has. `--today` is left to 805d, which is its first reader, and so is the
commit hook's call, with its wider trigger. A merge being committed counts `MERGE_HEAD`'s rows as
the base's too.

### 805d, dates for the accepted failures and the post (26 December 2026)

Built on `varka-805d-dated`, after 805c. `dev/varka_plan_lint.py --dated` also reads
`dev/varka_ops/accepted.tsv`, `merge-exceptions.tsv`, the skip list, the `flaky=` array and
`known_failures.tsv`, and warns when the post has no draft past the midpoint. The `lint` job
passes it Varka's master (`--master`), and the commit hook calls it when a plan, a row or one of
the lists changes. `--self-test` plants every case of section 5 for (d) and (f) on a temporary
repository, each on a named day.

`accepted.tsv` starts with 50 lines: 49 groups over 1207 skip entries and one flaky suite. One
group is debt, `chainCapLongBits=128:597` (row 698, 10 February 2027); the rest say `lead` and
31 March 2027.

Changes to the design, each from the tree:

* The table is in `dev/varka_ops/`, beside the other registry, not in `sql/varka/ci/`.
  `dev/varka_matrix_scope.py` already answers `none` for a path under `dev/`, so it is unchanged
  and this part needs no full matrix; a case of the self-test holds that a new date needs none.
* No `rule` line: the sync of row 808 brought `bf0248fd763`, so the `torch.jit.script` rule has
  ended. The kind stays, with a planted case.
* A grant of `merge-exceptions.tsv` is held to its date and to a row that exists, not to an open
  one: a standing rule outlives its row.
* A finding of a group over its count is the base's only up to the base's excess, so one more
  entry in a group already over still fails.

`merge-exceptions.tsv`'s `pre-record` line expires on 2 January 2027: it warns now and fails
every pull request from 3 January until it is removed.
*27 December 2026:* removed. No open pull request named it, and every run since 802a has a record.

### 805e, the runs a flipped default names (26 December 2026)

Built on `varka-805e-default-runs`. `dev/varka_msg_check.py flips` reads `TABLE` at the merge
base and at the head and asks the four `Default run:` lines of 3.1 for each flip; `pr --title`
and `pr --number` include it, and the `lint` job runs it. `--selftest` holds its cases, parses
the committed table and fails if either CI invocation is gone or commented out.

Sheet refresh:

* A 9V74 takes its class from the provenance's `vector:` line, as `VARKA-801.md` 3.1 now says:
  the `datapath:` ratio of 3.1 above cannot tell its two classes apart. A 9V74 file with no such
  line is refused unless it is a 128-bit run, which is `w128` whatever the CPU; no committed
  provenance has the line, and the workflow writes it once part 801a merges. The class is read
  with `dev/varka_cpu_class.py`.
* The parser splits each entry of `TABLE` into its arguments rather than matching the sheet's
  regex; an entry it cannot read, a `new Flag`, `Count` or `Choice` outside the table, and a
  budget constant it cannot resolve are findings. Row 642's layout needed nothing more: it
  also wrote `VarkaEmitOptions.DEFAULTS` out by value, which `flips` does not read, since
  `VarkaEmitOptionSuite`'s "the defaults hold every option at its table default" fails a flip
  made there alone. A default naming a constant outside `VarkaEmitBudget` (`useAVX`'s) is
  compared by its text only.
* The `Default run:` lines are exempt from the hard-wrapped paragraph rule.

The replay over the 102 first-parent commits of master that touch `VarkaEmitOption.java` or
`VarkaEmitBudget.java` read every one (the commit that created the option file has no base to
compare with and reports no flip) and found nine commits that flip a default, six of them since 1 December as
section 2 counted. None of their descriptions has a `Default run:` line, so each would have been
refused. With the lines, #2241, #2279, #1605 (row 629) and #995 (row 329) would still have been
refused, since none added or changed a results file. The other five held runner results of one or two classes, so lines naming them and saying
`unchanged` for the rest would have passed.

Of the 180 committed `Varka*-runner-*-results.txt` files, the check refuses 24 for every set:
12 with no provenance beside them, 5 on a 9V74 and 7 run at 256 bits on an AVX-512 machine.

Planted on a scratch copy, each of these fails the self-test: `pr` or the `flips` command no
longer reaching the check; comments or code blocks read; budget constants not resolved, or a
changed value ignored; a new flag that is on ignored; an option built outside the table or by a
helper; `where:` or the class not asked; no own results file asked; a duplicate or a missing
instruction set allowed; the wrapped-paragraph exemption or the master guard removed; a failed
read that passes; a narrowed run, `UseAVX`, a `-256bit` name or the file's tables ignored; or the self-test line commented out.

`flips` finds no flip and reads the table of `fork/varka-807b`, and part 801a's
`varka_cpu_class.py` gives the same classes for the committed files as master's.

The review's findings, fixed in one round:

* An AVX-512 machine counts only at 512 bits and `UseAVX=3`, and an AVX2 one at `UseAVX=2` or
  more. A run at 256 bits on an AVX-512 machine, by option, by a `-256bit` name or by its
  `vector:` line, is refused: it measures neither set.
* `VarkaEmitOption.java` and `VarkaEmitBudget.java` start the docs job
  (`varka_docs_check_regexes`), whose self-test parses them.
* Every table of a named file is of the claimed set, read with `varka_cpu_class.tables`, so a
  section spliced from the laptop under a runner's provenance is refused. Any Neoverse is Arm.

*29 December 2026.* All of 805a to 805e are merged (#2368, #2379, #2389, #2395, #2408, with #2421),
their self-tests run in the Build and the row is done.
