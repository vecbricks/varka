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
# pre-pr-slot.sh <worktree> [pre-pr.sh args]: run pre-pr.sh as soon as a slot is free. A slot is
# free while fewer than PRE_PR_SLOTS pre-pr.sh runs are going, no exclusive gate is waiting or
# running, and at least PRE_PR_MIN_GB of memory is available; the 20 Nov OOM came at about 14
# JVMs, and one run's arm sweep at -j 2 holds about 4. Each waiter wakes at a random offset so two
# do not take the last slot at once.
# Two gates run at once (PRE_PR_SLOTS=2): a trial on 23 Nov 2026, 601's gate beside 612's, had
# no width-audit probe timeout, the sweep runs only the configurations a branch is likely to
# break, and pre-pr.sh gives every regen's audit probes PRE_PR_WIDTH_AUDIT_TIMEOUT (2400) s, not
# the suite's 600 s, which ran out beside another gate. Inside a gate the arm sweep runs at
# -j PRE_PR_J (5, for 24 cores).
set -u
. "$(dirname "$0")/common.sh"
SLOTS=${PRE_PR_SLOTS:-2}; MIN_GB=${PRE_PR_MIN_GB:-20}; J=${PRE_PR_J:-5}
[ $# -ge 1 ] || { echo "usage: pre-pr-slot.sh <worktree> [pre-pr.sh args]"; exit 2; }
w=$(ops_worktree "$1"); shift; n=$(basename "$w")
# this script, and the pre-pr.sh it runs, as the gated worktree holds them
ops_own_copy "$w" "$0"; ops_own_copy "$w" "$OPS_DIR/pre-pr.sh"
# one gate per worktree: a second waiter for the same worktree exits at once (22 Nov: 617 was
# queued twice)
exec 9>"$OPS/locks/pre-pr-$n.lock"
flock -n 9 || { echo "pre-pr-slot: a gate for $n is already queued or running"; exit 3; }
# PRE_PR_EXCLUSIVE=1: run alone (a regen with the width audit times out beside other gates,
# 22 Nov): raise a marker at once so no other waiter starts, wait for zero runs, and drop the
# marker on exit.
X=$OPS/locks/pre-pr-exclusive
if [ "${PRE_PR_EXCLUSIVE:-0}" = 1 ]; then
  echo "$n" > "$X"; trap 'rm -f "$X"' EXIT
  while [ "$(ops_running pre-pr.sh)" -gt 0 ]; do sleep 15; done
  "$OPS_DIR/pre-pr.sh" "$w" -j 4 "$@"; exit $?
fi
# A light full gate starts at once beside a heavy one instead of waiting for the slot; an
# exclusive gate still holds it back. A light gate (23 Nov 2026) is a branch that changes no input
# of the generated files and no test suite, so it runs only extra-gate and the push check.
# Committed benchmark results are no input of the generated files (ops_regen_inputs), so a
# results-only branch is light too. A smoke test (28 Nov 2026) takes no slot either, being one sbt
# session with no regen and no sweep, but it starts only once PRE_PR_MIN_GB of memory is free,
# since several agents may start one each beside a full gate's sweep.
full=0
[ "${PRE_PR_FULL:-0}" = 1 ] || [ "${PRE_PR_SWEEP:-}" = all ] && full=1
for a in "$@"; do [ "$a" = --full ] && full=1; done
base=$(git -C "$w" merge-base HEAD origin/master 2>/dev/null)
heavy=$(ops_regen_inputs "$w"
  git -C "$w" diff --name-only --no-renames "$base" HEAD 2>/dev/null \
    | grep -E 'Suite\.(scala|java)$')
if [ $full = 0 ]; then
  while [ -e "$X" ] || [ "$(free -g | awk '/^Mem:/{print $7}')" -lt "$MIN_GB" ]; do
    sleep $((20 + RANDOM % 20))
  done
  echo "pre-pr-slot: $n is a smoke test; starting"
  exec "$OPS_DIR/pre-pr.sh" "$w" -j "$J" "$@"
fi
if [ -n "$base" ] && [ -z "$heavy" ] && [ ! -e "$X" ]; then
  echo "pre-pr-slot: $n is a light gate (no regen, no sweep); starting at once"
  exec "$OPS_DIR/pre-pr.sh" "$w" -j "$J" "$@"
fi
sleep $((RANDOM % 20))
while :; do
  running=$(ops_running pre-pr.sh)
  avail=$(free -g | awk '/^Mem:/{print $7}')
  [ ! -e "$X" ] && [ "$running" -lt "$SLOTS" ] && [ "$avail" -ge "$MIN_GB" ] && break
  sleep $((20 + RANDOM % 20))
done
exec "$OPS_DIR/pre-pr.sh" "$w" -j "$J" "$@"
