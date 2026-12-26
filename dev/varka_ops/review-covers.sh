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
# review-covers.sh <worktree>: exit 0 when the recorded high review (stamps/review-<dir>) covers
# HEAD: the stamp names a findings file that exists and is not empty, and HEAD is the reviewed
# commit, or every first-parent commit after it is a merge (of master) or a commit whose subject
# starts "Regenerate the generated files" (what pre-pr.sh --full adds).
# Master's own commits, brought in by a merge, do not count, but a merge whose code differs from
# what git merges by itself (a conflict resolved by hand) does. Anything else - a fix after the
# review - needs a new review. Prints why and exits 1 otherwise.
#
# review-covers.sh --self-test: run the stamp's cases on a temporary repository and ops home.
set -u

# The cases of the findings file, and of the callers that make them matter. Each plants one stamp
# on a temporary repository whose HEAD is the stamped commit, the path every first push takes.
self_test() {
  local here root tmp w s sha copy script failed=0
  here=$(cd "$(dirname "$0")" && pwd); root=$here/../..
  tmp=$(mktemp -d) || exit 2
  # shellcheck disable=SC2064  # $tmp is expanded now, on purpose
  trap "rm -rf '$tmp'" EXIT
  unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE
  export VARKA_OPS_HOME=$tmp/ops VARKA_WORKTREES=$tmp
  cd "$tmp" || exit 2
  w=$tmp/wt; s=$tmp/ops/stamps/review-wt
  git init -q "$w" || exit 2
  git -C "$w" -c user.name=t -c user.email=t@example.com -c commit.gpgsign=false \
    -c core.hooksPath=/dev/null commit -q --allow-empty -m one || exit 2
  sha=$(git -C "$w" rev-parse HEAD)

  # expect <name> <exit status> <text in the output> <command...>
  expect() {
    local name=$1 want=$2 text=$3 out got
    shift 3
    out=$("$@" 2>&1); got=$?
    [ "$got" = "$want" ] && [[ $out == *"$text"* ]] && return 0
    echo "self-test: $name: exit $got, expected $want with '$text'; printed: $out"
    failed=1
  }
  mark() { "$here/mark-reviewed.sh" "$w" high "$@"; }
  covers() { "$here/review-covers.sh" "$w"; }

  : > empty; echo " " > blank; echo "no findings" > findings
  expect "no stamp" 1 "no high review recorded" covers
  expect "mark without a file" 2 "usage:" mark
  expect "mark with an empty file" 2 "missing or empty" mark "$tmp/empty"
  expect "mark with a blank file" 2 "missing or empty" mark "$tmp/blank"
  expect "mark with an absent file" 2 "missing or empty" mark "$tmp/absent"
  expect "a refused mark writes no stamp" 1 "no high review recorded" covers
  echo "$sha high 2026-01-01_00:00 " > "$s"
  expect "a stamp with no file" 1 "has no findings file" covers
  echo "$sha high 2026-01-01_00:00 one summary line" > "$s"
  expect "a stamp with a summary" 1 "has no findings file" covers
  echo "$sha high 2026-01-01_00:00 $tmp/empty" > "$s"
  expect "a stamp with an empty file" 1 "has no findings file" covers
  echo "$sha high 2026-01-01_00:00 $tmp/findings" > "$s"
  expect "a stamp with a file" 0 "" covers
  expect "a mark" 0 "mark-reviewed: wt at" mark findings
  copy=$tmp/ops/reviews/stamp-wt-${sha:0:11}.md
  rm findings
  expect "a mark whose original is deleted" 0 "" covers
  expect "the copy marked again" 0 "mark-reviewed: wt at" mark "$copy"
  expect "the copy keeps the findings" 0 "no findings" cat "$copy"
  rm -f "$copy"
  expect "a mark whose copy is deleted" 1 "has no findings file" covers

  # A commit after the review: the answer is a new review, whatever the stamp's file is.
  git -C "$w" -c user.name=t -c user.email=t@example.com -c commit.gpgsign=false \
    -c core.hooksPath=/dev/null commit -q --allow-empty -m two || exit 2
  expect "a commit after a stamp with no file" 1 "need a new review" covers

  # Undone later: CI stops running these cases, or a push script stops asking.
  grep -v '^ *#' "$root/.github/workflows/build_and_test.yml" \
    | grep -qF 'dev/varka_ops/review-covers.sh --self-test' \
    || { echo "self-test: build_and_test.yml no longer runs these cases"; failed=1; }
  for script in open-pr.sh push-ci.sh push-no-ci.sh; do
    grep -qE '^"\$OPS_DIR/review-covers\.sh" "\$W" \|\|' "$here/$script" \
      || { echo "self-test: $script no longer asks review-covers.sh"; failed=1; }
  done

  [ "$failed" = 0 ] && echo "review-covers: self-test passed"
  exit "$failed"
}
[ "${1:-}" = --self-test ] && self_test

. "$(dirname "$0")/common.sh"
[ $# -ge 1 ] || { echo "usage: review-covers.sh <worktree>"; exit 2; }
w=$(ops_worktree "$1")
n=$(basename "$w"); s=$OPS/stamps/review-$n
[ -f "$s" ] || { echo "review-covers: no high review recorded for $n (run /code-review high," \
  "then $OPS_DIR/mark-reviewed.sh $n high <findings-file>)"; exit 1; }
# The last variable takes the rest of the line, so a summary of several words is one "file".
read -r r _ _ f < "$s"
# The last check, of a stamp that covers HEAD: its hint is to mark HEAD again, which would pass
# over a commit made after the review.
covered() {
  has_text "$f" && exit 0
  echo "review-covers: the stamp for $n has no findings file; run mark-reviewed.sh $n high <file>"
  exit 1
}
h=$(git -C "$w" rev-parse HEAD)
[ "$r" = "$h" ] && covered
git -C "$w" merge-base --is-ancestor "$r" "$h" \
  || { echo "review-covers: the reviewed ${r:0:11} is not an ancestor of HEAD ${h:0:11}"; exit 1; }
other=$(git -C "$w" log --first-parent --no-merges --format='%h %s' "$r..$h" \
  | grep -v ' Regenerate the generated files')
[ -z "$other" ] \
  || { echo "review-covers: commits after the reviewed ${r:0:11} need a new review:"
       echo "$other" | head -5; exit 1; }
for m in $(git -C "$w" rev-list --first-parent --merges "$r..$h"); do
  auto=$(git -C "$w" merge-tree --write-tree "$m^1" "$m^2" 2>/dev/null | head -1)
  files=$([ -z "$auto" ] || git -C "$w" diff --name-only --no-renames "$auto" "$m" | code_files)
  [ -n "$auto" ] && [ -z "$files" ] && continue
  echo "review-covers: the merge ${m:0:11} needs a new review, its code is not git's own merge:"
  echo "${files:-git merge-tree failed}" | head -5; exit 1
done
covered
