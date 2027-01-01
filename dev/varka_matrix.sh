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
# The option configuration matrix (VARKA-248 step 2, sql/varka/plans/m7/VARKA-248.md 3.2):
# the Varka suites rerun once per configuration - the emit defaults with one option changed -
# and every kernel they emit carries it.
#
#   dev/varka_matrix.sh --config cse=false             # one configuration
#   dev/varka_matrix.sh --config cse=false --config groupBudget=8 -j 2
#   dev/varka_matrix.sh --all -j 8                     # every configuration, eight at a time
#   dev/varka_matrix.sh --list                         # print the configurations and stop
#   dev/varka_matrix.sh --defaults --list-suites --module sql   # print a module's suites, no build
#   dev/varka_matrix.sh --all --skip-build             # reuse the last build and classpath
#   dev/varka_matrix.sh --all -j 8 --deadline 06:30    # start no JVM after 06:30
#   dev/varka_matrix.sh --all --shard 3/18 -j 2        # shard 3 of 18, split by measured time
#   dev/varka_matrix.sh --module sql --config cse=false --sbt-arg -Phive   # as the PR job runs
#   dev/varka_matrix.sh --module catalyst --config methodByteBudget=0 \
#     --suites VarkaEmitterLongLaneSuite --test "TEXT"   # one test of one unit
#   dev/varka_matrix.sh --defaults --split 4 -j 8 --jvm-arg -XX:MaxVectorSize=16   # as the gate
#
# The gate's options (VARKA-286): --defaults runs no configuration, only the defaults, over
# every Varka suite including those the matrix leaves out; --split N spreads each module's
# suites over N JVMs, longest first by the previous run's JUnit times, beside the JVM each suite
# that runs alone takes; --jvm-arg puts an option
# on every test JVM's command line; --out names the working directory and --build-dir the one
# holding a shared build's classpath; --suites and --skip-suites take comma-separated simple
# names.
#
# CI's options (VARKA-287): --extra-suite MODULE:CLASS adds a suite the Varka-name search does not
# find (ArrowCachedBatchSerializerSuite, Varka's without the name) to that module's run;
# --defaults-from DIR takes a finished defaults run - the runs/defaults under DIR, which the
# declining check compares fused batches with - instead of running the defaults again, and
# balances the JVMs by its JUnit times; --split-weights FILE balances them by a committed weights
# file instead (a simple suite name and its seconds a line), for a runner with no earlier run.
#
# The fanned-out matrix's options (VARKA-507): --build-only builds, lists the configurations and
# stops; --runs-only runs the configurations asked for (or, with --defaults, the defaults) and
# neither runs the defaults beside them nor reports, so that many jobs can each run a share and
# one job report on them all; --leaf-suffix S names this run's JVM directories <module>-S, so the
# shares of one configuration land side by side when their runs/ directories are merged; and
# --report-only DIR reports on the merged DIR/runs and runs nothing.
#
# One test (VARKA-707): --test TEXT runs, in every suite the run takes, only the tests whose name
# contains TEXT, as ScalaTest's -z does; VarkaSuiteRunner applies it to the JUnit suites too.
# The defaults run beside the configuration under the same filter. With --suites naming the one
# suite, a CI unit "configuration|module|suite" shrinks to its failing test. A --test run files
# its JVMs under runs-test/, not runs/, so that its partial JUnit times never weigh a later
# --split: the test's output is in target/varka-matrix/runs-test/<configuration>/<module>[-<k>]/
# run.log, its JUnit XML in junit/ there. A configuration that ran no test fails the run: TEXT
# matched no test name in the suites it took.
#
# A platform run (VARKA-505): --platform NAME, with --defaults and --jvm-arg flags, runs the
# defaults under a fixed instruction set and files the runs under runs/NAME, so that the report lists it
# beside the configurations and the defaults' own run stays alone.
#
# sbt builds once and exports the test classpath and JVM options; each configuration then runs
# as its own runner JVM (VarkaSuiteRunner: ScalaTest's Runner, then the JUnit suites) in its own
# directory under target/varka-matrix/, so parallel runs share no sbt lock, warehouse or temporary
# directory. The defaults always run too, as configuration zero: a test that fused under the
# defaults and fuses nothing under a configuration fails, unless sql/varka/matrix/skips.tsv marks
# it "declines" (see VarkaMatrix).
#
# On a laptop the runner also waits before each launch while the battery discharges below 30%,
# so an unattended run does not drain it (a charger can supply less than ten JVMs draw).
#
# The memory sanitizer (VARKA-263) is on in every test JVM, as -Dvarka.sanitizeMemory=true: each
# kernel's mappings are checked against the buffers the evaluator handed it, canaries sit past the
# buffers Varka allocates, and a suite that leaves Arrow memory allocated is aborted. --no-sanitizer
# leaves it off, for the suites that measure the JIT rather than answers, whose compiled code the
# sanitizer's branches would change. With it on, the run also fails when
# VarkaMemorySanitizerEndToEndSuite ran and cancelled a test, since a cancelled test there means
# the flag never reached the JVM.
#
# Exit status: 0 when every configuration passed, 1 otherwise; one line per configuration.

