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
# decl-gate.sh <worktree> [--log FILE] [--base REV] [--dry]
#
# The bounded declaration check the smoke gate runs after its sbt suites (VARKA-746). A branch
# that edits a declaration - a line of sql/varka/matrix/skips.tsv, sql/varka/coverage.json, a
# benchmark's Fusion class, VarkaAnsiForm's DECLINED or VarkaDomains' FILTER_DECLINED - can leave
# the declaration and the code disagreeing, and CI then reddens on the option matrix or the Build
# after 40 minutes. This check runs that disagreement locally:
#
# 1. The trigger. It runs, on by default, when the branch touches sql/varka/matrix/skips.tsv,
#    sql/varka/coverage.json, a decimal or math compiler, or a decimal or math suite. Any other
#    branch - a plan, prose or a docs-only change - says why and costs seconds. PRE_PR_DECL=0
#    turns it off.
# 2. The suites, from three sources: dev/varka_matrix_scope.py BASE HEAD --suites, the changed
#    scope the option matrix's workflow uses; the suites named on the skips.tsv lines the branch
#    adds or removes; and the suites that reference a changed test declaration file by its simple
#    name (git grep), since a benchmark's Fusion class or a declined list is declared outside its
#    suite. Only suites the runner discovers (Varka*Suite, a Java one with @VarkaSuite) are kept.
# 3. The configurations, from skips.tsv alone: a selected suite runs under exactly the
#    configurations whose lines name it, plus the defaults. A configuration the matrix does not
#    list (a platform run, isa=arm or isa=w128) is not rerun here and is named on stdout. The
#    defaults run goes first, since the baseline-class and strict-decline assertions live there
#    and must not be left behind a cap spent on a heavy suite's many configurations.
# 4. The run, through dev/varka_matrix.sh with the matrix's own harness, so the harness's
#    assertions decide: a stale skips line, a baseline class the plan no longer has, an undeclared
#    decline. This script reads the runner's exit status and prints its findings; it detects
#    nothing itself. A run that starts no JVM fails, so a suite the runner silently drops cannot
#    pass.
# 5. The cap, PRE_PR_DECL_TIMEOUT whole seconds (default 900) over the whole check, build
#    included. When it is reached the script stops and says on stdout and in the log how many
#    configurations it did not check; it never passes silently. It also appends to the gate's own
#    log with --log.
#
# PRE_PR_DECL_J sets the matrix's -j (default 2, a declaration check is not the whole matrix).
# Exit: 0 passed or cap reached with the count printed, 1 a declaration failed or a run started
# nothing, 2 usage.
set -u
. "$(dirname "$0")/common.sh"
[ $# -ge 1 ] || { echo "usage: decl-gate.sh <worktree> [--log FILE] [--base REV] [--dry]"; exit 2; }
w=$(ops_worktree "$1"); shift
LOG=""; BASE=""; DRY=0
while [ $# -gt 0 ]; do
  case $1 in
    --log) [ $# -ge 2 ] || exit 2; LOG=$2; shift;;
    --base) [ $# -ge 2 ] || exit 2; BASE=$2; shift;;
    --dry) DRY=1;;
    *) echo "decl-gate: unknown argument: $1"; exit 2;;
  esac
  shift
done
cd "$w" || { echo "decl-gate: no worktree $w"; exit 2; }
export SPARK_LOCAL_IP=127.0.0.1
n=$(basename "$w")
OWNLOG=$OPS/logs/decl-gate-$n.log
DSTDERR=$OWNLOG
[ "$DRY" = 1 ] && DSTDERR=/dev/null
[ "$DRY" = 1 ] || : > "$OWNLOG"
say() {
  echo "decl-gate: $*"
  [ "$DRY" = 1 ] || echo "decl-gate: $*" >> "$OWNLOG"
  [ -z "$LOG" ] || echo "decl-gate: $*" >> "$LOG"
}
CAP=${PRE_PR_DECL_TIMEOUT:-900}
[[ $CAP =~ ^[1-9][0-9]*$ ]] \
  || { echo "decl-gate: PRE_PR_DECL_TIMEOUT is whole seconds, not $CAP"; exit 2; }
J=${PRE_PR_DECL_J:-2}
[[ $J =~ ^[1-9][0-9]*$ ]] || { echo "decl-gate: PRE_PR_DECL_J is a number, not $J"; exit 2; }
if [ "${PRE_PR_DECL:-1}" = 0 ]; then say "off (PRE_PR_DECL=0)"; exit 0; fi

