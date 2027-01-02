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
hours late, so an hour that is free on paper is not. Default: weekdays only, at most 12 of this
workflow's jobs at once (8 until part 680f), which leaves 8 slots.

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
- **The kernel warm-up is on** (part 680f), as it is by default. A query's first run then takes the row
  path and starts its kernel's warm-up, so the class waits for that and plans the query again, until a
  run starts no warm-up. That plan is read and timed. A kernel that C2 has compiled and that still
  allocates is timed too, and its line ends with its bytes a row (9.3). A row tried on the next table is warmed anew. `-Dvarka.neverSlower.warmup=off` switches it
  off for a comparison, and the `run` line says `on` or `off` (9.2).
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
| `cold` | the warm-up reached its deadline, or the kernel failed in it, and nothing says that C2 is done with the kernel; nothing is timed | fails as not warmed |

### 3.2 The compositions beside the table

A committed list, `sql/varka/ci/never-slower-compositions.tsv`, read by the class and by the tool
like coverage rows, family `composition`. It starts with `(d < d2) AND (l < l2)`. A case found slow by chance is added here; the list is not a search.

A composition of form `columns` is a whole list of entries, `AS v1`, `AS v2` and on. Five stand there
since 1 January 2027, because every other row computes one column: a plain column, `d` or the decimal
`d9s4`, beside one computed, and two beside two. Such a projection merged its rows one at a time
(`VarkaColumnarToRowExec.mergeProjection`) until row 914 gave row 871's block writer the plain
columns too. The INT and date ones have a twin with every entry computed; the difference was the
merge's cost, and is now the plain column's. They cost at most about 1.5 minutes a shard, by the 11.6 s a row that the
longest JVM took (section 9), at both widths and with all repeats.

### 3.3 The verdict

`dev/varka_never_slower.py` reads the lines of one width. One JVM's **reading** of a row is the
larger of its best and its median ratio, row path over Varka, so a row is slow only by both.

1. The screen gives each row one reading. A row under **1.30** is a suspect. The margin is wide
   because a kernel's speed can differ between JVMs by more than a tenth.
2. Suspects are timed in **two more** JVMs on the same machine.
3. The **band** is the spread of a row's readings, largest less smallest, and at least **0.03**.
   A row is slow when its median reading plus the band is under 1.0X.
4. A slow row that is not listed fails the gate. A listed row fails when its median plus the band
   is under its listed ratio. That band is a tenth of the listed ratio at least, but for a listed
   ratio of 1, whose row wins by its best run (part 680h, 9.4).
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
10. **Not warmed** (part 680f). A row that any JVM found `cold` fails by that name, and no line of the
    list excuses it: in production such a kernel serves batches after its minute, compiled or not. It is
    not timed again, and a JVM that such rows push past its limit names them as it fails. A kernel that
    C2 has compiled and that still allocates is no such row (part 680g): its times are production's,
    so its ratio judges it and the list can hold it. The report names it with its bytes a row.
11. **Two kinds of run** (part 680f). Files with the warm-up on and off are refused together. The
    list's ratios are those of warmed runs, so a run with it off is judged without the list. Each
    table and report names its kind; one without the word is from before this part, and had it off.

**The list** is `sql/varka/ci/never-slower.tsv`: width, consumer, ratio, owner (`VARKA-<n>`), the row's SQL,
and a note. An entry whose SQL is in neither the table nor the compositions fails, and so does one
with no owner. At 256 bits G7 wants no temporal row on the list: each is to be made faster or declined, and
the row closes at a count of zero there. At 128 bits the list holds the known losses, temporal ones
too, which the owner keeps in Varka until milestone 10 (9.4). The tool counts the temporal lines of a
width. A listed row that needs its line no longer is named in the report and fails nothing. A row is temporal when it reads a column of a date, time,
timestamp or interval type, casts to one, or its family's name says so (`Calendar fields` holds
`make_date` over three numbers).

