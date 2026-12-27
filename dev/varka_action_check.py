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

"""Check .github/actions/checkout-and-sync/action.yml and its calls in the Build.

  dev/varka_action_check.py          # run the cases
  dev/varka_action_check.py --keep   # also print the scratch directory it built

The step decides which base the Build measures a branch's change against, so a base that is
silently empty makes a scoped build run nothing while the run stays green. The cases run the
step's own `run` script, read from the action, in a small scratch repository with the two
upstreams a run fetches replaced by local fixtures, so the check needs no network:

  * Varka's master is reachable and shares history: VARKA_DIFF_BASE is the merge base;
  * it is unreachable: the step fails, after a retry, naming the URL, the ref and git's own
    error, and VARKA_DIFF_STATUS says fetch-failed (VARKA-731);
  * it is reachable but the commit shares no history with it: the step warns, falls back to
    apache/spark's merge base, and says every module runs;
  * apache/spark is unreachable too: the step fails naming that URL;
  * git merge-base itself errors (a fake git fails that one subcommand): the step fails with
    that message, rather than reading the error as a missing merge base;
  * it is a run of master: the base is the head and no fetch is tried, so an unreachable
    upstream cannot fail the run.

For the merge with Varka's master (VARKA-590): `master: latest` pins Varka's tip, also when the
commit shares no history with it; a pinned commit id measures the base against that commit
after master has moved; a commit that cannot be fetched fails the step. The merge and tree
steps run over a stub of dev/varka_ci_checkout.sh (dev/varka_ci_merge_test.sh checks that
script): what each passes it, what a run with no pin does, and the outputs and VARKA_TREE_BASE
a job is left with. In build_and_test.yml, every call of the action but the precondition job's
needs that job, has one bare checkout before its one call, and passes the pin and the tree it got
from it; no job but those named here checks out the tree without the action; the precondition job
hands both on and marks a merged run as merged. Each of these is also planted as a fault.

The exit status is the number of failed cases.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ACTION = ROOT / ".github" / "actions" / "checkout-and-sync" / "action.yml"
STEP = "Find the base the branch's change is measured against"
MERGE_STEP = "Merge Varka's master"
TREE_STEP = "Say which tree the job holds"
WORKFLOW = ROOT / ".github" / "workflows" / "build_and_test.yml"
# Jobs that check the repository out without the action: the admission job reads one script of
# the head and builds nothing.
BARE_CHECKOUT = ("admit",)
APACHE_URL = "https://github.com/apache/spark.git"
REAL_GIT = shutil.which("git")
GIT = ["git", "-c", "user.name=check", "-c", "user.email=check@example.com",
       "-c", "commit.gpgsign=false"]  # fmt: skip


def git(*args, cwd=None):
    return subprocess.run(GIT + list(args), cwd=cwd, check=True,
                          capture_output=True, text=True)  # fmt: skip


def step_script(step=STEP):
    """The `run` block of the step, dedented. The action is a composite step list, small
    enough to read by indentation rather than by a YAML dependency."""
    lines = ACTION.read_text().splitlines()
    name = "- name: " + step
    try:
        start = [l.strip() for l in lines].index(name)
    except ValueError:
        raise SystemExit(f"{ACTION}: no step named {step!r}")
    run = start
    while run < len(lines) and lines[run].strip() != "run: |":
        run += 1
    if run == len(lines):
        raise SystemExit(f"{ACTION}: the step has no 'run: |' block")
    block, indent = [], None
    for line in lines[run + 1 :]:
        if not line.strip():
            block.append("")
            continue
        width = len(line) - len(line.lstrip())
        if indent is None:
            indent = width
        if width < indent:
            break
        block.append(line[indent:])
    return "\n".join(block) + "\n"


def build_fixtures(tmp):
    """A branch at B over A1 over A, apache/spark's master at A, Varka's master at A1, and
    a repository whose master shares no history with any of them."""
    work, unrelated = tmp / "work", tmp / "unrelated"
    for repo in (work, unrelated):
        repo.mkdir()
        git("init", "-q", "-b", "master", cwd=repo)
    (work / "f.txt").write_text("A\n")
    git("add", "f.txt", cwd=work)
    git("commit", "-qm", "A", cwd=work)
    (work / "h.txt").write_text("A1\n")
    git("add", "h.txt", cwd=work)
    git("commit", "-qm", "A1", cwd=work)
    (work / "sql" / "catalyst").mkdir(parents=True)
    (work / "sql" / "catalyst" / "x.txt").write_text("B\n")
    git("checkout", "-q", "-b", "pr", cwd=work)
    git("add", ".", cwd=work)
    git("commit", "-qm", "B", cwd=work)
    (unrelated / "g.txt").write_text("C\n")
    git("add", "g.txt", cwd=unrelated)
    git("commit", "-qm", "C", cwd=unrelated)

    def bare(name, source, refspec):
        repo = tmp / name
        repo.mkdir()
        git("init", "-q", "--bare", cwd=repo)
        git("fetch", "-q", str(source), refspec, cwd=repo)
        return repo

    # Varka's master: A1. apache/spark's master: A, an ancestor of the branch's B.
    git("branch", "apache-base", "HEAD~2", cwd=work)
    varka_related = bare("varka-related.git", work, "master:master")
    apache = bare("apache.git", work, "apache-base:master")
    varka_unrelated = bare("varka-unrelated.git", unrelated, "master:master")
    return work, varka_related, varka_unrelated, apache


def fake_merge_base_error(tmp):
    """A PATH entry whose `git merge-base` fails: every other subcommand reaches the real
    git, so the step gets past its fetches and fails at the merge base."""
    bin_dir = tmp / "fake-bin"
    bin_dir.mkdir()
    shim = bin_dir / "git"
    shim.write_text(
        "#!/usr/bin/env bash\n"
        'if [ "$1" = "merge-base" ]; then\n'
        '  echo "fatal: fake merge-base error" >&2\n'
        "  exit 128\n"
        "fi\n"
        f'exec "{REAL_GIT}" "$@"\n'
    )
    shim.chmod(0o755)
    return bin_dir


def run_case(
    script, work, index, upstream, apache, path_prefix=None, event="push", ref_name=None, master=""
):
    """Run the step in a fresh clone of the branch with both upstream URLs redirected to
    local fixtures. Returns (exit status, combined output, the GITHUB_ENV entries)."""
    case = work.parent / f"case{index}"
    git("clone", "-q", "-b", "pr", str(work), str(case))
    env_file = case / "github-env"
    # A CI job's own variables (GITHUB_REF_NAME is master on a run of master) reach no case.
    env = {
        k: v
        for k, v in os.environ.items()
        if not k.startswith(("GIT_CONFIG_", "GITHUB_", "VARKA_"))
        and k not in ("APACHE_SPARK_REF", "MASTER_INPUT", "PINNED", "TREE")
    }
    if path_prefix is not None:
        env["PATH"] = str(path_prefix) + os.pathsep + env["PATH"]
    env.update(
        {
            "GITHUB_ENV": str(env_file),
            "GITHUB_OUTPUT": str(case / "github-output"),
            # The fallback fetch in the step names apache/spark's URL; the rewrite sends it to
            # the fixture. A URL the rewrite misses is refused rather than reached.
            "GIT_ALLOW_PROTOCOL": "file",
            "VARKA_UPSTREAM_URL": str(upstream),
            "GITHUB_EVENT_NAME": event,
            # git's own messages are asserted below, so they must not be translated.
            "LC_ALL": "C",
            "LANG": "C",
            "GIT_CONFIG_COUNT": "1",
            "GIT_CONFIG_KEY_0": f"url.{apache}.insteadOf",
            "GIT_CONFIG_VALUE_0": APACHE_URL,
            "MASTER_INPUT": master,
        }
    )
    if ref_name is not None:
        env["GITHUB_REF_NAME"] = ref_name
    step = case / "base-step.sh"
    step.write_text(script)
    done = subprocess.run(["bash", "-eo", "pipefail", str(step)], cwd=case, env=env,
                          capture_output=True, text=True)  # fmt: skip
    entries = {}
    if env_file.exists():
        for line in env_file.read_text().splitlines():
            key, _, value = line.partition("=")
            entries[key] = value
    outputs = case / "github-output"
    if outputs.exists():
        entries.update(line.split("=", 1) for line in outputs.read_text().splitlines())
    return done.returncode, done.stdout + done.stderr, entries


def check(name, status, output, entries, rc_zero, want_status, want_env, absent, needles, failures):
    """Report one case; want_env and absent name the GITHUB_ENV entries that must be there
    (with their values) and the ones that must not."""
    problems = []
    if rc_zero and status != 0:
        problems.append(f"exit {status}, wanted 0")
    if not rc_zero and status == 0:
        problems.append("exit 0, wanted a failure")
    if entries.get("VARKA_DIFF_STATUS") != want_status:
        problems.append(f"VARKA_DIFF_STATUS={entries.get('VARKA_DIFF_STATUS')!r}, "
                        f"wanted {want_status!r}")  # fmt: skip
    for key, value in want_env.items():
        if entries.get(key) != value:
            problems.append(f"{key}={entries.get(key)!r}, wanted {value!r}")
    for key in absent:
        if key in entries:
            problems.append(f"{key} is set, but there is no merge base to set it to")
    for needle in needles:
        if needle not in output:
            problems.append(f"output lacks {needle!r}")
    if problems:
        failures.append(name)
        print(f"FAIL {name}: " + "; ".join(problems))
        print("  --- step output ---")
        print("\n".join("  " + line for line in output.splitlines()))
    else:
        print(f"ok   {name}")


def run_step(script, cwd, env):
    """Run one step's script in `cwd` with only `env` added; its status, output, GITHUB_ENV and
    GITHUB_OUTPUT entries."""
    files = {name: cwd / name.lower() for name in ("GITHUB_ENV", "GITHUB_OUTPUT")}
    clean = {k: v for k, v in os.environ.items() if not k.startswith(("GITHUB_", "VARKA_"))}
    clean.update({k: str(v) for k, v in files.items()})
    for path in files.values():
        path.write_text("")
    clean.update(env)
    (cwd / "step.sh").write_text(script)
    done = subprocess.run(["bash", "-eo", "pipefail", "step.sh"], cwd=cwd, env=clean,
                          capture_output=True, text=True)  # fmt: skip
    written = [
        dict(line.split("=", 1) for line in path.read_text().splitlines())
        for path in files.values()
    ]
    return done.returncode, done.stdout + done.stderr, *written


def merge_cases(tmp, failures):
    """The merge and tree steps over a repository of one commit and a stub merge script."""
    repo = tmp / "steps"
    (repo / "dev").mkdir(parents=True)
    git("init", "-q", cwd=repo)
    stub = repo / "dev" / "varka_ci_checkout.sh"
    stub.write_text('#!/usr/bin/env bash\necho "stub [$1] [$2]"\n')
    stub.chmod(0o755)
    git("add", ".", cwd=repo)
    git("commit", "-qm", "head", cwd=repo)
    head = git("rev-parse", "HEAD", cwd=repo).stdout.strip()
    merge = step_script(MERGE_STEP)
    branch, master = {"VARKA_DIFF_STATUS": "merge-base"}, {"VARKA_DIFF_STATUS": "no-change"}
    for name, env, ok, needle in (
        ("latest merges the pin", dict(branch, MASTER_INPUT="latest", PINNED="p1"), True,
         "stub [p1] []"),
        ("a pinned id and the tree", dict(branch, MASTER_INPUT="p2", PINNED="p2", TREE="t"),
         True, "stub [p2] [t]"),
        ("latest without a pin fails", dict(branch, MASTER_INPUT="latest"), False, "no commit"),
        ("a run of master pins nothing", dict(master, MASTER_INPUT="latest"), True, ""),
        ("no pin, the same tree", dict(master, TREE=head), True, ""),
        ("no pin, another tree fails", dict(master, TREE="0" * 40), False, "precondition job"),
    ):  # fmt: skip
        status, output, _, _ = run_step(merge, repo, env)
        report(name, (status == 0) == ok and needle in output, f"exit {status}: {output}", failures)
    tree = step_script(TREE_STEP)
    diff = {"VARKA_DIFF_BASE": "b", "PINNED": "p"}
    for name, head_sha, merged, base in (
        ("an unmerged tree", head, "false", "b"),
        ("a merged tree", "0" * 40, "true", "p"),
    ):
        status, output, env, out = run_step(tree, repo, dict(diff, HEAD_SHA=head_sha))
        want = ({"VARKA_TREE_BASE": base}, {"tree_sha": head, "merged": merged})
        report(name, status == 0 and (env, out) == want, f"exit {status}: {env} {out}", failures)


def job_blocks(text):
    """The workflow's jobs, each name with its lines."""
    jobs, name = {}, None
    for line in text.split("\njobs:\n", 1)[1].splitlines():
        found = re.match(r"  ([A-Za-z0-9_-]+):$", line)
        if found:
            name = found.group(1)
            jobs[name] = []
        elif name:
            jobs[name].append(line)
    return {k: "\n".join(v) for k, v in jobs.items()}


