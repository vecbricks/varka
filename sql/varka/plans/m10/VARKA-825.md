# VARKA-825: The results and the post

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. `J` is as in
`VARKA-813.md`, whose section 3.4 has the ladder and 3.5 the benchmark used here.

## 1. Where this came from

Goals G2 and G7 of `m10/PLAN.md`: the six target queries, whole in Varka, with committed times on
the EPYC 7763 and none slower than Spark; what a user has to know for an aggregate to fuse; and a
post on the six queries. By then rows 817 to 820 have timed the queries one by one, each on the
master of its own day. This row times all six on one commit, writes the documentation, and then the
post.

The owner's decisions that bind it (`m10/PLAN.md` 1): number 6, every published number says that it
is on cached data, in its headline, with the time to load the cache apart, and Varka and Spark run
on the same Arrow cache; number 7, the data is "derived from TPC-H" and no TPC result is claimed.

## 2. The admission check, done

1. **The benchmark exists by plan** and needs one check more:
   `J/benchmark/VarkaTargetQueriesBenchmark` times each query on both sessions and writes, as notes,
   the rows, the bytes in memory and the time to load each table (`VARKA-813.md` 3.5). Spark's arm
   is **this build with Varka off**, over the Arrow cache. **It cannot tell a whole query from a
   part of one.** It notes `fusion(plan)`, which reads the plan and no batch, and which has no class
   for an aggregate query: Spark's final aggregate, above Varka's, is work on rows
   (`VarkaSqlBenchmarkBase.java:506-523`). Section 3.1 adds the check.
2. **A run names its files by the CPU it drew.** With `expected-cpu` blank `benchmark.yml` runs on
   any CPU; `dev/varka_bench_sections.py place` puts the result beside the others under that CPU's
   class (`sql/varka/.agents/measurements.md`). Three classes with 512-bit vectors have been drawn
   so far: `ls sql/core/benchmarks | grep -E 'epyc9v45|xeon8370c|xeon8573c'`. A draw cannot be
   ordered.
3. **What the documentation says today** will be wrong in five places, besides what the rows before
   this one change: the opening of "What fuses, by type" (`docs/sql-varka.md:266-273`), which calls
   an aggregate and a `STRING` out of scope; "Execution integration" (:2765-2862), whose paragraph
   at :2815 row 815 D rewrites; the benchmark notes (:3157-3160), which give `COUNT(*)` as a loss;
   "Limitations" (:3186-3232), which names thirteen types and puts `STRING` out; and the README's
   table (`README.md:466`), with the paragraphs at :161 and :255 on `COUNT(*)`.
4. **The form of a post is settled.** Its source is Markdown under the milestone's folder, its
   figures come from scripts in `sql/varka/plans/figures/` built on `rough.py`, and
   `dev/varka_post_page.py` renders the page. The owner's rules for posts are listed in
   `m8/VARKA-355.md` 1. The posts of milestone 8 have 1,360 to 2,600 words.
5. **No draft exists**: `ls sql/varka/plans/m10 | grep POST` finds nothing.

## 3. The design

### 3.1 The runs (part A)

Part A's pull request is opened first, as a draft on the newest `master` with the check below and
the table's headings, so that its main code is that commit of `master`. It is `<n>` here:

```
gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
  -f class=VarkaTargetQueriesBenchmark -f generate-tpcds=false -f expected-cpu="AMD EPYC 7763"
```

and again with `-f extra-java-options=-XX:MaxVectorSize=16`. Then the 512-bit run: the first command
with no `expected-cpu`, **one at a time, at most six dispatches**, over two days or more. The first
that lands on a CPU of item 2 of section 2 ends it. A run that drew another CPU is kept as that
class's file and is not quoted. If none of the six draws one, the 512-bit numbers are "not
measured", in the results and in the post, and nothing waits for them.

**The check, before the runs.** `VarkaSqlBenchmarkBase` gets `public static void
requireWholeAggregate(SparkSession varka, String title, String query)`, beside `requireKernel`
(:708). The benchmark calls it for each of the six whole queries, before it is timed. It fails the
run, with the plan's tree, unless all of these hold:

1. `operators(plan)` has a `VarkaAggregateExec`.
2. Every `BaseAggregateExec` among them has a `VarkaAggregateExec` below it, and none has an
   aggregate expression in the mode `Partial` or `Complete`. The rule names modes and not the
   exchange, because over one partition there is no exchange between the two (`VARKA-815.md` 3.8).
3. No operator below a `VarkaAggregateExec` is one that `computesOnRows`: no filter was left to
   Spark.
4. `kernelRun(varka, query)`, which runs the query once, `ranAsKernel()`: at least one kernel batch,
   and none handed to another path by the four counters of `VarkaSizeLadder.FALLBACK_METRICS`.

