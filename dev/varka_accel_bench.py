#!/usr/bin/env python3
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Measure what a fused double math function costs a row, at the SQL surface, on three
# Spark 4.2.1 arms - stock, Gluten 1.8.0, Comet 1.2.0 - and one stock/stock A/A control.
# Row 765 of sql/varka/plans/m8/PLAN.md; design in sql/varka/plans/m8/VARKA-765.md.
#
#   dev/varka_accel_bench.py make-data --data DIR --rows 2000000
#   dev/varka_accel_bench.py run-all --spark-home DIR --data DIR --out-dir DIR ...
#   dev/varka_accel_bench.py summarize --out FILE --stock FILE --stock-aa FILE ...
#
# `make-data` and `measure` run under the downloaded Spark's spark-submit, because Gluten
# and Comet are chosen before the JVM starts. `run-all` launches one spark-submit per arm,
# so no plugin leaks into another. `summarize` joins the arms with VARKA-764's committed
# kernel benchmark when named, and writes a marked placeholder otherwise.
#
# The cost is (min over N of sum(f(x)) - min over N of sum(x)) / rows, in ns/row; the scan
# and the aggregate are in both terms, so they cancel and the function's own cost remains.

import argparse
import os
import platform
import re
import subprocess
import sys
import time

ITERATIONS = 5

# The functions the workflow times; the composition is the three hyperbolics in one
# expression, the shape a fused kernel sees when a query adds them.
FUNCTIONS = ["sinh", "cosh", "tanh", "exp", "expm1"]
ARMS = ["stock", "stock-aa", "gluten", "comet"]

# An arm's plugin metadata is written into its results file, so a reader never has to
# trust the workflow's log for the version, the URL or the checksum the run verified.
PLUGINS = {
    "stock": ("stock Spark", "none", "none"),
    "stock-aa": ("stock Spark", "none", "none"),
    "gluten": (
        "Apache Gluten 1.8.0 (spark-4.2 build)",
        "https://archive.apache.org/dist/gluten/1.8.0/apache-gluten-1.8.0-bin-spark-4.2.tar.gz",
        "05f3354fc7eb11bbec62060ee6a9209303d0c2f8e308328241f63d395b7abd6a",
    ),
    "comet": (
        "Apache DataFusion Comet 1.2.0 (spark4.2_2.13)",
        "https://repo1.maven.org/maven2/org/apache/datafusion/"
        "comet-spark-spark4.2_2.13/1.2.0/comet-spark-spark4.2_2.13-1.2.0.jar",
        "ea5d1caba4db6b16e86c31aa0694ea1330a8faaec58d44856df425adf5f7fe86",
    ),
}

PLAN_KEYS = ("Project", "Scan", "Aggregate", "Comet", "Transformer")

# The configuration each arm ran under, written into its results file so a reader can
# repeat it without reading the workflow. ANSI is off on every arm, so a difference is
# never a semantics difference.
CONFIGS = {
    "stock": "local[2]; spark.sql.ansi.enabled=false",
    "stock-aa": "local[2]; spark.sql.ansi.enabled=false",
    "gluten": "local[2]; ansi off; GlutenPlugin; off-heap 2g; backend velox; "
    "no ColumnarShuffleManager in local mode",
    "comet": "local[2]; ansi off; CometPlugin; off-heap 2g; spark.comet.shuffle.enabled=false",
}


def _spark():
    """Import pyspark only inside a Spark-submitted process; --help needs none."""
    import pyspark.sql.functions as f
    from pyspark.sql import SparkSession

    return SparkSession, f


def _cpu():
    try:
        with open("/proc/cpuinfo", encoding="ascii") as handle:
            for line in handle:
                if line.startswith("model name"):
                    return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return platform.processor() or "unknown"


def _java_version(spark):
    try:
        return spark.sparkContext._jvm.java.lang.System.getProperty("java.version")
    except Exception:
        # Provenance must never fail the measurement; an unreadable JVM property is
        # written as unknown rather than ending an arm.
        return "unknown"