set -uo pipefail

cd "$(dirname "$0")/.."
ROOT=$(pwd)
OUT=$ROOT/target/varka-matrix
jobs=1
build=1
list=0
list_suites=0
deadline=""
modules=(sql catalyst)
shard=""
sbt_args=()
configs=()
defaults_only=0
split=1
jvm_args=()
sanitize=1
build_dir=""
only_suites=""
test_filter=""
skip_suites=""
extra_suites=()
defaults_from=""
split_weights=""
build_only=0
runs_only=0
leaf_suffix=""
platform=""
report_only=""

# The report over a run's runs/ directory: one line per configuration and what failed
# (dev/varka_matrix_report.py), then the proof that the sanitizer was on - its own suite cancels
# its tests without the flag, so any cancelled test there (JUnit's skipped) means a run that said
# it was sanitized was not. Its status is the run's.
report() {
  local runs=$1 status xml
  python3 dev/varka_matrix_report.py "$runs" sql/varka/matrix/skips.tsv
  status=$?
  if [ "$sanitize" = 1 ]; then
    while IFS= read -r xml; do
      if grep -q '<skipped' "$xml"; then
        echo "the memory sanitizer's own suite cancelled a test (${xml#"$runs/"}):" \
          "the flag did not reach the JVM"
        status=1
      fi
    done < <(find "$runs" -name 'TEST-*VarkaMemorySanitizerEndToEndSuite.xml')
  fi
  return "$status"
}

# The header is found, not numbered: a hard-coded range truncates as the comment grows.
usage() { sed -n '18,/^[^#]/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; exit "${1:-2}"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --config) configs+=("$2"); shift 2 ;;
    --all) configs+=("ALL"); shift ;;
    -j) jobs="$2"; shift 2 ;;
    --skip-build) build=0; shift ;;
    --deadline) deadline=$(date -d "$2" +%s) || exit 2
      [ "$deadline" -lt "$(date +%s)" ] && deadline=$(date -d "tomorrow $2" +%s); shift 2 ;;
    --list) list=1; shift ;;
    --list-suites) list_suites=1; shift ;;
    --module) modules=("$2"); shift 2 ;;
    --shard) shard="$2"; shift 2 ;;
    --sbt-arg) sbt_args+=("$2"); shift 2 ;;
    --defaults) defaults_only=1; shift ;;
    --split) split="$2"; shift 2 ;;
    --jvm-arg) jvm_args+=("$2"); shift 2 ;;
    --no-sanitizer) sanitize=0; shift ;;
    --out) OUT=$(realpath -m "$2"); shift 2 ;;
    --build-dir) build_dir=$(realpath -m "$2"); shift 2 ;;
    --suites) only_suites="$2"; shift 2 ;;
    --test) test_filter="$2"; shift 2 ;;
    --skip-suites) skip_suites="$2"; shift 2 ;;
    --extra-suite) extra_suites+=("$2"); shift 2 ;;
    --defaults-from) defaults_from=$(realpath -m "$2"); shift 2 ;;
    --split-weights) split_weights=$(realpath -m "$2"); shift 2 ;;
    --build-only) build_only=1; shift ;;
    --runs-only) runs_only=1; shift ;;
    --leaf-suffix) leaf_suffix="$2"; shift 2 ;;
    --platform) platform="$2"; shift 2 ;;
    --report-only) report_only=$(realpath -m "$2"); shift 2 ;;
    -h|--help) usage 0 ;;
    *) echo "unknown argument: $1" >&2; usage ;;
  esac
