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

#
# Is a width-audit census line reproducible at one state, and does a census say which state it
# was taken under? VARKA-732: a shape's refusal lines depend on the batches and the JVM layout
# C2 compiles the shape in, so the census cannot be compared across treatments. This runs the
# two treatments - the defaults, and forced probes at the ragged phase alone - in both orders,
# and checks that:
#
#   * every census carries the `state` block (the forced probes' phases and the shard count);
#   * the same treatment in the other order gives the same widths at the same state;
#   * every shape's `not supported` lines are in the census's canonical (sorted) order;
#   * the two treatments record different states, and their difference is printed as a labelled
#     state difference rather than compared as a regression.
#
# It runs the width-audit suite four times with VARKA_AUDIT_REGEN=true and restores the tracked
# census after each run, so the working tree is unchanged at the end. `[sbt]`: on the laptop it
# takes about half an hour.
#
#   dev/varka_width_audit_state_check.sh
#   dev/varka_width_audit_state_check.sh --help
#
# Exit 0 when every check holds, 1 on a finding, 2 on a usage error.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
OUT="$ROOT/target/varka-width-audit-state"
CENSUS="sql/varka/width_audit.json"
A="defaults"
B="ragged"

usage() {
  printf '%s\n' \
    "usage: dev/varka_width_audit_state_check.sh" \
    "" \
    "Run the width audit's census under the default treatment and the ragged one, in both" \
    "orders, and check that one state's census is reproducible while the two states are" \
    "labelled rather than compared. Needs the laptop (the census host) and about half an hour." \
    "" \
    "  --help   print this text and exit"
}

if [ "${1:-}" = "--help" ] || [ "${1:-}" = "-h" ]; then
  usage
  exit 0
fi
if [ $# -ne 0 ]; then
  usage >&2
  exit 2
fi

cd "$ROOT"
mkdir -p "$OUT"
# Keep the census's bytes as they are: the runs below overwrite it, and `git restore` would
# discard a developer's unstaged work rather than put back what was there.
cp "$CENSUS" "$OUT/original.json"

# The census is a property of the host it was taken on, so two treatments compared on another
# CPU say nothing about the committed file: refuse to run off the census host.
committed_cpu=$(git show HEAD:sql/varka/width_audit.json |
  python3 -I -c 'import json, sys; print(json.load(sys.stdin)["host"]["cpu"])')
local_cpu=$(awk -F: '/^model name/ { sub(/^[ \t]+/, "", $2); print $2; exit }' /proc/cpuinfo)
if [ "$committed_cpu" != "$local_cpu" ]; then
  echo "varka-width-audit-state: the committed census is $committed_cpu's and this is" \
    "$local_cpu; run the check on the census host" >&2
  exit 1
fi

restore() {
  cp "$OUT/original.json" "$CENSUS"
}

# Run one regeneration under the treatment named by the second argument and keep its census:
# `defaults` sets no properties, `ragged` asks the suite to run forced probes ragged.
run_treatment() {
  local name=$1 phases=$2
  local opts=""
  if [ "$phases" = "ragged" ]; then
    opts="-Dvarka.widthAudit.forcedPhases=ragged"
  fi
  echo "varka-width-audit-state: running the $phases treatment"
  if ! VARKA_AUDIT_REGEN=true JDK_JAVA_OPTIONS="$opts" \
      build/sbt -batch 'catalyst/testOnly *VarkaWidthAuditSuite'; then
    restore
    echo "varka-width-audit-state: the $phases run failed" >&2
    exit 1
  fi
  cp "$CENSUS" "$OUT/$name.json"
  restore
}

trap restore EXIT

# Both orders: the defaults then ragged, then ragged then the defaults.
run_treatment "a1-$A" both
run_treatment "b1-$B" ragged
run_treatment "b2-$B" ragged
run_treatment "a2-$A" both

python3 -I - "$OUT" <<'PY'
import json
import os
import sys

out = sys.argv[1]


def load(name):
    with open(os.path.join(out, name + ".json"), encoding="utf-8") as f:
        return json.load(f)


a1, a2 = load("a1-defaults"), load("a2-defaults")
b1, b2 = load("b1-ragged"), load("b2-ragged")
docs = {"a1": a1, "a2": a2, "b1": b1, "b2": b2}
findings = []

for name, doc in docs.items():
    state = doc.get("state")
    if not isinstance(state, dict):
        findings.append("%s: the census has no state block" % name)
    elif state.get("phases") not in ("both", "ragged") or not isinstance(
            state.get("shards"), int):
        findings.append("%s: the state block does not name the phases and shards: %r"
                        % (name, state))

for name, doc in docs.items():
    for bits, shapes in doc.get("widths", {}).items():
        for shape, lines in shapes.items():
            refusals = [ln for ln in lines if ln.startswith("not supported")]
            if refusals != sorted(refusals):
                findings.append("%s: %s bits, %s: the refusal lines are not sorted"
                                % (name, bits, shape))


def state(doc):
    return doc.get("state")


if state(a1) != state(a2):
    findings.append("the defaults treatment recorded two states: %r and %r"
                    % (state(a1), state(a2)))
elif a1.get("widths") != a2.get("widths"):
    findings.append("the defaults treatment's widths differ between the two orders")
if state(b1) != state(b2):
    findings.append("the ragged treatment recorded two states: %r and %r"
                    % (state(b1), state(b2)))
elif b1.get("widths") != b2.get("widths"):
    findings.append("the ragged treatment's widths differ between the two orders")
if state(a1) == state(b1):
    findings.append("the two treatments recorded one state, %r, so the difference between "
                    "them is not labelled" % (state(a1),))

# The two treatments differ; report the moved shapes as a labelled state difference, not a
# failure. These are the lines VARKA-732 is about.
moved = []
for bits, shapes in a1.get("widths", {}).items():
    other = b1.get("widths", {}).get(bits, {})
    for shape in sorted(set(shapes) | set(other)):
        was, now = shapes.get(shape), other.get(shape)
        if was != now:
            moved.append((bits, shape, was, now))

print("varka-width-audit-state: state of the defaults run: %r" % (state(a1),))
print("varka-width-audit-state: state of the ragged run:   %r" % (state(b1),))
print("varka-width-audit-state: %d shape/width verdict(s) move between the two states; they "
      "are labelled by the state block, not compared:" % len(moved))
for bits, shape, was, now in moved:
    print("  %s bits, %s:" % (bits, shape))
    print("    defaults: %r" % (was,))
    print("    ragged:   %r" % (now,))

if findings:
    print("varka-width-audit-state: FAILED")
    for finding in findings:
        print("  " + finding)
    sys.exit(1)
print("varka-width-audit-state: passed")
PY
