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
"""
Tests the option matrix's bin step (VARKA-505): the shell of `Run this bin's units` in
`.github/workflows/varka-option-matrix.yml`, which reads each unit line, picks the mode of
`dev/varka_matrix.sh` for it and keeps a failing unit from going unrecorded. The step is the one
part of the platform axis that no other check runs before CI does, and a wrong branch there ran
every platform bin as the defaults without a message.

The test takes the step's `run:` text from the workflow, runs it in a scratch directory against a
stub `dev/varka_matrix.sh` that records its arguments, and compares them with what each kind of
unit line must pass. The step reads its bin's unit lines from the plan the classpath's archive
carries, `target/varka-matrix/plan.json`, which `write_plan` writes here.

The same matrix's stage gate (VARKA-637): a red first stage lets the second run when its failed
bins failed no unit - stragglers and setup steps - and stops it after a failed unit.

The record of what a matrix run ran (VARKA-802): the planning step's `run:` text runs over the
stub planner's plan and the real scope script, and the verdict step publishes the record on a
green run alone.

The same is done for the sweep workflow's `Run the sweep` step (VARKA-573): its JVM options and
runner arguments come from `dev/varka_sweeps.py`, and it must pass a failing sweep's status on.
And for its `Run this share under AVX2 at 128 bits` step (VARKA-564): the three shares of a module
must run every suite once but the JIT-measuring ones, under both flags, and a failing share must
fail its job. And for its Arm twin, `Run this share on Arm` (VARKA-712), which must pass no
JVM flag. Both write a summary, which must name the failed tests and no planted one.

And the width audit's step that names its suite's failures (VARKA-712), over sbt's log: the job
is green whatever the suite answers, so the summary is where a finding shows.

  dev/varka_bin_units_test.py --selftest
"""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github/workflows/varka-option-matrix.yml"
STEP = "Run this bin's units"


def load_yaml(path):
    """A YAML file, parsed. PyYAML is imported here so that --help needs no module beyond
    Python's own."""
    import yaml

    return yaml.safe_load(path.read_text(encoding="utf-8"))


# Records every argument on one line, tab separated, in the file named by `--out` plus `.args`,
# and exits 3 for a unit whose suites say FAIL.
STUB = r"""#!/bin/bash
out="" suites=""
args=("$@")
for ((i = 0; i < $#; i++)); do
  case "${args[$i]}" in
    --out) out="${args[$((i + 1))]}" ;;
    --suites) suites="${args[$((i + 1))]}" ;;
  esac
done
(IFS=$'\t'; echo "$*") > "$out.args"
case "$suites" in *FAIL*) exit 3 ;; esac
exit 0
"""


def step_script():
    """The `run:` text of the bin step, which both stages' jobs run (VARKA-637)."""
    doc = load_yaml(WORKFLOW)
    if doc["jobs"]["first"]["steps"] != doc["jobs"]["rest"]["steps"]:
        raise SystemExit(f"the two stages' bin jobs of {WORKFLOW} run different steps")
    for step in doc["jobs"]["rest"]["steps"]:
        if step.get("name") == STEP:
            return step["run"]
    raise SystemExit(f"no step named {STEP!r} in {WORKFLOW}")


SWEEPS = ROOT / ".github/workflows/varka-sweeps.yml"
WIDTH_AUDIT = ROOT / ".github/workflows/varka-width-audit.yml"

# A stub `java` that records its arguments, one a line, and exits with $STUB_EXIT.
JAVA_STUB = """#!/bin/bash
printf '%s\\n' "$@" > "$STUB_ARGS"
exit "${STUB_EXIT:-0}"
"""


def run_sweep_step(suite, exit_status=0):
    """Runs the sweep workflow's `Run the sweep` step for the first matrix row of `suite`;
    returns (exit status, the arguments the stub `java` got)."""
    doc = load_yaml(SWEEPS)
    script = next(
        s["run"] for s in doc["jobs"]["sweep"]["steps"] if s.get("name") == "Run the sweep"
    )
    listed = subprocess.run(
        [sys.executable, str(ROOT / "dev/varka_sweeps.py"), "--matrix", "--all", "--suite", suite],
        capture_output=True,
        text=True,
        check=True,
        cwd=ROOT,
    ).stdout
    entry = json.loads(listed)[0]
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "dev").symlink_to(ROOT / "dev")
        (tmp / "sql").symlink_to(ROOT / "sql")
        build = tmp / "target/varka-sweeps"
        build.mkdir(parents=True)
        (build / "classpath").write_text("/a/b:/c/d\n", encoding="utf-8")
        (build / "jvm.opts").write_text("--add-modules=jdk.incubator.vector\n", encoding="utf-8")
        bin_dir = tmp / "bin"
        bin_dir.mkdir()
        java = bin_dir / "java"
        java.write_text(JAVA_STUB, encoding="utf-8")
        java.chmod(0o755)
        env = {
            "PATH": f"{bin_dir}:{os.environ['PATH']}",
            "ENTRY": json.dumps(entry),
            "STUB_ARGS": str(tmp / "java.args"),
            "STUB_EXIT": str(exit_status),
            "GITHUB_STEP_SUMMARY": str(tmp / "summary.md"),
        }
        script = script.replace("${{ matrix.sweep.label }}", entry["label"]).replace(
            "${{ matrix.runner }}", "ubuntu-latest"
        )
        done = subprocess.run(
            ["bash", "-e", "-c", script],
            cwd=tmp,
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        args = (tmp / "java.args").read_text(encoding="utf-8").splitlines()
        return done.returncode, args


# The step's environment but the units: its plan and deadline as the workflow sets them.
STEP_ENV = {
    "PATH": os.environ["PATH"],
    "BIN": "b000",
    "PLAN_SECONDS": "480",
    "DEADLINE_FLOOR": "1920",
    "GRACE": "30",
    "PROGRESS_GRACE": "1200",
    "PLANT": "",
    "REACH": "",
}


def write_plan(root, units, name="b000", stage="rest", twice=False):
    """Writes the plan the step reads its units from, `root`/target/varka-matrix/plan.json as the
    classpath's archive unpacks it: bin `name` with `units` (one line each) in list `stage`, among
    bins of both lists that are other bins', and with `twice` in the other list too."""
    other = {"first": "rest", "rest": "first"}[stage]
    plan = {
        stage: [
            {"bin": "b900", "seconds": 1, "runner": "x", "units": "defaults|sql|NotMine1"},
            {"bin": name, "seconds": 1, "runner": "x", "units": "\n".join(units)},
        ],
        other: [{"bin": "b901", "seconds": 1, "runner": "x", "units": "defaults|sql|NotMine2"}],
    }
    if twice:
        plan[other].append(dict(plan[stage][1]))
    path = Path(root, "target/varka-matrix/plan.json")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(plan), encoding="utf-8")


