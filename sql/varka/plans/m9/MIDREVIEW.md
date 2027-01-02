# Milestone 9: mid-course review (1 January 2027)

The owner asked on 1 January 2027 for a self-review in the middle of the milestone. It covers 23
December 2026 to 1 January 2027; the facts were read until 00:03 on 2 January (EET), and what landed
later is not counted, but for the matrix of section 3 that says so. An agent wrote it, not the lead. The
owner approved it on 2 January and answered its four questions (section 4). **H** is the lead's handover
log (day and time) and **audit** the close audit of that evening; both are kept outside the
repository. **Count** is a count made for this review from GitHub's API, `git` or the plan files. A
"batch" joins several pull requests for one test run.

## 1. Verdict

The engine's goals are nearly reached. Coverage went from 696 of 877 pairs on 25 December to 973 of
1,129 on 1 January; the total grew as new types joined the census. Goals G1 to G4 meet their
measures of `PLAN.md` 1.2 on master. Their text in 1.1 asks for a little more, which is still open: the
six-field `make_timestamp`, most forms of `months_between`, and the year-month `time_bucket` over a
`TIMESTAMP`. The speed goal G7, the second post and the close are not. The work arrives faster than
it is proven: of twelve combined branches one passed its first full matrix, and seven of the other
eleven failed at the default options, which an ordinary Build shows. The ten days brought to light
four wrong results on master, all found by our own reading and proofs; one is still there.

## 2. Report 1: the milestone against `PLAN.md` 1.2

| Item | Verdict | Evidence | Left |
| :--- | :--- | :--- | :--- |
| 1, G1: `TIMESTAMP_LTZ` | **met** | 73 of 76 pairs on master, 57 needed (count) | not asked by the item: `make_timestamp` of six fields, most forms of `months_between` (`census.tsv`) |
| 2, G2: every zone | **met** | the sweeps and ten-year tests run in the Build (audit) | - |
| 3, G3: other datetime types | **met** | 272 of 291, 262 needed (count) | - |
| 4, G4: nanoseconds | **met** | 63 of 66 and 62 of 65; 49 and 48 needed (count) | - |
| 5: carried rows 30, 95, 103 | **not met** | all built; runs are owed, and for row 95 tests too (audit) | the runs, and the tests of row 95 |
| 6: rows 664 to 666 | **met but for 664** | 666 is Done; 665's last parts landed with #2652, its row still says Started; 664 is done in part: the year-month `time_bucket` fuses over a `TIMESTAMP_NTZ` (`rows/664.md`) | for 664: part j, the same over a `TIMESTAMP`, on master, and a green run of `varka-sweeps.yml` that holds the buckets. The first is the weekly run due on 2 January |
| 7: a reason for every gap | **not met** | `gcd` and `lcm`, 8 pairs, name no row on master or in batch 8 (count) | row 913 is written, not landed |
| 8, G5: fan-out ledger | **met** | nine ledger lines; cheaper models built none, as decided on 29 December | - |
| 9, G6: two posts | **half met** | the microsecond post is out (row 869); the nanosecond one is a draft | the surface run, then publish |
| 10, G7: speed | **not met** | next table | code, runs, the surface |
| 11: rows 590, 680, 681 | **met but for 680** | 590 and 681 are Done; the gate must run again after batch 7 | one gate run |

**G7 by section**, recounted from the audit's list of sections (EPYC 7763):

| Width, and what item 10 asks there | Sections | Meet it | Short of it |
| :--- | ---: | ---: | ---: |
| 256 bits: twice the row path, five times in a zone kernel. Without the `Casts` class: its only 256-bit file is of 26 December, older than its kernels | 398 | 390 | 8 |
| 128 bits: not slower than the row path | 470 | 441 | 29 |

The 128-bit files are older than three kernel changes that should help, so 29 says what to measure
again, not what holds. At 256 bits, six of the eight are `months_between` and the six-field
`make_timestamp`; two are `timestampadd(MONTH, ...)`. No timestamp surface result is committed
(count).

