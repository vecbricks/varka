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
# pre-pr.sh <worktree> [--full] [--no-merge] [-j N]
# The local check before a push, a fix push or a PR open, in two modes. CI's Build and the option
# matrix are the gate; the owner on 28 Nov 2026: "it should be a smoke test and run only affected
# test suites. It must not repeat entire CI." So the default is a smoke test of a few minutes,
# and the full gate of 22-23 Nov 2026 (40-50 minutes for a 76-line part) runs only on request.
#
# The smoke test (the default), stopping at the first failure:
#   1. merge origin/master (stops on a conflict: resolve by hand, commit, rerun), then the push
#      check's R1 text check (seconds, no JVM)
#   2. the no-JVM checks: dev/varka_push_check.py --no-jvm (its findings, dev/varka_precommit.sh
#      over the branch's range, the plan lint, the quote and census checks and the size cap), then
#      dev/agent_docs_lint.py --strict
#   3. one sbt session: Test/compile of the modules the branch touches (the engine or catalyst
#      for its tests; catalyst and sql for catalyst's or the engine's main code or a build file;
#      sql for sql/core/src), then
#   4. in that session, testOnly, once, under the defaults, of the suites the branch adds or
#      changes, picked as the full gate's sweep picks them (VarkaMatrixSuite included), and of
#      those the push check's R1 and R2 choose, and, when the branch changes the coverage rows,
#      VarkaCoverageCompositionFuzzSuite's per-row tests (coverage_reader_cmd). Plain sbt: the
#      matrix runner's memory sanitizer and both-bodies check stay CI's
#  4d. the declaration check (VARKA-746): the suites the diff touches, from the changed scope,
#      the changed skips.tsv lines and the suites referencing a changed test declaration file, run
#      under exactly the configurations skips.tsv declares for them and once under the defaults,
#      inside PRE_PR_DECL_TIMEOUT (900 s), so a stale line, a baseline class or an undeclared
#      decline fails here; a cap hit says on stdout what it left unchecked. PRE_PR_DECL=0 turns it
#      off, and a branch that touches no declaration pays seconds (dev/varka_ops/decl-gate.sh)
#   5. no regeneration: when the branch changes an input of the generated files, a line names the
#      command to run if CI's Build reports them stale (dev/varka_regen_generated.sh --all) and
#      the subject its commit takes
# No extra-gate (lint-java, Error Prone, lint-scala), skip-line recheck or arm sweep: those are
# CI's. It stamps HEAD with the mode `smoke`. -j, PRE_PR_FORCE_REGEN and
# PRE_PR_WIDTH_AUDIT_TIMEOUT are the full gate's.
#
# The full gate, the default from 22 Nov 2026 ("prevent all the failures") to 28 Nov 2026, runs
# with --full, and with PRE_PR_FULL=1 or PRE_PR_SWEEP=all, which imply it. Its steps, in order,
# stopping at the first failure:
#   1. merge origin/master (stops on a conflict: resolve by hand, commit, rerun), then the push
#      check's R1 text check alone (seconds, no JVM): a test registry or match that lacks a new IR
#      node fails here, not after the regen's compile (23 Nov 2026)
#  1a. with PRE_PR_TREE_EQUAL=<sha>, between the merge and the R1 check: stamp HEAD and stop,
#      running nothing, when HEAD's tree equals that of a commit this worktree's gate stamped and
#      HEAD contains origin/master (a stacked branch after its parent squash-merged, when a
#      rehearsed merge of the two passed the full gate); otherwise log why and go on
#   2. dev/varka_regen_generated.sh --all, and commit what it changed (a clean text merge can leave
#      generated files stale: 348's push check, 22 Nov); skipped for a branch that changes no
#      input of the generated files (below). The width audit's probes get
#      PRE_PR_WIDTH_AUDIT_TIMEOUT seconds each (2400; the suite's own default is 600)
#   3. extra-gate.sh: lint-java, Error Prone, lint-scala, invariant and proof suites
#   4. dev/varka_push_check.py (its suites and the size cap)
#  4b. the skip-line recheck: every line of sql/varka/matrix/skips.tsv added or deleted since the
#      last stamp (or the merge base) reruns its suite under its configuration, and a change to
#      sql/varka/coverage.json reruns the suites drawn from it (below)
#  4c. when the branch changes the coverage rows, VarkaCoverageCompositionFuzzSuite's per-row
#      tests (coverage_reader_cmd), as in the smoke test
#   5. the arm sweep: every test suite the branch adds or changes, under the defaults, useAVX=2,
#      useAVX=3 and each configuration with an option a changed line of VarkaEmitOption.java,
#      VarkaEmitOptions.java or VarkaMatrixRuns.java names (23 Nov 2026: the sweep of every
#      configuration took 611 about 47 min and caught one failure in 34 sweeps since 22 Nov).
#      PRE_PR_SWEEP=all sweeps every configuration. A change to the options also sweeps
#      VarkaMatrixSuite. Three of 22 Nov's red matrices (#1617, #1619, #1625) were arms nobody
#      had run locally.
# A merge-only re-gate skips step 5 (23 Nov 2026). It is one where every first-parent commit
# since the branch's last stamp of the full gate (a smoke stamp ran no sweep) is either a merge of
# origin/master whose code files are exactly git's own merge, or a commit touching only plans,
# prose and generated files (NONCODE below). It runs steps 1-4 and sql/Test/compile for a branch
# touching catalyst or sql, since a clean merge can still break compilation (#1258, #1261), and
# step 4b. PRE_PR_FULL=1 or PRE_PR_SWEEP=all runs the sweep anyway.
# PRE_PR_DRY=1 prints the steps a run of either mode would choose, and the full gate's sweep
# configurations from this worktree's last list, and changes nothing: no fetch, merge, commit,
# log or stamp.
# Either mode refuses to run from a dev/varka_ops that is not the gated worktree's own and differs
# from it (ops_own_copy in common.sh): run <worktree>/dev/varka_ops/pre-pr.sh. A merge in step 1
# that changes dev/varka_ops reruns the merged copy with --no-merge, appending to the same log.
# PRE_PR_DRY_SINCE=<rev> makes a dry run of the full gate decide from that commit instead of the
# last stamp, to check the decision on older history.
# On success it writes $VARKA_OPS_HOME/stamps/<dir> with HEAD, and appends "<sha> <time> <mode>"
# to stamps/<dir>.history (mode smoke, full, merge-only or tree-equal:<sha>), where the merge-only
# check and step 1a find the earlier stamps; open-pr.sh, push-ci.sh and push-no-ci.sh refuse a
# head without the stamp, of either mode. Log: logs/pre-pr-<dir>.log
set -u
. "$(dirname "$0")/common.sh"
[ $# -ge 1 ] || { echo "usage: pre-pr.sh <worktree> [--full] [--no-merge] [-j N]"; exit 2; }
w=$(ops_worktree "$1"); shift
ops_own_copy "$w" "$0"
args=("$@")
merge=1; J=4; FULL=0
while [ $# -gt 0 ]; do
  case $1 in
    --full) FULL=1;;
    --no-merge) merge=0;;
    -j) [ $# -ge 2 ] || { echo "pre-pr: -j needs a number"; exit 2; }; J=$2; shift;;
  esac
  shift
done
DRY=${PRE_PR_DRY:-0}
n=$(basename "$w"); L=$OPS/logs/pre-pr-$n.log
# a dry run leaves the log alone: a live gate for the same worktree may be writing it, and so
# does the rerun after a merge that changed this script (step 1)
[ "$DRY" = 1 ] || [ "${PRE_PR_RERUN:-0}" = 1 ] || : > "$L"
export SPARK_LOCAL_IP=127.0.0.1 PATH=$VENV/bin:$PATH VARKA_HEAVY_LOCK=none
cd "$w" || { echo "pre-pr: no worktree $w"; exit 2; }
# regen and the push check leave a stray untracked file `none` (VARKA_HEAVY_LOCK=none); remove it
# on any exit
[ "$DRY" = 1 ] || trap 'rm -f "$w/none"' EXIT
say() { echo "pre-pr: $*"; [ "$DRY" = 1 ] || echo "pre-pr: $*" >> "$L"; }
die() { say "FAILED at $*"; exit 1; }
would() { echo "pre-pr (dry): would $*"; }

# The files a merge-only re-gate may carry: plans, prose and the generated files. The matrix's
# skip list is hand-written and decides which arm failures pass, so it counts as code.
NONCODE='^sql/varka/plans/|\.md$|^sql/varka/(coverage|emitted_bytes|width_audit)\.json$'
NONCODE+='|^sql/varka/[^/]*\.tsv$|^sql/varka/matrix/[^/]*\.tsv$|^sql/varka/fuzz/types\.tsv$'
code_files() { grep -vE "$NONCODE" | grep -vE '^$|^sql/varka/matrix/skips\.tsv$'; }
SWEEP=${PRE_PR_SWEEP:-}
case $SWEEP in ''|all) ;; *) echo "pre-pr: PRE_PR_SWEEP is empty or all, not $SWEEP"; exit 2;; esac
# a forced sweep is the full gate's
if [ "${PRE_PR_FULL:-0}" = 1 ] || [ "$SWEEP" = all ]; then FULL=1; fi
# the width audit's probe budget in the regen (step 2), checked before anything runs
audit_s=${PRE_PR_WIDTH_AUDIT_TIMEOUT:-2400}
[[ $audit_s =~ ^[1-9][0-9]*$ ]] \
  || { echo "pre-pr: PRE_PR_WIDTH_AUDIT_TIMEOUT is whole seconds, not $audit_s"; exit 2; }
