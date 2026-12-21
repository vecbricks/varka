# VARKA-765: measure Varka's math ports beside Gluten and Comet at function level

## 1. Where this came from

The owner asked for Varka's double math functions to be compared, function by function, with
Gluten (Velox) and Comet (DataFusion). VARKA-764, a sibling row in flight, measures Varka's twelve
fdlibm ports at the kernel level on Spark 5.0-SNAPSHOT. This row measures the SQL-level per-row
cost of the same functions on the last Spark release both plugins load on.

## 2. The admission check, done

The study loaded each combination on an x86 laptop (JDK 17 and 25); the result decides the version.

| combination | result |
|---|---|
| Spark 4.2.1 stock | runs; `Project` over `FileScan parquet` |
| 4.2.1 + Gluten 1.8.0 | runs; `ProjectExecTransformer` over `FileFileSourceScanExecTransformer`; answers identical; shim warns runtime 4.2.1 against tested 4.2.0; ANSI must be off |
| 4.2.1 + Comet 1.2.0 | runs; `CometProject` over `CometNativeScan`, seven native expressions; `spark.comet.shuffle.enabled=false` required; answers differ at about 1e-8 |
| 4.3.0 + Gluten 1.8.0 | fails at driver plugin init (`NoSuchMethodError` on `StaticSQLConf$.UI_RETAINED_EXECUTIONS`) |
| 4.3.0 + Comet 1.2.0 | loads partly, but a Parquet query fails at execution (`NoSuchMethodError` on `FileSourceScanExec.copy`) |

So the arms run on 4.2.1; 4.3.0 and Varka's 5.0-SNAPSHOT are excluded.

## 3. The design

### 3.1 The arms and their configuration

One 2,000,000-row Parquet table; each arm is a fresh `spark-submit` on `local[2]` under JDK 17.
`spark.sql.ansi.enabled=false` is set on every arm, as Gluten requires and for one semantics.

| arm | what runs | configuration that differs |
|---|---|---|
| A `stock` | stock Spark 4.2.1 | none |
| A/A `stock-aa` | stock Spark 4.2.1, a second JVM | none; the pair bounds the machine's noise |
| B `gluten` | 4.2.1 + Gluten 1.8.0 | `GlutenPlugin`, off-heap 2g, backend `velox`, the bundle on `--jars`, no ColumnarShuffleManager |
| C `comet` | 4.2.1 + Comet 1.2.0 | `CometPlugin`, off-heap 2g, `comet.enabled`/`exec.enabled`, `comet.shuffle.enabled=false` |

### 3.2 The expressions, control and input classes

Every measured query is `sum(f(x))`; the control is `sum(x)`, timed in the same round. **Each pass
rebuilds the DataFrame**, because a reused DataFrame lets Spark 4.2 reuse AQE's materialized query
stages and the later passes do no row work (section 9). The cost is the median of the interleaved
pairwise differences, `(measured_ms - control_ms) * 1e6 / rows` (`min_pair` kept beside it),
so the scan and aggregate bound away and no outlier pass sets the reading. Functions: `sinh`, `cosh`, `tanh`, `exp`, `expm1` and
`sinh(x)+cosh(x)+tanh(x)`.

| class | share | value |
|---|---|---|
| ordinary | the rest | `x` in `[-10, 10)`, `(id mod 2000)/100 - 10` |
| special | exactly one row in 64 | rotation of NaN, `1e308`, `-1e308`, `+inf`, `-inf` |
| null | about one row in 10 | `NULL`; the multiples of 10 that are not special |

`dev/varka_accel_bench.py make-data` writes the table.

### 3.3 Downloads and provenance

No download runs before its sha256 is checked against the study's value; the value is written into
each results file.

| artifact | URL | sha256 |
|---|---|---|
| Spark 4.2.1 | `https://archive.apache.org/dist/spark/spark-4.2.1/spark-4.2.1-bin-hadoop3.tgz` | `8766fd9132079ddf3f0b54a51796d05bf442871c62a51374ca9e18d345bb2bd6` |
| Gluten 1.8.0 | `https://archive.apache.org/dist/gluten/1.8.0/apache-gluten-1.8.0-bin-spark-4.2.tar.gz` | `05f3354fc7eb11bbec62060ee6a9209303d0c2f8e308328241f63d395b7abd6a` |
| Comet 1.2.0 | `https://repo1.maven.org/maven2/org/apache/datafusion/comet-spark-spark4.2_2.13/1.2.0/comet-spark-spark4.2_2.13-1.2.0.jar` | `ea5d1caba4db6b16e86c31aa0694ea1330a8faaec58d44856df425adf5f7fe86` |