It then writes a note, the title and `run.counts()`, so the results file shows each node's kernel
batches and fallbacks. With `varka.baseline.fuseCheck` false (:273) it notes the failure and goes
on.

**The table**, in section 9 and in `sql/varka/plans/m10/results/VARKA-825-six-queries.md`: a line a
query with, for each CPU, Spark's ms, Varka's ms and the ratio, by best times; under it the rows,
the bytes and the seconds to load each table; the commit and the run of each file. It is written by
hand from the files and `dev/varka_quote_check.py` holds it to them.

**What is read from it, in order:**

1. *A query slower than Spark at 256 bits on the 7763.* G2 fails. It goes to the lead with the
   ladder of `VARKA-813.md` 3.4 and the largest step named; part C waits for what the lead says.
2. *q6 or q1 under the owner's target* (the dated note in `m10/PLAN.md` 1.1 or in row 813's
   section 9). The same, and the owner decides: more work, or another target. The numbers are
   committed either way.
3. *A run that `requireWholeAggregate` failed*: a batch fell back, or Spark kept an aggregate or a
   filter. No time of it is a result; find the change that did it.
4. *A query slower than its own row's run by over 10%* (817 E, 818 E, 819 F, 820 D have the files):
   run the pair of `sql/varka/skills/benchmarking.md`, "Start here", point 4, against the commit of
   that run before the table is written.

### 3.2 The documentation (part B)

A new section in `docs/sql-varka.md`, **"What an aggregate needs to fuse"**, after "Execution
integration", at most 90 lines, in this order. Each line is checked against the code on the day it
is written, by the source in the right column:

| what it says | read from |
| :--- | :--- |
| the input: cached, with the Arrow serializer, and how to set it | the doc's own "Configuration" |
| the filter: all of it fuses, or the aggregate is Spark's | `VARKA-815.md` 3.7; a test's name |
| the functions and the types, by a link to the generated block | `aggregates.tsv` |
| all or nothing: one function with no kernel leaves the whole aggregate | `VARKA-815.md` 3.6 |
| the keys, floats and strings among them; the default collation only | rows 819 to 821 |
| `DISTINCT`, `min` of a string, streaming, session windows: Spark's | `m10/PLAN.md` 1.2 |
| the final aggregate stays Spark's, so `EXPLAIN` still shows one | `VARKA-815.md` 3.8 |
| memory: what is charged, and what happens when Spark refuses it | `VARKA-819.md` 3.4, 3.5 |
| a grouping whose rows mostly open new groups is passed through in part, for functions whose sums may be split; the others stay in the table | `VARKA-819.md` 3.6, and the rules' results in its section 9 |
| *only if 819's part G is merged:* past the cache the rows themselves are kept in memory until the end | `VARKA-819.md` 3.9 |
| how to see why one did not fuse: `EXPLAIN FORMATTED`, `Varka: left to Spark` | 815 D |
| a `DOUBLE` sum has Spark's order and bits; a refused memory can change the last bits | 2.3 |
| a `DECIMAL` sum that leaves 38 digits and returns: the compiled stage's answer | `VARKA-817.md` |

It ends with one example, q6 over a cached table, with its `EXPLAIN FORMATTED` output pasted from a
run of `bin/spark-sql`. Then the five places of item 3 of section 2, and the README's row for the
six queries, each number from part A's files with "on cached data" in the same line.

**A test holds the example.** `ST/VarkaRunbookSuite.scala` is the suite of the documentation's
commands; one test is added there: the example's query, over a small cached table, plans a
`VarkaAggregateExec`, and with one `skewness(x)` added it does not, and `EXPLAIN FORMATTED` holds
the words the section quotes.

### 3.3 The post (part C)

`sql/varka/plans/m10/POST_GROUP_BY.md`. **The question:** can a whole aggregation query, and not
only its filter, run in SIMD code with Spark's answer to the last bit? **The reader:** engineers who
use Spark or build engines.

**The title says "on cached data"**: working title "Whole GROUP BY queries in SIMD, on cached data,
with Spark's bits". The first paragraph gives one query's two times and says in the same paragraph
that both read the same Arrow cache and what loading it took.

**The opening** is a measured surprise from part A's files, chosen then. Three candidates: how far
q1 and q6 stand apart, though both are sums of decimals; the pi query of milestone 8, 606 ms in
Spark, 736 with its filter alone in SIMD and 60 with its count too
(`VarkaCountBenchmark-jdk25-runner-epyc7763-fused-count-results.txt`); or a query whose gain is
smallest, with its reason.

**The outline**, one idea a section, 1,200 to 1,800 words in all:

