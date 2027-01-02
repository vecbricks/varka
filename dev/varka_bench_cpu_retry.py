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
"""Rerun the benchmark runs whose only failures are the runner CPU check, up to a cap.

    dev/varka_bench_cpu_retry.py --repo OWNER/NAME [--dry-run]    # a sweep of the recent runs
        [--wait-minutes 60] [--max-attempts 6] [--max-age-hours 24]
    dev/varka_bench_cpu_retry.py --repo OWNER/NAME --run-id ID [--attempt N] ...   # one run
    dev/varka_bench_cpu_retry.py --selftest   # the decision over recorded API responses

This is the job of `.github/workflows/varka-bench-cpu-retry.yml` (VARKA-591). `benchmark.yml`
fails a job when `expected-cpu` is set and the pool hands it another CPU (`dev/varka_datapath.sh`
prints `CPU mismatch! Expected '...' but got '...'` as an error annotation), and the accelerator
benchmark (`varka-accelerator-benchmark.yml`, VARKA-765d) fails its gate step the same way.

The job never waits, so it never holds a machine that a benchmark is queued for. One sweep:

1. It lists the runs of both workflows that are failed now. A run that is queued or in progress,
   passed or cancelled is not among them. It leaves alone a run at the cap, one whose latest
   attempt ended more than `--max-age-hours` ago, and one that completed less than
   `--wait-minutes` ago: a later sweep finds that one due.
2. It decides on each run that is left. A rerun is due only when every job that did not succeed
   or skip failed, its first failed step is the CPU check step and its check run carries the
   mismatch annotation. A cancelled or timed-out job, a failure in any other step (the
   accelerator's A/A check, say), or the probe's own control failing in the same step means no
   rerun.
3. It reads the run again, and reruns the failed jobs only if the run is still at the same
   attempt and completed.

Nothing is kept between sweeps: the attempt number, the conclusion and the time it completed are
all in the run GitHub holds. So a sweep that is late, cancelled or dropped loses nothing, and
the next one does its work. For the same reason cancelling a sweep calls nothing off: to end a
run's chain, cancel its queued or running attempt, since a cancelled run is not rerun. With
`--run-id` the same steps apply to that run alone, whatever its age; `--wait-minutes 0` reruns
it now.

The cap is on the run's `run_attempt`, so a misconfigured `expected-cpu`, which mismatches on
every runner, ends after `--max-attempts` attempts in all. Each decision is written to the job's
step summary; the benchmark run's own summary gets the attempt and the CPU from the check itself.
Requests use the token in GH_TOKEN (or GITHUB_TOKEN); the workflow grants `actions: write` (the
rerun) and `checks: read` (the annotations).
"""

import argparse
import datetime
import http.client
import io
import json
import os
import pathlib
import re
import sys
import time
import unittest
import unittest.mock
import urllib.error
import urllib.parse
import urllib.request

API = "https://api.github.com"
WORKFLOW_PATH = ".github/workflows/benchmark.yml"
WORKFLOW_NAME = "Run benchmarks"
RETRY_WORKFLOW = "varka-bench-cpu-retry.yml"
# The step of benchmark.yml's harness and pair jobs that runs dev/varka_datapath.sh.
PROBE_STEP = "Probe the machine's CPU and vector datapath"
# The accelerator benchmark (VARKA-765d) has one job, and its gate runs the same script with
# the same mismatch annotation; its A/A check is a later step, so an A/A failure is not retried.
ACCELERATOR_PATH = ".github/workflows/varka-accelerator-benchmark.yml"
ACCELERATOR_NAME = "Varka accelerator benchmark"
ACCELERATOR_PROBE_STEP = "Gate - record this machine"
# Each workflow this tool reruns, with its CPU check step.
WORKFLOWS = {WORKFLOW_PATH: PROBE_STEP, ACCELERATOR_PATH: ACCELERATOR_PROBE_STEP}
# How far back a sweep looks for a run's first attempt: GitHub reruns no run older than that. What
# counts as recent is when the latest attempt ended (--max-age-hours).
CREATED_DAYS = 30
# What dev/varka_datapath.sh's mismatch annotation starts with.
MISMATCH = "CPU mismatch! "
OK_CONCLUSIONS = ("success", "skipped", "neutral")
READ_RETRIES = 3
READ_RETRY_SECONDS = 30
# What a failed read raises: URLError and HTTPError (both OSError), a socket timeout, a response
# cut short and a body that is not JSON.
READ_ERRORS = (OSError, http.client.HTTPException, ValueError)


