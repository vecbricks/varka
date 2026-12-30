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
# Measure what a fused double math function costs a row, at the SQL surface, on stock
# Spark 4.2.1, Gluten 1.8.0 and Comet 1.2.0, plus a stock/stock A/A control (VARKA-765;
# design in sql/varka/plans/m8/VARKA-765.md). Usage: --help.
#
# `run-all` launches one spark-submit per arm, so no plugin leaks into another; `measure`
# runs under that Spark. The cost is the median interleaved (sum(f(x)) - sum(x)) / rows.
# Part 765b adds the haversine query on two coordinate classes and an exactness count:
# every arm writes (id, value) per expression and `exactness` diffs the raw bits against
# the stock arm's, inside Spark.

import argparse
import glob
import os
import platform
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

ITERATIONS = 6
WARMUPS = 3
# Launches of every arm (VARKA-765d). One JVM launch is one draw of the JIT's luck and the
# machine's noise, and two single launches of stock differed by up to 14 ns/row on a 7763
# (run 50555378297), so each arm is launched this many times, in cycles (stock, stock-aa,
# gluten, comet), and a cell is the median over its launches.
LAUNCHES = 3
# The job's 180-minute timeout bounds this: 5 cycles are 20 launches.
MAX_LAUNCHES = 5
# The two stock readings (each the median over the launches) must agree this closely for the
# machine's noise to be bounded; a pair further apart fails the run rather than decorating
# the summary.
AA_LIMIT_NS = 3.0
# The haversine queries cost tens of ns/row, so the same few percent of run-to-run noise is
# more than 3 ns there: their bound is this share of the dearer stock reading, or 3 ns/row
# when that is larger.
AA_LIMIT_SHARE = 0.05

# The functions the workflow times; the composition is the three in one expression.
FUNCTIONS = ["sinh", "cosh", "tanh", "exp", "expm1"]
# The haversine query (row 770b's VarkaHaversineBenchmark) on its two input classes; each
# class is its own Parquet table, so its control reads the same four columns.
HAVERSINE = {"haversine-world": "world", "haversine-near": "near"}
# The Earth's mean radius in km, and twice it, the literal the query multiplies by.
RADIUS_KM = 6371.0
# Kilometres in one degree of latitude, for the nearby class.
KM_PER_DEGREE = 3.141592653589793 * RADIUS_KM / 180.0
NAMES = FUNCTIONS + ["composition"] + list(HAVERSINE)
ARMS = ["stock", "stock-aa", "gluten", "comet"]

# Each arm's plugin metadata goes into its results file, not the workflow's log.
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


def _haversine_tables(spark, f, root, rows):
    """The two coordinate classes, DOUBLE columns in radians, seeded and written once.

    `world` is any two points; `near` is a point and a second one at a random bearing and
    a distance in [0, 1) km from it. They follow row 770b's classes (the same ranges and
    formulas); the draws come from Spark's seeded `rand` over two fixed partitions, so a
    rerun writes the same table, but not the same numbers as that class's SplittableRandom.
    """
    base = spark.range(0, rows, numPartitions=2)

    def draw(seed, low, high):
        return f.lit(low) + f.rand(seed) * f.lit(high - low)

    world = base.select(
        "id",
        f.radians(draw(770, -90.0, 90.0)).alias("lat1"),
        f.radians(draw(771, -180.0, 180.0)).alias("lon1"),
        f.radians(draw(772, -90.0, 90.0)).alias("lat2"),
        f.radians(draw(773, -180.0, 180.0)).alias("lon2"),
    )
    world.write.mode("overwrite").parquet(os.path.join(root, "world"))
    km, bearing = draw(776, 0.0, 1.0), draw(777, 0.0, 2 * 3.141592653589793)
    lat, lon = draw(774, -80.0, 80.0), draw(775, -180.0, 180.0)
    d_lat = km * f.cos(bearing) / f.lit(KM_PER_DEGREE)
    d_lon = km * f.sin(bearing) / (f.lit(KM_PER_DEGREE) * f.cos(f.radians(lat)))
    near = base.select(
        "id",
        f.radians(lat).alias("lat1"),
        f.radians(lon).alias("lon1"),
        f.radians(lat + d_lat).alias("lat2"),
        f.radians(lon + d_lon).alias("lon2"),
    )
    near.write.mode("overwrite").parquet(os.path.join(root, "near"))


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
    # The id column is the key the exactness step joins on; the timed queries never read it.
    table = spark.range(0, args.rows, numPartitions=2).select("id", x.alias("x"))
    table.write.mode("overwrite").parquet(os.path.join(args.data, "x"))
    _haversine_tables(spark, f, args.data, args.rows)
    for sub in ["x"] + sorted(set(HAVERSINE.values())):
        path = os.path.join(args.data, sub)
        print(f"wrote {spark.read.parquet(path).count()} rows to {path}")
    spark.stop()


def _haversine(f):
    """2 * R * atan2(sqrt(a), sqrt(1 - a)), with the grouping of row 770b's tree."""
    lat1, lon1, lat2, lon2 = (f.col(c) for c in ("lat1", "lon1", "lat2", "lon2"))
    s1 = f.sin((lat2 - lat1) / f.lit(2.0))
    s2 = f.sin((lon2 - lon1) / f.lit(2.0))
    a = s1 * s1 + f.cos(lat1) * f.cos(lat2) * s2 * s2
    return f.lit(2 * RADIUS_KM) * f.atan2(f.sqrt(a), f.sqrt(f.lit(1.0) - a))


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
    if name in HAVERSINE:
        return _haversine(f)
    return table[name]


def _control_of(name):
    """The control for a query: sum(x), or the sum of the same four columns."""
    return "control-" + HAVERSINE[name] if name in HAVERSINE else "control"