def _session(name):
    SparkSession, _ = _spark()
    spark = (
        SparkSession.builder.appName(name)
        .config("spark.ui.enabled", "false")
        .config("spark.driver.bindAddress", "127.0.0.1")
        .config("spark.driver.host", "127.0.0.1")
        .config("spark.sql.ansi.enabled", "false")
        .getOrCreate()
    )
    spark.sparkContext.setLogLevel("WARN")
    return spark


def _special(f, column):
    """One row in 64 special: NaN, overflow either way, and both infinities, rotating."""
    block = (f.pmod(column, f.lit(320)) / f.lit(64)).cast("int")
    return (
        f.when(block == 0, f.lit(float("nan")))
        .when(block == 1, f.lit(1e308))
        .when(block == 2, f.lit(-1e308))
        .when(block == 3, f.lit(float("inf")))
        .otherwise(f.lit(float("-inf")))
    )


def make_data(args):
    spark = _session("varka-accel-data")
    _, f = _spark()
    ident = f.col("id")
    # Special wins over null, so its share is exactly one row in 64. Null is then the
    # multiples of 10 that are not special, about one row in 10.
    x = (
        f.when(f.pmod(ident, f.lit(64)) == 0, _special(f, ident))
        .when(f.pmod(ident, f.lit(10)) == 0, f.lit(None).cast("double"))
        .otherwise((f.pmod(ident, f.lit(2000)).cast("double") / f.lit(100.0)) - f.lit(10.0))
    )
    table = spark.range(0, args.rows, numPartitions=2).select(x.alias("x"))
    table.write.mode("overwrite").parquet(args.data)
    count = spark.read.parquet(args.data).count()
    print(f"wrote {count} rows to {args.data}")
    spark.stop()


def _expr(f, name):
    x = f.col("x")
    table = {
        "sinh": f.sinh(x),
        "cosh": f.cosh(x),
        "tanh": f.tanh(x),
        "exp": f.exp(x),
        "expm1": f.expm1(x),
        "composition": f.sinh(x) + f.cosh(x) + f.tanh(x),
    }
    return table[name]


def _timed(frame):
    start = time.perf_counter()
    answer = frame.collect()[0][0]
    return time.perf_counter() - start, answer


def _plan_lines(frame):
    text = frame._jdf.queryExecution().executedPlan().toString()
    lines = [line.rstrip() for line in text.splitlines() if any(k in line for k in PLAN_KEYS)]
    return text, lines[:24]


def _engaged(engine, plan):
    """Did the engine run this expression itself, not merely touch the plan?

    A scan-only node (Gluten's FileFileSourceScanExecTransformer, or Comet's
    CometColumnarToRow) does not show that the function was vectorized, so the
    marker has to be the projection or the aggregate that carries it."""
    if engine == "stock":
        return "n/a"
    if engine == "gluten":
        return (
            "yes"
            if ("ProjectExecTransformer" in plan or "HashAggregateExecTransformer" in plan)
            else "no"
        )
    return "yes" if ("CometProject" in plan or "CometHashAggregate" in plan) else "no"


def _min_time(frame, iterations):
    best = None
    for _ in range(iterations):
        elapsed, answer = _timed(frame)
        best = elapsed if best is None else min(best, elapsed)
    return best, answer


def _answer(frame, f, value):
    """A checksum the A/A pair can compare even though the timed sum is NaN.

    The special class puts NaN and infinities in f(x), so sum(f(x)) is NaN for every
    function and for the control. This counts the non-null results and sums the finite
    ones, masking NaN and both infinities, which is a value two stock runs must agree on.
    """
    finite = (
        f.when(value != value, f.lit(0.0))
        .when(f.abs(value) == f.lit(float("inf")), f.lit(0.0))
        .otherwise(value)
    )
    row = frame.agg(f.count(value).alias("n"), f.sum(finite).alias("finite")).collect()[0]
    return f"n={row['n']} finite={row['finite']!r}"


