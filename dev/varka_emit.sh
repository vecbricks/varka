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
# What does the emitter make of a projection? One command, from SQL text to the
# per-method op counts - and, with --asm, to C2's assembly for the dense loop.
#
#   dev/varka_emit.sh "year(d)"
#   dev/varka_emit.sh "year(d)" "month(d)" --options shareChronoPrefix=false
#   dev/varka_emit.sh "date_add(d, 7)" --columns d:date --asm
#   dev/varka_emit.sh "year(d)" --rounds 20000 --nulls 64   # drive the masked path
#   dev/varka_emit.sh "year(d)" --repeat 200               # re-emit, for a JFR profile
#   dev/varka_emit.sh "year(d)" "month(d)" "add_months(d, 1)" --table \
#     --variant neriSchneiderMonth=false
#   dev/varka_emit.sh "second(t)" --columns t:time --asm --width=16   # 128-bit species
#   dev/varka_emit.sh "date_add(d, 7)" --columns d:date --bytecode     # javap's listing too
#   dev/varka_emit.sh "hour(ntz)" --columns ntz:timestamp_ntz
#   dev/varka_emit.sh "ts < ts2" --columns ts:timestamp,ts2:timestamp
#   dev/varka_emit.sh "hour(ts)" --columns ts:timestamp --zone Europe/Podgorica
#   dev/varka_emit.sh --replay /tmp/varka-reproductions/varka-repro-<hash>-<kind>-pid<pid>-<token>.txt
#
# --columns NAME:TYPE,... names the columns the expressions read; the default is
# d:date,d2:date,i:int,sh:short,by:byte,ymm:ymm,ymy:ymy,ym:ym. Every TYPE spelling
# (VarkaEmitDump.columnType), an alias in brackets:
#   boolean (bool), byte (tinyint), short (smallint), int (integer), bigint (long),
#   float (real), double, decPsS for DECIMAL(P, S) (dec38s2: a comma would split the list),
#   date, timestamp_ntz, timestamp, time or time(P) for TIME(P), ymm (interval month),
#   ymy (interval year), ym (interval year to month), dt (interval day to second).
# An alias with a space needs the list quoted.
#
# --zone ID is the session time zone, America/Los_Angeles by default: the zone that an expression
# over a TIMESTAMP reads it in.
#
# --bytecode also writes the emitted class to target/varka-emit/VarkaFusedDump-XXXXXX.class, a
# name mktemp makes unique, and prints its listing, `javap -c -p` of it (javap from
# $JAVA_HOME/bin, else from PATH), after the report. The class is the dump's own emission of the
# expressions, under the given options. It takes one projection, so --table, which reports on
# each expression alone, refuses it.
#
# --replay FILE replays a reproduction file a Varka kernel failure wrote (VARKA-315): it
# rebuilds the kernel from the file's IR and options, walks the failing path - the verification,
# the class's definition, or a run over the recorded batch - and compares what it throws with the
# signature the file is headed by. Exits 0 when the replay fails the same way and 1 otherwise. The
# JVM gets -Dvarka.sanitizeMemory=true when the file says the sanitizer was on where it failed.
#
# --width=N (bytes, as the JVM's MaxVectorSize counts them: 16 is 128 bits, 32 is 256)
# runs the --asm probe at that species instead of the host's preferred one, which is how
# a two-lane 64-bit body is read on a 512-bit machine.
#
# --jvm-arg=FLAG (repeatable) adds FLAG to the forked JVM's options, on both paths; with
# --jvm-arg=-Djdk.incubator.vector.DEBUG=true the JDK's lines naming the math library symbol it
# bound each operator to are printed once a kernel runs that operator, which only an --asm run
# does, so they are absent from a run without it and prove nothing; read an --asm run against them:
# the call in loopDense0's assembly targets the address the line printed (VARKA-345.md 2.5).
#
# Everything but --asm is passed through to VarkaEmitDump (catalyst test scope);
# --table prints the markdown op-count table a plan registers (one row per
# expression, one column per --variant, deltas against the defaults).
# Otherwise VarkaEmitDump
# which prints the IR, the shape hash, and per emitted method its bytecode size,
# IntVector and VectorMask invocation counts and line-map entries. --asm runs the
# kernel hot under -XX:CompileCommand=print for loopDense0, saves the full
# disassembly under target/varka-emit/, and prints the standard C2 compilation's
# mnemonic frequencies - which is what an op-count prediction should be checked
# against, and what a boxed vector (VARKA-55) shows up in as prefetchnta and
# mark-word stores.
set -euo pipefail
# Usage text is found rather than numbered: a hard-coded range silently truncates as the
# comment above it grows. Ends at the first line that is not a comment.
usage() { sed -n '17,/^[^#]/p' "$0" | sed '$d'; exit "${1:-2}"; }
case "${1:-}" in -h|--help) usage 0 ;; esac

