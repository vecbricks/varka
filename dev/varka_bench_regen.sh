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
# Regenerate one Varka benchmark's committed results, at both vector widths,
# with provenance, and show what moved.
#
#   dev/varka_bench_regen.sh catalyst VarkaEmitterParityBenchmark
#   dev/varka_bench_regen.sh core VarkaFilterBenchmark --no-narrow
#   dev/varka_bench_regen.sh catalyst VarkaEmitterParityBenchmark --narrow-only
#   dev/varka_bench_regen.sh core VarkaLongLaneThroughputBenchmark --width=32
#   dev/varka_bench_regen.sh catalyst VarkaEmitterParityBenchmark --no-pin
#   dev/varka_bench_regen.sh catalyst VarkaEmitterParityBenchmark --pin=0-3
#   dev/varka_bench_regen.sh catalyst VarkaEmitterParityBenchmark --sections \
#     "single op: emitted loop vs hand-written kernel|datediff: emitted loop vs hand-written kernel"
#
# Writes three files beside each other under sql/<module>/benchmarks/:
#   <Class>-jdk25-results.txt          the wide run, exactly as Spark's harness
#                                      writes it (SPARK_GENERATE_BENCHMARK_FILES)
#   <Class>-jdk25-128bit-results.txt   the same run under -XX:MaxVectorSize=16, or
#                                      <bits>bit for another --width,
#                                      with a provenance header; before this
#                                      script the narrow numbers lived only in
#                                      scratch logs, which breaks the rule that
#                                      every quoted number traces to a committed
#                                      file
#   <Class>-jdk25-provenance.txt       git SHA and dirty state, JDK, kernel, CPU,
#                                      load average at start, date
#
# It refuses to start on a busy machine (1-minute load average above 1.0) unless
# --force is given, and it records the CPU governor, energy preference and power
# profile, because the same code on the same machine has measured its
# memory-bound kernels 20-27% apart on different days with every compute-bound
# control flat (VARKA-54's regeneration against master's committed file; a
# same-day run of master reproduced the gap). When it finishes it runs
# dev/varka_bench_diff.py against the committed wide file so the controls and
# the moved rows are in front of you before you commit - and if unrelated rows
# moved together while the controls held, re-run master the same day before
# reading anything into it. A committed file of another CPU class (a runner's run against the
# laptop's file) is not compared, and the run goes on.
#
#   dev/varka_bench_regen.sh --selftest    # that the refusal of the comparison is passed over,
#                                          # and that an Arm host's CPU gets its name
set -euo pipefail

# The comparison with the committed wide file: `compare_committed DIFF_TOOL ARGS...`. The tool
# exits 3 when it refuses two CPU classes (dev/varka_bench_diff.py), which is no failure of the
# regeneration; any other status but 0 is one.
compare_committed() {
  local tool="$1" rc=0
  shift
  "$tool" "$@" || rc=$?
  if [ "$rc" -eq 3 ]; then
    echo "(not compared)"
    return 0
  fi
  return "$rc"
}

if [ "${1:-}" = "--selftest" ]; then
  stub0() { echo table; }
  stub1() { return 1; }
  stub3() { echo refused; return 3; }
  out="$(compare_committed stub0)" && [ "$out" = table ] || { echo "selftest: 0" >&2; exit 1; }
  out="$(compare_committed stub3)" && [[ "$out" == *"not compared"* ]] \
    || { echo "selftest: 3" >&2; exit 1; }
  if compare_committed stub1; then echo "selftest: 1 passed over" >&2; exit 1; fi
  grep -q '^  compare_committed "$(dirname "$0")/varka_bench_diff.py"' "$0" \
    || { echo "selftest: the comparison is not made through compare_committed" >&2; exit 1; }
  # The `cpu:` line, from a made-up host: the architecture, what lscpu names, the cpuinfo file.
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  printf '#!/bin/sh\necho "$FAKE_ARCH"\n' > "$tmp/uname"
  printf '#!/bin/sh\necho "Architecture: $FAKE_ARCH"\necho "Model name:   $FAKE_LSCPU"\n' \
    > "$tmp/lscpu"
  chmod +x "$tmp/uname" "$tmp/lscpu"
  printf 'processor\t: 0\nmodel name\t: AMD EPYC 7763 64-Core Processor\n' > "$tmp/x86"
  printf 'processor\t: 0\nCPU implementer\t: 0x41\nCPU part\t: 0xd4f\n' > "$tmp/arm"
  cpu_of() {
    FAKE_ARCH="$1" FAKE_LSCPU="$2" VARKA_CPUINFO="$tmp/$3" PATH="$tmp:$PATH" \
      "$(dirname "$0")/varka_datapath.sh" --cpu
  }
  while IFS='|' read -r arch lscpu file want; do
    got="$(cpu_of "$arch" "$lscpu" "$file")"
    [ "$got" = "$want" ] || { echo "selftest: $arch '$lscpu' named '$got'" >&2; exit 1; }
  done <<'CASES'