done
if [ -n "$report_only" ]; then
  report "$report_only/runs"
  exit $?
fi
# The JVMs' directories of this run; a --test run's own, which --split never reads.
RUNS=$OUT/runs
[ -n "$test_filter" ] && RUNS=$OUT/runs-test

# Suites whose subject is the defaults or the machine rather than an answer, so a configuration
# breaks them by construction, and suites that do all their work in a JVM they start without the
# configuration, so every configuration would rerun the defaults' work (VARKA-507). The pull
# requests' varka-scoped jobs run them all. Each name with its reason.
EXCLUDED=(
  "VarkaEmittedBytesSuite:compares the emitted bytes with the defaults' committed oracle"
  "VarkaEmitCostAuditSuite:compares the cost audit with the defaults' committed oracle"
  "VarkaEmitOptionSuite:checks the defaults themselves"
  "VarkaEmitOptionClassSuite:holds the options' local/global table, which no configuration moves"
  "VarkaMathPortFlagSuite:holds the ports' table to the options and the source, not an answer"
  "VarkaMatrixSuite:checks the matrix's own machinery, not an answer"
  "VarkaSuiteHarnessSuite:checks the JUnit face of the matrix's machinery, not an answer"
  "VarkaChildProcessSuite:checks the probe launcher on plain programs, not an answer"
  "VarkaHarnessParitySuite:checks that the answer harness plans as a session does, not an answer"
  "VarkaReachSuite:checks the matrix's reach filter, not an answer"
  "VarkaTestReachSuite:checks the matrix's record of which tests a configuration moves"
  "VarkaAssemblySuite:reads the JIT's output, not an answer"
  "VarkaWarmupEndToEndSuite:times a kernel's compilation, which a loaded machine moves"
  "VarkaNeverSlowerWarmupSuite:waits for a kernel's compilation, which a loaded machine moves"
  "VarkaTierWitnessSuite:asserts which JIT tier ran a call, which a loaded machine moves"
  "VarkaWidthAuditSuite:audits the C2 code of a probe JVM it starts without the configuration"
  "VarkaOperatorCensusSuite:counts the C2 code of probe JVMs it starts without the configuration"
  "VarkaMathBindingSuite:reads the math bindings of probe JVMs it starts without the configuration"
)

# The gate runs every suite; the matrix leaves out the ones above.
[ "$defaults_only" = 1 ] && EXCLUDED=()

