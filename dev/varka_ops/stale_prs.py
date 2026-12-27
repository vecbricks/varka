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

"""The pull requests open for more than three days, with what each waits for.

  dev/varka_ops/stale_prs.py                         read GitHub and print the report
  dev/varka_ops/stale_prs.py --input prs.json        report recorded pull requests, no network
  dev/varka_ops/stale_prs.py --now 2026-12-30T00:00  count the age from another time
  dev/varka_ops/stale_prs.py --self-test             the rules, on recorded cases

One line a pull request, the oldest first, with every reason that applies: a `Held: <text>` line
of its description; draft; conflicts with master; behind master; checks that ended red; what
dev/varka_merge_check.py says of its Build and option matrix; and, when nothing else holds a pull
request that GitHub calls clean, that it waits for a merge. With no reason at all the line asks
for a `Held:` line. It reads GitHub with `gh` and writes nothing there; the matrix check fetches
the commits it lacks into no ref of the clone. It exits 0, or 1 if a read failed: what could be
read is printed all the same.

`--input` takes a JSON list of the records that `gather` returns.
"""

import argparse
import contextlib
import datetime
import io
import json
import re
import sys
import tempfile
import time
import unittest
from pathlib import Path

DEV = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(DEV))
import varka_merge_check as merge_check
import varka_merge_pr as merge_pr

AGE = datetime.timedelta(hours=72)
# Seconds one `gh` call may take.
TIMEOUT = 60
# How often, and how far apart, GitHub is asked again while it works out whether a branch merges.
TRIES, PAUSE = 4, 3
HELD = re.compile(r"^Held:[ \t]*(\S.*?)[ \t]*$", re.MULTILINE)
NOTHING = "nothing recorded: add a Held: line"


def moment(text):
    """An ISO time; one with no offset is UTC."""
    at = datetime.datetime.fromisoformat(text)
    return at if at.tzinfo else at.replace(tzinfo=datetime.timezone.utc)


def is_stale(pr, now):
    return now - moment(pr["created_at"]) > AGE


def holds(pr):
    """Why the pull request is still open, from a record of `gather`."""
    # A `Held:` line in a comment or a fenced block of the description is an example, not a hold.
    why = ["held: " + text for text in HELD.findall(merge_check.outside_code(pr["body"]))]
    if pr["draft"]:
        why.append("draft")
    state = pr["mergeable_state"]
    if state == "dirty":
        why.append("conflicts with master")
    elif state == "behind":
        why.append("behind master")
    # A check that was run again is listed once, by its last run.
    last = {c["name"]: c for c in sorted(pr["checks"], key=lambda c: c["id"])}
    red = sorted(
        n
        for n, c in last.items()
        # The matrix's check run says what the verdict below says.
        if n != merge_check.CHECK_NAME
        and c["status"] == "completed"
        and c["conclusion"] not in merge_pr.GREEN
    )
    if red:
        why.append("failing: " + ", ".join(red))
    verdict = pr["verdict"]
    if verdict["code"] == merge_check.WAIT:
        why.append("waiting: " + verdict["line"])
    elif verdict["code"] != merge_check.PASS:
        why.append(verdict["line"])
    if state == "unknown":
        why.append("GitHub has not worked out whether it merges")
    if not why and state == "clean":
        why.append("waiting for a merge")
    return why or [NOTHING]


def judge(api, number, repo):
    """The matrix check's verdict as a record, and whether it could be read."""
    try:
        verdict = merge_check.check(api, number, repo)
    except Exception as e:  # An answer it cannot judge is this line's reason, not the report's end.
        return {"code": merge_check.ERROR, "line": f"the matrix check failed: {e}"}, False
    return {"code": verdict.code, "line": verdict.line}, True


def gather(api, now, repo, check=judge, pause=time.sleep):
    """The old pull requests as records for `holds`, and whether every read succeeded."""
    listed = api.items(f"repos/{merge_check.REPO}/pulls?state=open&per_page=100")
    records, ok = [], True
    for pr in (p for p in listed if is_stale(p, now)):
        number = pr["number"]
        record = {k: pr[k] for k in ("number", "created_at", "draft", "body")}
        record.update(mergeable_state="unknown", checks=[])
        try:
            # The list does not say whether a branch merges; one pull request does, once GitHub
            # has worked it out, which the first question starts.
            for attempt in range(TRIES):
                if attempt:
                    pause(PAUSE)
                one = api.get(f"repos/{merge_check.REPO}/pulls/{number}")
                record["mergeable_state"] = one["mergeable_state"]
                if one["mergeable_state"] != "unknown":
                    break
            path = f"repos/{merge_check.REPO}/commits/{pr['head']['sha']}/check-runs?per_page=100"
            record["checks"] = [
                {k: c[k] for k in ("id", "name", "status", "conclusion")}
                for c in api.items(path, "check_runs")
            ]
        except Exception as e:  # An answer of an odd shape too, so the others are still printed.
            why = str(e) if isinstance(e, merge_check.CheckError) else repr(e)
            record["verdict"] = {"code": merge_check.ERROR, "line": "cannot be read: " + why}
            ok = False
        else:
            record["verdict"], read = check(api, number, repo)
            ok = ok and read
        records.append(record)
    return records, ok