base=${BASE:-$(git merge-base HEAD origin/master 2>/dev/null)}
[ -n "$base" ] || { say "FAILED: no merge base with origin/master"; exit 1; }
git rev-parse --verify -q "$base^{commit}" > /dev/null \
  || { say "FAILED: --base names no commit: $base"; exit 2; }
changed=$(git diff --name-only --no-renames --diff-filter=AM "$base" HEAD) \
  || { say "FAILED: git diff $base HEAD"; exit 1; }
skips=sql/varka/matrix/skips.tsv

# 1. The trigger: the declarations, the decimal/math compilers or their suites.
trigger=""
echo "$changed" | grep -qxF "$skips" \
  && trigger="the branch changes $skips"
echo "$changed" | grep -qE '^sql/varka/coverage\.json$' \
  && trigger="${trigger:+$trigger; }the branch changes sql/varka/coverage.json"
echo "$changed" | grep -qE '/(VarkaDecimal|VarkaMath)[A-Za-z]*Compiler\.java$' \
  && trigger="${trigger:+$trigger; }the branch changes a decimal or math compiler"
echo "$changed" | grep -qE '/(VarkaDecimal|VarkaMath)[A-Za-z]*Suite\.(scala|java)$' \
  && trigger="${trigger:+$trigger; }the branch changes a decimal or math suite"
if [ -z "$trigger" ]; then
  say "skipped: no skips.tsv, coverage.json, decimal/math compiler or decimal/math suite changed"
  exit 0
fi
say "runs: $trigger"

# 2a. The repository's own changed-scope selection (as the option matrix's workflow uses it).
scope=$(python3 dev/varka_matrix_scope.py "$base" HEAD --suites 2>>"$DSTDERR") \
  || { say "FAILED: dev/varka_matrix_scope.py could not list the changed suites"; exit 1; }

# 2b. The suites named on the skips.tsv lines the branch adds or removes, and every line's
# configuration, so that a removed line's suite is still run under the configuration it held.
chg_pairs=""; chg_suites=""
if echo "$changed" | grep -qxF "$skips"; then
  raw=$(git diff -U0 --no-renames "$base" HEAD -- "$skips" \
    | grep -E '^[-+][^-+#]' | sed -E 's/^[-+]//' | cut -f1,2 | sort -u)
  chg_pairs=$(echo "$raw" | grep -v '^$')
  chg_suites=$(echo "$raw" | cut -f2 | grep -v '^$' | sort -u)
fi

# 2c. The suites that reference a changed test declaration file. A benchmark's Fusion classes,
# VarkaAnsiForm.DECLINED and VarkaDomains.FILTER_DECLINED are declared outside their suites.
revdeps=""
support=$(echo "$changed" | grep -E '^sql/(catalyst|core)/src/test/.*\.(java|scala)$' \
  | grep -vE 'Suite\.(java|scala)$')
for p in $support; do
  name=$(basename "$p"); name=${name%.*}
  revdeps="$revdeps
$(git grep -l -F -e "$name" -- sql/catalyst/src/test sql/core/src/test 2>/dev/null \
    | grep -E 'Suite\.(java|scala)$' | sed -E 's#.*/##; s#\.(java|scala)$##')"
done
revdeps=$(echo "$revdeps" | grep -v '^$' | sort -u)