x86_64|unread|x86|AMD EPYC 7763 64-Core Processor
aarch64|Neoverse-V2|arm|Neoverse-V2
aarch64||arm|Arm part 0xd4f
aarch64|-|arm|Arm part 0xd4f
CASES
  grep -q '^cpu="$("$(dirname "$0")/varka_datapath.sh" --cpu)"$' "$0" \
    || { echo "selftest: the cpu: line is not varka_datapath.sh's" >&2; exit 1; }
  echo "varka_bench_regen selftest: ok"
  exit 0
fi

usage() { sed -n '17,/^[^#]/p' "$0" | sed '$d'; exit "${1:-2}"; }
case "${1:-}" in -h|--help) usage 0 ;; esac
[ "$#" -ge 2 ] || usage
module="$1"; klass="$2"; shift 2
# --width=N takes the MaxVectorSize in BYTES, as the JVM does, and the companion is named
# after the bits it produces: 16 is the 128-bit file every benchmark commits, 32 the
# 256-bit one a result earns when it depends on the width (VARKA-144.md 9.4).
narrow=1; wide_run=1; force=0; pin=auto; width=16; sections=""
# `--sections "a|b"` as two words is `--sections=a|b`.
args=()
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--sections" ] && [ "$#" -ge 2 ]; then args+=("--sections=$2"); shift 2
  else args+=("$1"); shift; fi
done
set -- "${args[@]}"
for a in "$@"; do
  case "$a" in
    # Only these sections (titles separated by `|`, since titles hold commas) of the wide file
    # are replaced by the run; every other section stays the committed bytes, each on the
    # machine that measured it (VARKA-256, m10/SCOPE.md item 72). The whole class still runs. The
    # narrow companion has no section rules to splice on, so it is not regenerated with this
    # option.
    --sections=*) sections="${a#--sections=}"; narrow=0 ;;
    --no-narrow) narrow=0 ;;
    --narrow-only) wide_run=0 ;;
    --width=*) width="${a#--width=}" ;;
    --force) force=1 ;;
    --no-pin) pin=none ;;
    --pin=*) pin="${a#--pin=}" ;;
    *) usage ;;
  esac
done

# The CPU set the runs are pinned to. This machine is heterogeneous - the Ryzen AI 9 HX 370 has
# four Zen5 cores at 5.16 GHz and eight Zen5c at 3.29 GHz, on two separate 16 MB L3 slices - and
# an unpinned benchmark thread is rescheduled between them during a run. Two effects follow, both
# measured: the clock alone is worth 1.57x (a 1.5632 measured ratio against a 1.5680 clock ratio,
# so the datapath is the same width on both core types and only the clock differs), and a case
# whose working set fits one CCX's L3 loses it on migration - 154 GB/s becomes 37.7 GB/s, a 4x
# drop concentrated on the memory-bound rows. Pinning to the fast CCX removes both. It does not
# make the file reproducible on its own; see `dev/varka_bench_repeat.sh` for what is left.
#
# `auto` picks the cores sharing cpu0's L3 whose max frequency equals the package maximum, so it
# is right on a uniform machine too (every core qualifies, and the pin is a no-op in effect).
# A VM with no cpufreq directory (a GitHub-hosted runner) matches no glob; the loops then see
# nothing and the pin is none, where an unmatched glob would hand taskset its own text.
if [ "$pin" = auto ]; then
  maxf=0
  for d in /sys/devices/system/cpu/cpu[0-9]*/cpufreq; do
    [ -d "$d" ] || continue
    f=$(cat "$d/cpuinfo_max_freq" 2>/dev/null || echo 0)
    [ "$f" -gt "$maxf" ] && maxf=$f
  done
  fast=""
  for d in /sys/devices/system/cpu/cpu[0-9]*/cpufreq; do
    [ -d "$d" ] || continue
    c=$(basename "$(dirname "$d")"); c=${c#cpu}
    f=$(cat "$d/cpuinfo_max_freq" 2>/dev/null || echo 0)
    [ "$f" = "$maxf" ] && fast="${fast:+$fast,}$c"
  done
  pin="${fast:-none}"
fi
if [ "$pin" = none ] || ! command -v taskset > /dev/null; then
  runner=()
  pin_desc="none (numbers are not comparable with a pinned run)"
else
  runner=(taskset -c "$pin")
  pin_desc="taskset -c $pin"
fi
# A bare class name is resolved from the module's test sources, a .scala or a .java file, since the
# benchmarks are not all in one package (catalyst's sit in org.apache.spark.sql, sql/core's under
# org.apache.spark.sql.execution.benchmark); a dotted name is taken as given.
case "$klass" in
  *.*) fqcn="$klass"; klass="${klass##*.}" ;;
  *)
    case "$module" in catalyst) src="sql/catalyst/src/test" ;; *) src="sql/core/src/test" ;; esac
    file="$(find "$src" \( -name "$klass.scala" -o -name "$klass.java" \) | head -1)"
    if [ -n "$file" ]; then
      fqcn="$(sed -n 's/^package \([^;]*\);\{0,1\}$/\1/p' "$file" | head -1).$klass"
    else
      echo "no $klass.scala or $klass.java under $src; pass the fully qualified class name" >&2
      exit 2
    fi ;;