### 3.4 The plant

`-Dvarka.neverSlower.plant=<sql>` swaps the arms of one row, so a row at 4X reads as 0.25X. The
workflow takes it as an input and gives it to all three JVMs, since repeats at 4X would outvote
the first. A run with it must fail naming that row, and the report looks for the row itself among
the slow ones, so that another slow row does not pass for it. The self-tests of both tools hold
the same case over fixture lines.

### 3.5 The workflow

`varka-never-slower.yml`: one job builds and packs the class path as the tier split's does, then 12
shards (8 until part 680f) run it, each `row k mod 12`, and the last jobs give the verdict and call
`report-scheduled-failure`. The steps' logic is in `dev/varka_never_slower_ci.py`, which has a
self-test.

**A shard's tries.** `varka-never-slower-shard.yml` holds one shard as a chain of 8 jobs. A try
reads its CPU before Java or the class path is there. On a 7763 it runs both widths and their
repeats and uploads its lines; on any other CPU it ends green, and the next try starts at once on
a new runner. So the waves are each shard's own. One wave for all shards would wait for the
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
| an Arm arm | none | asked by row 713 once it read a loss on Arm: its three losses are all a split filter that keeps 90% of its rows, a shape that this gate does not time and that loses on x86 too, in single runs of its own benchmark (`VARKA-713.md` 9.2 and 9.3) |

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
| 680e, `varka-680e-gate-median` | rule 9, the table `tiny`, and the reading of `atan2` (9.1) | 400 lines |
| 680f, `varka-680f-gate-warm-up` | the kernel warm-up on, rules 10 and 11, twelve shards (9.2) | 600 lines |
| 680g, `varka-680g-cold-rows` | a warm-up ends when C2 is done with a kernel that still allocates, and the gate times that kernel (9.3) | 500 lines |
| 680h, `varka-680h-known-losses` | the known losses at 128 bits on the list, and how much worse a listed row must get to fail (9.4) | 400 lines |
| 680d | a run with the plant and one without, both widths' committed results | results |

## 6. Tests

- The tool's self-test: a slow row not listed; one listed at its ratio; one fallen below it; a
  stale entry; an entry with no owner; the count of temporal rows; a row not repeated; an unsettled
  row; a row not measured; the planted row.
- `VarkaNeverSlowerQueriesSuite`: each table has every column of `coverage.json` at its type,
  every row of the table plans on them, the six casts of `tiny` run as kernels there, and so does every composition of 3.2.
- `VarkaNeverSlowerWarmupSuite`, which runs apart with the suites that time the JIT: a row is a
  kernel's once it is compiled, `cold` when its warm-up has not ended, and warmed again on the next table.
- `VarkaKernelWarmupSuite` (680g): when allocation counts as settled, over made-up probes and C2
  loads; and a kernel that allocates in every call is released as settled.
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
   names unsettled rows each night, and more repeats settle some by hand (section 9).
4. **`numVarkaBatches` counts a node's batches, not an entry's.** A row fused in part is judged
   with its row work included, which is what a user gets.
5. **The pool loses its 7763s.** Then every night is green and not measured. The warning is all
   that says so; decision (b) is the way out here too.
6. **A row near 1 changes sides.** 49 rows were unsettled in the run that the 128-bit list is from
   (9.4). One that reads slow another night fails, since it has no line.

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

*1 January 2027, the first full run:* 53061248870, every shard at both widths on the EPYC 7763, on
master `bf676d6d411`, which has part R3 of `VARKA-680-ROWS.md` (`max` beside `count`) and no block
writer. Its tables are `results/VARKA-680-gate-53061248870-128-bits.txt` and
`-256-bits.txt`, and each JVM's times are in `results/VARKA-680-gate-53061248870/`. No predicate is slow; each failure is a projection.

