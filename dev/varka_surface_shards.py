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
"""Run one sharded date surface across GitHub runners, re-dispatching the shards that miss.

    dev/varka_surface_shards.py run     --shards 8 --benchmark chains --rows 100000000
    dev/varka_surface_shards.py collect --shards 8 --out sql/varka/bench/benchmarks
    dev/varka_surface_shards.py --self-test

Shards of two CPUs cannot be joined (the merge refuses them), so this is the one dispatcher
that pins and re-dispatches: with `--require-datapath any`, `--expected-cpu` is demanded and passed
to every shard, and a shard of an EPYC 9V74, which the pool holds with and without AVX-512, is
also a miss when its `vector:` line differs from the first shard's.

The measurement wants a runner whose 512-bit datapath is real, and about one runner in
eighteen is (VARKA-62.md 11.9), so a shard cannot simply be dispatched and awaited: most
dispatches stop at the gate in about a minute. This dispatches the shards that are still
outstanding, watches which of them cleared the gate, and dispatches the rest again, until
every shard has a `measure` job that ran. GitHub allows twenty jobs at once, which is what
makes the arithmetic work: a round costs a minute or two and returns roughly one shard.

`run` leaves its state in .git/varka-surface-shards.json, so it is interruptible and can be
re-run; `collect` downloads each shard's artifact and hands the pieces to
dev/varka_bench_merge.py, which refuses to join shards that disagree.

**A shard whose measurement step failed still counts as run.** The surface fails the job by
design when a Varka row's fixed share is over the ceiling, and it uploads its results first,
so the file is there and the violation is the finding. What does *not* count is a job whose gate
step failed, which is the gate saying this runner was the wrong machine, or a settled run whose
`Run the surface` step never ended in success or failure.
"""

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time

from varka_cpu_class import VECTOR_LINE

WORKFLOW = "varka-surface-benchmark.yml"
REPO = "vecbricks/varka"
STATE = ".git/varka-surface-shards.json"
# A shard whose runs fail this many times for another reason than the gate stops the dispatch:
# a build or a setup that fails every time would otherwise be dispatched for ever.
MAX_BROKEN = 3
# The surface workflow's measuring job and its two steps this reads; dev/varka_cpu_class.py's
# self-test holds the workflow to them.
JOB_PREFIX = "Measure "
GATE_STEP = "Gate - is this the machine this measurement needs?"
RUN_STEP = "Run the surface"


def gh(*args, check=True):
    p = subprocess.run(["gh", *args], capture_output=True, text=True)
    if check and p.returncode != 0:
        raise SystemExit(f"gh {' '.join(args)}\n{p.stderr.strip()}")
    return p.stdout.strip()


def runs_since(after):
    """Recent runs of this workflow, newest first, as (id, createdAt, status, conclusion)."""
    raw = gh(
        "run",
        "list",
        "--repo",
        REPO,
        "--workflow",
        WORKFLOW,
        "--limit",
        "60",
        "--json",
        "databaseId,createdAt,status,conclusion",
        check=False,
    )
    if not raw:
        return []
    return [r for r in json.loads(raw) if r["createdAt"] >= after]


def verdict_of(run):
    """Did a run get past the gate and measure? `run` is `gh run view --json status,jobs`.
    True or False once that is decided, else None."""
    measure = next((j for j in run["jobs"] if j["name"].startswith(JOB_PREFIX)), None)
    steps = {s["name"]: s for s in measure["steps"]} if measure else {}
    if steps.get(GATE_STEP, {}).get("conclusion") in ("failure", "cancelled"):
        return False
    if measure and measure["status"] == "completed":
        # A failed measurement is a fixed-share violation: its artifact is uploaded first.
        if steps.get(RUN_STEP, {}).get("conclusion") in ("success", "failure"):
            return True
    # A settled run with neither is a miss: cancelled, or a failed build.
    return False if run["status"] == "completed" else None