# Keep only the suites the runner discovers. ScaleTest's or Spark's own suites come from the
# changed scope too, and the matrix would start no JVM for them and exit 0.
runnable_suite() {
  local s=$1 f
  case $s in Varka*Suite) ;; *) return 1;; esac
  f=$(git ls-files "sql/*/src/test/*/$s.scala" "sql/*/src/test/*/$s.java" | head -1)
  [ -n "$f" ] || return 1
  case $f in
    *.scala) grep -qE '^class Varka[A-Za-z0-9]*Suite\b' "$f";;
    *.java) grep -qE '^(public )?(final )?class Varka[A-Za-z0-9]*Suite\b' "$f" \
              && grep -qE '^@VarkaSuite\b' "$f";;
    *) return 1;;
  esac
}
module_of() {
  local f
  f=$(git ls-files "sql/*/src/test/*/$1.scala" "sql/*/src/test/*/$1.java" | head -1)
  case $f in sql/catalyst/*) echo catalyst;; sql/core/*) echo sql;; *) echo "";; esac
}
sel=""
for s in $(printf '%s\n%s\n%s\n' "$scope" "$chg_suites" "$revdeps" | grep -v '^$' | sort -u)
do
  if runnable_suite "$s"; then sel="$sel$s
"; else say "not run: $s is not a suite the matrix discovers"; fi
done
sel=$(echo "$sel" | grep -v '^$' | sort -u)
if [ -z "$sel" ]; then
  say "no suite selected: $trigger names no suite the check can run"
  exit 0
fi
say "suites: $(echo "$sel" | paste -sd, -)"
mods=""
for s in $sel; do m=$(module_of "$s"); [ -n "$m" ] || continue
  case " $mods " in *" $m "*) ;; *) mods="$mods $m";; esac
done

# The suites the matrix runs under a configuration (its own list, which leaves out the suites
# whose subject is the defaults or the machine). The defaults run below runs them all.
declare -A listed=()
for m in $mods; do
  lines_out=$(dev/varka_matrix.sh --list-suites --module "$m" 2>>"$DSTDERR") \
    || { say "FAILED: could not list the $m suites"; exit 1; }
  while IFS= read -r line; do
    line=${line#@own }
    [ -n "$line" ] && listed[$m|${line##*.}]=1
  done <<< "$lines_out"
done

# 3. The configurations: every skips.tsv line naming a selected, configurable suite, at HEAD or
# on a changed line (the latter first, since it is what this branch edits).
head_pairs=$(grep -vE '^#|^$' "$skips" | cut -f1,2 | sort -u)
declare -A suites_of=()
order=()
add_pairs() {
  local cfg suite m key
  while IFS=$'\t' read -r cfg suite; do
    [ -n "$suite" ] || continue
    echo "$sel" | grep -qxF "$suite" || continue
    m=$(module_of "$suite"); [ -n "$m" ] || continue
    [ -n "${listed[$m|$suite]:-}" ] || continue
    key="$m|$cfg"
    if [ -z "${suites_of[$key]:-}" ]; then
      order+=("$key"); suites_of[$key]="$suite"
    else
      case ",${suites_of[$key]}," in *",$suite,"*) ;; *) suites_of[$key]+=",$suite";; esac
    fi
  done
}
add_pairs <<< "$chg_pairs"
add_pairs <<< "$head_pairs"

# The exact configuration names the matrix lists; a skip line under a platform (isa=arm,
# isa=w128) is a defaults run under fixed JVM flags, not a configuration, and is not rerun here.
declare -A known=()
start=$(date +%s); deadline=$((start + CAP))
run_capped() {
  local desc=$1; shift
  local rem
  rem=$((deadline - $(date +%s)))
  if [ "$rem" -le 0 ]; then say "cap reached before: $desc"; return 124; fi
  say "run $desc (budget ${rem}s)"
  timeout --signal=TERM --kill-after=30 "$rem" "$@" >> "$OWNLOG" 2>&1
  local rc=$?
  case $rc in 124|137) say "cap reached during: $desc"; return 124;; esac
  return "$rc"
}
# Print the harness's own finding lines to stdout when a run fails. The runner's exit status
# decided the failure; these lines only say what it found.
fail_report() {
  local m=$1 cfg=$2 line
  say "FAILED: the $m suites under $cfg (see $OWNLOG)"
  grep -rhoE 'stale entry in [^<"]*|is listed as [^<"]*|not on the declined list' \
    "target/pre-pr-decl-$m/runs" 2>/dev/null \
    | sed -e 's/^[[:space:]]*//' | sort -u | head -20 | while IFS= read -r line; do
      say "  $line"
    done
}
# A run that started no JVM checked nothing and must not pass: the runner exits 0 over an empty
# runs/ directory.
verify_ran() {
  find "target/pre-pr-decl-$1/runs" -name exit -print -quit 2>/dev/null | grep -q . && return 0
  say "FAILED: the runner started no JVM for the $1 suites (see $OWNLOG)"
  return 1
}
# A list build per module once, reused by --skip-build below; it costs the build, not a run. A
# dry run builds nothing, so it names every pair as if the matrix listed it.
for m in $mods; do
  out=target/pre-pr-decl-$m
  if [ "$DRY" = 1 ]; then
    for key in "${order[@]}"; do
      [ "${key%%|*}" = "$m" ] && known[$key]=1
    done
    continue
  fi
  run_capped "list the $m configurations" \
    dev/varka_matrix.sh --list --module "$m" --out "$out"
  rc=$?
  if [ "$rc" = 124 ]; then
    # The cap is a budget, not a verdict: say how much went unchecked and pass, never silently.
    n=0
    for key in "${order[@]}"; do case ${key#*|} in isa=*) ;; *) n=$((n + 1));; esac; done
    if [ "$n" -gt 0 ]; then
      say "cap hit (${CAP}s): declarations unchecked for $n configuration(s)"
    else
      say "cap hit (${CAP}s): the defaults run was not made"
    fi
    exit 0
  fi
  [ "$rc" = 0 ] || { say "FAILED: could not list the $m configurations (see $OWNLOG)"; exit 1; }
  while IFS= read -r c; do [ -n "$c" ] && known[$m|$c]=1; done < "$out/configurations"
done

# Drop pairs whose configuration the matrix does not list, naming the platforms it skipped.
drop=""; drop_n=0
kept_order=()
for key in "${order[@]}"; do
  m=${key%%|*}; cfg=${key#*|}
  # A dry run lists no configurations, so it cannot tell a platform from a matrix one; it knows
  # the platforms' prefix and names them, as the real run does, instead of running them.
  if [ "$DRY" = 1 ] && [[ $cfg == isa=* ]]; then
    case ",$drop," in *",$cfg,"*) ;; *) drop="${drop:+$drop, }$cfg";; esac
    drop_n=$((drop_n + 1)); continue
  fi
  if [ -n "${known[$key]:-}" ]; then
    kept_order+=("$key")
  else
    case ",$drop," in *",$cfg,"*) ;; *) drop="${drop:+$drop, }$cfg";; esac
    drop_n=$((drop_n + 1))
  fi