1. The opening, and "In short" in a box. Figure 1: the six queries, Spark and Varka, in ms, one
   panel a CPU, and the time to load drawn apart.
2. *Why the filter alone is not enough.* Rows handed to Spark's aggregate cost more than the filter
   saved. Figure 2: the path of a batch, before and after, a drawing.
3. *Where the time goes now.* Figure 3: the ladder of q6 and of q1, Spark beside Varka.
4. *Spark's answer to the last bit.* A sum that overflows in the middle must raise at the right row,
   a sum of doubles keeps the row order. One proof named and linked. Figure 4: the bound over a
   batch, a drawing.
5. *How many groups?* What happens at ten rows a group and at one. Figure 5: 1, 2, 10, 100 and 1,000
   rows a group and the Zipf set, from the node's arm of `VarkaKeyTableBenchmark`'s file (819 E), a
   loss shown as a loss. Arms that were dropped are not in the figure.
6. *What stays Spark's*, in a few sentences.
7. *How these were measured*: the CPUs, the commit, the generators, "derived from TPC-H, not a TPC
   result", Spark being this build with Varka off, the links.

**Which CPU leads.** If part A has a 512-bit file, the text leads with it and the 7763 stands beside
it in Figure 1, as the owner chose for milestone 8's haversine post (`m8/VARKA-782.md` 9, 20
December 2026). If not, the 7763 leads. The owner agreed on 30 December 2026.

**Rules for the text:** no task ids, row or pull request numbers above section 7; every word that a
Spark user may not know is explained in a clause where it first stands (kernel, partial aggregate,
Arrow cache); round numbers in prose; no recipe for running it, a link to the README instead; no
number of another engine or paper from `READING_GROUPING.md`, since each has its own machine.

### 3.4 What is deliberately unchanged

Every kernel, node and default. A slow query found here is a new row, not a change in this one. The
close of the milestone, its tag and its changelog are the closing row's.

## 4. Files

| file | what | part |
|---|---|---|
| `J/benchmark/VarkaSqlBenchmarkBase.java` | the check of 3.1 | A |
| `J/benchmark/VarkaTargetQueriesBenchmark.java` | its calls | A |
| `ST/VarkaWholeAggregateCheckSuite.scala` | new: the check's test | A |
| `sql/core/benchmarks/VarkaTargetQueriesBenchmark-jdk25-runner-*` | the runs | A |
| `sql/varka/plans/m10/results/VARKA-825-six-queries.md` | the table of 3.1 | A |
| `docs/sql-varka.md`, `README.md` | 3.2 | B |
| `ST/VarkaRunbookSuite.scala` | the example | B |
| `sql/varka/plans/m10/POST_GROUP_BY.md` | the post | C |
| `sql/varka/plans/figures/fig<n>-*.py`, `figures/svg/` | five figures | C |

`ST` is as in `VARKA-815.md`. **The figures' numbers:** fig94 is the highest today; take the next
free ones when part C starts (`ls sql/varka/plans/figures | grep -oE 'fig[0-9]+' | sort -V | tail
-1`), since other posts take some before it.

## 5. Tests, and what each is for

- `dev/varka_quote_check.py` over the table, the documentation, the README and the post: every
  number with a decimal traces to a committed file.
- `the check of a whole aggregate can fail` (A, `ST/VarkaWholeAggregateCheckSuite.scala`, in the
  package of the evaluator, whose hooks are not public): `requireWholeAggregate` passes for the six
  queries over 813's small tables. It throws for q6 with `spark.sql.codegen.varka.aggregate.enabled`
  false, for q6 with `skewness(l_quantity)` added, and for q6 with one batch sent to the fallback by
  `setFallbackForTesting`, whose message has the count.
- `the documented aggregate fuses, and the documented one does not` (3.2): fails when a later change
  makes the section false.
- Each figure's script reads its numbers from the committed file and asserts the row and column
  titles it reads, so that a changed file stops it. A second run changes no SVG.
- `sed '/^## How these were measured/,$d' sql/varka/plans/m10/POST_GROUP_BY.md | grep -nE
  'VARKA-|#[0-9]{3,}|row [0-9]+|milestone'` finds nothing.
- `grep -c 'cached data' sql/varka/plans/m10/POST_GROUP_BY.md` is at least 2, and `head -1` of the
  file has it.
- `dev/varka_post_page.py sql/varka/plans/m10/POST_GROUP_BY.md --out target/post` renders with the
  five figures inside.

## 6. The measurement

3.1 is the measurement. The control is Spark's arm: against row 813's file on the same CPU it should
not move by more than 10%, since nothing of Spark's changed. If it does, the machine or an upstream
sync did it: line up every stored run of the class before anything is quoted
(`sql/varka/skills/benchmarking.md`, "Start here", point 5).