def gate_missed(run):
    """Whether a run that did not measure was refused by its gate, the expected miss."""
    steps = [s for j in run["jobs"] if j["name"].startswith(JOB_PREFIX) for s in j["steps"]]
    return any(s["name"] == GATE_STEP and s["conclusion"] == "failure" for s in steps)


def measure_ran(run_id):
    """(verdict_of one run, whether its miss is the gate's); (None, False) while it cannot be
    read."""
    raw = gh("run", "view", str(run_id), "--repo", REPO, "--json", "status,jobs", check=False)
    if not raw:
        return None, False
    run = json.loads(raw)
    return verdict_of(run), gate_missed(run)


def count_broken(st, shard, run_id):
    """Counts a miss that is not the gate's, and stops the dispatch at the cap."""
    broken = st.setdefault("broken", {})
    broken[str(shard)] = broken.get(str(shard), 0) + 1
    if broken[str(shard)] >= MAX_BROKEN:
        save_state(st)
        raise SystemExit(
            f"shard {shard}: {MAX_BROKEN} runs failed for another reason than the gate, the last "
            f"{run_id}; read it, then remove {STATE} to start over"
        )


def vector_of(root, run_id):
    """The `vector:` value of the results files under `root` that `run_id` wrote, or None. The
    artifact holds the committed files too, so a file is this run's by its `run:` line."""
    for folder, _d, names in os.walk(root):
        for name in sorted(names):
            if not name.endswith("-results.txt"):
                continue
            with open(os.path.join(folder, name), encoding="utf-8") as f:
                head = f.read().split("\n\n")[0]
            if f"/runs/{run_id}/" not in head:
                continue
            for line in head.splitlines():
                m = VECTOR_LINE.match(line)
                if m:
                    return line.split(":", 1)[1].strip()
    return None


def download(run_id, dest, check=True):
    gh("run", "download", str(run_id), "--repo", REPO, "--dir", dest, check=check)
    for root, _d, names in os.walk(dest):
        for n in names:
            if n.endswith(".tar"):
                subprocess.run(["tar", "-xf", os.path.join(root, n), "-C", root], check=True)


def run_vector(run_id):
    with tempfile.TemporaryDirectory() as tmp:
        # A run with no artifact reads as one with no line, and is retried.
        download(run_id, tmp, check=False)
        return vector_of(tmp, run_id)


def same_vector(st, found):
    """Whether a shard of an EPYC 9V74 whose `vector:` line is `found` has the width of the first
    shard that ran; the first one records it."""
    return found == st.setdefault("vector", found)


def load_state(shards, expected_cpu=None):
    """The saved state of a run of `shards`; with `expected_cpu` given, only of that CPU."""
    if os.path.exists(STATE):
        st = json.load(open(STATE))
        if st.get("shards") == shards and (
            expected_cpu is None or st.get("expected_cpu", "") == expected_cpu
        ):
            return st
    return {"shards": shards, "expected_cpu": expected_cpu or "", "done": {}, "attempts": {}}


def save_state(st):
    os.makedirs(os.path.dirname(STATE), exist_ok=True)
    json.dump(st, open(STATE, "w"), indent=2)


def dispatch(shard, shards, a):
    before = (
        gh(
            "run",
            "list",
            "--repo",
            REPO,
            "--workflow",
            WORKFLOW,
            "--limit",
            "1",
            "--json",
            "createdAt",
            "--jq",
            ".[0].createdAt",
            check=False,
        )
        or "1970-01-01"
    )
    gh(
        "workflow",
        "run",
        WORKFLOW,
        "--repo",
        REPO,
        "--ref",
        a.ref,
        "-f",
        "stop-after=run",
        "-f",
        f"benchmark={a.benchmark}",
        "-f",
        f"require-datapath={a.require_datapath}",
        "-f",
        f"rows={a.rows}",
        "-f",
        f"partitions={a.partitions}",
        "-f",
        f"driver-memory={a.driver_memory}",
        "-f",
        f"shard={shard}/{shards}",
        "-f",
        "create-commit=false",
        *(["-f", f"expected-cpu={a.expected_cpu}"] if a.expected_cpu else []),
    )
    # The run id is not returned by `workflow run`, so it is claimed by being the one that
    # appeared after the dispatch. Sequential dispatches keep that unambiguous.
    for _ in range(30):
        time.sleep(2)
        fresh = [r for r in runs_since(before) if r["createdAt"] > before]
        if fresh:
            return fresh[-1]["databaseId"]
    raise SystemExit(f"shard {shard}: dispatched but no run appeared")


