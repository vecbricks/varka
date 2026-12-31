#!/usr/bin/env bash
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
# Regenerate the generated files a merge owes (VARKA-546), in the documented order.
#
#   dev/varka_regen_generated.sh            # the files the current or last merge owes
#   dev/varka_regen_generated.sh --all      # every generated file
#   dev/varka_regen_generated.sh --all --full  # ... and the JVM steps even when nothing changed
#   dev/varka_regen_generated.sh [--all] --dry-run  # print the steps and run nothing
#
# dev/varka_generated_merge.py, the merge driver, appends each file whose merge it could not
# compute in full to $(git rev-parse --git-path varka-regen-owed), tagged with the merge; its
# --owed mode lists the entries of the merge in progress or committed, and of a squash merge,
# cherry-pick, revert or rebase uncommitted or stopped, never an aborted one's (the comment
# above its owed_live says how, and what it cannot see). This script turns those files
# into steps and runs them in the order the files read each other: types.tsv, fuzz/types.tsv,
# casts_fused.tsv, nanos_admission.tsv (its lines from the census's --asked, its answers from
# its suite) and casts_suites.tsv (whose suites read casts_fused.tsv), then coverage.json and
# the docs
# blocks or the two-lane census where owed, the width audit (it reads coverage.json), the bytes
# file (likewise), coverage again after an audit that ran (the docs read the width audit, and
# nothing else of coverage's reads the other two), and last the census, which reads them all,
# rewrites the docs' support table and costs a second; a merge that owed that block alone owes
# the census, never docs/sql-varka.md, and so no coverage run (the driver's block_debt). The JVM
# steps run in one sbt call,
# under the heavy slot's lock, VARKA_HEAVY_LOCK or else ~/proj/.varka-locks/heavy.lock (made if
# missing), with SPARK_LOCAL_IP=127.0.0.1. On a CPU that is not the width audit's host the audit
# is skipped and left owed, since its census is that CPU's (VarkaWidthAuditSuite), and the rest
# runs, still owed if a merge owed it; VARKA_CPUINFO names another cpuinfo file for the
# self-test. The owed list is cleared only after every step passed.
#
# With --all the JVM steps are skipped when nothing they read changed (VARKA-626): a branch whose
# changes against its merge base with origin/master are all to documents, plans, results,
# benchmarks and the like and to no generated file, on the JDK the committed width audit was
# written on, would regenerate what it holds. dev/varka_regen_inputs.py decides, and
# names the reason either way (VARKA_REGEN_BASE names another base than origin/master, for a
# test); --full runs the steps whatever it says. A skipped run still checks
# the census and writes the push check's marker below.
set -euo pipefail

top="$(git rev-parse --show-toplevel)"
cd "$top"
all=0; dry=0; full=0
for arg in "$@"; do
  case "$arg" in
    --all) all=1 ;;
    --full) full=1 ;;
    --dry-run) dry=1 ;;
    *) echo "usage: dev/varka_regen_generated.sh [--all [--full]] [--dry-run]" >&2; exit 2 ;;
  esac
done

if [ $all = 1 ]; then
  # The driver's list of generated files, shared with the pull-request size check (VARKA-554).
  files="$(python3 dev/varka_generated_merge.py --list | tr '\n' ' ')"
else
  files="$(python3 dev/varka_generated_merge.py --owed | tr '\n' ' ')"
fi

want() { case " $files " in *" $1 "*) return 0 ;; *) return 1 ;; esac; }

# Nothing the JVM steps read changed: they would write what the files already hold (VARKA-626).
skip=0
if [ $all = 1 ] && [ $full = 0 ]; then
  inputs_args=(${VARKA_REGEN_BASE:+--base "$VARKA_REGEN_BASE"})
  if why="$(python3 dev/varka_regen_inputs.py "${inputs_args[@]}" $files)"; then
    skip=1; echo "varka regen: skipping the JVM steps: $why (--full runs them)"
  else
    echo "varka regen: running the JVM steps: $why"
  fi
fi

steps=()
envs=(SPARK_LOCAL_IP=127.0.0.1)
want sql/varka/types.tsv && {
  envs+=(VARKA_TYPES_REGEN=true); steps+=("catalyst/testOnly *VarkaTypesSuite"); }
want sql/varka/fuzz/types.tsv && {
  envs+=(VARKA_FUZZ_TYPES_REGEN=true); steps+=("catalyst/testOnly *VarkaFuzzTypesSuite"); }
want sql/varka/plans/m9/casts_fused.tsv && {
  envs+=(VARKA_CASTS_REGEN=true); steps+=("catalyst/testOnly *VarkaCastMatrixSuite"); }
want sql/varka/plans/m9/nanos_admission.tsv && {
  envs+=(VARKA_NANOS_ADMISSION_REGEN=true)
  steps+=("catalyst/testOnly *VarkaNanosAdmissionSuite"); }
want sql/varka/plans/m9/casts_suites.tsv && {
  envs+=(VARKA_SUITES_REGEN=true)
  steps+=("sql/testOnly *VarkaCastWithAnsiOffSuite *VarkaCastWithAnsiOnSuite *VarkaTryCastSuite"); }
