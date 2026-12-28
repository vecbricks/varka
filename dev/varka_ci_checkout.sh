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

# Merge one commit of Varka's master into the checked-out head, for a Build to test the two
# together (VARKA-590.md 3.1).
#
#   dev/varka_ci_checkout.sh MASTER [TREE]   # MASTER: a commit id of Varka's master
#
# TREE is the commit the run's precondition job was left on, its tree_sha. Given it, this job
# must end on the same commit or fail: with TREE the head it merges nothing, and otherwise it
# merges without the checks of the generated files, which the precondition job ran on that very
# commit, and a merge it cannot make ends the step.
#
# Every job of a run passes the same MASTER, and the merge's author, committer, dates and message
# are fixed, so every job makes the same commit and the run tests one tree. The head stays as it
# is, and the script exits 0, when:
#   * the run is of master, or the head already contains MASTER;
#   * the two share no history;
#   * the merge conflicts;
#   * the merge leaves a generated file to regenerate, or a tree whose generated files are stale
#     (a check's exit status 3): the Build's staleness checks would fail a tree the branch never
#     committed.
# A check of the merged tree that fails with any other status is no staleness: the merge is kept,
# so that the Build fails on it, and VARKA_MERGE_CHECK_FAILED in GITHUB_ENV names the check.
# The last three print a `::warning title=Not merged with master::` line that says why. Any other
# failure ends the step with exit 1: among them a worktree with uncommitted changes to tracked
# files, which a fall back would discard, a merge that cannot be aborted, and a merge driver that
# cannot be installed.
#
# It writes tree_sha (the commit left checked out) and merged (true or false) to GITHUB_OUTPUT,
# and one line to GITHUB_STEP_SUMMARY; both default to stdout. A MASTER missing from the clone is
# fetched from VARKA_UPSTREAM_URL (vecbricks/varka by default).

set -euo pipefail

case "${1:-}" in
  -h | --help | "")
    sed -n '/^# Merge one commit/,/^$/p' "$0" | sed 's/^# \{0,1\}//'
    [ -n "${1:-}" ] && exit 0
    exit 2
    ;;
esac
master_arg=$1
want=${2:-}

cd "$(git rev-parse --show-toplevel)"
head=$(git rev-parse HEAD)

finish() { # merged(true|false) why
  local tree
  tree=$(git rev-parse HEAD)
  [ -z "$want" ] || [ "$tree" = "$want" ] ||
    fail "this job built $tree and the precondition job $want: $2"
  printf 'tree_sha=%s\nmerged=%s\n' "$tree" "$1" >> "${GITHUB_OUTPUT:-/dev/stdout}"
  echo "built tree $tree: $2" >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"
  echo "$2"
  exit 0
}

not_merged() { # reason
  local text=$1
  text=${text//'%'/'%25'}
  text=${text//$'\r'/'%0D'}
  text=${text//$'\n'/'%0A'}
  echo "::warning title=Not merged with master::$text; this Build tests the head alone"
  finish false "head $head alone, not merged with master: $1"
}

fail() {
  echo "::error title=Merge with master failed::$1"
  exit 1
}

[ "$want" != "$head" ] || finish false "head $head alone, as the precondition job decided"

if [ "${GITHUB_REF_NAME:-}" = master ] && [ "${GITHUB_EVENT_NAME:-}" != pull_request ]; then
  finish false "a run of master has nothing to merge"
fi

if ! git cat-file -e "$master_arg^{commit}" 2> /dev/null; then
  url="${VARKA_UPSTREAM_URL:-https://github.com/vecbricks/varka.git}"
  git fetch --quiet "$url" "$master_arg" ||
    git fetch --quiet "$url" "$master_arg" ||
    fail "could not fetch $master_arg from $url"
fi
master=$(git rev-parse --verify "$master_arg^{commit}") || fail "no commit $master_arg"

status=0
git merge-base --is-ancestor "$master" "$head" || status=$?
[ "$status" = 0 ] && finish false "the head contains master $master"
[ "$status" = 1 ] || fail "git merge-base --is-ancestor failed (exit $status)"
status=0
git merge-base "$master" "$head" > /dev/null || status=$?
[ "$status" = 1 ] && not_merged "the head and master $master share no history"
[ "$status" = 0 ] || fail "git merge-base failed (exit $status)"

# The per-key merge of the generated files, without which every edit of one conflicts.
dev/varka_precommit.sh --install-merge-driver || fail "could not install the merge driver"

# Fixed to the head's, so the merge is the same commit in every job of the run.
GIT_AUTHOR_NAME=$(git log -1 --format=%an "$head")
GIT_AUTHOR_EMAIL=$(git log -1 --format=%ae "$head")
GIT_AUTHOR_DATE=$(git log -1 --format=%aI "$head")
GIT_COMMITTER_NAME=$(git log -1 --format=%cn "$head")
GIT_COMMITTER_EMAIL=$(git log -1 --format=%ce "$head")
GIT_COMMITTER_DATE=$(git log -1 --format=%cI "$head")
export GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_AUTHOR_DATE
export GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL GIT_COMMITTER_DATE

# fall_back below resets the worktree, which would discard an uncommitted change.
dirty=$(git status --porcelain --untracked-files=no) || fail "git status failed"
[ -z "$dirty" ] || fail "the worktree has uncommitted changes: $(paste -sd, - <<< "$dirty")"

status=0
git -c commit.gpgsign=false -c i18n.commitEncoding=utf-8 merge --no-ff --no-verify --no-log \
  --no-stat -m "Merge Varka's master $master into $head" "$master" || status=$?
if [ "$status" != 0 ]; then
  conflicts=$(git -c core.quotePath=false diff --name-only --diff-filter=U | paste -sd, -)
  # A merge that never started has nothing to abort.
  if git rev-parse -q --verify MERGE_HEAD > /dev/null; then
    git merge --abort || fail "could not abort the merge of $master"
  fi
  dirty=$(git status --porcelain --untracked-files=no) || fail "git status failed"
  [ -z "$dirty" ] && [ "$(git rev-parse HEAD)" = "$head" ] ||
    fail "the worktree is not clean at $head after the failed merge of $master"
  [ -n "$conflicts" ] || fail "git merge of $master failed (exit $status) with no conflict"
  not_merged "conflicts in $conflicts"
fi

fall_back() { # reason
  git reset --quiet --hard "$head"
  not_merged "$1"
}

[ -z "$want" ] || finish true "head $head merged with master $master"

# What the merge driver left to regenerate, which needs sbt.
owed=$(python3 dev/varka_generated_merge.py --owed) || fail "could not list the owed files"
[ -z "$owed" ] || fall_back "the merge owes a regeneration of $(paste -sd, - <<< "$owed")"

# The owed list leaves out the census, which is rendered from its inputs, so the merged tree is
# also read by the Build's two checks of the generated files that need no JVM.
stale="" broken=""
for check in dev/varka_census.py dev/varka_generated_merge.py; do
  [ -x "$check" ] || continue
  status=0
  "$check" --check || status=$?
  case $status in
    0) ;;
    3) stale=$check ;;
    *) broken=$check ;;
  esac
done
if [ -n "$broken" ]; then
  echo "::warning title=The merge with master fails a check::$broken --check fails on the merged" \
    "tree with no staleness to fall back from; this Build tests the merge"
  echo "VARKA_MERGE_CHECK_FAILED=$broken" >> "${GITHUB_ENV:-/dev/null}"
elif [ -n "$stale" ]; then
  fall_back "the merged tree is stale by $stale --check"
fi

finish true "head $head merged with master $master"
