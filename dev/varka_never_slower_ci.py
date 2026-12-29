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
    dev/varka_never_slower_ci.py run --shard K --widths W [--plant SQL] --build-dir DIR --out DIR
    dev/varka_never_slower_ci.py report --shards JSON --widths W [--plant SQL] --out DIR RUNS
    dev/varka_never_slower_ci.py --selftest

`plan` checks a dispatch's inputs and says which shards run. An empty input means its default:
every shard, both widths, WANTED_CPU, no plant. A planted row without a shard runs its own alone.

`draw` reads the runner's CPU before anything is built or downloaded. The CPU is a part of a model
name, or `any`; WANTED_CPU below is the one place that says what the nightly measures on. It
answers `drawn=true` or `drawn=false`, and a miss is no failure: the shard's next try draws again.

`run` times one shard, the rows k mod SHARDS, with VarkaNeverSlowerBenchmark. At each width one JVM
times every row, and then two more time the rows `dev/varka_never_slower.py suspects` names. A JVM
that exits with an error, runs past JVM_MINUTES or writes other rows than it was given fails the
shard, since the verdict's tool would see only missing rows. Its lines are kept as `.partial`,
which `report` does not read.

`report` reads the directories the shards' tries uploaded, one a try, and hands each width's files
to `dev/varka_never_slower.py check`, those of each CPU apart. It fails when a verdict fails, or
when a shard failed or left no record. A shard that never drew the CPU is named and does not fail,
so a night on which none did ends green, with a warning. With a plant it says whether the planted
row was found slow; the verdict fails then, as it must.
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
SHARDS = 8
CLASS = "org.apache.spark.sql.execution.benchmark.VarkaNeverSlowerBenchmark"
# The runner has 16 GB. Two sessions hold a table of about 600 MB each beside the timed queries;
# a heap of fixed size does not grow in the middle of a row.
HEAP = "8g"
JVM_MINUTES = 45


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
    print(f"::{level} title={title}::{escaped}", flush=True)


def all_rows():
    """The rows in the order the benchmark slices them: the table's, then the compositions."""
    return list(gate.read_table(gate.COVERAGE, gate.COMPOSITIONS)[0])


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


def draw(shard, wanted, model, out):
    """Whether this runner is one to measure on; `draw.json` records it for the report."""
    drawn = wanted == ANY_CPU or wanted in model
    out.mkdir(parents=True, exist_ok=True)
    (out / "draw.json").write_text(json.dumps({"shard": shard, "cpu": model, "drawn": drawn}))
    return drawn