def transient(e):
    """A failure worth retrying: anything but an HTTP answer other than 429 or a 5xx."""
    return not isinstance(e, urllib.error.HTTPError) or e.code == 429 or e.code >= 500


class Api:
    def __init__(self, repo, token):
        self.repo = repo
        self.token = token

    def request(self, method, path, body=None):
        url = path if path.startswith("https://") else f"{API}/repos/{self.repo}/{path}"
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(url, data=data, method=method)
        req.add_header("Accept", "application/vnd.github+json")
        req.add_header("X-GitHub-Api-Version", "2022-11-28")
        if self.token:
            req.add_header("Authorization", "Bearer " + self.token)
        # A read is retried over a transient failure. The rerun is not, since a rerun the server
        # took but did not answer would start another; the next sweep sees whether it took.
        retries = READ_RETRIES if method == "GET" else 0
        for tries_left in range(retries, -1, -1):
            try:
                with urllib.request.urlopen(req, timeout=60) as resp:
                    raw = resp.read()
                return json.loads(raw) if raw else None
            except READ_ERRORS as e:
                if tries_left == 0 or not transient(e):
                    raise
                time.sleep(READ_RETRY_SECONDS)

    def run(self, run_id):
        return self.request("GET", f"actions/runs/{run_id}")

    def pages(self, path, key):
        """Every item of a paged list."""
        items, page, sep = [], 1, "&" if "?" in path else "?"
        while True:
            got = self.request("GET", f"{path}{sep}per_page=100&page={page}")
            items += got[key]
            if len(got[key]) < 100 or len(items) >= got.get("total_count", 0):
                return items
            page += 1

    def failed_runs(self, workflow_path, created_since):
        """The workflow's runs whose latest attempt failed, by the time the run was created."""
        name = workflow_path.rsplit("/", 1)[1]
        created = urllib.parse.quote(f">={created_since:%Y-%m-%dT%H:%M:%SZ}")
        path = f"actions/workflows/{name}/runs?status=failure&created={created}"
        return self.pages(path, "workflow_runs")

    def jobs(self, run_id, attempt):
        return self.pages(f"actions/runs/{run_id}/attempts/{attempt}/jobs", "jobs")

    def annotations(self, job_id):
        return self.request("GET", f"check-runs/{job_id}/annotations?per_page=100")

    def rerun_failed(self, run_id):
        self.request("POST", f"actions/runs/{run_id}/rerun-failed-jobs")


def first_failed_step(job):
    return next((s["name"] for s in job.get("steps", []) if s.get("conclusion") == "failure"), None)


def mismatch_of(annotations):
    """The mismatch annotation's message, or None.

    >>> mismatch_of([{"annotation_level": "failure", "message": "CPU mismatch! Expected 'a'"}])
    "CPU mismatch! Expected 'a'"
    >>> mismatch_of([{"annotation_level": "notice", "message": "CPU mismatch! Expected 'a'"}])
    """
    for a in annotations:
        if a.get("annotation_level") == "failure" and a.get("message", "").startswith(MISMATCH):
            return a["message"]
    return None