esac
case "$module" in
  catalyst) dir="sql/catalyst/benchmarks" ;;
  core|sql) module="sql"; dir="sql/core/benchmarks" ;;
  *) echo "unknown module '$module' (catalyst or core)"; exit 2 ;;
esac
wide="$dir/$klass-jdk25-results.txt"
case "$width" in
  '' | *[!0-9]*) echo "--width wants a byte count, got '$width'" >&2; exit 2 ;;
esac
bits=$((width * 8))
narrow_file="$dir/$klass-jdk25-${bits}bit-results.txt"
prov="$dir/$klass-jdk25-provenance.txt"
# The committed provenance is of the wide file, so a run that leaves that file writes its own into
# the narrow file's header alone.
[ "$wide_run" -eq 1 ] || { prov="$(mktemp)"; trap 'rm -f "$prov"' EXIT; }

load="$(cut -d' ' -f1 /proc/loadavg)"
if [ "$force" -eq 0 ] && awk -v l="$load" 'BEGIN { exit !(l > 1.0) }'; then
  echo "load average is $load: the machine is not idle. Wait, or pass --force." >&2
  exit 1
fi
# The canary: is the machine in the state the committed files were measured in? It says
# so in 35 seconds; the run it protects takes ten minutes per width.
canary_log="$(mktemp)"
if "$(dirname "$0")/varka_bench_canary.sh" > "$canary_log" 2>&1; then
  canary="ok ($(grep -E '^(compute|cache|memory) ' "$canary_log" \
    | awk '{ printf "%s %s ", $1, $4 }'))"
else
  cat "$canary_log" >&2
  canary="OFF"
  if [ "$force" -eq 0 ]; then
    echo "the canary says the machine is not in its baseline state; pass --force to run anyway" >&2
    rm -f "$canary_log"; exit 1
  fi
fi
rm -f "$canary_log"

sha="$(git rev-parse --short=11 HEAD)"
dirty=""
git diff --quiet HEAD -- . ':!sql/catalyst/benchmarks' ':!sql/core/benchmarks' \
  || dirty=" (working tree dirty)"
jdk="$(java -version 2>&1 | sed -n 2p)"
cpu="$("$(dirname "$0")/varka_datapath.sh" --cpu)"
{
  echo "benchmark:   $fqcn"
  echo "commit:      $sha$dirty"
  echo "date:        $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "jdk:         $jdk"
  echo "kernel:      $(uname -r)"
  echo "cpu:         $cpu"
  echo "vector:      $(java -XX:+PrintFlagsFinal -version 2>/dev/null | awk \
    '$2 ~ /^(MaxVectorSize|UseAVX|UseSVE)$/ { printf "%s%s=%s", sep, $2, $4; sep = " " }')" \
    "(the JVM's defaults)"
  cpufreq=/sys/devices/system/cpu/cpu0/cpufreq
  echo "power:       governor=$(cat $cpufreq/scaling_governor 2>/dev/null || echo n/a)" \
    "epp=$(cat $cpufreq/energy_performance_preference 2>/dev/null || echo n/a)" \
    "profile=$(powerprofilesctl get 2>/dev/null || echo n/a)"
  echo "pinned to:   $pin_desc"
  echo "load at start: $load"
  echo "canary:      $canary"
  if [ "$wide_run" -eq 1 ]; then
    echo "wide run:    SPARK_GENERATE_BENCHMARK_FILES=1 ${runner[*]} build/sbt" \
      "$module/Test/runMain $fqcn"
  fi
  if [ "$narrow" -eq 1 ]; then
    echo "narrow run:  ${runner[*]} build/sbt \"project $module\"" \
      "'set Test/javaOptions += \"-XX:MaxVectorSize=$width\"' \"Test/runMain $fqcn\""
  fi
} > "$prov"
cat "$prov"