root="$(git rev-parse --show-toplevel)"
main=org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitDump
if [ "${1:-}" = "--replay" ]; then
  [ "$#" -eq 2 ] || usage
  [ -f "$2" ] || { echo "no such file: $2" >&2; exit 2; }
  # Resolved before the cd below, so a relative path means what it meant to the caller.
  file="$(realpath "$2")"
  cd "$root"
  sanitizer=()
  if grep -qx 'sanitizer: on' "$file"; then
    sanitizer=('set Test/javaOptions += "-Dvarka.sanitizeMemory=true"')
  fi
  log="$(mktemp -t varka-replay.XXXXXX)"
  trap 'rm -f "$log"' EXIT
  # `|| true`: the replay exits 1 when it does not reproduce, which is a result, not an error.
  # The guarded expansion: bash before 4.4 calls an empty "${a[@]}" unbound under set -u.
  build/sbt -batch "project catalyst" ${sanitizer[@]+"${sanitizer[@]}"} \
    "Test/runMain $main --replay \"$file\"" > "$log" 2>&1 || true
  report="$(sed -E 's/^\[(info|error)\] ?//' "$log" | sed -n '/^== Varka replay ==/,$p' \
    | grep -v -E '^\[(success|warn|error)\]|^WARNING: |onzero exit code|^Total time|^stack trace' || true)"
  if [ -z "$report" ]; then
    echo "the replay produced no report; the run's own output follows" >&2
    sed -E 's/^\[(info|error)\] ?//' "$log" | grep -E 'Exception|Error|error:' | head -5 >&2
    exit 2
  fi
  printf '%s\n' "$report"
  grep -q '^REPRODUCED' <<< "$report"
  exit $?
fi
cd "$root"
asm=0; width=""; pass=(); jvm=""; bytecode=0
for a in "$@"; do
  case "$a" in
    --asm) asm=1 ;;
    --bytecode) bytecode=1 ;;
    --width=*) width="${a#--width=}" ;;
    --jvm-arg=*)
      # The flag is pasted into a Scala string literal of an sbt `set`, so it cannot hold one.
      case "$a" in
        *'"'*|*'\'*) echo "--jvm-arg cannot hold \" or \\: $a" >&2; exit 2 ;;
      esac
      jvm+=", \"${a#--jvm-arg=}\"" ;;
    *) pass+=("$a") ;;
  esac
done
# The JDK's own lines about its math library's bindings, printed under the DEBUG property.
bindings() {
  sed -E 's/^\[info\] ?//' "$1" | grep -E '^DEBUG: VectorMathLibrary: [A-Z0-9]+ \S+ => 0x' || true
}
[ "${#pass[@]}" -gt 0 ] || { usage; }
classfile=""
if [ "$bytecode" -eq 1 ]; then
  for a in "${pass[@]}"; do
    if [ "$a" = --table ]; then
      echo "--bytecode lists the one class of a projection; --table reports on each expression" \
        "alone: drop one of the two" >&2
      exit 2
    fi
  done
  mkdir -p target/varka-emit
  # mktemp makes the name unique, so two runs never list each other's class; the file it makes
  # is empty until the dump writes the class into it.
  classfile="$(mktemp --suffix=.class "$root/target/varka-emit/VarkaFusedDump-XXXXXX")" || exit 2
  pass+=(--class-file "$classfile")
fi
# The emitted class's listing, under --bytecode; none when the emitter declined.
listing() {
  [ "$bytecode" -eq 1 ] || return 0
  if [ ! -s "$classfile" ]; then
    rm -f "$classfile"
    echo "no class was written: nothing was emitted, so there is no bytecode to list" >&2
    return 1
  fi
  echo
  echo "== the emitted class, javap -c -p $classfile =="
  "${JAVA_HOME:+$JAVA_HOME/bin/}javap" -c -p "$classfile"
}
# sbt splits runMain's argument string on spaces; keep each expression one token.
quoted=""
for a in "${pass[@]}"; do quoted+=" \"$a\""; done