def report(records, now):
    old = sorted((r for r in records if is_stale(r, now)), key=lambda r: moment(r["created_at"]))
    lines = [f"== open more than {AGE.days} days: {len(old)}"]
    for r in old:
        days = (now - moment(r["created_at"])).days
        lines.append(f"#{r['number']} {days}d  " + "; ".join(holds(r)))
    return "\n".join(lines)


def main(argv, api=None, check=judge):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--input", help="recorded records, in place of GitHub")
    parser.add_argument("--now", type=moment)
    parser.add_argument("--repo", default=str(DEV.parent), help="the clone the matrix check uses")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args(argv)
    if args.self_test:
        return self_test()
    now = args.now or datetime.datetime.now(datetime.timezone.utc)
    ok = True
    if args.input:
        records = json.loads(Path(args.input).read_text(encoding="utf-8"))
    else:
        try:
            records, ok = gather(api or merge_check.GitHub(TIMEOUT), now, args.repo, check)
        except merge_check.CheckError as e:
            print(f"stale_prs.py: error: {e}", file=sys.stderr)
            return 1
    print(report(records, now))
    return 0 if ok else 1


# The self-test.

NOW = moment("2026-12-30T12:00:00Z")
FOUR_DAYS, TWO_DAYS = "2026-12-26T09:53:44Z", "2026-12-28T10:00:36Z"
PASSED = {"code": merge_check.PASS, "line": "Varka-Matrix: none"}
# The two checks of a pull request, as GitHub listed those of #2371 on 26 December 2026.
WAITER = {
    "id": 160529589753,
    "name": "Wait for the fork's Build run",
    "status": "completed",
    "conclusion": "success",
}
BUILD = {"id": 160529897674, "name": "Build", "status": "completed", "conclusion": "success"}


def recorded(number=2377, created=FOUR_DAYS, **more):
    """A record of `gather`."""
    record = {
        "number": number,
        "created_at": created,
        "draft": False,
        "body": "Why.\r\n",
        "mergeable_state": "clean",
        "checks": [WAITER, BUILD],
        "verdict": PASSED,
    }
    return {**record, **more}


class FakeGitHub:
    """The list of pull requests, one pull request's state and its checks."""

    def __init__(self, pulls, states=None, broken=""):
        self.pulls, self.states, self.broken = pulls, states or {}, broken
        self.asked = []

    def get(self, path):
        self.asked.append(path)
        if self.broken and self.broken in path:
            raise merge_check.CheckError(f"gh api {path}: HTTP 502")
        said = self.states.get(int(path.rsplit("/", 1)[1]), ["clean"])
        return {"mergeable_state": said.pop(0) if len(said) > 1 else said[0]}

    def items(self, path, key=None):
        self.asked.append(path)
        if self.broken and self.broken in path:
            raise merge_check.CheckError(f"gh api {path}: HTTP 502")
        if key == "check_runs":
            return [{**c, "html_url": "u"} for c in (WAITER, BUILD)]
        return self.pulls


def listed(number, created):
    """An element of the list of open pull requests, the fields read."""
    head = {"sha": f"{number:040x}"}
    return {"number": number, "created_at": created, "draft": False, "body": None, "head": head}