# The @VarkaSuite(...) annotation of a Java file on one line, comments dropped; nothing when the
# file has none. It is read whole, from its first line to the parenthesis that closes it, since
# one with several flags wraps to stay within 100 columns: the reader counts parentheses outside
# string literals and comments, drops a line's // comment and every /* */ comment, a block one
# across lines too, so a comment or a parenthesis inside a flag ends nothing early. Both the
# suite search (whether a suite runs alone) and own_jvm_flags read this one line.
annotation_text() {
  awk '
    !on && /^@VarkaSuite\(/ { on = 1 }
    on {
      out = ""; quoted = 0
      for (k = 1; k <= length($0); k++) {
        c = substr($0, k, 1)
        if (block) {
          if (c == "*" && substr($0, k + 1, 1) == "/") { block = 0; k++ }
          continue
        }
        if (quoted) {
          if (c == "\\") { out = out c substr($0, k + 1, 1); k++; continue }
          if (c == "\"") quoted = 0
        } else if (c == "\"") {
          quoted = 1
        } else if (c == "/" && substr($0, k + 1, 1) == "/") {
          break
        } else if (c == "/" && substr($0, k + 1, 1) == "*") {
          block = 1; k++; continue
        } else if (c == "(") {
          depth++
        } else if (c == ")") {
          depth--
        }
        out = out c
        if (!quoted && depth == 0 && c == ")") { printf "%s\n", out; exit }
      }
      printf "%s ", out
    }' "$1"
}

# Every concrete Varka suite of a module, by its source file, minus the exclusions and the
# --suites / --skip-suites filters, one fully qualified name a line: the ScalaTest classes named
# Varka...Suite under src/test/scala, and the JUnit classes named Varka...Suite under @VarkaSuite
# in src/test/java (VARKA-312). Each module runs in JVMs of its own, as sbt runs it: a shape a
# catalyst suite compiled must not already be warm when a SQL suite asks for its first query.
# A suite that runs in a JVM of its own (VarkaOwnJvm, or @VarkaSuite(ownJvm = true)) is marked
# "@own " before its name: it gets a runner JVM to itself, below.
module_suites() {
  local root=$1 class_re=$2 marker=$3 own_re=$4 file pkg cls entry skip own
  [ -d "$root" ] || return 0
  while IFS= read -r file; do
    [ -n "$marker" ] && ! grep -qE "$marker" "$file" && continue
    own=""
    # A Java suite's annotation is read joined, as own_jvm_flags reads it, so `ownJvm = true` on a
    # wrapped line still marks it; a Scala suite's mixin is on its class line.
    if [ -n "$marker" ]; then
      annotation_text "$file" | grep -qE "$own_re" && own="@own "
    else
      grep -qE "$own_re" "$file" && own="@own "
    fi
    pkg=$(sed -n 's/^package \([^;]*\);\{0,1\}$/\1/p' "$file" | head -1)
    for cls in $(grep -oE "$class_re" "$file" | awk '{print $NF}'); do
      skip=0
      for entry in "${EXCLUDED[@]}"; do [ "${entry%%:*}" = "$cls" ] && skip=1; done
      [ -n "$only_suites" ] && ! [[ ",$only_suites," == *",$cls,"* ]] && skip=1
      [ -n "$skip_suites" ] && [[ ",$skip_suites," == *",$cls,"* ]] && skip=1
      [ "$skip" = 0 ] && echo "$own$pkg.$cls"
    done
  done < <(grep -rlE "$class_re" "$root" | sort)
}
SCALA_SUITE='^class Varka[A-Za-z0-9]*Suite\b'
JAVA_SUITE='^(public )?(final )?class Varka[A-Za-z0-9]*Suite\b'
SCALA_OWN='^[^/*]*\b(with|extends) VarkaOwnJvm\b'
JAVA_OWN='^@VarkaSuite\(.*ownJvm *= *true'
declare -A module_root=([catalyst]=sql/catalyst/src/test [sql]=sql/core/src/test)
# A module's suites as the run below takes them: the Varka-name search, then the --extra-suite
# entries for the module.
found_suites() {
  local module=$1 extra
  module_suites "${module_root[$module]}/scala" "$SCALA_SUITE" "" "$SCALA_OWN"
  module_suites "${module_root[$module]}/java" "$JAVA_SUITE" '^@VarkaSuite\b' "$JAVA_OWN"
  for extra in "${extra_suites[@]}"; do
    [ "${extra%%:*}" = "$module" ] && echo "${extra#*:}"
  done
  return 0
}
# --list-suites prints them, one fully qualified name a line, "@own " before a suite that runs
# alone, and stops: it reads the sources only, so it needs no build. CI's sharded jobs split
# this list (dev/varka_scoped_suites.sh --shard).
if [ "$list_suites" = 1 ]; then
  for module in "${modules[@]}"; do found_suites "$module"; done
  exit 0
fi

BUILD=${build_dir:-$OUT}
mkdir -p "$OUT" "$BUILD"
if [ "$build" = 1 ]; then
  # The catalyst suites alone need only catalyst's classes; anything with the SQL suites needs
  # sql's classpath, which holds catalyst's test classes too.
  project=sql
  [ "${modules[*]}" = catalyst ] && project=catalyst
  echo "== build: $project's test classes, its test classpath and JVM options"
  if ! build/sbt -batch "${sbt_args[@]}" "$project/Test/compile" \
      "export $project/Test/fullClasspath" "show $project/Test/javaOptions" \
      > "$BUILD/build.log" 2>&1; then
    # CI starts a Build from a compile state a recent run saved (VARKA-520), and a state from an
    # unrelated tree cannot satisfy zinc: the sync of #1971 restored one whose class files were
    # compiled against the previous LogicalPlanResolver, and every shard failed on
    # "A full rebuild may help if ... was compiled against an incompatible version". The compiler
    # is right: wipe the class outputs and build once from clean, which is what a missing state
    # would have done, and fail only if that fails too.
    if grep -qE 'compiled against an incompatible version|is missing from the classpath' \
        "$BUILD/build.log"; then
      echo "== the restored compile state does not match this tree; rebuilding from clean"
      find . -path ./target -prune -o -type d \
        \( -name classes -o -name test-classes \) -path '*/target/scala-2.13/*' -print0 \
        | xargs -0 -r rm -rf
      build/sbt -batch "${sbt_args[@]}" "$project/Test/compile" \
        "export $project/Test/fullClasspath" "show $project/Test/javaOptions" \
        >> "$BUILD/build.log" 2>&1 \
        || { echo "build failed; see $BUILD/build.log" >&2; exit 1; }
    else
      echo "build failed; see $BUILD/build.log" >&2
      exit 1
    fi
  fi
  # The exported classpath is the one line that is a colon-separated list of paths.
  # Under CI sbt colours its output, so its escape sequences and carriage returns are stripped
  # before the classpath and the JVM options are read off the log, as varka-fuzz.yml does.
  sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\r//g' "$BUILD/build.log" > "$BUILD/build.plain.log"
  grep -E '^/[^ ]+:/' "$BUILD/build.plain.log" | tail -1 > "$BUILD/classpath"
  sed -n 's/^\[info\] \* //p' "$BUILD/build.plain.log" | grep -v '^-Djava.io.tmpdir=' \
    > "$BUILD/jvm.opts"
  grep -q scalatest "$BUILD/classpath" || {
    echo "no test classpath in $BUILD/build.log" >&2; exit 1; }
fi
[ -s "$BUILD/classpath" ] && [ -s "$BUILD/jvm.opts" ] || {
  echo "no classpath or JVM options in $BUILD; run without --skip-build" >&2; exit 1; }
CP=$(cat "$BUILD/classpath")
mapfile -t OPTS < "$BUILD/jvm.opts"
[ "$sanitize" = 1 ] && jvm_args+=("-Dvarka.sanitizeMemory=true")
# Each batch a kernel serves also runs through its other body, and the two must agree (VARKA-303).
jvm_args+=("-Dvarka.checkBothBodies=true")
# The commit the harness store's files are stamped with (VarkaHarnessStore): a configuration's
# JVM ignores a file the defaults' JVM wrote on another commit. First, so a --jvm-arg naming
# another commit is the one the JVM reads.
if commit=$(git rev-parse HEAD 2> /dev/null); then
  jvm_args=("-Dvarka.harness.commit=$commit" "${jvm_args[@]}")
fi
OPTS+=("${jvm_args[@]}")

# The configurations, from VarkaMatrix itself so that the table stays their one source, listed
# when a run asks for all of them, for --list and for --build-only. The gate (--defaults) runs
# none and lists none, and a run of named configurations, as a fanned-out share is, needs none.
if [ "$list" = 1 ] || [ "$build_only" = 1 ] ||
    { [ "$defaults_only" = 0 ] && [ "${configs[0]:-}" = ALL ]; }; then
  MAIN=org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixMain
  java "${OPTS[@]}" -cp "$CP" "$MAIN" \
    > "$OUT/configurations" 2> "$OUT/configurations.err" || {
      echo "could not list the configurations; see $OUT/configurations.err" >&2; exit 1; }
fi
if [ "$list" = 1 ]; then cat "$OUT/configurations"; exit 0; fi
[ "$build_only" = 1 ] && exit 0
if [ "$defaults_only" = 1 ]; then
  configs=()
else
  [ ${#configs[@]} -gt 0 ] || usage
  if [ "${configs[0]}" = "ALL" ]; then mapfile -t configs < "$OUT/configurations"; fi
fi
if [ -n "$shard" ]; then
  if [ -s sql/varka/matrix/seconds.tsv ]; then
    # --shard I/N keeps shard I of the configurations split longest first by their measured
    # weight (VARKA-493): each job then takes about the same time, where kept by position one
    # took twice another. The weights are committed; a configuration they lack weighs the median.
    # The split is captured before it is read: inside a process substitution its failure would
    # leave the shard with no configuration and the job running only its defaults, green.
    split_out=$(printf '%s\n' "${configs[@]}" \
      | python3 dev/varka_matrix_shards.py split "$shard" sql/varka/matrix/seconds.tsv) \
      || { echo "could not split the configurations for shard $shard" >&2; exit 1; }
    configs=()
    [ -n "$split_out" ] && mapfile -t configs <<< "$split_out"
  else
    # With no weights, the positions I, I + N, I + 2N, ... (from zero).
    index=${shard%/*} count=${shard#*/}
    kept=()
    for k in "${!configs[@]}"; do (( k % count == index )) && kept+=("${configs[$k]}"); done
    configs=("${kept[@]}")
  fi
fi

# Each module's suites over --split JVMs, longest first by the previous run's JUnit times: one
# line of space-separated suites per JVM, in shards/<module>. A suite that runs in a JVM of its own
# takes a line of its own, first, marked "@own ", and its JVM runs it directly
# (-Dvarka.ownJvm=true) instead of forking the child VarkaOwnJvm would start. That child's budget
# is one test's cap for the whole suite, nine minutes, and VarkaIrFuzzSuite takes about that long
# on a runner under any configuration, past it in two of them on 18 October (VARKA-394); a runner
# JVM that holds the suite alone is what the child exists to guarantee, and each test keeps its
# own cap. The Scala pattern skips comment lines, so that a suite which only mentions the trait
# stays in the shared JVM.
mkdir -p "$OUT/shards"
total=0
for module in "${modules[@]}"; do
  mapfile -t found < <(found_suites "$module")
  total=$((total + ${#found[@]}))
  shared=()
  for suite in "${found[@]}"; do [[ "$suite" == "@own "* ]] || shared+=("$suite"); done
  {
    for suite in "${found[@]}"; do [[ "$suite" == "@own "* ]] && echo "$suite"; done
    if [ ${#shared[@]} -gt 0 ]; then
      python3 dev/varka_suite_shards.py "$split" "${split_weights:-${defaults_from:-$OUT}/runs}" \
        "${shared[@]}"
    fi
  } > "$OUT/shards/$module"
done
echo "== ${#configs[@]} configuration(s) and the defaults, $total suites," \
  "$split JVM(s) a module and one for each suite that runs alone, $jobs JVMs at a time"

# The JVM flags a JUnit suite that runs alone asks its child for (@VarkaSuite(jvmFlags = {...}),
# VARKA-491), one a line: its JVM here takes them in the child's place, after the run's own
# options, so a flag given twice is the suite's. A Scala suite has none. The annotation is the
# one line annotation_text joins it into, as the suite search reads it.
own_jvm_flags() {
  local module=$1 suite=$2 file
  file="${module_root[$module]}/java/${suite//.//}.java"
  [ -f "$file" ] || return 0
  annotation_text "$file" | grep -E "$JAVA_OWN" | grep -oE 'jvmFlags *= *\{[^}]*\}' \
    | grep -oE '"[^"]*"' | tr -d '"'
}

# One JVM's suites under one configuration, in runs/<configuration>/<module>[-<k>]/. The runner
# takes ScalaTest's Runner's arguments and runs the JUnit suites after the ScalaTest ones, then
# prints one Suites: and one Tests: line over both, which the report reads (VARKA-312).
RUNNER=org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuiteRunner
run_one() {
  local config=$1 module=$2 part=$3 name=${platform:-${1:-defaults}}
  local leaf=$module
  [ -n "$leaf_suffix" ] && leaf=$module-$leaf_suffix
  [ "$(wc -l < "$OUT/shards/$module")" -gt 1 ] && leaf=$leaf-$part
  local dir=$RUNS/${name//[^A-Za-z0-9=_.-]/_}/$leaf
  local -a suites=() own=()
  local suite line
  line=$(sed -n "$((part + 1))p" "$OUT/shards/$module")
  if [[ "$line" == "@own "* ]]; then
    line=${line#@own }
    mapfile -t own < <(own_jvm_flags "$module" "$line")
    own+=(-Dvarka.ownJvm=true)
  fi
  for suite in $line; do
    suites+=(-s "$suite")
    # The runner's -z applies to the -s it follows, so each suite gets its own.
    [ -n "$test_filter" ] && suites+=(-z "$test_filter")
  done
  rm -rf "$dir"; mkdir -p "$dir/tmp"
  local start; start=$(date +%s)
  (cd "$dir" && SPARK_TESTING=1 SPARK_SCALA_VERSION=2.13 java "${OPTS[@]}" "${own[@]}" \
    -Djava.io.tmpdir="$dir/tmp" -Dvarka.matrix.config="$config" \
    -Dvarka.matrix.platform="$platform" \
    -Dvarka.matrix.report="$dir/fused.tsv" \
    -cp "$CP" "$RUNNER" -oW -u "$dir/junit" "${suites[@]}" > "$dir/run.log" 2>&1)
  echo "$?" > "$dir/exit"
  echo "$(( $(date +%s) - start ))" > "$dir/seconds"
  echo "$name" > "$dir/../name"
}
# Waits while a laptop battery discharges below 30%; true unless the deadline has passed.
may_launch() {
  local bat=/sys/class/power_supply/BAT0
  while [ -r "$bat/status" ] && [ "$(cat "$bat/status")" = Discharging ] &&
      [ "$(cat "$bat/capacity")" -lt 30 ]; do
    sleep 60
  done
  [ -z "$deadline" ] || [ "$(date +%s)" -lt "$deadline" ]
}

# Each configuration's JVMs in the background, at most $jobs at once; the defaults first. The
# SQL suites take the longer, so each configuration starts them first.
rm -rf "$RUNS"
mkdir -p "$RUNS"
echo "${modules[*]}" > "$RUNS/modules"
all=("" "${configs[@]}")
if [ "$runs_only" = 1 ]; then
  # A share of a fanned-out run: the defaults are their own share, so only one of the two runs.
  if [ "$defaults_only" = 1 ]; then all=(""); else all=("${configs[@]}"); fi
elif [ -n "$defaults_from" ]; then
  [ -d "$defaults_from/runs/defaults" ] || {
    echo "no defaults run under $defaults_from" >&2; exit 1; }
  cp -r "$defaults_from/runs/defaults" "$RUNS/defaults"
  all=("${configs[@]}")
fi
running=0
for config in "${all[@]}"; do
  for module in "${modules[@]}"; do
    parts=$(wc -l < "$OUT/shards/$module")
    for ((part = 0; part < parts; part++)); do
      may_launch || { echo "== deadline reached; no further configurations start"; break 3; }
      run_one "$config" "$module" "$part" &
      running=$((running + 1))
      if [ "$running" -ge "$jobs" ]; then wait -n; running=$((running - 1)); fi
    done
  done
done
wait

# Under --test, a configuration whose JVMs ran no test at all matched nothing: a misspelt text,
# or a test of another suite. Its runner exits 0, so the check is here, over the Tests: lines.
unmatched=0
if [ -n "$test_filter" ]; then
  for d in "$RUNS"/*/; do
    [ -f "$d/name" ] || continue
    ran=$(cat "$d"/*/run.log 2>/dev/null | sed 's/\x1b\[[0-9;]*m//g' \
      | grep -oE 'Tests: succeeded [0-9]+, failed [0-9]+, canceled [0-9]+' \
      | awk '{ gsub(",", ""); n += $3 + $5 + $7 } END { print n + 0 }')
    if [ "$ran" -eq 0 ]; then
      echo "--test \"$test_filter\" ran 0 tests under $(cat "$d/name"): no test name in its" \
        "suites contains that text" >&2
      unmatched=1
    fi
  done
fi

if [ "$runs_only" = 1 ]; then
  # The share's own status: a JVM that failed or never wrote its exit code fails it. The report
  # and the declining check run over the merged runs (--report-only).
  status=$unmatched
  while IFS= read -r f; do
    [ "$(cat "$f")" = 0 ] || status=1
  done < <(find "$RUNS" -name exit)
  exit "$status"
fi
report "$RUNS"
status=$?
[ "$unmatched" = 0 ] || status=1
exit "$status"