| width | consumer | slow | up to 1.1 times | 1.1 to 1.5 times | more | not measured |
|---|---|---:|---:|---:|---:|---:|
| 128 | `count` | 392 | 12 | 224 | 156 | 4 |
| 128 | `max` | 569 | 7 | 147 | 415 | 4 |
| 256 | `count` | 217 | 36 | 174 | 7 | 6 |
| 256 | `max` | 506 | 14 | 182 | 310 | 6 |

At 128 bits 675 of the 874 projections run as a kernel: 396 fail under `count`, and `max` alone adds
177. At 256 bits all 874 do: 223 fail, and `max` alone adds 289.

*What row 871 should remove, an estimate.* Row by row it is in
`results/VARKA-680-gate-53061248870-estimate.txt`, whose first lines say how it is made. The writer's
gain is that of the study's EPYC 7763 job, at 256 bits: 22 to 31 ns a row for a column of up to 8
bytes, 76 to 78 for a decimal of up to 18 digits. This run reads Varka 2 to 14 ns lower than the study,
so a wider low end, 16 and 63, takes that off. The same gain is assumed at 128 bits, where it was not
measured. A cell with two numbers gives the study's range, then the wider one.

| width | consumer | goes | goes only with the larger gain | stays | no estimate, wide decimals |
|---|---|---:|---:|---:|---:|
| 128 | `count` | 212, 203 | 34, 43 | 146 | 0 |
| 128 | `max` | 275, 156 | 75, 194 | 219 | 0 |
| 256 | `count` | 208 | 0 | 0 | 9 |
| 256 | `max` | 439, 267 | 49, 221 | 2 | 16 |

- At 256 bits the larger gain covers every loss but `acosh(x)` and `asin(x)` under `max` and the
  decimals with no estimate. The 49 to 221 in the middle are what part R2 of row 872 is for.
- At 128 bits 219 projections lose in the kernel: each takes longer there than at 256 bits, twice
  as long at the median. The likely cause is that x86 C2 lowers no mask at two 64-bit lanes
  (`sql/varka/skills/vector-api-and-width.md`); it was not checked for each shape. Of the
  219, 138 are temporal, which row 680 wants faster or declined: row 689 owns the 28 that read the
  session time zone, and no row of this milestone the other 110 (`PLAN.md` section 7). The 81
  others need a list line with an owner. Milestone 10 plans the speed of these kernels: items 101
  and 157 of `m10/SCOPE.md`, the second for `factorial(i)`, and its row 800 for the other forms.
- **The temporal choices are to be on the list.** On 1 January 2027 the owner kept the choices and
  hashes of dates and times that lose 1 to 25 ns a row at 128 bits under `max`, some 34, in Varka and
  on the list until milestone 10 makes them faster. The nanosecond timestamps' choices, `if`, `CASE`,
  `nullif`, `nvl2`, `coalesce`, `greatest` and `least`, were not in that run: the coverage table has
  them since. The lead extends the owner's word to them by type, as their kernels blend by the same
  masks and ran level with the row path or up to 1.33 times as fast over columns
  (`VARKA-699.md` 5.13). Each gets its line, its ratio and its owner from the first full run that
  times it, and only if that run calls it slow.
- `atan2(x, x2)` under `count` at 256 bits passes and should not: its best run takes 64 to
  71 ns a row and its median about 1900, in each of three JVMs. In this run a row was slow only by
  both, so the gate hid a kernel that is fast once and slow most of the time. Rule 9 of 3.3 now
  fails such a row; 9.1 has the cause.
- 247 rows are unsettled. Of them 79 have a reading of 1.0 or more, so no further reading can call
  them slow: the band is the spread and never shrinks. The others can turn slow, and any can pass if
  its median rises. The first scheduled run, 53065351990, on the same commit and CPU model, read them
  again: 130 came out slow, 26 passed, 91 stayed unsettled. The estimate has 240 of the 247 gone with
  row 871. That run agrees with this one: 984 rows fail at 128 bits and 768 at 256, no predicate, and
  `atan2(x, x2)` passes again (`results/VARKA-680-gate-53065351990-provenance.txt`).
