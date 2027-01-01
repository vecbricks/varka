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
"""The steps of the nightly never-slower gate, `.github/workflows/varka-never-slower.yml`.

    dev/varka_never_slower_ci.py plan [--shard K] [--widths W] [--cpu MODEL] [--plant SQL]
    dev/varka_never_slower_ci.py draw --shard K --cpu MODEL --out DIR
    dev/varka_never_slower_ci.py run --shard K --widths W [--warm-up off] [--plant SQL]
                                     --build-dir DIR --out DIR
    dev/varka_never_slower_ci.py report --shards JSON --widths W [--plant SQL] --out DIR RUNS
    dev/varka_never_slower_ci.py --selftest

`plan` checks a dispatch's inputs and says which shards run. An empty input means its default:
every shard, both widths, WANTED_CPU, no plant. A planted row without a shard runs its own alone.

`draw` reads the runner's CPU before anything is built or downloaded. The CPU is a part of a model
name, or `any`; WANTED_CPU below is the one place that says what the nightly measures on. It
answers `drawn=true` or `drawn=false`, and a miss is no failure: the shard's next try draws again.

`run` times one shard, the rows k mod SHARDS, with VarkaNeverSlowerBenchmark, each under every
consumer the verdict's tool names. At each width one JVM times every row, and then two more time
the rows `dev/varka_never_slower.py suspects` names. A JVM that exits with an error, runs past
JVM_MINUTES or writes other rows than it was given fails the shard, since the verdict's tool would
see only missing rows. Its lines are kept as `.partial`, which `report` does not read.

`report` reads the directories the shards' tries uploaded, one a try, and hands each width's files
to `dev/varka_never_slower.py check`, those of each CPU apart. It fails when a verdict fails, or
when a shard failed or left no record. A shard that never drew the CPU is named and does not fail,
so a night on which none did ends green, with a warning. The plant is under the consumer `count`
alone. With one it says whether the planted row was found slow; the run fails either way, and also
when the row was not measured.
"""

import argparse
import contextlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import varka_never_slower as gate

ROOT = Path(__file__).resolve().parent.parent
# What the nightly measures on: a part of the CPU's model name, or ANY_CPU for whatever comes.
WANTED_CPU = "AMD EPYC 7763"
ANY_CPU = "any"
# By the estimate of VARKA-680.md 9.2, which keeps the longest JVM of a shard under JVM_MINUTES. The
# workflow runs them all at once, so this is also how many of the project's 20 slots a night takes.
SHARDS = 12
CLASS = "org.apache.spark.sql.execution.benchmark.VarkaNeverSlowerBenchmark"
# The runner has 16 GB. Two sessions hold a table of about 600 MB each beside the timed queries;
# a heap of fixed size does not grow in the middle of a row.
HEAP = "8g"
JVM_MINUTES = 45
# The jobs of a shard's chain in varka-never-slower-shard.yml.
TRIES = 8
# The test classes' own logging writes several lines a query to a file, inside the timed runs.
LOGGING = """rootLogger.level = warn
rootLogger.appenderRef.err.ref = err
appender.err.type = Console
appender.err.name = err
appender.err.target = SYSTEM_ERR
"""


def summary(text):
    """Prints `text`, and adds it to the job's summary on a runner."""
    print(text, flush=True)
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as f:
            f.write(text + "\n")


def output(**values):
    """Prints a step's outputs, and sets them on a runner."""
    lines = "".join(f"{k}={v}\n" for k, v in values.items())
    print(lines, end="", flush=True)
    path = os.environ.get("GITHUB_OUTPUT")
    if path:
        with open(path, "a", encoding="utf-8") as f:
            f.write(lines)


def annotate(level, title, text):
    escaped = text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    # A comma or a colon would end the title.
    print(f"::{level} title={title.replace(',', '%2C').replace(':', '%3A')}::{escaped}", flush=True)


def all_rows():
    """The rows in the order the benchmark slices them: the table's, then the compositions."""
    return list(gate.read_table(gate.COVERAGE, gate.COMPOSITIONS)[0])