def run_step(
    units,
    reach=True,
    store=True,
    bin_reach="",
    stage="rest",
    planned="b000",
    twice=False,
    record=False,
):
    """Runs bin b000's step over `units` (one line each), the plan's entry for bin `planned` in
    its list `stage` (and the other with `twice`), with no plan for `units` None; returns (exit
    status, {unit k: [args]}), and with `record` the bin's setup record too, or None."""
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "dev").mkdir()
        stub = tmp / "dev/varka_matrix.sh"
        stub.write_text(STUB, encoding="utf-8")
        stub.chmod(0o755)
        matrix = tmp / "target/varka-matrix"
        (matrix / "harness-store").mkdir(parents=True)
        if reach:
            (matrix / "reach.tsv").write_text("# covers\n", encoding="utf-8")
        if store:
            (matrix / "harness-store/harness-0.bin").write_bytes(b"x")
        if units is not None:
            write_plan(tmp, units, name=planned, stage=stage, twice=twice)
        env = dict(STEP_ENV, REACH=bin_reach)
        done = subprocess.run(
            ["bash", "-e", "-c", step_script()],
            cwd=tmp,
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        args = {}
        for path in sorted((tmp / "target/varka-units/b000").glob("b000-u*.args")):
            k = int(path.name.split("-u")[1].split(".")[0])
            args[k] = path.read_text(encoding="utf-8").rstrip("\n").split("\t")
        setup = tmp / "target/varka-units/b000/b000-setup/retries.txt"
        if record:
            return done.returncode, args, setup.read_text() if setup.exists() else None
        return done.returncode, args


def has_run(args, *sequence):
    """Whether `sequence` appears in `args` as consecutive elements."""
    n = len(sequence)
    return any(tuple(args[i : i + n]) == sequence for i in range(len(args) - n + 1))


class BinUnits(unittest.TestCase):
    def test_the_bin_reads_its_own_units_from_either_list_of_the_plan(self):
        # The job outputs carry no units, which outgrew GitHub's 1 MiB cap on them: each bin
        # reads its own from the plan, in whichever stage's list it is.
        for stage in ("first", "rest"):
            status, args = run_step(["defaults|sql|A", "cse=false|sql|B"], stage=stage)
            self.assertEqual(status, 0, stage)
            self.assertEqual(len(args), 2, args)
            self.assertTrue(has_run(args[0], "--suites", "A"), args)
            self.assertTrue(has_run(args[1], "--suites", "B"), args)

    def test_a_bin_the_plan_lacks_fails_the_step_and_runs_nothing(self):
        cases = {
            "no plan": dict(units=None),
            "other bins only": dict(units=["defaults|sql|A"], planned="b999"),
            "no units": dict(units=[]),
            "listed twice": dict(units=["defaults|sql|A"], twice=True),
        }
        for case, kwargs in cases.items():
            with self.subTest(case=case):
                status, args, setup = run_step(record=True, **kwargs)
                self.assertNotEqual(status, 0)
                self.assertEqual(args, {})
                # The report's setup list names the bin, so its units are not silently lost.
                self.assertIsNotNone(setup)
                self.assertTrue(setup.startswith("b000 plan: no units read from "), setup)

    def test_the_defaults_run_alone(self):
        status, args = run_step(["defaults|sql|A,B"])
        self.assertEqual(status, 0)
        a = args[0]
        self.assertIn("--defaults", a)
        self.assertNotIn("--config", a)
        self.assertNotIn("--platform", a)
        self.assertFalse(any("reachFile" in x or "harness.store" in x for x in a), a)
        self.assertTrue(has_run(a, "--module", "sql", "--suites", "A,B"), a)

    def test_an_option_configuration_takes_the_reach_and_the_harness_store(self):
        status, args = run_step(["cse=false|catalyst|C"])
        self.assertEqual(status, 0)
        a = args[0]
        self.assertTrue(has_run(a, "--config", "cse=false"), a)
        self.assertNotIn("--defaults", a)
        self.assertNotIn("--platform", a)
        self.assertTrue(any(x.startswith("-Dvarka.matrix.reachFile=") for x in a), a)
        self.assertTrue(any(x.startswith("-Dvarka.harness.store=") for x in a), a)

    def test_a_first_stage_bin_of_changed_suites_runs_without_the_reach(self):
        status, args = run_step(["cse=false|catalyst|C"], bin_reach="off")
        self.assertEqual(status, 0)
        self.assertFalse(any("reachFile" in x for x in args[0]), args)
        self.assertTrue(any(x.startswith("-Dvarka.harness.store=") for x in args[0]), args)

    def test_an_option_configuration_without_the_files_passes_neither(self):
        _, args = run_step(["cse=false|catalyst|C"], reach=False, store=False)
        self.assertFalse(any("reachFile" in x or "harness.store" in x for x in args[0]), args)

    def test_a_platform_runs_the_defaults_under_its_flags_with_no_reach_and_no_store(self):
        status, args = run_step(
            [
                "isa=avx2|catalyst|D|-XX:UseAVX=2 -XX:MaxVectorSize=32",
                "isa=w128|sql|E|-XX:MaxVectorSize=16",
            ]
        )
        self.assertEqual(status, 0)
        a, b = args[0], args[1]
        self.assertTrue(has_run(a, "--defaults", "--platform", "isa=avx2"), a)
        self.assertTrue(has_run(a, "--jvm-arg", "-XX:UseAVX=2"), a)
        self.assertTrue(has_run(a, "--jvm-arg", "-XX:MaxVectorSize=32"), a)
        self.assertTrue(has_run(b, "--defaults", "--platform", "isa=w128"), b)
        self.assertTrue(has_run(b, "--jvm-arg", "-XX:MaxVectorSize=16"), b)
        for x in (a, b):
            self.assertNotIn("--config", x)
            self.assertFalse(any("reachFile" in y or "harness.store" in y for y in x), x)

    def test_a_platform_with_no_flags_is_still_a_platform(self):
        status, args = run_step(["isa=arm|sql|F|"])
        self.assertEqual(status, 0)
        a = args[0]
        self.assertTrue(has_run(a, "--defaults", "--platform", "isa=arm"), a)
        self.assertNotIn("--config", a)
        # Only the step's own series size is passed as a JVM argument.
        self.assertEqual([x for x in a if x.startswith("-")].count("--jvm-arg"), 1, a)

    def test_every_unit_runs_and_a_failing_one_fails_the_step(self):
        status, args = run_step(["defaults|sql|OK1", "cse=false|sql|FAIL1", "isa=arm|sql|OK2|"])
        self.assertNotEqual(status, 0)
        self.assertEqual(sorted(args), [0, 1, 2], "a failing unit must not stop the others")


# A unit that sleeps the seconds its suites name (`S<n>`), and one whose suites hold HANG
# ignores TERM, as a JVM stuck outside Java's own handler would, so that only the KILL stops it.
SLEEP_STUB = r"""#!/bin/bash
out="" suites=""
args=("$@")
for ((i = 0; i < $#; i++)); do
  case "${args[$i]}" in
    --out) out="${args[$((i + 1))]}" ;;
    --suites) suites="${args[$((i + 1))]}" ;;
  esac
done
touch "$out.started"
case "$suites" in *HANG*) trap '' TERM ;; esac
sleep "${suites//[^0-9]/}"
"""


def run_watched(units, **env):
    """Runs the step over `units` against SLEEP_STUB; returns (exit status, seconds taken, the
    step's output, straggler.txt or None, the units started, the process groups still alive)."""
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "dev").mkdir()
        stub = tmp / "dev/varka_matrix.sh"
        stub.write_text(SLEEP_STUB, encoding="utf-8")
        stub.chmod(0o755)
        out = tmp / "target/varka-units/b000"
        (out / "b000-platform").mkdir(parents=True)
        (out / "b000-platform/platform.txt").write_text(
            "CPU: AMD EPYC 9V74 80-Core Processor, 4 cores\n", encoding="utf-8"
        )
        write_plan(tmp, units)
        full = dict(STEP_ENV)
        full.update(env)
        start = time.monotonic()
        # The output is captured: a watchdog or a sleep left behind holds the pipe open, so the
        # call returns only when every process of the step is gone.
        done = subprocess.run(
            ["bash", "-e", "-c", step_script()],
            cwd=tmp,
            env=full,
            capture_output=True,
            text=True,
            timeout=120,
        )
        took = time.monotonic() - start
        marker = out / "b000-straggler/straggler.txt"
        text = marker.read_text(encoding="utf-8") if marker.exists() else None
        started = sorted(int(f.name.split("-u")[1].split(".")[0]) for f in out.glob("*.started"))
        groups = {int(f.read_text()): f.name for f in out.glob("*-u*.pgid")}
        alive = sorted(groups[g] for g in live_groups() if g in groups)
        return done.returncode, took, done.stdout, text, started, alive