- Not measured: four casts whose values leave the type's range on both tables (`CAST(t AS TINYINT)`,
  `CAST(t AS SMALLINT)`, `CAST(ts AS INT)`, `CAST(ts AS SMALLINT)`), and at 256 bits
  `CAST(ts AS DOUBLE)` and `CAST(ts AS FLOAT)`, whose kernel takes no timestamp past May 2041 on
  this CPU while the tables' days run to the end of 2049. Part 680e's third set of
  values, `tiny`, is for these six (3.1).

The predictions of 6.1: 1 failed, a shard took about 110 minutes; 2 failed, half the rows that run
as a kernel at 256 bits were suspects; 3 failed, no predicate is slow; 4 holds, 6 of 1269 rows
at most.

### 9.1 `atan2(x, x2)`: a fast best run over a slow median (680e)

*1 January 2027.* The first two full runs on the EPYC 7763 (53061248870 and 53065351990) read
`atan2(x, x2)` under `count` at 256 bits at 1860 to 2010 ns a row by the median, in all six JVMs,
against Spark's 81 to 105. Its best run took 64 to 71 ns in five of them, so it passed. It is the one
row that rule 9 adds to either run, and it adds none at 128 bits.

**The cause.** Run 53088912075 printed the compiles of a slice that holds the row, and the loss came
back: 1903 ms for the median run of 1 million rows, 43 for the best (`results/VARKA-680-atan2-compiles-epyc.txt`).

| ms in the JVM | what happened to the kernel's `loopMasked0` |
|---|---|
| 443679 | C1 compiles the loop, 0.4 seconds before C2 gets it |
| 444045 | C2 begins a compile entered in the loop (OSR) |
| 458001 | that compile ends, after 13955 ms |
| 458003 | C2 begins the method's normal compile, which takes 172 ms |
| 458176 | the normal code is in place, and the runs after it are fast |

So C2 gets the kernel early, refuses none of its compiles and throws none of its own code away: no
deoptimization names a method of the kernel. The compile was not queued behind another method either.
Until it ends the loop runs as C1's code, which makes an object of every vector. Two things add up:

* **The OSR compile comes first and is long.** The gate's calls are long: a batch is 10000 rows, 2500
  turns of the loop at four lanes, so 16 batches pass the 40000 turns that ask for it.
* **The normal compile is far off.** It needs 600 calls, one a batch, and a run of 100 batches takes
  1903 ms until then: 11 seconds at least, by that rate. In the last seconds HotSpot's one flag a
  method holds it back as well. It is set when a compile of the method is queued and cleared when that
  one ends (`CompileBroker::compilation_is_in_queue`), whichever of the two kinds it is.

The log does not say why the OSR compile takes 80 times as long as the normal one. Its instructions are
291560 bytes against 9408, though it inlined fewer bytes, 8503 against 15707. That suggests that most
vector operations stayed calls in it, which is not shown.

**Why only this row.** No other row of the two full runs has a median over 1.5 times its best in its
first JVM at 256 bits. The ports of `asin`, `acos`, `atan`, `hypot`, `sin` and `cos` are on as this one
is, and show no gap; what sets this one apart is not known. `sinh` and `pow` are no measure for it: their ports are off by default, so the
gate runs a small loop around a call for them. The boxing study of 13 December did run the port of
`sinh` beside this one, on a laptop at 512 bits (`results/VARKA-680-atan2-settle-laptop.txt`), and
both start an OSR compile first, at 1039 ms and 1066, and the normal one only at 18887 for `atan2` and
11693 for `sinh`. That log has no end times, so it does not show what the normal one waited for. Row 750 turned this port on from benchmarks without nulls, which time
`loopDense0`, half as long; the gate's columns hold nulls.