### 6.1 Predictions, registered before the run

1. All six queries are faster than Spark at 256 bits. Each row before this one has shown its own.
2. q6 gains the most and T2 the least of the six: q6 has no key, and T2's average of a `DOUBLE` is a
   chain of additions.
3. Loading the cache takes longer than any one query on it, in Spark's arm too.
4. A 512-bit CPU is drawn within the six dispatches.

## 7. Risks

1. *A cached-data number is read as a claim on files.* The title, the first paragraph and Figure 1
   say it, and section 7 of the post says that no file was read.
2. *A comparison with another cache is asked for.* Spark's default cache is not Arrow, and a reader
   may ask whether Spark is faster there. Decision 6 fixes the comparison, so the post says in one
   sentence that Spark's own cache format was not timed. The owner agreed on 30 December 2026.
3. *A row lands after part A and moves a number.* The post quotes one commit and names it. The runs
   are repeated only if a query's time moves by more than 10%.
4. *The post reads as a specification.* The owner has rejected posts for that. The page goes to the
   owner before the pull request.

## 8. Sequencing

**A and B may run side by side**, but for the README's row and the benchmark notes, which B writes
last, from A's files. **C waits for A and B.** What the row waits for as a whole: 817 E, 818 E, 819
F and 820 D, which are the last parts of the four queries' rows. Row 821 is not needed: the six
queries have no key over 16 bytes. Row 823, if its part B is being built, comes first only if it is
already open: it moves no number of the six. **Parts 818 F and G and 819 G are not waited for**
either. 818 F may move q1, which has eight aggregates: if it is merged before the runs of 3.1 they
include it, and if after, the post's numbers stand and the docs take the new ones.

### 8.1 Part A: the six queries on one commit

**Title:** `[VARKA-825] Time the six queries whole on one commit`
**Branch:** `varka-825a-six-queries` from `master` after 817e, 818e, 819f, 820d merged
**Size:** about 200 counted lines and the results files. The dispatches are the lead's if the
builder may not dispatch; then the builder ends with the commands.

1. Premise: `sql/varka/plans/m10/results/VARKA-813-queries.txt` has all six queries whole. If not,
   stop and tell the lead which is not.
2. `requireWholeAggregate`, its calls and its test: `build/sbt 'sql/testOnly
   *VarkaWholeAggregateCheckSuite'`.
3. The draft pull request, then the runs in the order of 3.1. Download each run's results into the
   branch and let `dev/varka_bench_sections.py place` name them, as
   `sql/varka/.agents/measurements.md` says.
4. The table, then the four readings of 3.1, each with its answer in section 9.

### 8.2 Part B: what an aggregate needs to fuse

**Title:** `[VARKA-825] Say in the docs what an aggregate needs to fuse`
**Branch:** `varka-825b-aggregate-docs` from `master` after 819e, 820c merged
**Size:** about 260 counted lines: 170 of documentation, 90 of the test.

1. The section of 3.2, line by line with its source open; then the test, `build/sbt 'sql/testOnly
   *VarkaRunbookSuite'`.
2. The five places of item 3 of section 2. `python3 dev/varka_census.py --check` and
   `dev/varka_aggregate_census.py --check`, since both own a generated block in that file.
3. After part A is merged: the README's row and the notes at :3157.

### 8.3 Part C: the post

**Title:** `[VARKA-825] Post: whole GROUP BY queries in SIMD, on cached data`
**Branch:** `varka-825c-post` from `master` after 825a, 825b merged
**Size:** about 1,100 counted lines: 220 of text and five scripts. The post, its figures and this
plan's outcome are one pull request over the cap, by the owner's decision of 9 November 2026
(`m8/VARKA-355.md` 1). **Who:** a strong model drafts it (`m10/PLAN.md` 4), not the builder of A
and B.

1. Read `m8/POST_HAVERSINE.md` for the form and `m8/VARKA-355.md` 1 for the rules. Choose the
   opening; write its source file into section 9.
2. The five figures, outlines and no fill, on `rough.py`.
3. The text; section 5's checks; the page.
4. The page goes to the owner through the lead, **before** the pull request. "Reviewed", in the
   row's own words, is the owner's answer.
5. The pull request with the owner's edits. Run `dev/varka_push_check.py` **without a skip first**.
   `VARKA_PUSH_CHECK_SKIP=R4` also drops the pre-commit rules, the plan lint, the quote check and
   the census check (`dev/varka_push_check.py:49-50`, :551-573), so push with it only once the size
   cap is the only R4 finding, and after any later edit run it without the skip again.

**Publishing is not a step of a builder.** It is the owner's word, and the lead does it by step 8 of
`m8/VARKA-355.md` 7 with this post's names.

## 9. Outcome

Not started.
