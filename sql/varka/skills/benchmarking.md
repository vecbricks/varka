# Benchmarking method

How a number here earns the right to be quoted, and the ways a benchmark lies.

One of Varka's lesson files; the index over all of them is
[`SKILLS.md`](../../../SKILLS.md) at the repository root, which is generated from
these files by `dev/varka_toc.py`.

## Start here: which file, which CPU, which threshold, and how to show a kernel got no slower

Read this section first. The sections after it are single lessons in the order they were learned;
this one says which file, tool and rule a task needs, and names the heading that holds the detail.

**1. Which file is which.** The files are in `sql/catalyst/benchmarks/` and
`sql/core/benchmarks/`. A *results file* ends in `-results.txt` and holds the tables a benchmark
class printed. A *provenance file* has the same name ending in `-provenance.txt`: the commit, the
date, the JDK, the CPU and, for a CI run, the run's URL and inputs. Read its `cpu:` line before
comparing two results files.

The names after `<Class>-jdk25-` that the tree holds:

* `results.txt`, `128bit-results.txt`, `provenance.txt`: the laptop's run at the default width
  and at `-XX:MaxVectorSize=16`, written by `dev/varka_bench_regen.sh <module> <Class>`.
* `runner-<class>-results.txt` and `runner-<class>-128bit-results.txt`, each with a provenance
  file: a *runner results file*, a run on a GitHub-hosted runner, named by the CPU class that
  measured it (`dev/varka_cpu_class.py`): `epyc7763`, `epyc9v74`, `epyc9v74avx512` (the same
  model in a host that exposes AVX-512), `epyc9v45`, `arm` (GitHub's Neoverse N2, 128 bits, its
  only width; some of its files are named `runner-arm-128bit-`), or for a CPU the tool does not list its own name. **A new runner file takes these
  spellings.** A file is comparable only with a file of its class.
* `runner-7763-`, `runner-9v45-` and `runner-9v74-`: older spellings, kept, not renamed. A 9V74
  file with no `vector:` line, which every one committed before that line is, has no class.
* `runner-8370c-`, `runner-xeon8370c-`, `runner-xeon8573c-`: older names of runs on other CPUs.
* `runner-results.txt` with no CPU in the name: two older files; the provenance file has the CPU.
* A number or a tag before `-results.txt` (`-2-`, `-3-`, `-m7-`): one more stored run of that
  class on that CPU.
* `laptop-...`: a laptop run named as one, beside runner files of its class.
* `band.txt`, `128bit-band.txt`: the class's band, see "A band says which moves to read" below.