def decide(run, jobs, annotations, max_attempts):
    """('rerun' | 'stop', reason, [(job name, mismatch message)]) for a completed attempt."""
    if run.get("path") not in WORKFLOWS:
        return "stop", f"run is of {run.get('path')}, not one of {', '.join(WORKFLOWS)}", []
    probe_step = WORKFLOWS[run["path"]]
    if run.get("status") != "completed":
        return "stop", f"run is {run.get('status')}, not completed", []
    if run.get("conclusion") != "failure":
        return "stop", f"run concluded {run.get('conclusion')}", []
    found, others = [], []
    for j in jobs:
        if j.get("conclusion") in OK_CONCLUSIONS:
            continue
        if j.get("conclusion") != "failure":
            others.append(f"{j['name']} is {j.get('conclusion')}")
            continue
        step = first_failed_step(j)
        if step != probe_step:
            others.append(f"{j['name']} failed in step '{step}'")
            continue
        msg = mismatch_of(annotations(j["id"]))
        if msg is None:
            others.append(f"{j['name']} failed the CPU check step without a CPU mismatch")
            continue
        found.append((j["name"], msg))
    if others:
        return "stop", "not only the CPU check failed: " + "; ".join(others), found
    if not found:
        return "stop", "no job failed", []
    if run["run_attempt"] >= max_attempts:
        return "stop", f"gave up: attempt {run['run_attempt']} of {max_attempts} is the cap", found
    reason = f"only the CPU check failed, attempt {run['run_attempt']} of {max_attempts}"
    return "rerun", reason, found


def parse_time(s):
    return datetime.datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)


class Retry:
    def __init__(self, api, wait_minutes, max_attempts, dry_run=False, now=None):
        self.api = api
        self.wait = datetime.timedelta(minutes=wait_minutes)
        self.max_attempts = max_attempts
        self.dry_run = dry_run
        self.now = now or datetime.datetime.now(datetime.timezone.utc)
        self.lines = []

    def log(self, line):
        print(line)
        self.lines.append(line)

    def sweep(self, max_age_hours):
        """Consider every recent failed run; the number of lists and runs that failed."""
        created_since = self.now - datetime.timedelta(days=CREATED_DAYS)
        ended_since = self.now - datetime.timedelta(hours=max_age_hours)
        errors, runs = 0, []
        # A failed request for one workflow or run must not keep the others from their reruns.
        for path in WORKFLOWS:
            try:
                runs += self.api.failed_runs(path, created_since)
            except READ_ERRORS as e:
                self.log(f"list of {path}: error: {type(e).__name__}: {e}")
                errors += 1
        recent = [r for r in runs if parse_time(r["updated_at"]) >= ended_since]
        self.log(f"{len(recent)} failed runs ended in the last {max_age_hours} h")
        for run in recent:
            if run["run_attempt"] >= self.max_attempts:
                self.log(f"run {run['id']}: at the cap, attempt {run['run_attempt']}")
                continue
            try:
                self.consider(run)
            except READ_ERRORS as e:
                self.log(f"run {run['id']}: error: {type(e).__name__}: {e}")
                errors += 1
        return errors

    def one(self, run_id, attempt=None):
        """Consider one run, and only at `attempt` when that is given."""
        run = self.api.run(run_id)
        if attempt and run["run_attempt"] != attempt:
            self.log(f"run {run_id}: at attempt {run['run_attempt']}, not {attempt}: stop")
            return "stop"
        return self.consider(run)

    def consider(self, run):
        """Rerun `run` if that is due: 'rerun', 'dry-run', 'later' or 'stop'. Never waits."""
        run_id, attempt = run["id"], run["run_attempt"]
        due = parse_time(run["updated_at"]) + self.wait
        if run["conclusion"] == "failure" and self.now < due and not self.dry_run:
            self.log(f"run {run_id}: attempt {attempt} failed, not due before {due:%H:%M} UTC")
            return "later"
        verdict, reason, found = decide(
            run, self.api.jobs(run_id, attempt), self.api.annotations, self.max_attempts
        )
        self.log(f"run {run_id}: {reason}")
        for name, msg in found:
            self.log(f"- {name}: {msg}")
        if verdict != "rerun":
            return "stop"
        if self.dry_run:
            self.log(f"dry run: no rerun; it is due at {due:%Y-%m-%d %H:%M} UTC")
            return "dry-run"
        again = self.api.run(run_id)
        if again["run_attempt"] != attempt or again["status"] != "completed":
            self.log(f"the run moved on (attempt {again['run_attempt']}, {again['status']}): stop")
            return "stop"
        self.api.rerun_failed(run_id)
        self.log(f"reran the failed jobs: attempt {attempt + 1} of {self.max_attempts}")
        return "rerun"


