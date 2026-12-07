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
# Build what the date-surface benchmark's Build job needs: the fork's assembly, the bench
# drivers against the released Spark, and the engine jar. When the sbt build's coursier misses
# an artifact in the restored local Maven repository, that build is retried once from clean;
# any other build failure fails at once.
#
#   dev/varka_surface_build.sh
#   dev/varka_surface_build.sh --selftest   # the signature's cases, over fixture logs
#
# The Build job restores ~/.m2/repository from two caches (VARKA-639). When the restored
# repository cannot serve an artifact that sbt's coursier resolves from it, it reports
#
#   lmcoursier.internal.shaded.coursier.error.FetchError$DownloadingArtifacts: Error fetching
#   artifacts:
#   file:/home/runner/.m2/repository/com/google/code/findbugs/jsr305/3.0.2/jsr305-3.0.2.jar:
#   not found
#
# and a plain rerun of the job fails the same way: what changes between attempts is the
# restored repository, not the code. That shape, and only it, is retried: a coursier fetch
# error followed by a `file:` URL under .m2/repository that was not found. A remote fetch
# that fails, a compile error or any other build failure still fails at once. The retry clears
# the two repositories the build reads, ~/.m2/repository and ~/.cache/coursier, so the second
# attempt fetches from the mirror; the retry's own failure is the job's failure.
set -euo pipefail

# The coursier failure's header. The artifacts and their versions vary between runs; the
# header, with a local-repository miss below it, is what identifies the class of failure.
# shellcheck disable=SC2016  # the $ is coursier's class name, not a shell expansion
fetch_header='coursier.error.FetchError$DownloadingArtifacts: Error fetching artifacts:'

usage() {
  cat <<'EOF'
usage: dev/varka_surface_build.sh [--selftest]

Build the fork's assembly, the bench drivers and the engine jar for the date-surface
benchmark. When the sbt build's coursier misses an artifact in the restored local Maven
repository, that build is retried once after the caches it reads are cleared; any other
failure fails at once.

  --selftest   the signature's cases, over fixture logs
EOF
}

