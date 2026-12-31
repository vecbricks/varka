# VARKA-868: The comparison and the post

*Planned on 28 December 2026. Code was read at `6ff6da93472`; every `file:line` is of that commit.
Nothing was compiled or timed for this plan.*
Folders are named as in `VARKA-854.md`. Classes and scripts of rows 853 to 867 are used by
name.

## 1. Where this came from

Milestone row P (`PLAN.md` section 3; goals G3, G4 and G7). Each row before this one timed its own
part. Nobody has yet run the whole list of goal G3, compared the finished build with the Spark that
people download, or timed files that we did not write.

**Done when** every case of G3 has a verdict on two CPUs, and each that is not faster has a row or
the owner's word; the four engines, stock Spark and Varka are timed on the same files on one
machine, real files among them, losses included; the milestone's results are checked against the
list in 3.6; the owner has what he needs for the two decisions of 3.4, about a repository for the
Parquet code and about the decompressors; and the post is ready to publish.

## 2. The admission check, done

1. **G3's own benchmarks were run by nobody.** G3 names every entry of `DataSourceReadBenchmark` and
   `FilterPushdownBenchmark` that reads flat columns. No plan from 853 to 867 runs them with both
   readers: 853 leaves the first as it is, and the later rows time 853's queries. Both are Scala
   classes that make their data inside and have no arms. So this row states their cases again (3.1).
2. **G3 says "by more than the noise of two runs" on the EPYC 7763.** `PLAN.md` 6.1 is newer and
   stricter: five starts, two CPUs. **This row judges by 6.1 as it stands, on both CPUs**, as rows
   865 and 866 do for writes. A case that passes G3's older words alone is said to do so, and is
   still a miss.
3. **What "Spark" means.** The arm `spark` of 853 is Spark's reader *in our build*: it isolates the
   reader, so G3 uses it. A reader of the post means the Spark that is downloaded: that is the
   newest stock release, 4.3.0, as `varka-surface-benchmark.yml:285,374-378` fetches it. If a newer
   one is out on the day, it is taken. The two numbers never stand in one ratio, and each table says
   which it is.
4. **Real files.** New York's Taxi and Limousine Commission publishes its trip records as Parquet
   files. The footers of four of them were read for this plan, by range requests:
   - January 2024 has 2,964,624 rows in three row groups and 50 MB; 19 columns: `INT`, `BIGINT`,
     `DOUBLE`, two times without a zone in microseconds, one string; all optional; **Zstd**, written
     by `parquet-cpp-arrow` 14.0.2, **no page index**.
   - January 2019 is one row group of 7,696,617 rows in **Gzip**, and 2009 has times as strings.

   So they are what we did not choose: another writer, another codec, nothing to skip pages by.
   Their page says "TLC makes no representations as to the accuracy of these data" and states no
   licence. The owner allowed their use on 1 January 2027 (question 14 of `PLAN.md`): **the files
   are fetched by the run and never committed**, and the post names the source.
5. **This row closes the milestone**, as 825 closes milestone 10. The root's `CONTRIBUTING.md`,
   "Finding work", says what a closing task does; 3.7 lists it.

## 3. The design

### 3.1 The verdict on G3 (868a)

`J/benchmark/VarkaParquetGoalBenchmark.java`, new, a `Trial` of `VarkaTrialRuns` (`VARKA-861.md`
3.8). It extends no benchmark base. `prepare` writes the tables; `cases` turns each line of a table
of its own into one `VarkaTrialRuns.Case`: `saves` 0.03, `base` with Spark's reader, `now` with ours
under the strict name, both returning the query's rows in a fixed order, which the class compares.
Its own line has another name:

    record Entry(String name, String table, String sql, Map<String, String> settings) {}

- `name` is that of the entry in Spark's results file, as "SQL Single INT Column Scan". Tables
  and SQL are taken over from the two Scala classes, with a quarter of their rows. An entry that
  Spark times with pushdown on and off gives one case, with pushdown on.
- To them come the queries of 853 on `snappy`, and Q-join with late reading on, in **both** arms.
- **Out**, in a list with the reason, printed by the run: nested columns and structs (`PLAN.md`
  1.2), other formats, and Spark's row-based reader.
