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
# mark-reviewed.sh <worktree> <level> <findings-file>: record that /code-review <level> ran on the
# worktree's HEAD and its findings were triaged. The findings file is required and must hold text
# ("no findings" is a text). It is copied to $VARKA_OPS_HOME/reviews/stamp-<dir>-<sha11>.md, so
# deleting a scratch file voids nothing, and $VARKA_OPS_HOME/stamps/review-<dir> is written as
# "<sha> <level> <date> <copy>". Run it after the review AND its one triaged fix round,
# on the head that round produced. A matrix should start only after the review, so open-pr.sh,
# push-ci.sh and push-no-ci.sh refuse a head that no high review covers (review-covers.sh).
set -u
. "$(dirname "$0")/common.sh"
[ $# -ge 3 ] || { echo "usage: mark-reviewed.sh <worktree> <level> <findings-file>"; exit 2; }
w=$(ops_worktree "$1"); lvl=$2; f=$3
case $lvl in
  high|xhigh|max) ;;
  *) echo "mark-reviewed: level must be high, xhigh or max"; exit 2;;
esac
[ -f "$f" ] && [ -s "$f" ] || { echo "mark-reviewed: the findings file $f is missing or empty"
  exit 2; }
n=$(basename "$w"); sha=$(git -C "$w" rev-parse HEAD) || exit 2
# An absolute path, since review-covers.sh runs from other directories.
copy=$(cd "$OPS/reviews" && pwd)/stamp-$n-${sha:0:11}.md || exit 2
# Marking a head again with its own copy leaves the copy as it is.
[ "$f" -ef "$copy" ] || cp -f "$f" "$copy" || exit 2
echo "$sha $lvl $(date +%F_%H:%M) $copy" > "$OPS/stamps/review-$n"
echo "mark-reviewed: $n at ${sha:0:11} ($lvl)"