**Coverage** (count, `census.tsv`): 696 pairs fused on master on 25 December, 720 on the 30th, 818
on the 31st, 973 on 1 January; the census itself grew from 877 pairs to 1,129. Almost all the gain
came in two pull requests, #2597 on 31 December and #2652 on 1 January. The sync takes two pairs
away and row 911 gives them back.
**Rows** (count, `rows/` of batch 8): 84, of which 37 Done, 5 moved away and 42 open. Of the 62 rows
of 22 December, 31 are still open; 22 rows were added since (five of them, 801 to 805, were agreed
at milestone 8's close), and 11 of the 22 are open. By kind the audit has 43, the same 42 and row
89, whose file is in milestone 8's folder: 16 need a text, 13 a run, 6 a merge, 6 code, 2 are the
close. **Merges** (count): 272 pull requests in ten days, 27 a day, most on 28 December (52): 160
with code, 85 plans alone, 27 results alone. 51 touch only later milestones.

**Built, not landed** (count): the sync #2653 (1,592 counted lines), batch 7 (14 branches), batch 8
(7 more), and for batch 9 eight branches: 670e, 95e, 699m, 699s, 689n and 689o (230 to 990 counted
lines each, H), 670f and 670g. 653 B to F are built and planned last.
**The critical chain**: sync, batch 7, the gate, batch 8, batch 9, the last measurements, the post,
the close. The evening's audit had called batch 8 the last. Each link is a full matrix (7 h 36 min
the last time) or a run of 2.5 to 3 hours.

**What the plan expected**

| The plan said | What happened |
| :--- | :--- |
| 100 to 160 pull requests in all | 183 touched milestone 9's plans in these ten days alone (count) |
| Fields at least ten times the row path at 256 bits | 19 of 60 sections in Los Angeles are; all meet the bar of five |
| Cheaper models build half the fan-out | dropped on 29 December before the first try |
| The close five to ten weeks after the sync of 27 November | still possible: five weeks were up on 1 January |

**Spot-checks of the audit**: the census counts of items 1, 3 and 4, and 971 pairs on batch 7
against 973 (census tool); matrix 53118931838, 7 h 36 min, only its report red; Build 53144815083,
13 Varka jobs green and the linters red; master run 53172257438 green; spike runs 53111264920 at 128
and 53111282370 at 256 bits; `gcd` and `lcm` without a row; no timestamp surface; 29 slower
sections; 41 open rows, which are the 40 in batch 7's `rows/` and row 89 (batch 8 adds 879 and 911,
hence 43). All twelve hold but for one wording: the `Casts` class has a 256-bit file, of 26
December, older than the kernels.

## 3. Report 2: how we worked

**First outcomes.** For each merged pull request, the first Build of its branch that came to an end,
judged at its first attempt. All 272 were read, no sample. **207 passed (76%)**: 103 of 160 with
code (64%), 104 of 112 without.

