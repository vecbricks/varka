# VARKA-680: Never slower than Spark, a gate at each width

*Written on 29 December 2026 on master `7851da5fbac`. No JVM was run for this plan: every time in
section 2 is an estimate, marked as one, and the first dispatched run replaces it.*

## 1. Where this came from

Row 680 (`rows/680.md`), goal G7 and items 10 and 11 of `PLAN.md` 1.2, from the catalogue's item
120. That a fused shape is not slower than Spark's row path is a rule reviewers keep by hand. The
case that started the row, `(d < d2) AND (l < l2)` at 0.8X at 128 bits, was found because it
happened to be another benchmark's control.

**The coverage table alone would not have found that case.** `coverage.json` has no row that joins
an `int` and a `long` comparison of two columns; the nearest are `b AND d < d2` and
`b AND l < l2`. The benchmark therefore also times a short list of its own compositions (3.2),
and that condition is the first of them.

## 2. What a full pass costs

**The rows.** The table holds 1123 rows, 733 projections and 390 predicates, no two alike. The
time zone stack adds 14. Each is timed at two widths.

**One row.** The house protocol (`.timed()`: two arms, each 2 s of warm-up and at least 2 s of
runs) takes 8 to 9 s a row, about 3 hours a width. This gate asks a coarser question, on which
side of 1.0X a row is, so it spends less on every row and more on the doubtful ones: about 1 s of
warm-up and 1 s of timed runs an arm, near 4.5 s a row with planning (estimate).

| step | a width | both widths |
|---|---:|---:|
| screen all rows, one JVM | 85 min | 170 min |
| screen, over 8 shards | 11 min | 21 min |
| start, cached tables, repeats of doubtful rows, a shard | | 15 to 20 min |
| **one shard, whole** | | **about 40 min** |

**The slots.** vecbricks has 20 slots. The fuzz run (02:00 UTC) and the tier split (03:00, four
jobs at once) are daily; the sweeps take Saturday and the two matrices Sunday. GitHub starts them
hours late, so an hour that is free on paper is not. Default: weekdays only, at most 8 of this
workflow's jobs at once, which leaves 12 slots.

**The machine is the real limit.** The row asks for the EPYC 7763, and a job cannot choose its CPU.
In eight of the nightly runs' logs of December, 9 of 45 x86 jobs drew one: one in five. A shard
that must run on a 7763 needs five draws on average. A draw that misses costs about a minute if
the CPU is read before anything is downloaded. With 8 tries, a shard is read on 83% of nights
(1 - 0.8^8), so on most nights some shard is not read, and the design must not call that a pass.

## 3. The design

Java measures and classifies; one Python tool holds every rule of the verdict, so that a rule is
tested without a JVM and changed without a build.

### 3.1 The measurement

`VarkaNeverSlowerBenchmark` (sql/core, tests) reads the `expressions` of `coverage.json` and times
each as `VarkaCoverageDifferentialSuite` queries it: a predicate as `SELECT d, d2, i FROM t WHERE
<e>`, a projection as `SELECT <e> AS v FROM t`. Its two sessions are the Arrow-cached ones of the
baselines, Varka on and off, on one core.

- **Each arm is planned once**, and `queryExecution.toRdd().count()` is timed over and over. The
  plan whose nodes are read is then the plan that is timed. The arms take turns, so a slow spell
  of the machine falls on both.
- **A table of its own**, 1 million rows from `range` and hashes, one value in ten null. The
  differential suite's ten rows hold extremes, on which many rows raise. Its 55 columns take about
  600 MB, held once a session, and a run fails if a part of it is spilled to disk.
- **Three sets of values.** `wide` holds ordinary signed values. A row that raises there, or whose
  kernel hands a batch back, is tried on `narrow`: small values above zero, which the domains of
  `make_date`, `time_from_seconds`, `bit_get` and the narrowing casts need. A row whose kernel
  handed batches back on `wide` says so in its line, and the report names it: its verdict holds
  for small values only. Six casts that neither serves are tried on `tiny` (part 680e): times in the first 127
  seconds of the day, and no day but the first of 1970. They are `t` to `TINYINT` and
  `SMALLINT`, `ts` to `INT` and `SMALLINT`, which raise on the other two, and `ts` to `DOUBLE` and
  `FLOAT`, whose kernel below AVX-512 hands back a batch with a value past the year 2041. No other
  row is tried there, so that a kernel which begins to hand back ordinary days still fails.
- **What ran is recorded**: the plan's `Fusion` class and the nodes' batch counts. A time says
  nothing about a kernel that served no batch.

A filter whose kernel holds null tests alone is judged like the rest: item 119's case, at 0.8X, is
one.