TE=${PRE_PR_TREE_EQUAL:-}
[ -z "$TE" ] || git rev-parse --verify -q "$TE^{commit}" > /dev/null \
  || { echo "pre-pr: PRE_PR_TREE_EQUAL names no commit: $TE"; exit 2; }
short() { echo "$*" | tr '\n' ' ' | cut -c1-200; }

# why_full <commit>: why the commit needs the full gate; nothing when it may be merge-only. A merge
# qualifies when its second parent is on origin/master and its code files are exactly what git's
# own merge of its parents writes, which catches a hand-resolved code conflict and an evil merge
# alike; any other commit qualifies when it touches no code file.
why_full() {
  local c=$1 p auto files
  read -r -a p <<< "$(git rev-list --parents -n1 "$c")"
  if [ ${#p[@]} -gt 2 ]; then
    [ ${#p[@]} = 3 ] || { echo "${c:0:11} merges more than two parents"; return; }
    git merge-base --is-ancestor "${p[2]}" origin/master \
      || { echo "${c:0:11} merges ${p[2]:0:11}, which is not on origin/master"; return; }
    auto=$(git merge-tree --write-tree "${p[1]}" "${p[2]}" 2>/dev/null | head -1)
    [ -n "$auto" ] || { echo "${c:0:11}: git merge-tree failed"; return; }
    files=$(git diff --name-only --no-renames "$auto" "$c" | code_files)
    [ -z "$files" ] || echo "${c:0:11} is a merge whose code differs from git's: $(short "$files")"
  else
    files=$(git diff-tree --no-commit-id -r --name-only --no-renames "$c" | code_files)
    [ -z "$files" ] || echo "${c:0:11} changes code: $(short "$files")"
  fi
}

# prev_stamp: the newest stamp of the full gate this worktree earned that lies on HEAD's
# first-parent line. A smoke stamp ran no sweep, so the merge-only check must not count from it:
# the history's lines of another mode count, and stamps/<dir> only when the history lacks it.
prev_stamp() {
  local s c fp h=$OPS/stamps/$n.history
  fp=$(git rev-list --first-parent HEAD)
  c=$(cat "$OPS/stamps/$n" 2>/dev/null)
  for s in $([ -z "$c" ] || grep -q "^$c " "$h" 2>/dev/null || echo "$c"
             tac "$h" 2>/dev/null | awk '$3 != "smoke" {print $1}'); do
    echo "$fp" | grep -qx "$s" && { echo "$s"; return; }
  done
}

# pick_suites <base> <what>: the suites the branch adds or changes since <base>, by simple name,
# comma-separated: cat_s for catalyst's, sql_s for sql/core's, and VarkaMatrixSuite when the
# option table or the matrix's classes change, since that suite checks them (the smoke test's
# step 4 and the full gate's step 5; dev/varka_matrix_scope.py keeps the same rule for CI).
pick_suites() {
  ch=$(git diff --name-only --no-renames --diff-filter=AM "$1" HEAD)
  cat_s=$(suites sql/catalyst/src/test); sql_s=$(suites sql/core/src/test)
  if echo "$ch" | grep -qE 'codegen/varka/VarkaEmitOption(s)?\.java$|codegen/varka/VarkaMatrix'
  then
    cat_s=$(echo "$cat_s,VarkaMatrixSuite" | tr ',' '\n' | grep -v '^$' | sort -u | paste -sd, -)
    say "options changed: VarkaMatrixSuite joins the $2"
  fi
}
suites() {
  echo "$ch" | grep -E "^$1/.*Suite\.(scala|java)$" | sed -E 's#.*/##; s#\.(scala|java)$##' \
    | sort -u | paste -sd, -
}

# coverage_reader_cmd <changed files> <catalyst suites already picked>: the testOnly command for
# VarkaCoverageCompositionFuzzSuite's per-row tests when the branch changes the coverage rows, or
# nothing. A row added to VarkaCoverageSuite is checked by other suites that read the same table:
# #1907 (1 Dec 2026) broke this suite's one-filtered-type rule, and only CI's Build ran it. It is
# one of about a dozen readers (VarkaGroupingBoundSuite, VarkaFarDaySuite, the differential and
# golden-corpus suites, ...), all still CI's; this one is run because its checks are table-wide
# rules a new row can break whatever its kernel does. The filters pick the rule tests, the random
# projections' and conjunctions' fuse-or-decline checks and VARKA-276's per-row kernel check.
# The suite also runs all of its tests once in a JVM of its own, whatever the filters, so the
# command costs about 85 s of the laptop's time end to end (339d2's run, 1 Dec 2026), most of it
# the suite's C2 and wide random-projection kernel tests.
coverage_reader_cmd() {
  echo "$1" | grep -qE '/VarkaCoverage(Suite|Rows)\.scala$|^sql/varka/coverage\.json$' || return 0
  echo ",$2," | grep -q ',VarkaCoverageCompositionFuzzSuite,' && return 0
  echo "catalyst/testOnly *.VarkaCoverageCompositionFuzzSuite -- -z \"every coverage row\"\
 -z \"coverage rows are fused or declined in bytes\" -z \"coverage predicates are fused\"\
 -z \"decimal slots\" -z \"every known composition failure\""
}

if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
  [ "$DRY" = 1 ] || die "start: the worktree has uncommitted changes"
  echo "pre-pr (dry): the worktree has uncommitted changes; a real run stops here"
fi

# 1. merge. A dry run predicts it with git merge-tree; pending holds why that merge, made by hand,
# would need the full gate.
pending=""; clean_merge=0
if [ $merge = 1 ] && [ "$DRY" = 1 ]; then
  m=$(git rev-parse --short origin/master)
  mt=$(git merge-tree --write-tree --name-only HEAD origin/master 2>/dev/null); rc=$?
  if git merge-base --is-ancestor origin/master HEAD; then
    echo "pre-pr (dry): master $m already merged (origin/master as last fetched)"
  elif [ $rc = 0 ]; then
    would "merge master $m: clean"; clean_merge=1
  elif [ $rc != 1 ]; then
    would "merge master $m, which git merge-tree could not predict"
    pending="the merge of master could not be predicted"
  else
    cf=$(echo "$mt" | sed -n '2,/^$/p' | grep -v '^$')
    would "stop at the merge of master $m: conflicts in $(short "$cf")"
    if [ -n "$(echo "$cf" | code_files)" ]; then
      pending="the merge of master conflicts in code: $(short "$(echo "$cf" | code_files)")"
    else
      echo "pre-pr (dry): every conflict is a plan, prose or generated file; resolved by hand," \
        "the merge stays merge-only"
    fi
  fi
elif [ $merge = 1 ]; then
  git fetch -q origin master || die "fetch"
  if git merge-base --is-ancestor origin/master HEAD; then
    say "master $(git rev-parse --short origin/master) already merged"
  else
    git merge -q --no-edit -m "Merge origin/master into $(git branch --show-current)

$TRAILER" origin/master >> "$L" 2>&1 \
      || { git diff --name-only --diff-filter=U; die "merge: conflict; resolve, commit, rerun"; }
    say "merged master $(git rev-parse --short origin/master)"
    # git replaces a file it merges rather than rewriting it, so this process still runs the
    # copy it started with; when the merge changed the gate's scripts, run the merged copy
    if ! git diff --quiet HEAD^1 HEAD -- dev/varka_ops; then
      say "the merge changed dev/varka_ops; rerunning its merged copy with --no-merge"
      PRE_PR_RERUN=1 exec "$w/dev/varka_ops/pre-pr.sh" "$w" "${args[@]}" --no-merge
    fi
  fi
fi

# 1a. the tree-equal path (24 Nov 2026). PRE_PR_TREE_EQUAL=<sha> names a commit this worktree's
# full gate already passed (a line of stamps/<dir>.history whose mode is full). It serves a
# stacked branch whose parent squash-merged after a rehearsed merge of the two had passed the full
# gate: when HEAD, after the merge above, holds exactly that commit's tree and contains
# origin/master, there is nothing new to check, so the gate logs the match and stamps HEAD with the
# mode
# "tree-equal:<sha>". In any other case it says why and runs the gate. A dry run ignores it, and
# PRE_PR_FULL=1 or PRE_PR_SWEEP=all overrides it.
if [ -n "$TE" ] && [ "$DRY" != 1 ]; then
  te=$(git rev-parse "$TE^{commit}")
  if [ "${PRE_PR_FULL:-0}" = 1 ] || [ "$SWEEP" = all ]; then
    say "tree-equal: ignored, PRE_PR_FULL=1 or PRE_PR_SWEEP=all asks for the gate; running it"
  elif ! grep -qE "^$te [^ ]+ full$" "$OPS/stamps/$n.history" 2>/dev/null; then
    say "tree-equal: ${te:0:11} never passed the full gate here; running the gate"
  elif [ "$(git rev-parse "HEAD^{tree}")" != "$(git rev-parse "$te^{tree}")" ]; then
    say "tree-equal: HEAD's tree differs from ${te:0:11}'s" \
      "($(git diff --name-only "$te" HEAD | head -5 | paste -sd' ' -)); running the gate"
  elif ! git merge-base --is-ancestor origin/master HEAD; then
    say "tree-equal: HEAD lacks origin/master; running the gate"
  else
    git rev-parse HEAD > "$OPS/stamps/$n"
    echo "$(git rev-parse HEAD) $(date +%F_%H:%M) tree-equal:${te:0:11}" >> "$OPS/stamps/$n.history"
    say "tree-equal to stamped ${te:0:11}: no step run; passed on $(git rev-parse --short HEAD)"
    exit 0
  fi
fi

# 1b. the registries. R1 reads the test registries and matches as text; R2-R4 wait for step 4,
# since the regen fixes what R3 would report now. A caller's VARKA_PUSH_CHECK_SKIP=R1 holds
# here too.
if [ "$DRY" = 1 ]; then would "run dev/varka_push_check.py's R1 text check"
else
  VARKA_PUSH_CHECK_SKIP="R2,R3,R4,${VARKA_PUSH_CHECK_SKIP:-}" \
    python3 dev/varka_push_check.py --no-jvm --dry-run >> "$L" 2>&1 \
    || die "the push check's R1 text check (see $L)"
  say "R1 text check passed"
fi

# The smoke test, steps 2-5 (28 Nov 2026): the checks that need no JVM, then one sbt session
# that compiles the modules the branch touches and runs the suites it adds or changes, once.
if [ $FULL = 0 ]; then
  base=$(git merge-base HEAD origin/master)
  own=$(git diff --name-only --no-renames "$base" HEAD)
  # 2. the no-JVM checks. The push check's --no-jvm runs its findings and its steps, the
  # pre-commit rules over the range and the size cap among them, and none of its suites.
  if [ "$DRY" = 1 ]; then
    would "run dev/varka_push_check.py --no-jvm (findings, pre-commit over the range, plan lint," \
      "quote and census checks, size cap) and dev/agent_docs_lint.py --strict"
  else
    python3 dev/varka_push_check.py --no-jvm >> "$L" 2>&1 \
      || die "the push check's no-JVM rules (see $L)"
    say "push check, no JVM: passed ($(grep -o 'pull request size: [0-9]* counted lines' "$L" \
      | tail -1))"
    python3 dev/agent_docs_lint.py --strict >> "$L" 2>&1 || die "agent docs lint (see $L)"
    say "agent docs lint passed"
  fi
  # 3. the modules: sql depends on catalyst, and catalyst on the engine, so a change to the main
  # code of either, or to the build, compiles sql's tests too
  eng=0 cat=0 sq=0
  echo "$own" | grep -qE '^sql/varka/engine/src/test/' && eng=1
  echo "$own" | grep -qE '^sql/catalyst/src/test/' && cat=1
  echo "$own" | grep -qE '^sql/core/src/' && sq=1
  echo "$own" | grep -qE '^sql/(catalyst|varka/engine)/src/main/|^project/|(^|/)pom\.xml$' \
    && cat=1 sq=1
  # 4. the suites, as testOnly patterns of their simple names: the ones the branch adds or
  # changes, and the ones the push check's R1 (the IR's registries) and R2 (a removed reason a
  # test still pins) choose, read off its dry run (no JVM). R3's generated-file suites are left to
  # CI's Build, which checks those files.
  pick_suites "$base" "smoke test's suites"
  picked=$(VARKA_PUSH_CHECK_SKIP="R3,R4,${VARKA_PUSH_CHECK_SKIP:-}" \
    python3 dev/varka_push_check.py --no-jvm --dry-run 2>&1 | sed -n 's/^suites: //p' \
    | tr ',' '\n' | grep -E '\(([^)]*\+)?R[12](\+[^)]*)?\)' | sed -E 's/^ *//; s/ .*//')
  add() { echo "$1,$2" | tr ',' '\n' | grep . | sort -u | paste -sd, -; }
  for suite in $picked; do
    f=$(git ls-files "sql/*/src/test/*/$suite.scala" "sql/*/src/test/*/$suite.java" | head -1)
    case $f in
      sql/catalyst/*) cat_s=$(add "$cat_s" "$suite");;
      sql/core/*) sql_s=$(add "$sql_s" "$suite");;
    esac
  done
  [ -z "$picked" ] || say "the push check's R1 and R2 choose: $(echo "$picked" | paste -sd' ' -)"
  [ -z "$cat_s" ] || cat=1
  [ -z "$sql_s" ] || sq=1
  cmds=()
  [ $eng = 0 ] || cmds+=(engine/Test/compile)
  [ $cat = 0 ] || cmds+=(catalyst/Test/compile)
  [ $sq = 0 ] || cmds+=(sql/Test/compile)
  [ -z "$cat_s" ] || cmds+=("catalyst/testOnly $(echo "$cat_s" | sed 's/^/*./; s/,/ *./g')")
  [ -z "$sql_s" ] || cmds+=("sql/testOnly $(echo "$sql_s" | sed 's/^/*./; s/,/ *./g')")
  # 4, the coverage reader: see coverage_reader_cmd
  cov=$(coverage_reader_cmd "$own" "$cat_s")
  if [ -n "$cov" ]; then
    cmds+=("$cov")
    [ $cat = 1 ] || { cat=1; cmds=(catalyst/Test/compile "${cmds[@]}"); }
    say "coverage rows changed: VarkaCoverageCompositionFuzzSuite's per-row tests join the run"
  fi
  if [ ${#cmds[@]} = 0 ]; then
    say "no module of catalyst, sql or the engine changed and no suite: nothing compiled or run"
  elif [ "$DRY" = 1 ]; then
    would "run one sbt session: build/sbt -batch$(printf " '%s'" "${cmds[@]}")"
  else
    say "sbt: ${cmds[*]}"
    build/sbt -batch "${cmds[@]}" >> "$L" 2>&1 \
      || { grep -E "\*\*\* FAILED|\[error\]" "$L" | head -20; die "sbt: ${cmds[*]} (see $L)"; }
    say "compile and suites passed"
  fi
  # 4d. the bounded declaration check (VARKA-746): the configuration-gated assertions a stale
  # skips line, a baseline class or an undeclared decline trips, run only for the suites and
  # configurations the diff touches, and only until PRE_PR_DECL_TIMEOUT.
  if [ "$DRY" = 1 ]; then
    "$OPS_DIR/decl-gate.sh" "$w" --base "$base" --dry
  else
    "$OPS_DIR/decl-gate.sh" "$w" --base "$base" --log "$L" \
      || die "the declaration check (see $OPS/logs/decl-gate-$n.log)"
    say "declaration check passed or said what it left unchecked"
  fi
  # 5. no regeneration: CI's Build checks the generated files are current
  inputs=$(ops_regen_inputs "$w")
  [ -z "$inputs" ] || say "regen not run: the branch changes inputs of the generated files" \
    "($(echo "$inputs" | grep -c .) file(s), first $(echo "$inputs" | head -1)); if CI's" \
    "Build reports them stale, run dev/varka_regen_generated.sh --all and commit what it" \
    "changes with a subject that starts \"Regenerate the generated files\" (review-covers.sh)"
  mode=smoke
  if [ "$DRY" = 1 ]; then echo "pre-pr (dry): would stamp HEAD ($mode)"; exit 0; fi
  rm -f none
  git rev-parse HEAD > "$OPS/stamps/$n"
  echo "$(git rev-parse HEAD) $(date +%F_%H:%M) $mode" >> "$OPS/stamps/$n.history"
  say "passed on $(git rev-parse --short HEAD) (smoke test; --full runs the full gate)"
  exit 0
fi

# 2. regen. A branch whose own changes touch no input of the generated files cannot leave them
# stale (master's are kept current at each merge), so its regen, whose width audit alone can take
# an hour on a laptop, is skipped (23 Nov 2026); ops_regen_inputs in common.sh says what an input
# is.
# The width audit's probes may take childTimeoutSeconds each, 600 s unless set. Beside a second
# gate they ran past it (23 Nov 2026: the 30-standins, 611 and 343b2a gates); 2400 s is what
# 103a2's regen used, and passed. JDK_JAVA_OPTIONS reaches the forked test JVM, and is set for the
# regen alone, so extra-gate and the sweep do not inherit it.
audit_opt=-Dvarka.widthAudit.childTimeoutSeconds=$audit_s
regen_jopts=${JDK_JAVA_OPTIONS:+$JDK_JAVA_OPTIONS }$audit_opt
inputs=$(ops_regen_inputs "$w")
if [ "$DRY" = 1 ]; then
  if [ -z "$inputs" ] && [ "${PRE_PR_FORCE_REGEN:-0}" != 1 ]; then
    would "skip the regen (no input of the generated files changed) and run the census check"
  else
    would "run dev/varka_regen_generated.sh --all with $audit_opt added to JDK_JAVA_OPTIONS" \
      "and commit what it changes"
  fi
else
  if [ -z "$inputs" ] && [ "${PRE_PR_FORCE_REGEN:-0}" != 1 ]; then
    say "regen skipped: the branch changes no input of the generated files" \
      "(PRE_PR_FORCE_REGEN=1 forces it)"
    python3 dev/varka_census.py --check >> "$L" 2>&1 || die "census check (see $L)"
  else
    JDK_JAVA_OPTIONS=$regen_jopts dev/varka_regen_generated.sh --all >> "$L" 2>&1 \
      || die "regen (see $L)"
  fi
  rm -f none
  if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
    git add -u && git commit -q -m "Regenerate the generated files after merging master

$TRAILER" >> "$L" 2>&1 || die "regen commit"
    say "regen changed files; committed $(git rev-parse --short HEAD)"
  else say "regen: nothing changed"; fi
fi

# The merge-only decision, made after this run's own merge and regen commit.
mode=full; prev=$(prev_stamp)
if [ "$DRY" = 1 ] && [ -n "${PRE_PR_DRY_SINCE:-}" ]; then
  prev=$(git rev-parse "$PRE_PR_DRY_SINCE") || exit 2
fi
if [ "${PRE_PR_FULL:-0}" = 1 ] || [ "$SWEEP" = all ]; then why="PRE_PR_FULL=1 or PRE_PR_SWEEP=all"
elif [ -z "$prev" ]; then why="no earlier stamp on HEAD's first-parent line"; prev=none
else
  why=$(for c in $(git rev-list --first-parent "$prev..HEAD"); do why_full "$c"; done
        [ -z "$pending" ] || echo "$pending")
  [ -n "$why" ] || mode="merge-only"
fi
if [ $mode = full ]; then
  say "full gate (last stamp ${prev:0:11}): $(echo "$why" | head -3 | paste -sd';' -)"
else
  say "merge-only since ${prev:0:11}: $(git rev-list --first-parent --count "$prev..HEAD")" \
    "commit(s) of merges, plans, prose or generated files$([ $clean_merge = 0 ] \
    || echo ", and the merge this run would make")"
fi

base=$(git merge-base HEAD origin/master)
own=$(git diff --name-only --no-renames "$base" HEAD)
# A merge-only re-gate compiles the tests the skipped sweep's build would have: sql's, which hold
# catalyst's too, so master's sql code that calls a catalyst API the branch changed compiles.
mods=""
echo "$own" | grep -qE '^sql/(catalyst|core)/' && mods=sql
if [ $mode = merge-only ] && [ -n "$mods" ]; then
  if [ "$DRY" = 1 ]; then would "run build/sbt $mods/Test/compile"
  else
    build/sbt -batch "$mods/Test/compile" >> "$L" 2>&1 || die "$mods/Test/compile (see $L)"
    say "$mods/Test/compile passed"
  fi
fi

# 3, 4. the extra gate and the push check
if [ "$DRY" = 1 ]; then would "run extra-gate.sh, then dev/varka_push_check.py"
else
  "$OPS_DIR/extra-gate.sh" "$w" | tee -a "$L" | grep -q "extra-gate: passed" \
    || die "extra-gate (see $OPS/logs/extra-gate-$n.log)"
  say "extra-gate passed"
  python3 dev/varka_push_check.py >> "$L" 2>&1 || die "push check (see $L)"
  rm -f none
  say "push check passed ($(grep -o 'pull request size: [0-9]* counted lines[^,]*' "$L" | tail -1))"
fi

# 4b. the skip-line recheck (24 Nov 2026), in a merge-only re-gate too. A clean merge of master
# keeps a branch's old green matrix, but master's skip-list edits, or its coverage rows, can make
# a line stale that no matrix has run with the branch: #1644 re-added a line #1643 had deleted,
# both merged clean, and #1693's option matrix failed it. So every sql/varka/matrix/skips.tsv
# line added or deleted since the last stamp (with none, since the merge base) reruns its suite
# under its configuration, and so does every line on which HEAD differs from origin/master: master
# never ran its matrix with that line, and the branch's matrix may predate the merge (b135: #1644's
# head carried a line master had deleted). A line both sides carry is master's to keep true. A dry
# run reads the merge it predicts. A deleted line whose configuration names an option that
# VarkaEmitOption.java and VarkaMatrixRuns.java no longer declare went with that option and is not
# rerun. A stale or failing line fails the gate here. (Until #1695, VarkaGroupingBoundSuite also
# reran under driverOutputTable=false on each change of coverage.json; its verdict no longer
# depends on the coverage table's draw, row 644.)
tab=$'\t'
from=$base
[ -z "$prev" ] || [ "$prev" = none ] || from=$prev
to=HEAD
[ "$DRY" = 1 ] && [ $clean_merge = 1 ] && to=$(echo "$mt" | head -1)
skips=sql/varka/matrix/skips.tsv
declared() {
  local k
  for k in $(echo "$1" | tr ',' ' ' | sed 's/=[^ ]*//g'); do
    git grep -q "\"$k\"" -- 'sql/*/src/*/VarkaEmitOption.java' 'sql/*/src/*/VarkaMatrixRuns.java' \
      || return 1
  done
}
sk=$(for f in "$from" origin/master; do git diff -U0 --no-renames "$f" "$to" -- "$skips"; done \
  | grep -E '^[-+][^-+#]' | cut -f1,2 | sort -u)
gone=$(echo "$sk" | grep '^-' | cut -c2- | while IFS=$tab read -r cfg suite; do
  declared "$cfg" || printf '%s\t%s\n' "$cfg" "$suite"; done)
[ -z "$gone" ] || say "skip recheck: not rerun, their options are gone: $(short "$gone")"
sk=$(echo "$sk" | cut -c2- | grep -vxF -f <(echo "$gone" | grep . || echo $'\x01'))
sk=$(echo "$sk" | grep -v '^$' | sort -u)
if [ -n "$sk" ]; then
  while IFS=$tab read -r cfg suite; do
    [ -n "$suite" ] || continue
    f=$(git ls-files "sql/*/src/test/*/$suite.scala" "sql/*/src/test/*/$suite.java" | head -1)
    case $f in
      sql/catalyst/*) m=catalyst;;
      sql/core/*) m=sql;;
      *) say "skip recheck: $suite has no catalyst or sql source; not rerun"; continue;;
    esac
    if [ "$DRY" = 1 ]; then would "recheck the skip line: $suite under $cfg ($m)"; continue; fi
    say "skip recheck: $suite under $cfg ($m)"
    dev/varka_matrix.sh --module "$m" --config "$cfg" --suites "$suite" \
      --out target/pre-pr-skip-recheck >> "$L" 2>&1 \
      || { grep -E "FAILED|stale entry" "$L" | tail -6
           die "skip recheck: $suite under $cfg (see $L)"; }
  done <<< "$sk"
  [ "$DRY" = 1 ] || say "skip recheck passed ($(echo "$sk" | grep -c .) line(s))"
fi

stamp() {
  if [ "$DRY" = 1 ]; then echo "pre-pr (dry): would stamp HEAD ($mode)"; exit 0; fi
  git rev-parse HEAD > "$OPS/stamps/$n"
  echo "$(git rev-parse HEAD) $(date +%F_%H:%M) $mode" >> "$OPS/stamps/$n.history"
  say "passed on $(git rev-parse --short HEAD)"
  exit 0
}
# 4c. the coverage reader (coverage_reader_cmd), in its own sbt session, in a merge-only
# re-gate too: master's rows can meet the branch's.
cov=$(coverage_reader_cmd "$own" "")
if [ -n "$cov" ]; then
  if [ "$DRY" = 1 ]; then would "run: build/sbt -batch '$cov'"
  else
    say "coverage rows changed: $cov"
    build/sbt -batch "$cov" >> "$L" 2>&1 \
      || { grep -E "\*\*\* FAILED|\[error\]" "$L" | head -20; die "coverage reader (see $L)"; }
  fi
fi

if [ $mode = merge-only ]; then say "arm sweep skipped: merge-only since $prev"; stamp; fi

# 5. the arm sweep
pick_suites "$base" sweep
# The options the branch adds or changes: every identifier on a changed line of the option table,
# the options record or the matrix's configuration list. A configuration is chosen when its own
# option, or another name in it (denseValidityOnce=false,validityByBitmap=false,...), is one of
# them.
optf=$(echo "$own" | grep -E 'codegen/varka/(VarkaEmitOptions?|VarkaMatrixRuns)\.java$')
words=""
if [ -n "$optf" ]; then
  # shellcheck disable=SC2086  # one path a word
  words=$(git diff -U0 --no-renames "$base" HEAD -- $optf | grep -E '^[-+]' \
    | grep -vE '^(\+\+\+|---) ' | grep -oE '[A-Za-z_][A-Za-z0-9_]*' | sort -u)
fi
# choose <configurations-file>: sets cfgs, one a line, and how, why they were chosen
choose() {
  local c pair always="" named=""
  if [ "$SWEEP" = all ]; then
    cfgs=$(cat "$1"); how="every configuration (PRE_PR_SWEEP=all)"; return
  fi
  while read -r c; do
    [ -n "$c" ] || continue
    if [ "$c" = useAVX=2 ] || [ "$c" = useAVX=3 ]; then always="$always $c"; continue; fi
    for pair in ${c//,/ }; do
      echo "$words" | grep -qx "${pair%%=*}" && { named="$named $c"; break; }
    done
  done < "$1"
  if [ -n "$optf" ] && [ -z "$named" ]; then
    cfgs=$(cat "$1"); how="every configuration: the option files changed but name no option"
    return
  fi
  # shellcheck disable=SC2086  # split the space-separated lists
  cfgs=$(printf '%s\n' $always $named)
  if [ -z "$cfgs" ]; then cfgs=$(cat "$1"); how="every configuration: none chosen"; return; fi
  how="the defaults; useAVX=2, useAVX=3 always"
  [ -z "$named" ] \
    || how="$how; named on changed lines of $(echo "$optf" | sed 's#.*/##' | paste -sd, -):$named"
}
swept=0
for m in catalyst sql; do
  s=$cat_s; [ $m = sql ] && s=$sql_s
  [ -n "$s" ] || continue
  out=target/pre-pr-sweep-$m
  if [ "$DRY" = 1 ]; then
    # this worktree's last list only: another worktree's is of another branch, which may add or
    # lack an option (the real run lists its own after the build)
    list=""
    [ -s "$out/configurations" ] && list=$w/$out/configurations
    if [ -z "$list" ]; then
      would "sweep $m: $s (no configuration list in $w/$out yet; the real run lists it)"
      continue
    fi
    choose "$list"
    would "sweep $m: $s; $(echo "$cfgs" | grep -c .) of $(grep -c . "$list") configurations" \
      "($how; list from $list):"
    echo "$cfgs" | paste -sd' ' - | fold -s -w 96 | sed 's/^/    /'
    continue
  fi
  if [ "$SWEEP" = all ]; then
    say "arm sweep, $m: $s (every configuration, PRE_PR_SWEEP=all, -j $J)"
    run=(--all)
  else
    # --list builds and writes $out/configurations; the sweep then reuses that build
    dev/varka_matrix.sh --list --module $m --out $out >> "$L" 2>&1 \
      || die "listing the configurations, $m (see $L)"
    choose "$out/configurations"
    say "arm sweep, $m: $s; $(echo "$cfgs" | grep -c .) of" \
      "$(grep -c . "$out/configurations") configurations ($how), -j $J"
    say "  configurations: $(echo "$cfgs" | paste -sd' ' -)"
    run=(--skip-build)
    while read -r c; do [ -z "$c" ] || run+=(--config "$c"); done <<< "$cfgs"
  fi
  dev/varka_matrix.sh "${run[@]}" -j "$J" --module $m --suites "$s" --out $out >> "$L" 2>&1 \
    || { sed -n '/^configuration/,$p' "$L" \
           | grep -E "FAILED|stale|^ *[a-zA-Z].* [1-9][0-9]* +[0-9]+ +[0-9]+ +[1-9]" | head -20
         die "arm sweep $m (see $L)"; }
  swept=1
done
if [ "$DRY" != 1 ]; then
  [ $swept = 1 ] || say "arm sweep: the branch adds or changes no suite; nothing swept" \
    "(a main-code-only change: name its suites and run varka_matrix.sh --all --suites by hand)"
  rm -f none
elif [ -z "$cat_s$sql_s" ]; then
  echo "pre-pr (dry): no suite added or changed; nothing to sweep"
fi
stamp