def check_pin(require_datapath, expected_cpu):
    if require_datapath == "any" and not expected_cpu:
        raise SystemExit(
            "--require-datapath any needs --expected-cpu: shards of two CPUs cannot be merged"
        )


def cmd_run(a):
    check_pin(a.require_datapath, a.expected_cpu)
    st = load_state(a.shards, a.expected_cpu)
    while len(st["done"]) < a.shards:
        pending = [i for i in range(a.shards) if str(i) not in st["done"]]
        batch = pending[: a.max_parallel]
        print(f"== round: {len(st['done'])}/{a.shards} done, dispatching {batch}", flush=True)
        live = {}
        for i in batch:
            live[i] = dispatch(i, a.shards, a)
            st["attempts"][str(i)] = st["attempts"].get(str(i), 0) + 1
        save_state(st)
        while live:
            time.sleep(a.poll)
            for i, rid in list(live.items()):
                verdict, gate = measure_ran(rid)
                if verdict is None:
                    continue
                del live[i]
                width = run_vector(rid) if verdict and "9V74" in a.expected_cpu else None
                if verdict and "9V74" in a.expected_cpu and width is None:
                    print(f"   shard {i}: run {rid} wrote no `vector:` line, will retry")
                    count_broken(st, i, rid)
                elif width is not None and not same_vector(st, width):
                    print(f"   shard {i}: run {rid} has another vector width, will retry")
                elif verdict:
                    st["done"][str(i)] = rid
                    print(f"   shard {i}: ran on run {rid}", flush=True)
                elif gate:
                    print(f"   shard {i}: gate rejected run {rid}, will retry", flush=True)
                else:
                    print(f"   shard {i}: run {rid} did not measure, will retry", flush=True)
                    count_broken(st, i, rid)
                save_state(st)
    print(
        f"all {a.shards} shards ran; now: dev/varka_surface_shards.py collect --shards {a.shards}"
    )
    return 0


def cmd_collect(a):
    st = load_state(a.shards)
    if len(st["done"]) < a.shards:
        raise SystemExit(
            f"only {len(st['done'])} of {a.shards} shards have run; finish `run` first"
        )
    stage = os.path.abspath(a.stage)
    os.makedirs(stage, exist_ok=True)
    for i in range(a.shards):
        rid = st["done"][str(i)]
        dest = os.path.join(stage, f"shard{i}")
        os.makedirs(dest, exist_ok=True)
        download(rid, dest)
        print(f"   shard {i}: artifact of run {rid} -> {dest}")
    subprocess.run([sys.executable, "dev/varka_bench_merge.py", stage, "--out", a.out], check=True)
    return 0


# `gh run view --json status,jobs` of past surface runs, cut to the steps read: 49792514547 (the
# gate refused the machine), 50774736485 (the measurement failed after the gate) and 51550182768
# (success).
def fixture(gate, run, status="completed"):
    def step(name, conclusion):
        return {"name": name, "conclusion": conclusion, "status": "completed"}

    job = {
        "name": "Measure timechains at 100000000 rows",
        "status": "completed",
        "steps": [step("Set up job", "success"), step(GATE_STEP, gate), step(RUN_STEP, run)],
    }
    other = {"name": "Build", "status": "completed", "steps": [step("Set up job", "success")]}
    survey = {"name": "Survey this runner", "status": "completed", "steps": []}
    return {"status": status, "jobs": [other, survey, job]}