**The fix** is none in the kernel. A default session has the kernel warm-up on
(`spark.sql.codegen.varka.warmup.enabled`), and the gate's sessions switch it off. The warm-up sends
batches down Spark's row path until it sees the kernel compiled, or for 60 seconds at most, and keeps C1
off the kernel. Most of its calls are short, 48 rows for a batch of 10000, so that by HotSpot's
thresholds the normal compile is asked for first. A probe of `m7/VARKA-274.md` made one long call of
each of 12 kernels: with C1 kept off none got an OSR compile, and with C1 on each did. A session with
the warm-up off does pay these 14 seconds. No run has timed this row with the warm-up on.

So the gate now runs as production does (9.2). Rule 9 stays, for a kernel that C2 compiles
again later and for a run with the warm-up off. Until a run shows the row passing, it fails the gate.

### 9.2 The gate with the kernel warm-up on (680f)

*1 January 2027.* Built, compiled by no JVM yet, and not run.

**A session with `spark.sql.codegen.varka.warmup.enabled=false` pays the long first compile** of 9.1:
its kernels serve batches from the first, as C1's or the interpreter's code, until C2 has compiled
the loop from inside a running call and then the method. `docs/sql-varka.md` now says so where it
describes the setting.

**What is not comparable.** Runs 52997580073, 53004317245, 53061248870 and 53065351990 had the warm-up
off. Their ratios are not to be set beside a later night's. To measure a change across this part,
dispatch the workflow with `warm-up` set to `off`. Where the kernel was compiled before it was timed
the two should agree, and the first pair of runs can say so.

**The shards' minutes, by estimate.** Measured: 108 to 115 minutes a shard, and 1851 s for the longest
single JVM, the first at 256 bits, which times 159 rows under both consumers. Batch 6 has 1537 rows.
A warm-up is a kernel's, so a row costs one a JVM; its time is not measured on this CPU. One of a
kernel of 16 outputs took about 3 s on an EPYC 9V74, and most rows here have one output. The table takes
2 and 4 s a kernel, the extra run included, and gives the longest JVM, whose limit is 45 minutes.

| shards | rows a shard | no warm-up | 2 s a kernel | 4 s a kernel | a whole shard, 2 s a kernel |
|---:|---:|---:|---:|---:|---:|
| 8 | 193 | 37 min | 44 min | 50 min | 180 min |
| 10 | 154 | 30 min | 35 min | 40 min | 140 min |
| **12** | 129 | 25 min | 29 min | 34 min | 120 min |

Eight may pass the limit, so there are **twelve**. They run at once: 12 of the project's 20 slots for
about two hours, where it was 8, and a build before and a report after them. Ten would leave two slots more
and 5 minutes less for the rows that run out of their minute.

**What a cold row costs.** A minute under each consumer, since its kernel is dropped, so two minutes a
row in the first JVM of a width, and none in the repeats. Twelve shards leave room for about five such
rows in a JVM at 4 s a kernel. How many there will be is not known. In the two full runs of the
7763 up to 2 lines of a first JVM at 256 bits, and 5 to 14 at 128, had a best run over three times
Spark's, as a kernel that never gets compiled would. And `VARKA-383.md` 9.1 had 42 of 144
random long-lane kernels released after other kernels in one JVM on a laptop, 41 of them with every
loop compiled: whether a warm-up gives up there depends on the JVM's history and not on the kernel
alone. If the first runs show that here, a row cold in one JVM should be timed again as a suspect is, and
fail on two of three. Until then one is enough to fail.

