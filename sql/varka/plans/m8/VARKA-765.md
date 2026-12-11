# VARKA-765: measure Varka's math ports beside Gluten and Comet at function level

## 1. Where this came from

The owner asked for Varka's math functions to be compared with Apache Gluten (Velox) and
DataFusion Comet. VARKA-764 measures Varka's twelve ports at kernel level on 5.0-SNAPSHOT; this
task measures the same functions' SQL-level per-row cost on the last release both plugins load
on. The feasibility study and its load tests are in the accelerator study's `PROVENANCE.md`.

## 2. The admission check, done

A design is worth building only if all three arms can run on one release and one table. The
study loaded each combination on an x86 laptop (JDK 17 and 25) and recorded the evidence.

| combination | result |
|---|---|
| Spark 4.2.1 stock | runs; `Project` over `FileScan parquet` |
| Spark 4.2.1 + Gluten 1.8.0 | runs; `ProjectExecTransformer` over `FileFileSourceScanExecTransformer`; answers identical to stock; shim warns runtime 4.2.1 against its tested 4.2.0; ANSI must be off |
| Spark 4.2.1 + Comet 1.2.0 | runs; `CometProject` over `CometNativeScan`, seven native expressions; `spark.comet.shuffle.enabled=false` required; answers differ from stock at about 1e-8 |
| Spark 4.3.0 + Gluten 1.8.0 | fails at driver plugin init (`NoSuchMethodError` on `StaticSQLConf$.UI_RETAINED_EXECUTIONS`), and `spark.gluten.ui.enabled=false` does not avoid it |
| Spark 4.3.0 + Comet 1.2.0 | partly loads, but a Parquet query fails at execution (`NoSuchMethodError` on `FileSourceScanExec.copy`) |

So the measured arms run on Spark 4.2.1. The check rejects 4.3.0, and it rejects Varka's own
Spark 5.0-SNAPSHOT: Varka's side is VARKA-764's kernel benchmark when it lands, not a fourth arm.

## 3. The design

### 3.1 The arms and their configuration

One 2,000,000-row Parquet table; each arm is a fresh `spark-submit` on `local[2]` under JDK 17.
`spark.sql.ansi.enabled=false` is set on every arm, as Gluten requires and for one semantics.

| arm | what runs | configuration that differs |
|---|---|---|
| A `stock` | stock Spark 4.2.1 | none |
| A/A `stock-aa` | stock Spark 4.2.1, a second JVM | none; the pair bounds the machine's noise |
| B `gluten` | Spark 4.2.1 + Gluten 1.8.0 | `spark.plugins=org.apache.gluten.GlutenPlugin`, off-heap 2g, backend `velox`, the Velox bundle on `--jars`; no ColumnarShuffleManager in local mode |
| C `comet` | Spark 4.2.1 + Comet 1.2.0 | `spark.plugins=org.apache.spark.CometPlugin`, off-heap 2g, `spark.comet.enabled`/`exec.enabled` true, `spark.comet.shuffle.enabled=false` |

### 3.2 The expressions, the control and the input classes

Every measured query is `sum(f(x))`; the control is `sum(x)`, timed in the same round. Each
pass rebuilds the DataFrame, because a DataFrame reused across `collect()` calls lets Spark 4.2
reuse AQE's materialized query stages and the later passes do no row work (section 9). The cost
per row is the median of the interleaved pairwise differences, in ns/row, so the scan and the
aggregate cancel and one outlier pass does not set the reading; the smallest pair is kept as a
second reading. The measured functions are `sinh`, `cosh`, `tanh`, `exp`, `expm1` and the
composition `sinh(x)+cosh(x)+tanh(x)`.

| class | share of rows | value |
|---|---|---|
| ordinary | the rest | `x` in `[-10, 10)`, `(id mod 2000)/100 - 10` |
| special | one row in 64 | a fixed rotation of NaN, `1e308`, `-1e308`, `+inf` and `-inf` |
| null | about one row in 10 | `NULL`; the multiples of 10 that are not special |

Special wins where the classes overlap, so its share is exactly one row in 64 and null is the
remaining multiples of 10.