| Why the other 65 did not pass | All | Code |
| :--- | ---: | ---: |
| Over the 1,000-line cap alone; mostly stacked pull requests, red until their parent lands | 22 | 19 |
| Infrastructure or a flaky Spark test | 21 | 18 |
| Stopped by the lead | 6 | 6 |
| Style lint (names, patterns, warnings) | 5 | 5 |
| Master was already red | 4 | 4 |
| A wrong test | 3 | 3 |
| A gap in the code (#2601, warm-up list; closed by another pull request) | 1 | 0 |
| Stale generated files; the rules on a default's flip and on a title | 3 | 2 |

So 12 of 65 were faults in the work. This flatters us: 29 first Builds were cancelled and not
counted, and the hard failures had moved to the batches, which the table does not see.

**The combined branches** (count, GitHub runs): `690c`, `690f`, `timestamp-parts`, `686f`, the batch
of 30 December and batches 1, 2 and 4 to 8. Batch 3 went into batch 4.

| | |
| :--- | :--- |
| Option matrix runs, full and partial, in the period | 148: 93 green, 23 red, 27 cancelled, 5 running or skipped |
| Combined branches whose first full matrix passed | 1 of 12 (`690c`) |
| Of the other eleven, failing at the default options | 7: the batch of 30 December, `timestamp-parts`, batches 4 to 8 |
| Failing only under an option, or for one test's set-up | 4: `690f`, `686f`, batches 1 and 2 |
| Builds of the branches `varka-batch*` | 35: 31 stopped before their end, 1 running; the 3 that ended had no failed test and were red at the size cap, one at Scala lint too |
| Machine hours of the red and cancelled matrices | 711 in the 44 runs that could be read; of the 559 on combined branches, 224 are two runs that merges rest on, 158 failures at the defaults (the most that a Build before the matrix could have saved), 177 the rest |

**The practices of milestone 8's close**

| Practice | State | Evidence |
| :--- | :--- | :--- |
| 801, compare within a CPU class | **half kept** | the tool refuses mixed classes; the owner's rule of 25 December, pin only a before and an after, has no check: 94 of 284 benchmark runs were started again, 376 times in all (count); a wrong CPU is the usual cause (H) |
| 802, no merge without its matrix | **kept by its check, with a wide door** | since the check, 57 code merges on a green matrix, 36 on an owner's exception (count) |
| 803, 804, one table for lanes and for math | **kept by a check** | both Done; the nanosecond types came in on them |
| 805.1, age limit of three days | **kept, but it measures the wrong thing** | no pull request was open over 72 hours; work waits as branches instead (below) |
| 805.2, a row says why it is here | **kept by a check** | but "the lead's decision" passes (874, 875, 879) |
| 805.3, dates on skips; 805.4, flip a default only on a run | **kept by checks** | `varka_plan_lint.py --dated` runs in the Build; the flip rule turned #2581 red |
| 805.5, a draft post at midpoint | **kept** | both drafts existed in time |
| 805.6, the stamp carries the review | **lapsed in substance** | an empty answer satisfied it on 29 to 31 December (below) |
| 653 and 646 first | **half kept** | 646 Done on 25 December; 653 merged 2 parts, B to F wait for the end |

**What went wrong, and its cost**
- **Four wrong results on master**, three fixed (H 26 Dec 23:35, 27 Dec 00:58 and 04:48). The
  fourth, found by reading on 1 January at 18:59, holds at default settings since 8 September: two
  `try_add` sums of the same values in another order share one overflow. Its fix waits behind the
  sync, in batch 7. Row 875 holds a fault found the same way: a script's thread can read freed
  memory; no crash was seen, and its fix is not on master.
- **Master red twice through our merges**: 25 December (#2349; four pull requests red with it) and
  31 December (#2597, merged over two red lints when only one had been read).
- **Tests never run before the batch.** Agents write without Java since 29 December. Batch 4 had 7
  failing tests, batch 6 six causes, batch 7 one (`VarkaNeverSlowerQueriesSuite`, Build
  53197008284).
- **Wrong statements, corrected later: at least 15** in H. The worst: a question to the owner with
  the fact reversed (30 December, a spill called faster that is slower), and "ready" said of two
  pull requests that were not.
- **Runs that could measure nothing**: a matrix on old code (52693687471), one that failed in
  planning (52445551380), three "128-bit" runs at full width, a benchmark whose own check fails
  (53090858217), six invalid nanosecond readings.
- **Machines held by waiting**: on 1 January at 14:45, 15 of 20 machines of `vecbricks` were held by
  jobs that only waited to rerun a benchmark; at least 533 such jobs ran in the period (count). The
  fix is in batch 7.
- **Reviews that lost findings**: `/code-review` answered "nothing" while its reviewers had written
  543 findings (29 to 31 December; counted in the lead's two lists of them, kept outside the
  repository). Triage: no wrong answer, one failing query, four untested shapes.
- **Agents**: the merge loop hung 12 hours on 28 December (`git fetch` without a time limit); three
  agents hung on 1 January; the review of 689 dropped four times.
- **Merges by exception: 40.** 37 rest on a batch's or a stack's matrix. Three had no green run of
  their own: #2535 (a helper no test used), #2607 (repair of master), #2652 (report red for six
  missing lines). **Over the size cap: at least 11** (#2340, #2381, #2583, #2584, #2586, #2588,
  #2589, #2597, #2598, #2645, #2652); #2653 will be next.
- **Spark's master**: merged on 25 December, next on 1 January, still open. By then 167 commits
  waited, one of them a repair of wrong rows (SPARK-63330, 28 December).
- **A matrix that could not end green ran on** (2 January). Run 53226433338 had its first red bin,
  b045, at 04:55. It was stopped at 08:18. A failed unit in the first part of a matrix stops the
  second part, and this one had 350 bins, 256 and 94. So from 04:55 it could not end green, and 35
  of its 56 machine hours came after that (count). It also tested 1927fc46689, not the head that was
  to land. **The rule from it:** dispatch the full matrix on the head that lands, and at the first
  red bin read whether the run can still end green.

**What worked**
- **The laptop rule** of 29 December was kept: agents run no Java there, and H names no agent that
  did. The lead may compile and regenerate there, and did at least six times.
- **One matrix for many.** Five green matrices carried 37 merges. The plan to land batches 3 to 6
  one by one named 65 pull requests and 43 regeneration runs; #2652 replaced them.
- **Proofs and reading**: they found all four wrong results. The sync #2653 brings a new rule, which
  leaves a filter to Spark where a kernel would raise an error that Spark does not. A check of that
  rule against a model found two more wrong cases before the merge (H 1 Jan 18:34).
- **The never-slower gate** (row 680): its first run found 46 of 160 cases slow, and a second run
  found the planted fault. Rows 871 and 872 come from it.
- **vechrono first**: three releases in six days (0.1.0, 0.2.0, 0.3.0), and algorithms tested there
  before Varka.

**Is work growing faster than it lands?** Plans: yes. Code: it did until one large pull request
landed on 1 January. Commits written but not on master at the end of each day (count, a floor:
branches given up, and a few held ones, are left out). Four branches hold 14,506 unpublished lines
of plans for milestones 10 to 14:

| | 25 Dec | 26 | 27 | 28 | 29 | 30 | 31 | 1 Jan |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code commits waiting | 6 | 70 | 97 | 68 | 121 | 133 | 195 | 108 |
| Plan, text and result commits waiting | 1 | 21 | 42 | 18 | 59 | 53 | 43 | 141 |

907 code commits were written and 801 landed. Of the rows, 33 were closed from 24 December to 1
January and 17 new ones filed since 23 December. **The additions of 1 January**: row 911 (466 lines)
rides in batch 8 and added no link. The six-field `make_timestamp` and the 512-bit cast go to batch
9, which was needed anyway for 689n and 689o. But these two are new kernels, so they lengthen it,
and eleven of twelve first matrices did not pass.

## 4. Report 3: what the owner decided, and the proposals left

**The owner's answers, 2 January 2027.**

1. **The scope of milestone 9 is not frozen.** New tasks may still join it, as before.
2. **Nothing has to pass before a full matrix.** The Build and the full matrix of a branch start
   together.
3. **Spark's master is merged at a milestone's start and at its end**, and not every week.
4. **The three-day age limit of a pull request stays** (805.1).

**The proposals left.** None is filed as a task by this section.

| # | Change | Fact behind it | Cost | The check that keeps it |
| ---: | :--- | :--- | :--- | :--- |
| 1 | **New tests run on GitHub as soon as their branch is built**: one job compiles the branch and runs the suites it touched. No batch or matrix waits for it (answer 2) | batches 4, 6 and 7 | about one machine hour a branch | the merge report lists the branches of a batch without that job |
| 2 | **A wrong answer lands alone, the same day**; one whose fix costs speed still waits, by the owner's rule | the `try_add` fix waits behind the sync, in a batch | one matrix of the changed suites | each merge report lists such fixes with their hours open, and red after 24 |
| 3 | **The review stamp reads the reviewers, not only the answer** | 543 lost findings | more to triage, most of it small | the stamp refuses an empty record when a reviewer wrote findings, or a head that moved |
| 4 | **Give the rule of 25 December a check**: pin the CPU only for a before and an after, and for G7 | 376 repeats; 533 jobs that only waited, which on 1 January held 15 of the 20 machines of `vecbricks` | readings on mixed CPUs, compared within a class | the workflow takes a pin only with a stated reason |
| 5 | **The matrix tests the head that lands, and its first red bin is read at once** | 35 machine hours of run 53226433338 | a look at the first red bin | the matrix watcher prints the tested head beside the branch's head, and at a red bin of the first part that the run cannot end green |

## 5. What could not be counted

Six red or cancelled matrices gave no times. The waiting jobs on `vecbricks` before 29 December are
missing. Lost agents and corrections are known from H alone. Of 352 local `varka-*` branches not on
master, 129 were touched since 23 December; they were not read one by one.