audit=0; bytes=0
want sql/varka/width_audit.json && audit=1
want sql/varka/emitted_bytes.json && bytes=1
# The width audit is that host's census (VarkaWidthAuditSuite), so on any other CPU it is
# skipped and stays owed; the rest runs. The CPU's name is read as the suite reads it: the
# first "model name" line, after its first colon, trimmed.
audit_skipped=0
if [ $audit = 1 ]; then
  read_host='import json; print(json.load(open("sql/varka/width_audit.json"))["host"]["cpu"])'
  host="$(python3 -c "$read_host")"
  line="$(grep -m1 '^model name' "${VARKA_CPUINFO:-/proc/cpuinfo}" 2>/dev/null || true)"
  cpu="${line#*:}"
  cpu="${cpu#"${cpu%%[![:space:]]*}"}"
  cpu="${cpu%"${cpu##*[![:space:]]}"}"
  if [ -z "$line" ] || [ "$host" != "$cpu" ]; then
    echo "varka regen: skipping width_audit.json, owed on its host: it is $host's census" \
      "and this is ${cpu:-another CPU}; run dev/varka_regen_generated.sh there" >&2
    audit=0; audit_skipped=1
  fi
fi
# Coverage runs first where it is owed, since the width audit and the bytes suite read
# coverage.json, and again after a width audit that ran, since the docs blocks it writes read
# the audit. Nothing the coverage suite writes reads emitted_bytes.json, so the bytes file alone
# owes no coverage run, and a skipped audit owes none either.
# The two-lane census (VARKA-612-refused.txt) is the coverage suite's too, rendered whole.
coverage=0
if want sql/varka/coverage.json || want docs/sql-varka.md \
  || want sql/varka/plans/m8/results/VARKA-612-refused.txt; then coverage=1; fi
if [ $coverage = 1 ] || [ $audit = 1 ]; then envs+=(VARKA_COVERAGE_REGEN=true); fi
if [ $coverage = 1 ]; then steps+=("catalyst/testOnly *VarkaCoverageSuite"); fi
if [ $audit = 1 ]; then
  envs+=(VARKA_AUDIT_REGEN=true); steps+=("catalyst/testOnly *VarkaWidthAuditSuite"); fi
if [ $bytes = 1 ]; then
  envs+=(VARKA_BYTES_REGEN=true); steps+=("catalyst/testOnly *VarkaEmittedBytesSuite"); fi
if [ $audit = 1 ]; then steps+=("catalyst/testOnly *VarkaCoverageSuite"); fi

if [ $skip = 1 ]; then steps=(); fi
if [ ${#steps[@]} -eq 0 ]; then
  echo "varka regen: no JVM regeneration owed"
else
  echo "varka regen: env ${envs[*]} build/sbt$(printf " '%s'" "${steps[@]}")"
fi
echo "varka regen: python3 dev/varka_census.py"
[ $dry = 1 ] && exit 0

# The admission table's lines are the census's and its answers the suite's: the lines first,
# so that the suite answers every entry the census asks, and a line that waits for its answer
# owes the suite even where the other JVM steps are skipped.
if want sql/varka/plans/m9/nanos_admission.tsv; then
  python3 dev/varka_census.py --asked
  if [ ${#steps[@]} -eq 0 ] && grep -q -P '\t\?\t' sql/varka/plans/m9/nanos_admission.tsv; then
    steps+=("catalyst/testOnly *VarkaNanosAdmissionSuite")
  fi
fi
if [ ${#steps[@]} -gt 0 ]; then
  # flock creates the lock file; its directory is created here, so the JVM steps never run
  # outside the heavy slot.
  lock="${VARKA_HEAVY_LOCK:-$HOME/proj/.varka-locks/heavy.lock}"
  mkdir -p "$(dirname "$lock")"
  env "${envs[@]}" flock "$lock" build/sbt "${steps[@]}"
fi
python3 dev/varka_census.py > /dev/null
python3 dev/varka_census.py --check
if [ $audit_skipped = 1 ]; then
  python3 dev/varka_generated_merge.py --check --no-audit
  # The list keeps the width audit only if a merge owed it: --all on another CPU skips an
  # audit that may never have been owed.
  if [ -n "$(python3 dev/varka_generated_merge.py --owed --keep sql/varka/width_audit.json)" ]
  then
    echo "varka regen: done but for width_audit.json, still owed on its host;" \
      "review git diff and commit the regenerated files"
  else
    echo "varka regen: done; the width audit, not owed, was skipped on this CPU;" \
      "review git diff and commit the regenerated files"
  fi
else
  python3 dev/varka_generated_merge.py --check
  rm -f "$(git rev-parse --git-path varka-regen-owed)"
  echo "varka regen: done; review git diff and commit the regenerated files"
fi
# Last, so that only a run whose every step passed writes it: each generated file's blob as the
# run left it, which pays the branch's change to that file wherever the blob is committed, in any
# worktree (dev/varka_push_check.py's unregenerated); a width audit skipped on this CPU is not
# listed. Under a lock of its own (the script takes the heavy slot's lock itself around sbt, so
# no caller may wrap it in that one) the run appends, drops duplicate lines but the last, and
# keeps the last 5000, through a temporary file in the shared git dir.
if [ $all = 1 ]; then
  marker="$(git rev-parse --path-format=absolute --git-common-dir)/varka-regen-all"
  (
    flock 9
    tmp="$(mktemp "$marker.XXXXXX")"
    {
      cat "$marker" 2>/dev/null || true
      for f in $files; do
        if [ $audit_skipped = 1 ] && [ "$f" = sql/varka/width_audit.json ]; then continue; fi
        if [ -f "$f" ]; then echo "$(git hash-object "$f") $f"; fi
      done
    } | tac | awk '!seen[$0]++' | tac | tail -n 5000 > "$tmp"
    mv "$tmp" "$marker"
  ) 9> "$marker.lock"
  echo "varka regen: marked the generated files as written; committed unchanged, they pass" \
    "the push check's R3"
fi