def _frame(spark, data, name):
    """The Parquet table a query or its control reads."""
    sub = HAVERSINE.get(name) or {"control-world": "world", "control-near": "near"}.get(name, "x")
    return spark.read.parquet(os.path.join(data, sub))


def _fresh(spark, data, f, name):
    """A new DataFrame per pass: Spark 4.2 reuses a QueryExecution's AQE-materialized
    query stages across collect() calls, so a reused query does no row work after its
    first execution (a Python UDF drops from seconds to tens of milliseconds)."""
    frame = _frame(spark, data, name)
    if name.startswith("control"):
        if name == "control":
            return frame.agg(f.sum(f.col("x")).alias("v"))
        total = f.col("lat1") + f.col("lon1") + f.col("lat2") + f.col("lon2")
        return frame.agg(f.sum(total).alias("v"))
    return frame.agg(f.sum(_expr(f, name)).alias("v"))


def _timed(query):
    start = time.perf_counter()
    query.collect()
    return time.perf_counter() - start


def _plan_lines(query):
    # The plan is read after one execution: under AQE a plugin's columnar rules (Gluten's
    # transformers) are applied as the stages are created, so an unexecuted query still
    # prints Spark's row operators.
    query.collect()
    text = query._jdf.queryExecution().executedPlan().toString()
    # A final adaptive plan also prints the initial plan, all row operators; it is not
    # what ran.
    text = text.split("== Initial Plan ==")[0]
    lines = [line.rstrip() for line in text.splitlines() if any(k in line for k in PLAN_KEYS)]
    return text, lines[:24]


# The plan token each function prints, so engagement is read from the expression text.
TOKENS = {
    "sinh": ["SINH"],
    "cosh": ["COSH"],
    "tanh": ["TANH"],
    "exp": ["EXP"],
    "expm1": ["EXPM1"],
    "composition": ["SINH", "COSH", "TANH"],
    # With a paren, so SIN does not read SINH and no column name matches.
    "atan2": ["ATAN2("],
    "sin": ["SIN("],
    "cos": ["COS("],
    "sqrt": ["SQRT("],
}
TOKENS["haversine-world"] = TOKENS["haversine-near"] = ["ATAN2(", "SIN(", "COS(", "SQRT("]
# The four functions the haversine query is made of, whose native or fallback state is
# recorded one by one.
HAVERSINE_PARTS = ["atan2", "sin", "cos", "sqrt"]
PLUGIN_NODES = {
    "gluten": (
        "ProjectExecTransformer",
        "HashAggregateExecTransformer",
        "HashAggregateTransformer",
    ),
    "comet": ("CometProject", "CometHashAggregate"),
}


def _engaged(engine, plan, name, strict=False):
    """Did the engine run this function itself, or did a Spark row operator carry it?

    A transformer aggregate alone is not proof: Gluten without a Velox `expm1` shows
    `HashAggregateExecTransformer(sum)` over a plain `ProjectExec`, and the function was
    computed by Spark. So a plugin node is believed only when its line names the
    function, and a plain Project/Aggregate line naming it is a fallback. When no line
    names it (Comet's aggregate prints no expressions), a plugin node carries it.
    """
    if engine == "stock":
        return "n/a"
    tokens = TOKENS[name]
    lines = plan.splitlines()

    def names(line, token):
        return token in line.upper()

    def plugin(line):
        return any(node in line for node in PLUGIN_NODES[engine])

    def plain(line):
        return ("Project" in line or "HashAggregate" in line) and not plugin(line)

    # Each token the expression is made of is native when a plugin line names it (the final
    # aggregate Spark keeps after the exchange names it too, and does not count against it),
    # and a fallback when only a plain Spark operator names it. One fallback token makes the
    # whole expression a fallback, since that project then runs in Spark.
    state = {}
    for token in tokens:
        if any(plugin(line) and names(line, token) for line in lines):
            state[token] = "yes"
        elif any(plain(line) and names(line, token) for line in lines):
            state[token] = "no"
    if "no" in state.values():
        return "no"
    if strict and not state:
        # No line names the function: a plugin node elsewhere says nothing about it.
        return "unknown"
    return "yes" if state or any(plugin(line) for line in lines) else "no"


def _answer(spark, data, f, name):
    """The A/A checksum: non-null count and sum of the finite results. The mask tests
    isnan, since Spark's `=` treats NaN as equal to NaN."""
    value = _expr(f, name)
    finite = (
        f.when(f.isnan(value), f.lit(0.0))
        .when(f.abs(value) == f.lit(float("inf")), f.lit(0.0))
        .otherwise(value)
    )
    frame = _frame(spark, data, name)
    row = frame.agg(f.count(value).alias("n"), f.sum(finite).alias("finite")).collect()[0]
    return f"n={row['n']} finite={row['finite']!r}"