- A case that strict mode refuses is a **loss**, as G3 says. An arm that throws would fail the whole
  start, so `cases` first runs each entry once with the strict name: on the condition
  `PARQUET_STRICT_READER` it leaves the entry out of its list and prints `bridged <name>` itself.
- `-Dvarka.goal.part=1..4` runs a quarter of the cases, by their number modulo four, so that a job
  ends within its time. Verdicts are given case by case, so parts on different days do no harm.
- **Writes** are judged by `VarkaParquetWriteBenchmark` (865, 866) with all its Parquet cases, in
  the same way. It is dispatched here again, on the finished build.

**What follows from a verdict**: "is faster" by 6.1, so on both CPUs: done. Else the case goes into
section 9 with both ratios. If ours with one of the milestone's switches off (`filterFirst`, codes,
views), as two more cases of the trial, is faster there, the row that owns the switch is reopened.
If not, the lead files a row for it, or the owner accepts the loss in writing. **The post may say
"every query" only if there is no such line**; otherwise it gives the count, "118 of 121", and names
the rest.

### 3.2 The comparison (868b)

`dev/varka_parquet_engines.py` (853c) gets:

- the arm `spark-4.3.0`: `VarkaParquetEngineArm` run by the `spark-submit` of the stock release,
  from the test jar, on JDK 25. The class may therefore use only Spark's public API, and a test
  holds it to that. The arms `spark` and `varka` run on our build. `varka` has the settings that the
  documentation tells a user to set, and no other, so it is not strict: a cell whose scan has
  `numBridgedFiles` over 0 is marked `bridged` beside its time. The results file prints the settings
  of each arm;
- `--data tlc`: the twelve yellow-taxi files of 2024, listed with their SHA-256 in
  `dev/varka_parquet_data.tsv`, new; a wrong hash stops the run, since files are sometimes replaced;
- the five queries below, and 853's as they are.

| query | what it does |
| :--- | :--- |
| R1 | trips and mean `total_amount` by `payment_type` |
| R2 | trips by hour of pickup |
| R3 | `sum(tip_amount)` where `trip_distance > 10` and `tip_amount > 0.2 * fare_amount` |
| R4 | `count(*)`, `sum(fare_amount)` for the pickups of one day |
| R5 | trips by `store_and_fwd_flag` |

They are fixed here, before anybody has timed them, and are not changed for what they show. A query
that Varka leaves to Spark stays in the table, with the reason from `EXPLAIN`.

**On which machine and how often.** The whole job three times on the EPYC 7763 and three on the EPYC
9V45, one thread, as 853 fixes it (20 seconds untimed, seven timed). The number of a cell is the
median of the three jobs' medians, with the least and greatest beside it. All engines of a job ran
on one machine. Between two arms **a ratio is claimed only if it points the same way in all three
jobs and its distance from 1 is over the spread of the three**; else the text says "about the same".
Also `--threads 4` once on each CPU, all of a runner's cores, as a table of its own: one thread is
not how people run these engines.

**What may be said**, and what may not:

- A ratio is said with its CPU, codec, data and thread count within one sentence or its caption.
- Of the other engines: the numbers of this table on these files. Not "faster than DuckDB": each is
  made for more than a scan, runs in another process and may have settings that we do not know.
- A cell where an engine's answer differs has no time. It is reported to nobody by us; the owner
  decides.
- No number from the laptop, none from a cold cache, and no geometric mean over chosen queries.

### 3.3 Real files as a test (868b)

`J/VarkaTlcFiles.java`, a `main` that the job runs before it times anything: for each of the twelve
files, and for the four of January 2009, 2011, 2019 and 2025, Spark's reader and ours read every
column, and the rows are compared one by one, as `VarkaShadowCheck` does (867e, share 1). A
difference fails the job. **A file that our reader did not read fails the job too**, by
`numVarkaFiles`: Zstd, and the Gzip of the older files, are both ours (`VARKA-855.md` 3.2). One
column is left out by name: `airport_fee` of 2019, an `INT32` with the annotation "unknown", which
Spark reads as `NullType` and 854 refuses.