The table is written by `dev/varka_accel_bench.py make-data` in a step the workflow runs.

### 3.3 Downloads and provenance

No download is run before its sha256 is checked against the value the study recorded; the
verified value is written into each results file.

| artifact | URL | sha256 |
|---|---|---|
| Spark 4.2.1 | `https://archive.apache.org/dist/spark/spark-4.2.1/spark-4.2.1-bin-hadoop3.tgz` | `8766fd9132079ddf3f0b54a51796d05bf442871c62a51374ca9e18d345bb2bd6` |
| Gluten 1.8.0 | `https://archive.apache.org/dist/gluten/1.8.0/apache-gluten-1.8.0-bin-spark-4.2.tar.gz` | `05f3354fc7eb11bbec62060ee6a9209303d0c2f8e308328241f63d395b7abd6a` |
| Comet 1.2.0 | `https://repo1.maven.org/maven2/org/apache/datafusion/comet-spark-spark4.2_2.13/1.2.0/comet-spark-spark4.2_2.13-1.2.0.jar` | `ea5d1caba4db6b16e86c31aa0694ea1330a8faaec58d44856df425adf5f7fe86` |

### 3.4 What the run writes

One results file per arm, named
`VarkaAcceleratorBenchmark-spark421-<arm>-jdk17-runner-<cpu>-results.txt`, and one
`VarkaAcceleratorBenchmark-summary-<cpu>-results.txt`. The template is
`VarkaAcceleratorBenchmark-template-results.txt`.

| column | what it is |
|---|---|
| `function` | `sinh`, `cosh`, `tanh`, `exp`, `expm1` or `composition` |
| `control_ms` | minimum of the 5 `sum(x)` passes |
| `measured_ms` | minimum of the 5 `sum(f(x))` passes |
| `per_row_ns` | the median of the interleaved `(measured - control) / rows` rounds, in ns/row |
| `min_pair` | the smallest interleaved pairwise difference, as a second reading |
| `engaged` | yes/no when the arm's own projection or aggregate carries that function; `n/a` for stock |
| `answer` | the non-null count and the sum of the finite results of `f(x)`; the timed sum is NaN by design, so this is the A/A pair's checksum |

The provenance lines name the CPU, JDK, datapath, Spark, plugin version, URL and sha256. The
composition's and the control's physical plans are recorded with their `Project`/`Exchange`/
`Transformer`/`Comet`/`Scan` lines, and every arm records its per-pass timing trace, so a reader
sees the work shapes and can check that the measured passes re-executed.

The summary joins the arms and adds a Varka column from a VarkaHyperbolicPortBenchmark file
when named; the committed example is the EPYC 7763 file of rows 752 and 753, and VARKA-764's own
run lands separately. Unnamed, the cell reads exactly `Varka: from row 764's run, not this
workflow`, a composition cell reads that no single-kernel reading exists, and no Varka number is
invented. An arm that cannot run writes its exact error instead of a number.

### 3.5 What is deliberately unchanged

`benchmark.yml`, the post and the compiler are untouched; VARKA-764's harness is a sibling row
this workflow only reads, and no generated Varka file moves.

## 4. Files

The workflow, `dev/varka_accel_bench.py`, the results template, PLAN row 765 and the tools index.

## 5. Tests, and what each is for

There is no JVM test: the workflow is its own check.

- **sha256 check**: a substituted or truncated download fails before a JVM starts.
- **datapath gate**: the machine is recorded and named, and `expected-cpu` can fail it early.
- **fresh query per pass**: every timed pass rebuilds the DataFrame, so AQE re-executes it; a
  reused DataFrame would measure stage-reuse overhead (section 9).
- **A/A pair**: two stock JVMs bound the machine's noise. The summary **fails the run** when the
  pair differs by more than 3 ns/row or any per-row cost is not positive.
- **`engaged` column**: a function the plugin leaves to Spark shows `no`, not a slow kernel.
- **answers and errors**: the A/A checksums must be identical, and an arm that cannot run records
  its exact error.
- **placeholder**: a Varka cell with no VARKA-764 file is marked, never fabricated.