if [ "$wide_run" -eq 1 ]; then
  echo "== wide run =="
  SPARK_GENERATE_BENCHMARK_FILES=1 "${runner[@]}" build/sbt -batch \
    "$module/Test/runMain $fqcn" > /dev/null
  [ -f "$wide" ] || { echo "the wide run wrote no $wide" >&2; exit 1; }
  if [ -n "$sections" ]; then
    # The run wrote every section; keep only the named ones, spliced into the committed file. A
    # splice that fails (a misspelt title) must not leave the whole run on this machine in place
    # of the committed file, which is what --sections exists to prevent: the file is restored.
    git cat-file -e "HEAD:$wide" 2>/dev/null \
      || { echo "--sections needs a committed $wide to splice into" >&2; exit 1; }
    old_file="$(mktemp)"; new_file="$(mktemp)"; spliced="$(mktemp)"
    git show "HEAD:$wide" > "$old_file"; cp "$wide" "$new_file"
    if "$(dirname "$0")/varka_bench_sections.py" splice "$old_file" "$new_file" \
        --sections "$sections" --out "$spliced"; then
      cp "$spliced" "$wide"
    else
      git checkout -- "$wide" "$prov" 2>/dev/null || true
      rm -f "$old_file" "$spliced"
      echo "the splice failed; $wide is as committed, and the run is kept in $new_file" >&2
      exit 1
    fi
    rm -f "$old_file" "$new_file" "$spliced"
    echo "sections: $sections (the rest of $wide is as committed)" >> "$prov"
  fi
fi

if [ "$narrow" -eq 1 ]; then
  echo "== narrow run (-XX:MaxVectorSize=$width, ${bits}-bit lanes) =="
  raw="$(mktemp)"
  "${runner[@]}" build/sbt -batch "project $module" \
    "set Test/javaOptions += \"-XX:MaxVectorSize=$width\"" \
    "Test/runMain $fqcn" > "$raw"
  {
    echo "Narrow-width companion of $klass-jdk25-results.txt: the same benchmark under"
    echo "-XX:MaxVectorSize=$width (${bits}-bit lanes), written by dev/varka_bench_regen.sh."
    sed 's/^  *//' "$prov" | sed 's/^/  /'
    echo
    # Only the harness's own output. Without SPARK_GENERATE_BENCHMARK_FILES the harness
    # prints no section rules, only a "Running benchmark:" line per table, so the
    # companion starts at the first of those; sbt's [info] prefixes are removed and its
    # own status lines dropped. dev/varka_bench_diff.py keys sections on each table's
    # header line, which both this format and the generated one carry.
    sed -E 's/^\[info\] ?//' "$raw" | awk '/^Running benchmark: / { on = 1 } on' \
      | sed -E '/^\[(success|error|warn)\]/d'
  } > "$narrow_file"
  rm -f "$raw"
fi

echo
echo "== what moved against the committed wide file =="
# The band, where one has been measured for this file, turns "moved 14.2%" into
# a verdict: a case's own tier says whether a move that size means anything. See
# dev/varka_bench_band.py. Without one the flat threshold applies, as before; a
# family gets its band the first time a move in it has to be read, with
# `dev/varka_bench_repeat.sh <module> <Class> 10 --band`, which writes it here.
band="${wide%-results.txt}-band.txt"
band_arg=()
if [ -f "$band" ]; then
  band_arg=(--band "$band")
  echo "(classified against $band)"
fi
if [ "$wide_run" -eq 1 ] && git cat-file -e "HEAD:$wide" 2>/dev/null; then
  compare_committed "$(dirname "$0")/varka_bench_diff.py" --git HEAD "$wide" "${band_arg[@]}"
else
  echo "(no committed version of $wide to compare against)"
fi
echo

# The invariants, which are not about the numbers moving. A fused kernel that has
# become slower than the passes it exists to beat is a broken measurement, not a
# slow row, and it is the failure VARKA-77 was opened for: the 128-bit collapse
# went into three committed files before anyone remarked on it.
echo "== invariants =="
gate_rc=0
for f in "$wide" "$narrow_file"; do
  # Only what this run wrote.
  { [ "$f" = "$wide" ] && [ "$wide_run" -eq 1 ]; } \
    || { [ "$f" = "$narrow_file" ] && [ "$narrow" -eq 1 ]; } || continue
  [ -f "$f" ] || continue
  "$(dirname "$0")/varka_bench_gate.py" "$f" || gate_rc=1
done
[ "$gate_rc" -eq 0 ] || echo "the gate failed: do not commit this file until it is understood"
echo
[ "$wide_run" -eq 1 ] && echo "wrote: $wide"
[ "$narrow" -eq 1 ] && echo "wrote: $narrow_file"
if [ "$wide_run" -eq 1 ]; then echo "wrote: $prov"; fi