def measure(args):
    spark = _session(f"varka-accel-{args.arm}")
    _, f = _spark()
    frame = spark.read.parquet(args.data)
    rows = frame.count()
    control = frame.agg(f.sum(f.col("x")).alias("v"))

    # Two warm-ups so the aggregate and the generated projection are compiled before the
    # timed passes; the minimum over the passes is what is written.
    _timed(control)
    _timed(control)
    control_s, _ = _min_time(control, args.iterations)

    names = FUNCTIONS + ["composition"]
    measured = {}
    plans = {}
    for name in names:
        value = _expr(f, name)
        query = frame.agg(f.sum(value).alias("v"))
        _timed(query)
        best, _ = _min_time(query, args.iterations)
        measured[name] = (best, _answer(frame, f, value))
        plans[name] = _plan_lines(query)

    plugin, url, sha = PLUGINS[args.arm]
    engine = args.arm.replace("-aa", "")
    composition_plan = plans["composition"][1]
    engaged_plan = _engaged(engine, plans["composition"][0])
    lines = []
    lines.append("benchmark:     VarkaAcceleratorBenchmark")
    lines.append(f"arm:           {args.arm}")
    lines.append(f"cpu:           {args.cpu or _cpu()}")
    lines.append(f"jdk:           {_java_version(spark)}")
    lines.append(f"datapath:      {args.datapath or 'not probed'}")
    lines.append(f"spark:         {spark.version}")
    lines.append(f"plugin:        {plugin}")
    lines.append(f"plugin-url:    {url}")
    lines.append(f"plugin-sha256: {sha}")
    lines.append(f"config:        {CONFIGS[args.arm]}")
    lines.append(f"rows:          {rows}")
    lines.append(f"iterations:    {args.iterations}")
    lines.append("input:         one Parquet table; ordinary x in [-10,10);")
    lines.append(
        "               one row in 64 special (NaN/overflow/inf); about one row in 10 null"
    )
    lines.append("control:       sum(x)")
    lines.append("cost:          (min sum(f(x)) - min sum(x)) / rows, ns/row")
    lines.append(
        f"engaged:       {engaged_plan} (the composition's projection/aggregate ran in the plugin)"
    )
    lines.append("physical plan:")
    for line in composition_plan:
        lines.append(f"  {line}")
    lines.append("")
    width = max(len(n) for n in names)
    lines.append(
        f"{'function':<{width}}  {'control_ms':>11}  {'measured_ms':>11}  "
        f"{'per_row_ns':>10}  {'engaged':>7}  answer"
    )
    for name in names:
        elapsed, answer = measured[name]
        per_row = (elapsed - control_s) / rows * 1e9
        engaged = _engaged(engine, plans[name][0])
        lines.append(
            f"{name:<{width}}  {control_s * 1e3:>11.3f}  {elapsed * 1e3:>11.3f}  "
            f"{per_row:>10.3f}  {engaged:>7}  {answer}"
        )
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="ascii") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")
    spark.stop()


def _submit(spark_home, script, spark_args, app_args):
    """spark-submit's own options come before the script; the app's flags come after it."""
    base = [
        os.path.join(spark_home, "bin", "spark-submit"),
        "--master",
        "local[2]",
        "--driver-memory",
        "2g",
        "--conf",
        "spark.sql.ansi.enabled=false",
        "--conf",
        "spark.ui.enabled=false",
        "--conf",
        "spark.driver.bindAddress=127.0.0.1",
        "--conf",
        "spark.driver.host=127.0.0.1",
    ]
    return base + spark_args + [script] + app_args