**The risk.** The one stored run of warm-ups on an EPYC 7763, of 18 October, had every one give up
after its minute (`VarkaColdStartBenchmark-jdk25-runner-7763-m7-results.txt`), and a Xeon 8370C did
the same that week. The Xeon's later file has them all compiled; the 7763 was not measured
again. If it still does that, nearly every row is `cold` and each JVM runs into its limit. So the first
runs are of one slice, at each width, which show that and the cure of 9.1 at once. This is the one at
256 bits; the other has `-XX:MaxVectorSize=16`:

    gh workflow run benchmark.yml -R vecbricks/varka --ref <a branch with this part> \
      -f class=VarkaNeverSlowerBenchmark -f expected-cpu="AMD EPYC 7763" -f generate-tpcds=false \
      -f extra-java-options="--add-modules=jdk.incubator.vector -XX:MaxVectorSize=32 -Dvarka.neverSlower.slice=33/48 -XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:+PrintCompilation2 -Xlog:deoptimization=debug"

It should show a normal compile of `atan2`'s `loopMasked0` and no OSR one before it, the row's median
near its best, no `cold` row, and the run's own minutes, which replace the estimate.

### 9.3 The rows named cold, and what they are (680g)

*2 January 2027.* Run 53216909286, the first full one with the warm-up on, named 36 of some 220 rows of
each 128-bit shard `cold`, and 38 rows at 256 bits. At a minute each they took every first 128-bit
JVM past its 45 minutes, so that half gave no verdict. Eleven of the twelve shards were read; shard 0
never drew a 7763. The rows are in `results/VARKA-680-cold-53216909286.txt`.

**What a user sees for such a kernel.** Spark's row path for a minute, and the next new shapes wait
behind it, since one thread warms them all. After that the kernel, compiled by C2 and allocating 10 to
393 bytes a row for the JVM's life. Whether that is slower than Spark depends on the width. Run
53061248870 timed these rows with the warm-up off. The handover of row 871 came later, and by the rows
that both runs timed it saves about 25 ns a row, which the last two columns take off:

| width, consumer | rows timed then | not slower | median ratio | not slower, less 25 ns | median, less 25 ns |
|---|---:|---:|---:|---:|---:|
| 256, `count` | 19 | 15 | 1.23 | 19 | 2.47 |
| 256, `max` | 19 | 3 | 0.93 | 19 | 1.74 |
| 128, `count` | 171 | 32 | 0.73 | 98 | 1.04 |
| 128, `max` | 170 | 19 | 0.56 | 43 | 0.79 |

So at 256 bits `cold` was too strict a word for kernels that by this estimate all win. At 128 bits most
lose under `max`, down to 0.34 for `xxhash64(x)`, and it was the wrong word for a slow kernel. Others
win there by far: `try_cast(i AS TINYINT)` and `try_multiply(y1, y2)` by over 100X.

**What ended the warm-ups. Proven**, from the 418 outcomes and the JIT listings beside them:

- Each ended at the deadline of 60 s with C2's queue empty. None failed, and none was a kernel that
  allocates nothing.
- Every loop method in the listings is at tier 4, but for one of `try_cast(s1 AS TINYINT)`, whose
  caller is. So C2 had refused none for its size.
- The allocation is steady: for the 207 shapes read under both consumers, the last probes of the two
  warm-ups agree to the byte.
- At 128 bits C2 refuses an operation of 182 of the 192 shapes: `sql/varka/width_audit.json` lists
  masks of two 64-bit lanes, which x86 lacks, and the library's Java code runs instead
  (`m7/VARKA-374.md`). Some 150 other shapes with such a refusal do warm, as their objects never leave
  the compiled code.

**Inferred**, and not shown by a run:

- The other 10 shapes at 128 bits write a TINYINT from an int kernel, 80 bytes for each group of four
  lanes. AVX2 has no masked store of bytes (`m8/VARKA-550.md` 0.5).
- 17 of the 19 shapes at 256 bits allocate 40 bytes a group of four lanes, the size of one mask. All
  guard a DOUBLE lane in a kernel driven by LONG, so the mask is likely left by `VectorMask.cast`
  (`VarkaVectorWalk.emitToDrivingLane`). But `dt / x` and `CAST(x AS BIGINT)` guard alike and warm. The
  other two hold `pow(x, x2)`, at 42 bytes a row at either width, as from a call a row.