One line a row and consumer, tab separated: `row`, the condition or entry, consumer, kind, family, status, class, values,
the kernel's and other batches, then the best and the median nanoseconds of the row path and of Varka.

| status | what it means | the gate |
|---|---|---|
| `kernel` | the plan has a Varka node, whatever its class, and kernels took every batch | judged |
| `declined` | the plan has no Varka node | counted: both arms run rows |
| `fallback` | a kernel is planned and hands batches back on the last set tried | not measured |
| `error` | the row raises on the last set tried | not measured |

### 3.2 The compositions beside the table

A committed list, `sql/varka/ci/never-slower-compositions.tsv`, read by the class and by the tool
like coverage rows, family `composition`. It starts with `(d < d2) AND (l < l2)`. A case found slow by chance is added here; the list is not a search.

### 3.3 The verdict

`dev/varka_never_slower.py` reads the lines of one width. One JVM's **reading** of a row is the
larger of its best and its median ratio, row path over Varka, so a row is slow only by both.

1. The screen gives each row one reading. A row under **1.30** is a suspect. The margin is wide
   because a kernel's speed can differ between JVMs by more than a tenth.
2. Suspects are timed in **two more** JVMs on the same machine.
3. The **band** is the spread of a row's readings, largest less smallest, and at least **0.03**.
   A row is slow when its median reading plus the band is under 1.0X.
4. A slow row that is not listed fails the gate. A listed row fails when its median plus the band
   is under its listed ratio.
5. A median under 1.0X within the band is reported as unsettled and passes.
6. A row with fewer than three readings that is under 1.30 fails as not repeated: a job that lost
   its reruns must not pass.
7. `fallback` and `error` rows fail unless listed with the ratio `-`.
8. A row no shard read is named as unread and does not fail. Its last reading is in an older run.
9. **Slow by its median** (part 680e). A kernel that C2 compiles late has a fast best run and a slow
   median, and rule 3 hides it. So a row also fails when the middle one of its JVMs' median ratios,
   taken alone, is under **0.5**, whatever its best. One JVM whose median ratio is under 1 makes the
   row a suspect, and rule 6 holds for it. A line of the list holds the two ratios apart,
   `0.60/0.45`, or `1/0.04` for a row whose best run wins, and covers a slow median only by the
   second: else a line for a late compile would excuse a kernel that is slow once compiled.

**The list** is `sql/varka/ci/never-slower.tsv`: width, consumer, ratio, owner (`VARKA-<n>`), the row's SQL,
and a note. An entry whose SQL is in neither the table nor the compositions fails, and so does one
with no owner. G7 wants no temporal row on the list: each is to be made faster or declined. The
tool counts those that are, and the row closes at a count of zero; until then an entry keeps the
gate able to fail on a new loser. A row is temporal when it reads a column of a date, time,
timestamp or interval type, casts to one, or its family's name says so (`Calendar fields` holds
`make_date` over three numbers).

### 3.4 The plant

`-Dvarka.neverSlower.plant=<sql>` swaps the arms of one row, so a row at 4X reads as 0.25X. The
workflow takes it as an input and gives it to all three JVMs, since repeats at 4X would outvote
the first. A run with it must fail naming that row, and the report looks for the row itself among
the slow ones, so that another slow row does not pass for it. The self-tests of both tools hold
the same case over fixture lines.

### 3.5 The workflow

`varka-never-slower.yml`: one job builds and packs the class path as the tier split's does, then 8
shards run it, each `row k mod 8`, and the last jobs give the verdict and call
`report-scheduled-failure`. The steps' logic is in `dev/varka_never_slower_ci.py`, which has a
self-test.

**A shard's tries.** `varka-never-slower-shard.yml` holds one shard as a chain of 8 jobs. A try
reads its CPU before Java or the class path is there. On a 7763 it runs both widths and their
repeats and uploads its lines; on any other CPU it ends green, and the next try starts at once on
a new runner. So the waves are each shard's own. One wave for all eight shards would wait for the
40 minutes of each shard that had drawn a 7763, up to 8 times over.

**One place holds the CPU**: `WANTED_CPU` in `dev/varka_never_slower_ci.py`. The dispatch input
`cpu` replaces it for one run, and `any` measures on whatever comes. For answer (b) of section 4
set it to `any`: a CPU's files are already judged apart from another's, and the vector width is
always set by `-XX:MaxVectorSize`, also where the machine's own is wider. What (b) would still need
is a CPU column in `never-slower.tsv`, which until then speaks for the 7763 alone.

**The JVM** has a heap of 8 GB, fixed, of the runner's 16. It takes the test options of the sbt
build, less three that slow the timed code: assertions, `spark.memory.debugFill` and the test
classes' logging of each query to a file.

**What fails the run**, beside a verdict:

- a JVM that exits with an error, runs past 45 minutes, or writes other rows than it was given. The
  lines of such a JVM are kept, and not judged;
- a shard with a try that left no record, or that drew its CPU and did not finish.

A shard that drew no 7763 in 8 tries is named and does not fail. If none did, the run is green, its
summary says NOT MEASURED, and it carries a warning. A run with a plant fails then, since it proved
nothing.

**The time**: 19:37 UTC, Monday to Friday. GitHub starts this repository's schedules five to eight
hours late (18 to 29 December: the fuzz of 02:00 between 07:15 and 09:05, the tier split of 03:00
between 08:59 and 11:05), so the hours that matter are the real ones. This run falls between 19:37
and about 06:00, clear of both and of Saturday's sweeps.

## 4. Choices, each with its default

| choice | default | why |
|---|---|---|
| consumer | `count` of the rows (`toRdd`), and `max` of each column (row 872) | under the first Spark writes a row too; under the second its generated code reads the value, and a loss shows that the first hides |
| nulls | one in ten only | null-free doubles the cost; a second null pattern can come later |
| suspect line | 1.30 | see 3.3; the first run says how many rows that is |
| smallest band | 0.03 | under it a repeat says nothing |
| nights | Monday to Friday, 19:37 UTC | the weekend's slots are the sweeps' and the matrices'; the hour is in 3.5 |
| unread rows | named, not failed | the CPU draw is not the change's fault |

**Owner's decision.** What to do when the draw is not a 7763. (a) End the job at once and try
again in the next wave: *recommended*, and what the row's text asks for; it is what is built, and
3.5 says where to change it. (b) Measure on whatever
came and keep a list a CPU: every shard is read every night, but there are six x86 models in the
pool, two widths each, and up to twelve lists to own.
**Answered on 30 December 2026: (a).**

## 5. Parts, stacked

| part | what | size |
|---|---|---|
| `varka-680-plan` | this file and the row | small |
| 680a, `varka-680a-verdict` | the tool, its self-test, both lists, the wiring | 500 lines |
| 680b, `varka-680b-benchmark` | the class and its queries suite | 700 lines |
| 680c, `varka-680c-nightly` | the two workflow files, their script and its self-test | 800 lines |
| 680d | a run with the plant and one without, the list's entries, both widths' committed results; a row each for what the list holds | results |

## 6. Tests

- The tool's self-test: a slow row not listed; one listed at its ratio; one fallen below it; a
  stale entry; an entry with no owner; the count of temporal rows; a row not repeated; an unsettled
  row; a row not measured; the planted row.
- `VarkaNeverSlowerQueriesSuite`: each table has every column of `coverage.json` at its type,
  every row of the table plans on them, the six casts of `tiny` run as kernels there, and so does every composition of 3.2.
- The self-test of `dev/varka_never_slower_ci.py`, with a function in the JVM's place: a good night,
  a slow row and its repeats, the plant and a plant not found, a JVM that died, one that ended
  early and said nothing, a shard that never drew its CPU, one that was lost, and two CPUs.
- The live plant of 680d, which alone shows that the workflow fails. GitHub dispatches a workflow
  only once its file is on the default branch, so that run follows the merge.

### 6.1 Predictions, registered before the first run

1. A shard takes under 60 minutes on a 7763, both widths and the repeats. (Under `count` alone:
   shard 0 took 30 at 256 bits, and a second consumer doubles it.)
2. Under 15% of the rows are suspects at 256 bits, and more at 128.
3. The slow rows at 128 bits are mostly predicates over long lanes.
4. Under 5% of the rows are `fallback` or `error` on both sets of values.

## 7. Risks

1. **The fixed cost of a query hides the ratio.** On 1 million rows a fast kernel takes a few
   milliseconds, near the cost of starting a job, which pulls a ratio toward 1.0X. That can hide
   how much a row wins or loses, not which side it is on. The class times `SELECT 1` as a
   floor, and the tool names the rows whose Varka arm is under twice the floor.
2. **Eight tries are not enough.** Then a row's last reading grows old. The report counts unread
   rows, so it shows; decision (b) is the way out.
3. **A slow row passes as unsettled for ever** because its speed differs between JVMs. The report
   names unsettled rows each night, and more repeats settle one by hand.
4. **`numVarkaBatches` counts a node's batches, not an entry's.** A row fused in part is judged
   with its row work included, which is what a user gets.
5. **The pool loses its 7763s.** Then every night is green and not measured. The warning is all
   that says so; decision (b) is the way out here too.
6. **The list is empty until the first full run is read**, so each slow row fails the nights before
   that, and the failures gather in one issue.

## 8. What stays as it is