def run_all(args):
    """One fresh spark-submit per arm, so no plugin reaches another arm's JVM."""
    jsons = {
        "stock": [],
        "stock-aa": [],
        "gluten": [
            "--jars",
            args.gluten_jar,
            "--conf",
            "spark.plugins=org.apache.gluten.GlutenPlugin",
            "--conf",
            "spark.memory.offHeap.enabled=true",
            "--conf",
            "spark.memory.offHeap.size=2g",
            "--conf",
            "spark.gluten.sql.columnar.backend.lib=velox",
        ],
        "comet": [
            "--jars",
            args.comet_jar,
            "--conf",
            "spark.plugins=org.apache.spark.CometPlugin",
            "--conf",
            "spark.memory.offHeap.enabled=true",
            "--conf",
            "spark.memory.offHeap.size=2g",
            "--conf",
            "spark.comet.enabled=true",
            "--conf",
            "spark.comet.exec.enabled=true",
            "--conf",
            "spark.comet.shuffle.enabled=false",
        ],
    }
    os.makedirs(args.out_dir, exist_ok=True)
    failed = []
    for arm in ARMS:
        out = os.path.join(args.out_dir, args.arm_file.format(arm=arm))
        app_args = [
            "measure",
            "--data",
            args.data,
            "--arm",
            arm,
            "--out",
            out,
            "--iterations",
            str(args.iterations),
            "--cpu",
            args.cpu,
            "--datapath",
            args.datapath,
        ]
        cmd = _submit(args.spark_home, os.path.abspath(__file__), jsons[arm], app_args)
        jar = {"gluten": args.gluten_jar, "comet": args.comet_jar}.get(arm)
        if jar is not None and not os.path.isfile(jar):
            failed.append(arm)
            _error_file(out, arm, f"jar not found: {jar!r}")
            continue
        print("+ " + " ".join(cmd))
        proc = subprocess.run(cmd, capture_output=True, text=True)
        if proc.returncode != 0:
            failed.append(arm)
            _error_file(out, arm, f"exit {proc.returncode}\n{proc.stderr or proc.stdout}")
        else:
            print(proc.stdout[-2000:])
    if failed:
        print(f"arms that could not run: {', '.join(failed)}", file=sys.stderr)
        return 1
    return 0


def _error_file(out, arm, detail):
    """An arm that cannot run records its exact error, never a number."""
    _, url, sha = PLUGINS[arm]
    with open(out, "w", encoding="ascii") as handle:
        handle.write("benchmark:     VarkaAcceleratorBenchmark\n")
        handle.write(f"arm:           {arm}\n")
        handle.write(f"plugin-url:    {url}\n")
        handle.write(f"plugin-sha256: {sha}\n")
        handle.write(f"config:        {CONFIGS[arm]}\n")
        handle.write("status:        ERROR\n")
        handle.write("error:\n")
        for line in detail.strip().splitlines():
            handle.write(f"  {line}\n")


def _parser():
    parser = argparse.ArgumentParser(
        description="Row 765: SQL-level per-row math cost on stock Spark, Gluten and Comet."
    )
    sub = parser.add_subparsers(dest="command", required=True)
    data = sub.add_parser("make-data", help="write the one Parquet table the arms read")
    data.add_argument("--data", required=True)
    data.add_argument("--rows", type=int, default=2_000_000)
    data.set_defaults(func=make_data)

    one = sub.add_parser("measure", help="one arm, under that Spark's spark-submit")
    one.add_argument("--data", required=True)
    one.add_argument("--arm", required=True, choices=ARMS)
    one.add_argument("--out", required=True)
    one.add_argument("--iterations", type=int, default=ITERATIONS)
    one.add_argument("--cpu", default="")
    one.add_argument("--datapath", default="")
    one.set_defaults(func=measure)

    every = sub.add_parser("run-all", help="one fresh spark-submit per arm")
    every.add_argument("--spark-home", required=True)
    every.add_argument("--data", required=True)
    every.add_argument("--out-dir", required=True)
    every.add_argument("--gluten-jar", required=True)
    every.add_argument("--comet-jar", required=True)
    every.add_argument("--iterations", type=int, default=ITERATIONS)
    every.add_argument("--cpu", default="")
    every.add_argument("--datapath", default="")
    every.add_argument(
        "--arm-file", default="VarkaAcceleratorBenchmark-spark421-{arm}-jdk17-results.txt"
    )
    every.set_defaults(func=run_all)

    join = sub.add_parser("summarize", help="join the arms and row 764 into one table")
    join.add_argument("--out", required=True)
    for arm in ARMS:
        join.add_argument(f"--{arm}", required=True)
    join.add_argument("--varka", default="", help="row 764's committed results file")
    join.set_defaults(func=summarize)
    return parser


