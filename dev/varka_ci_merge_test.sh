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

# Check dev/varka_ci_checkout.sh over a scratch repository (VARKA-590.md 5).
#
#   dev/varka_ci_merge_test.sh          # run the cases
#   dev/varka_ci_merge_test.sh --keep   # and keep the scratch directory
#
# The scratch repository holds the real merge script, merge driver, installer and attributes
# file, toy generated files, and a stand-in census whose --check fails when two files that no
# one branch holds together meet. Its master advances past a base commit, and each case is a
# branch from that base, cloned afresh as a job of a run clones it:
#   * a branch that lacks master's commits is merged, to the same commit in two clones;
#   * a branch that contains master, and a run of master, are left alone;
#   * a conflict keeps the head and prints the warning, naming the file;
#   * a types.tsv both sides changed merges through the driver;
#   * a coverage.json both sides changed, beside both sides' coverage suite, owes a regeneration
#     and keeps the head, naming the file;
#   * a merged tree whose census or generated files are stale keeps the head;
#   * a merged tree that fails either check for another reason keeps the merge and names it;
#   * a clone without master's commit fetches it;
#   * a job given the precondition job's tree builds that commit, merged or not, and fails when
#     it cannot: another tree, a conflict, or a head that the precondition job left unmerged
#     while the job's own tree differs;
#   * a clone with an uncommitted change fails, and keeps the change;
#   * a merge --abort that fails, or that reports success and leaves the merge, fails the step;
#   * a git config or an attributes write that fails makes the driver's installer and the step
#     fail.
#
# The exit status is the number of failed cases.

set -uo pipefail

case "${1:-}" in
  -h | --help)
    sed -n '/^# Check dev\/varka_ci_checkout.sh/,/^$/p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
    ;;
esac

src=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
if [ "${1:-}" = --keep ]; then
  echo "scratch directory: $tmp"
else
  trap 'rm -rf "$tmp"' EXIT
fi

# Neither an outer hook's GIT_ variables, a user's config nor a runner's variables reach the
# scratch repository.
while IFS= read -r name; do
  unset "$name"
done < <(compgen -e | grep -E '^(GIT|GITHUB|VARKA)_')
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1

g() { git -c user.name=test -c user.email=test@example.com -c commit.gpgsign=false "$@"; }

origin=$tmp/origin
g init -q -b master "$origin"
cd "$origin" || exit 1
g config uploadpack.allowAnySHA1InWant true
mkdir -p dev sql/varka sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen
cp "$src"/dev/{varka_ci_checkout.sh,varka_precommit.sh,varka_generated_merge.py} dev/
cp "$src"/sql/varka/.gitattributes sql/varka/
suite=sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen
suite=$suite/VarkaCoverageSuite.scala
printf '# the types\nid\tspark\nA\ta\nM\tm\nZ\tz\n' > sql/varka/types.tsv
printf '{\n  "expressions": []\n}\n' > sql/varka/coverage.json
printf '{\n  "widths": {}\n}\n' > sql/varka/width_audit.json
printf '{\n  "lanes": {}\n}\n' > sql/varka/emitted_bytes.json
printf 'top\n\n\n\n\nmiddle\n\n\n\n\nbottom\n' > notes.txt
printf 'one\n' > "$suite"
cat > dev/varka_census.py <<'CENSUS'
#!/usr/bin/env bash
if [ -e master-only ] && [ -e branch-renames ]; then exit 1; fi
if [ -e master-only ] && [ -e branch-only ]; then exit 3; fi
CENSUS
chmod +x dev/varka_census.py
g add -A
g commit -qm base
base=$(g rev-parse HEAD)

row() { printf '{\n  "expressions": [\n    {"sql": "%s"}\n  ]\n}\n' "$1"; }

# Master advances: a line at the top of notes.txt, a type, a coverage row and its suite.
sed -i 's/^top$/master top/' notes.txt
printf '# the types\nid\tspark\nA\ta\nB\tb\nM\tm\nZ\tz\n' > sql/varka/types.tsv
row "f(a)" > sql/varka/coverage.json
printf 'one\nmaster\n' > "$suite"
touch master-only
g add -A
g commit -qm "master moves"
master=$(g rev-parse HEAD)