The gate fixes no slow row: each gets its own row (`PLAN.md` 2.11). The laptop's widths stay with
item 120. `VarkaCoverageRows` and the differential suite are not touched, since the time zone
stack changes them; the class reads the JSON itself, and joining the readers is left for after it.

## 9. Outcome

680c is built on `varka-680c-nightly`: the workflow, never run. No run has been made.

*31 December 2026:* 680a to 680c are merged and the gate has run twice, by hand (52997580073 and
53004317245, both on an EPYC 9V45). Each read one shard of eight and called about 40 of
its 112 projections slower than Spark's row path, nearly all for one cause, the handover of a kernel's columns as rows. `VARKA-680-ROWS.md` holds that
study and the fix: row 871 is its part R1, row 872 its parts R2 and R3.

### 9.1 `atan2(x, x2)`: a fast best run over a slow median (680e)

*1 January 2027.* The first two full runs on the EPYC 7763 (53061248870 and 53065351990) read
`atan2(x, x2)` under `count` at 256 bits at 1860 to 2010 ns a row by the median, in all six JVMs,
against Spark's 81 to 105. Its best run took 64 to 71 ns in five of them, so it passed. It is the one
row that rule 9 adds to either run, and it adds none at 128 bits.

**What the samples show.** They read as a kernel that is compiled late. A JVM times seven runs of a row this slow,
after one run that plans it and one that warms it up. The middle one of the seven is slow and the
fastest is not, so one to three of them were fast. In the sixth JVM none was, in nine runs. `max` is
timed next and is fast at once, by its best and its median. Both consumers run one kernel class, since
the cache's key is the kernel's structure (`VarkaShapeKey`), so `max` starts on what `count` left
compiled. The loss is thus in the kernel's first runs, for 11 seconds or more on this machine and 17
or more in the sixth JVM, and is not `count`'s own.

**What it is not.** No vector operation of it lacks a machine form at 256 bits (`width_audit.json`),
its loop is not past HotSpot's limit on a method's size, which is never compiled at all, and it is in
no lasting cycle of deoptimization, since `max` stays fast.

**What the boxing study adds.** Its run of this port with nulls, on a laptop at 512 bits, reads the
same way (`results/VARKA-680-atan2-settle-laptop.txt`): slow for 16.4 seconds, then fast. The masked
loop is 4401 bytes, twice the loop without nulls (2217). C2 began a first compile of it, entered in
the loop, at 1039 ms. It began the one that stayed only at 18887 ms and had it in place at 19052: a
short compile that starts late, and not a long one. It refused no compile of the loop and threw none
away. In between it compiled the epilogue, which began at 4928 ms; the log does not say when that
ended, so the loop either waited behind it or was asked for late. This is another CPU, width and
driver, so it points at the cause and does not settle it.

**What is not known** is whether the gate's JVMs do the same, and why this kernel is later than the
others. `sinh`, whose masked loop is as long, settled in 8.7 seconds in that study and passes here,
and `pow(x, x2)`, whose tree is deeper, shows no gap either.

Two facts bear on it. The port became the default on benchmarks without nulls (row 750), which
time `loopDense0`, and the gate's columns hold nulls, so it runs `loopMasked0`. And the gate's
sessions switch the kernel warm-up off, which is on by default
(`spark.sql.codegen.varka.warmup.enabled`): with it a new kernel's batches take Spark's row path until
C2 is done, so a default session should not meet these times. No run has shown that for this row.

The row is not on the list, so it fails the gate until the cause is found.

**The run that decides** prints each compile of each kernel, its start and its time. The slice holds
32 rows of the table as of batch 6, `atan2(x, x2)` the twentieth; its index has to be read again on
the ref that is built.

    gh workflow run benchmark.yml -R vecbricks/varka --ref varka-batch6-1jan \
      -f class=VarkaNeverSlowerBenchmark -f expected-cpu="AMD EPYC 7763" -f generate-tpcds=false \
      -f extra-java-options="--add-modules=jdk.incubator.vector -XX:MaxVectorSize=32 -Dvarka.neverSlower.slice=33/48 -XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:+PrintCompilation2 -Xlog:deoptimization=debug"

| the log's lines for the kernel's `loopMasked0` | what it means | the fix to try |
|---|---|---|
| one tier-4 compile, started early, of ten seconds or more | the code is too much for C2 | a smaller form: `mathPortDispatch`, which leaves the special lanes to a call |
| a tier-4 compile that is skipped or fails, then another | C2 gives the first up | by the reason it prints |
| a compile, a deoptimization, another compile | a trap on the gate's data | by the trap's reason |
| a short compile that starts late, C2 idle before it | the kernel is called too seldom to be compiled | none in the kernel; the warm-up's case |
| the same, behind a long compile of another method | C2's queue is held, by the epilogue for one | a smaller epilogue, or the warm-up |