def live_groups():
    """The process groups with a process that is not a zombie, from /proc: a killed orphan that
    nothing has reaped yet still answers killpg(group, 0)."""
    found = set()
    for stat in Path("/proc").glob("[0-9]*/stat"):
        try:
            fields = stat.read_text().rsplit(")", 1)[1].split()
        except OSError:
            continue
        if fields[0] != "Z":
            found.add(int(fields[2]))
    return found


class Watchdog(unittest.TestCase):
    def test_a_bin_past_its_deadline_is_stopped_named_and_starts_nothing_more(self):
        # Two slots, a deadline of 3 s and a grace of 1 s: the first two units outlive it, one of
        # them deaf to TERM, and the third is never started.
        status, took, stdout, text, started, alive = run_watched(
            ["defaults|sql|S60", "cse=false|sql|HANG60", "w=4|catalyst|S1"],
            PLAN_SECONDS="1",
            DEADLINE_FLOOR="3",
            GRACE="1",
        )
        self.assertEqual(status, 3, stdout)
        self.assertLess(took, 15)
        self.assertEqual(started, [0, 1])
        self.assertEqual(alive, [])
        self.assertIsNotNone(text, stdout)
        self.assertIn("b000: planned 1 s, deadline 3 s, stopped at", text)
        self.assertIn("CPU: AMD EPYC 9V74 80-Core Processor, 4 cores", text)
        self.assertIn("running, stopped: defaults|sql|S60", text)
        self.assertIn("running, stopped: cse=false|sql|HANG60", text)
        self.assertIn("not run: w=4|catalyst|S1", text)
        self.assertIn(
            "::error title=Straggler::b000 ran 0 min against a plan of 0 min on"
            " AMD EPYC 9V74 80-Core Processor, 4 cores; stopped",
            stdout,
        )

    def test_the_step_declares_the_progress_grace(self):
        # The extension's floor is the step's own: a rename in the workflow that the selftest's
        # copy does not follow would silence the extension in every real bin (VARKA-717).
        doc = load_yaml(WORKFLOW)
        for step in doc["jobs"]["rest"]["steps"]:
            if step.get("name") == STEP:
                env = step.get("env", {})
                # The values, not only the names: the selftest runs with STEP_ENV's copy, so a
                # workflow that changed the grace or the floor would silence the difference.
                for key in ("PROGRESS_GRACE", "DEADLINE_FLOOR"):
                    self.assertEqual(str(env.get(key)), STEP_ENV[key], (key, env))
                return
        self.fail(f"no step named {STEP!r} in {WORKFLOW}")

    def test_a_bin_whose_units_finish_moves_its_stop(self):
        # A stop fixed at the plan's 3 s would cut the 5 s unit; the unit that finished first
        # moves the stop to twice its own time past now, floored by the progress grace and
        # capped at twice the planned stop, so the bin ends by its units (VARKA-717).
        status, took, stdout, text, started, alive = run_watched(
            ["defaults|sql|S0", "cse=false|sql|S5"],
            PLAN_SECONDS="1",
            # Twice the floor is the cap the moved stop lands on; 10 s around a 5 s unit leaves
            # the second of poll and a loaded runner room, where a 6 s cap did not.
            DEADLINE_FLOOR="5",
            GRACE="1",
        )
        self.assertEqual(status, 0, stdout)
        self.assertIsNone(text, stdout)
        self.assertEqual((started, alive), ([0, 1], []), stdout)
        self.assertLess(took, 12)

    def test_a_finished_unit_is_listed_with_its_exit_and_seconds(self):
        status, _, stdout, text, started, alive = run_watched(
            ["defaults|sql|S0", "cse=false|sql|S60"],
            PLAN_SECONDS="1",
            DEADLINE_FLOOR="3",
            GRACE="1",
        )
        self.assertEqual((status, started, alive), (3, [0, 1], []), stdout)
        self.assertRegex(text, r"finished, exit 0 in \d+ s: defaults\|sql\|S0")
        # The unit that finished moved the stop to twice the planned one (VARKA-717).
        self.assertIn("b000: planned 1 s, deadline 6 s, stopped at", text)

    def test_a_bin_on_time_ends_with_its_units_not_at_its_deadline(self):
        status, took, stdout, text, started, alive = run_watched(
            ["defaults|sql|S1", "cse=false|sql|S1", "w=4|catalyst|S1"],
            PLAN_SECONDS="1",
            DEADLINE_FLOOR="30",
        )
        self.assertEqual(status, 0, stdout)
        self.assertIsNone(text)
        self.assertEqual((started, alive), ([0, 1, 2], []))
        # Two rounds of 1 s units: the step waits on neither the watchdog nor its sleep, which
        # would hold it to the 30 s deadline.
        self.assertLess(took, 15)

    def test_a_planted_straggler_runs_no_unit_and_is_stopped(self):
        status, took, stdout, text, started, alive = run_watched(
            ["defaults|sql|S1", "cse=false|sql|S1"],
            PLAN_SECONDS="1",
            DEADLINE_FLOOR="2",
            GRACE="1",
            PLANT="b000",
        )
        self.assertEqual(status, 3, stdout)
        self.assertLess(took, 12)
        self.assertEqual((started, alive), ([], []))
        self.assertIn("running, stopped: planted straggler", text)
        self.assertIn("not run: defaults|sql|S1", text)
        self.assertIn("not run: cse=false|sql|S1", text)

    def test_another_bins_plant_changes_nothing(self):
        status, _, stdout, text, started, _ = run_watched(["defaults|sql|S0"], PLANT="b001")
        self.assertEqual((status, text, started), (0, None, [0]), stdout)


# ---------------------------------------------------------------------------------------------
# The stage gate (VARKA-637): the second stage after a red first one
# ---------------------------------------------------------------------------------------------


def job_runs(job, first, tests="", rest="[{}]"):
    """Whether `job`'s `if:` admits it after a first stage that ended `first` and a gate whose
    `tests` output is given: the expression read as Python, with `!cancelled()` true."""
    text = load_yaml(WORKFLOW)["jobs"][job]["if"].strip()
    text = re.sub(r"^\$\{\{|\}\}$", "", text).replace("!cancelled()", "True")
    text = " ".join(text.replace("&&", " and ").replace("||", " or ").split())
    ns = SimpleNamespace
    needs = ns(
        build=ns(result="success", outputs=ns(rest=rest)),
        first=ns(result=first),
        gate=ns(outputs=ns(tests=tests)),
    )
    return eval(text, {"needs": needs})


def bin_records(dst, name, units, stub=STUB, **env):
    """Runs the bin step as bin `name` and merges its files into `dst`, as the gate's download of
    the first stage's artifacts does; returns the step's exit status."""
    with tempfile.TemporaryDirectory() as tmp:
        (Path(tmp) / "dev").mkdir()
        (Path(tmp) / "dev/varka_matrix.sh").write_text(stub, encoding="utf-8")
        (Path(tmp) / "dev/varka_matrix.sh").chmod(0o755)
        write_plan(tmp, units, name=name)
        full = dict(STEP_ENV, BIN=name, **env)
        script = ["bash", "-e", "-c", step_script()]
        done = subprocess.run(script, cwd=tmp, env=full, capture_output=True, timeout=120)
        shutil.copytree(Path(tmp, "target/varka-units", name), dst, dirs_exist_ok=True)
        return done.returncode


