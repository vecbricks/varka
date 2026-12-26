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
# Sourced by every script in dev/varka_ops: the configuration they share (README.md lists it).
# With VARKA_OPS_HOME=~/varka-ops and the fork's remote named `fork`, the defaults reproduce the
# paths the scripts had in the owner's ~/varka-ops, where they grew (22-23 November 2026).
# shellcheck disable=SC2034  # the scripts that source this file read these variables
OPS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
OPS=${VARKA_OPS_HOME:-$HOME/.varka-ops}
mkdir -p "$OPS"/logs "$OPS"/stamps "$OPS"/reviews "$OPS"/locks "$OPS"/pids "$OPS"/matrix-comments
# The worktrees sit beside the main checkout unless VARKA_WORKTREES says otherwise.
if [ -z "${VARKA_WORKTREES:-}" ]; then
  _common=$(git -C "$OPS_DIR" rev-parse --path-format=absolute --git-common-dir 2>/dev/null \
    || git rev-parse --path-format=absolute --git-common-dir 2>/dev/null)
  VARKA_WORKTREES=$(dirname "$(dirname "${_common:-.}")")
fi
REPO=${VARKA_REPO:-vecbricks/varka}
FORK_REMOTE=${VARKA_FORK_REMOTE:-fork}
VENV=${VARKA_VENV:-$HOME/.venv-ruff}
TRAILER=${VARKA_TRAILER:-Generated-by: Claude Code (Claude Opus 5.5)}

# ops_worktree <dir|name>: an existing directory as an absolute path, else <name> under
# VARKA_WORKTREES. Prints the path; the caller checks it exists.
ops_worktree() {
  local w=$1
  [ -d "$w" ] || w=$VARKA_WORKTREES/$1
  (cd "$w" 2>/dev/null && pwd) || echo "$w"
}

# ops_own_copy <worktree> <script>: exit 2 unless the running copy of dev/varka_ops (the
# directory of <script> and of this file) holds the same files as the gated worktree's own. On
# 28 November 2026 a builder ran the main checkout's pre-pr.sh, 56 commits behind its worktree,
# and got the old full gate instead of the smoke test.
ops_own_copy() {
  local here own
  here=$(readlink -f "$OPS_DIR"); own=$(readlink -f "$1/dev/varka_ops" 2>/dev/null)
  { [ -d "$own" ] && [ "$here" != "$own" ]; } || return 0
  diff -rq "$here" "$own" > /dev/null 2>&1 && return 0
  echo "varka_ops: $here differs from the worktree's own copy; run $own/${2##*/}"
  exit 2
}

# ops_fork: set FORK (owner/repo) and FORK_OWNER from VARKA_FORK or the fork remote's URL. Only
# the scripts that talk to GitHub call it, so the local ones work without a fork remote.
ops_fork() {
  FORK=${VARKA_FORK:-}
  if [ -z "$FORK" ]; then
    local url
    url=$(git -C "$OPS_DIR" remote get-url "$FORK_REMOTE" 2>/dev/null \
      || git remote get-url "$FORK_REMOTE" 2>/dev/null)
    FORK=$(echo "$url" | sed -E 's#^(ssh://)?(git@|https://)github\.com[:/]##; s#\.git$##')
  fi
  [ -n "$FORK" ] || { echo "varka_ops: set VARKA_FORK=owner/repo or add a '$FORK_REMOTE' remote"
    exit 2; }
  FORK_OWNER=${FORK%%/*}
}

# ops_regen_inputs <worktree>: the files the branch changes against its merge base with
# origin/master that are inputs of the generated files. Inputs are everything but tooling, CI,
# plans, bench, committed benchmark results (sql/<module>/benchmarks/*.txt) and prose; the
# generator scripts and the generated docs table always count.
ops_regen_inputs() {
  local own
  own=$(git -C "$1" diff --name-only --no-renames \
    "$(git -C "$1" merge-base HEAD origin/master)" HEAD 2>/dev/null)
  echo "$own" | grep -vE '^(\.github/|sql/varka/(plans|bench|matrix|skills|ci)/)|^dev/.*\.(py|sh|tsv|json)$|\.md$' \
    | grep -vE '^sql/[a-z]+/benchmarks/[^/]+\.txt$'
  echo "$own" | grep -E '^dev/(varka_regen_generated\.sh|varka_generated_merge\.py|varka_census\.py|varka_coverage[a-z_]*\.py)$|^docs/sql-varka\.md$'
  return 0
}

# The files a merge of master may resolve by hand with no new review and no full gate: plans,
# prose and the generated files. The matrix's skip list is hand-written and decides which arm
# failures pass, so it counts as code.
NONCODE='^sql/varka/plans/|\.md$|^sql/varka/(coverage|emitted_bytes|width_audit)\.json$'
NONCODE+='|^sql/varka/[^/]*\.tsv$|^sql/varka/matrix/[^/]*\.tsv$|^sql/varka/fuzz/types\.tsv$'
code_files() { grep -vE "$NONCODE" | grep -vE '^$|^sql/varka/matrix/skips\.tsv$'; }

# ops_has_master <worktree>: fail unless HEAD holds the origin/master of this moment, so that CI
# tests the change against the master it will merge into.
ops_has_master() {
  git -C "$1" fetch -q origin master \
    || { echo "varka_ops: cannot fetch origin master"; return 1; }
  git -C "$1" merge-base --is-ancestor origin/master HEAD && return 0
  echo "varka_ops: HEAD lacks $(git -C "$1" rev-parse --short origin/master) of origin/master;" \
    "merge it"
  return 1
}

# ops_running <script>: how many bash processes run dev/varka_ops/<script> or an older copy of
# it, whichever way bash was started (#!/bin/bash or #!/usr/bin/env bash, any directory).
ops_running() {
  local s=${1//./\\.}
  ps -eo args= | grep -cE "^([^ ]*/)?bash ([^ ]*/)?$s( |$)"
}

# has_text <file>: a file with more in it than blanks.
has_text() { [ -f "$1" ] && grep -q '[^[:space:]]' "$1"; }