### 3.4 What the run writes

One `VarkaAcceleratorBenchmark-spark421-<arm>-r<k>-jdk17-runner-<cpu>-results.txt` per arm and
launch (part 765d, section 11; 765a ran each arm once) and one summary; the template is `VarkaAcceleratorBenchmark-template-results.txt`.

| column | what it is |
|---|---|
| `control_ms`, `measured_ms` | the minima of the interleaved passes |
| `per_row_ns` | median pairwise `(measured_ms - control_ms) * 1e6 / rows`, in ns/row |
| `min_pair` | the smallest pairwise difference, a second reading |
| `engaged` | yes/no when the arm's own projection or aggregate carries the function; `n/a` for stock |
| `answer` | non-null count and sum of finite results; the timed sum is NaN by design, so this is the A/A checksum |

Each file names CPU, JDK, datapath, Spark, plugin version, URL, sha256 and config, records the
control's and the composition's plans (with `Project`/`Exchange`/`Transformer`/`Comet`/`Scan`), and
keeps the per-pass timing trace. The summary fails the run when the A/A pair exceeds 3 ns/row or a
cost is not positive. A Varka column comes from a named VarkaHyperbolicPortBenchmark file (the
committed example is the EPYC 7763 file of rows 752 and 753; VARKA-764's own run lands separately);
unnamed, it reads exactly `Varka: from row 764's run, not this workflow`, and the composition says
no single-kernel reading exists. An arm that cannot run writes its exact error, never a number.

### 3.5 What is deliberately unchanged

`benchmark.yml`, the post and the compiler are untouched; VARKA-764's harness is a sibling row
this workflow only reads, and no generated Varka file moves.

## 4. Files

| file | what |
|---|---|
| `.github/workflows/varka-accelerator-benchmark.yml` | the arms, A/A, sha256 checks, gate, artifact, optional commit |
| `dev/varka_accel_bench.py` | make-data, one-arm measurement, the arm loop, the summary |
| `sql/catalyst/benchmarks/VarkaAcceleratorBenchmark-template-results.txt` | the per-arm results shape |
| `sql/varka/plans/m8/PLAN.md` row 765; `sql/varka/.agents/tools.md` | the row and the tool index |

## 5. Tests, and what each is for

There is no JVM test: the workflow is its own check.

- **sha256 check**: a substituted or truncated download fails before a JVM starts.
- **datapath gate**: the machine is recorded and named; `expected-cpu` can fail it early.
- **fresh query per pass**: each timed pass rebuilds the DataFrame, so AQE re-executes it.
- **A/A pair**: two stock JVMs bound the noise, and a pair over 3 ns/row or a non-positive cost
  **fails the run**.
- **`engaged` column**: a plugin node is believed only when its line names the function; a plain
  `Project`/`Aggregate` naming it is a fallback. The `selftest` subcommand holds both plans as
  fixtures.
- **answers and errors**: the A/A checksums must be identical; a failed arm records its error.
- **placeholder**: a Varka cell with no named file is marked, never fabricated.

## 6. The measurement

Dispatch on a qualifying host: an EPYC 9V45 for AVX-512, a 7763 for AVX2. The run commits when
`create-commit` is set and the summary passed; otherwise it uploads.

### 6.1 Predictions, registered before the run

1. Gluten takes the projection for `exp`, `sinh`, `cosh`, `tanh`; `expm1` may fall back.
2. Comet takes the scan, projection and aggregate; its cost is below stock for all five.
3. The A/A difference is below 3 ns/row; over it the run fails rather than printing noise.
4. The composition's cost is not the sum of the three, because the engines fuse differently.

## 7. Risks and caveats

1. **Different Spark versions and input classes.** The arms run on 4.2.1; Varka is 5.0-SNAPSHOT and
   does not. The Varka column is a kernel-level ns/row from another JDK and host and its ordinary
   class, while the arms measure the mixed table; this compares per-row function cost, not
   identical measurements.
2. **Comet is not bit-exact.** Its answers differ at about 1e-8; the checksum is compared only
   within the A/A pair, so a cross-arm difference is expected.
3. **No per-function AVX-512 claim.** The workflow does not read either plugin's generated code;
   AVX-512 instructions in a binary do not show that these kernels use them.
4. **Gluten's tested release is 4.2.0.** It runs on 4.2.1 with a shim warning in the job log; the
   results file records the plugin version, not the warning.
5. **Local mode and a pool miss.** Gluten uses no ColumnarShuffleManager and Comet its shuffle
   off; this query has no shuffle. An unexpected CPU is named by its provenance and rerun.

## 8. Sequencing

The plan and row, then the tool, workflow and template with their checks, then the gate. After the
pool frees the dispatcher runs it on the two hosts, and the run commits the results.

## 9. Outcome

**The first 9V45 run (48875552800) is invalid; its numbers are not used.** Every cost was negative
and the stock A/A differed on `cosh`, though the provenance, sha256, `engaged`, identical
`n=1806250` answers and CPU were right. Reproduced on the laptop: the control stayed slow across
its passes while later queries fell, and the decisive test was a Python UDF whose first pass took
seconds and whose later passes took milliseconds. **A DataFrame reused across `collect()` calls
lets Spark 4.2 reuse AQE's materialized query stages, so every pass after the first does no row
work.** The minimum of the rounds was a minimum over stage-reuse overhead, and the control's first
real execution was also the coldest.

The fix rebuilds the DataFrame every pass, warms all queries, interleaves control and expression
in alternating order over an even count, takes the median pairwise difference, masks NaN with
`isnan`, records both plans and the per-pass trace, and fails the run when the A/A pair exceeds
3 ns/row or a cost is not positive. The laptop development validation at 2,000,000 rows, six
rounds, is `sql/varka/plans/m8/results/VARKA-765-laptop-validation.txt`: every cost positive and
the answers identical, but its A/A pair exceeded the bound on a loaded laptop, so it records the
method and not a result. The 9V45 re-run through `stop-after=run` is what the table awaits; the
first 9V45 run on this method (48880770910) measured on the right host with positive costs but
failed the A/A bound on `cosh`, so its table is not used either.

Done-when: each results file names CPU, JDK, Spark, plugin version, URL and sha256; the A/A pair
bounds the noise; a failed arm records its exact error.

## 10. Part 765b: the haversine query and an exactness count

**What it adds.** Two things on top of 765a's arms: the haversine distance
`2 * R * atan2(sqrt(a), sqrt(1 - a))`, `a = s1*s1 + cos(lat1)*cos(lat2)*s2*s2`,
`s1 = sin((lat2-lat1)/2)`, `s2 = sin((lon2-lon1)/2)`, `R = 6371.0` km (row 770b's
`VarkaHaversineBenchmark`), measured in every arm; and, per arm and expression, how many rows
come back with bits other than stock Spark's and by how many ulps.

**Why.** The haversine query mixes `sin`, `cos`, `sqrt` and `atan2`, so it asks the question
the five hyperbolic functions cannot: does Velox or Comet take the whole expression natively, or
does one function (`atan2` is the likely one) send the project back to Spark? And a speed
comparison between engines that return different bits is a comparison of different answers. Varka
returns vanilla Spark's bits by default; the exactness column says what the other two engines
give up, in rows and ulps, beside the cost.

### 10.1 The input classes

`make-data` writes three tables under one root: `x` (765a's table, now with an `id` column that
the timed queries never read, since Parquet prunes it), `world` and `near`, each `id` plus the
DOUBLE columns `lat1, lon1, lat2, lon2` in radians. `world` is any two points (latitude in
[-90, 90), longitude in [-180, 180) degrees); `near` is a point (latitude in [-80, 80)) and a
second at a random bearing and a distance in [0, 1) km from it, the same ranges and formulas as
row 770b's classes. The draws are Spark's seeded `rand` (seeds 770 to 777) over two fixed
partitions, so a rerun writes the same table; they are not the numbers of that class's
`SplittableRandom`, so the classes agree in distribution, not row for row. The table is written
once per run, in the same step as `x`.

### 10.2 The measurement

`haversine-world` and `haversine-near` are two more queries in the same loop: `sum(haversine)`
against a control that reads the same four columns, `sum(lat1+lon1+lat2+lon2)`. The control is
not `sum(x)`: four columns cost more to scan than one, and the control must pay what the
measured query pays so only the expression's work remains. The `engaged` column uses the rule
of 765a with one change: every function the query is made of must be native. A function named
only by a plain Spark `Project` or `HashAggregate` makes the whole query a fallback, since that
project then runs in Spark; a plugin line naming it, such as the partial aggregate, counts even
when the final aggregate Spark keeps after the exchange names it as well. Each arm's file also
records `haversine native: atan2=... sin=... cos=... sqrt=...`, each function looked up alone in
the plan, and the haversine plan.

**The plan is read after one execution.** 765a read the plan of a query it had not run. Under
AQE a plugin's columnar rules apply as the stages are created, so the unexecuted plan prints
Spark's row operators and `engaged` reads `no` for Gluten even when it ran natively (the laptop
run for this part showed it: the hyperbolic plans were `HashAggregate` over `FileScan`). The
tool now runs the query once, reads the final adaptive plan and drops the initial plan that
Spark prints after it.