branch() { # name, then a script that edits the base
  g checkout -q -b "$1" "$base"
  eval "$2"
  g add -A
  g commit -qm "$1"
  g checkout -q master
}
branch behind "sed -i 's/^bottom\$/branch bottom/' notes.txt"
branch conflict "sed -i 's/^top\$/branch top/' notes.txt"
# A's row is next to the one master adds: a text merge conflicts, the driver merges per row.
branch driver "printf '# the types\nid\tspark\nA\taa\nM\tm\nZ\tz\n' > sql/varka/types.tsv"
branch owed "row 'g(a)' > sql/varka/coverage.json; printf 'zero\none\n' > $suite"
branch stale "touch branch-only"
# A contradiction no regeneration fixes, as a renamed class beside a row that names the old one.
branch contradiction "touch branch-renames"
# A width audit without master's new row, which the real merge driver's check calls stale.
branch audit "printf '{\n  \"widths\": {\"128\": {}}\n}\n' > sql/varka/width_audit.json"
# A generated file the check cannot read.
branch unreadable "printf '{}\n' > sql/varka/emitted_bytes.json"
g checkout -q -b current master
g commit -q --allow-empty -m current
g checkout -q master

fails=0
n=0
clone() { # branch: a fresh clone at its head, detached as actions/checkout leaves it
  n=$((n + 1))
  job=$tmp/job$n
  g clone -q "$origin" "$job"
  g -C "$job" checkout -q --detach "origin/$1"
  head=$(g -C "$job" rev-parse HEAD)
}
want=()
run() { # [NAME=value...]; the script's output in $out, its GITHUB_OUTPUT in $job.out
  : > "$job.out"
  out=$(cd "$job" && env GITHUB_OUTPUT="$job.out" GITHUB_STEP_SUMMARY="$job.summary" "$@" \
    dev/varka_ci_checkout.sh "$master" "${want[@]}" 2>&1)
  status=$?
  want=()
}
report() { # case name, then the conditions that failed
  if [ -z "$2" ]; then
    echo "ok   $1"
  else
    fails=$((fails + 1))
    echo "FAIL $1:$2"
    printf '%s\n' "$out" | sed 's/^/  | /'
  fi
}
result() { sed -n "s/^$1=//p" "$job.out"; }
kept() { # the head stayed checked out and the tree is clean
  [ "$status" = 0 ] || printf ' exit %s;' "$status"
  [ "$(result merged)" = false ] || printf ' merged is not false;'
  [ "$(result tree_sha)" = "$head" ] || printf ' tree_sha is not the head;'
  [ "$(g -C "$job" rev-parse HEAD)" = "$head" ] || printf ' HEAD moved;'
  [ -z "$(g -C "$job" status --porcelain)" ] || printf ' the tree is dirty;'
}
merged() { # a merge of master into the head is checked out
  [ "$status" = 0 ] || printf ' exit %s;' "$status"
  [ "$(result merged)" = true ] || printf ' merged is not true;'
  [ "$(result tree_sha)" = "$(g -C "$job" rev-parse HEAD)" ] || printf ' tree_sha;'
  [ "$(g -C "$job" log -1 --format=%P)" = "$head $master" ] || printf ' not their merge;'
}
says() { # a line of the output, exactly
  grep -qxF -- "$1" <<< "$out" || printf ' no line %s;' "$1"
}
warning() { echo "::warning title=Not merged with master::$1; this Build tests the head alone"; }

clone behind
run
problems=$(merged)
first=$(result tree_sha)
grep -q '^master top$' "$job/notes.txt" && grep -q '^branch bottom$' "$job/notes.txt" ||
  problems+=" a side's edit is missing;"
sleep 1
clone behind
run
problems+=$(merged)
[ "$(result tree_sha)" = "$first" ] || problems+=" two jobs made two commits;"
report "a branch behind master is merged, the same commit twice" "$problems"

clone current
run
report "a branch that contains master is left alone" "$(kept)"

clone behind
run GITHUB_REF_NAME=master GITHUB_EVENT_NAME=push
report "a run of master is left alone" "$(kept)"

clone conflict
run
report "a conflict keeps the head and warns" "$(kept)$(says "$(warning "conflicts in notes.txt")")"

clone driver
run
problems=$(merged)
[ "$(tail -n +3 "$job/sql/varka/types.tsv" | tr '\t\n' '= ')" = "A=aa B=b M=m Z=z " ] ||
  problems+=" types.tsv is not both sides' rows;"
report "a generated file both sides changed merges through the driver" "$problems"

clone owed
run
report "a merge that owes a regeneration keeps the head" \
  "$(kept)$(says "$(warning "the merge owes a regeneration of sql/varka/coverage.json")")"

clone stale
run
report "a merged tree with a stale census keeps the head" \
  "$(kept)$(says "$(warning "the merged tree is stale by dev/varka_census.py --check")")"