### 3.4 Two decisions at the end (868c)

**First, where the Parquet code goes.** The owner said on 1 January 2027: "initially in Varka but
later in a separate repo". This part prepares the move and does not make it. Section 9 gets: the
packages and tests of the two layers of `PLAN.md` 2.11, with their lines; for the first layer the
test of 855, which shows that nothing has to go; for the second every use of a class of Spark's,
with the interface that would take its place and its size; what a release would hold and need (name,
licence, notices, the workflow of `vechrono` as the model); and what Varka's own build then takes
from it. The owner chooses the day and the name. The move is a row of its own afterwards.
*Recommended*: right after the close, when no part of this milestone is open.

**Second, the decompressors.** A step for the owner, prepared and not taken. Section 9 gets half a
page: the table of 861d (ours, `aircompressor`, native; by codec and CPU), what each would have to
be given (tests, damaged pages, licences: the Zstd one is partly derived from `aircompressor`), and
the ways:

- *offer the measured parts to `aircompressor`*, which is Apache 2.0 and is what Trino uses:
  recommended if ours is faster than theirs on both CPUs for a codec, by the ratios of 861d;
- a library of our own, as with the other two, or a part of the Parquet repository above;
  recommended if theirs cannot take code that needs the
  Vector API of an incubator module, which its owners must answer;
- keep them in Varka: recommended if ours is not faster.

**Nobody is contacted before the owner has chosen**, and then by the owner.

### 3.5 The post (868c)

`sql/varka/plans/m12/POST.md`, in the first person, for people who use Spark or Parquet and write no
kernels. Up to 1,600 words. It opens on the most surprising number that was measured; then the "In
short" box; plain headings in the order of a story; one figure a section, drawn by
`sql/varka/plans/figures/fig<n>.py` from committed results files; round numbers in the text and
exact ones in figures and captions; "How these were measured" at the end.

| section | what it tells | its figure, from |
| :--- | :--- | :--- |
| the opening | one query on the taxi files, stock Spark and Varka | bars; 868b |
| Where does the time go? | most of a scan is not decoding | the ladder; 853's results |
| Reading without a copy | file, vector, kernel; what Spark does between | a drawing, no numbers |
| Not reading at all | filters first, and blocks that hold no row | rows and pages read; 857's |
| The codec matters more | one query in four codecs | `VarkaParquetTripsBenchmark`, both arms |
| And the others? | four engines, our losses first | the table as dots; 868b |
| What if it is wrong? | old calendars, what others exclude, checks | none, or 867's counts |

**The opening is chosen by a rule**, so that nobody falls in love with one: the largest ratio
`spark-4.3.0` over `varka` among R1 to R5 on the 9V45, with the 7763's beside it; if none is above
1.5, the codec's section opens instead. If a trial of 861 to 863 failed, the post says so in a
sentence: a failed idea with its number is worth more to a reader than a list of what worked. No
engine is mocked, and nothing is said about how others are built that was not read in their source
or papers.

### 3.6 What is checked before the close (868c)

`dev/varka_plan_rows.py` gives the rows; the answers go into section 9, one line each, with the file
or run that shows it. A "no" is a line for the lead, not something to be mended here.

1. *G1.* The last nightly report of 854d on master: Spark's suites pass, v1 and v2; every excluded
   line still has its reason; 867d's list has no line without a state.
2. *G2.* Strict mode reads the six queries and `wide`, all types. What still crosses the bridge is
   listed from `VarkaParquetBridgeReasonsSuite` and equals the list in `docs/sql-varka.md`.
3. *G3.* The verdicts of 3.1 for reads and writes, on this build and not on an older one.
4. *G4.* 3.2's tables, all engines in all six jobs.
5. *G5.* The last weekly exchange (867c) is green, Arrow in it; metadata as Spark's; the write
   entries.
6. *G6.* 864's workflow is green on the last commit, for archive and image.
7. *G7.* The post; its publishing is the owner's.
8. Every plan of the milestone has an outcome; each prediction in its 6.1 is marked right or wrong
   with the number, the wrong ones first. They are the best source for the post.