**The A/A bound for haversine.** 765a's bound is 3 ns/row. The haversine queries cost tens of
ns/row, where a few percent of ordinary noise is already more than 3 ns, so their bound is 5% of
the dearer stock reading, or 3 ns/row if that is larger; the five hyperbolic functions and the
composition keep 3 ns/row. A value-write failure after the timing keeps the arm's timings and
leaves the arm with "no values", which the exactness table reads as no reading.

### 10.3 The exactness method

After the timed passes each arm writes, per expression, `(id, v)` to Parquet: the row's value,
not its aggregate. The last step of `run-all` is one stock `spark-submit` (`exactness`) that
reads every arm's values beside the stock arm's, joins on `id` (full outer, so a lost row
counts), and counts the rows where the two differ:

- the raw bits differ: `java_method('java.lang.Double', 'doubleToRawLongBits', v)`, since Spark
  SQL has no bit cast and this call does not canonicalize a NaN;
- NaN equals NaN whatever its payload, a null matches only a null, and a missing row differs;
- the largest distance in ulps, over rows where both values are numbers: the bits mapped to a line
  that is monotone in the double (a negative's bits are counted down from the sign bit, so
  `-0.0` and `+0.0` meet at zero) and the difference taken as a `decimal(25,0)`, which does not
  round; a differing row with a NaN, a null or a missing side has no distance and is counted in
  `non_numeric`.