def steps_of(block):
    """A job's steps, each the text from its `- ` line to the next one's."""
    found = re.search(r"^    steps:\n( +)- ", block, re.M)
    if not found:
        return []
    return re.split(rf"(?m)^{found.group(1)}- ", block[found.start() :])[1:]


def needs_precondition(block):
    needs = re.search(r"^    needs:(.*(?:\n      .*)*)", block, re.M)
    return bool(needs) and "precondition" in re.findall(r"[A-Za-z0-9_-]+", needs.group(1))


# What the precondition job must hand on, each a whole line of it.
PRECONDITION_LINES = (
    "      varka_master: ${{ steps.checkout.outputs.varka_master }}",
    "      tree_sha: ${{ steps.checkout.outputs.tree_sha }}",
    "      id: checkout",
    "        master: latest",
    "        name: varka-build-tree-"
    "${{ steps.checkout.outputs.merged == 'false' && 'head' || 'merged' }}",
)


def call_site_problems(text):
    """What would have a job of the Build test another tree than the rest, or a merged run be
    taken for the head's."""
    pin = "master: ${{ needs.precondition.outputs.varka_master }}"
    tree = "tree: ${{ needs.precondition.outputs.tree_sha }}"
    problems = []
    for job, block in job_blocks(text).items():
        steps = steps_of(block)
        calls = [i for i, s in enumerate(steps) if "uses: ./.github/actions/checkout-and-sync" in s]
        # Checkouts of this repository: one with `repository:` fetches another.
        own = [
            i for i, s in enumerate(steps) if "uses: actions/checkout@" in s
            and "repository:" not in s
        ]  # fmt: skip
        if calls and (len(own) != 1 or len(calls) != 1 or own[0] > calls[0]):
            problems.append(f"job {job} needs one bare checkout, before its one call of the action")
        if job == "precondition":
            lines = block.splitlines()
            for line in PRECONDITION_LINES:
                if line not in lines:
                    problems.append(f"the precondition job lacks the line {line.strip()!r}")
        elif calls:
            if block.count(pin) != 1 or block.count(tree) != 1:
                problems.append(f"job {job} calls the action without the pin and the tree")
            if not needs_precondition(block):
                problems.append(f"job {job} does not need the precondition job")
        elif own and job not in BARE_CHECKOUT:
            problems.append(f"job {job} checks the repository out without the action")
    return problems