The audit file comes from a laptop with AVX-512, so it cannot settle the second group. This run of seven
rows, `x / x2` and `CAST(x AS INT)` among them, can. It is not dispatched, and the fix does not wait for it:

    gh workflow run benchmark.yml -R vecbricks/varka --ref <a branch with this part> \
      -f class=VarkaNeverSlowerBenchmark -f expected-cpu="AMD EPYC 7763" -f generate-tpcds=false \
      -f extra-java-options="--add-modules=jdk.incubator.vector -XX:MaxVectorSize=32 -Dvarka.neverSlower.slice=143/230 -XX:+UnlockDiagnosticVMOptions -XX:CompileCommand=PrintIntrinsics,org.apache.spark.sql.varka.execution.VarkaFusedProjection_*::*"

A line `** not supported` or `** Rejected` under a loop method names the operation; a listing without
one leaves the cast's box as the cause.

**The fix has two halves.**

- *The warm-up* releases a kernel once C2 is done with it, `VarkaKernelWarmup.Settling`: its
  probes allocate the same to the byte for about a second that begins and ends with C2 idle, and each
  of its loop methods runs as C2's code (`loopCompiled`, 9.5), which a method that C2 refused does not. That is
  some 2 s after the warm-up's 16,000 calls and not at 60 s. Until C2 is idle, or where its queue cannot
  be read, the deadline stands. Answers do not depend on it, as both paths give Spark's. What it costs:
  a kernel slower than Spark begins to serve a minute sooner, as it would have for the rest of the
  JVM's life. What it gives: the winners and the shapes waiting behind them get that minute.
- *The gate* times such a kernel, and its line ends with the bytes a row. Its ratio judges it. `cold` is
  left for a warm-up that reached the deadline without settling, or failed. 9.5 has the one shape that was named so.

**The minutes at 128 bits, by estimate.** From the run's own times a kernel row costs 5.3 s, a declined
one 0.3 s, a cold one over 60 s, and the setup 150 s. A cold row that settles costs about 8 s:

| first JVM of a 128-bit shard, 258 rows | time |
|---|---:|
| as it ran: cut at its limit with 162 to 244 rows read | over 45 min |
| 110 kernel rows, 42 that settle, 106 declined | 18 min |
| every row at 8 s and the longest setup, 350 s | 40 min |
| no row settles | 56 min |

So twelve shards and 45 minutes stay. Two repeats of 50 rows add about 9 minutes each. The compositions
of 3.2 with several columns are among the 258. At 256 bits the first JVMs took 27 to 35 minutes.

**The owner's decision.** Should a kernel that C2 leaves allocating at two 64-bit lanes stay on the
row path? (a) No: it stays fused, and where it is slow it goes on the list. (b) Yes, for every such
kernel, which gives up those that win by 100X. **Answered on 2 January 2027: (a)**, for every
expression that is slower than Spark at 128 bits (9.4).

### 9.4 The known losses at 128 bits (680h)

*2 January 2027.* Run 53233948050 of part 680g is the first that read every row at 128 bits:
`results/VARKA-680-gate-53233948050-128-bits.txt`, EPYC 7763, warm-up on. Of 3100 checks, each one row
under one consumer, 1547 pass, 1276 are declined, 227 are slow, 49 unsettled and 1 not warmed.

**The owner decided that day** that the expressions slower than Spark at 128 bits stay in Varka, as
known losses on the gate's list, and that milestone 10 makes them faster. The word of 1 January kept the
choices and hashes of dates and times; this one covers those of numbers and all the others. Decision 15
of `PLAN.md` still holds for what already declines. At 256 bits it lists nothing.

**What the gate promises now.** At 256 bits no kernel is slower than Spark's row path. At 128 bits none
is but the listed ones, and none of those gets clearly slower than it was.