Why in Spark and not in the arms: the arms run different JVMs, so a diff needs both outputs on
disk, and a Spark join is the one tool all three share. Why through Parquet: it keeps a double's
bits (a NaN is the one value Parquet may canonicalize, and NaN equals NaN here). The stock
`stock-aa` arm must show 0 differing rows on every expression, or the summary fails
(`exactness A/A`): two stock JVMs agree bit for bit, so a difference there is a defect of the
method, not a finding. Gluten and Comet differing is the result, not a failure.

### 10.4 Varka's cells

The summary's Varka cell for each haversine row is a committed `VarkaHaversineBenchmark`
reading when the dispatcher names the file (`varka-haversine-results`), `call <ns> / port <ns>`:
the per-lane `atan2` call and the fdlibm port, in ns per row; blank writes `Varka: from row 770b's
VarkaHaversineBenchmark, not this workflow`. Varka's exactness is stated, not measured here: 0
differing rows by construction, because `VarkaHaversineBenchmark` fails its own run on any row
whose raw bits differ from vanilla Spark's before it times anything. The same caveats as 765a
hold: Varka is Spark 5.0-SNAPSHOT on another JDK and host, so the cell compares kernel cost per
row, not an identical measurement.

### 10.5 Dispatch

Workflow `varka-accelerator-benchmark.yml`, `stop-after=run`, `expected-cpu="AMD EPYC 7763"`,
`rows=2000000`, `iterations=6`, `varka-haversine-results` the committed
`VarkaHaversineBenchmark` file when row 770b has one, and `create-commit` as for 765a.

### 10.6 Laptop validation

`results/VARKA-765b-laptop-validation.txt` records a 200,000-row run of the four arms on the
laptop: that the arms engage, that the A/A pair shows 0 differing rows, and which functions fall
back. It checks the workflow's logic, not timing; no timing from it is evidence.

## 11. Part 765d: the A/A check on medians, and the CPU retry