def measure(args):
    spark = _session(f"varka-accel-{args.arm}")
    _, f = _spark()
    rows = _frame(spark, args.data, "control").count()
    names = NAMES

    # Every warm-up pass does the real work, so timing starts from a steady code cache.
    for _ in range(WARMUPS):
        for name in ["control", "control-world", "control-near"] + names:
            _timed(_fresh(spark, args.data, f, name))

    measured = {}
    traces = {}
    for name in names:
        control_s, measure_s = [], []
        control = _control_of(name)
        for round_no in range(args.iterations):
            # Alternate the order: a frequency or thermal trend then enters the pair in
            # both directions, bounding the drift instead of folding it into the cost.
            if round_no % 2:
                measure_s.append(_timed(_fresh(spark, args.data, f, name)))
                control_s.append(_timed(_fresh(spark, args.data, f, control)))
            else:
                control_s.append(_timed(_fresh(spark, args.data, f, control)))
                measure_s.append(_timed(_fresh(spark, args.data, f, name)))
        # Median of the interleaved pairwise differences: the alternating order bounds
        # drift and no single outlier pass sets the reading; the smallest pair is kept.
        # The control and measured columns are the round the median came from, so
        # (measured_ms - control_ms) * 1e6 / rows is per_row_ns by construction; the pass
        # minima would come from different rounds and would not reproduce it.
        pairs = sorted(zip(control_s, measure_s), key=lambda pair: pair[1] - pair[0])
        control_mid, measure_mid = pairs[len(pairs) // 2]
        deltas = [m - c for c, m in pairs]
        measured[name] = (
            control_mid,
            measure_mid,
            deltas[len(deltas) // 2],
            deltas[0],
            _answer(spark, args.data, f, name),
        )
        traces[name] = (control_s, measure_s, deltas)

    plans = {name: _plan_lines(_fresh(spark, args.data, f, name)) for name in names}
    plugin, url, sha = PLUGINS[args.arm]
    engine = args.arm.replace("-aa", "")
    composition_plan = plans["composition"][1]
    engaged_plan = _engaged(engine, plans["composition"][0], "composition")
    # Which of the haversine query's four functions the plugin took natively: each token
    # is looked up alone in the world class's plan; the near class's plan has the same shape.
    parts = {p: _engaged(engine, plans["haversine-world"][0], p, True) for p in HAVERSINE_PARTS}
    lines = []
    lines.append("benchmark:     VarkaAcceleratorBenchmark")
    lines.append(f"arm:           {args.arm}")
    lines.append(f"cpu:           {args.cpu or _cpu()}")
    lines.append(f"jdk:           {_java_version(spark)}")
    lines.append(f"datapath:      {args.datapath or 'not probed'}")
    lines.append(f"spark:         {spark.version}")
    lines.append(f"spark-url:     {args.spark_url or 'not recorded'}")
    lines.append(f"spark-sha256:  {args.spark_sha256 or 'not recorded'}")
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
    lines.append("               haversine: two seeded tables of DOUBLE radians, world (any two")
    lines.append("               points) and near (two points within 1 km); R = 6371.0 km")
    lines.append("control:       sum(x); haversine's control is sum(lat1+lon1+lat2+lon2)")
    lines.append("cost:          median of (measured_ms - control_ms) * 1e6 / rows, ns/row")
    lines.append("passes:        every pass rebuilds the DataFrame, so AQE re-executes it")
    engaged_note = {
        "yes": " (the plugin's own line names the function, not a row fallback)",
        "no": " (a plain Spark Project or Aggregate carries it)",
        "n/a": " (stock Spark; no plugin ran)",
    }.get(engaged_plan, "")
    lines.append(f"engaged:       {engaged_plan}{engaged_note}")
    lines.append(
        "haversine native: "
        + " ".join(f"{p}={parts[p]}" for p in HAVERSINE_PARTS)
        + " (per function: yes = the plugin's own line names it, no = a Spark operator does, "
        "unknown = no line names it)"
    )
    lines.append("physical plan:")
    for line in composition_plan:
        lines.append(f"  {line}")
    lines.append("haversine plan:")
    for line in plans["haversine-world"][1]:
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
        control_pair, measure_pair, median_s, min_s, answer = measured[name]
        per_row = median_s / rows * 1e9
        min_pair = min_s / rows * 1e9
        engaged = _engaged(engine, plans[name][0], name)
        lines.append(
            f"{name:<{width}}  {control_pair * 1e3:>11.3f}  {measure_pair * 1e3:>11.3f}  "
            f"{per_row:>10.3f}  {min_pair:>9.3f}  {engaged:>7}  {answer}"
        )
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8", errors="replace") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")
    if args.values_dir:
        try:
            _write_values(spark, args.data, f, args.values_dir, names)
        except Exception as error:
            # The timings are written; losing the values only costs this arm's exactness
            # reading, which then reads "no values" rather than discarding the timing.
            shutil.rmtree(args.values_dir, ignore_errors=True)
            print(f"values not written: {error}", file=sys.stderr)
    spark.stop()


def _write_values(spark, data, f, root, names):
    """Each expression's per-row result, (id, v), so `exactness` can diff arms by raw bits.
    After the timing, so the writes never touch a measured pass."""
    for name in names:
        frame = _frame(spark, data, name)
        frame.select("id", _expr(f, name).alias("v")).write.mode("overwrite").parquet(
            os.path.join(root, name)
        )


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
    """Fresh spark-submits, `--launches` cycles of every arm, so no plugin reaches another
    arm's JVM and stock and stock-aa alternate (stock, stock-aa, gluten, comet, stock, ...)."""
    os.makedirs(args.out_dir, exist_ok=True)
    failed = []
    for arm in ARMS:
        # A rerun or a crashed arm must not leave values for the diff to read as current.
        shutil.rmtree(os.path.join(args.values_dir, arm), ignore_errors=True)
    for launch in range(1, args.launches + 1):
        for arm in ARMS:
            tag = f"{arm}-r{launch}"
            out = os.path.join(args.out_dir, args.arm_file.format(arm=tag))
            jar = getattr(args, ARM_JARS[arm]) if ARM_JARS[arm] else None
            if jar is not None and not os.path.isfile(jar):
                failed.append(tag)
                _error_file(out, arm, args, f"jar not found: {jar!r}")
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
                "--spark-url",
                args.spark_url,
                "--spark-sha256",
                args.spark_sha256,
            ]
            # The values the exactness step diffs are the same on every launch, so the first
            # launch writes them and the later ones do not pay for the write.
            if launch == 1:
                app_args += ["--values-dir", os.path.join(args.values_dir, arm)]
            cmd = _submit(args.spark_home, os.path.abspath(__file__), ARM_CONFS[arm], jar, app_args)
            print("+ " + " ".join(cmd))
            proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
            if proc.returncode != 0:
                failed.append(tag)
                _error_file(out, arm, args, f"exit {proc.returncode}\n{proc.stderr or proc.stdout}")
            else:
                print(proc.stdout[-2000:])
                # An exit 0 can still carry "values not written": keep that line visible.
                for line in proc.stderr.splitlines():
                    if line.startswith("values not written"):
                        print(f"{tag}: {line}", file=sys.stderr)
    # The diff runs on stock Spark whichever arms ran: an arm with no values reads "error".
    exact = _submit(
        args.spark_home,
        os.path.abspath(__file__),
        [],
        None,
        ["exactness", "--values-dir", args.values_dir]
        + ["--out", os.path.join(args.out_dir, args.exactness_file)],
    )
    print("+ " + " ".join(exact))
    proc = subprocess.run(exact, capture_output=True, text=True, errors="replace")
    if proc.returncode != 0:
        failed.append("exactness")
        print(proc.stderr or proc.stdout, file=sys.stderr)
    if failed:
        print(f"steps that could not run: {', '.join(failed)}", file=sys.stderr)
        return 1
    return 0