# Is the log's failure the local-repository fetch miss? The header must be followed within 50
# lines by a `file:` URL under .m2/repository reported as not found. The bound keeps a stray
# `not found` elsewhere in a long build log from qualifying; sbt prints the missed artifacts
# directly under the header. ANSI colour and carriage returns are stripped first, since sbt
# colours `error` on a terminal.
matches_fetch_miss() {
  awk -v header="$fetch_header" '
    {
      line = $0
      gsub(/\033\[[0-9;]*[A-Za-z]/, "", line)
      gsub(/\r/, "", line)
    }
    index(line, header) > 0 { seen = NR }
    seen && NR > seen && NR <= seen + 50 {
      localmiss = index(line, "file:") > 0 && index(line, "/.m2/repository/") > 0
      if (localmiss && line ~ /: not found/) { found = 1; exit }
    }
    END { exit(found ? 0 : 1) }
  ' "$1"
}

# The two artifact repositories the build resolves from. ~/.sbt is left alone: it holds the
# launcher's boot directory and the repositories file the workflow wrote, not artifacts, and
# clearing it would only cost a launcher download.
clear_fetch_caches() {
  rm -rf "${HOME}/.m2/repository" "${HOME}/.cache/coursier"
}

# Run a command with its output teed to the log, and return the build's own status. A tee
# failure while the build succeeds is a warning, not a failure: the build is what the job
# needs, and the log exists only to decide whether to retry.
run_logged() {
  local name=$1 log=$2 rc
  shift 2
  if "$@" 2>&1 | tee "$log"; then
    return 0
  else
    rc=${PIPESTATUS[0]}
  fi
  if [ "$rc" -eq 0 ]; then
    echo "::warning::$name built, but its output could not be written to $log" >&2
  fi
  return "$rc"
}

# Run one build command. On a failure, retry it once from clean only when the log shows the
# local-repository fetch miss; otherwise fail at once. Each command gets at most one retry.
run_build() {
  local name=$1 rc
  shift
  local log
  log="$(mktemp "${TMPDIR:-/tmp}/varka-surface-build.XXXXXX.log")"
  echo "== $name"
  if run_logged "$name" "$log" "$@"; then
    rm -f "$log"
    return 0
  else
    rc=$?
  fi
  if ! matches_fetch_miss "$log"; then
    echo "::error::$name failed, and not on the local Maven repository fetch miss; no retry" >&2
    rm -f "$log"
    return "$rc"
  fi
  echo "::warning::$name missed artifacts from the restored local Maven repository; clearing"
  echo "${HOME}/.m2/repository and ${HOME}/.cache/coursier, and retrying it once"
  rm -f "$log"
  clear_fetch_caches
  log="$(mktemp "${TMPDIR:-/tmp}/varka-surface-build.XXXXXX.log")"
  if run_logged "$name" "$log" "$@"; then
    rm -f "$log"
    return 0
  else
    rc=$?
  fi
  echo "::error::$name failed again after the clean retry" >&2
  rm -f "$log"
  return "$rc"
}

build() {
  # The assembly, so this checkout's own bin/spark-submit runs it as a distribution.
  run_build "the fork's assembly" \
    ./build/sbt -Pscala-2.13 -Phive -Phive-thriftserver package
  # The driver, compiled against the *released* Spark at provided scope, and the engine jar.
  # The latter is not optional and its absence is silent: a distribution with Varka on and no
  # engine jar falls back on every batch with a ClassNotFoundException in the log and measures
  # the row engine under the kernel's name (ISSUES.md, "The engine jar is not in the
  # distribution").
  run_build "the bench drivers" \
    ./build/mvn -f sql/varka/bench/pom.xml -q -DskipTests package
  run_build "the engine jar" \
    ./build/mvn -f sql/varka/engine/pom.xml -q -DskipTests package
}

selftest() {
  local dir fails=0
  dir="$(mktemp -d "${TMPDIR:-/tmp}/varka-surface-build-selftest.XXXXXX")"
  check() { # NAME WANT FILE
    local n=$1 want=$2 got
    if matches_fetch_miss "$3"; then got=0; else got=1; fi
    if [ "$got" -eq "$want" ]; then
      echo "selftest: ok: $n"
    else
      echo "selftest: FAILED: $n (wanted match=$want, got $got)" >&2
      fails=$((fails + 1))
    fi
  }
  # The incident: the header, then the two artifacts the restored repository lacked.
  {
    echo "[error] $fetch_header"
    echo "[error] file:/home/runner/.m2/repository/jsr305-3.0.2.jar: not found"
    echo "[error] file:/home/runner/.m2/repository/snappy-java-1.1.10.4.jar: not found"
  } > "$dir/miss.log"
  check "the local Maven repository miss" 0 "$dir/miss.log"
  # The same failure, coloured as sbt prints it to a terminal. An escape inside the path makes
  # the strip necessary: without it, the line holds `runner/\033[0m.m2`, not `/.m2/`.
  sed -e 's/^\[error\]/\x1b[0m[\x1b[31merror\x1b[0m]/' \
    -e '2s|runner/|runner/\x1b[0m|' -e 's/$/\x1b[0m/' \
    "$dir/miss.log" > "$dir/ansi.log"
  check "the coloured local Maven repository miss" 0 "$dir/ansi.log"
  # A remote fetch that fails is another infrastructure failure, not this one: a retry after
  # clearing the local repositories would read the same remote.
  {
    echo "[error] $fetch_header"
    echo "[error] https://repo1.maven.org/maven2/x.jar: not found: https://example/x.jar"
  } > "$dir/remote.log"
  check "a remote fetch miss" 1 "$dir/remote.log"
  # A file miss with no coursier header is not a dependency fetch either.
  cat > "$dir/orphan.log" <<'EOF'
[error] file:/home/runner/.m2/repository/jsr305-3.0.2.jar: not found
EOF
  check "a local miss with no coursier header" 1 "$dir/orphan.log"
  # A compile failure that happens to say "not found".
  cat > "$dir/compile.log" <<'EOF'
[error] /x/src/Foo.scala:12:33: not found: value varkaThing
EOF
  check "a compile failure" 1 "$dir/compile.log"
  # The header with the local miss beyond the block the header introduces.
  {
    echo "[error] $fetch_header"
    for _ in $(seq 1 55); do echo "[info] compiling"; done
    echo "[error] file:/home/runner/.m2/repository/jsr305-3.0.2.jar: not found"
  } > "$dir/far.log"
  check "a local miss far below the header" 1 "$dir/far.log"
  # The workflow must run this script; a rename that leaves the workflow behind would make the
  # retry a step nobody executes. Resolved from the script's own directory, so a selftest run
  # from any working directory checks the same file.
  local repo
  repo="$(cd "$(dirname "$0")/.." && pwd)"
  if grep -qE '^[[:space:]]+dev/varka_surface_build\.sh$' \
      "$repo/.github/workflows/varka-surface-benchmark.yml"; then
    echo "selftest: ok: the surface workflow runs this script"
  else
    echo "selftest: FAILED: the surface workflow does not run dev/varka_surface_build.sh" >&2
    fails=$((fails + 1))
  fi
  # The retry branch itself, in a sandboxed HOME. A miss must clear both repositories, run the
  # command twice and leave run_build successful; another failure must run it once and fail
  # without touching anything.
  local home_saved=$HOME rc=0
  export HOME="$dir/home"
  mkdir -p "$HOME/.m2/repository" "$HOME/.cache/coursier"
  touch "$HOME/.m2/repository/stale.jar" "$HOME/.cache/coursier/stale"
  echo 0 > "$dir/calls"
  # shellcheck disable=SC2329  # invoked by run_build through "$@"
  stub_miss() {
    local n; n=$(( $(cat "$dir/calls") + 1 )); echo "$n" > "$dir/calls"
    [ "$n" -gt 1 ] && return 0
    echo "[error] $fetch_header"
    echo "[error] file:$HOME/.m2/repository/x.jar: not found"
    return 1
  }
  if run_build "a stub miss" stub_miss > "$dir/stub.out" 2>&1 \
      && [ "$(cat "$dir/calls")" -eq 2 ] \
      && [ ! -e "$HOME/.m2/repository" ] && [ ! -e "$HOME/.cache/coursier" ]; then
    echo "selftest: ok: a miss is cleared and retried once"
  else
    echo "selftest: FAILED: a miss was not cleared and retried once" >&2
    fails=$((fails + 1))
  fi
  mkdir -p "$HOME/.m2/repository" "$HOME/.cache/coursier"
  echo 0 > "$dir/calls"
  # shellcheck disable=SC2329  # invoked by run_build through "$@"
  stub_other() {
    echo "$(( $(cat "$dir/calls") + 1 ))" > "$dir/calls"
    echo "[error] /x/src/Foo.scala:1: not found: value varkaThing"
    return 1
  }
  run_build "a stub other failure" stub_other > "$dir/stub2.out" 2>&1 || rc=$?
  if [ "$rc" -ne 0 ] && [ "$(cat "$dir/calls")" -eq 1 ] \
      && [ -d "$HOME/.m2/repository" ] && [ -d "$HOME/.cache/coursier" ]; then
    echo "selftest: ok: another failure is not retried and clears nothing"
  else
    echo "selftest: FAILED: another failure was retried or cleared a repository" >&2
    fails=$((fails + 1))
  fi
  export HOME="$home_saved"
  rm -rf "$dir"
  if [ "$fails" -ne 0 ]; then
    echo "selftest: $fails case(s) failed" >&2
    return 1
  fi
  echo "selftest: all cases passed"
}

case "${1:-}" in
  -h|--help) usage; exit 0 ;;
  --selftest) selftest; exit $? ;;
  "") ;;
  *) echo "varka_surface_build: unknown argument: $1" >&2; usage >&2; exit 2 ;;
esac

root="$(git rev-parse --show-toplevel)"
cd "$root"
build