def shard_rows(shard):
    """The (consumer, sql) a shard times: a row of it under every consumer."""
    return [(consumer, sql) for sql in all_rows()[shard::SHARDS] for consumer in gate.CONSUMERS]


def plan(shard, widths, cpu, plant):
    """The run's (shards, widths, CPU) for a dispatch's inputs; ValueError for a wrong one."""
    if shard and not (shard.isascii() and shard.isdigit() and int(shard) < SHARDS):
        raise ValueError(f"shard must be 0 to {SHARDS - 1} or empty, not {shard!r}")
    known = [str(w) for w in gate.WIDTHS]
    if widths not in ("", "both", *known):
        raise ValueError(f"widths must be both, {' or '.join(known)}, not {widths!r}")
    if not re.fullmatch(r"[\w .()@-]*", cpu, re.ASCII):
        raise ValueError(f"cpu must be a part of a model name, or {ANY_CPU}, not {cpu!r}")
    shards = [int(shard)] if shard else list(range(SHARDS))
    if plant:
        rows = all_rows()
        if plant not in rows:
            raise ValueError(f"no row to plant in the table or the compositions: {plant!r}")
        home = rows.index(plant) % SHARDS
        if shard and int(shard) != home:
            raise ValueError(f"the planted row is in shard {home}, not {shard}")
        shards = [home]
    picked = " ".join(known) if widths in ("", "both") else widths
    return shards, picked, cpu.strip() or WANTED_CPU


def runner_cpu():
    """The model name the benchmark also prints, by Spark's `Benchmark.getProcessorName`."""
    with open("/proc/cpuinfo", encoding="utf-8") as f:
        for line in f:
            if line.startswith("model name"):
                return line.split(":", 1)[1].strip()
    return "unknown"


def draw(shard, wanted, model, out, number, attempt=1):
    """Whether try `number` drew a CPU to measure on; `draw.json` records it for the report."""
    drawn = wanted.lower() == ANY_CPU or wanted.lower() in model.lower()
    out.mkdir(parents=True, exist_ok=True)
    record = {"shard": shard, "attempt": attempt, "try": number, "cpu": model, "drawn": drawn}
    (out / "draw.json").write_text(json.dumps(record))
    return drawn


def java(build_dir, width, properties, tmp):
    """The benchmark's command. Of an option given twice the JVM takes the last."""
    options = [o for o in (build_dir / "jvm.opts").read_text().splitlines() if o.strip()]
    return [
        "java",
        *options,
        f"-Xms{HEAP}",
        f"-Xmx{HEAP}",
        # These settings of the test JVMs slow the code that is timed, as their logging does.
        "-da",
        "-Dspark.memory.debugFill=false",
        f"-XX:MaxVectorSize={width // 8}",
        f"-Djava.io.tmpdir={tmp}",
        f"-Dlog4j2.configurationFile={tmp / 'log4j2.properties'}",
        f"-XX:ErrorFile={tmp.parent / 'hs_err_%p.log'}",
        *(f"-Dvarka.neverSlower.{k}={v}" for k, v in properties.items()),
        "-cp",
        (build_dir / "classpath").read_text().strip(),
        CLASS,
    ]


def launch(command, out, err):
    """Runs the JVM with its output in two files, and says how it ended: None for well."""
    env = dict(os.environ, SPARK_TESTING="1", SPARK_SCALA_VERSION="2.13")
    # The benchmark's lines are read from its output, not from a results file of Spark's harness.
    env.pop("SPARK_GENERATE_BENCHMARK_FILES", None)
    home = out.parent / "tmp"
    with open(out, "w") as o, open(err, "w") as e:
        try:
            status = subprocess.run(
                command, stdout=o, stderr=e, env=env, cwd=home, timeout=JVM_MINUTES * 60
            ).returncode
        except subprocess.TimeoutExpired:
            return f"ran past {JVM_MINUTES} minutes"
    return f"exited with {status}" if status else None