**Why.** On an EPYC 7763 (run 50555378297) the stock-against-stock-aa control failed its
3.0 ns/row bound twice: 10.7 on `exp` in attempt 2 and 8.8 on `expm1` in attempt 3. The signs were
mixed: stock against stock-aa read 13.2 / 2.5, then 8.9 / 10.7 on `exp`, and 8.0 / 14.3, then
13.3 / 22.1 on `expm1`. Neither arm is slower than the other by a constant, so this is variance
between JVM launches, not drift. And on 20 December the 9V45 accelerator run 50555380819 was
handed a Xeon 8573C, a Xeon 6975P-C, a 9V74 and others six times, which no rerun by hand can
beat.

### 11.1 Answer 29(a): change the method, not the bound (owner, 20 December 2026)

Each arm was one `spark-submit`, so one launch was one reading. Now `run-all` takes `--launches N`
(the workflow input `launches`, default 3) and runs N cycles of the four arms, in the order
stock, stock-aa, gluten, comet, stock, stock-aa, ... Stock and its twin alternate, so a slow
stretch of the machine falls on both. Each launch writes its own file,
`VarkaAcceleratorBenchmark-spark421-<arm>-r<k>-jdk17-<slug>-results.txt`, with the per-pass trace
as before; the first launch alone writes the per-row values the exactness step diffs (they do not
change between launches).

`summarize` takes each arm's launch files (`--stock 'stock-r*...'`, a pattern with a wildcard is
expanded) and `--launches N`, and fails when an arm has another count of files. A cell is the
median over the launches, so **the A/A check, the table, and so the comparison of Varka against
Gluten and Comet, all read the same medians**: Gluten and Comet are launched as often as stock.
A function missing from any launch is an error for the arm, not the median of the others;
launches that disagree on `engaged` read `mixed`, and on the answer checksum fail the A/A
answers check. The A/A section also prints each stock arm's largest spread (max minus min) over
its launches, so the method's own noise is on the page. The spread is informational: the check
fails only on the difference of the medians, and `launches` is capped at 5 for the job's
180-minute timeout (a timeout is not retried: the retry reruns only a CPU mismatch). A function a
plugin took in some launches only is listed as such and not as left to Spark.

**The bound stays 3.0 ns/row** (5% for the haversine queries). No run of the new method exists
yet, so there is no spread to argue for a change; the spread lines are what the first run reads.
If a run's spread says 3.0 is wrong for medians of three, that is a report to the owner, not an
edit.

**Cost.** Twelve launches instead of four: eight more. A launch is a JVM start, three warm-up
rounds of the nine queries and six interleaved pairs of each. It is not measured; the estimate is
two to four minutes, so the run is about 16 to 32 minutes longer, against the job's 180-minute
budget. If a Gluten or Comet launch took 10 minutes, three cycles would still end near 90 minutes
and five near 150, inside the timeout, which is why 5 is the cap. The first run reads the real
figure from the log's timestamps, and `launches=1` restores the one-launch cost.

### 11.2 Answer 30(a): the CPU retry reaches the accelerator workflow

`varka-bench-cpu-retry.yml` also starts on a finished run of "Varka accelerator benchmark", and
`dev/varka_bench_cpu_retry.py` keeps, for each workflow file it reruns, the CPU-check step and the
names of the jobs that run it. The accelerator's gate step, "Gate - record this machine", runs
`dev/varka_datapath.sh` with `--expected-cpu`, which prints the same error annotation,
`CPU mismatch! Expected '<cpu>' but got '<cpu>'`, so the accelerator needed no change: the tool
recognises the failure the way it does `benchmark.yml`'s, as a failed first step of that name
whose check run carries the annotation. Any other failure, the A/A check (a failed `Summarize`
step) among them, a cancelled or timed-out job, or the gate failing without the annotation, is not
rerun. The rerun carries the dispatch's inputs, `expected-cpu` included, and the cap is six
attempts. The tool's selftest holds the four cases and the names this coupling reads from the two
workflow files.

765d built on `varka-765d`.

## 12. Part 765e: more rows, one launch

**What 765d's medians did not cure.** The first run under 765d's method, 50612731038 on an EPYC
7763 (three launches of every arm at 2,000,000 rows, six interleaved rounds), failed the A/A check
again: the medians of stock and stock-aa differed by 10.3 ns/row on `haversine-near` against the
3.0 bound, and `sinh`, `exp` and `composition` were over it too, with every answer identical. The
noise sat inside one launch: `exp`'s paired differences in one stock launch ran from -16.9 to
+32.7 ms, which at 2,000,000 rows is -8 to +16 ns/row. A median over launches cannot remove noise
that every launch carries.