def summary(repo, run_id, lines):
    title = "### CPU-check retry: sweep"
    if run_id:
        title = f"### CPU-check retry: [{run_id}](https://github.com/{repo}/actions/runs/{run_id})"
    return "\n".join([title, ""] + [f"    {line}" for line in lines]) + "\n"


def main(argv):
    p = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    p.add_argument("--selftest", action="store_true")
    p.add_argument("--repo")
    p.add_argument("--run-id", type=int)
    p.add_argument("--attempt", type=int)
    p.add_argument("--wait-minutes", type=int, default=60)
    p.add_argument("--max-attempts", type=int, default=6)
    p.add_argument("--max-age-hours", type=int, default=24)
    p.add_argument("--dry-run", action="store_true")
    args = p.parse_args(argv)
    if args.selftest:
        import doctest

        failed, _ = doctest.testmod()
        result = unittest.main(argv=[sys.argv[0]], exit=False, verbosity=2, buffer=True).result
        return 1 if failed or not result.wasSuccessful() else 0
    if not args.repo:
        p.error("--repo is required")
    if args.attempt and not args.run_id:
        p.error("--attempt needs --run-id")
    if not 0 <= args.wait_minutes <= 240:
        p.error("--wait-minutes must be within 0 to 240")
    api = Api(args.repo, os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN"))
    retry = Retry(api, args.wait_minutes, args.max_attempts, args.dry_run)
    # The summary is written even when a request fails, so a broken sweep says where it broke.
    errors = 0
    try:
        if args.run_id:
            retry.one(args.run_id, args.attempt)
        else:
            errors = retry.sweep(args.max_age_hours)
    except Exception as e:
        retry.log(f"error: {type(e).__name__}: {e}")
        raise
    finally:
        path = os.environ.get("GITHUB_STEP_SUMMARY")
        if path:
            with open(path, "a") as f:
                f.write(summary(args.repo, args.run_id, retry.lines))
    return 1 if errors else 0


# The tests: shapes recorded from vecbricks/varka's runs of 5 and 10 November 2026.

ROOT = pathlib.Path(__file__).resolve().parent.parent


def probe(conclusion):
    return {"name": PROBE_STEP, "status": "completed", "conclusion": conclusion}


def step(name, conclusion):
    return {"name": name, "status": "completed", "conclusion": conclusion}


def job(job_id, name, conclusion, steps=()):
    return {"id": job_id, "name": name, "conclusion": conclusion, "steps": list(steps)}


BENCH = "Run benchmarks: *.VarkaBigintArithmeticBaselineBenchmark (JDK 25, Scala 2.13, 1 out of 1)"
ACCEL = "Measure stock, Gluten and Comet on Spark 4.2.1"
GOT_9V45 = "CPU mismatch! Expected 'AMD EPYC 7763' but got 'AMD EPYC 9V45 96-Core Processor'"
EXIT_1 = {"annotation_level": "failure", "message": "Process completed with exit code 1."}
ANNOTATIONS = {
    # Run 42794013318, attempt 3: the probe step failed on an EPYC 9V45.
    1: [
        EXIT_1,
        {"annotation_level": "failure", "message": GOT_9V45},
        {"annotation_level": "notice", "message": "Runner CPU: AMD EPYC 9V45 96-Core Processor"},
    ],
    # Run 41977272181: the CPU check passed and the benchmark itself failed.
    2: [
        EXIT_1,
        {"annotation_level": "failure", "message": "SELECT dt AS a FROM varka_day_time_interval"},
        {"annotation_level": "notice", "message": "Runner CPU: AMD EPYC 7763 64-Core Processor"},
    ],
    # Run 50555380819: the accelerator gate failed on a Xeon, a 9V74 and others.
    20: [
        EXIT_1,
        {
            "annotation_level": "failure",
            "message": "CPU mismatch! Expected 'AMD EPYC 9V45' but got 'Intel(R) Xeon(R) 6975P-C'",
        },
    ],
    # The probe's own control failing, in the same step as the CPU check.
    3: [
        EXIT_1,
        {"annotation_level": "failure", "message": "the probe's own control is 1.02 - it cannot"},
    ],
}


def cpu_failed(job_id=1):
    return job(
        job_id,
        BENCH,
        "failure",
        [
            step("Setup build environment", "success"),
            probe("failure"),
            step("Run benchmarks", "skipped"),
        ],
    )


def other_jobs():
    return [
        job(10, "Generate matrix for job splits", "success", [step("Generate matrix", "success")]),
        job(11, "Generate an TPC-DS dataset with SF=1", "success"),
        job(12, "Benchmark pair: ${{ matrix.class.name }}", "skipped"),
    ]


def run_record(
    attempt=1,
    status="completed",
    conclusion="failure",
    updated="2026-11-10T14:17:12Z",
    path=WORKFLOW_PATH,
    run_id=42794013318,
):
    return {
        "id": run_id,
        "path": path,
        "status": status,
        "conclusion": conclusion,
        "run_attempt": attempt,
        "updated_at": updated,
    }


class FakeApi:
    """GitHub's side: runs by id, with the jobs of their latest attempt. A rerun queues a run."""

    def __init__(self, *runs, jobs=None):
        self.runs = {r["id"]: r for r in runs}
        self.job_lists = jobs or {}
        self.reruns = []
        # What run() answers in place of the run, for a run that moved on since it was listed.
        self.moved = {}
        self.listed = None

    def failed_runs(self, workflow_path, created_since):
        # Copies, and every run whatever its state when a test sets `listed`: a stale list.
        runs = [r for r in self.runs.values() if r["path"] == workflow_path]
        return [dict(r) for r in runs if self.listed == "all" or r["conclusion"] == "failure"]

    def run(self, run_id):
        return dict(self.moved.get(run_id, self.runs[run_id]))

    def jobs(self, run_id, attempt):
        return self.job_lists.get(run_id, [cpu_failed()] + other_jobs())

    def annotations(self, job_id):
        return ANNOTATIONS.get(job_id, [EXIT_1])

    def rerun_failed(self, run_id):
        self.reruns.append(run_id)
        run = self.runs[run_id]
        run.update(status="queued", conclusion=None, run_attempt=run["run_attempt"] + 1)


DUE = parse_time("2026-11-10T15:17:12Z")  # an hour after run_record() completed
MINUTE = datetime.timedelta(minutes=1)


def retry(api, now=DUE, wait=60, cap=6, dry_run=False):
    return Retry(api, wait, cap, dry_run, now)


class DecideTest(unittest.TestCase):
    def test_only_the_cpu_check_failed_is_rerun(self):
        v, reason, found = decide(
            run_record(3), [cpu_failed()] + other_jobs(), FakeApi().annotations, 6
        )
        self.assertEqual(v, "rerun", reason)
        self.assertEqual(found, [(BENCH, GOT_9V45)])

    def test_a_benchmark_failure_is_never_rerun(self):
        failed = job(2, BENCH, "failure", [probe("success"), step("Run benchmarks", "failure")])
        v, reason, _ = decide(run_record(), [failed] + other_jobs(), FakeApi().annotations, 6)
        self.assertEqual(v, "stop")
        self.assertIn("failed in step 'Run benchmarks'", reason)

    def test_the_probe_control_failing_in_the_same_step_is_not_a_mismatch(self):
        v, reason, _ = decide(run_record(), [cpu_failed(3)], FakeApi().annotations, 6)
        self.assertEqual(v, "stop")
        self.assertIn("without a CPU mismatch", reason)

    def test_one_mismatch_beside_another_failure_is_not_rerun(self):
        steps = [probe("success"), step("Run benchmarks", "failure")]
        other = job(2, BENCH + " 2", "failure", steps)
        v, reason, found = decide(run_record(), [cpu_failed(), other], FakeApi().annotations, 6)
        self.assertEqual(v, "stop")
        self.assertEqual(len(found), 1)

    def test_a_cancelled_or_timed_out_job_is_not_rerun(self):
        for c in ("cancelled", "timed_out", "startup_failure"):
            v, reason, _ = decide(
                run_record(), [cpu_failed(), job(5, BENCH, c)], FakeApi().annotations, 6
            )
            self.assertEqual(v, "stop", c)
            self.assertIn(c, reason)

    def test_the_accelerator_gate_mismatch_is_rerun(self):
        # Run 50555380819 (9V45 requested): the gate failed on other CPUs, six attempts.
        failed = job(
            20,
            ACCEL,
            "failure",
            [step("Checkout Varka", "success"), step(ACCELERATOR_PROBE_STEP, "failure")],
        )
        api = FakeApi()
        run = run_record(path=ACCELERATOR_PATH)
        v, reason, found = decide(run, [failed], api.annotations, 6)
        self.assertEqual((v, [n for n, _ in found]), ("rerun", [ACCEL]), reason)

    def test_an_accelerator_a_a_failure_is_not_rerun(self):
        failed = job(
            20,
            ACCEL,
            "failure",
            [step(ACCELERATOR_PROBE_STEP, "success"), step("Summarize", "failure")],
        )
        run = run_record(path=ACCELERATOR_PATH)
        v, reason, _ = decide(run, [failed], FakeApi().annotations, 6)
        self.assertEqual(v, "stop")
        self.assertIn("failed in step 'Summarize'", reason)

    def test_an_accelerator_gate_failing_for_another_reason_is_not_rerun(self):
        # Annotations 3: the probe's own control failed, no mismatch.
        failed = job(3, ACCEL, "failure", [step(ACCELERATOR_PROBE_STEP, "failure")])
        run = run_record(path=ACCELERATOR_PATH)
        v, reason, _ = decide(run, [failed], FakeApi().annotations, 6)
        self.assertEqual(v, "stop")
        self.assertIn("without a CPU mismatch", reason)

    def test_a_failed_job_ahead_of_the_benchmark_is_not_rerun(self):
        gen = job(
            10, "Generate matrix for job splits", "failure", [step("Generate matrix", "failure")]
        )
        v, _, _ = decide(run_record(), [gen], FakeApi().annotations, 6)
        self.assertEqual(v, "stop")

    def test_the_cap_stops_and_says_so(self):
        v, reason, _ = decide(run_record(6), [cpu_failed()], FakeApi().annotations, 6)
        self.assertEqual(v, "stop")
        self.assertTrue(reason.startswith("gave up: attempt 6 of 6"), reason)

    def test_other_workflows_and_other_outcomes_are_not_rerun(self):
        a = FakeApi().annotations
        for r in (
            run_record(path=".github/workflows/build_main.yml"),
            run_record(conclusion="cancelled"),
            run_record(conclusion="success"),
            run_record(status="in_progress", conclusion=None),
            run_record(status="queued"),  # a queued rerun that still shows the old conclusion
        ):
            self.assertEqual(decide(r, [cpu_failed()], a, 6)[0], "stop", r)


class RetryTest(unittest.TestCase):
    def setUp(self):
        # The sleep is replaced so that a job which waits fails here: a wait holds a machine.
        nap = unittest.mock.patch("time.sleep", side_effect=AssertionError("the job waited"))
        nap.start()
        self.addCleanup(nap.stop)

    def test_a_failed_run_is_rerun_by_the_first_sweep_after_its_hour(self):
        api = FakeApi(run_record())
        early = retry(api, DUE - MINUTE)
        self.assertEqual((early.sweep(24), api.reruns), (0, []))
        self.assertIn("not due before 15:17 UTC", early.lines[-1])
        r = retry(api)
        self.assertEqual((r.sweep(24), api.reruns), (0, [42794013318]))
        self.assertIn("reran the failed jobs: attempt 2 of 6", r.lines)

    def test_a_run_not_due_costs_no_request_beyond_the_list(self):
        api = FakeApi(run_record())
        api.jobs = api.run = api.annotations = None  # a call of any would raise TypeError
        self.assertEqual(retry(api, DUE - MINUTE).sweep(24), 0)
        api.runs[42794013318]["run_attempt"] = 6
        self.assertEqual(retry(api).sweep(24), 0)

    def test_the_chain_goes_on_over_sweeps_and_ends_at_the_cap(self):
        # A misconfigured expected-cpu: every attempt mismatches, and takes ten minutes. Two
        # sweeps at each moment, as when a tick and the cron come together.
        api = FakeApi(run_record())
        run, now, ends = api.runs[42794013318], DUE, None
        for _ in range(60):
            if run["status"] == "queued" and ends and now >= ends:
                run.update(status="completed", conclusion="failure")
                run["updated_at"] = f"{now:%Y-%m-%dT%H:%M:%SZ}"
            before = len(api.reruns)
            retry(api, now).sweep(24)
            retry(api, now).sweep(24)
            self.assertLessEqual(len(api.reruns) - before, 1)
            if len(api.reruns) > before:
                ends = now + 10 * MINUTE
            now += 10 * MINUTE
        self.assertEqual((len(api.reruns), run["run_attempt"]), (5, 6))

    def test_a_run_that_is_queued_running_cancelled_or_passed_is_not_touched(self):
        states = [("queued", None), ("in_progress", None), ("waiting", None)]
        states += [("completed", c) for c in ("cancelled", "success", "timed_out")]
        for status, conclusion in states:
            api = FakeApi(run_record(2, status, conclusion))
            # Even when the list is wrong about it, and when it is asked for by its id.
            api.listed = "all"
            retry(api).sweep(24)
            self.assertEqual(retry(api, wait=0).one(42794013318, 2), "stop")
            self.assertEqual(api.reruns, [], (status, conclusion))

    def test_a_run_with_a_cancelled_job_is_not_rerun(self):
        jobs = {42794013318: [cpu_failed(), job(5, BENCH + " 2", "cancelled")]}
        api = FakeApi(run_record(), jobs=jobs)
        retry(api).sweep(24)
        self.assertEqual(api.reruns, [])

    def test_a_run_that_moved_on_since_it_was_listed_is_left_alone(self):
        for moved in (run_record(2, "queued", None), run_record(1, "queued", None), run_record(2)):
            api = FakeApi(run_record())
            api.moved[42794013318] = moved
            retry(api).sweep(24)
            self.assertEqual(api.reruns, [], moved)

    def test_an_old_failure_is_left_alone_by_a_sweep_and_rerun_by_hand(self):
        api = FakeApi(run_record())
        now = DUE + datetime.timedelta(hours=24)
        retry(api, now).sweep(24)
        self.assertEqual(api.reruns, [])
        self.assertEqual(retry(api, now).one(42794013318), "rerun")

    def test_one_runs_failed_request_does_not_stop_the_others(self):
        api = FakeApi(run_record(run_id=7), run_record(run_id=8, path=ACCELERATOR_PATH))
        accel = job(20, ACCEL, "failure", [step(ACCELERATOR_PROBE_STEP, "failure")])
        jobs = {8: [accel]}
        api.jobs = lambda run_id, attempt: jobs[run_id] if run_id in jobs else self.reset()
        r = retry(api)
        self.assertEqual((r.sweep(24), api.reruns), (1, [8]))
        self.assertTrue(any("run 7: error: URLError" in line for line in r.lines), r.lines)

    def test_one_workflows_failed_list_does_not_stop_the_other(self):
        api = FakeApi(run_record())
        listed = api.failed_runs
        api.failed_runs = lambda path, since: (
            listed(path, since) if path == WORKFLOW_PATH else self.reset()
        )
        self.assertEqual((retry(api).sweep(24), api.reruns), (1, [42794013318]))

    def reset(self):
        raise urllib.error.URLError("reset")

    def test_by_hand_the_wait_and_the_attempt_hold(self):
        api = FakeApi(run_record(2))
        soon = DUE - 50 * MINUTE
        self.assertEqual(retry(api, soon).one(42794013318), "later")
        self.assertEqual(retry(api, soon, wait=0).one(42794013318, 1), "stop")
        self.assertEqual(api.reruns, [])
        self.assertEqual(retry(api, soon, wait=0).one(42794013318, 2), "rerun")

    def test_dry_run_decides_before_the_hour_and_does_not_rerun(self):
        api = FakeApi(run_record())
        r = retry(api, DUE - 50 * MINUTE, dry_run=True)
        self.assertEqual(r.one(42794013318), "dry-run")
        self.assertEqual(r.sweep(24), 0)
        self.assertEqual(api.reruns, [])

    def test_lists_are_read_to_their_last_page(self):
        api, asked = Api("o/r", None), []

        def request(method, path, body=None):
            asked.append(path)
            page = int(path.rsplit("=", 1)[1])
            return {"total_count": 130, "workflow_runs": [page] * (100 if page == 1 else 30)}

        api.request = request
        self.assertEqual(len(api.failed_runs(WORKFLOW_PATH, DUE)), 130)
        self.assertEqual(len(asked), 2)
        self.assertIn("benchmark.yml/runs?status=failure&created=%3E%3D2026-11-10T15", asked[0])

    def test_only_transient_failures_are_retried(self):
        self.assertTrue(transient(urllib.error.URLError("reset")))
        for code, want in ((502, True), (429, True), (404, False), (403, False)):
            e = urllib.error.HTTPError("u", code, "m", {}, io.BytesIO())
            with e:
                self.assertEqual(transient(e), want, code)


class CouplingTest(unittest.TestCase):
    """The names this tool keys on, read from the files that define them."""

    def test_benchmark_workflow_name_and_probe_step(self):
        text = (ROOT / WORKFLOW_PATH).read_text()
        self.assertIn(f"\nname: {WORKFLOW_NAME}\n", text)
        self.assertEqual(text.count(f"- name: {PROBE_STEP}\n"), 2)

    def test_the_accelerator_workflow_names_its_gate(self):
        text = (ROOT / ACCELERATOR_PATH).read_text()
        self.assertIn(f"\nname: {ACCELERATOR_NAME}\n", text)
        self.assertEqual(text.count(f"- name: {ACCELERATOR_PROBE_STEP}\n"), 1)
        # The gate runs the script that prints the mismatch, with the expected CPU.
        self.assertIn('dev/varka_datapath.sh --require any --expected-cpu "$EXPECTED_CPU"', text)

    def test_retry_workflow_sweeps_on_ticks_whose_workflows_exist(self):
        text = (ROOT / ".github/workflows" / RETRY_WORKFLOW).read_text()
        ticks = re.search(r"\n    workflows:\n((?:      - .*\n)+)", text).group(1)
        names = [line.strip()[2:].strip('"') for line in ticks.splitlines()]
        self.assertEqual(names[:2], [WORKFLOW_NAME, ACCELERATOR_NAME])
        files = (ROOT / ".github/workflows").glob("*.yml")
        known = {n for f in files for n in re.findall(r"(?m)^name: (.*)$", f.read_text())}
        for name in names:
            self.assertTrue({name, f'"{name}"'} & known, name)

    def test_the_retry_job_is_short_and_one_sweep_runs_at_a_time(self):
        text = (ROOT / ".github/workflows" / RETRY_WORKFLOW).read_text()
        limits = [int(m) for m in re.findall(r"timeout-minutes: (\d+)", text)]
        self.assertTrue(limits and max(limits) <= 10, limits)
        # A dispatch shares no group with the sweeps, whose next tick would cancel it.
        group = re.search(r"group: >-\n((?:    .*\n)+)", text).group(1)
        self.assertIn("github.event_name == 'workflow_dispatch' && github.run_id", group)
        self.assertIn("|| 'sweep'", group)
        self.assertNotRegex(text, r"(?m)^\s*(run: )?sleep ")

    def test_datapath_prints_the_mismatch_prefix(self):
        text = (ROOT / "dev/varka_datapath.sh").read_text()
        self.assertIn(f'fail "{MISMATCH}Expected', text)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