def judge(records, download="success", first=("b000", "b001", "b002")):
    """Runs the gate's judging step over the merged `records`, the first stage being the bins
    `first`: (its `tests` output, its stdout)."""
    doc = load_yaml(WORKFLOW)
    script = next(s["run"] for s in doc["jobs"]["gate"]["steps"] if s.get("id") == "judge")
    with tempfile.TemporaryDirectory() as tmp:
        shutil.copytree(records, Path(tmp, "target/varka-bins"))
        out = Path(tmp, "output")
        env = {"PATH": os.environ["PATH"], "DOWNLOAD": download, "GITHUB_OUTPUT": str(out)}
        env["FIRST"] = json.dumps([{"bin": b} for b in first])
        done = subprocess.run(["bash", "-e", "-c", script], cwd=tmp, env=env, capture_output=True)
        assert done.returncode == 0, done
        return out.read_text(encoding="utf-8").split("tests=")[1].strip(), done.stdout.decode()


# A planted straggler: its units never start, and the watchdog stops the bin at 2 s.
STRAGGLER = {"PLAN_SECONDS": "1", "DEADLINE_FLOOR": "2", "GRACE": "1", "PLANT": "b001"}


class Scope(unittest.TestCase):
    """A pull request's matrix runs its changed suites' bins only, and the full sweep is the
    master's (VARKA-718)."""

    def inputs(self):
        doc = load_yaml(WORKFLOW)
        # PyYAML reads the key `on` as the boolean True (YAML 1.1), as the file writes it.
        on = doc.get("on", doc.get(True))
        return on["workflow_dispatch"]["inputs"]

    def test_the_workflow_declares_the_scope_input(self):
        scope = self.inputs()["scope"]
        self.assertEqual(scope["options"], ["changed", "full", "auto"])
        self.assertEqual(scope["default"], "full")

    def test_the_plan_step_applies_the_scope_by_the_plans_own_first_list(self):
        doc = load_yaml(WORKFLOW)
        step = next(s for s in doc["jobs"]["build"]["steps"] if s.get("name") == "Plan the bins")
        self.assertEqual(step["env"]["SCOPE"], "${{ inputs.scope }}")
        run = step["run"]
        # The filter is the script's, so that its decision reads the planner's first list: a
        # changed file whose suites the planner drops must not empty the plan.
        self.assertIn("dev/varka_matrix_scope.py target/varka-bins/plan.json", run)
        self.assertIn("resolved=${SCOPE:-full}", run)
        self.assertIn('--scope "$resolved"', run)
        # `auto` reads the diff's scope from the changed-suites step, and is full without one.
        self.assertIn("cat target/varka-bins/kind", run)
        self.assertIn("resolved=${resolved:-full}", run)

    def test_the_changed_suites_step_writes_the_diffs_scope(self):
        doc = load_yaml(WORKFLOW)
        step = next(
            s for s in doc["jobs"]["build"]["steps"] if s.get("name") == "Find the changed suites"
        )
        self.assertIn("--kind > target/varka-bins/kind", step["run"])
        # A planner from before `--kind` fails it, and the run is then full.
        self.assertIn("|| echo full > target/varka-bins/kind", step["run"])

    def test_a_run_of_no_bin_skips_the_report(self):
        cond = load_yaml(WORKFLOW)["jobs"]["report"]["if"]
        self.assertIn("needs.build.outputs.first != '[]'", cond)
        self.assertIn("needs.build.outputs.rest != '[]'", cond)

    def test_the_workflow_declares_the_configs_input(self):
        configs = self.inputs()["configs"]
        self.assertEqual(configs["default"], "")
        self.assertFalse(configs.get("required", False))

    def test_the_plan_step_applies_the_configs_by_the_plans_units(self):
        doc = load_yaml(WORKFLOW)
        step = next(s for s in doc["jobs"]["build"]["steps"] if s.get("name") == "Plan the bins")
        self.assertEqual(step["env"]["CONFIGS"], "${{ inputs.configs }}")
        run = step["run"]
        # The explicit list reaches the filter after the plan only when the planner cannot take
        # it, and otherwise the planner packs the bins from the configurations named.
        self.assertIn('--configs "$selected"', run)
        self.assertIn('planner_configs=(--configs "$selected")', run)
        # A list that would empty the plan keeps it: the run must cover something.
        self.assertIn("the whole plan runs", run)

    def test_the_workflow_declares_the_matrix_input_and_a_pull_requests_run_is_core(self):
        matrix = self.inputs()["matrix"]
        self.assertEqual(matrix["options"], ["auto", "core", "full"])
        self.assertEqual(matrix["default"], "auto")
        doc = load_yaml(WORKFLOW)
        step = next(s for s in doc["jobs"]["build"]["steps"] if s.get("name") == "Plan the bins")
        self.assertEqual(step["env"]["MATRIX"], "${{ inputs.matrix }}")
        # A run is a pull request's when `pr` names one (vecbricks/varka) or its ref is not
        # master (the fork), so that master's dispatch is the full matrix.
        self.assertIn("inputs.pr != ''", step["env"]["PR_RUN"])
        self.assertIn("github.ref_name != 'master'", step["env"]["PR_RUN"])
        self.assertIn("--select", step["run"])
        # The diff's changed suites decide a new option's run. A change to the option table
        # plans the core list and the configurations of the options it adds or changes
        # (VARKA-792), read against the base's table files, and only from a head whose script
        # takes `--base-tree`; an older head plans every configuration for such a change.
        self.assertIn('target/varka-bins/changed "${select_tables[@]}")', step["run"])
        self.assertIn("*--base-tree*", step["run"])
        self.assertIn("--base-tree target/varka-bins/base", step["run"])
        self.assertIn("--configurations target/varka-matrix/configurations", step["run"])
        # The base's table files are written before the plan step, one `git show` a file.
        self.assertIn(
            'git show "$base:$f" > "target/varka-bins/base/$f"',
            WORKFLOW.read_text(encoding="utf-8"),
        )
        # Every `VarkaMatrix*` source of the base is written, which the script compares whole.
        self.assertIn("codegen/varka/VarkaMatrix[^/]*", WORKFLOW.read_text(encoding="utf-8"))
        self.assertIn("sql/varka/matrix/core-configs.tsv", step["run"])

    def test_the_core_list_keeps_what_row_780_names(self):
        core = (ROOT / "sql/varka/matrix/core-configs.tsv").read_text(encoding="utf-8")
        names = [n for n in (x.split("#", 1)[0].strip() for x in core.splitlines()) if n]
        self.assertEqual(len(names), len(set(names)))
        for needed in ("defaults", "isa=arm", "isa=w128", "useAVX=3", "maskFromWord=true"):
            self.assertIn(needed, names)

    def test_the_scope_filter_keeps_the_plan_when_no_changed_bin_remains(self):
        # The script's own fixtures: a plan whose first list is empty keeps its rest, and one
        # whose first list is not drops it.
        done = subprocess.run(
            [sys.executable, "-I", str(ROOT / "dev/varka_matrix_scope.py"), "--selftest"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)


class StageGate(unittest.TestCase):
    def setUp(self):
        self.records = Path(self.enterContext(tempfile.TemporaryDirectory()), "records")
        self.records.mkdir()

    def test_a_green_or_empty_first_stage_runs_the_second_without_the_gate(self):
        self.assertEqual(bin_records(self.records, "b000", ["cse=false|sql|OK"]), 0)
        self.assertFalse(job_runs("gate", "success"))
        self.assertTrue(job_runs("rest", "success") and job_runs("rest", "skipped"))
        self.assertFalse(job_runs("rest", "success", rest="[]"))

    def test_a_straggler_or_a_setup_failure_alone_runs_the_second_and_names_the_straggler(self):
        self.assertEqual(bin_records(self.records, "b000", ["x=1|sql|S0"], SLEEP_STUB), 0)
        self.assertEqual(
            bin_records(self.records, "b001", ["w=4|sql|S1"], SLEEP_STUB, **STRAGGLER), 3
        )
        # A bin whose setup failed twice never reaches its units and leaves only its retries.
        (self.records / "b002-setup").mkdir()
        (self.records / "b002-setup/retries.txt").write_text("b002 java failure, retried\n")
        tests, stdout = judge(self.records)
        self.assertEqual(tests, "passed")
        self.assertIn("b001: planned 1 s", stdout)
        self.assertIn("not run: w=4|sql|S1", stdout)
        self.assertTrue(job_runs("gate", "failure") and job_runs("rest", "failure", tests))

    def test_a_failed_unit_stops_the_second_stage_even_beside_a_straggler(self):
        self.assertEqual(bin_records(self.records, "b000", ["defaults|sql|OK", "x=1|sql|FAIL1"]), 1)
        bin_records(self.records, "b001", ["w=4|sql|S1"], SLEEP_STUB, **STRAGGLER)
        tests, stdout = judge(self.records)
        self.assertEqual(tests, "failed")
        self.assertIn("exit 3: x=1|sql|FAIL1", stdout)
        self.assertNotIn("defaults|sql|OK", stdout)
        self.assertFalse(job_runs("rest", "failure", tests))

    def test_an_earlier_attempts_second_stage_bin_does_not_stop_a_rerun(self):
        # b005 is a second-stage bin of the run's first attempt, which a rerun downloads too.
        self.assertEqual(bin_records(self.records, "b005", ["x=1|sql|FAIL1"]), 1)
        tests, _ = judge(self.records, first=("b000",))
        self.assertEqual(tests, "passed")
        self.assertEqual(judge(self.records, first=("b000", "b005"))[0], "failed")

    def test_a_failed_unit_is_recorded_before_the_bin_ends(self):
        # The failing unit ends at once and the other sleeps 5 s; a job timeout then would stop
        # the bin before the step's end, so the record must be written while the step runs.
        fail_at_once = SLEEP_STUB.replace(
            'touch "$out.started"\n',
            'touch "$out.started"\ncase "$suites" in *FAIL*) exit 3 ;; esac\n',
        )
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "dev").mkdir()
            stub = Path(tmp, "dev/varka_matrix.sh")
            stub.write_text(fail_at_once, encoding="utf-8")
            stub.chmod(0o755)
            write_plan(tmp, ["cse=false|sql|FAIL1", "x=1|sql|S5"])
            env = dict(STEP_ENV)
            step = subprocess.Popen(
                ["bash", "-e", "-c", step_script()],
                cwd=tmp,
                env=env,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            record = Path(tmp, "target/varka-units/b000/b000-failed/units.txt")
            deadline = time.monotonic() + 4
            while not record.exists() and time.monotonic() < deadline:
                time.sleep(0.1)
            seen, running = record.exists(), step.poll() is None
            self.assertEqual(step.wait(timeout=60), 1)
            self.assertTrue(seen and running, "no record while the step still ran")
            self.assertEqual(record.read_text(), "exit 3: cse=false|sql|FAIL1\n")

    def test_records_that_do_not_download_or_a_cancelled_first_stop_it(self):
        tests, _ = judge(self.records, download="failure")
        self.assertEqual(tests, "unknown")
        self.assertFalse(job_runs("rest", "failure", tests))
        self.assertFalse(job_runs("rest", "cancelled", "passed"))
        doc = load_yaml(WORKFLOW)
        upload = next(
            s for s in doc["jobs"]["rest"]["steps"] if s.get("name", "").startswith("Upload")
        )
        self.assertIn("/*-failed/units.txt", upload["with"]["path"])


# A stub `gh api` that applies the `--jq` filter it is given to one page of jobs: a cancelled
# bin and a green one, so the verdict's failed-jobs lookup is exercised, filter and all.
GH_JOBS = (
    '{"jobs":[{"conclusion":"cancelled","name":"Option matrix: b056"},'
    '{"conclusion":"success","name":"Option matrix: b001"}]}'
)
GH_STUB = """#!/bin/bash
[ "$1" = api ] || exit 1
shift
filter=
while [ $# -gt 0 ]; do
  case "$1" in --jq) filter=$2; shift 2;; *) shift;; esac
done
printf '%s\\n' 'GH_JOBS' | jq -r "$filter"
""".replace("GH_JOBS", GH_JOBS)


# Stand-ins for what the planning step runs before and for the plan: the suite listing, and the
# planner, which writes the plan given in $PLAN.
LIST_STUB = """#!/bin/bash
echo p.SomeSuite
"""
PLANNER_STUB = """import os
import sys

print("--stages --configs" if "--help" in sys.argv else os.environ["PLAN"])
"""


def one_bin(name):
    return {"bin": name, "seconds": 1, "runner": "x", "units": "defaults|sql|p.SomeSuite"}


BOTH = {"first": [one_bin("b000")], "rest": [one_bin("b001")]}
REST_ONLY = {"first": [], "rest": [one_bin("b000")]}


def run_plan_step(plan, scope="full", configs="", matrix="auto", kind="changed"):
    """Runs the build job's `Plan the bins` step over `plan`, the stub planner's answer, with the
    real `dev/varka_matrix_scope.py` applying the scope to it; `kind` is the diff's scope, which
    `auto` takes, or None for a diff that could not be read. Returns the step's outputs, name to
    value."""
    doc = load_yaml(WORKFLOW)
    script = next(
        s["run"] for s in doc["jobs"]["build"]["steps"] if s.get("name") == "Plan the bins"
    )
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "dev").mkdir()
        matrix_sh = tmp / "dev/varka_matrix.sh"
        matrix_sh.write_text(LIST_STUB, encoding="utf-8")
        matrix_sh.chmod(0o755)
        (tmp / "dev/varka_matrix_bins.py").write_text(PLANNER_STUB, encoding="utf-8")
        shutil.copy(ROOT / "dev/varka_matrix_scope.py", tmp / "dev")
        (tmp / "sql/varka/matrix").mkdir(parents=True)
        shutil.copy(ROOT / "sql/varka/matrix/core-configs.tsv", tmp / "sql/varka/matrix")
        (tmp / "target/varka-bins").mkdir(parents=True)
        (tmp / "target/varka-matrix").mkdir()
        changed = "" if kind is None else "p.SomeSuite\n"
        (tmp / "target/varka-bins/changed").write_text(changed, encoding="utf-8")
        if kind is not None:
            (tmp / "target/varka-bins/kind").write_text(kind + "\n", encoding="utf-8")
        out = tmp / "output"
        env = {
            "PATH": os.environ["PATH"],
            "GITHUB_OUTPUT": str(out),
            "GITHUB_STEP_SUMMARY": str(tmp / "summary.md"),
            "PLAN": json.dumps(plan),
            "STAGES": "two",
            "SCOPE": scope,
            "CONFIGS": configs,
            "MATRIX": matrix,
            "PR_RUN": "true",
            "HEAD_SHA": "a" * 40,
        }
        done = subprocess.run(
            ["bash", "-e", "-c", script],
            cwd=tmp,
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        assert done.returncode == 0, done
        return dict(x.split("=", 1) for x in out.read_text(encoding="utf-8").splitlines())


class Record(unittest.TestCase):
    """What a run says it ran (VARKA-802): the planning step's output `record`, read from the
    plan the bins run."""

    def record(self, plan, **inputs):
        return run_plan_step(plan, **inputs)["record"]

    def expected(self, scope, matrix="auto", configs="all"):
        return f"head={'a' * 40} scope={scope} matrix={matrix} configs={configs}"

    def test_a_full_run_says_full(self):
        self.assertEqual(self.record(BOTH), self.expected("full"))
        # A full run whose changed suites are all there is: no second list, and still full.
        only_first = {"first": [one_bin("b000")], "rest": []}
        self.assertEqual(self.record(only_first), self.expected("full"))

    def test_a_changed_run_that_dropped_the_other_bins_says_changed(self):
        for scope in ("changed", "auto"):
            self.assertEqual(self.record(BOTH, scope=scope), self.expected("changed"))

    def test_a_changed_run_with_no_changed_suite_bin_says_full(self):
        for scope in ("changed", "auto"):
            self.assertEqual(self.record(REST_ONLY, scope=scope), self.expected("full"))

    def test_a_run_of_no_bin_says_none(self):
        self.assertEqual(self.record(BOTH, scope="auto", kind="none"), self.expected("none"))

    def test_a_named_configuration_list_and_the_matrix_input_are_recorded(self):
        self.assertEqual(
            self.record(BOTH, configs="defaults", matrix="core"),
            self.expected("full", matrix="core", configs="named"),
        )
        self.assertEqual(self.record(BOTH, configs=" "), self.expected("full"))

    def test_a_diff_that_could_not_be_read_records_the_core_list(self):
        # `auto` then plans the core list, whatever option the diff adds, so it may not say `auto`.
        for scope in ("full", "auto"):
            self.assertEqual(
                self.record(BOTH, scope=scope, kind=None), self.expected("full", matrix="core")
            )
        self.assertEqual(
            self.record(BOTH, matrix="full", kind=None), self.expected("full", matrix="full")
        )

    def test_the_record_reaches_the_verdict_job_from_the_build_job(self):
        jobs = load_yaml(WORKFLOW)["jobs"]
        self.assertEqual(jobs["build"]["outputs"]["record"], "${{ steps.plan.outputs.record }}")
        judge_step = next(s for s in jobs["verdict"]["steps"] if s.get("name") == "Judge the run")
        self.assertEqual(judge_step["env"]["RECORD"], "${{ needs.build.outputs.record }}")
        plan_step = next(s for s in jobs["build"]["steps"] if s.get("id") == "plan")
        # The commit the other steps test: the pull request's `sha`, or the run's own.
        self.assertEqual(
            plan_step["env"]["HEAD_SHA"], "${{ inputs.pr != '' && inputs.sha || github.sha }}"
        )


class Verdict(unittest.TestCase):
    """The run's one terminal verdict (VARKA-722): the needs' results and the gate's answer
    turned into green or red, so a reader never assembles one from the jobs."""

    def run_verdict(self, path=None, extra_env=None, **results):
        """Runs the verdict step's `run:` text with these needs results; returns (exit status,
        the step summary, stdout). `path` and `extra_env` stand in for the runner's."""
        doc = load_yaml(WORKFLOW)
        script = next(
            s["run"] for s in doc["jobs"]["verdict"]["steps"] if s.get("name") == "Judge the run"
        )
        with tempfile.TemporaryDirectory() as tmp:
            summary = Path(tmp, "summary.md")
            env = {
                "PATH": path or os.environ["PATH"],
                "GITHUB_STEP_SUMMARY": str(summary),
                **(extra_env or {}),
            }
            for job, result in results.items():
                env[job.upper()] = result
            done = subprocess.run(
                ["bash", "-e", "-c", script],
                env=env,
                capture_output=True,
                text=True,
                timeout=60,
            )
            return done.returncode, summary.read_text(encoding="utf-8"), done.stdout

    def test_a_green_build_every_green_stage_and_the_report_are_green(self):
        status, summary, stdout = self.run_verdict(
            build="success", first="success", rest="success", report="success", gate="passed"
        )
        self.assertEqual(status, 0, stdout)
        self.assertIn("## Option matrix: green", summary)
        self.assertIn("Option matrix green", stdout)

    def test_a_green_run_publishes_the_record_and_a_red_one_does_not(self):
        record = "head=abc scope=full matrix=auto configs=all"
        notice = f"::notice title=Option matrix record::{record}"
        green = {"build": "success", "report": "success", "gate": ""}
        for stages in ("success", "skipped"):
            status, _, stdout = self.run_verdict(
                extra_env={"RECORD": record}, first=stages, rest=stages, **green
            )
            self.assertEqual(status, 0, stdout)
            self.assertIn(notice, stdout.splitlines())
        status, _, stdout = self.run_verdict(
            extra_env={"RECORD": record}, first="success", rest="failure", **green
        )
        self.assertEqual(status, 1)
        self.assertNotIn("Option matrix record", stdout)
        # A build job that wrote none leaves a green run without the notice, not with an empty one.
        status, _, stdout = self.run_verdict(first="success", rest="success", **green)
        self.assertEqual(status, 0)
        self.assertNotIn("Option matrix record", stdout)

    def test_a_skipped_stage_waited_for_nothing_and_stays_green(self):
        for results in (
            {"first": "skipped", "rest": "success"},
            {"first": "success", "rest": "skipped"},
            # The plan's own zero-bin case: both lists empty is green, not red.
            {"first": "skipped", "rest": "skipped"},
        ):
            status, summary, _ = self.run_verdict(
                build="success", report="success", gate="", **results
            )
            self.assertEqual(status, 0, (results, summary))

    def test_a_failed_or_cancelled_stage_is_red_and_named(self):
        for job in ("first", "rest", "report"):
            for result in ("failure", "cancelled"):
                results = {
                    "build": "success",
                    "first": "success",
                    "rest": "success",
                    "report": "success",
                    "gate": "",
                }
                results[job] = result
                status, summary, _ = self.run_verdict(**results)
                self.assertEqual(status, 1, (job, result))
                self.assertIn("## Option matrix: red", summary)
                self.assertIn(f"{job} ended {result}", summary)

    def test_a_failed_build_is_red_even_with_every_later_job_skipped(self):
        status, summary, _ = self.run_verdict(
            build="failure", first="skipped", rest="skipped", report="skipped", gate=""
        )
        self.assertEqual(status, 1)
        self.assertIn("the build job ended failure", summary)

    def test_the_gate_finding_a_failed_unit_is_red(self):
        status, summary, _ = self.run_verdict(
            build="success", first="failure", rest="skipped", report="failure", gate="failed"
        )
        self.assertEqual(status, 1)
        self.assertIn("the stage gate found a failed unit", summary)

    def test_a_cancelled_bin_is_named_from_the_runs_jobs(self):
        # The lookup that names the failed jobs ran with no test, so a broken filter could drop
        # the names a red verdict exists to show. The stub `gh` applies the step's own filter.
        with tempfile.TemporaryDirectory() as tmp:
            bin_dir = Path(tmp, "bin")
            bin_dir.mkdir()
            gh = bin_dir / "gh"
            gh.write_text(GH_STUB, encoding="utf-8")
            gh.chmod(0o755)
            status, summary, _ = self.run_verdict(
                path=f"{bin_dir}:{os.environ['PATH']}",
                extra_env={
                    "GITHUB_RUN_ID": "1",
                    "GITHUB_REPOSITORY": "MaxGekk/spark",
                    "GH_TOKEN": "x",
                },
                build="success",
                first="cancelled",
                rest="skipped",
                report="success",
                gate="",
            )
        self.assertEqual(status, 1)
        self.assertIn("failed jobs: Option matrix: b056", summary)
        self.assertNotIn("b001", summary)

    def test_the_derived_failure_readers_know_the_verdicts_name(self):
        # The workflow's name, the ledger's REPORTING regex and the watcher's case are one
        # coupling: a rename silent in one of them would misclassify a red run.
        import importlib.util

        spec = importlib.util.spec_from_file_location(
            "varka_ci_ledger", ROOT / "dev/varka_ci_ledger.py"
        )
        ledger = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(ledger)
        name = load_yaml(WORKFLOW)["jobs"]["verdict"]["name"]
        self.assertTrue(ledger.REPORTING.match(name), name)
        watcher = (ROOT / "dev/varka_ops/watch-infra.sh").read_text(encoding="utf-8")
        self.assertIn(f"*{name.rsplit(': ', 1)[-1]}*", watcher)

    def test_the_job_is_admitted_where_the_build_is_and_carries_always(self):
        jobs = load_yaml(WORKFLOW)["jobs"]
        condition = jobs["verdict"]["if"].strip()
        self.assertTrue(condition.startswith("always() && "), condition)
        # The verdict must be admitted exactly where the build is, and no wider: a term added to
        # the build's condition alone would leave the verdict running with the build skipped.
        self.assertEqual(condition[len("always() && ") :], jobs["build"]["if"].strip())


class SweepStep(unittest.TestCase):
    def test_a_junit_shard_runs_in_this_jvm_with_its_property_and_its_texts(self):
        status, args = run_sweep_step("VarkaEmitterNarrowArithSuite")
        self.assertEqual(status, 0)
        self.assertIn("-Dvarka.sweep=true", args)
        self.assertIn("-Dvarka.ownJvm=true", args)
        self.assertIn("--add-modules=jdk.incubator.vector", args)
        self.assertTrue(has_run(args, "-cp", "/a/b:/c/d"), args)
        i = args.index("org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuiteRunner")
        runner = args[i + 1 :]
        self.assertTrue(
            has_run(
                runner,
                "-s",
                "org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterNarrowArithSuite",
            ),
            runner,
        )
        self.assertTrue(has_run(runner, "-z", "pair for + in"), runner)
        self.assertTrue(has_run(runner, "-u", "target/varka-sweep-run/junit"), runner)

    def test_a_scalatest_suite_is_selected_by_its_filter_and_forks_no_child_jvm(self):
        status, args = run_sweep_step("VarkaEmitterBitwiseSuite")
        self.assertEqual(status, 0)
        self.assertNotIn("-Dvarka.ownJvm=true", args)
        self.assertTrue(has_run(args, "-z", "opt-in"), args)

    def test_a_long_sweep_sets_the_long_property(self):
        _, args = run_sweep_step("VarkaTimeFractionSuite")
        self.assertIn("-Dvarka.sweep.long=true", args)
        self.assertNotIn("-Dvarka.sweep=true", args)

    def test_a_failing_sweep_fails_the_step(self):
        status, _ = run_sweep_step("VarkaEmitterBitwiseSuite", exit_status=3)
        self.assertEqual(status, 3)


# The runner for the AVX2 step: `--list-suites` prints $STUB_SUITES, one a line; a run records its
# arguments, one a line, in $STUB_ARGS and exits 3 when its suites hold FAIL. It leaves one JVM's
# files as the real runner does: a log with two lines of tests that passed which say FAILED (the
# failure VarkaSuiteHarnessSuite plants in a child JVM and an error condition's name) and a
# reading, and a JUnit report, which holds a failure where a suite holds FAIL.
AVX2_STUB = r"""#!/bin/bash
for a in "$@"; do [ "$a" = --list-suites ] && { printf '%s\n' "$STUB_SUITES"; exit 0; }; done
printf '%s\n' "$@" > "$STUB_ARGS"
suites=""
args=("$@")
for ((i = 0; i < $#; i++)); do [ "${args[$i]}" = --suites ] && suites="${args[$((i + 1))]}"; done
for ((i = 0; i < $#; i++)); do [ "${args[$i]}" = --out ] && out="${args[$((i + 1))]}"; done
jvm="$out/runs/isa=stub/catalyst-0"
mkdir -p "$jvm/junit"
printf '%s\n' '- a planted test *** FAILED ***' '  + EXPRESSION_DECODING_FAILED (both)' \
  'VARKA-ALLOCATION-READING a form: at most 48 bytes' > "$jvm/run.log"
status=0 body='/>'
case "$suites" in *FAIL*) status=3 body='><failure message="m"/></testcase>' ;; esac
echo "<testsuite><testcase classname=\"p.FAILSuite\" name=\"a test\"$body</testsuite>" \
  > "$jvm/junit/TEST-p.FAILSuite.xml"
echo $((status > 0)) > "$jvm/exit"
exit "$status"
"""

AVX2_STEP = "Run this share under AVX2 at 128 bits"
ARM_STEP = "Run this share on Arm"


def run_avx2_step(part, suites, module="catalyst"):
    """`run_share_step` of the AVX2 step, without its summary."""
    return run_share_step(part, suites, module, "avx2-128", AVX2_STEP)[:2]


def run_share_step(part, suites, module, job, step):
    """Runs the sweep workflow's `step` of `job` for share `part` of `module` over `suites` (fully
    qualified, `@own ` before one that runs alone); returns (exit status, the runner's arguments,
    the job summary)."""
    doc = load_yaml(SWEEPS)
    steps = doc["jobs"][job]["steps"]
    script = next(s["run"] for s in steps if s.get("name") == step)
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "dev").mkdir()
        for tool in ("varka_suite_shards.py", "varka_matrix_report.py"):
            (tmp / "dev" / tool).symlink_to(ROOT / "dev" / tool)
        (tmp / "sql").symlink_to(ROOT / "sql")
        (tmp / "target").mkdir()
        stub = tmp / "dev/varka_matrix.sh"
        stub.write_text(AVX2_STUB, encoding="utf-8")
        stub.chmod(0o755)
        env = {
            "PATH": os.environ["PATH"],
            "MODULE": module,
            "PART": part,
            "STUB_SUITES": "\n".join(suites),
            "STUB_ARGS": str(tmp / "runner.args"),
            "GITHUB_STEP_SUMMARY": str(tmp / "summary.md"),
        }
        done = subprocess.run(
            ["bash", "-e", "-c", script],
            cwd=tmp,
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        path = tmp / "runner.args"
        args = path.read_text(encoding="utf-8").splitlines() if path.exists() else []
        summary = tmp / "summary.md"
        text = summary.read_text(encoding="utf-8") if summary.exists() else ""
        return done.returncode, args, text


class Avx2Step(unittest.TestCase):
    SUITES = ["p.VarkaIrFuzzSuite", "@own p.VarkaAvx2SelectSuite", "@own p.VarkaAssemblySuite"] + [
        f"p.VarkaS{i}Suite" for i in range(7)
    ]

    def test_the_three_shares_run_every_suite_once_under_both_flags(self):
        ran = []
        for part in ("0/3", "1/3", "2/3"):
            status, args = run_avx2_step(part, self.SUITES)
            self.assertEqual(status, 0, args)
            for sequence in (
                ("--jvm-arg", "-XX:UseAVX=2"),
                ("--jvm-arg", "-XX:MaxVectorSize=16"),
                ("--defaults", "--skip-build", "--build-dir", "target/varka-sweeps"),
                ("--module", "catalyst"),
            ):
                self.assertTrue(has_run(args, *sequence), (sequence, args))
            ran.extend(args[args.index("--suites") + 1].split(","))
        # Every suite once, but the one that measures the JIT.
        expected = sorted(s.rsplit(".", 1)[-1] for s in self.SUITES if "Assembly" not in s)
        self.assertEqual(sorted(ran), expected)

    def test_the_sql_extra_suite_runs_in_one_share_only(self):
        arrow = "org.apache.spark.sql.execution.columnar.ArrowCachedBatchSerializerSuite"
        given = []
        for part in ("0/3", "1/3", "2/3"):
            status, args = run_avx2_step(part, self.SUITES + [arrow], module="sql")
            self.assertEqual(status, 0, args)
            given.append(has_run(args, "--extra-suite", f"sql:{arrow}"))
        self.assertEqual(given.count(True), 1, given)

    def test_a_failing_share_fails_the_step(self):
        statuses = [
            run_avx2_step(part, self.SUITES + ["p.FAILSuite"])[0] for part in ("0/3", "1/3", "2/3")
        ]
        self.assertEqual(sorted(statuses), [0, 0, 3])


class ArmStep(unittest.TestCase):
    SUITES = Avx2Step.SUITES

    def run_arm(self, part, suites):
        return run_share_step(part, suites, "catalyst", "arm", ARM_STEP)[:2]

    def test_the_three_shares_run_every_suite_once_with_no_flags(self):
        ran = []
        for part in ("0/3", "1/3", "2/3"):
            status, args = self.run_arm(part, self.SUITES)
            self.assertEqual(status, 0, args)
            self.assertNotIn("--jvm-arg", args)
            self.assertTrue(has_run(args, "--out", "target/varka-arm"), args)
            ran.extend(args[args.index("--suites") + 1].split(","))
        expected = sorted(s.rsplit(".", 1)[-1] for s in self.SUITES if "Assembly" not in s)
        self.assertEqual(sorted(ran), expected)

    def test_a_failing_share_fails_the_step(self):
        statuses = [
            self.run_arm(part, self.SUITES + ["p.FAILSuite"])[0] for part in ("0/3", "1/3", "2/3")
        ]
        self.assertEqual(sorted(statuses), [0, 0, 3])


class ShareSummary(unittest.TestCase):
    """The job summary of the two steps names the failures of the JUnit reports, and no line of a
    log that only says FAILED."""

    def test_the_summary_names_the_failed_tests_and_no_planted_one(self):
        for job, step in (("avx2-128", AVX2_STEP), ("arm", ARM_STEP)):
            named = 0
            for part in ("0/3", "1/3", "2/3"):
                status, _, text = run_share_step(
                    part, Avx2Step.SUITES + ["p.FAILSuite"], "catalyst", job, step
                )
                self.assertIn(f"exit {status}", text)
                self.assertNotIn("planted", text)
                self.assertNotIn("isa=stub", text)
                self.assertNotIn("EXPRESSION_DECODING_FAILED", text)
                self.assertEqual("- `FAILSuite`: a test" in text, status == 3, text)
                self.assertEqual("VARKA-ALLOCATION-READING" in text, job == "arm", text)
                named += status == 3
            self.assertEqual(named, 1, job)

    def test_a_jvm_that_died_or_aborted_is_named(self):
        with tempfile.TemporaryDirectory() as tmp:
            runs = Path(tmp) / "runs"
            for jvm, status, log in (
                ("catalyst-0", None, ""),
                ("catalyst-1", "134", "- passes"),
                ("catalyst-2", "1", "p.XSuite *** ABORTED ***"),
                ("catalyst-3", "0", "- planted *** FAILED ***"),
                ("catalyst-4", "134", ""),
                ("catalyst-5", "1", ""),
                ("catalyst-6", "1", ""),
            ):
                d = runs / "isa=stub" / jvm
                d.mkdir(parents=True)
                (d / "run.log").write_text(log, encoding="utf-8")
                if status:
                    (d / "exit").write_text(status, encoding="utf-8")
            # A failed test before the crash of its JVM, and a report cut short by one.
            whole = '<testsuite><testcase classname="p.ASuite" name="a"><failure/></testcase>'
            for jvm, text in (("catalyst-4", whole + "</testsuite>"), ("catalyst-5", whole)):
                (runs / "isa=stub" / jvm / "junit").mkdir()
                (runs / "isa=stub" / jvm / "junit/TEST-p.ASuite.xml").write_text(text)
            out = subprocess.run(
                [sys.executable, ROOT / "dev/varka_matrix_report.py", "--failures", runs],
                capture_output=True,
                text=True,
                check=True,
            ).stdout
        self.assertEqual(
            out.splitlines(),
            [
                "- `ASuite`: a",
                "- isa=stub/catalyst-0 did not finish",
                "- isa=stub/catalyst-1 died with exit 134",
                "- p.XSuite *** ABORTED ***",
                "- isa=stub/catalyst-4 died with exit 134",
                "- isa=stub/catalyst-5/junit/TEST-p.ASuite.xml cannot be parsed",
                "- isa=stub/catalyst-5 exited 1 with no failed test reported",
                "- isa=stub/catalyst-6 exited 1 with no failed test reported",
            ],
        )


def sbt_line(text, colour=31):
    """A line of sbt's log as run 52017040693 of the width audit has it."""
    return f"\x1b[0m[\x1b[0m\x1b[0minfo\x1b[0m] \x1b[0m\x1b[0m\x1b[{colour}m{text}\x1b[0m\x1b[0m"


class WidthAuditFailures(unittest.TestCase):
    PASSED = sbt_line("- two censuses of one width agree on their verdicts (14 milliseconds)", 32)
    FAILED = [
        sbt_line("- at the host's preferred width, every shape is emitted *** FAILED *** (42 ms)"),
        sbt_line("  on unknown at 128 bits (UseAVX -1), the emitter declined 52 shape(s):"),
        sbt_line("    d38 + d9s4: exceeds the emitter's fused budget"),
        sbt_line("  org.scalatest.exceptions.TestFailedException:"),
        sbt_line("  at org.scalatest.Assertions.newAssertionFailedException(Assertions.scala:472)"),
    ]
    TESTS = sbt_line("Tests: succeeded 8, failed 1, canceled 0, ignored 0, pending 0", 36)

    def run_step(self, lines):
        """(the step's output, the job summary) over a log of `lines`, or over none for None."""
        steps = load_yaml(WIDTH_AUDIT)["jobs"]["audit"]["steps"]
        script = next(s["run"] for s in steps if s.get("name") == "Name the width audit's failures")
        with tempfile.TemporaryDirectory() as tmp:
            if lines is not None:
                log = Path(tmp, "width-audit.log")
                log.write_text("\n".join(lines) + "\n", encoding="utf-8")
            summary = Path(tmp, "summary.md")
            done = subprocess.run(
                ["bash", "-e", "-c", script.replace("${{ matrix.arch }}", "aarch64")],
                env={
                    "PATH": os.environ["PATH"],
                    "RUNNER_TEMP": tmp,
                    "GITHUB_STEP_SUMMARY": str(summary),
                },
                capture_output=True,
                text=True,
                check=True,
                timeout=60,
            )
            text = summary.read_text(encoding="utf-8") if summary.exists() else ""
            return done.stdout, text

    def test_a_failure_is_named_with_its_message_and_without_its_stack(self):
        out, summary = self.run_step([*self.FAILED, self.PASSED, self.TESTS])
        self.assertIn("::warning title=Width audit on aarch64::", out)
        self.assertIn("failed 1 test(s)", summary)
        self.assertIn("**at the host's preferred width, every shape is emitted", summary)
        self.assertIn("  d38 + d9s4: exceeds the emitter's fused budget\n~~~", summary)
        self.assertNotIn("scalatest", summary)
        self.assertNotIn("two censuses", summary)

    def test_a_green_suite_adds_nothing(self):
        self.assertEqual(self.run_step([self.PASSED, self.TESTS]), ("", ""))

    def test_an_aborted_suite_says_so_though_its_tests_line_counts_no_failure(self):
        out, summary = self.run_step(
            [
                sbt_line("org.apache.spark.VarkaWidthAuditSuite *** ABORTED ***"),
                sbt_line("Suites: completed 0, aborted 1"),
                sbt_line("Tests: succeeded 0, failed 0, canceled 0, ignored 0, pending 0"),
            ]
        )
        self.assertIn("suite aborted", out)
        self.assertIn("- org.apache.spark.VarkaWidthAuditSuite *** ABORTED ***", summary)

    def test_a_suite_that_did_not_finish_says_so(self):
        for lines in (None, [sbt_line("compiling 1 Scala source")]):
            out, summary = self.run_step(lines)
            self.assertIn("did not finish", out)
            self.assertIn("did not finish", summary)


def main(argv):
    if "-h" in argv or "--help" in argv:
        print(__doc__)
        return 0
    if argv[:1] != ["--selftest"]:
        print(__doc__)
        return 2
    result = unittest.main(argv=[sys.argv[0]], exit=False, verbosity=0).result
    ok = result.wasSuccessful()
    print("varka_bin_units_test selftest: " + ("ok" if ok else "FAILED"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
