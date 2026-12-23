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
# push-ci.sh <worktree> <branch> <pr>: push a reviewed head to the fork WITH CI, then arm the
# matrix waiter (start-waiter.sh) on the Build the push starts. Refuses a dirty worktree, a head
# without the current origin/master and one no recorded high review covers (review-covers.sh). It
# asks for no local gate: CI verifies the push (AGENTS.md). The only way a fix push goes out.
set -u
. "$(dirname "$0")/common.sh"
[ $# -ge 3 ] || { echo "usage: push-ci.sh <worktree> <branch> <pr>"; exit 2; }
ops_fork
W=$(ops_worktree "$1"); b=$2; pr=$3
h=$(git -C "$W" rev-parse HEAD) || exit 1
[ -z "$(git -C "$W" status --porcelain --untracked-files=no)" ] \
  || { echo "$b: worktree dirty, not pushed"; exit 1; }
ops_has_master "$W" || { echo "$b: not pushed"; exit 1; }
"$OPS_DIR/review-covers.sh" "$W" || { echo "$b: not pushed"; exit 1; }
log=$OPS/logs/push-$(basename "$W").log
git -C "$W" push -q "$FORK_REMOTE" HEAD:"$b" > "$log" 2>&1 \
  || { tail -n 40 "$log"; echo "$b: push failed, not pushed; whole log: $log"; exit 1; }
id=
for _ in 1 2 3 4 5 6; do sleep 20
  id=$(gh run list --repo "$FORK" --branch "$b" --limit 5 --json databaseId,name,headSha \
    -q ".[]|select(.name==\"Build\" and .headSha==\"$h\")|.databaseId" | head -1)
  [ -n "$id" ] && break
done
[ -n "$id" ] \
  || { echo "$b: pushed ${h:0:11}, but no Build appeared; arm the waiter by hand"; exit 1; }
"$OPS_DIR/start-waiter.sh" "$pr" "$id" "$b" | tail -1
echo "$b: pushed ${h:0:11}, Build $id"