def _raw_bits(f, column):
    """The IEEE bits of a DOUBLE column. Spark SQL has no bit cast; java_method calls
    the JDK's, which does not canonicalize a NaN."""
    # java_method returns a string; the long's decimal text casts back exactly.
    call = f"java_method('java.lang.Double', 'doubleToRawLongBits', {column})"
    # A null argument makes the reflective call throw, so the null is kept out of it.
    return f.expr(f"CASE WHEN {column} IS NULL THEN NULL ELSE {call} END").cast("long")


def _exact_row(spark, root, name, arm):
    """(rows, differing, non_numeric, max_ulps) of one arm against the stock arm, or None
    when either arm wrote no values.

    A row differs when its raw bits differ, NaN equal to NaN whatever its payload, a null
    matching only a null, and a row one arm lacks. `max_ulps` is the largest distance on
    the ordered-bits line over the rows where both values are numbers; a row that differs
    with a NaN, a null or a missing side has no distance and is counted in `non_numeric`.
    """
    _, f = _spark()
    paths = [os.path.join(root, who, name) for who in ("stock", arm)]
    if not all(os.path.isdir(path) for path in paths):
        return None
    ref = spark.read.parquet(paths[0]).select("id", f.col("v").alias("vb"), f.lit(1).alias("pb"))
    got = spark.read.parquet(paths[1]).select("id", f.col("v").alias("va"), f.lit(1).alias("pa"))
    # java_method is non-deterministic to Spark, so its bits are columns of a projection
    # before the aggregate, not arguments inside it.
    both = got.join(ref, "id", "full_outer")
    both = both.withColumn("ba", _raw_bits(f, "va")).withColumn("bb", _raw_bits(f, "vb"))
    va, vb, ba, bb = f.col("va"), f.col("vb"), f.col("ba"), f.col("bb")
    present = f.col("pa").isNotNull() & f.col("pb").isNotNull()
    numeric = present & va.isNotNull() & vb.isNotNull() & ~f.isnan(va) & ~f.isnan(vb)
    both_nan = present & f.isnan(va) & f.isnan(vb)
    both_null = present & va.isNull() & vb.isNull()
    same = both_null | both_nan | (numeric & (ba == bb))

    def ordered(bits):
        # Monotone in the double: a negative's bits count down from the sign bit, and
        # -0.0 meets +0.0 at zero.
        return f.when(bits >= 0, bits).otherwise(-(bits.bitwiseAND(f.lit(2**63 - 1))))

    gap = f.abs(ordered(ba).cast("decimal(25,0)") - ordered(bb).cast("decimal(25,0)"))
    row = both.agg(
        f.count(f.lit(1)).alias("rows"),
        f.coalesce(f.sum(f.when(same, 0).otherwise(1)), f.lit(0)).alias("differing"),
        f.coalesce(f.sum(f.when(~same & ~numeric, 1).otherwise(0)), f.lit(0)).alias("non_numeric"),
        f.max(f.when(numeric, gap)).alias("max_ulps"),
    ).collect()[0]
    ulps = row["max_ulps"]
    return row["rows"], row["differing"], row["non_numeric"], "0" if ulps is None else str(ulps)


def exactness(args):
    """Diff each arm's per-row bits against the stock arm's, in one stock Spark."""
    spark = _session("varka-accel-exactness")
    lines = [
        "benchmark:     VarkaAcceleratorBenchmark exactness",
        "reference:     the stock arm's per-row results, joined on id",
        "differs:       the raw bits (doubleToRawLongBits) differ; NaN equals NaN; a null",
        "               matches only a null; a row one side lacks differs",
        "max_ulps:      the largest distance in ulps over rows where both are numbers",
        "non_numeric:   differing rows with no distance (a NaN, a null or a missing side)",
        "",
        f"{'function':<16}{'arm':<10}{'rows':>9}{'differing':>11}{'non_numeric':>13}  max_ulps",
    ]
    for name in NAMES:
        for arm in ARMS[1:]:
            got = _exact_row(spark, args.values_dir, name, arm)
            if got is None:
                cells = "  no values: the arm or the stock arm did not run"
            else:
                cells = f"{got[0]:>9}{got[1]:>11}{got[2]:>13}  {got[3]}"
            lines.append(f"{name:<16}{arm:<10}{cells}")
    with open(args.out, "w", encoding="utf-8", errors="replace") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")
    spark.stop()


def _error_file(out, arm, args, detail):
    """An arm that cannot run records its exact error, never a number."""
    _, url, sha = PLUGINS[arm]
    with open(out, "w", encoding="utf-8", errors="replace") as handle:
        handle.write("benchmark:     VarkaAcceleratorBenchmark\n")
        handle.write(f"arm:           {arm}\n")
        handle.write(f"cpu:           {args.cpu or 'unknown'}\n")
        handle.write(f"datapath:      {args.datapath or 'not probed'}\n")
        handle.write(f"plugin-url:    {url}\n")
        handle.write(f"plugin-sha256: {sha}\n")
        handle.write(f"spark-url:     {args.spark_url or 'not recorded'}\n")
        handle.write(f"spark-sha256:  {args.spark_sha256 or 'not recorded'}\n")
        handle.write(f"config:        {CONFIGS[arm]}\n")
        handle.write("status:        ERROR\n")
        handle.write("error:\n")
        for line in detail.strip().splitlines():
            handle.write(f"  {line}\n")