| kind | `max` | `count` |
|---|---:|---:|
| choices: `CASE`, `if`, `coalesce`, `nvl2`, `nullif` and their kin | 63 | 24 |
| `greatest`, `least` | 27 | 19 |
| `hash`, `xxhash64` | 19 | 12 |
| casts | 11 | 6 |
| date and time arithmetic | 12 | 0 |
| quotients | 6 | 1 |
| `try_cast` | 4 | 4 |
| rounding: `date_trunc`, `round`, `truncate` | 4 | 1 |
| `bit_get`, `bitmap_bit_position`, `bitmap_bucket_number` | 3 | 2 |
| `extract` | 3 | 0 |
| `l2 > l` as a value | 1 | 0 |
| **listed** | **153** | **69** |

**Which row ends them.** Row 800, for 221 of the 222: `sql/varka/width_audit.json` has C2 refuse a mask of
two 64-bit lanes in each. `extract(MONTH FROM ym)` has none. It writes a `TINYINT` from an int kernel, so
its loss is the narrow store of row 603. Four casts to a nanosecond timestamp are slow under `max` at 256
bits too (run 53233456344), so masks are not all of their loss: `CAST(dy AS TIMESTAMP_NTZ(9))`, `ntzy` and
`ltzy` to 9 digits, and `t9` to 8. Their 256-bit checks still fail.

**What is not listed:**

- The five checks of plain columns beside computed ones, 3 under `max` and 2 under `count`. The run's
  branch lacks row 914, whose writer should cure them; they fail until a run shows that.
- `try_cast(s1 AS TINYINT)` under `count`, not warmed, which no line can excuse (rule 10). 9.5 mends the
  rule that named it, and the next run times it.
- The 49 unsettled checks, which do not fail (rule 5).

**How much worse is worse.** The smallest band, 0.03, is less than a kernel's median moves from run to
run. Runs 53216909286 and 53233456344 timed 80 checks at 256 bits in three JVMs each. With the first run
as the list, the second would fail 3 of them by the band alone, and none once the band is a tenth of the
listed ratio at least, as rule 9 has it for medians. The other way round it is 8 and 6, and some of
those kernels did change speed by a fifth, over two commits. So a listed row fails once it has lost more
than a tenth.
For the same reason a line holds the median ratio too where that is under 0.56: a tenth less is under
the 0.5 of rule 9.

### 9.5 A loop that lives in its caller's code (680i)

*2 January 2027.* 680g's rule asked for C2's code in use under each loop method's own name. Batch 10's
matrix failed a test of it in every finished configuration that ran it but `mathPortPow=true`, and a real
kernel broke the rule too.

**The test's stand-in was wrong.** It was a class of the test's own name, so the directive that keeps C1
away from warmed kernels did not reach it. C1 compiled `run` with the small loop method inlined. HotSpot
counts an inlined call, but its invocation event asks for the outer method alone
(`CompilationPolicy::method_invocation_event`), so C2 got `run` and never the loop: `loopDense0` at tier
2 or 3 and `run` at tier 4, in each failure. It passed where C2 was asked for the loop first. The
stand-in now has a warmed kernel's name and a loop over the rows, whose back edges have C2 asked for it
long before `run`, as in the 418 listings of 9.3, where C2 had compiled a loop method of every kernel.

**The rule was wrong too, for one of those 418.** `try_cast(s1 AS TINYINT)` under `count` had both compiles
of `loopMasked0` thrown away, the last numbered 37327, and `run` in use, numbered 37429. C2 was idle and
the loop's row count went on, so `run` must hold it: a loop that is still called by itself is asked for
again. The gate named it not warmed in runs 53216909286 and 53233948050.

**The rule now:** a loop method runs as C2's code when its own is in use, or when C2 compiled it once and a
method above it on its side has C2's code in use that is newer. One that C2 refused has no code of C2's at
all, so it still waits for the deadline.