`ls sql/*/benchmarks | grep <Class>` lists what a class has. The plain name is the laptop's
unless the provenance file says otherwise (`VarkaCodegenBenchmark`'s holds runner sections); the
machines are in `sql/varka/HARDWARE.md`. Do not rename a committed file: plans quote the names.
For a Varka class, and for a class that has a runner results file, the workflow names the run's
files after it by the CPU class that measured them (`dev/varka_bench_sections.py place`, the
classes of `dev/varka_cpu_class.py`) and leaves the plain file as committed. With `sections` set
it splices the run into the committed file of that class, or writes the whole run when there is
none, and the provenance says so. Spark's own files keep the plain name. A run with other JVM
options than the committed file's, or one that lacks some of its tables, goes to a name tagged
`-opts<hash>`, `-partial` or `-unmatched` and leaves that file as it is.

**2. The CPU class.** The pool hands out an EPYC 7763, 9V74 or 9V45, or a Xeon (10 of 26 draws
in the last days of December 2026, against 3 of a 7763), and a run is kept on whichever it gets,
under that CPU's name: one draw may not refresh the baseline you want. Nothing is pinned or
retried for a run that commits a baseline:

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f class=<Class> \
      -f sections="<title one>|<title two>"

(add `-f extra-java-options="-XX:MaxVectorSize=16"` for the `128bit` file; `pr` is a pull request
of `vecbricks/varka`, and the files come back as the run's artifact, to commit by hand). The
workflow names the files by the class that measured them, so each class keeps its own baseline,
and `sections` is spliced into the file of that class only. A class gets its baseline the first
time someone commits a run of it; until then "did this get slower" is answered by a pair run
(point 4), which needs none. `dev/varka_bench_diff.py` compares two files only within one class,
exiting 3 otherwise, and prints the age of the pair, with a warning past one day or another
master.

The exception is a claim against a number stored from one CPU: then the run states that CPU's
model in the workflow's `expected-cpu` input, blank by default. On another CPU the job fails before
the build, at the step "Probe the machine's CPU and vector datapath", with
`CPU mismatch! Expected '...' but got '...'`. That is not a broken run:
`.github/workflows/varka-bench-cpu-retry.yml` reruns the failed jobs, up to six attempts of the
run in all, and only when the CPU check is the run's only failure. It waits on no machine: short
sweeps, started by other workflows' completions and a cron, rerun what failed an hour ago or
more, so a rerun comes an hour after the failure or somewhat later. To rerun one now, dispatch that
workflow with the `run-id` and `wait-minutes` 0. To stop the retries of a run, cancel its queued
or running attempt: a cancelled run is not rerun. Once attempt 6 has failed, dispatch
`benchmark.yml` again: the cap counts one run's attempts. A pin admits both kinds of 9V74, and the file's class tells which ran. Design:
`plans/m9/VARKA-801.md`, `plans/m8/VARKA-591.md`, `plans/m8/VARKA-599.md`.

**3. Three thresholds, three decisions.** They do not compete:

* *Does this claim need more than one run?* `sql/varka/.agents/measurements.md`, "Measurements, not
  adjectives": "any claim resting on a ratio under ~1.3x is re-run and compared by minimums
  before it is written down". This is about a ratio you want to quote (a gain, or a tie).
  The pair run is that re-run: its `best` column is the comparison by minimums.
* *Is this row slower?* `dev/varka_bench_pair.sh`: "exits 1 if any row is slower by --threshold
  percent or more by both" the median and the best run, default 10, and the workflow's
  `threshold` input has the same default. This decides "no row got slower". Raise it only for a
  class whose own A/A pair (`base=HEAD`) moves more, and say so.
* *Which rows of a diff do I read?* `dev/varka_bench_diff.py --threshold`, default 3: it only
  marks rows, and the tool exits 0 whatever moved. A class with a band file is read against the
  band.

**4. Show that a kernel got no slower.** Find the class that times the kernel: each class's
committed numbers are `sql/*/benchmarks/<Class>-jdk25*results.txt` (the
`-runner-<class>*` files are its CI numbers, which are the ones that count, each within its
class), so
`grep -il '<operator or type>' sql/*/benchmarks/Varka*-jdk25*results.txt` names the candidates
by file name; read their rows for your shape, and each candidate's class Javadoc, which names
the sibling classes that time the neighbouring forms (more in "Before pricing a shape, look for
the benchmark that already priced it" below). Grep for the source and target together, as the
benchmarks' titles name them: for a change to how `DOUBLE` to `BIGINT` is emitted,
`grep -il 'double.*bigint'` names `VarkaFloatingBaselineBenchmark` ("DOUBLE cast to BIGINT") and
`VarkaFloatingCastBaselineBenchmark` (its `try_cast` rows; `VarkaCodegenGiveUps` is not a
kernel timing); pair both. Then, on the change's pull request (a builder that may
not open one ends with the class and this command in its report, as `sql/varka/AGENTS.md` says):

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true \
      -f class=<Class> -f rounds=5

`class` is a bare class name (several, separated by commas, are one job each). `base` blank is
the merge base with `vecbricks/varka` master; `-f base=<sha or branch>` names another base, and
`-f base=HEAD` pairs the head with itself (an A/A run: the runner's own spread for the class).
`rounds` defaults to 3; above three the pair stops early once every row is within 3%. The
verdict is on the job's summary page and in `summary.md` of the artifact
`benchmark-pair-1-<Class>` (`gh run download <run-id> -R vecbricks/varka`), beside `pair.log` and
every round's files. Read it so:

* `pass: no row slower by 10% by both the median and the best`: the claim holds.
* The job ended "failure" and the summary has a table: this is the pair's verdict, not a broken
  run. A row marked `<-- slower` moved by both measures. Read that row against the class's A/A
  pair, or run the pair again, before calling it a regression.
* `no table: the pair did not reach its comparison`: the run is broken; read `pair.log`.

On the laptop the same tool is `dev/varka_bench_pair.sh <module> <Class>` (its header lists the
options). The detail and the traps: "Regenerate the section you changed, and ask a pair of runs"
and "A runner pair that fails can still report a pass" below.

**5. Two rules of 28 November 2026.** The evidence is the note of that date in row 348 of
`plans/m8/PLAN.md`.

* *Before chasing a regression between two committed runs of a class, line up every stored run
  of that class on that CPU.* One run can be the outlier. Of the five 256-bit EPYC 7763 runs of
  `VarkaDecimalBaselineBenchmark` stored since 10 November 2026, the run of 19 November was 6% to
  8% faster than the other four, and no commit divided them: a drop of 21% to 25% read against
  that one run was the run, not the code. `git log --format='%h %ad' --date=short -- <file>`
  lists the commits that stored a run, and `dev/varka_bench_diff.py --git <rev> <file>` compares
  the file at one of them with the one in the tree.
* *Score a kernel by a pair run, and know the pair's noise.* Two pair runs on an EPYC 7763
  read the Varka arm 2% to 3% lower by the geometric mean of 166 rows, and the two sides of one
  of them differed in plan and results files only. So a geometric mean within 3% is the pair's
  own noise, and one row can move far more (up to 14%, row 705 of the same plan).

## A benchmark that reuses `repeats` for wall-clock scaling must also scale its declared row count

`Benchmark`'s Rate/Per-Row columns divide the measured time by the row count passed to its
constructor, not by what the timed closure actually does. A section whose closure loops
`repeats` times over `numRows` (the pattern this file's "year" and alignment-ladder sections
both use, to pay the per-call prologue at production rate rather than timing one giant call)
must construct `Benchmark` with `numRows * repeats`, not `numRows` - passing the smaller
number does not corrupt any *ratio* between cases in the same section (both are scaled by the
same missing factor), but every absolute Rate and Per-Row figure comes out wrong by exactly
that factor, silently, with no error and a plausible-looking table. Sanity-check a new
section's absolute numbers against a neighboring section of comparable op count before
trusting them, not just its ratios.

## The benchmark controls are necessary and not sufficient

- `VarkaEmitterParityBenchmark` carries nine controls - per-row `LocalDate`, the scalar
  `year` variants, the row-engine parsers - and the rule has been "if these moved, the
  machine moved". In September 2026 a regeneration held every one of them within -0.2%
  to +0.8% and was still unusable: its AVX-512 sub-microsecond dense rows had fallen
  33.5% and 20.8% against the file before it while the 128-bit file's held. The controls
  are all long-running cases at tens of nanoseconds per row. They are simply insensitive
  to whatever perturbs a kernel that does a million rows in 0.08 us, so they can be flat
  while the fastest third of the file is not.
- Two checks catch what they miss, both free and both readable off the file itself
  rather than off a second run. **A masked row may not beat its dense twin** - same
  kernel, strictly less work on the dense side. **On a saturated dense shape a wide row
  may not lose to its own 128-bit companion** - same code, more lanes. The disturbed
  file broke both: `arithmetic depth 4, mixed nulls` led its own null-free row by 23.7%,
  and the wide `greatest(d, d2), null-free` sat behind the narrow one. Either check
  would have caught it the day it was written; instead it was committed, quoted into two
  plans and a milestone section, and found in review.
- When they fire, `dev/varka_bench_regen.sh`'s standing instruction applies - re-run the
  base commit the same day - and it is worth the wall time. The re-run put `date_add
  emitted loop, null-free` back to 19227.8 from the disturbed 12754.1, against the
  19180.2 it had read before, so it returned to where it was rather than to somewhere
  new. It also moved one figure a whole task was reasoning from by a factor of five: the
  OR root's AVX-512 gap read 5.5% on the bad file and 27.7% on the good one.

## A `--rounds` probe with no nulls compiles only half the kernel

- `dev/varka_emit.sh --rounds N` ran the emitted kernel hot with `Array.fill(numInputs)(0)`
  as the null counts, and the emitted `run` dispatches a null-free batch to the *dense*
  driver. So every `-XX:+PrintCompilation` and `-XX:CompileCommand=print` probe taken
  through that tool had been looking at `loopDense0` and had no way to see the masked
  body at all - which is the half that VARKA-70 changed, that carries every validity
  word, and that the parity file's mixed-null rows measure. The first probe of the
  105x row came back "both arms compile identically" for exactly that reason, and the
  reason was invisible: the tool prints method sizes for both bodies whether or not it
  runs them. `--nulls N` now drives the masked path, and a probe that means to reason
  about a mixed-null row has to pass it.
- The general form: a diagnostic that *emits* everything but *executes* one path will
  answer questions about the path it did not run, confidently and wrongly. When a probe
  agrees with neither hypothesis, check what it actually executed before believing it.

## Flipping a default silently retires every A/B built on `DEFAULTS`

- An A/B pair in the parity benchmark is two kernels emitted from
  `VarkaEmitOptions.DEFAULTS` and `DEFAULTS.with<Option>(false)`. That is exactly right
  until some *other* option's default flips underneath it and removes the work the first
  option governs. VARKA-70 turned `validityByBitmap` on, so a served root makes no
  per-group validity call at all; VARKA-46's three pairs - the width-named helpers and the
  OR's position, both of which only change how that call is made - were left comparing two
  byte-identical kernels, and the regenerated file committed three rows that priced
  nothing while `VarkaEmitOptions`' javadoc still cited them as the evidence for those
  options. The 128-bit numbers say it plainly in hindsight: the pair that had read -21%
  against its comparand read -1.6% after the flip.
- **The tests caught their half and the benchmark could not catch its own.** VARKA-46's
  three *naming* tests assert that `orValidityBitsAt16` appears in the class, so they
  failed the moment the call disappeared and were re-pinned on the reference arm in the
  same commit as the flip. Its two *behavioural* tests compare results across the option
  and passed, because two identical kernels do agree - and so did the benchmark, which
  only prints numbers. An assertion fails when its subject vanishes; an A/B measurement
  reports a tie.
- The rule that follows: **build an A/B's arms from the variant they belong to, never
  from `DEFAULTS`**, so the pair says which arm it rides and survives the next flip -
  `perGroupWrite.withValidityByWidth(false)` rather than
  `DEFAULTS.withValidityByWidth(false)`. And when a default does flip, walk every other
  pair in the file and ask what work each one's option still governs; three of them here
  had none left. The same is true one layer up: a *test* that compares two settings for
  equality is not evidence that either setting does anything, so pair it with an
  assertion on the emitted names, which is what fails when the work is gone.

## Write the Prediction Down, Then Measure

- Three perf predictions in this repo's plans were reversed by measurement: "the
  dense path won't beat masked-with-all-true" (it won 2.3x-2.9x), "the masked body
  needs masked ops" (unmasked + validity words doubled mixed-null throughput), and
  "no cliff at the op cap" (there was one, and it moved). JIT-adjacent performance
  intuition loses often enough that the plan should record the expectation, the A/B,
  and ship whichever wins - the written-down prediction is what makes the reversal
  visible and the numbers re-checkable.
- **Check what a benchmark never executes before believing what it says about a
  change there** (VARKA-24). Every committed harness in this repo happened to be
  lane-aligned - this file's parity benchmark ran one call over 1,000,000 rows, the
  engine JMH's sizes are 32 / 10000 / 1000000, and Spark's default
  `COLUMN_BATCH_SIZE` is 4096, all multiples of 4, 8 and 16 - so `loopBound ==
  length` everywhere and the emitter's scalar remainder path had never executed a
  row under measurement. Any remainder-handling change was invisible to every
  committed number. When the code under test has an aligned fast path and a
  remainder path, the size ladder needs sizes like 4095 and 63 on it deliberately;
  a pair one row apart isolates the remainder (equal call counts), and a magnified
  pair (64/63) makes a per-row cost measurable that a 4096-row batch hides in
  noise. Two more measurement lessons from the same task: a cost quoted at one
  rung of a ladder is not a bound on the whole ladder (VARKA-21's "~1-3 ns/row"
  copy cost, read as a ceiling, under-predicted the compress win threefold - the
  scalar copy grew with selectivity and the ceiling was one point on that curve);
  and an in-run control (cases the change cannot affect, measured in the same
  process) is what turns "the numbers moved" into "the noise floor is 15% and the
  effect is inside it".
- **A task that shrinks emitted bytecode must regenerate the committed benchmark
  file, or the next task to regenerate inherits its win** (VARKA-48, measured).
  VARKA-51 removed the per-extraction range guard - two compares plus mask work on
  every calendar node's tail - and shipped without regenerating
  `VarkaEmitterParityBenchmark-jdk25-results.txt`. VARKA-48's regeneration
  therefore showed `year, null-free` moving 1823.4 to 2166.5 M rows/s, a fifth,
  for a change whose own A/B measures 1.01x. Three things separated the two, and
  all three are worth reproducing: an **in-run control** (`per-row LocalDate
  year`, which no Varka change touches, read 481.1-481.6 against a committed
  479.4, proving the machine had not drifted); an **in-run A/B** (both sides of
  the change as adjacent cases in one `Benchmark`, which is what actually
  isolates the task); and `git log` on the results file itself against `git log`
  on the emitter directory, which named the two commits that had landed in
  between and left exactly one candidate. Without the first two, a plausible and
  entirely false 21% could have been written down.
- Debugging corollary from the same stretch: before concluding files changed or
  vanished, verify the working directory. A shell whose cwd resets between commands
  plus relative paths fabricates convincing evidence of disaster; absolute paths in
  forensics, always.

## Before predicting between lowerings, write each host's throughput arithmetic

From `m8/READING_COSTS.md` (3 November 2026). Before registering a prediction between two
lowerings, write the arithmetic per host from uops.info's tables (cite the instruction's page),
and use the host's own datapath: uops.info's `ZEN5` column is a 512-bit desktop Zen 5, and the
laptop's Zen 5 has a 256-bit datapath, so its 512-bit rows are wrong for the laptop by up to 2x.
`VARKA-149.md` 3's "roughly four times" for a divider-bound form was that error: the committed
rows were 1.85x apart, and the arithmetic with the laptop's datapath predicts about 2x. Expect the
arithmetic to hold when one resource dominates and to be off by up to 2x on a body of many
instructions, where only the A/B decides. The tables also show a vendor gap no laptop or EPYC
7763 run can: in reciprocal throughput a 512-bit `VPMULLQ` is 1.5 cycles (3 uops, latency 15) and
a 512-bit `VDIVPD` 16 on Emerald Rapids, against 0.5 and 4 on Zen 5, so a winner chosen on the
laptop or the 7763, a multiply-high through `VPMULLQ` or a division form, may not carry to the
Xeon runners.

## A benchmark guard that fails in one direction gets satisfied by the failure in the other

VARKA-62's surface driver fails a run whose *fixed share* - `(wall - executor) / wall`, the
part of wall time that is not executor time - is over 5% on a Varka row. It exists to catch a
job too small to amortise its planning and scheduling. On 12 September 2026 it passed a run
that measured nothing at all, and passed it with the best number it had ever produced.

| rows | `date_add(d, 3)`, Varka arm | worst fixed share | verdict |
|---|---|---|---|
| 1e8 | **854 M rows/s** | 15.4% | failed the rule |
| 2e8 | **72.6 M rows/s** | **1.9%** | **passed** |

An eleven-fold throughput collapse, reported as an improvement, against 1811.6 M/s in the
committed laptop file. The cause was in the log 392 times and nowhere else:
`WARN MemoryStore: Not enough space to cache rdd_4_0 in memory!`, followed by
`Persisting block rdd_4_0 to disk instead`. The table did not fit, so the benchmark timed the
runner's SSD - served out of something that was still, to everything downstream, a cache.

**The rule was not merely blind to this - it was fooled by it, and the worse the failure the
better it looked.** A job whose cache does not fit has an enormous executor time, so the
constant driver cost becomes a vanishing fraction of it. The metric that catches "too small"
is *maximised* by "catastrophically too big".

So the lesson generalises past this benchmark: **ask of every guard what its own violation
looks like from the far side.** Here the question is "what does a run that is far too big look
like to a rule that catches runs that are too small?", and the answer - "healthy, and getting
healthier" - is the bug. A one-sided rule needs a partner before it can be trusted, and the
partner here is a residency check that refuses to write a file whose cached table is not
entirely in memory. The two now bracket the row count from opposite sides.

**And the storage level is worth setting explicitly in any benchmark that caches.** Spark's
default is `MEMORY_AND_DISK`, which is right for a workload - finish rather than fail - and
wrong for a measurement, which should fail rather than quietly measure something else. It is
what turned "does not fit" into "works, at storage bandwidth". `MEMORY_ONLY` removes that
path and makes *cached* mean one thing: under the default, a table wholly on disk still
reports every partition cached, so a residency check has to test bytes-on-disk separately.

Three things that were **not** the cause, each checked rather than assumed, because each was
the obvious guess:

* **Not the heap.** 6g, 8g and 11g gave 392, 389 and 389 warnings - identical. The limit is
  per *block*: with one partition the whole table is one block, and Spark will not cache a
  single block bigger than its unrolling memory however large the heap. More partitions is the
  lever, not more memory.
* **Not the stock arms.** Every warning in all three runs was in the Arrow-cached `varka-jdk25`
  arm; the arms using Spark's own compressed cached-batch serializer were fine.
* **Not a scaling law.** A "2.51x wall time per doubling of rows" measured across the runs
  looked like superlinear cache-residency behaviour and was used to project an eight-hour
  surface. It was the onset of this cliff. A smooth-looking exponent fitted across a
  discontinuity will mislead confidently.

## Regenerate the section you changed, and ask a pair of runs, not one, whether it moved

A runner regeneration rewrites every section of a class's results file on whichever CPU the pool
hands out, and one regeneration on one machine cannot tell a change from the machine's day.
Two tools (VARKA-256):

* `dev/varka_bench_regen.sh <module> <Class> --sections "title one|title two"` runs the class and
  keeps only the named sections, spliced into the committed file by
  `dev/varka_bench_sections.py`; every other section stays the committed bytes, each on the machine
  that measured it. The whole class still runs, and the 128-bit companion (which has no section
  rules) is not regenerated with it. The benchmark workflow takes the same list as its `sections`
  input. A misspelt title is an error that lists the file's titles, since it would otherwise keep
  the old numbers without a word.
* `dev/varka_bench_pair.sh <module> <Class>` runs the class on the merge base and on the head in
  alternating rounds (the order swaps each round), takes each side's median per row and prints the
  change (+ faster, - slower, the diff tool's sign); it exits 1 if any row is slower by 10% and
  stops early within 3%. Reach for it for a claim of "no row moves", which a single regeneration
  cannot make, and for a claim near the noise (under about 1.3, the repo's own rule).
* **Both run on GitHub-hosted runners, with no laptop in the path** (VARKA-255): dispatch
  `benchmark.yml` with `pair=true` and bare class names for pairs, or without it for results
  files, and `pr=<n>` to measure a pull request of `vecbricks/varka`
  (`gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true
  -f class="A,B" -f rounds=3`). Each class is one job, six at a time; a pair's two sides share
  that job's machine, which is what makes its alternation a control, and the job probes that
  machine's datapath first (`dev/varka_datapath.sh`) and puts the verdict, the per-row table, the
  CPU and the 512:256 ratio in its summary, every round's files in its artifact. The merge base is
  taken against `vecbricks/varka`'s master even on the fork, whose `origin` master is
  apache/spark's of August; `base=HEAD` is the A/A run. A results file from a `pr` run comes back
  as the artifact with a provenance file beside it, for the author to commit; `create-commit`
  only pushes to the dispatched branch. A class whose single run takes over about fifty minutes
  on a runner (`VarkaWideKernelBenchmark`) cannot pair inside the six-hour job cap and stays a
  laptop pair. **A runner's own spread is wider than the pair's 10%**: two A/A pairs of
  `VarkaRangeFilterBenchmark` on identical code read 110% by best on one row (Xeon 6973P-C) and
  failed on another, a 20 ms row slower by 16% by best (EPYC 9V45), both rows bimodal across JVM
  forks. So a row a runner pair flags is read against that class's own runner A/A, or rerun,
  before it is called a regression; run at five rounds where time allows, and raise `threshold`
  for a class with its A/A as the reason.

Ten pairs at up to five rounds on 14 October 2026 (VARKA-322, the Java ports against their Scala
forms) say how to read the two measures on a runner. The widest change by median was 12,173% on
`VarkaMethodSizeBenchmark`, 9,505% on `VarkaSharedPrefixBenchmark`, 80% on
`VarkaUnreadLocalsBenchmark` and 68% on `VarkaLongLaneBenchmark`, while on those four classes no
best moved more than 17%, and across the ten no row was slower by both (the parity class's widest
best, 43.1%, is a port speed-up on a 64-row chunk arm, moved by both measures). The first two are
2 ms rows that run about a hundred times slower in some JVM forks, and one side drew three slow
forks of five on both classes; the third is a 1.7 MB class whose five iterations ended before C2
did in four of one side's runs; the fourth is sub-millisecond rows whose rate prints to one
decimal. A median moves on three draws and a best on one: `VarkaSharedPrefixBenchmark`'s widest
best, 17%, is one run at 17 ms where the other nine read 21 or 22, and the Java side's A/A read
16.2% by best on a 14 to 32 ms emission row of identical code. So a verdict reads both measures
and the class's own A/A, as the pair's rule already does, and a runner's median alone says
nothing. One more key that moves between machines: a case label that embeds an emitted byte
count. Four `VarkaWideKernelBenchmark` rows could not be matched between the laptop's file and a
runner's because one byte of class size per class differed between the two JDK builds or
machines; a label should name the shape, and carry such a count beside it.

## A runner pair that fails can still report a pass: three traps of the first one

The first A/A pair on a GitHub-hosted runner (VARKA-255) "passed" in five minutes having
measured nothing. Three things, each cheap to check before the next workflow that wraps a script:

* **A `run:` step without `shell: bash` has no `pipefail`.** GitHub runs an unspecified Linux
  shell as `bash -e {0}`, and only an explicit `shell: bash` adds `-o pipefail`. So
  `script | tee log` reports `tee`'s success whatever the script did; the pair's verdict is its
  exit status, and it was thrown away. Set `shell: bash` on any step that pipes the command whose
  status matters.
* **A runner VM has no `/sys/devices/system/cpu/cpu*/cpufreq`.** A loop over
  `cpu[0-9]*/cpufreq` then runs once on the unmatched glob itself; the regeneration script's
  automatic pin handed `taskset -c` the text `[0-9]*` and the first round died. Test `-d` inside
  such a loop, so a machine without the directory gets no pin rather than a nonsense one.
* **A pull request's tree carries the scripts it was branched with.** Measuring `pr=<n>` with the
  pull request's own `dev/` runs whatever version that branch has, which for a branch older than
  a script's change lacks its options. The workflow checks out its own commit's `dev/` beside the
  tree (`.varka-tooling`) and runs that against the pull request's code.

## A benchmark number is reproducible within a run and not between runs

Two regenerations of `VarkaEmitterParityBenchmark` with no code change between
them disagree on rows nothing touched: pinned, the median case moves 1.6% but 73
of 211 move more than 3% and 22 move more than 10%, the worst near 26%; unpinned
the worst is 75%. This was found by refusing to commit a regeneration whose diff
looked like a regression, and then asking what an unchanged file does.

Each candidate was measured out rather than argued out. Within-run noise: the
average iteration over the best iteration has a median of 1.007 across 207 cases
and never exceeds 1.5, so every case is tight inside its own run. The clock:
sampling `scaling_cur_freq` through six runs of one case gives 5.08 to 5.14 GHz
while that case's throughput moves 31%. Address layout: `setarch -R` does not
narrow the spread. Contention: the machine is idle.

What remains is the per-fork C2 lottery `VARKA-32.md` 11 had already traced
to JDK-8380195, "Vector API produces bimodal performance - nondeterministic C2
intrinsification across JVM forks", closed Not an Issue. Read that section
before re-deriving any of it: it also refuted buffer alignment, OSR, unroll
limits and forced inlining as levers.

**Two effects are this machine's own, and those are fixable.** The Ryzen AI 9 HX
370 is heterogeneous: four Zen5 cores at 5.16 GHz and eight Zen5c at 3.29 GHz,
on two separate 16 MB L3 slices, and an unpinned thread is rescheduled between
them mid-run. The clock is worth 1.57x, and the datapath is not the difference -
the measured ratio 1.5632 matches the clock ratio 1.5680 to 0.3%, so a Zen5c
core is a slower clock and not a narrower machine. Migration also costs L3
residency where the working set fits one slice: 154 GB/s becomes 37.7 GB/s.
`dev/varka_bench_regen.sh` now pins to the fast complex and records the pin.

**The rule.** An A/B whose arms sit in the same run is sound - one JVM, one
layout, one clock - and that is how every A/B here is built, which is why VARKA-79's arm-context pair read 0.5% and 1.4% across two runs whose absolute rates
disagreed by 75%. A number compared against a *previous* run is not sound below
the band, and the regeneration diff's 3% threshold is below the band for every
memory-bound row. Run `dev/varka_bench_repeat.sh` to measure the band before
reading a diff as a regression.

## A count of calls on an owner is not a count of the work you mean

- `VarkaEmitterTestSupport.invocationCount(bytes, method, owner)` was the natural tool
  for "how much validity work is in this method", and it cannot answer that question:
  `loadSegment` emits `VarkaVectorSupport.ofAddress` for every segment a body touches,
  in every body mode, so the count never reaches zero however much validity work is
  removed. VARKA-70's plan had registered a table of targets of "0" against it - numbers
  no run could have produced, which would have been discovered by whoever tried to
  assert them and quietly replaced with a different metric than the milestone accepted.
- The fix is an exclusion list, exact-matched (the helpers carry a lane-count suffix
  since VARKA-46, and `orValidityBitsAt` is a prefix of `orValidityBitsAt16`). The
  general lesson: when a plan registers an op count, name the owner *and* what is
  excluded, and check the tool can produce the target before the number is registered.
  `dev/varka_emit.sh` now prints the validity count beside `IntVector` and `VectorMask`,
  so the check is a command rather than an argument.
- The converse holds too: one owner can miss the work. The int lane's constant division
  runs eight of its eleven operations on `LongVector` and on `Vector` itself, so a count of
  `IntVector` calls, the test base's `laneOps`, reads it as three. A weight counted that way
  under-counts by the operations on other types. The division's register counts every
  vector type, and subtracts the body of a division by one to take out the load and the
  store (`VARKA-148.md` 2).

## An inventory made by reading is not an inventory made by counting

- VARKA-70's plan listed the consumers of a validity word in the masked body by reading the
  emitter: the root's per-group write, `IfElse`'s blend, and - the correction the review
  added - the range guards' AND with their condemning mask. Three, and the plan's op-count
  table in 3.3 was derived from the three. There is a fourth: `emitPick`'s null substitution
  reads *both operand words for the value* (`a.blend(b, ~validA)` and its mirror), whether
  or not the pick's own word is wanted afterwards. The liveness pass had it, because it was
  written from the emission sites; the registered count did not, because it was written
  from the list; and the test that asserts the table failed on `greatest(d, d2)` the first
  time it ran - 2 calls left, not 0.
- The fix that matters is not the corrected row, it is the mechanism that found it: since
  step 1 every word load goes through one call that counts, every store through another,
  and each body asserts at its end that the two sets agree. A list of consumers made by
  reading is a design aid; the count is the record. Whenever a plan registers a number
  derived from an inventory of emission sites, arrange for the emission to count itself and
  assert the number, and expect the first run to correct the plan.
- The same session had the mirror lesson from the other direction. A first version of the
  algebra-agreement check also held a word expression's *operator* to the class of the node
  owning it - an AND must be owned by a node that ANDs, an OR by a pick. Twenty fuzz jobs
  out of twenty refused it: `least(month(dayOfWeek(date_add(d, off))), weekday(datediff(
  thursdayOf(d), dayofyear(off))))` has two operands whose words are both `w_d & w_off`, so
  the pick's OR of two equal ANDs folds to that AND, and a `Least` legitimately owns an AND.
  Structural folding makes the top operator a property of the *expression*, not of the node
  that computes it. A check that reads plausibly from the emitter's own rules can still be
  wrong about what those rules produce; the fuzzer at a million iterations is the tool that
  says so before a plan does.

## A default decided from a regeneration costs a second regeneration

- VARKA-70's plan said "one regeneration, section 9 with the predictions scored; the default set
  by 6.1's rule". Those two clauses cannot both be true of one run. The committed results
  file's plain rows are, by the repo's rule, the shipped bytes; the run that decides the default
  is taken with the old default, so its plain rows are the old bytes and its variant rows the
  new; and the moment the default moves, that file's labelling is wrong - the row called
  "shipped" is the reference arm and the row called "(task N A/B)" is what ships. There is no
  way to relabel it honestly, because the two arms were not measured under the names they
  would now carry. So the sequence is: measure with the variant, decide, flip, rename the
  variant to the reference arm (VARKA-45's "validity OR-ed per group" is the model), and
  regenerate again. Forty minutes of idle machine, and the plan should budget it.
- Keep the first run's numbers out of the plan except for the few the decision rests on, and
  allowlist those with the reason: the commit that carried the first file is squashed away on
  merge, which is the provenance trap from earlier the same day. Score every prediction from
  the second file, since that is the one a reader can open.

## A number superseded inside its own PR loses its provenance when the PR squash-merges

- `dev/varka_quote_check.py` proves every number a document quotes traces to a committed
  results file, and it searches those files' git history as well as their current contents.
  That history is the branch's history only until the PR merges: vecbricks/varka
  squash-merges, so a results file that was committed and then regenerated *within one PR*
  reaches master in its final form alone, and the intermediate commit that carried the old
  number is gone. A document sentence quoting the old number was traceable on the branch and
  is an orphan on master.
- This is not a corner case, it is what the benchmark discipline produces. Re-running a base
  commit when the controls look flat but the fast rows moved (see "The benchmark controls are
  necessary and not sufficient") means committing a run and then superseding it, and the
  honest way to record the correction is to quote both numbers. VARKA-70 did exactly that for
  `date_add emitted loop, null-free` - 19227.8 against the disturbed 12754.1 - and master
  came out of the merge failing its own quote gate with exit code 2, in a PR whose own gate
  had been green on every run.
- So the check to make is on the *merge result*, not the branch: after a PR that regenerated
  a results file more than once, run `dev/varka_quote_check.py` against master. Where the
  orphan is a number the text quotes because it was wrong, the allowlist is the right home
  for it - that is what a ratchet with reasons is for - and the reason should say the
  provenance was squashed away, so nobody later hunts for a file that cannot exist.
- **And the mirror failure, which is quieter: a quote that traces perfectly and is stale.**
  The same history search that rescues a superseded number also means a document can keep
  quoting figures no current file carries, indefinitely, while the gate stays green. VARKA-64's
  plan was found this way on 11 September 2026: every one of the twelve numbers its admission
  check rested on - the guard's price from the parity files, the pre-pass's from the
  throughput files - had been regenerated away by VARKA-70, VARKA-71, VARKA-76 and VARKA-77, and the quote check
  had passed over all of them because the git history still had them. The plan read as
  current and its summary sentence, "10-15% of the one shape that pays it", had become 4.4%
  to 15.9%.
- The tool is not wrong - proving provenance and proving currency are different questions,
  and it answers the first by design. What follows is a habit rather than a fix: **before
  acting on a plan that quotes benchmark numbers, grep the files it cites for the figures it
  attributes to them.** It costs one command, it is the only way to tell a requoted plan from
  a stale one, and a plan whose *decision* rests on a number - an admission check, a
  registered prediction, a default chosen from a committed rate - is exactly where a stale
  quote does damage. A `--current-only` mode that reported quotes matching history alone
  would turn the habit into a gate, and is worth a tooling row if this recurs.
- The related trap when checking by hand: a number can appear in *some* results file by
  coincidence, so grep the file the sentence names rather than the whole benchmark directory.
  A corpus-wide search said four of VARKA-64's twelve numbers were fine; per-file, none was.

## A band says which moves to read; an invariant says which to stop the line for

VARKA-77 was opened because a kernel fell from 273 to 8.8 M rows/s at 128-bit and
the number went into three committed files with nobody remarking on it. The
instinct is to make the diff louder. That does not work, and measuring the file
says why: over ten runs with nothing changed, the parity file's median case moves
5.34% at AVX-512, its p90 22.3%, and its worst 227%. A threshold low enough to
catch a collapse flags a third of the file every time, and a reader who has
learned to discount large moves discounts the real one too.

Two different instruments, and conflating them is what left the collapse
uncaught for three regenerations:

- **The band is for reading.** It records, per case, what an unchanged file does,
  so a move can be compared against that case's own noise instead of a flat
  number. Held out, that cuts false alarms from 32.9% of rows to 5.6%.
- **The gate is for invariants.** What made the collapse different was not its
  size but that it broke something that must be true: the fused kernel became
  slower than the sixty-four separate passes it exists to beat. That is an
  assertion, it is independent of every number in the file, and walked back over
  76 committed revisions it fires three times - the collapse and the two
  regenerations after it - and never otherwise.

Two rules fell out of building them.

**A band is a threshold, so it only has to know which cases are noisy.** The
split-half check found that *which* cases are noisy reproduces strongly (worst
quartile 37 of 52 the same, against a chance of 13) while *how* noisy a given
case is reproduces weakly at the wide width (correlation 0.325). So the band
records a tier, not a spread, and does not publish precision the measurement
cannot support.

**Derive an invariant, do not assert one.** Every pair in the gate was checked
against every committed revision of its file before being written down. For the
end-to-end benchmark the direction was genuinely unknown - the debt register
records shapes where Varka loses - and measuring found 32 of 42 tables where it
wins in every revision and ten where it does not, which is a fact about the
read-back floor rather than a judgement call. A hand-written list would have got
that wrong in both directions.

## A benchmark that changes bytes per row must be a ladder, not a row count

VARKA-142 priced the 64-bit lane against the 32-bit one for eight shapes at a
million rows and read 2.74x to 3.74x, against an arithmetic prediction of about
2x. The invited conclusion - that a long lane costs three to four times an int
one - is false, and the same benchmark says so once the row count moves.

The cause is that doubling the lane doubles the working set, so the two arms are
not necessarily measured in the same place. At a million rows a two-column shape
holds 12 MB at the int lane and 24 MB at the long one, against a 24 MB L3: the
int arm fits and the long arm does not, and the ratio prices that boundary on
top of the lane. Run as a ladder - 16 384 rows (both arms in L2), 262 144 (both
in L3), 1 000 000 (the split), 8 388 608 (both past L3) - the in-cache rungs read
1.5x to 2.0x and the DRAM rung a flat 2.11x to 2.20x, which is the width and
nothing else. The 1M rung is the outlier in its own file.

So when a change alters bytes per row - a wider lane, a second column, a
different encoding - pick the rungs from the machine's cache sizes and the arms'
working sets, and make sure at least one rung has both arms on the same side of
every boundary. One row count in the middle is the one arrangement that cannot
be read, because it names the lane and measures the cache. The in-cache figures
below 2 are worth keeping for a second reason: they say a long lane group does
the work of two int groups under one set of loop overheads, so the wider lane is
cheaper than its width wherever there is issue slack to absorb it.

The same discipline one level up is `VARKA-134.md`'s partitions ladder,
which exists because one core and twelve cores are also not the same place.

## Two benchmarks of one project can need different kinds of band, not different thresholds

`dev/varka_bench_band.py` reports a per-case tier because that is what the parity
benchmark needed: over ten runs of an unchanged file, 73 of its 211 cases moved
more than 3% and 22 moved more than 10%, with a worst near 26%, so a flat
threshold would either miss real moves or cry wolf on the noisy cases, and
*which* cases are noisy reproduces well enough to act on.

The chains benchmark, measured the same way in September 2026, behaves nothing
like that: twelve runs, 24 cases, median spread 0.77%, p90 1.53%, worst 2.55%,
and not one case above 3%. The whole benchmark is one tier. Its split-half
correlation is 0.366, weaker than the parity benchmark's - and that number means
nothing here, because when every case sits inside 2.55% the ranking within the
band is noise about noise. A split-half check discriminates only where there is a
spread to discriminate.

The mechanism is the shape of the measurement, not the code under it. A chains
case is a whole Spark job over 2e8 rows, seconds long, where the per-fork JIT and
code-layout lottery averages out. A parity case is a short in-JVM loop where that
lottery is most of the variance. So before reading one benchmark's band practice
into another, measure what the other one does when nothing changes: the answer
decides whether you need tiers at all.

The second half of the same lesson is cost. Read off the committed files' own
timestamps, a chains arm takes about three minutes on this machine and a surface
arm at the committed 1e9 rows takes about 1h40m. A ten-run band is therefore half
an hour for one and seventeen hours for the other, which is why the surface's
band has to be sharded, moved to a runner, or done at a scale nobody commits -
and why "run it N times" is a plan for one benchmark and a project for another.

**The census, once every family had a band** (23 September 2026, seven files
across five families), settles what to do about the lottery in general, and the
answer is: nothing more. The instability is concentrated in the microbenchmarks
and is nearly absent from the files that carry public claims.

| file | cases | tier 0 | tier 1 | tier 2 | tier 3 |
|---|---:|---:|---:|---:|---:|
| `VarkaEmitterParityBenchmark` 512-bit | 211 | 60 | 85 | 49 | 17 |
| `VarkaEmitterParityBenchmark` 128-bit | 211 | 140 | 46 | 20 | 5 |
| `VarkaThroughputBenchmark` 512-bit | 84 | 27 | 31 | 26 | 0 |
| `VarkaThroughputBenchmark` 128-bit | 84 | 33 | 37 | 14 | 0 |
| `DateSurface` | 126 | 107 | 9 | 8 | 2 |
| `DateChain` | 24 | 24 | 0 | 0 | 0 |
| `TimeSurface` | 86 | 38 | 38 | 10 | 0 |

So **N forks per case with a median - what JMH does - is declined for this
project.** It costs N times every regeneration, and it would buy cross-run
comparability for the families that already have it while the family that needs
it most, the parity benchmark at 512 bits, is a microbenchmark whose every claim
is a within-run A/B anyway. The rule that replaces it, which is what the plans
already did in practice: absolute rates from different runs are not compared, a
number quoted across runs carries its band, a tier-3 case is not quoted at all,
and the regeneration diff is a reading aid while `dev/varka_bench_gate.py`'s
invariants are the gate.

One number in that table is worth carrying separately: the parity benchmark is
**quieter at 128 bits than at 512** - 140 cases in tier 0 against 60. Collapses
have historically been found at the narrow width not because it is less stable
but because it is stable enough for one to stand out, which is also why the two
widths need separate band files rather than a shared one.

## A kernel ratio is not an end-to-end ratio, in either direction

VARKA-142 measured what a 64-bit lane costs against a 32-bit one over memory
segments with no Spark above them: 1.5x to 2.0x while both arms are in cache, a
flat 2.11x to 2.20x once they are not. VARKA-29's plan then predicted what that
would be worth in a query - 0.45x to 0.60x of the int lane for a comparison
filter - by carrying the kernel ratio up a layer.

Measured (VARKA-144), no case meets that band, and the misses go both ways. At two
million Arrow-cached rows the long lane costs 0.73x to 0.96x of the int lane,
because the cache read, the batch machinery and the filter's plumbing are most of
the work and none of them doubles with the lane. At twenty million rows one
filter stays at 0.97x while another falls to 0.31x - below the predicted band and
below the kernel ratio - because at that scale the fast shape is fast enough for
the surviving column's compaction to dominate, and the eight-byte compaction path
is a per-row copy where the four-byte one vectorises.

Two habits follow. When predicting an end-to-end number from a kernel number,
predict the *direction* and name what else is in the query, because the fixed
costs decide the magnitude and they do not scale with the change under test. And
when an end-to-end ratio surprises you, read the executed plans of the two arms
before explaining it: here the fast and slow cases differed by one clause -
`VarkaFilterColumnarToRow (pred)` against the same with `List(<column>)` - and
that clause, not the lane, was worth a factor of ten.

## Before pricing a shape, look for the benchmark that already priced it

In one night this project measured the same shape three times and read it three
ways. A crossed experiment said "forwarding a column costs ten times"; a
five-case separation said "no - narrowing the output costs eight times"; and a
control that forced the row read-back said neither, because with `toRdd` the
narrowed and un-narrowed forms are within 1% of each other. What is actually
there is that the un-narrowed shapes stay columnar under a columnar sink and the
narrowed one does not, which is the read-back floor arriving through a plan
difference.

The first two readings were each produced by an experiment that varied one thing
and stopped. The thing that would have caught both immediately was not a better
experiment: `VarkaNarrowingBenchmark` already existed, had measured this exact
shape at three selectivities and both widths for VARKA-78, and its committed
numbers order the *opposite* way - the narrowed form slightly faster than the
two-column control. Nobody looked until after the second reading was written
down.

So: before building a benchmark for a shape, grep `sql/*/benchmarks/` and the
plans for that shape, and read the committed numbers first. If yours disagree
with a committed file, that disagreement is the finding and must be resolved
before either number is quoted - one of them is measuring something else, and
finding out which is cheaper than publishing both.

The second half of the rule is what to do once you have an anomaly: add the
control that distinguishes the candidate causes *before* writing the cause down.
Here it was one line - the same queries through `toRdd` - and it changed the
conclusion completely.

## A harness that checks how a row was produced, and never what it produced

The date-surface driver asserted a great deal per measured shape: that the plan
carried a Varka node, that no row-engine operator sat above it, that no batch
fell back, that some executor work ran, that the fixed share was under its
ceiling. It compared nothing the arms computed. A kernel that was fast and wrong
would therefore publish a rate like any other, and the run publishing it looked
exactly like a run that had not.

The differential suites do not close that gap. They cover correctness over a
thousand rows in a local session; the surface measures a different distribution,
row count, partitioning, cache format and Spark version, and it is the surface's
numbers that reach the README.

Two things worth carrying to the next harness:

- **The quantity you need is often already there and thrown away.** The driver
  had written `# selectivity:` per filter entry for months, and the table builder
  read it from every arm into one dict with `update()`, keeping the last. It was
  reading the same number from every arm and discarding all but one. Comparing
  them cost one line and was live immediately, with no regeneration.
- **Fold with a sum, not an xor, and reduce before summing.** An xor cancels, and
  benchmark data is repetitive by design - `year(d)` over a year of dates is one
  value - so equal hashes vanish in pairs and the checksum agrees for the wrong
  reason. A sum does not cancel, and reducing each hash modulo a value near 2^30
  first keeps the total inside an int64 without a check: a fold that silently
  overflows still compares equal between two arms that overflowed identically,
  so it keeps passing while meaning less than it claims.

And a rule about the check's own silence: when it has nothing to compare - an
old results file predating the line, say - it must say so. A check that silently
compares nothing is worse than no check, because the run looks the same either
way.

## Spark's benchmarks run with `spark.testing` set; a benchmark of a fallback clears it

`BenchmarkBase.main` sets the `spark.testing` system property "so the behavior between
running benchmark via spark-submit or SBT will be consistent". Under that flag several of
Spark's fallbacks are errors instead: a whole-stage codegen stage that fails to compile is
rethrown rather than run through its row-by-row operators (`WholeStageCodegenExec` guards the
fallback with `!Utils.isTesting`), and a refused subexpression or aggregate split is an
internal error rather than an INFO line. So Spark's own benchmarks never measure the
production fallback past 64 KB, and a benchmark written to measure it dies at the first
rung that crosses: `CaseWhenCliffBenchmark`'s first runner dispatch did (`VARKA-210.md`
8). The class now clears the property at the start of its suite, since the fallback is what it
measures. Under sbt the same flag is also the `SPARK_TESTING` environment variable, which a
JVM cannot clear, so such a rung still throws there; the runners' `spark-submit` path is where
the full ladder runs. The quickest local check that a benchmark's fallback arm behaves as in
production is `bin/spark-submit` from a stock distribution, not `build/sbt Test/runMain`.

The flag also changes the default of settings that decide how long a query takes to analyze and
plan: `spark.sql.analyzer.singlePassResolver.enabledTentatively` sends a query to another
analyzer, and `spark.sql.planChangeValidation` checks the plan after each rule.
`VarkaBenchmarkBase.main` turns both off, so a results file from before 25 December 2026 that
times whole short queries is no baseline for one after it. A probe with its own `main` calls
`setProductionDefaults()` first.

## A rate printed with one decimal cannot read a cold case

Spark's benchmark tables print the rate in M/s and the time a row in nanoseconds, each with
one decimal, and they are the same measurement. For a fast case the rate carries the digits;
for a cold one - a first query, a compile, a few thousand rows - the rate moves in steps of 12%
at 0.8 M/s and prints 0.0 below 0.05, where every change reads as zero or as a division by
zero. `dev/varka_bench_band.py` and `dev/varka_bench_diff.py` read each case from whichever
figure has more digits. The difference is not cosmetic: measured on the rate, three runs of
`VarkaColdStartBenchmark` put 56 of 96 cases in the quiet tier, many of them because the rounded
rate did not move at all; measured on the time a row, 36.

## Spark's codegen histograms are samples, and its TPC suites compile nothing under AQE

Two instruments that look like they answer "how large is the code Spark generates" do not,
as they stand.

* **`CodegenMetrics`' histograms keep a decaying sample.** `generatedMethodSize` and its
  siblings are Dropwizard histograms with the default reservoir: about a thousand values,
  weighted towards the last few minutes. Their counts are exact, their distribution is not, and
  after an hour of queries it describes the end of the run. For a distribution, count every
  value: `VarkaMethodSizeCensus` swaps the reservoir for an exact counter by reflection and
  keeps the counts per suite.
* **`BenchmarkQueryTest.checkGeneratedCode` finds no stage under adaptive execution** unless the
  suite carries SPARK-59764: it walks the plan with `foreach`, which stops at
  `AdaptiveSparkPlanExec`, so the TPC-DS, TPC-H and SSB suites passed while compiling nothing.
  "Total compile time: 0.0 seconds" in the suite's log is the tell. With AQE off, broadcast
  joins over the suites' empty tables generate a stub unless SPARK-59765 is there too.
* **sbt runs a suite's nested suites as separate tasks after it**, so a wrapper cannot count
  around `Suites(...)`; run the suites from inside one test instead. And `@DoNotDiscover` keeps
  a suite out of `testOnly` even by its full name; gate it on an environment variable, which
  the forked test JVM inherits where the sbt JVM's system properties do not reach.

See `VARKA-181.md` 11.

## Another engine's number is timed only on the plan it actually took

A plugin engine for Spark converts what it supports and leaves the rest to Spark,
and the query runs either way, so a run timed under its name can be Spark's
number. VARKA-202's admission check found vecruntime 0.0.3 taking every rung of
the size ladder and none of the twelve date chains, each declined for one logged
reason ("unsupported expression DateAddYMInterval"). Timed without a check, the
chains would have published Spark 4.1.3's times as vecruntime's.

So an arm of another engine gets the check `--expect-fused` gives Varka's arms,
pointed at that engine's own node: the ladder driver's `--expect-operator REGEX`
fails the run unless every case plans a node whose line matches, with no
row-engine `Filter` or `Project` above it, and writes the node it found on the
file's `# plan:` line. Take the regex from `EXPLAIN` of the engine's own plan,
since its nodes are its own (`VectorProject`, `VectorFilter`), and turn on its
fallback log to read why a case declined.

Two more things that arm needed, which the next such arm should look for first.
The engine may support one Spark line only, which then needs a stock control of
its own on that line: vecruntime supports 4.1.x, so a stock 4.1.3 arm runs beside
it. And it may leave Spark's cached table alone, which puts a different input
under its number: vecruntime reads Parquet, so what bounds its ratio to Varka is
VARKA-194's measurement of Spark over both inputs.

## An arm named for a form must set that form, not read it from the defaults

A benchmark arm labelled "unrolled driver" was `VarkaEmitOptions.DEFAULTS`, which was the
unrolled driver when the section was written. The next change made the table driver the default,
and the arm silently became the table: the committed results were still right, because they
predated the switch, but the next regeneration would have measured the table against itself
under two labels (`VARKA-190.md` 10.4). Nothing failed, because nothing checks a label.

So an arm whose name says which form it measures sets that form explicitly -
`DEFAULTS.withDriverOutputTable(false)`, not `DEFAULTS` - even while the explicit value is the
default, and a change that flips a default searches the benchmarks for arms that read it, as it
searches the suites.

## A drawing of an emitted class is a measurement at a commit, and the timing beside it has one too

The second milestone 6 post's first figure draws the class Varka emits for the size ladder's
hundred entries, dumped with `dev/varka_emit.sh` on the day the post was drafted, and the post's
section 4 called it the class the committed ladder ran. The ladder had run two days earlier, and
in between the driver from a table had replaced the unrolled driver: a dump at the ladder's
commit, from a worktree checked out there, showed 102 of the class's 104 methods byte for byte
the same and the two drivers at 5278 and 5932 bytes against 1120 and 1121
(`VARKA-181.md` 14.1). The text now says which methods are the figure's and which were not.

Emitted bytes are a measurement at a commit as much as a rate is, and the emitter moves faster
than a ladder is rerun on the machine the post quotes. So a figure that draws a class beside a
timing is dumped at the timing's commit, the one its provenance file names, or the post says
which commit it shows and what moved between; and the dump is committed beside the figure's
script with the command and the commit that produced it, so the figure cannot drift from it.
Whether the methods a change touched are the ones a quoted number ran is answered the same way:
`git worktree add --detach <path> <commit>`, `build/sbt catalyst/Test/compile`, the dump, and a
diff of its method table against today's - a quarter of an hour, against a sentence a reader
can falsify.

## A queue of benchmark arms must wait out the previous JVM's load average

- `dev/varka_bench_surface.sh` refuses to start when the one-minute load average is above 1.0,
  so that no measurement starts on a busy machine. A queue that starts the next arm the second
  the previous one exits meets its own exhaust: a JVM that ran single-threaded for two hours
  leaves the one-minute average at 1.0 to 1.1 for a minute or two after it exits. On 18 October
  2026 the milestone 7 regeneration lost its TIME surface and both JDK 17 arms that way, one
  second after the date surface ended (`VARKA-261.md` 5.5); VARKA-256 had met the same tail in
  the canary, which read 38 to 41 per cent off inside that window.
- Between arms, poll `/proc/loadavg` until the one-minute average is under 0.9 (thirty seconds a
  poll, about two minutes in practice) before the next arm; a queue script does it once in its
  `run` step and the surface script's own gate then passes. Do not pass `--force` to get past it:
  `--force` says the machine is not in its measured state, and the file records that.

## A full-load night flips the power profile, and a regeneration after it measures the profile

- On the night of 3 October 2026 twenty test JVMs ran on the laptop with its 100 W charger
  attached. The battery, charged to its conservation threshold by 02:00, discharged under the
  load while plugged in - 78% at 07:33, 21% at 10:15, 7% at 11:50 - and at 06:57
  `power-profiles-daemon` (0.30, `battery_aware=true`) switched `performance` to `balanced` and
  did not switch back when charging resumed. The first regeneration of the wide-kernel
  benchmark that day ran under `balanced` and was thrown away; every committed laptop file says
  `profile=performance` in its provenance, and a file that says `balanced` is not comparable.
- Before an unattended full-load window, read `powerprofilesctl get` and the battery's status;
  keep the load within what the charger sustains (the eight-thread pinned benchmark is fine,
  twenty JVMs are not) or have the queue pause while the battery reads `discharging`; and read
  the profile again before and after any regeneration. Report a change rather than fix it: the
  machine's power settings are the owner's.
- The companion mistake, the same morning: `dev/varka_bench_regen.sh` exited 0 while the
  benchmark JVM had died in one section, and the file it wrote was missing that section's rows.
  A regeneration is checked by reading every section of the file it wrote, never by the
  script's exit code.

## A cold comparison prices two things, and a baseline that hashes its subtree flatters whatever replaces it

VARKA-291 compared the IR's storage layouts on a fresh JVM and warm. Two traps, both settled by
measurement.

- The first records baseline memoized an analysis by the records' own `hashCode`, which walks the
  whole subtree on every lookup, so every flat layout beat it by 3 to 250 times. The real pass has
  no such memo; the same pass keyed by node identity is the fair baseline, and against it the
  cold win mostly disappeared. Name which baseline a ratio is read against, and build the fairer
  one before quoting the larger gap.
- "Cold" is a one-time cost (class initialization, the FFM machinery: 7 to 8 ms on a 46-node
  graph) and the cost of code the JIT has not yet compiled (an interpreted `VarHandle` access is
  slower than an array load: the FFM layout's cold analyze was twice the columns'). A warm-up on
  another graph removes the first and not the second; only rounds of the real work remove it.
  After 3,000 rounds every flat layout beat records, and between 30 and 300 rounds the FFM layouts
  were mostly 1.2 to 1.7 times slower than records. Measure the warm-up the production path
  actually gets, not "cold" and "warm" alone (`VARKA-291.md` 9.6, 9.7).

## A Java benchmark extends `BenchmarkBase` and declares no `main`

VARKA-224. Spark's `BenchmarkBase.main` is an instance method, so a Java subclass cannot add the
static `main` a Scala `object` gets for free: javac refuses a static method that hides an instance
one. It needs none. JDK 25's launcher calls an inherited instance `main(String[])` when a class
declares no static one (JEP 512), and `build/sbt "<module>/Test/runMain <class>"` forks through
the launcher (`fork := true` in the test settings), so Spark's own `main` runs and names the
results file from the Java class's simple name as it does for a Scala benchmark. Restating that
`main` in Java would have put the file-name rule, which the regeneration scripts depend on, in two
places. Only an unforked sbt `run` misses the method. `VarkaBenchmarkBase` in the catalyst test
tree is the adapter: `section(title, Runnable)` and a builder for Spark's `Benchmark` whose cases
are `IntConsumer`s, with Spark's class still timing them and writing the table.

## After a warm-up's `RELEASED` verdict, the "once compiled" rows measure the row engine

From VARKA-322 (17 October 2026, the last section of `VARKA-322.md` 9, row 322's marker and the
pairs of #900). `VarkaColdStartBenchmark`'s warm-up arm reports a verdict per shape: `COMPILED`
when the background warm-up saw the kernel stop allocating within its 60 seconds, `RELEASED`
when it gave the shape up. A released shape's batches keep taking Spark's row path, so every
"once compiled" row after it times vanilla Spark's code under Varka's name, and a pair reads its
two sides moving in both directions by tens of per cent with the code unchanged.

* The Java port's comparison runs, on three loaded cores, read `COMPILED` on one side and
  `RELEASED` on the other in four lines of the cold-start runs, in both directions, and the full
  cold-path run read `RELEASED` at every rung on both sides: the kernel's C2 compile competes
  with the queries' own.
* On a 4-core GitHub runner (#900) the warm-up reached `COMPILED` on 20 of 25 shapes in three of
  four JVMs and on all 25 in the fourth, and the steady-state rows moved from 70 to 3,876 ms
  between JVMs for the same code (`m10/SCOPE.md` item 103).
* So read the verdict column before any row of a cold-start table, and read a row whose verdict
  is `RELEASED` as a measurement of the row engine: a pair with a `RELEASED` side is neither a
  regression nor a win, and the cold-start headline is quoted with that spread stated. It is
  the-jit.md's "the Varka arm times vanilla" trap in another form: there a guard sent every batch
  to the row path, here the warm-up's deadline does.

## Spark's codegen cache: what a compile count and a cache hit measure

From VARKA-258 and VARKA-259 (October 2026, `VARKA-258.md` 9 and `VARKA-259.md` 9), which
measured Spark's code generator for two posts. Five facts anyone timing Janino against Varka
needs first:

* **A stage compiles twice in local mode.** `CodeGenerator`'s cache is keyed by the compiling
  thread's class loader as well as the source (SPARK-44795), and a task runs under the executor's
  loader, so one new literal costs three classes: the stage on the driver, the stage again in the
  task, and the cached table's batch filter, which holds the value too.
* **A `CASE WHEN` stage is compiled while its code is generated**, to decide whether to split it
  (SPARK-33301), so a timed compile of its source afterwards is a cache hit. Cold-compile rows
  use projections and aggregates.
* **The cache evicts per segment.** Guava's cache evicts within each of its four segments, so at
  three classes a query the 100-entry cache holds about 30 queries, not 33, and a loop one query
  larger evicts each class just before it is needed: all 150 of a second loop compiled again.
* **A cache hit is not free.** Spark generates the source again on every call, and at 16 and 64
  `IN` entries that alone costs about what a cold Varka build does. Before timing a list against
  Janino, check that Varka fused the whole of it (the check prints the declines by position): a
  partial kernel against a whole projection compares nothing, and the first int list did not
  compile, since a checked multiply whose operands did not rule out overflow was declined then
  (a checked int multiply fuses with its check since VARKA-95).
* **Say which machine, and which warm-up.** The laptop's Janino cold row took its literal from
  the iteration index, which is -1 through the whole warm-up, so Janino's own code reached the
  timed compiles barely JIT-compiled; the runner's rows, warmed on hundreds of compiles, read
  four to six times faster, with the different machines as the other part of the gap. A hosted
  run cannot pin its CPU (one run's two attempts landed on two EPYC models), so the CPU is
  recorded per attempt, and relative columns measured on different machines are never compared.

## An Arm benchmark is a dispatch of `benchmark.yml` with `runner=ubuntu-24.04-arm`

The benchmark jobs run on `ubuntu-latest` unless the dispatch names a `runner`. Name
`ubuntu-24.04-arm` for GitHub's Arm pool, a Neoverse N2 or, since December 2026, a Neoverse V3,
both with 128-bit vectors only, and, for a
Spark class, set `generate-tpcds` to false (the TPC-DS
data job stays on `ubuntu-latest`; a Varka class skips it by default). `dev/varka_datapath.sh` reads the model from `lscpu` there, since an aarch64
`/proc/cpuinfo` has no `model name`, and does not run the width probe, whose 128/256/512 comparison
has nothing to measure on a 128-bit core; the summary then reads `n/a` for the lanes, the control
and the ratio. A result is comparable only with another of its own CPU class, on Arm as on x86: an
N2's file is named `arm` and a V3's `neoverse-v3`. For a before and after use the pair job, or
name the CPU with `expected-cpu`.

## A probe pass whose fused control loses is not read

VARKA-613. On a laptop shared at a load of 30 to 60, `VarkaPartialProjectionProbe`'s no-null pass
read its control, `extract(DAY FROM dt)` alone, at 0.8X to 0.9X in all three runs, against 3.9X on
the runners, while every nulls pass read it a win. The two readings that contradicted the rule
finally chosen both sat in those passes, each with a row arm far slower than the same query at the
other density. So a probe carries a control that fuses whole, the rule for which passes count is
written before the run (a pass counts only where its control reads as the runners read it), and a
shape is read only across the passes that count. The same task found that an Arrow-cached
`InMemoryTableScanExec` under a row parent gets no `ColumnarToRow`: it produces rows as well as
batches, so `ensureOutputsRowBased` leaves it alone, and Spark's row path reads that cache as rows.
A plan meant to be "Spark's" over such a scan is the projection directly over it.

## A dispatch of Varka classes only skips the TPC-DS data job

`benchmark.yml`'s benchmark jobs wait for the TPC-DS data job, which took 8.6 to 13.1 minutes and
one more runner in three Varka dispatches of November 2026 (`plans/m8/VARKA-571.md` 2), and no
Varka benchmark reads that data: the two that name TPC-DS build `modified-q3`'s filter over a
synthetic column. So `matrix-gen` skips the data job when every class in the list is a Varka
one - each alternative of a glob's `{a,b}` has a last segment starting with `Varka`, as in
`VarkaDecimalBaselineBenchmark`, `*.VarkaDecimalBaselineBenchmark` or `{VarkaA,VarkaB}Benchmark` -
with no flag to remember. `*`, any Spark class, and a list mixing one in keep the data, and
`generate-tpcds=false` still turns it off for any list. A Varka benchmark that comes to read
`SPARK_TPCDS_DATA` breaks the rule: it would run without the data and fail at its first read, so
dispatch it beside a Spark class that needs the data, or teach `matrix-gen`'s matcher its name.

## Three ways a benchmark times work it did not mean

Each published or nearly published a wrong number in milestone 8, with every answer correct.

* **A DataFrame reused across `collect()` calls** (`m8/VARKA-765.md` 9). Spark 4.2 reuses AQE's
  materialized query stages, so every pass after the first does no row work; the first 9V45 run
  read negative costs. Build the DataFrame afresh each pass.
* **A class check and a timed arm reading two plans** (`m8/VARKA-613.md`). `requireBaseline` read
  `executedPlan()`, whose root consumes rows, so the decline fired; the arm was timed through a
  `noop` write, which the rule treats as a columnar consumer, so the kernel still ran. A decline
  (#1619) was credited with a gain its own benchmark never exercised. Check the plan the timed
  action runs.
* **An empty scan** (`m8/VARKA-549.md`). The in-memory scan prunes a cached batch by its
  statistics, so `IS NULL` over a column whose batches hold no null keeps none; both arms read the
  same 178 M rows/s, so two sections had timed nothing since they were added. Two arms at one identical rate is the tell; count the kernel's
  batches, not the plan's class.
