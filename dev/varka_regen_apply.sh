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
# Take a run of .github/workflows/varka-regenerate.yml into this worktree, in place of running
# dev/varka_regen_generated.sh --all here:
#
#   dev/varka_regen_apply.sh -R <fork> <run id>   # download the run's artifact and take it
#   dev/varka_regen_apply.sh <directory>          # take an artifact already downloaded
#   dev/varka_regen_apply.sh --self-test
#
# It refuses a run that failed a step, one of another commit than HEAD, and a worktree with
# changes. It applies the patch, adds the run's lines to the push check's marker (rule R3), and
# clears what a merge owed, but for width_audit.json, which only the CPU it names can write. The
# change is left uncommitted, to be read.
set -euo pipefail

audit=sql/varka/width_audit.json

take() {
  local dir="$1" head
  if [ ! -f "$dir/marker.txt" ]; then
    echo "varka regen apply: the run failed a step: read $dir/regen.log" >&2; return 1
  fi
  head="$(cat "$dir/head.txt")"
  if [ "$head" != "$(git rev-parse HEAD)" ]; then
    echo "varka regen apply: the run is of $head, not of HEAD" >&2; return 1
  fi
  if [ -n "$(git status --porcelain)" ]; then
    echo "varka regen apply: the worktree has changes; commit them first" >&2; return 1
  fi
  if [ -s "$dir/regen.patch" ]; then git apply "$dir/regen.patch"; fi
  local marker
  marker="$(git rev-parse --path-format=absolute --git-common-dir)/varka-regen-all"
  # The lock dev/varka_regen_generated.sh appends under.
  ( flock 9; cat "$dir/marker.txt" >> "$marker" ) 9> "$marker.lock"
  if [ -n "$(python3 dev/varka_generated_merge.py --owed --keep "$audit")" ]; then
    echo "varka regen apply: $audit is still owed on its host"
  fi
  echo "varka regen apply: done; review git diff and commit the regenerated files"
}

self_test() {
  local tools d art
  tools="$(cd "$(dirname "$0")" && pwd)"
  d="$(mktemp -d)"
  # shellcheck disable=SC2064 # d is local, so it is expanded now.
  trap "rm -rf '$d'" EXIT
  art="$d/art"
  mkdir -p "$art" "$d/repo/dev"
  cp "$tools/varka_generated_merge.py" "$d/repo/dev/"
  cd "$d/repo"
  git init -q
  git config user.name t
  git config user.email t@example.com
  echo old > g.json
  git add -A && git commit -q -m base
  echo new > g.json
  git diff --binary > "$art/regen.patch"
  echo "$(git hash-object g.json) g.json" > "$art/marker.txt"
  git checkout -q g.json
  fails() {
    if (take "$art") > /dev/null 2>&1; then echo "self-test: $1 was taken" >&2; exit 1; fi
    [ "$(cat g.json)" = old ] || { echo "self-test: $1 changed a file" >&2; exit 1; }
  }
  echo 0000 > "$art/head.txt"; fails "a run of another commit"
  git rev-parse HEAD > "$art/head.txt"
  mv "$art/marker.txt" "$d/marker"; fails "a failed run"
  mv "$d/marker" "$art/marker.txt"
  touch extra; fails "a run over a changed worktree"; rm extra
  take "$art" > /dev/null
  [ "$(cat g.json)" = new ] || { echo "self-test: the patch was not applied" >&2; exit 1; }
  grep -q ' g.json$' .git/varka-regen-all || { echo "self-test: no marker" >&2; exit 1; }
  echo "varka regen apply: self-test passed"
}

case "${1:-}" in
  --self-test) self_test ;;
  -R)
    [ $# = 3 ] || { echo "usage: dev/varka_regen_apply.sh -R <fork> <run id>" >&2; exit 2; }
    cd "$(git rev-parse --show-toplevel)"
    dir="$(mktemp -d)"
    gh run download "$3" -R "$2" -n varka-regenerate -D "$dir"
    take "$dir"
    ;;
  ""|-*) echo "usage: dev/varka_regen_apply.sh [-R <fork> <run id> | <directory>]" >&2; exit 2 ;;
  *)
    dir="$(cd "$1" && pwd)"
    cd "$(git rev-parse --show-toplevel)"
    take "$dir"
    ;;
esac