done
[ "$drop_n" = 0 ] || say "not run: $drop (not a configuration the matrix lists: a platform run" \
  "or an option the branch removed; run dev/varka_matrix.sh --platform by hand)"

# 4. The runs: the defaults first for every selected suite - the baseline classes and the strict
# decline checks live there and take one run per module - then each configuration for exactly the
# suites its lines name.
executed=0; unchecked=0; timed=0
for m in $mods; do
  suites=$(for s in $sel; do [ "$(module_of "$s")" = "$m" ] && echo "$s"; done | paste -sd, -)
  [ -n "$suites" ] || continue
  if [ "$DRY" = 1 ]; then say "would run the $m defaults: $suites"; continue; fi
  if [ "$timed" = 1 ]; then say "cap reached: the $m defaults unchecked"; continue; fi
  if run_capped "$m defaults: $suites" dev/varka_matrix.sh --skip-build --module "$m" \
      --suites "$suites" --defaults --out "target/pre-pr-decl-$m" -j "$J"; then
    verify_ran "$m" || exit 1
    executed=$((executed + 1))
  else
    rc=$?
    if [ "$rc" = 124 ]; then timed=1; continue; fi
    fail_report "$m" defaults; exit 1
  fi
done
for key in "${kept_order[@]}"; do
  m=${key%%|*}; cfg=${key#*|}; suites=${suites_of[$key]}
  if [ "$timed" = 1 ]; then unchecked=$((unchecked + 1)); continue; fi
  if [ "$DRY" = 1 ]; then say "would run the $m suites $suites under $cfg"; continue; fi
  if run_capped "$m $cfg: $suites" dev/varka_matrix.sh --skip-build --module "$m" \
      --suites "$suites" --config "$cfg" --out "target/pre-pr-decl-$m" -j "$J"; then
    verify_ran "$m" || exit 1
    executed=$((executed + 1))
  else
    rc=$?
    if [ "$rc" = 124 ]; then timed=1; unchecked=$((unchecked + 1)); continue; fi
    fail_report "$m" "$cfg"; exit 1
  fi
done
if [ "$DRY" = 1 ]; then exit 0; fi
if [ "$timed" = 1 ]; then
  # A run that never got made is not a declaration that passed.
  if [ "$unchecked" -gt 0 ]; then
    say "cap hit (${CAP}s): declarations unchecked for $unchecked configuration(s)"
  else
    say "cap hit (${CAP}s): the defaults run was not made"
  fi
fi
say "passed in $(( $(date +%s) - start ))s ($executed run(s), $unchecked unchecked)"
exit 0
