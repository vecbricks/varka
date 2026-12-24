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
# push-no-ci.sh <worktree> <branch>: push a reviewed head to the fork WITHOUT CI: refuse a dirty
# worktree, a head without the current origin/master and one no recorded high review covers, push,
# then for a minute cancel every
# run on the branch that is not completed, the ones the push started included.
set -u
. "$(dirname "$0")/common.sh"
[ $# -ge 2 ] || { echo "usage: push-no-ci.sh <worktree> <branch>"; exit 2; }
ops_fork
W=$(ops_worktree "$1"); b=$2
[ -z "$(git -C "$W" status --porcelain --untracked-files=no)" ] \
  || { echo "$b: worktree dirty, not pushed"; exit 1; }
ops_has_master "$W" || { echo "$b: not pushed"; exit 1; }
"$OPS_DIR/review-covers.sh" "$W" || { echo "$b: not pushed"; exit 1; }
log=$OPS/logs/push-$(basename "$W").log
git -C "$W" push "$FORK_REMOTE" HEAD:"$b" > "$log" 2>&1 \
  || { tail -n 40 "$log"; echo "$b: push failed, nothing cancelled; whole log: $log"; exit 1; }
tail -n 1 "$log"
for _ in 1 2 3; do sleep 20
  for id in $(gh run list --repo "$FORK" --branch "$b" --limit 10 --json databaseId,status \
      -q '.[]|select(.status!="completed")|.databaseId'); do
    gh run cancel "$id" --repo "$FORK" >/dev/null && echo "$b: cancelled $id"
  done
done