def _selftest_launches():
    """Three launches of one arm: the median ignores one slow launch, and a launch that
    lacks a reading, or answers otherwise, shows."""
    rows = {"sinh": ("10.0", "yes", "n=1"), "exp": ("20.0", "yes", "n=2")}
    texts = []
    for sinh_cost in ("9.0", "30.0", "10.0"):
        body = ["arm: stock", "function  c  m  per_row_ns  min  engaged  answer"]
        for name, (cost, engaged, answer) in rows.items():
            cost = sinh_cost if name == "sinh" else cost
            body.append(f"{name}  1.0  2.0  {cost}  1.0  {engaged}  {answer}")
        texts.append("\n".join(body) + "\n")
    with tempfile.TemporaryDirectory() as root:
        paths = []
        for k, text in enumerate(texts):
            paths.append(os.path.join(root, f"stock-r{k}.txt"))
            with open(paths[-1], "w") as handle:
                handle.write(text)
        assert _expand([os.path.join(root, "stock-r*.txt")]) == paths
        _, cost, engaged, answer, spread = _merge_arm("stock", paths)
        assert cost["sinh"] == "10.000" and cost["exp"] == "20.000", cost
        assert (
            spread["sinh"] == 21.0 and engaged["sinh"] == "yes" and answer["exp"].strip() == "n=2"
        )
        with open(paths[1], "w") as handle:
            handle.write("arm: stock\nstatus: ERROR\n")
        assert "sinh" not in _merge_arm("stock", paths)[1]


def _selftest_classes():
    """A Varka column is read from the arms' CPU class only."""
    z3, z5 = "AMD EPYC 7763 64-Core Processor", "AMD EPYC 9V45 96-Core Processor"
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "VarkaQ-jdk25-results.txt")
        with open(path, "w") as handle:
            handle.write(f"OpenJDK 25 on Linux 6.17\n{z5}\nt:    Best Time(ms)\nrow\n")
        _check_class("--varka", path, z5, None)
        for cpu in (z3, "unknown", ""):
            try:
                _check_class("--varka", path, cpu, None)
                raise AssertionError(f"a 9V45 file was accepted for {cpu!r}")
            except SystemExit as error:
                assert "epyc9v45" in str(error), error


def selftest(args):
    """Fixtures for the engagement rule: a plugin node alone must not claim the function."""
    cases = [
        ("gluten", "HashAggregateExecTransformer [sum(EXPM1(x))]", "expm1", "yes"),
        (
            "gluten",
            "HashAggregateExecTransformer [sum(v)]\n+- ProjectExec [EXPM1(x) AS v]",
            "expm1",
            "no",
        ),
        ("gluten", "FileFileSourceScanExecTransformer\n+- ProjectExec [SINH(x)]", "sinh", "no"),
        ("comet", "CometHashAggregate\n+- CometNativeScan", "sinh", "yes"),
        ("comet", "CometHashAggregate\n+- Project [EXPM1(x)]", "expm1", "no"),
        ("stock", "HashAggregate [sum(EXPM1(x))]", "expm1", "n/a"),
        # The haversine query: every function on the plugin's line, or one left to Spark.
        (
            "gluten",
            "HashAggregateExecTransformer [sum(v)]\n"
            "+- ProjectExecTransformer [(2.0 * ATAN2(SQRT(a), SQRT(1.0 - a)))] SIN(d) COS(d)",
            "haversine-world",
            "yes",
        ),
        (
            "gluten",
            "HashAggregateExecTransformer [sum(v)]\n+- ProjectExec [(2.0 * ATAN2(SQRT(a)))]",
            "haversine-near",
            "no",
        ),
        ("comet", "CometProject [SIN(d), COS(d)]\nProject [ATAN2(a, b)]", "atan2", "no"),
        ("comet", "CometProject [SINH(d)]", "sin", "yes"),
    ]
    for engine, plan, name, want in cases:
        got = _engaged(engine, plan, name)
        assert got == want, (engine, name, got, want)
    # SIN( must not read SINH(: the plugin names sinh, not sin.
    assert _engaged("comet", "CometProject [SINH(d)]\nProject [SIN(d)]", "sin") == "no"
    assert _engaged("comet", "CometProject [SINH(d)]", "sin", True) == "unknown"
    assert _engaged("comet", "CometProject [SIN(d)]", "sin", True) == "yes"
    assert _aa_limit("haversine-world", "100.0", "103.0") == 5.15
    assert _aa_limit("sinh", "100.0", "103.0") == AA_LIMIT_NS
    _selftest_launches()
    _selftest_classes()
    table = (
        "nearby, two points within 1 km, 256 passes over 16384 rows:  Best Time(ms)\n"
        "---------------------------------\n"
        "vanilla Spark, stock codegen          100  101  1  30.0  33.3  1.0X\n"
        "Varka kernel, atan2 the per-lane call  60   61  1  50.0  20.0  1.7X\n"
        "Varka kernel, atan2 the fdlibm port    30   31  1  90.0  11.1  3.0X\n"
        "\n"
        "world, any two points, 256 passes over 16384 rows:  Best Time(ms)\n"
        "Varka kernel, atan2 the per-lane call  80   81  1  40.0  25.0  1.0X\n"
    )
    with tempfile.NamedTemporaryFile("w", suffix=".txt") as fixture:
        fixture.write(table)
        fixture.flush()
        near = _varka_haversine_cell(fixture.name, "haversine-near")
        world = _varka_haversine_cell(fixture.name, "haversine-world")
    assert near == "call 20.0 / port 11.1", near
    assert world == "call 25.0 / port absent", world
    assert "not this workflow" in _varka_haversine_cell("", "haversine-world")
    print(f"selftest: {len(cases) + 13} cases passed")
    return 0