class Tests(unittest.TestCase):
    def test_done_when_only_the_old_one_is_listed_with_its_held_text(self):
        held = "Why.\r\n\r\nHeld: waits for the owner's answer on 1.2 item 3\r\n"
        out = report([recorded(2378, TWO_DAYS), recorded(2314, FOUR_DAYS, body=held)], NOW)
        self.assertEqual(
            out,
            "== open more than 3 days: 1\n#2314 4d  held: waits for the owner's answer on"
            " 1.2 item 3",
        )

    def test_the_age(self):
        for created, listed_ in (
            ("2026-12-27T12:00:00Z", False),
            ("2026-12-27T11:59:59Z", True),
        ):
            with self.subTest(created):
                self.assertEqual("#2377" in report([recorded(created=created)], NOW), listed_)
        both = [recorded(2, FOUR_DAYS), recorded(1, "2026-12-21T00:00:00Z")]
        self.assertEqual(
            [x.split()[:2] for x in report(both, NOW).split("\n")[1:]],
            [["#1", "9d"], ["#2", "4d"]],
        )
        self.assertEqual(report([], NOW), "== open more than 3 days: 0")

    def test_the_reasons(self):
        refused = {"code": merge_check.REFUSE, "line": "the diff needs a full matrix: saw no run"}
        waiting = {"code": merge_check.WAIT, "line": "saw running run/1"}
        rerun = {**BUILD, "id": BUILD["id"] + 1}
        failed = {**BUILD, "conclusion": "failure"}
        for said, more in (
            (["waiting for a merge"], {}),
            (["draft", "conflicts with master"], {"draft": True, "mergeable_state": "dirty"}),
            (["behind master"], {"mergeable_state": "behind"}),
            (["failing: Build"], {"mergeable_state": "unstable", "checks": [WAITER, failed]}),
            (["waiting for a merge"], {"checks": [rerun, failed]}),  # the rerun passed
            ([refused["line"]], {"verdict": refused}),
            (
                [refused["line"]],  # the check run is not named beside its own verdict
                {"verdict": refused, "checks": [{**failed, "name": merge_check.CHECK_NAME}]},
            ),
            (["waiting: saw running run/1"], {"verdict": waiting, "mergeable_state": "unstable"}),
            (["GitHub has not worked out whether it merges"], {"mergeable_state": "unknown"}),
            ([NOTHING], {"mergeable_state": "blocked"}),
            (["held: a", "held: b", "draft"], {"body": "Held: a\nHeld: b", "draft": True}),
            (["waiting for a merge"], {"body": "```\nHeld: a\n```\n<!--\nHeld: b\n-->"}),
            (["waiting for a merge"], {"body": "Write a `Held:` line.\nHeld:\n"}),
        ):
            with self.subTest(said=said, more=more):
                self.assertEqual(holds(recorded(**more)), said)

    def test_gather_reads_the_old_ones_alone(self):
        def check(api, number, repo):
            judged.append(number)
            return PASSED, True

        judged, pauses = [], []
        hub = FakeGitHub(
            [listed(2378, TWO_DAYS), listed(2377, FOUR_DAYS)], {2377: ["unknown", "dirty"]}
        )
        records, ok = gather(hub, NOW, ".", check, pauses.append)
        self.assertTrue(ok)
        self.assertEqual((judged, pauses), ([2377], [PAUSE]))
        self.assertFalse([p for p in hub.asked if "2378" in p or f"{2378:040x}" in p])
        self.assertEqual(records, [recorded(body=None, mergeable_state="dirty")])
        self.assertEqual(report(records, NOW).split("\n")[1], "#2377 4d  conflicts with master")
        # A state that stays unknown is asked a few times and then said, not passed over.
        hub = FakeGitHub([listed(2377, FOUR_DAYS)], {2377: ["unknown"]})
        records, ok = gather(hub, NOW, ".", check, pauses.append)
        self.assertEqual(sum(p.endswith("/pulls/2377") for p in hub.asked), TRIES)
        self.assertEqual(holds(records[0]), ["GitHub has not worked out whether it merges"])

    def test_a_failed_read(self):
        def check(api, number, repo):
            return PASSED, True

        def run(hub, *more):
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                return main(["--now", NOW.isoformat(), *more], hub, check), out.getvalue()

        pulls = [listed(2377, FOUR_DAYS), listed(2376, FOUR_DAYS)]
        code, out = run(FakeGitHub(pulls))
        self.assertEqual((code, out.count("waiting for a merge")), (0, 2), out)
        code, out = run(FakeGitHub(pulls, broken="state=open"))
        self.assertEqual(code, 1)
        self.assertIn("HTTP 502", out)
        # One pull request that cannot be read leaves the rest of the report.
        code, out = run(FakeGitHub(pulls, broken="pulls/2377"))
        self.assertEqual(code, 1)
        self.assertIn("HTTP 502", out.split("\n")[1])
        self.assertIn("#2376 4d  waiting for a merge", out)

        # So does an answer that is no JSON, which is not a CheckError.
        class Odd(FakeGitHub):
            def get(self, path):
                return json.loads("") if path.endswith("/pulls/2377") else super().get(path)

        code, out = run(Odd(pulls))
        self.assertEqual(code, 1)
        self.assertIn("cannot be read: JSONDecodeError", out.split("\n")[1])
        self.assertIn("#2376 4d  waiting for a merge", out)

    def test_a_matrix_check_that_fails_is_the_reason(self):
        class Broken(FakeGitHub):
            def get(self, path):
                raise merge_check.CheckError("gh api: HTTP 500")

        verdict, read = judge(Broken([]), 7, ".")
        self.assertFalse(read)
        self.assertEqual(
            holds(recorded(verdict=verdict)), ["the matrix check failed: gh api: HTTP 500"]
        )

    def test_recorded_records_are_read_from_a_file(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d, "prs.json")
            path.write_text(json.dumps([recorded()]), encoding="utf-8")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = main(["--input", str(path), "--now", NOW.isoformat()])
        self.assertEqual(
            (code, out.getvalue().split("\n")[1]), (0, "#2377 4d  waiting for a merge")
        )

    def test_the_tool_is_still_called(self):
        def calls(path, command):
            lines = (DEV.parent / path).read_text(encoding="utf-8").split("\n")
            return [x for x in lines if command in x and not x.lstrip().startswith("#")]

        self.assertTrue(calls("dev/varka_ops/ops-status.sh", 'python3 "$OPS_DIR/stale_prs.py"'))
        self.assertTrue(
            calls(".github/workflows/build_and_test.yml", "dev/varka_ops/stale_prs.py --self-test")
        )


def self_test():
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Tests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