9. Trials: 861, 862 and 863 kept or dropped, by which numbers; the code of a dropped one is gone.
10. The code does what the owner's answers in `PLAN.md` section 7 say (1 January 2027; question 5
    was not asked and is Spark's).
11. Fuzzing: a week of 867a and 867b without an unknown failure; no line in the list of known ones
    without an open row.
12. Defaults: which switches are on, off, internal; the page for users says the same. Both `impl`
    settings are still `spark`, unless the owner has said otherwise.
13. Notices: 864b's script passes, and each derived file is in `LICENSE` and `LICENSE-binary`.
14. Open rows of the milestone: none, or moved to another one with the owner's word.

### 3.7 The close (868c)

As the root's `CONTRIBUTING.md` asks (lines 32 to 45), after the "no" lines of 3.6 are settled:

1. the text that names the milestone in flight: `sql/varka/plans/README.md`, and nowhere else;
2. the lessons, in the files of `sql/varka/skills/`;
3. the oracles regenerated on the closing commit: `./dev/varka_regen_generated.sh --all`;
4. the milestone's entry in `CHANGELOG.md`; the README's numbers from the files of 3.2;
5. worktrees and branches of merged pull requests removed, after a look for files that are not
   committed;
6. **the close recorded as a section of this plan**, 10, "The close": date, commit, what each step
   changed, and what was left to which row;
7. the tag `varka-m12`, annotated, on the commit that closes the row: **the owner's step**. The plan
   gives its text and its command.

### 3.8 What is deliberately unchanged

No reader, writer, kernel or default.

## 4. Files

- a: `J/benchmark/VarkaParquetGoalBenchmark.java`, `J/VarkaParquetGoalSuite.java` (new); results in
  `sql/core/benchmarks/`.
- b: `dev/varka_parquet_data.tsv`, `J/VarkaTlcFiles.java` (new); `dev/varka_parquet_engines.py`,
  `J/benchmark/VarkaParquetEngineArm.java`, 853c's workflow (changed); results.
- c: `m12/POST.md`, the figures' scripts and their SVGs (new); sections 9 and 10 here;
  `CHANGELOG.md`, `sql/varka/plans/README.md`, the README, `sql/varka/skills/` (changed).

Hand-kept lists: a bullet in `sql/varka/.agents/tools.md` for the `.tsv`; the README's list of
posts.

## 5. Tests, and what each is for

1. (a) `VarkaParquetGoalSuite.everyEntryHasACaseOrAReason`: reads the two committed results files of
   Spark's benchmarks, takes the names of all entries that have a line for Parquet, and requires
   each to be a case or on the list of what is out. *Fails if a hard entry is forgotten.*
2. (a) `...theSameQueryAsSpark`: for each case both arms give the same rows on 1,000 rows; the plan
   of `new` has our scan, that of `base` has not. A case that the strict name still refuses counts
   as `bridged` and passes, so the part is green before rows 856 to 859 are; the run prints how
   many. *Fails if both arms run one reader.*
3. (a) `...aRefusedEntryIsALoss`: an entry with a nested column, added by the test, is not in the
   list of `cases` and is printed `bridged`; another error of the strict arm is not swallowed.
4. (b) The script's `--self-test`: the medians, the spread and "about the same" over made-up jobs,
   one with a job that points the other way; a wrong hash; a changed answer.
5. (b) `VarkaParquetEngineArm` names no class but its own and those of `org.apache.spark.sql`'s
   public API: its imports are read as text. The dispatch proves that stock Spark runs it.
6. (b) `VarkaTlcFiles --self-test`: two made files that differ in one value, one bit of a `DOUBLE`,
   one null and one row: each is found.
7. (c) `python3 dev/varka_quote_check.py`: every exact number of the post is in a results file. The
   figures' scripts read those files, and a script that finds no line fails.

## 6. The measurement

868a, on a branch that stands on the newest master, for each part 1 to 4 and each of the two CPUs:

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f class="VarkaParquetGoalBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector -Dvarka.goal.part=1"