def _rounds(value):
    """An even count of at least four, so control-first and measured-first balance."""
    count = int(value)
    if count < 4 or count % 2:
        raise argparse.ArgumentTypeError("iterations must be an even number >= 4")
    return count


def _launches(value):
    count = int(value)
    if not 1 <= count <= MAX_LAUNCHES:
        raise argparse.ArgumentTypeError(f"launches must be 1 to {MAX_LAUNCHES}")
    return count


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
    one.add_argument("--iterations", type=_rounds, default=ITERATIONS)
    one.add_argument("--cpu", default="")
    one.add_argument("--datapath", default="")
    one.add_argument("--spark-url", default="")
    one.add_argument("--spark-sha256", default="")
    one.add_argument("--values-dir", default="", help="write (id, v) per expression here")
    one.set_defaults(func=measure)

    every = sub.add_parser("run-all", help="one fresh spark-submit per arm")
    every.add_argument("--spark-home", required=True)
    every.add_argument("--data", required=True)
    every.add_argument("--out-dir", required=True)
    every.add_argument("--gluten-jar", required=True)
    every.add_argument("--comet-jar", required=True)
    every.add_argument("--values-dir", required=True, help="scratch: each arm's (id, v)")
    every.add_argument(
        "--exactness-file", default="VarkaAcceleratorBenchmark-spark421-exactness-jdk17-results.txt"
    )
    every.add_argument("--iterations", type=_rounds, default=ITERATIONS)
    every.add_argument(
        "--launches",
        type=_launches,
        default=LAUNCHES,
        help="launches of every arm; cells are medians",
    )
    every.add_argument("--cpu", default="")
    every.add_argument("--datapath", default="")
    every.add_argument("--spark-url", default="")
    every.add_argument("--spark-sha256", default="")
    every.add_argument(
        "--arm-file", default="VarkaAcceleratorBenchmark-spark421-{arm}-jdk17-results.txt"
    )
    every.set_defaults(func=run_all)

    diff = sub.add_parser("exactness", help="diff each arm's bits against stock's, in Spark")
    diff.add_argument("--values-dir", required=True)
    diff.add_argument("--out", required=True)
    diff.set_defaults(func=exactness)

    test = sub.add_parser("selftest", help="the engagement rule on fixture plans")
    test.set_defaults(func=selftest)

    join = sub.add_parser("summarize", help="join the arms and row 764 into one table")
    join.add_argument("--out", required=True)
    for arm in ARMS:
        join.add_argument(
            f"--{arm}",
            required=True,
            nargs="+",
            help="the arm's launch files; a pattern with * is expanded",
        )
    join.add_argument("--launches", type=_launches, default=LAUNCHES)
    join.add_argument("--varka", default="", help="row 764's committed results file")
    join.add_argument("--exactness", required=True, help="the exactness step's file")
    join.add_argument(
        "--cpu-width",
        type=int,
        help="the MaxVectorSize the arms' JVM picks by default, which a 9V74's class needs",
    )
    join.add_argument(
        "--no-baseline",
        action="append",
        default=[],
        choices=["varka", "varka-haversine"],
        help="say in that column that no results file of this CPU class is committed",
    )
    join.add_argument(
        "--varka-haversine", default="", help="a committed VarkaHaversineBenchmark results file"
    )
    join.set_defaults(func=summarize)
    return parser


def _read_arm(path):
    """(header, {function: per_row_ns}, {function: engaged}, {function: answer}) from one arm."""
    header, cost, engaged, answer = {}, {}, {}, {}
    with open(path, encoding="utf-8", errors="replace") as handle:
        for line in handle:
            if line.startswith("function") or line.startswith("---"):
                continue
            match = re.match(
                r"^(sinh|cosh|tanh|exp|expm1|composition|haversine-world|haversine-near)\s", line
            )
            if match:
                # maxsplit=5 leaves "engaged answer" in the last field.
                fields = line.split(None, 5)
                # A truncated row is a missing reading, not a crash for the whole summary.
                if len(fields) >= 6:
                    cost[fields[0]] = fields[3]
                    rest = fields[5].split(None, 1)
                    engaged[fields[0]] = rest[0] if rest else ""
                    answer[fields[0]] = rest[1] if len(rest) > 1 else ""
            elif ":" in line and not line.startswith(" "):
                key, _, value = line.partition(":")
                header[key.strip()] = value.strip()
    return header, cost, engaged, answer


def _expand(specs):
    """The files named by `specs`; a pattern with a wildcard is expanded, sorted."""
    paths = []
    for spec in specs:
        paths += sorted(glob.glob(spec)) if any(c in spec for c in "*?[") else [spec]
    return paths


def _merge_arm(arm, paths):
    """One arm's launch files as one reading: (header, {function: median per_row_ns},
    {function: engaged}, {function: answer}, {function: max - min per_row_ns}).

    A function missing from any launch is missing from the result, so a failed launch shows
    as the arm's error and is not hidden by the launches that ran. Launches that disagree on
    `engaged` read `mixed`, and on the answer `differs: ...`, which fails the A/A check.
    """
    if not paths:
        raise SystemExit(f"summarize: no launch file for the {arm} arm")
    reads = [_read_arm(path) for path in paths]
    cost, engaged, answer, spread = {}, {}, {}, {}
    for name in NAMES:
        got = [read[1].get(name) for read in reads]
        try:
            nums = [float(v) for v in got if v is not None]
        except ValueError:
            continue
        if len(nums) != len(reads):
            continue
        cost[name] = f"{statistics.median(nums):.3f}"
        spread[name] = max(nums) - min(nums)
        for table, column in ((engaged, 2), (answer, 3)):
            seen = sorted({read[column].get(name, "") for read in reads})
            if len(seen) == 1:
                table[name] = seen[0]
            else:
                table[name] = "mixed" if table is engaged else "differs: " + " | ".join(seen)
    # The header of the first launch that wrote one: a launch that failed has only its error.
    header = next((read[0] for read in reads if "jdk" in read[0]), reads[0][0])
    return header, cost, engaged, answer, spread