def self_test():
    assert verdict_of(fixture("failure", "skipped")) is False
    # The gate's refusal is a miss at once, while the run still uploads.
    early = fixture("failure", "skipped", "in_progress")
    early["jobs"][-1]["status"] = "in_progress"
    assert verdict_of(early) is False
    assert verdict_of(fixture("success", "failure")) is True
    assert verdict_of(fixture("success", "success")) is True
    # Cancelled after the gate, or a failed build: settled, and nothing measured.
    assert verdict_of(fixture("success", "cancelled")) is False
    assert verdict_of({"status": "completed", "jobs": []}) is False
    # Undecided: no job yet, or one still measuring.
    assert verdict_of({"status": "in_progress", "jobs": []}) is None
    live = fixture("success", "", "in_progress")
    live["jobs"][-1]["status"] = "in_progress"
    assert verdict_of(live) is None

    check_pin("512", "")
    check_pin("any", "AMD EPYC 7763")
    try:
        check_pin("any", "")
        raise AssertionError("any without a pin was accepted")
    except SystemExit as e:
        assert "--expected-cpu" in str(e), e

    with tempfile.TemporaryDirectory() as tmp:
        header = "run:     https://github.com/o/r/actions/runs/{}/attempts/1\nvector:  {}\n\n"
        for name, run, width in (("a", 5, 32), ("b", 7, 64)):
            with open(os.path.join(tmp, f"{name}-results.txt"), "w", encoding="utf-8") as f:
                f.write(header.format(run, f"MaxVectorSize={width} UseAVX=3") + "rows\n")
        assert vector_of(tmp, 7) == "MaxVectorSize=64 UseAVX=3" and vector_of(tmp, 9) is None
    st = {}
    assert same_vector(st, "MaxVectorSize=32") and not same_vector(st, "MaxVectorSize=64")
    assert same_vector(st, "MaxVectorSize=32") and st["vector"] == "MaxVectorSize=32"
    assert gate_missed(fixture("failure", "skipped"))
    assert not gate_missed(fixture("success", "cancelled"))
    st = {"broken": {}}
    global STATE
    saved = STATE
    with tempfile.TemporaryDirectory() as tmp:
        STATE = os.path.join(tmp, "state.json")
        try:
            for _ in range(MAX_BROKEN - 1):
                count_broken(st, 0, 1)
            count_broken(st, 1, 1)
            try:
                count_broken(st, 0, 2)
                raise AssertionError("a shard was dispatched past the cap")
            except SystemExit as e:
                assert "shard 0" in str(e), e
        finally:
            STATE = saved
    print("varka_surface_shards: self-test passed")


def main():
    if "--self-test" in sys.argv:
        self_test()
        return 0
    ap = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("run", "collect"):
        p = sub.add_parser(name)
        p.add_argument("--shards", type=int, required=True)
        if name == "run":
            p.add_argument("--rows", default="500000000")
            p.add_argument("--partitions", default="1")
            p.add_argument("--driver-memory", default="6g")
            p.add_argument("--require-datapath", default="512", choices=["512", "any"])
            p.add_argument("--expected-cpu", default="", help="the one CPU all shards must get")
            # Without this the dispatcher silently ran whatever the workflow defaults to, so a
            # sharded chains run had no orchestrator and `collect` merged surface shards.
            p.add_argument("--benchmark", default="surface", choices=["surface", "chains"])
            p.add_argument("--ref", default="master")
            p.add_argument("--max-parallel", type=int, default=20)
            p.add_argument("--poll", type=int, default=30)
        else:
            p.add_argument("--stage", default="target/varka-surface-shards")
            p.add_argument("--out", default="sql/varka/bench/benchmarks")
    a = ap.parse_args()
    return cmd_run(a) if a.cmd == "run" else cmd_collect(a)


if __name__ == "__main__":
    sys.exit(main())
