# VARKA-765: measure Varka's math ports beside Gluten and Comet at function level

## 1. Where this came from

The owner asked for Varka's double math functions to be compared, function by function, with
the two vectorized engines a Spark reader meets: Apache Gluten (Velox) and DataFusion Comet.
VARKA-764 measures Varka's twelve fdlibm ports at the kernel level on Spark 5.0-SNAPSHOT.
This task measures the SQL-level per-row cost of the same functions on the last Spark release
both plugins load on, so a reader can see what an accelerator buys over stock Spark's codegen
and what Varka's own kernel is worth beside them. The feasibility study that proved the build
is recorded in the accelerator study's `PROVENANCE.md`; its load-test verdict is section 2.

## 2. The admission check, done

A design is worth building only if all three arms can run on one release and one table. The
study loaded each combination on an x86 laptop (JDK 17 and 25) and recorded the evidence under
`logs/`; the result decides the Spark version.

| combination | result |
|---|---|
| Spark 4.2.1 stock | runs; `Project` over `FileScan parquet` |
| Spark 4.2.1 + Gluten 1.8.0 | runs; `ProjectExecTransformer` over `FileFileSourceScanExecTransformer`; answers identical to stock; shim warns runtime 4.2.1 against its tested 4.2.0; ANSI must be off |
| Spark 4.2.1 + Comet 1.2.0 | runs; `CometProject` over `CometNativeScan`, seven native expressions; `spark.comet.shuffle.enabled=false` required; answers differ from stock at about 1e-8 |
| Spark 4.3.0 + Gluten 1.8.0 | fails at driver plugin init (`NoSuchMethodError` on `StaticSQLConf$.UI_RETAINED_EXECUTIONS`), and `spark.gluten.ui.enabled=false` does not avoid it |
| Spark 4.3.0 + Comet 1.2.0 | partly loads, but a Parquet query fails at execution (`NoSuchMethodError` on `FileSourceScanExec.copy`) |

So the measured arms run on Spark 4.2.1. The check would have rejected 4.3.0, and it rejects
Varka's own Spark 5.0-SNAPSHOT: Varka's side is VARKA-764's committed kernel benchmark, not a
fourth arm here.

## 3. The design

### 3.1 The arms and their configuration

One 2,000,000-row Parquet table; each arm is a fresh `spark-submit` on `local[2]` under JDK 17,
so no plugin reaches another arm's JVM. `spark.sql.ansi.enabled=false` is set on every arm:
Gluten requires it, and setting it everywhere keeps the arms' SQL semantics the same.

| arm | what runs | configuration that differs |
|---|---|---|
| A `stock` | stock Spark 4.2.1 | none |
| A/A `stock-aa` | stock Spark 4.2.1, a second JVM | none; the pair bounds the machine's noise |
| B `gluten` | Spark 4.2.1 + Gluten 1.8.0 | `spark.plugins=org.apache.gluten.GlutenPlugin`, off-heap 2g, backend `velox`, the Velox bundle on `--jars`; no ColumnarShuffleManager in local mode |
| C `comet` | Spark 4.2.1 + Comet 1.2.0 | `spark.plugins=org.apache.spark.CometPlugin`, off-heap 2g, `spark.comet.enabled`/`exec.enabled` true, `spark.comet.shuffle.enabled=false` |

### 3.2 The expressions, the control and the input classes

Every measured query is `sum(f(x))`; the control is `sum(x)`, measured once per arm. The cost
per row is `(min over 5 of sum(f) - min over 5 of sum(x)) / rows`, in ns/row, so the scan and
the aggregate cancel. The measured functions are `sinh`, `cosh`, `tanh`, `exp`, `expm1` and the
composition `sinh(x)+cosh(x)+tanh(x)`.

| class | share of rows | value |
|---|---|---|
| ordinary | the rest | `x` in `[-10, 10)`, `(id mod 2000)/100 - 10` |
| special | one row in 64 | a fixed rotation of NaN, `1e308`, `-1e308` and `+inf` (overflow and NaN) |
| null | one row in 10 | `NULL`; null wins where the classes overlap, so they stay disjoint |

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
| `per_row_ns` | `(measured_ms - control_ms) / rows` in ns/row |
| `engaged` | yes/no when the arm's own projection or aggregate carries that function; `n/a` for stock |
| `answer` | `repr` of `sum(f(x))`, so the A/A pair can show the two stock runs agree |

The provenance lines name the CPU, JDK, datapath, Spark, plugin version, URL and sha256. The
composition's physical plan is recorded with its `Project`/`Transformer`/`Comet`/`Scan` lines,
so a reader sees that the accelerator engaged rather than inferring it from a number.

The summary joins the four arms and adds a Varka column from VARKA-764's committed kernel
benchmark when the dispatcher names its file. When none is named the cell reads exactly
`Varka: from row 764's run, not this workflow`; a composition cell reads that no single-kernel
reading exists. No Varka number is invented. An arm that cannot run writes its exact exit
status and stderr into its own results file instead of a number.