def java(build_dir, width, properties, tmp):
    """The benchmark's command. Of an option given twice the JVM takes the last."""
    options = [o for o in (build_dir / "jvm.opts").read_text().splitlines() if o.strip()]
    return [
        "java",
        *options,
        f"-Xms{HEAP}",
        f"-Xmx{HEAP}",
        # Two settings of the test JVMs slow the code that is timed: assertions, and the fill of
        # each block of memory taken or given back.
        "-da",
        "-Dspark.memory.debugFill=false",
        f"-XX:MaxVectorSize={width // 8}",
        f"-Djava.io.tmpdir={tmp}",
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
    with open(out, "w") as o, open(err, "w") as e:
        try:
            status = subprocess.run(
                command, stdout=o, stderr=e, env=env, cwd=out.parent, timeout=JVM_MINUTES * 60
            ).returncode
        except subprocess.TimeoutExpired:
            return f"ran past {JVM_MINUTES} minutes"
    return f"exited with {status}" if status else None


def time_rows(rows, width, name, properties, build_dir, out, start):
    """One JVM over `rows`: its file of lines. RuntimeError if it did not time each of them."""
    lines, err = out / f"{name}.partial", out / f"{name}.err"
    tmp = out / "tmp"
    tmp.mkdir(exist_ok=True)
    began = time.monotonic()
    problem = start(java(build_dir, width, properties, tmp), lines, err)
    try:
        read = set(gate.read_results([lines], width))
    except gate.Unusable as e:
        read, problem = set(), problem or str(e)
    if problem is None and read != set(rows):
        problem = "ended well without a line for each row"
    seconds = time.monotonic() - began
    print(f"{name}: {len(read)} of {len(rows)} rows in {seconds:.0f} s", flush=True)
    if problem:
        print("\n".join(err.read_text(errors="replace").splitlines()[-40:]), flush=True)
        raise RuntimeError(f"{name}: the JVM {problem}; {len(read)} of {len(rows)} rows read")
    return lines.rename(out / f"{name}.txt"), seconds


def run_width(shard, width, plant, build_dir, out, start):
    """The shard at one width: every row in one JVM, then the suspects in the ones after it."""
    rows = all_rows()[shard::SHARDS]
    planted = {"plant": plant} if plant else {}
    name = f"{width}-{shard}"
    first, seconds = time_rows(
        rows,
        width,
        f"{name}-1",
        {"slice": f"{shard}/{SHARDS}"} | planted,
        build_dir,
        out,
        start,
    )
    files, said = [first], f"{len(rows)} rows in {seconds:.0f} s"
    for k in range(2, gate.MIN_READINGS + 1):
        again = gate.suspects(gate.read_results(files, width))
        if not again:
            break
        listed = out / f"{name}-{k}.rows"
        listed.write_text("".join(f"{sql}\n" for sql in again))
        # The file alone picks the rows: the benchmark would take a slice of the file's rows.
        more, seconds = time_rows(
            again, width, f"{name}-{k}", {"rows": listed} | planted, build_dir, out, start
        )
        files.append(more)
        said += f", {len(again)} again in {seconds:.0f} s"
    summary(f"- shard {shard}, {width} bits: {said}")


def run(shard, widths, plant, build_dir, out, start=launch):
    """Times the shard at each width; the failures, which `result.json` holds too."""
    out.mkdir(parents=True, exist_ok=True)
    failures = []
    for width in widths:
        try:
            run_width(shard, width, plant, build_dir, out, start)
        except (RuntimeError, gate.Unusable) as e:
            failures.append(str(e))
            summary(f"- shard {shard}, {width} bits: FAILED, {e}")
            annotate("error", f"Shard {shard} failed", str(e))
    (out / "result.json").write_text(json.dumps({"failures": failures}))
    return failures


def shard_state(shard, tries):
    """(what became of the shard, whether that fails the run), from its tries' directories."""
    draws = [(d, json.loads((d / "draw.json").read_text())) for d in tries]
    mine = [(d, x) for d, x in draws if x["shard"] == shard]
    if not mine:
        return "left no record", True
    missed = ", ".join(sorted({x["cpu"] for _, x in mine if not x["drawn"]}))
    ran = [d for d, x in mine if x["drawn"]]
    if not ran:
        return f"not read: {len(mine)} runners were other CPUs ({missed})", False
    result = ran[-1] / "result.json"
    if not result.exists():
        return "ended before its run did", True
    failures = json.loads(result.read_text())["failures"]
    return "; ".join(failures) or f"read, on runner {len(mine)}", bool(failures)


def without_unread(lines):
    """The verdict's lines less the unread rows' names, 900 of them in a run of one shard."""
    kept, skipping = [], False
    for line in lines:
        if not line.startswith("  "):
            skipping = line.startswith("unread")
        if not (skipping and line.startswith("  ")):
            kept.append(line)
    return kept


def judge(cpu, width, files, plant, out):
    """The verdict on one CPU's files of a width: (the tool's lines, whether the run fails)."""
    slug = re.sub(r"[^a-z0-9]+", "-", cpu.lower()).strip("-")
    table = out / f"never-slower-{width}-{slug}.tsv"
    command = [sys.executable, gate.__file__, "check", "--width", str(width), "--out", table]
    done = subprocess.run([*command, *files], capture_output=True, text=True)
    lines = (done.stdout + done.stderr).splitlines()
    if done.returncode:
        annotate("error", f"Never slower, {width} bits", lines[-1] if lines else "no verdict")
    if plant:
        rows = {c[0]: c[1] for _, c in gate.fields(table)} if table.exists() else {}
        caught = rows.get(plant) == "slow"
        lines.append(
            f"The planted row is found slow, as it must be: {plant}"
            if caught
            else f"THE PLANTED ROW IS NOT FOUND SLOW, but `{rows.get(plant, 'unread')}`: {plant}"
        )
        if not caught:
            annotate("error", "The plant", lines[-1])
        return lines, done.returncode != 0 or not caught
    return lines, done.returncode != 0


def report(runs, shards, widths, plant, out):
    """Writes the run's report; whether it fails."""
    out.mkdir(parents=True, exist_ok=True)
    tries = sorted(p.parent for p in runs.glob("*/draw.json"))
    states = {k: shard_state(k, tries) for k in shards}
    failing = any(failed for _, failed in states.values())
    full = [f"shard {k}: {'FAILED, ' if bad else ''}{said}" for k, (said, bad) in states.items()]
    shown = list(full)
    measured = {}
    for path in sorted(runs.glob("*/*-*-*.txt")):
        with open(path, encoding="utf-8") as f:
            cpu = next(line.split("\t")[2].strip() for line in f if line.startswith("run\t"))
        measured.setdefault((int(path.name.split("-")[0]), cpu), []).append(path)
    for (width, cpu), files in sorted(measured.items()):
        lines, bad = judge(cpu, width, files, plant, out)
        failing |= bad
        title = ["", f"== {width} bits, {cpu}"]
        full += title + lines
        shown += title + without_unread(lines)
    absent = [w for w in widths if w not in {w for w, _ in measured}]
    for width in absent:
        full.append(f"{width} bits: not measured")
        shown.append(f"{width} bits: not measured")
    if not measured and not failing:
        annotate("warning", "Not measured", "no shard drew the wanted CPU, so there is no verdict")
    (out / "report.txt").write_text("\n".join(full) + "\n")
    verdict = (
        "failed" if failing else "passed" if measured else "NOT MEASURED, no shard drew the CPU"
    )
    summary("\n".join([f"## Never slower than Spark: {verdict}", "```", *shown, "```"]))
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
        ("8", "", "", ""),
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

    kept = ["FAIL, slow: 1", "  a", "128 bits: 1 of 3"]
    assert without_unread([*kept[:2], "unread, no file holds them: 2", "  b", "  c", kept[2]]) == [
        *kept[:2],
        "unread, no file holds them: 2",
        kept[2],
    ]

    zen3 = f"{WANTED_CPU} 64-Core Processor"
    calls = []

    def jvm(slow=(), stop_after=None, ending=None, cpu=zen3):
        """A JVM whose kernels win 3X, but on `slow`; it stops after so many rows."""

        def start(command, out, err):
            given = dict(a[2:].split("=", 1) for a in command if a.startswith("-Dvarka."))
            given = {k.rsplit(".", 1)[1]: v for k, v in given.items()}
            calls.append(command)
            assert ("slice" in given) != ("rows" in given)
            if "rows" in given:
                mine = Path(given["rows"]).read_text().splitlines()
            else:
                k, n = map(int, given["slice"].split("/"))
                mine = rows[k::n]
            bits = next(int(a.split("=")[1]) * 8 for a in command if "MaxVectorSize" in a)
            text = [f"run\t{bits}\t{cpu}", "floor\t1\t1"]
            for sql in mine[:stop_after]:
                ratio = 0.5 if sql in slow else 3
                ratio = 1 / ratio if sql == given.get("plant") else ratio
                cells = ["row", sql, "projection", "F", "kernel", "WHOLE", "wide", 8, 0]
                text.append("\t".join(map(str, [*cells, ratio * 1e6, ratio * 1e6, 1e6, 1e6])))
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
                for n, cpu in enumerate(cpus):
                    out = runs / f"s{shard}-{n}"
                    if draw(shard, WANTED_CPU, cpu, out) and not lost:
                        run(shard, widths, plant, build, out, start)
            asked = shards or [0]
            failing = report(runs, asked, widths, plant, runs / "report")
            return failing, (runs / "report" / "report.txt").read_text()

        failing, text = night("good", [0, 1], jvm(), widths=(128, 256), cpus=("Xeon", zen3))
        assert not failing and "shard 1: read, on runner 2" in text, text
        assert "== 128 bits" in text and "== 256 bits" in text and len(calls) == 4
        assert calls[0].index("-Xmx4g") < calls[0].index(f"-Xmx{HEAP}")
        assert calls[0].index("-ea") < calls[0].index("-da") and "-Da=b c" in calls[0]

        calls.clear()
        failing, text = night("slow", [0], jvm(slow=rows[:1]))
        assert failing and "FAIL, slow: 1\n" in text and len(calls) == gate.MIN_READINGS

        # The plant reaches every JVM, so that the repeats do not outvote it.
        failing, text = night("plant", [2], jvm(), plant=planted)
        assert failing and "The planted row is found slow" in text and "FAIL, slow: 1\n" in text
        blind = night("blind", [2], jvm(slow=[planted]), plant=planted)
        assert blind[0] and "THE PLANTED ROW IS NOT FOUND SLOW" in blind[1]

        # A JVM that died, one that ended early and said nothing, and one at another width.
        for name, start in (
            ("died", jvm(stop_after=5, ending="exited with 137")),
            ("early", jvm(stop_after=5)),
            ("empty", jvm(stop_after=0, ending="exited with 1")),
        ):
            failing, text = night(name, [0], start)
            assert failing and "shard 0: FAILED, 128-0-1: the JVM" in text, text
            assert "128 bits: not measured" in text and "== 128" not in text

        failing, text = night("missed", [0, 1], cpus=("Xeon", "AMD EPYC 9V74"))
        assert not failing and "not read: 2 runners were other CPUs (AMD EPYC 9V74, Xeon)" in text
        failing, text = night("lost", [0], lost=True)
        assert failing and "ended before its run did" in text
        failing, text = night("none", [])
        assert failing and "shard 0: FAILED, left no record" in text

        # Two CPUs, as `any` can draw, are judged apart.
        runs = Path(tmp) / "any"
        for shard, cpu in enumerate((zen3, "Xeon")):
            assert draw(shard, ANY_CPU, cpu, runs / str(shard))
            run(shard, (256,), "", build, runs / str(shard), jvm(cpu=cpu))
        assert not report(runs, [0, 1], (256,), "", runs / "report")
        assert len(list((runs / "report").glob("never-slower-256-*.tsv"))) == 2

        # The real launch: how a process ended.
        o, e = Path(tmp) / "o", Path(tmp) / "e"
        assert launch([sys.executable, "-c", "print(1)"], o, e) is None and o.read_text() == "1\n"
        assert launch([sys.executable, "-c", "exit(3)"], o, e) == "exited with 3"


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
        "--plant": {"default": "", "help": "the row whose two arms are exchanged"},
        "--build-dir": {"type": Path, "help": "holds the test classpath and jvm.opts"},
        "--out": {"type": Path, "help": "the directory to write"},
    }
    for name, takes in (
        ("plan", ("--shard", "--widths", "--cpu", "--plant")),
        ("draw", ("--shard", "--cpu", "--out")),
        ("run", ("--shard", "--widths", "--plant", "--build-dir", "--out")),
        ("report", ("--shards", "--widths", "--plant", "--out")),
    ):
        command = commands.add_parser(name)
        for option in takes:
            more = {"default": ""} if name == "plan" else {"required": option != "--plant"}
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
        drawn = draw(int(args.shard), args.cpu, model, args.out)
        output(drawn=str(drawn).lower())
        summary(f"- shard {args.shard}: {model}, {'measured' if drawn else 'another CPU'}")
        return 0
    widths = [int(w) for w in args.widths.split()]
    if args.command == "run":
        out = args.out.resolve()
        return 1 if run(int(args.shard), widths, args.plant, args.build_dir, out) else 0
    return 1 if report(args.runs, args.shards, widths, args.plant, args.out) else 0


if __name__ == "__main__":
    sys.exit(main())