## 6. The measurement

Dispatch on a qualifying host: an EPYC 9V45 for AVX-512, a 7763 for AVX2. The run commits when
`create-commit` is set, and uploads otherwise.

### 6.1 Predictions, registered before the run

1. Gluten's plan takes the projection for `exp`, `sinh`, `cosh` and `tanh`; `expm1` may fall
   back to Spark if Velox has no matching function, which the `engaged` column would show.
2. Comet accelerates the scan, the projection and the aggregate, as the study's
   `CometHashAggregate` plan showed; its per-row cost is below stock for all five functions.
3. The A/A pair's largest per-function difference is below the 3 ns/row bound, and a pair over
   it fails the run rather than being read as noise.
4. The composition's per-row cost is not the sum of the three functions' costs, because each
   engine fuses and common-subexpression-eliminates differently.

## 7. Risks and caveats

1. **Different Spark versions and input classes.** The arms run on Spark 4.2.1; Varka is Spark
   5.0-SNAPSHOT and does not run here. The Varka column is a VarkaHyperbolicPortBenchmark
   kernel-level ns/row on another JDK and another host, taken from its ordinary input class,
   while the three arms measure the mixed table (ordinary, special and null). The comparison is
   of per-row function cost, not of identical measurements.
2. **Comet is not bit-exact** (about 1e-8 against stock); the checksum compares only within the
   A/A pair, so a cross-arm difference is expected and is not a failure.
3. **No per-function AVX-512 claim.** The datapath line is recorded, but the workflow does not
   read either plugin's generated code. That a binary contains AVX-512 instructions (the study's
   `objdump` count) does not show these kernels use them; a per-function vector-width claim needs
   VARKA-764's host and its own evidence.
4. **Gluten's tested release is 4.2.0.** It runs on 4.2.1 and its shim prints a version warning
   to the job log; the results file records the plugin version, not the warning. An answer
   difference would be a finding, and the study saw none.
5. **Local mode:** Gluten runs without ColumnarShuffleManager and Comet with shuffle off; this
   query has none, so the settings are recorded for honesty. A wrong-CPU draw is named and rerun.

## 9. Outcome

**The first 9V45 run (48875552800) was invalid and its numbers are not used.** Every per-row
cost was negative and the stock A/A pair differed by 14 ns/row on `cosh`, although the provenance,
sha256, `engaged` column, identical `n=1806250` answers and CPU were all correct. Reproduced on
the laptop: `sum(x)` stayed at 30 to 52 ms across its timed passes while the later queries fell
to 12 to 20 ms, so the control was the coldest query in the JVM. The decisive test was a Python
UDF: its first pass took 5.4 s, its next passes about 60 ms. **A DataFrame reused across
`collect()` calls lets Spark 4.2 reuse AQE's materialized query stages, so every pass after the
first returns the staged result and does no scan or expression work.** The "min of five" was
therefore a minimum over stage-reuse overhead, and the control's first real execution was also
the coldest one.

The fix: rebuild the DataFrame for every warm-up and timed pass; warm all seven queries three
rounds before timing; interleave the control and the expression in each round; take the median of
the pairwise differences (the smallest pair is kept as `min_pair`); mask NaN with `isnan`, since
Spark's `=` treats NaN as equal to NaN and the earlier `v != v` mask left `finite=nan`; record
both the control's and the composition's plans and the per-pass timing trace. The summary now
**fails the run** when the A/A pair exceeds 3 ns/row or any per-row cost is not positive, instead
of printing the fact.

Validated on the laptop at 2,000,000 rows with five rounds: `sinh` 12.4, `cosh` 11.9, `tanh`
12.4, `exp` 5.2, `expm1` 10.0 and the composition 33.2 ns/row, all positive; the A/A pair's
largest difference 2.9 ns/row, under the bound; the answers identical. The 9V45 re-run through
`stop-after=run` is the arm this plan now awaits; its table is committed only when that run
passes the A/A and positive-cost checks.

Done-when: each results file names CPU, JDK, Spark, plugin version, URL and sha256; the A/A pair
bounds the noise; a failed arm records its exact error.