### 3.5 What is deliberately unchanged

`benchmark.yml`, the post and the compiler are not touched. VARKA-764's harness is not
changed; this workflow only reads its committed results. No generated Varka file moves.

## 4. Files

| file | what |
|---|---|
| `.github/workflows/varka-accelerator-benchmark.yml` | the three arms, the A/A pair, the sha256 checks, the gate, the artifact and the optional commit |
| `dev/varka_accel_bench.py` | data generation, one-arm measurement, the arm loop and the summary |
| `sql/catalyst/benchmarks/VarkaAcceleratorBenchmark-template-results.txt` | the per-arm results shape |
| `sql/varka/plans/m8/PLAN.md` row 765 | the task's state and done-when |
| `sql/varka/.agents/tools.md` | the index bullet for the new tool |

## 5. Tests, and what each is for

There is no JVM test: the workflow is its own check. What each step would catch that no other
step would:

- **sha256 check**: a truncated or substituted download fails before a JVM starts, rather than
  producing a number nobody can reproduce.
- **datapath gate**: a run on the wrong machine is recorded and named (the CPU is in the
  provenance), and `expected-cpu` can fail it early.
- **A/A pair**: two stock JVMs, same query, same table. Their per-function difference bounds the
  machine's noise; a plugin difference below that bound is not read as a win.
- **`engaged` column**: a function the plugin leaves to Spark shows `no`, so a near-stock number
  is not mistaken for a slow vectorized kernel.
- **answer column**: the A/A pair must return identical sums; a mismatch is a finding.
- **error file**: an arm that cannot run records its exact stderr and exit status.
- **placeholder**: with no VARKA-764 file named, the Varka cell is marked rather than fabricated.

## 6. The measurement

Dispatch on a qualifying host after the CI pool frees: an EPYC 9V45 for the AVX-512 reference,
and an EPYC 7763 for the AVX2 reference. The run is committed by this workflow only when
`create-commit` is set; otherwise it is uploaded as an artifact.

### 6.1 Predictions, registered before the run

1. Gluten's plan takes the projection for `exp`, `sinh`, `cosh` and `tanh`; `expm1` may fall
   back to Spark if Velox has no matching function, which the `engaged` column would show.
2. Comet accelerates the scan, the projection and the aggregate, as the study's
   `CometHashAggregate` plan showed; its per-row cost is below stock for all five functions.
3. The A/A pair's largest per-function difference is small beside the plugin differences; if it
   is not, the summary says so and no plugin move below it is claimed.
4. The composition's per-row cost is not the sum of the three functions' costs, because each
   engine fuses and common-subexpression-eliminates differently.

## 7. Risks and caveats

1. **Different Spark versions and input classes.** The arms run on Spark 4.2.1; Varka is Spark
   5.0-SNAPSHOT and does not run here. The Varka column is VARKA-764's kernel-level ns/row on
   another JDK and another host, taken from its ordinary input class, while the three arms
   measure the mixed table (ordinary, special and null). The comparison is of per-row function
   cost, not of identical measurements.
2. **Comet is not bit-exact.** Its answers differ from stock at about 1e-8. The workflow records
   answers but compares them only within the A/A pair; a cross-arm difference is expected and is
   not a failure.
3. **No per-function AVX-512 claim.** The datapath line is recorded, but the workflow does not
   read either plugin's generated code. That a binary contains AVX-512 instructions (the study's
   `objdump` count) does not show these kernels use them; a per-function vector-width claim needs
   VARKA-764's host and its own evidence.
4. **Gluten's tested release is 4.2.0.** It runs on 4.2.1 with a version warning the results file
   records; an answer difference would be a finding, and the study saw none.
5. **Local mode.** Both plugins run under `local[2]`, where Gluten uses no ColumnarShuffleManager
   and Comet has its shuffle off. This query has no shuffle, so the configurations are recorded
   for honesty rather than because they change the plan.
6. **A pool miss.** A run that lands on an unexpected CPU is named by its provenance; the
   dispatcher reruns, as the surface benchmark does.

## 8. Sequencing

1. The plan file and the PLAN row.
2. The tool, the workflow and the template, with the workflow's YAML and the tool's `--help`
   checked locally.
3. The local gate (`pre-pr-slot.sh`) on the head.
4. After the pool frees, the dispatcher runs it on the two hosts; the results files are committed
   by the run or by a follow-up whose only change is results.

## 9. Outcome

Not run yet: the CI pool is held for two named pull requests, so this task stops at a committed,
locally gated head. The done-when: each arm's committed results file names CPU, JDK, Spark,
plugin version, URL and sha256; the A/A pair bounds the noise; and any arm that cannot run
records its exact error.