def mutation_cases(text, failures):
    """Each fault planted in the workflow must be reported."""
    mark = "merged == 'false' && 'head' || 'merged'"
    inverted = "merged == 'false' && 'merged' || 'head'"
    bare = "uses: actions/checkout@v7\n    - name: Install Buf"
    for name, old, new in (
        ("a calling job without its needs",
         "  buf:\n    needs: [precondition]\n", "  buf:\n"),
        ("a second bare checkout after the action",
         "    - name: Install Buf", "    - " + bare),
        ("an empty tree_sha output",
         "tree_sha: ${{ steps.checkout.outputs.tree_sha }}", "tree_sha: ''"),
        ("a mark that calls a merged run the head's", mark, inverted),
    ):  # fmt: skip
        mutated = text.replace(old, new, 1)
        ok = mutated != text and bool(call_site_problems(mutated))
        report(f"reports {name}", ok, "not reported, or nothing to mutate", failures)


def report(name, ok, detail, failures):
    if ok:
        print(f"ok   {name}")
    else:
        failures.append(name)
        print(f"FAIL {name}: {detail}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--keep", action="store_true",
                        help="print the scratch directory instead of removing it")  # fmt: skip
    opts = parser.parse_args()

    script = step_script()
    tmp = Path(tempfile.mkdtemp(prefix="varka-action-check-"))
    try:
        work, varka_related, varka_unrelated, apache = build_fixtures(tmp)
        head = git("rev-parse", "HEAD", cwd=work).stdout.strip()
        varka_base = git("rev-parse", "master", cwd=work).stdout.strip()
        apache_base = git("rev-parse", "apache-base", cwd=work).stdout.strip()
        failures = []

        status, output, entries = run_case(script, work, 1, varka_related, apache)
        check("varka master reachable", status, output, entries, True, "merge-base",
              {"VARKA_DIFF_BASE": varka_base, "VARKA_DIFF_HEAD": head,
               "APACHE_SPARK_REF": varka_base},
              [], ["merge base with"], failures)  # fmt: skip

        missing = tmp / "no-such-upstream.git"
        status, output, entries = run_case(script, work, 2, missing, apache)
        check("varka master unreachable", status, output, entries, False, "fetch-failed",
              {}, ["VARKA_DIFF_BASE", "APACHE_SPARK_REF"],
              ["retrying", "could not fetch master from " + str(missing),
               "does not appear to be a git repository"], failures)  # fmt: skip

        status, output, entries = run_case(script, work, 3, varka_unrelated, apache)
        check("no shared history", status, output, entries, True, "no-merge-base",
              {"APACHE_SPARK_REF": apache_base}, ["VARKA_DIFF_BASE"],
              ["no merge base with", "every module runs"], failures)  # fmt: skip

        missing_apache = tmp / "no-such-apache.git"
        status, output, entries = run_case(script, work, 4, varka_unrelated, missing_apache)
        check("apache/spark unreachable", status, output, entries, False, "fetch-failed",
              {}, ["VARKA_DIFF_BASE"],
              [f"could not fetch master from {APACHE_URL}",
               "does not appear to be a git repository"], failures)  # fmt: skip

        fake = fake_merge_base_error(tmp)
        status, output, entries = run_case(script, work, 5, varka_related, apache, path_prefix=fake)
        check(
            "merge-base error",
            status,
            output,
            entries,
            False,
            "merge-base-failed",
            {},
            ["VARKA_DIFF_BASE"],
            # The Varka fixture's path pins the first merge-base's error: the apache
            # fallback's message carries the other URL, so it cannot satisfy this case.
            [f"git merge-base with {varka_related}", "fatal: fake merge-base error"],
            failures,
        )

        # A run of master must not fetch: an unreachable upstream cannot fail it.
        status, output, entries = run_case(
            script, work, 6, missing, apache, event="schedule", ref_name="master"
        )
        check("run of master", status, output, entries, True, "no-change",
              {"VARKA_DIFF_BASE": head, "VARKA_DIFF_HEAD": head, "APACHE_SPARK_REF": head},
              [], ["has no change to measure"], failures)  # fmt: skip

        status, output, entries = run_case(script, work, 7, varka_related, apache, master="latest")
        report("latest pins the tip", entries.get("varka_master") == varka_base, output, failures)

        status, output, entries = run_case(
            script, work, 8, varka_unrelated, apache, master="latest"
        )
        other = git("rev-parse", "master", cwd=tmp / "varka-unrelated.git").stdout.strip()
        report(
            "latest pins Varka's tip with no shared history",
            entries.get("varka_master") == other,
            output,
            failures,
        )

        # Master moves past the pin to a commit that shares no history: the base must still be
        # measured against the pin.
        git("fetch", "-q", str(tmp / "unrelated"), "+master:pinned-test", cwd=varka_related)
        git("branch", "moved", varka_base, cwd=varka_related)
        git("update-ref", "refs/heads/master", "refs/heads/pinned-test", cwd=varka_related)
        status, output, entries = run_case(
            script, work, 9, varka_related, apache, master=varka_base
        )
        report(
            "a pinned commit outlives master",
            status == 0 and entries.get("VARKA_DIFF_BASE") == varka_base,
            output,
            failures,
        )

        status, output, entries = run_case(script, work, 10, varka_related, apache, master="0" * 40)
        report(
            "a pin that cannot be fetched fails",
            status != 0 and entries.get("VARKA_DIFF_STATUS") == "fetch-failed",
            output,
            failures,
        )

        merge_cases(tmp, failures)
        problems = call_site_problems(WORKFLOW.read_text())
        report("the Build's calls of the action", not problems, "; ".join(problems), failures)
        mutation_cases(WORKFLOW.read_text(), failures)

        if failures:
            print(f"{len(failures)} cases failed")
            return len(failures)
        print("all cases passed")
        return 0
    finally:
        if opts.keep:
            print(f"scratch directory: {tmp}")
        else:
            shutil.rmtree(tmp)


if __name__ == "__main__":
    sys.exit(main())