def time_rows(rows, width, name, properties, build_dir, out, start):
    """One JVM over `rows`: its file of lines. RuntimeError if it did not time each of them."""
    lines, err = out / f"{name}.partial", out / f"{name}.err"
    tmp = out / "tmp"
    tmp.mkdir(exist_ok=True)
    (tmp / "log4j2.properties").write_text(LOGGING)
    began = time.monotonic()
    problem = start(java(build_dir, width, properties, tmp), lines, err)
    cold = []
    try:
        read = gate.read_results([lines], width)
        cold = [" ".join(row) for row, got in read.items() if got[0].status == "cold"]
        _, _, warm_up = gate.read_run(lines)
        if problem is None and warm_up != properties["warmup"]:
            problem = f"ran with the kernel warm-up {warm_up}"
    except gate.Unusable as e:
        read, problem = {}, problem or str(e)
    if problem is None and set(read) != set(rows):
        problem = "ended well without a line for each row"
    seconds = time.monotonic() - began
    print(f"{name}: {len(read)} of {len(rows)} rows in {seconds:.0f} s", flush=True)
    if problem:
        print("\n".join(err.read_text(errors="replace").splitlines()[-40:]), flush=True)
        said = f"{name}: the JVM {problem}; {len(read)} of {len(rows)} rows read"
        if cold:
            # Each waited a minute for its warm-up, which alone can use up the JVM's time.
            said += f", {len(cold)} of them not warmed: {'; '.join(cold)}"
        raise RuntimeError(said)
    return lines.rename(out / f"{name}.txt"), seconds


def run_width(shard, width, warm_up, plant, build_dir, out, start):
    """The shard at one width: every row in one JVM, then the suspects in the ones after it."""
    rows, files, said = shard_rows(shard), [], []
    given = {"slice": f"{shard}/{SHARDS}", "warmup": warm_up}
    for k in range(1, gate.MIN_READINGS + 1):
        if files:
            rows = gate.suspects(gate.read_results(files, width))
            if not rows:
                break
            # The file alone picks the rows: the benchmark would take a slice of the file's rows.
            given = {"rows": out / f"{width}-{shard}-{k}.rows", "warmup": warm_up}
            given["rows"].write_text("".join("\t".join(row) + "\n" for row in rows))
        if plant:
            given["plant"] = plant
        name = f"{width}-{shard}-{k}"
        lines, seconds = time_rows(rows, width, name, given, build_dir, out, start)
        files.append(lines)
        said.append(f"{len(rows)} rows in {seconds:.0f} s")
    how = f"{width} bits, kernel warm-up {warm_up}"
    summary(f"- shard {shard}, {how}: {', then '.join(said)}")


def run(shard, widths, plant, build_dir, out, start=launch, warm_up="on"):
    """Times the shard at each width; the failures, which `result.json` holds too."""
    out.mkdir(parents=True, exist_ok=True)
    failures = []
    for width in widths:
        try:
            run_width(shard, width, warm_up, plant, build_dir, out, start)
        except (RuntimeError, gate.Unusable) as e:
            failures.append(str(e))
            summary(f"- shard {shard}, {width} bits: FAILED, {e}")
            annotate("error", f"Shard {shard} failed", str(e))
    (out / "result.json").write_text(json.dumps({"failures": failures}))
    return failures


def shard_state(tries):
    """(what became of a shard, whether that fails the run), from its tries' (directory, record)."""
    if not tries:
        return "left no record", True
    missed = ", ".join(sorted({x["cpu"] for _, x in tries if not x["drawn"]}))
    out, last = max(tries, key=lambda t: t[1]["try"])
    if not last["drawn"]:
        lost = last["try"] < TRIES
        return f"{'lost after' if lost else 'not read in'} {last['try']} tries: {missed}", lost
    if not (out / "result.json").exists():
        return "ended before its run did", True
    failures = json.loads((out / "result.json").read_text())["failures"]
    return "; ".join(failures) or f"read, on try {last['try']}", bool(failures)


def without_unread(lines):
    """The report's lines less the unread rows' names, 2200 of them in a run of one shard."""
    kept, skipping = [], False
    for line in lines:
        if not line.startswith("  "):
            skipping = line.startswith("unread")
        if not (skipping and line.startswith("  ")):
            kept.append(line)
    return kept