if [ "$asm" -eq 0 ]; then
  # The run's output is kept, not piped straight into the filter, so that a run which threw
  # can be told from a run that simply matched nothing. Piped straight in, the filter prints
  # nothing either way and the script exits 0, so an unsupported --columns type or an
  # expression the analyzer rewrites reads exactly like a negative result.
  log="$(mktemp -t varka-emit.XXXXXX)"
  trap 'rm -f "$log"' EXIT
  # `|| true` so `set -e` does not abort before the diagnosis below: a non-zero run is
  # exactly the case this block exists to explain.
  opts=()
  [ -n "$jvm" ] && opts=("set Test/javaOptions ++= Seq(${jvm#, })")
  build/sbt -batch "project catalyst" ${opts[@]+"${opts[@]}"} \
    "Test/runMain $main$quoted" > "$log" 2>&1 || true
  # `|| true` again: grep exits 1 when it filters everything out, which under `set -e` would
  # abort here - the same silence, one line further down.
  # The JDK ends each binding line with an empty one, which would split the report's table.
  report="$(sed -E 's/^\[(info|error)\] ?//' "$log" | sed -n '/^entry \|^| expression/,$p' \
    | awk '/^DEBUG: / { d = / => 0x/; next } d && $0 == "" { d = 0; next } { d = 0; print }' \
    | grep -v -E '^\[(success|warn)\]|^WARNING: ' || true)"
  if [ -z "$report" ]; then
    echo "the dump produced no report; the run's own output follows" >&2
    sed -E 's/^\[(info|error)\] ?//' "$log" | grep -E 'Exception|Error|error:' | head -5 >&2
    exit 1
  fi
  printf '%s\n' "$report"
  bindings "$log"
  listing
  exit $?
fi

arch="$(uname -m | sed 's/x86_64/amd64/')"
if [ -z "${VARKA_HSDIS_DIR:-}" ]; then
  for d in "$HOME"/proj/openjdk-build/*/build/*/support/hsdis "$HOME"/hsdis; do
    if [ -f "$d/hsdis-$arch.so" ]; then export VARKA_HSDIS_DIR="$d"; break; fi
  done
fi
[ -n "${VARKA_HSDIS_DIR:-}" ] \
  || echo "no hsdis found; HotSpot will print a hex dump instead of instructions" >&2
mkdir -p target/varka-emit
log="target/varka-emit/asm-$(date +%H%M%S).log"
print_cmd="-XX:CompileCommand=print,org.apache.spark.sql.varka.execution.VarkaFusedDump::loopDense0"
flags='set Test/javaOptions ++= Seq("-XX:+UnlockDiagnosticVMOptions",'
flags+=" \"-XX:CompileCommand=quiet\", \"$print_cmd\""
[ -n "$width" ] && flags+=", \"-XX:MaxVectorSize=$width\""
flags+="$jvm)"
LD_LIBRARY_PATH="${VARKA_HSDIS_DIR:-}${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
build/sbt -batch "project catalyst" "$flags" \
  "Test/runMain $main$quoted --rounds 50000" > "$log" 2>&1 || true
# The tool's own report lines only; the disassembly HotSpot printed in between stays in the log.
# The report lines: the entries, the IR, the shape hash, the per-method table (a name and
# four or more counters), the arena the hot run allocated and the line map.
keep='^(entry |inputs |literals |output [0-9]+ IR|shape hash|method +bytes'
keep+='|zones:|arena:|preferred long species:|[A-Za-z0-9_]+( +[0-9]+){4,}$|line map|  [0-9]+='
keep+='|ran [0-9]+ rounds|\(--rounds)'
sed -E 's/^\[(info|error)\] ?//' "$log" \
  | grep -E "$keep"
bindings "$log"
echo
echo "== mnemonics in the standard C2 compilation of loopDense0 (full disassembly: $log) =="
sed -E 's/^\[info\] ?//' "$log" | awk '
  /^Compiled method \(c2\)/ { on = ($0 !~ /%/) }
  /^Compiled method \(c1\)/ { on = 0 }
  on && /^ *0x[0-9a-f]+: +[a-z]/ {
    split($0, f, /[ \t]+/)
    for (i = 1; i <= length(f); i++) if (f[i] ~ /^[a-z][a-z0-9.]*$/) { m[f[i]]++; break }
  }
  END { for (k in m) printf "%6d %s\n", m[k], k }' | sort -rn | head -25
listing
