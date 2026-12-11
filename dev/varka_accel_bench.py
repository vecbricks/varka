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
# Usage: dev/varka_accel_bench.py {make-data,run-all,summarize} --help
#
# `make-data` and `measure` run under the downloaded Spark's spark-submit, because Gluten
# and Comet are chosen before the JVM starts. `run-all` launches one spark-submit per arm,
# so no plugin leaks into another. `summarize` joins the arms with VARKA-764's benchmark
# when named, and writes a marked placeholder otherwise.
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
WARMUPS = 3
# The two stock runs must agree this closely for the machine's noise to be bounded; a
# pair further apart fails the run rather than decorating the summary.
AA_LIMIT_NS = 3.0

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

PLAN_KEYS = ("Project", "Scan", "Aggregate", "Comet", "Transformer", "Exchange")

# The configuration each arm ran under, written into its results file so a reader can
# repeat it without reading the workflow. ANSI is off on every arm, so a difference is
# never a semantics difference.
STOCK_CONFIG = "local[2]; spark.sql.ansi.enabled=false"
CONFIGS = {
    "stock": STOCK_CONFIG,
    "stock-aa": STOCK_CONFIG,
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


def _fresh(spark, data, f, name):
    """A new DataFrame for every pass.

    Spark 4.2 reuses one QueryExecution's AQE-materialized query stages across collect()
    calls on the same DataFrame: after its first execution a reused query returns the
    staged result and does no scan or expression work (a Python UDF drops from seconds
    to tens of milliseconds). Every warm-up and timed pass therefore rebuilds the
    DataFrame, which is the only way the pass measures the work.
    """
    frame = spark.read.parquet(data)
    if name == "control":
        return frame.agg(f.sum(f.col("x")).alias("v"))
    return frame.agg(f.sum(_expr(f, name)).alias("v"))


def _timed(query):
    start = time.perf_counter()
    query.collect()
    return time.perf_counter() - start


def _plan_lines(query):
    text = query._jdf.queryExecution().executedPlan().toString()
    lines = [line.rstrip() for line in text.splitlines() if any(k in line for k in PLAN_KEYS)]
    return text, lines[:24]


def _engaged(engine, plan):
    """Did the engine run this expression itself, not merely touch the plan?

    A scan-only node does not show that the function was vectorized, so the marker is
    the projection or the aggregate that carries it."""
    if engine == "stock":
        return "n/a"
    if engine == "gluten":
        return (
            "yes"
            if ("ProjectExecTransformer" in plan or "HashAggregateExecTransformer" in plan)
            else "no"
        )
    return "yes" if ("CometProject" in plan or "CometHashAggregate" in plan) else "no"


def _answer(spark, data, f, name):
    """The A/A checksum: the non-null count and the sum of the finite results.

    The timed sum is NaN for every function, so this masks NaN and both infinities.
    Spark's `=` treats NaN as equal to NaN, so the mask tests isnan, not `v != v`.
    """
    value = _expr(f, name)
    finite = (
        f.when(f.isnan(value), f.lit(0.0))
        .when(f.abs(value) == f.lit(float("inf")), f.lit(0.0))
        .otherwise(value)
    )
    frame = spark.read.parquet(data)
    row = frame.agg(f.count(value).alias("n"), f.sum(finite).alias("finite")).collect()[0]
    return f"n={row['n']} finite={row['finite']!r}"


def measure(args):
    spark = _session(f"varka-accel-{args.arm}")
    _, f = _spark()
    rows = spark.read.parquet(args.data).count()
    names = FUNCTIONS + ["composition"]

    # Warm every query on a fresh DataFrame: each warm-up pass does the real work, so
    # the timed passes start from a steady code cache rather than measuring compilation.
    for _ in range(WARMUPS):
        for name in ["control"] + names:
            _timed(_fresh(spark, args.data, f, name))

    measured = {}
    traces = {}
    for name in names:
        control_s, measure_s = [], []
        for _ in range(args.iterations):
            control_s.append(_timed(_fresh(spark, args.data, f, "control")))
            measure_s.append(_timed(_fresh(spark, args.data, f, name)))
        # The per-row cost is the median of the interleaved pairwise differences: the
        # control and the expression share a round, so drift cancels, and the median
        # is not set by one outlier pass. The smallest pair is kept as a second reading.
        deltas = sorted(m - c for c, m in zip(control_s, measure_s))
        measured[name] = (
            min(control_s),
            min(measure_s),
            deltas[len(deltas) // 2],
            deltas[0],
            _answer(spark, args.data, f, name),
        )
        traces[name] = (control_s, measure_s, deltas)

    plans = {name: _plan_lines(_fresh(spark, args.data, f, name)) for name in names}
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
    lines.append(f"iterations:    {args.iterations} (interleaved with {WARMUPS} warm-up rounds)")
    lines.append("input:         one Parquet table; ordinary x in [-10,10);")
    lines.append(
        "               one row in 64 special (NaN/overflow/inf); about one row in 10 null"
    )
    lines.append("control:       sum(x)")
    lines.append("cost:          (min sum(f(x)) - min sum(x)) / rows, ns/row")
    lines.append("passes:        every pass rebuilds the DataFrame, so AQE re-executes it")
    lines.append(
        f"engaged:       {engaged_plan} (the composition's projection/aggregate ran in the plugin)"
    )
    lines.append("physical plan:")
    for line in composition_plan:
        lines.append(f"  {line}")
    lines.append("control plan:")
    for line in _plan_lines(_fresh(spark, args.data, f, "control"))[1][:8]:
        lines.append(f"  {line}")
    lines.append("timing trace (ms; control and measured alternate, one fresh query each):")
    for name in names:
        control_s, measure_s, deltas = traces[name]
        lines.append(
            f"  {name:<12} control {[round(t * 1e3, 1) for t in control_s]}"
            f" measured {[round(t * 1e3, 1) for t in measure_s]}"
            f" median {deltas[len(deltas) // 2] / rows * 1e9:.3f} ns/row"
        )
    lines.append("")
    width = max(len(n) for n in names)
    lines.append(
        f"{'function':<{width}}  {'control_ms':>11}  {'measured_ms':>11}  "
        f"{'per_row_ns':>10}  {'min_pair':>9}  {'engaged':>7}  answer"
    )
    for name in names:
        control_best, measure_best, median_s, min_s, answer = measured[name]
        per_row = median_s / rows * 1e9
        min_pair = min_s / rows * 1e9
        engaged = _engaged(engine, plans[name][0])
        lines.append(
            f"{name:<{width}}  {control_best * 1e3:>11.3f}  {measure_best * 1e3:>11.3f}  "
            f"{per_row:>10.3f}  {min_pair:>9.3f}  {engaged:>7}  {answer}"
        )
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="ascii") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")
    spark.stop()


BASE_CONFS = [
    "spark.sql.ansi.enabled=false",
    "spark.ui.enabled=false",
    "spark.driver.bindAddress=127.0.0.1",
    "spark.driver.host=127.0.0.1",
]

# Each arm's own confs and jar; stock runs twice for the A/A control.
ARM_CONFS = {
    "stock": [],
    "stock-aa": [],
    "gluten": [
        "spark.plugins=org.apache.gluten.GlutenPlugin",
        "spark.memory.offHeap.enabled=true",
        "spark.memory.offHeap.size=2g",
        "spark.gluten.sql.columnar.backend.lib=velox",
    ],
    "comet": [
        "spark.plugins=org.apache.spark.CometPlugin",
        "spark.memory.offHeap.enabled=true",
        "spark.memory.offHeap.size=2g",
        "spark.comet.enabled=true",
        "spark.comet.exec.enabled=true",
        "spark.comet.shuffle.enabled=false",
    ],
}
ARM_JARS = {"stock": None, "stock-aa": None, "gluten": "gluten_jar", "comet": "comet_jar"}


def _submit(spark_home, script, confs, jar, app_args):
    """spark-submit's own options come before the script; the app's flags come after it."""
    cmd = [
        os.path.join(spark_home, "bin", "spark-submit"),
        "--master",
        "local[2]",
        "--driver-memory",
        "2g",
    ]
    for conf in BASE_CONFS + confs:
        cmd += ["--conf", conf]
    if jar:
        cmd += ["--jars", jar]
    return cmd + [script] + app_args


def run_all(args):
    """One fresh spark-submit per arm, so no plugin reaches another arm's JVM."""
    os.makedirs(args.out_dir, exist_ok=True)
    failed = []
    for arm in ARMS:
        out = os.path.join(args.out_dir, args.arm_file.format(arm=arm))
        jar = getattr(args, ARM_JARS[arm]) if ARM_JARS[arm] else None
        if jar is not None and not os.path.isfile(jar):
            failed.append(arm)
            _error_file(out, arm, f"jar not found: {jar!r}")
            continue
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
        cmd = _submit(args.spark_home, os.path.abspath(__file__), ARM_CONFS[arm], jar, app_args)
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
                # maxsplit=5 leaves "engaged answer" in the last field.
                fields = line.split(None, 5)
                # A truncated row is a missing reading, not a crash for the whole summary.
                if len(fields) >= 6:
                    cost[fields[0]] = fields[3]
                    rest = fields[5].split(None, 1)
                    answer[fields[0]] = rest[1] if len(rest) > 1 else ""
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
    failed = []
    if max_delta is None:
        lines.append("  largest per-function difference: no reading (an arm did not run)")
        failed.append("A/A")
    else:
        lines.append(f"  largest per-function difference: {max_delta:.3f} ns/row ({max_name})")
        if max_delta > AA_LIMIT_NS:
            lines.append(f"  FAIL: exceeds the {AA_LIMIT_NS} ns/row bound")
            failed.append("A/A")
    answered = all(arms["stock"][2].get(n) and arms["stock-aa"][2].get(n) for n in names)
    same = all(arms["stock"][2].get(n) == arms["stock-aa"][2].get(n) for n in names)
    if not answered:
        lines.append("  answers identical: no reading (an arm did not run)")
        failed.append("answers")
    else:
        lines.append(f"  answers identical: {'yes' if same else 'NO - investigate'}")
        if not same:
            failed.append("answers")
    non_positive = []
    for arm in ARMS:
        for name in names:
            try:
                if float(arms[arm][1].get(name, "error")) <= 0:
                    non_positive.append(f"{arm}:{name}")
            except ValueError:
                pass
    if non_positive:
        lines.append("  FAIL: non-positive per-row cost: " + ", ".join(non_positive))
        failed.append("cost")
    lines.append(f"status:        {'PASS' if not failed else 'FAIL - ' + ', '.join(failed)}")
    with open(args.out, "w", encoding="ascii") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")
    return 2 if failed else 0


def main(argv):
    args = _parser().parse_args(argv)
    return args.func(args) or 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