def _varka_cell(path, name):
    """The ordinary class's port-inline Per Row(ns) from row 764's benchmark, if present."""
    headings = {
        "sinh": "sinh(x)",
        "cosh": "cosh(x)",
        "tanh": "tanh(x)",
        "exp": "exp(x)",
        "expm1": "expm1(x)",
    }
    wanted = headings.get(name)
    if not wanted:
        return "Varka: no single-kernel reading (composition), not this workflow"
    if not path:
        return "Varka: from row 764's run, not this workflow"
    with open(path, encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    if wanted not in text:
        return f"Varka: the named benchmark does not measure {name}, not this workflow"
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


# The titles and case labels VarkaHaversineBenchmark prints; a table starts at the class's
# title line and its Varka rows follow until the next blank line.
HAVERSINE_CLASS_TITLES = {
    "haversine-world": "world, any two points",
    "haversine-near": "nearby, two points within 1 km",
}
HAVERSINE_VARKA_CASES = (
    ("call", "Varka kernel, atan2 the per-lane call"),
    ("port", "Varka kernel, atan2 the fdlibm port"),
)


def _varka_haversine_cell(path, name):
    """Per Row(ns) of the two Varka kernels, `call / port`, from a committed
    VarkaHaversineBenchmark file, or the marked placeholder when none is named."""
    if not path:
        return "Varka: from row 770b's VarkaHaversineBenchmark, not this workflow"
    with open(path, encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    title = HAVERSINE_CLASS_TITLES[name]
    found = {}
    # A table runs from the title line to the blank line after its rows.
    for block in re.split(r"\n\s*\n", text):
        if not any(line.startswith(title) for line in block.splitlines()):
            continue
        for line in block.splitlines():
            for key, label in HAVERSINE_VARKA_CASES:
                fields = line.split()
                # The first match is the default row: a later `, 256-bit species` row
                # starts with the same label and must not replace it.
                if line.startswith(label) and len(fields) >= 7 and key not in found:
                    found[key] = fields[-2]
    if not found:
        return f"Varka: the named file has no {title} table, not this workflow"
    return " / ".join(f"{key} {found.get(key, 'absent')}" for key, _ in HAVERSINE_VARKA_CASES)


def _read_exactness(path):
    """{(function, arm): (differing, non_numeric, max_ulps)}; an arm with no values is absent."""
    table = {}
    with open(path, encoding="utf-8", errors="replace") as handle:
        for line in handle:
            fields = line.split()
            if len(fields) == 6 and fields[1] in ARMS and fields[2].isdigit():
                table[(fields[0], fields[1])] = tuple(fields[3:])
    return table


def _aa_limit(name, stock, stock_aa):
    """3 ns/row, or for the haversine queries 5% of the dearer reading when that is more."""
    if name not in HAVERSINE:
        return AA_LIMIT_NS
    try:
        return max(AA_LIMIT_NS, AA_LIMIT_SHARE * max(float(stock), float(stock_aa)))
    except ValueError:
        return AA_LIMIT_NS


def _check_class(flag, path, cpu, width):
    """Refuses a Varka results file that another CPU class than the arms' measured."""
    from varka_cpu_class import cpu_class, tables

    with open(path, encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    provenance = None
    prov = re.sub(r"-results\.txt$", "-provenance.txt", path)
    if prov != path and os.path.exists(prov):
        with open(prov, encoding="utf-8", errors="replace") as handle:
            provenance = handle.read()
    want = cpu_class(cpu, width)
    found = {c for _, _, c in tables(text, path, provenance)}
    if want is None or (found and found != {want}):
        of = ", ".join(sorted(str(c) for c in found))
        raise SystemExit(
            f"summarize: {flag} {path} was measured by the CPU class {of}, the arms by {want}; "
            "a Varka column is read from the same class only (dev/varka_cpu_class.py)"
        )


def summarize(args):
    arms = {}
    for arm in ARMS:
        paths = _expand(getattr(args, arm.replace("-", "_")))
        if len(paths) != args.launches:
            raise SystemExit(
                f"summarize: the {arm} arm has {len(paths)} launch files, not {args.launches}"
            )
        arms[arm] = _merge_arm(arm, paths)
    # A named file that is not there is a dispatch error, not the unnamed placeholder: a
    # typo would otherwise commit a summary with no Varka column and no complaint.
    if args.varka and not os.path.exists(args.varka):
        raise SystemExit(f"summarize: --varka names a file that does not exist: {args.varka}")
    if args.varka_haversine and not os.path.exists(args.varka_haversine):
        raise SystemExit(
            f"summarize: --varka-haversine names a file that does not exist: {args.varka_haversine}"
        )
    stock = arms["stock"][0]
    for flag, path in (("--varka", args.varka), ("--varka-haversine", args.varka_haversine)):
        if path:
            _check_class(flag, path, stock.get("cpu", ""), args.cpu_width)
    missing = set(args.no_baseline)
    names = NAMES
    exact = _read_exactness(args.exactness)
    lines = []
    lines.append("benchmark:     VarkaAcceleratorBenchmark summary")
    lines.append(f"cpu:           {stock.get('cpu', 'unknown')}")
    lines.append(f"jdk:           {stock.get('jdk', 'unknown')}")
    lines.append(f"spark:         {stock.get('spark', 'unknown')}")
    lines.append(f"rows:          {stock.get('rows', 'unknown')}")
    lines.append(
        f"launches:      {args.launches} per arm, in cycles; every cell is the median over them"
    )
    lines.append(
        "varka:         "
        + (
            "no baseline of this class"
            if "varka" in missing
            else args.varka or "row 764's results file not named in this dispatch"
        )
    )
    lines.append(
        "varka haversine: "
        + (
            "no baseline of this class"
            if "varka-haversine" in missing
            else args.varka_haversine or "no VarkaHaversineBenchmark file named in this dispatch"
        )
    )
    lines.append("")
    header = (
        f"{'function':<16}{'stock':>10}{'stock-aa':>10}{'gluten':>10}{'comet':>10}"
        "  varka (rows 764, 770b)"
    )
    lines.append(header)
    max_delta = None
    max_name = ""
    over = []
    for name in names:
        cells = {arm: arms[arm][1].get(name, "error") for arm in ARMS}
        try:
            delta = abs(float(cells["stock"]) - float(cells["stock-aa"]))
        except ValueError:
            delta = None
        if delta is not None and (max_delta is None or delta > max_delta):
            max_delta, max_name = delta, name
        if delta is not None and delta > _aa_limit(name, cells["stock"], cells["stock-aa"]):
            over.append(name)
        if ("varka-haversine" if name in HAVERSINE else "varka") in missing:
            varka = "Varka: no baseline of this class"
        elif name in HAVERSINE:
            varka = _varka_haversine_cell(args.varka_haversine, name)
        else:
            varka = _varka_cell(args.varka, name)
        lines.append(
            f"{name:<16}{cells['stock']:>10}{cells['stock-aa']:>10}"
            f"{cells['gluten']:>10}{cells['comet']:>10}  {varka}"
        )
    # A plugin that left a function to Spark appears in its column with a Spark-computed
    # cost; the per-arm files say so in their engaged column, and the summary is the table
    # readers compare, so name those functions here too.
    for arm in ("gluten", "comet"):
        left = [
            n
            for n in names
            if arms[arm][1].get(n, "error") != "error"
            and arms[arm][2].get(n, "") not in ("yes", "mixed")
        ]
        if left:
            lines.append(f"{arm} left to Spark (engaged: no): {', '.join(left)}")
        # A function the plugin took in some launches only is a median over two code paths.
        mixed = [n for n in names if arms[arm][2].get(n, "") == "mixed"]
        if mixed:
            lines.append(
                f"{arm} engaged in some launches only (not comparable): {', '.join(mixed)}"
            )
    lines.append("")
    lines.append("exactness against the stock arm: rows whose raw bits differ / largest ulps")
    lines.append(f"{'function':<17}{'stock-aa':>16}{'gluten':>16}{'comet':>16}")
    for name in names:
        cells = []
        for arm in ARMS[1:]:
            got = exact.get((name, arm))
            cells.append("no reading" if got is None else f"{got[0]} / {got[2]}")
        lines.append(f"{name:<17}{cells[0]:>16}{cells[1]:>16}{cells[2]:>16}")
    lines.append(
        "varka: 0 differing rows by construction; VarkaHaversineBenchmark fails its run on any"
    )
    lines.append("  row whose raw bits differ from vanilla Spark's (checked, not measured here)")
    lines.append("")
    lines.append("A/A (stock vs stock-aa):")
    failed = []
    if max_delta is None:
        lines.append(
            "  largest per-function difference of the medians: no reading (an arm did not run)"
        )
        failed.append("A/A")
    else:
        lines.append(
            f"  largest per-function difference of the medians: {max_delta:.3f} ns/row ({max_name})"
        )
        for arm in ("stock", "stock-aa"):
            top = max(arms[arm][4].items(), key=lambda item: item[1], default=None)
            if top is not None:
                lines.append(
                    f"  largest spread over {args.launches} launches, {arm}: "
                    f"{top[1]:.3f} ns/row ({top[0]})"
                )
        if over:
            lines.append(
                f"  FAIL: exceeds the bound ({AA_LIMIT_NS} ns/row; haversine "
                f"{AA_LIMIT_SHARE:.0%} of the stock reading if more): {', '.join(over)}"
            )
            failed.append("A/A")
    answered = all(arms["stock"][3].get(n) and arms["stock-aa"][3].get(n) for n in names)
    same = all(arms["stock"][3].get(n) == arms["stock-aa"][3].get(n) for n in names)
    if not answered:
        lines.append("  answers identical: no reading (an arm did not run)")
        failed.append("answers")
    else:
        lines.append(f"  answers identical: {'yes' if same else 'NO - investigate'}")
        if not same:
            failed.append("answers")
    drift = [n for n in names if exact.get((n, "stock-aa"), ("no",))[0] != "0"]
    if drift:
        lines.append("  FAIL: exactness A/A is not 0 differing rows: " + ", ".join(drift))
        failed.append("exactness A/A")
    unread = [
        f"{arm}:{n}"
        for arm in ARMS
        if arm not in ("stock", "stock-aa")
        for n in names
        if arms[arm][1].get(n, "error") != "error" and (n, arm) not in exact
    ]
    if unread:
        lines.append("  FAIL: no exactness reading for a timed arm: " + ", ".join(unread))
        failed.append("exactness")
    broken = [
        f"{arm}:{n}" for arm in ARMS for n in names if arms[arm][1].get(n, "error") == "error"
    ]
    if broken:
        lines.append("  FAIL: arm did not run or wrote no reading: " + ", ".join(broken))
        failed.append("arm error")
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
    with open(args.out, "w", encoding="utf-8", errors="replace") as handle:
        handle.write("\n".join(lines) + "\n")
    print(f"wrote {args.out}")
    return 2 if failed else 0


def main(argv):
    args = _parser().parse_args(argv)
    return args.func(args) or 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