and `-f class="VarkaParquetWriteBenchmark"` once on each CPU. A second dispatch on one branch may
cancel the first: wait for it. 868b, three times for each CPU:

    gh workflow run varka-parquet-engines.yml -R vecbricks/varka -f pr=<n> \
      -f expected-cpu="AMD EPYC 7763" -f data=all

If 853c built the workflow without `expected-cpu` or `data`, this part adds the inputs, as
`benchmark.yml` has the first. Rules: 3.1, 3.2 and `PLAN.md` 6.1.

### 6.1 Predictions, registered before the run

1. Over nine tenths of G3's cases are faster on both CPUs. The misses are strings with few distinct
   values that the query wants whole, and filters that drop nothing.
2. On the taxi files Varka gains less than on our Snappy ones: with Zstd most of the time is the
   native decompressor's, which both use.
3. DuckDB is faster than Varka on R1 and R2 with one thread, and by more with four.
4. The spread of three jobs on one kind of CPU is under 10%.

## 7. Risks

- **A comparison that is unfair without our knowing.** Settings, versions and queries are printed;
  each engine has its newest release; the script is public and its command is in the post.
- **A goal that is missed.** Then the post says so; the list of 3.1 is made for that.
- **The files vanish or change.** The hash says so. The run then takes the new ones, all six jobs
  again. If they are gone for good, the tables of 853 are left, and G7's words are the owner's to
  change.
- **The numbers age.** The post names commit, date and versions.

## 8. Sequencing

| part | what | lines | waits for | side by side with |
| :--- | :--- | ---: | :--- | :--- |
| 868a | the cases of G3, a first look | 480 | 855d, 861a | all of 856 to 867 |
| 868a's verdict | the class again, results only | 60 | 855 to 863, 865, 866 settled | 864, 867 |
| 868b | stock Spark, real files, engines | 460 | 868a's verdict, 867e | 867c |
| 868c | the list, the decision, the post, the close | 980 | 868b, 864, all of 867 | nothing |

A loss that the first look finds is cheap to mend. The verdict counts only on the finished build.

### 8.1 Part 868a

**Title:** `[VARKA-868] Judge every flat Parquet benchmark of Spark with both readers`
**Branch:** `varka-868a-parquet-goal`, from `master` after 855d and 861a merged
**Size:** about 480 counted lines: 330 of benchmark, 150 of tests.

1. The cases, with test 1 first: it lists what is missing. Then tests 2 and 3.
2. A first run on the 7763; its losses go to the lead. Merge.
3. **The verdict**, after the last of 855 to 866: a second branch, `varka-868a-parquet-verdict`,
   title `[VARKA-868] Record the verdict on every flat Parquet benchmark`: all dispatches again, the
   results and section 9, no code.

### 8.2 Part 868b

**Title:** `[VARKA-868] Time stock Spark, Varka and four engines on real Parquet files`
**Branch:** `varka-868b-parquet-comparison`, from `master` after 868a's verdict and 867e merged
**Size:** about 460 counted lines: 220 of Python, 170 of Java, 70 of workflow and data list.

1. The stock arm with tests 4 and 5; `VarkaTlcFiles` with test 6.
2. The list of files: fetch each, write size and hash, and the date.
3. Six dispatches, the table with four threads, the results, section 9.

### 8.3 Part 868c

**Title:** `[VARKA-868] Write the post on reading and writing Parquet`
**Branch:** `varka-868c-parquet-post`, from `master` after 868b, 864 and 867 merged
**Size:** about 900 counted lines for the post, one pull request even if it is more: a post is not
split. The close is a second one, `[VARKA-868] Close milestone 12`, `varka-868c-close`, about 80.

1. The list of 3.6. Its "no" lines go to the lead before a word of the post is written.
2. The two decisions of 3.4, prepared for the owner.
3. The figures, then the text around them; `python3 dev/varka_post_page.py
   sql/varka/plans/m12/POST.md --out target/post`; test 7.
4. The rendered page goes to the owner. **Publishing it, and any word about it elsewhere, is the
   owner's step.**
5. After that: 3.7, steps 1 to 6; the tag's text and command go to the owner.

## 9. Outcome

Not started.