def _read_arm(path):
    """(header dict, {function: per_row_ns}, {function: answer}) from one arm's file."""
    header, cost, answer = {}, {}, {}
    with open(path, encoding="ascii") as handle:
        for line in handle:
            if line.startswith("function") or line.startswith("---"):
                continue
            match = re.match(r"^(sinh|cosh|tanh|exp|expm1|composition)\s", line)
            if match:
                # maxsplit=5 keeps the answer column, which may hold a space, whole.
                fields = line.split(None, 5)
                # A truncated row is a missing reading, not a crash for the whole summary.
                if len(fields) >= 6:
                    cost[fields[0]] = fields[3]
                    answer[fields[0]] = fields[5]
            elif ":" in line and not line.startswith(" "):
                key, _, value = line.partition(":")
                header[key.strip()] = value.strip()
    return header, cost, answer


def _varka_cell(path, name):
    """The ordinary class's port-inline Per Row(ns) from row 764's benchmark, if present."""
    if not path or not os.path.exists(path):
        return "Varka: from row 764's run, not this workflow"
    headings = {
        "sinh": "sinh(x)",
        "cosh": "cosh(x)",
        "tanh": "tanh(x)",
        "exp": "exp(x)",
        "expm1": "expm1(x)",
    }
    with open(path, encoding="ascii") as handle:
        text = handle.read()
    wanted = headings.get(name)
    if not wanted:
        return "Varka: no single-kernel reading (composition), not this workflow"
    section = text.split(wanted)
    for part in section[1:]:
        table = part.split("every row special")[0]
        if ", ordinary" not in table:
            continue
        for line in table.splitlines():
            if line.startswith("Varka kernel, the port inline"):
                fields = line.split()
                if len(fields) >= 7:
                    return fields[-2]
    return "Varka: row 764's file has no ordinary port-inline row, not this workflow"


def summarize(args):
    arms = {arm: _read_arm(getattr(args, arm.replace("-", "_"))) for arm in ARMS}
    stock = arms["stock"][0]
    names = FUNCTIONS + ["composition"]
    lines = []
    lines.append("benchmark:     VarkaAcceleratorBenchmark summary")
    lines.append(f"cpu:           {stock.get('cpu', 'unknown')}")
    lines.append(f"jdk:           {stock.get('jdk', 'unknown')}")
    lines.append(f"spark:         {stock.get('spark', 'unknown')}")
    lines.append(f"rows:          {stock.get('rows', 'unknown')}")
    lines.append(
        "varka:         "
        + (args.varka if args.varka else "row 764's results file not named in this dispatch")
    )
    lines.append("")
    lines.append("per-row cost in ns/row; the A/A pair is stock run twice")
    header = (
        f"{'function':<12}{'stock':>10}{'stock-aa':>10}{'gluten':>10}{'comet':>10}  varka (row 764)"
    )
    lines.append(header)
    max_delta = None
    max_name = ""
    for name in names:
        cells = {arm: arms[arm][1].get(name, "error") for arm in ARMS}
        try:
            delta = abs(float(cells["stock"]) - float(cells["stock-aa"]))
        except ValueError:
            delta = None
        if delta is not None and (max_delta is None or delta > max_delta):
            max_delta, max_name = delta, name
        varka = _varka_cell(args.varka, name)
        lines.append(
            f"{name:<12}{cells['stock']:>10}{cells['stock-aa']:>10}"
            f"{cells['gluten']:>10}{cells['comet']:>10}  {varka}"
        )
    lines.append("")
    lines.append("A/A (stock vs stock-aa):")
    if max_delta is None:
        lines.append("  largest per-function difference: no reading (an arm did not run)")
    else:
        lines.append(f"  largest per-function difference: {max_delta:.3f} ns/row ({max_name})")
    answered = all(arms["stock"][2].get(n) and arms["stock-aa"][2].get(n) for n in names)
    same = all(arms["stock"][2].get(n) == arms["stock-aa"][2].get(n) for n in names)
    if not answered:
        lines.append("  answers identical: no reading (an arm did not run)")
    else:
        lines.append(f"  answers identical: {'yes' if same else 'NO - investigate'}")
    lines.append("  a difference between the two stock columns bounds this machine's noise")
    with open(args.out, "w", encoding="ascii") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")


def main(argv):
    if any(a in ("-h", "--help") for a in argv):
        _parser().parse_args(argv)
        return 0
    args = _parser().parse_args(argv)
    return args.func(args) or 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