clone audit
run
report "a merged tree with a stale generated file keeps the head" \
  "$(kept)$(says "$(warning "the merged tree is stale by dev/varka_generated_merge.py --check")")"

for case in contradiction:dev/varka_census.py unreadable:dev/varka_generated_merge.py; do
  clone "${case%:*}"
  : > "$job.env"
  run GITHUB_ENV="$job.env"
  problems=$(merged)
  grep -qx "VARKA_MERGE_CHECK_FAILED=${case#*:}" "$job.env" || problems+=" the check is not named;"
  report "a merged tree that fails ${case#*:} for no staleness keeps the merge" "$problems"
done

n=$((n + 1))
job=$tmp/job$n
g init -q "$job"
g -C "$job" fetch -q "$origin" behind
g -C "$job" checkout -q --detach FETCH_HEAD
head=$(g -C "$job" rev-parse HEAD)
g -C "$job" cat-file -e "$master^{commit}" 2> /dev/null && had=yes || had=no
run VARKA_UPSTREAM_URL="file://$origin"
problems=$(merged)
[ "$had" = no ] || problems+=" the clone already had master;"
report "a clone without master's commit fetches it" "$problems"

failed() { # the step ended red with this error, and wrote no tree
  [ "$status" = 1 ] || printf ' exit %s, wanted 1;' "$status"
  grep -qF -- "::error title=Merge with master failed::$1" <<< "$out" ||
    printf ' no error %s;' "$1"
  [ ! -s "$job.out" ] || printf ' it wrote an output;'
}

# The precondition job's tree, as the other jobs of the run are given it.
clone behind
run
merge_tree=$(result tree_sha)
clone behind
want=("$merge_tree")
run
problems=$(merged)
[ "$(result tree_sha)" = "$merge_tree" ] || problems+=" not the precondition job's tree;"
report "a job given the merge's tree builds it" "$problems"

clone behind
want=("$(g -C "$job" rev-parse HEAD)")
run
report "a job given the head's tree does not merge" "$(kept)"

clone stale
want=("$(g -C "$origin" rev-parse current)")
run
report "a merged tree other than the precondition job's fails the step" \
  "$(failed "this job built $(g -C "$job" rev-parse HEAD) and the precondition job ")"

clone conflict
want=("$merge_tree")
run
report "a job that cannot make the precondition job's tree fails" \
  "$(failed "this job built $head and the precondition job $merge_tree: ")"

clone current
want=("$merge_tree")
run
report "a head that contains master is not the precondition job's merge" \
  "$(failed "this job built $head and the precondition job $merge_tree: ")"

# A git on PATH that answers one command as told and passes every other to the real git.
real_git=$(command -v git)
shim() { # directory, the words that start the command, the exit status to answer with
  mkdir -p "$1"
  printf '#!/usr/bin/env bash\ncase "$*" in "%s"*) exit %s ;; esac\nexec "%s" "$@"\n' \
    "$2" "$3" "$real_git" > "$1/git"
  chmod +x "$1/git"
}

clone stale
echo "not committed" >> "$job/notes.txt"
run
problems=$(failed "the worktree has uncommitted changes:  M notes.txt")
grep -qx "not committed" "$job/notes.txt" || problems+=" the change is gone;"
report "an uncommitted change fails the step and is kept" "$problems"

clone conflict
shim "$tmp/abort-fails" "merge --abort" 128
run PATH="$tmp/abort-fails:$PATH"
report "a merge --abort that fails fails the step" \
  "$(failed "could not abort the merge of $master")"

clone conflict
shim "$tmp/abort-idle" "merge --abort" 0
run PATH="$tmp/abort-idle:$PATH"
report "a tree left half merged fails the step" \
  "$(failed "the worktree is not clean at $head after the failed merge of $master")"

# name, then the PATH entry: the installer alone, and the step that calls it.
install_fails() {
  out=$(cd "$job" && env PATH="$2$PATH" dev/varka_precommit.sh --install-merge-driver 2>&1) &&
    problems=" the installer exited 0;" || problems=""
  run PATH="$2$PATH"
  report "$1" "$problems$(failed "could not install the merge driver")"
}
clone behind
shim "$tmp/config-fails" "config merge." 1
install_fails "a git config that fails fails the step" "$tmp/config-fails:"

clone behind
mkdir -p "$job/.git/info/attributes"
install_fails "an attributes file that cannot be written fails the step" ""

if [ "$fails" -eq 0 ]; then echo "all $n jobs passed"; else echo "$fails cases failed"; fi
exit "$fails"
