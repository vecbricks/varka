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
# Does the emit dump size a widened decimal output by its own storage width?
#
# `x * y` over two DECIMAL(15, 2) columns has a DECIMAL(31, 4) output, a
# sixteen-byte slot a row: the value's low word and its sign extension. The
# dump's hot run once allocated every output at eight bytes a row, so the pair
# store ran past the buffer and the JVM died in glibc at the default --rows
# (1024) - `free(): invalid size`, exit 134. This runs that shape at the
# default rows on the host's species and on AVX2 (x86 only), and requires each
# run to finish clean: exit 0, the kernel's status 0, an arena of 49,152 value
# bytes with the decimal at sixteen bytes a row, and the run's own witness of
# the species it used. `dev/varka_emit.sh` cannot be the check: it keeps the
# dump's report and drops the forked JVM's exit status, which is the half that
# fails.
#
#   dev/varka_emit_arena_check.sh
set -euo pipefail
root="$(git rev-parse --show-toplevel)"
cd "$root"
main=org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitDump
args="\"x * y\" \"--columns\" \"x:dec15s2,y:dec15s2\" \"--rounds\" \"2\""
log="$(mktemp -t varka-emit-arena.XXXXXX)"
trap 'rm -f "$log"' EXIT
# The first run takes the host's species; the second one AVX2, the two datapaths the row names.
# A bad allocation aborts its own forked JVM; the deadline stops the whole process group of a
# run that hangs, forked JVM included.
fail() {
  trap - EXIT
  echo "varka_emit_arena_check: $1" >&2
  echo "the run's last lines follow; the whole log is $log" >&2
  tail -20 "$log" >&2
  exit 1
}
status=0
dev/varka_deadline.sh 900 build/sbt -batch "project catalyst" \
  "Test/runMain $main $args" \
  'set Test/javaOptions += "-XX:UseAVX=2"' \
  "Test/runMain $main $args" > "$log" 2>&1 || status=$?
[ "$status" -eq 0 ] || fail "the dump exited $status, not 0"
finished="ran 2 rounds of 1024 rows, 0 null per input; status 0"
count="$(grep -F -c "$finished" "$log" || true)"
[ "$count" -eq 2 ] || fail "expected two clean 1024-row runs, read $count"
arena="arena: 49152 value bytes for 1024 rows; input strides [16, 16] bytes a row,"
arena+=" outputs 16384 bytes"
count="$(grep -F -c "$arena" "$log" || true)"
[ "$count" -eq 2 ] || fail "expected two arenas of 49152 value bytes, read $count"
# The dump's own witness that the second run really took the AVX2 species: the JVM's preferred
# long species after -XX:UseAVX=2 is 256 bits, and the host's is at least that wide.
species="$(grep -oE 'preferred long species: [0-9]+ bits' "$log" | grep -oE '[0-9]+' || true)"
set -- $species
[ "$#" -eq 2 ] || fail "expected two species readings, read $#: $species"
[ "$2" -eq 256 ] || fail "the AVX2 pass reports $2 bits, not 256"
[ "$1" -ge "$2" ] || fail "the host's species $1 bits is narrower than the AVX2 pass's $2"
echo "ok: x * y over DECIMAL(15, 2) ran at 1024 rows at $1 bits and at 256 bits (AVX2):" \
  "DECIMAL(31, 4) output, 49152 value bytes, status 0"