def judge(cpu, width, warm_up, files, plant, out):
    """The verdict on one CPU's files of a width: (the tool's lines, whether the run fails)."""
    slug = re.sub(r"[^a-z0-9]+", "-", cpu.lower()).strip("-")
    slug += "" if warm_up == "on" else "-warm-up-off"
    table = out / f"never-slower-{width}-{slug}.tsv"
    command = [sys.executable, gate.__file__, "check", "--width", str(width), "--out", table]
    done = subprocess.run([*command, *files], capture_output=True, text=True)
    lines = (done.stdout + done.stderr).splitlines()
    failing = done.returncode != 0
    if failing:
        annotate("error", f"Never slower, {width} bits", lines[-1] if lines else "no verdict")
    if plant:
        kinds = {(c[1], c[0]): c[2] for _, c in gate.fields(table)} if table.exists() else {}
        kind = kinds.get(("count", plant), "unread")
        caught = kind in gate.SLOW
        lines.append(
            f"The planted row is found slow, as it must be: {plant}"
            if caught
            else f"THE PLANTED ROW IS NOT FOUND SLOW, but `{kind}`: {plant}"
        )
        if not caught:
            annotate("error", "The plant", lines[-1])
            failing = True
    return lines, failing


def report(runs, shards, widths, plant, out):
    """Writes the run's report; whether it fails."""
    out.mkdir(parents=True, exist_ok=True)
    records = [(p.parent, json.loads(p.read_text())) for p in sorted(runs.glob("*/draw.json"))]
    # A rerun of the workflow keeps the earlier attempt's artifacts, which are not this one's.
    newest = {}
    for _, x in records:
        newest[x["shard"]] = max(x["attempt"], newest.get(x["shard"], 0))
    tries = [(d, x) for d, x in records if x["attempt"] == newest[x["shard"]]]
    states = {k: shard_state([t for t in tries if t[1]["shard"] == k]) for k in shards}
    failing = any(failed for _, failed in states.values())
    full = [f"shard {k}: {'FAILED, ' if bad else ''}{said}" for k, (said, bad) in states.items()]
    measured = {}
    for path in sorted(f for d, _ in tries for f in d.glob("*-*-*.txt")):
        measured.setdefault(gate.read_run(path), []).append(path)
    for (width, cpu, warm_up), files in sorted(measured.items()):
        lines, bad = judge(cpu, width, warm_up, files, plant, out)
        failing |= bad
        full += ["", f"== {width} bits, {cpu}, kernel warm-up {warm_up}", *lines]
    absent = [w for w in widths if w not in {w for w, _, _ in measured}]
    full += [f"{width} bits: not measured" for width in absent]
    if plant and absent:
        failing = True
        annotate("error", "The plant", "a width was not measured, so the plant proves nothing")
    if not measured and not failing:
        annotate("warning", "Not measured", "no shard drew the wanted CPU, so there is no verdict")
    (out / "report.txt").write_text("\n".join(full) + "\n")
    verdict = "failed" if failing else "passed" if measured else "NOT MEASURED"
    title = f"## Never slower than Spark: {verdict}"
    summary("\n".join([title, "```", *without_unread(full), "```"]))
    return failing


