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

One `VarkaAcceleratorBenchmark-spark421-<arm>-jdk17-runner-<cpu>-results.txt` per arm and one
summary; the template is `VarkaAcceleratorBenchmark-template-results.txt`.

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