**The diagnostic.** One dispatch, 50619136230, at 20,000,000 rows, twelve rounds and one launch,
landed on an Intel Xeon Platinum 8370C and passed: the largest A/A difference of the medians was
1.1 ns/row (`exp`), and the answers were identical. Ten times the rows cut the gap about tenfold,
so the noise is a fixed cost per query spread over the rows, not the runner. The run took 22
minutes against 11 for the failing one.

**Answer 39(a), 20 December 2026.** The workflow's defaults become 20,000,000 rows, twelve rounds
and one launch, the configuration that passed. The tool's own defaults stay (2,000,000 rows, three
launches) for laptop use, and `launches` keeps its cap of 5. Nothing else changes: the bound, the
median method and the CPU retry are 765d's.

**What is left.** The first EPYC run under the new defaults confirms the fix on the hosts the
comparison quotes, the 7763 and the 9V45; a failure there is a report to the owner, not an edit.

765e built on `varka-765e`.

## 13. The runs under 765e's defaults, 21 December 2026

Two dispatches of the workflow at its defaults (20,000,000 rows, twelve rounds, one launch,
`stop-after=run`), both status PASS, committed as the run's own files plus one provenance file each
(`VarkaAcceleratorBenchmark-spark421-jdk17-runner-epyc7763-provenance.txt` and `...-epyc9v45-...`):

- EPYC 7763: run 50645737583, attempt 3, master `99f18a46bb4`. A/A largest difference of the
  medians 1.131 ns/row (`exp`).
- EPYC 9V45: run 50696556121, attempt 2, master `f96bd8bb7d6`. A/A largest difference 1.524 ns/row
  (`haversine-near`).

Both read the stock arm as the reference; the Varka column is the marked placeholder, since no
VarkaHyperbolicPortBenchmark or VarkaHaversineBenchmark file was named. Cost in ns/row, medians:

| function | 7763 stock | 7763 stock-aa | 7763 gluten | 7763 comet | 9V45 stock | 9V45 stock-aa | 9V45 gluten | 9V45 comet |
|---|---|---|---|---|---|---|---|---|
| sinh | 30.677 | 31.241 | 9.601 | 7.996 | 20.642 | 19.996 | 5.960 | 4.109 |
| cosh | 25.993 | 25.906 | 6.023 | 3.813 | 16.908 | 17.237 | 3.708 | 2.197 |
| tanh | 31.602 | 30.833 | 9.717 | 7.366 | 20.787 | 20.566 | 5.396 | 3.852 |
| exp | 6.045 | 7.176 | 4.625 | 1.490 | 2.721 | 3.674 | 3.401 | 1.403 |
| expm1 | 14.425 | 14.090 | 7.207 | 4.681 | 6.168 | 6.948 | 4.506 | 2.797 |
| composition | 88.240 | 88.326 | 22.087 | 19.885 | 60.089 | 61.187 | 13.010 | 10.565 |
| haversine-world | 57.526 | 56.775 | 42.508 | 88.966 | 33.714 | 32.774 | 28.770 | 61.367 |
| haversine-near | 46.936 | 46.034 | 32.462 | 71.275 | 25.587 | 24.063 | 21.798 | 50.848 |

Exactness against stock, identical on both hosts (rows differing / largest ulps, Gluten and Comet
alike): `sinh` 20000 / 1 (`tanh` 20000 / 2), `cosh` 1700000 / 1, `exp` 1855000 / 1, `expm1`
10000 / 1, composition 965000 / 8192, `haversine-world` 2982347 / 99, `haversine-near` 4327957 / 5;
stock-aa 0 / 0 everywhere.

**The done-when, clause by clause.** (1) *Each arm's committed results file names CPU, JDK,
Spark, plugin version, URL and sha256*: the stock, stock-aa, Gluten and Comet files of each host
carry all six fields (stock's plugin fields read `stock Spark` and `none`). (2) *The A/A pair
bounds the noise*: each summary's A/A section reads 1.131 and 1.524 ns/row against the 3.0 bound,
answers identical, status PASS. (3) *A failed arm records its exact error*: no arm failed, so there
is no error to record. The row is Done. The Varka column stays the placeholder until row 764's and
row 770b's files are named in a dispatch; that is a later dispatch, not this row's done-when.