def selftest():
    """The steps over the real table, with the JVM replaced by a function that writes its lines."""
    rows = all_rows()
    both = "128 256"
    assert plan("", "", "", "") == (list(range(SHARDS)), both, WANTED_CPU)
    assert plan("3", "128", ANY_CPU, "") == ([3], "128", ANY_CPU)
    planted = rows[SHARDS + 2]
    assert plan("", "both", "", planted) == ([2], both, WANTED_CPU)
    assert plan("2", "256", "", planted) == ([2], "256", WANTED_CPU)
    for bad in (
        (str(SHARDS), "", "", ""),
        ("-1", "", "", ""),
        ("", "512", "", ""),
        ("", "", "x\ncpu=y", ""),
        ("", "", "", "no such row"),
        ("3", "", "", planted),
    ):
        try:
            plan(*bad)
        except ValueError:
            continue
        raise AssertionError(f"planned: {bad}")

    said = ["FAIL, slow: 1", "  a", "unread, no file holds them: 1", "  b", "128 bits: 1 of 2"]
    assert without_unread(said) == said[:3] + said[4:]

    zen3 = f"{WANTED_CPU} 64-Core Processor"
    calls = []

    def jvm(
        slow=(), late=(), cold=(), stop_after=None, ending=None, cpu=zen3, bits=None, warm=None
    ):
        """A JVM whose kernels win 3X, but on `slow`, and on `late` by the median, and are not
        compiled on `cold`; it stops after so many rows."""

        def start(command, out, err):
            given = dict(a[2:].split("=", 1) for a in command if a.startswith("-Dvarka."))
            given = {k.rsplit(".", 1)[1]: v for k, v in given.items()}
            calls.append(command)
            assert ("slice" in given) != ("rows" in given)
            if "rows" in given:
                lines = Path(given["rows"]).read_text().splitlines()
                mine = [tuple(line.split("\t")) for line in lines]
            else:
                k, n = map(int, given["slice"].split("/"))
                mine = [(c, sql) for sql in rows[k::n] for c in gate.CONSUMERS]
            asked = next(int(a.split("=")[1]) * 8 for a in command if "MaxVectorSize" in a)
            warm_up = warm or given["warmup"]
            text = [f"run\t{bits or asked}\t{cpu}\t{warm_up}", "floor\t1\t1"]
            for consumer, sql in mine[:stop_after]:
                ratio = 0.5 if (consumer, sql) in slow else 3
                ratio = 1 / ratio if (consumer, sql) == ("count", given.get("plant")) else ratio
                cells = ["row", sql, consumer, "projection", "F", "kernel", "WHOLE", "wide", 8, 0]
                median = 25e6 if (consumer, sql) in late else 1e6
                times = [ratio * 1e6, ratio * 1e6, 1e6, median]
                if (consumer, sql) in cold:
                    cells[5], times = "cold", ["-"] * 4
                text.append("\t".join(map(str, [*cells, *times])))
            out.write_text("\n".join(text) + "\n")
            err.write_text("")
            return ending

        return start

    with tempfile.TemporaryDirectory() as tmp:
        build = Path(tmp) / "build"
        build.mkdir()
        (build / "jvm.opts").write_text("-ea\n-Xmx4g\n-Da=b c\n")
        (build / "classpath").write_text("/a:/b\n")

        def night(name, shards, start=None, widths=(128,), plant="", cpus=(zen3,), lost=False):
            """One run of `shards`, each trying `cpus` in turn: (whether it fails, its report)."""
            runs = Path(tmp) / name
            for shard in shards:
                for n, cpu in enumerate(cpus, 1):
                    out = runs / f"s{shard}-{n}"
                    if draw(shard, WANTED_CPU, cpu, out, n) and not lost:
                        run(shard, widths, plant, build, out, start)
            failing = report(runs, shards or [0], widths, plant, runs / "report")
            return failing, (runs / "report" / "report.txt").read_text()

        failing, text = night("good", [0, 1], jvm(), widths=(128, 256), cpus=("Xeon", zen3))
        assert not failing and "shard 1: read, on try 2" in text, text
        assert "== 128 bits" in text and "== 256 bits" in text and len(calls) == 4
        assert calls[0].index("-Xmx4g") < calls[0].index(f"-Xmx{HEAP}")
        assert calls[0].index("-ea") < calls[0].index("-da") and "-Da=b c" in calls[0]

        # With the warm-up off the JVM is told, and the report and the file's name say so.
        runs = Path(tmp) / "off"
        assert draw(0, WANTED_CPU, zen3, runs / "s0-1", 1)
        assert all("-Dvarka.neverSlower.warmup=on" in command for command in calls)
        calls.clear()
        run(0, (128,), "", build, runs / "s0-1", jvm(slow=[("max", rows[0])]), "off")
        assert len(calls) == gate.MIN_READINGS
        assert all("-Dvarka.neverSlower.warmup=off" in command for command in calls)
        assert report(runs, [0], (128,), "", runs / "report")
        said = (runs / "report" / "report.txt").read_text()
        assert f"== 128 bits, {zen3}, kernel warm-up off" in said
        assert len(list((runs / "report").glob("never-slower-128-*-warm-up-off.tsv"))) == 1

        calls.clear()
        failing, text = night("slow", [0], jvm(slow=[("max", rows[0])]))
        assert failing and "FAIL, slow: 1\n" in text and len(calls) == gate.MIN_READINGS
        repeats = Path(tmp) / "slow" / "s0-1" / "128-0-2.rows"
        assert repeats.read_text() == f"max\t{rows[0]}\n"

        # A kernel compiled late wins by its best run. It is timed again as a suspect, and fails.
        calls.clear()
        failing, text = night("late", [0], jvm(late=[("count", rows[0])]))
        assert failing and f"FAIL, {gate.BY_MEDIAN}: 1\n" in text
        assert len(calls) == gate.MIN_READINGS

        # A kernel no warm-up compiles fails by name, also when such rows use up the JVM's time.
        failing, text = night("cold", [0], jvm(cold=[("max", rows[0])]))
        assert failing and "FAIL, not warmed: 1\n" in text
        timeout = f"ran past {JVM_MINUTES} minutes"
        failing, text = night("colder", [0], jvm(cold=[("max", rows[0])], ending=timeout))
        assert failing and timeout in text and f"1 of them not warmed: max {rows[0]}\n" in text

        # The plant reaches every JVM, so that the repeats do not outvote it.
        failing, text = night("plant", [2], jvm(), plant=planted)
        assert failing and "The planted row is found slow" in text and "FAIL, slow: 1\n" in text
        blind = night("blind", [2], jvm(slow=[("count", planted)]), plant=planted)
        assert blind[0] and "THE PLANTED ROW IS NOT FOUND SLOW" in blind[1]

        # A JVM that died, one that ended early and said nothing, one without a row, one that ran at
        # another width than asked, and one with the other warm-up.
        for name, start in (
            ("died", jvm(stop_after=5, ending="exited with 137")),
            ("early", jvm(stop_after=5)),
            ("empty", jvm(stop_after=0, ending="exited with 1")),
            ("width", jvm(bits=256)),
            ("warm", jvm(warm="off")),
        ):
            failing, text = night(name, [0], start)
            assert failing and "shard 0: FAILED, 128-0-1: the JVM" in text, text
            assert "128 bits: not measured" in text and "== 128" not in text

        others = ("Xeon", "AMD EPYC 9V74") * (TRIES // 2)
        failing, text = night("missed", [0, 1], cpus=others)
        assert not failing and "shard 1: not read in 8 tries: AMD EPYC 9V74, Xeon" in text, text
        assert night("unproved", [2], cpus=others, plant=planted)[0]
        failing, text = night("gone", [0], cpus=others[:3])
        assert failing and "lost after 3 tries" in text
        failing, text = night("lost", [0], lost=True)
        assert failing and "ended before its run did" in text
        failing, text = night("none", [])
        assert failing and "shard 0: FAILED, left no record" in text

        # The second attempt of a run is read without the first one's later try.
        runs = Path(tmp) / "again"
        for number, attempt, start in ((3, 1, jvm(stop_after=5)), (1, 2, jvm())):
            assert draw(0, WANTED_CPU.lower(), zen3, runs / str(number), number, attempt)
            run(0, (128,), "", build, runs / str(number), start)
        assert not report(runs, [0], (128,), "", runs / "report")

        # Two CPUs, as `any` can draw, are judged apart.
        runs = Path(tmp) / "any"
        for shard, cpu in enumerate((zen3, "Xeon")):
            assert draw(shard, ANY_CPU, cpu, runs / str(shard), 1)
            run(shard, (256,), "", build, runs / str(shard), jvm(cpu=cpu))
        assert not report(runs, [0, 1], (256,), "", runs / "report")
        assert len(list((runs / "report").glob("never-slower-256-*.tsv"))) == 2

        # The real launch: how a process ended.
        (Path(tmp) / "tmp").mkdir()
        o, e = Path(tmp) / "o", Path(tmp) / "e"
        assert launch([sys.executable, "-c", "print(1)"], o, e) is None and o.read_text() == "1\n"
        assert launch([sys.executable, "-c", "exit(3)"], o, e) == "exited with 3"
    chain = (ROOT / ".github/workflows/varka-never-slower-shard.yml").read_text()
    assert re.findall(r"^  try-(\d+):$", chain, re.M) == [str(k + 1) for k in range(TRIES)]
    workflow = (ROOT / ".github/workflows/varka-never-slower.yml").read_text()
    assert f"max-parallel: {SHARDS}\n" in workflow and f"0 to {SHARDS - 1};" in workflow


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--selftest", action="store_true", help="run the tool's own cases")
    commands = parser.add_subparsers(dest="command", metavar="COMMAND")
    options = {
        "--shard": {"help": f"0 to {SHARDS - 1}"},
        "--shards": {"type": json.loads, "help": "a JSON list, as `plan` prints it"},
        "--widths": {"help": "in bits: `both` or one for plan, else separated by a space"},
        "--cpu": {"help": f"a part of the model name, or `{ANY_CPU}`"},
        "--warm-up": {"choices": gate.WARM_UP, "help": "the kernel warm-up; off for a comparison"},
        "--plant": {"default": "", "help": "the row whose two arms are exchanged"},
        "--build-dir": {"type": Path, "help": "holds the test classpath and jvm.opts"},
        "--out": {"type": Path, "help": "the directory to write"},
    }
    for name, takes in (
        ("plan", ("--shard", "--widths", "--cpu", "--plant")),
        ("draw", ("--shard", "--cpu", "--out")),
        ("run", ("--shard", "--widths", "--warm-up", "--plant", "--build-dir", "--out")),
        ("report", ("--shards", "--widths", "--plant", "--out")),
    ):
        command = commands.add_parser(name)
        for option in takes:
            more = {"default": ""} if name == "plan" else {"required": option != "--plant"}
            if option == "--warm-up":
                more = {"default": "on"}
            command.add_argument(option, **(options[option] | more))
        if name == "report":
            command.add_argument("runs", type=Path, metavar="RUNS")
    args = parser.parse_args()
    if args.selftest:
        # The cases write no summary and no outputs of the job that runs them.
        os.environ.pop("GITHUB_STEP_SUMMARY", None)
        # Nor do their annotations reach it: a runner reads them off the output.
        with contextlib.redirect_stdout(io.StringIO()):
            selftest()
        print("varka_never_slower_ci: selftest passed")
        return 0
    if args.command is None:
        parser.error("a command, or --selftest")
    if args.command == "plan":
        try:
            shards, widths, cpu = plan(args.shard, args.widths, args.cpu, args.plant)
        except ValueError as e:
            annotate("error", "Input", str(e))
            return 1
        output(shards=json.dumps(shards), widths=widths, cpu=cpu)
        summary(f"Shards {shards} at {widths} bits, on {cpu}; planted: {args.plant or 'nothing'}")
        return 0
    if args.command == "draw":
        model = runner_cpu()
        number = int(os.environ.get("GITHUB_JOB", "try-1").removeprefix("try-"))
        attempt = int(os.environ.get("GITHUB_RUN_ATTEMPT", "1"))
        drawn = draw(int(args.shard), args.cpu, model, args.out, number, attempt)
        output(drawn=str(drawn).lower())
        summary(f"- shard {args.shard}: {model}, {'measured' if drawn else 'another CPU'}")
        return 0
    widths = [int(w) for w in args.widths.split()]
    if args.command == "run":
        out = args.out.resolve()
        failures = run(
            int(args.shard), widths, args.plant, args.build_dir, out, warm_up=args.warm_up
        )
        return 1 if failures else 0
    return 1 if report(args.runs, args.shards, widths, args.plant, args.out) else 0


if __name__ == "__main__":
    sys.exit(main())
