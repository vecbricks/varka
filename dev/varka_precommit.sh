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
# The house rules that slip most often, checked in a second over the files about
# to be committed, so they are caught here rather than by CI or a reviewer.
#
# A line-anchored finding is raised only for a line the commit itself writes: a
# file carries other people's lines - an upstream merge, prose written before a
# rule existed - and reporting those asks for an edit the committer did not come
# to make, whose only escape is --no-verify, which switches off every other check
# too. Naming files on the command line turns the scoping off, since that is a
# request to see everything in them. The whole-file checks below are unscoped, but for ruff's
# of a merge, which read only the files the merge writes.
#
#   * no non-ASCII byte in Scala, Java, Python or Markdown outside a string
#     literal (CLAUDE.md: typographic quotes, dashes and ellipses creep into
#     comments; benchmark results files are exempt, JMH writes its own +-, and
#     so are the third-party transcriptions under sql/varka/papers, whose Greek
#     letters and symbols are the papers' own text);
#   * no source line over 100 columns in Scala, Java or Python, imports, package
#     lines and URLs excepted (the linters enforce this; this is the cheap hint).
#     A Python line of one whitespace-separated chunk is exempt as well, because
#     nothing can wrap it and neither Python linter asks: ruff's E501 skips such a
#     line, and Spark's config does not select E501 at all, so `ruff format` is the
#     only Python authority on width and it cannot split a token either;
#   * no merge-conflict marker (a line starting `<<<<<<< ` or `>>>>>>> `) in any text file,
#     on any line, the commit's or not: a marker is never meant, and one a merge carried in
#     from master spreads to every branch that merges master next;
#   * no TODO or FIXME marker under sql/varka or in a Varka source directory
#     (sql/varka/AGENTS.md: open work is recorded in a plan, never left as a
#     marker);
#   * no comment that narrates history - `used to`, `the old` or `since VARKA-<n>`,
#     case-insensitive, in the comment part of a line the commit adds to a Varka source file
#     (Scala, Java, Python or shell under a Varka directory or named Varka*), since a comment
#     describes the code as it is and history lives in the plans and git (sql/varka/AGENTS.md).
#     Three phrases only: in a sample of Varka's comments nearly every hit of them was history,
#     where "no longer" and "previously" describe behaviour as often. The instrumental "is used
#     to select" passes. A present-tense "the old" (the old year of an ISO week) is reported,
#     and is worded another way ("the earlier year"). Markdown is out, since plans narrate on
#     purpose and name the phrases; so is dev/, as for the TODO check, which also keeps this
#     script's own pattern from tripping it;
#   * the rules of dev/varka_lint.py, which need more than a line's regex: a license header on a
#     new source file, a third-party import no file of its module had, a new file no CI module
#     claims, the integrity of the matrix's skip list, "task N" for VARKA-N, repeated benchmark
#     case ids, a Varka conf without a binding policy, two shell traps, Guava in Varka code
#     and a name in sql/varka/UPSTREAM.md that nothing carries any more
#     (VARKA-492; VARKA_LINT_SKIP=rule[,rule] skips named rules for one commit);
#   * no raw `.reinterpret(` in the main Scala or Java of a Varka class: an address is mapped
#     through VarkaSegments.map (catalyst) or VarkaVectorSupport.ofAddress (the engine), so that
#     the memory sanitizer (VARKA-263) sees every mapping;
#   * SKILLS.md's generated index still matches the lesson files under
#     sql/varka/skills/ (dev/varka_toc.py), when either changed;
#   * the calibration table's entry files under sql/varka/skills/calibration/ are well formed
#     (dev/varka_calibration.py --check), when one of them or the tool changed;
#   * every number the documents quote traces to a committed results file
#     (dev/varka_quote_check.py), when a document changed;
#   * every lane is wired at the sites no compiler checks, and every switch over a lane is listed
#     (dev/varka_new_lane.py --check), when the lane's members, its admission, the script, a site
#     it walks or a main file it scans changed;
#   * every entry under dev/ whose name starts with varka has its bullet in the tool index,
#     sql/varka/.agents/tools.md (dev/varka_tools_lint.py), and every dev/varka*.py answers
#     --help, after each subcommand its --help names too, when such an entry or the index changed;
#   * a milestone plan's rows hold against the tree (dev/varka_plan_lint.py), when a plan
#     file changed: a filled provenance cell, no row number twice, and every results file,
#     plan section and row number a row cites exists; the run-head check needs `gh`, so the
#     hook runs it offline and the docs job, which has a token, runs it whole;
#   * the accepted failures have a row and a date that has not passed, and a new plan row says why
#     it is in the milestone (dev/varka_plan_lint.py --dated), when a plan file, a list of skips,
#     flaky suites or known failures, or one of the two registries of exceptions changed;
#   * a Varka suite the commit adds or changes does not check expressions' answers row by row
#     through a session (dev/varka_session_lint.py): beyond a few dozen answer checks, or a test
#     generated a case from a collection, it is pointed at the expression harness, unless the
#     test that needs the session is headed by a `varka-session-lint: allow <reason>` marker;
#   * Python files pass `ruff check` and `ruff format --check`, the two halves of
#     CI's Python linter (dev/lint-python runs both; a hand-wrapped script that
#     passes the first still fails the second). When the ruff on PATH is missing
#     or not at dev/requirements.txt's pin it takes ~/.venv-ruff/bin/ruff, and says
#     so; no ruff at the pin in either place is itself a finding, because dev/lint-python skips
#     ruff silently when it is not on PATH and CI does not. Both are whole-file
#     checks, so of a merge they read only the files whose content differs from both
#     parents: the files the merge itself writes.
#
#   dev/varka_precommit.sh                 # the staged files
#   dev/varka_precommit.sh --working-tree  # staged, unstaged and untracked
#   dev/varka_precommit.sh FILE...         # these files
#   dev/varka_precommit.sh --range A..B    # the files and lines a range of commits writes
#   dev/varka_precommit.sh --install-hook  # install the pre-commit, commit-msg and pre-push hooks
#   dev/varka_precommit.sh --install-merge-driver  # the generated files' merge driver alone
#   dev/varka_precommit.sh --selftest      # check the column, history and merge rules' cases
#
# Exit status is the number of findings.
set -uo pipefail
# Usage text is found rather than numbered: a hard-coded range silently truncates as the
# comment above it grows. Ends at the first line that is not a comment.
usage() { sed -n '17,/^[^#]/p' "$0" | sed '$d'; exit "${1:-2}"; }
case "${1:-}" in -h|--help) usage 0 ;; esac

root="$(git rev-parse --show-toplevel)"; cd "$root"

if [ "${1:-}" = "--selftest" ]; then
  # The column rule is the one check here whose answer depends on the file's language, so
  # the three cases that distinguish it are pinned rather than reasoned about.
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  # Every command inside the throwaway repository runs with git's own environment stripped.
  # A pre-commit hook is invoked by `git commit` with GIT_DIR and GIT_INDEX_FILE exported, and
  # a nested `git init` / `git add` / `git commit` inherits them - so without this the fixture
  # commits itself into the repository being committed to, moving its HEAD and taking the
  # staged changes with it. `git rev-parse --show-toplevel`, which this script runs at start,
  # answers with the outer repository for the same reason.
  bare() {
    env -u GIT_DIR -u GIT_WORK_TREE -u GIT_INDEX_FILE -u GIT_PREFIX -u GIT_COMMON_DIR \
      -u GIT_OBJECT_DIRECTORY -u GIT_ALTERNATE_OBJECT_DIRECTORIES \
      -u GIT_AUTHOR_DATE -u GIT_COMMITTER_DATE "$@"
  }
  # The outer repository must be exactly as it was when this returns - see `bare` above for
  # what happens when it is not.
  outer_head="$(bare git -C "$root" rev-parse HEAD 2>/dev/null || echo none)"
  printf 'x = ["%s", "%s"]\n' "$(printf 'a%.0s' {1..60})" "$(printf 'b%.0s' {1..60})" \
    > "$tmp/wrappable.py"
  printf '    "%s",\n' "$(printf 'c%.0s' {1..105})" > "$tmp/single.py"
  printf '    "%s",\n' "$(printf 'd%.0s' {1..105})" > "$tmp/Single.scala"
  fails=0
  check_case() { # name file expected(yes|no)
    local got=no out
    # Captured, not piped into grep: this script exits with its finding count and `pipefail`
    # would hand that non-zero status to the pipeline even when grep matched, so every case
    # would read "no finding" however the rule behaved.
    out="$("$0" "$2" 2>&1)"
    case "$out" in *"line over 100 columns"*) got=yes ;; esac
    if [ "$got" != "$3" ]; then
      echo "varka_precommit selftest: $1: expected $3, got $got"
      fails=$((fails + 1))
    fi
  }
  # A Python line with a wrap point is reported; one whitespace-separated chunk is not,
  # because ruff's E501 exempts it and nothing could act on the report; Scala keeps no such
  # exemption, because scalastyle grants none.
  check_case "a wrappable Python line" "$tmp/wrappable.py" yes
  check_case "a single-chunk Python line" "$tmp/single.py" no
  check_case "a single-chunk Scala line" "$tmp/Single.scala" yes

  # The scoping, in a repository of its own: a violation already committed is not this
  # commit's to answer for, and one the commit adds is. Both directions, because a scope that
  # never reports and a scope that always reports are equally wrong and equally quiet.
  self="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
  repo="$tmp/repo"
  mkdir -p "$repo"
  (
    cd "$repo" || exit 1
    bare git init -q .
    bare git config user.email t@example.com
    bare git config user.name t
    printf 'val a = "%s"\n' "$(printf 'e%.0s' {1..110})" > Old.scala
    bare git add Old.scala
    bare git -c core.hooksPath=/dev/null commit -qm old
  ) > /dev/null 2>&1
  scope_case() { # name expected(yes|no) [finding text]
    local out got=no
    out="$(cd "$repo" && bare "$self" --working-tree 2>&1)"
    case "$out" in *"${3:-line over 100 columns}"*) got=yes ;; esac
    if [ "$got" != "$2" ]; then
      echo "varka_precommit selftest: $1: expected $2, got $got"
      fails=$((fails + 1))
    fi
  }
  printf 'val b = 1\n' >> "$repo/Old.scala"
  scope_case "a committed long line, under an unrelated edit" no
  printf 'val c = "%s"\n' "$(printf 'f%.0s' {1..110})" >> "$repo/Old.scala"
  scope_case "a long line this commit adds" yes

  # The history rule, on a Varka file of the fixture: a narrating comment already committed is
  # not this commit's, one it adds is, and the instrumental "is used to" is not history at all.
  (
    cd "$repo" || exit 1
    bare git checkout -q -- Old.scala
    printf '// The kernel used to copy the batch.\nclass VarkaOld {}\n' > VarkaOld.java
    bare git add VarkaOld.java
    bare git -c core.hooksPath=/dev/null commit -qm history
  ) > /dev/null 2>&1
  printf '// An unrelated line.\n' >> "$repo/VarkaOld.java"
  scope_case "a committed narrating comment, under an unrelated edit" no "narrates history"
  printf '// The mask is also used to select lanes.\nString s = "it used to be";\n' \
    >> "$repo/VarkaOld.java"
  scope_case "an added 'is also used to', and 'used to' in a string" no "narrates history"
  printf '// This replaces the old guard.\n' >> "$repo/VarkaOld.java"
  scope_case "an added 'the old'" yes "narrates history"
  bare git -C "$repo" checkout -q -- VarkaOld.java
  printf 'int x = 1; // The kernel used to copy.\n' >> "$repo/VarkaOld.java"
  scope_case "an added trailing comment with 'used to'" yes "narrates history"
  bare git -C "$repo" checkout -q -- VarkaOld.java
  printf '// Fused since VARKA-21.\n' >> "$repo/VarkaOld.java"
  scope_case "an added 'since VARKA-n'" yes "narrates history"

  # The Python checks in the staged mode, merge or not: a merge is checked by the files with a
  # line that differs from both parents, so an unformatted file the other side carries passes
  # and one the resolution writes into does not, and a plain commit's own file is checked whole.
  # Without ruff on PATH the finding is the missing ruff, which still says the file was read.
  py_case() { # name expected(yes|no)
    local out got=no
    out="$(cd "$repo" && bare "$self" 2>&1)"
    case "$out" in *"ruff format: "*|*"ruff not found"*) got=yes ;; esac
    if [ "$got" != "$2" ]; then
      echo "varka_precommit selftest: $1: expected $2, got $got"
      fails=$((fails + 1))
    fi
  }
  (
    cd "$repo" || exit 1
    bare git checkout -q -- VarkaOld.java
    bare git checkout -q -b upstream
    printf 'x=1\n' > Up.py
    bare git add Up.py
    bare git -c core.hooksPath=/dev/null commit -qm upstream
    bare git checkout -q -
    printf 'val own = 1\n' >> Old.scala
    bare git -c core.hooksPath=/dev/null commit -qam own
    bare git -c core.hooksPath=/dev/null merge -q --no-commit --no-ff upstream
  ) > /dev/null 2>&1
  # Without the merge in progress the cases below would pass as plain commits.
  if ! bare git -C "$repo" rev-parse -q --verify MERGE_HEAD > /dev/null; then
    echo "varka_precommit selftest: the merge fixture did not start a merge"
    fails=$((fails + 1))
  fi
  py_case "a merge carrying an unformatted file of the other side" no
  printf 'y=2\n' >> "$repo/Up.py"
  bare git -C "$repo" add Up.py
  py_case "a merge whose resolution writes into an unformatted file" yes
  bare git -C "$repo" merge --abort > /dev/null 2>&1 || {
    echo "varka_precommit selftest: the merge fixture did not abort"
    fails=$((fails + 1))
  }
  printf 'x=1\n' > "$repo/Own.py"
  bare git -C "$repo" add Own.py
  py_case "a commit adding an unformatted Python file" yes

  if [ "$outer_head" != "$(bare git -C "$root" rev-parse HEAD 2>/dev/null || echo none)" ]; then
    echo "varka_precommit selftest: the fixture moved this repository's HEAD"
    fails=$((fails + 1))
  fi
  # The push check's rules over their fixtures (VARKA-563) ride here, in the Build's lint step.
  if ! out="$(python3 dev/varka_push_check.py --self-test 2>&1)"; then
    echo "$out"
    echo "varka_precommit selftest: dev/varka_push_check.py --self-test failed"
    fails=$((fails + 1))
  fi
  # The regeneration's skip decision (VARKA-626) rides here as well.
  if ! out="$(python3 dev/varka_regen_inputs.py --selftest 2>&1)"; then
    echo "$out"
    echo "varka_precommit selftest: dev/varka_regen_inputs.py --selftest failed"
    fails=$((fails + 1))
  fi
  # And the kernel-history reader's case keying (VARKA-383): merged shards of two widths.
  if ! out="$(python3 dev/varka_kernel_history.py --selftest 2>&1)"; then
    echo "$out"
    echo "varka_precommit selftest: dev/varka_kernel_history.py --selftest failed"
    fails=$((fails + 1))
  fi
  if [ "$fails" -eq 0 ]; then echo "varka_precommit selftest: ok"; fi
  exit "$fails"
fi

install_merge_driver() {
  # The merge driver for the generated files (VARKA-546), which sql/varka/.gitattributes names.
  # It finds the script through the worktree's top (the directory itself where git has none),
  # so it runs the script of the branch being merged into; a branch that predates the script
  # falls back to git's own text merge, with a warning. git shell-quotes the repository path %P
  # itself (the temporary files %O %A %B have plain names), so %P stays outside the warning's
  # quotes. The inner merges of a criss-cross merge (merge bases that are merged first) take
  # the text merge, never the driver, since their result is only a base. The docs file sits
  # outside sql/varka, and a docs/.gitattributes would not be Varka-scoped, so its rule goes to
  # the repository's info/attributes, which every worktree reads.
  git config merge.varka-generated.name "Varka generated files, merged per key" || return 1
  driver='s="$(git rev-parse --show-toplevel 2>/dev/null || pwd)/dev/varka_generated_merge.py";'
  driver+=' if [ -x "$s" ]; then "$s" driver %O %A %B %P; else'
  driver+=' echo "varka merge: no $s, so a plain text merge of" %P >&2;'
  driver+=' git merge-file -L ours -L base -L theirs %A %O %B; fi'
  git config merge.varka-generated.driver "$driver" || return 1
  git config merge.varka-generated.recursive text || return 1
  common="$(git rev-parse --git-common-dir)" || return 1
  attributes="$common/info/attributes"
  mkdir -p "$(dirname "$attributes")" || return 1
  rule='docs/sql-varka.md merge=varka-generated'
  # A file someone else wrote may lack its final newline, and the rule would join its last
  # line; any rule already naming the docs file's merge, however spaced, is kept as it is.
  if ! grep -qE '^docs/sql-varka\.md[[:space:]]+merge=' "$attributes" 2>/dev/null; then
    if [ -s "$attributes" ] && [ -n "$(tail -c1 "$attributes")" ]; then
      echo >> "$attributes" || return 1
    fi
    echo "$rule" >> "$attributes" || return 1
  fi
  echo "installed the varka-generated merge driver and $attributes"
}

if [ "${1:-}" = "--install-merge-driver" ]; then
  # What a Build installs before it merges master into a branch (dev/varka_ci_checkout.sh):
  # no hooks.
  install_merge_driver || exit 1
  exit 0
fi

if [ "${1:-}" = "--install-hook" ]; then
  # Hooks live in the main repository's .git/hooks and are shared by every worktree, so the
  # hook must find this script through the worktree it runs in, never through the path of the
  # worktree that installed it: a hardcoded root breaks every worktree's commits the day that
  # one is removed (which is exactly what happened when the merged task worktrees were pruned).
  # The commit-msg hook checks the message's attribution (dev/varka_msg_check.py), and the
  # pre-push hook refuses a branch pushed to vecbricks/varka and re-runs both checks over what
  # is pushed (dev/varka_prepush.sh). A worktree whose branch predates a script skips its hook.
  hooks="$(git rev-parse --git-path hooks)"
  install_hook() { # name command
    # A hook this script did not write is kept beside it rather than lost.
    if [ -f "$hooks/$1" ] && ! grep -q 'dev/varka_' "$hooks/$1"; then
      mv "$hooks/$1" "$hooks/$1.before-varka"
      echo "kept the existing $1 hook as $hooks/$1.before-varka"
    fi
    printf '#!/usr/bin/env bash\ntop="$(git rev-parse --show-toplevel)"\n%s\n' "$2" \
      > "$hooks/$1"
    chmod +x "$hooks/$1"
    echo "installed $hooks/$1"
  }
  install_hook pre-commit \
    '[ -x "$top/dev/varka_precommit.sh" ] || exit 0; exec "$top/dev/varka_precommit.sh"'
  install_hook commit-msg \
    '[ -x "$top/dev/varka_msg_check.py" ] || exit 0; exec "$top/dev/varka_msg_check.py" commit "$1"'
  install_hook pre-push \
    '[ -x "$top/dev/varka_prepush.sh" ] || exit 0; exec "$top/dev/varka_prepush.sh" "$@"'
  install_merge_driver || exit 1
  exit 0
fi

# Whether a line-anchored finding is reported only when this commit wrote the line. It is on
# for the two git-driven modes and off when files are named explicitly, since naming a file is
# a request to see everything in it.
scoped=1
diff_base="--cached"
lint_mode=("--cached")
if [ "${1:-}" = "--range" ]; then
  [ -n "${2:-}" ] || usage
  diff_base="$2"
  lint_mode=("--range" "$2")
  mapfile -t files < <(git diff --name-only --diff-filter=ACMR "$2")
elif [ "$#" -gt 0 ] && [ "$1" != "--working-tree" ]; then
  files=("$@")
  scoped=0
  lint_mode=("$@")
elif [ "${1:-}" = "--working-tree" ]; then
  diff_base="HEAD"
  lint_mode=("--working-tree")
  mapfile -t files < <({ git diff --name-only --diff-filter=ACM HEAD; git ls-files --others --exclude-standard; } | sort -u)
else
  mapfile -t files < <(git diff --cached --name-only --diff-filter=ACM)
fi
[ "${#files[@]}" -gt 0 ] || { echo "nothing to check"; exit 0; }

findings=0
note() { findings=$((findings + 1)); echo "$1"; }

# The lines this commit writes, per file, as an associative array keyed "path:line". A hook
# that reports every offending line in a file it merely touches reports work nobody in this
# commit did - an upstream merge, a file whose house style predates the rule - and the only
# way past it is --no-verify, which switches every other check off too. So a line-anchored
# finding is raised only for a line in the diff. Whole-file checks below are unaffected.
declare -A written
# The merge being committed, when there is one: in the staged mode with MERGE_HEAD set. Its own
# files (`merge_file`) are those whose staged content differs from both parents, the file-level
# twin of the line rule below, as dev/varka_lint.py cuts a merge's files; a file the merge only
# carries in from the other side is not among them.
merge_head=""
declare -A merge_file
if [ "$scoped" -eq 1 ] && [ "$diff_base" = "--cached" ] \
    && merge_head="$(git rev-parse -q --verify MERGE_HEAD)"; then
  while IFS= read -r -d '' f; do
    merge_file["$f"]=1
  done < <(git diff -z --cached --name-only --no-renames "$merge_head")
else
  merge_head=""
fi
scope_file() {
  local f="$1" range start count
  if [ "$scoped" -eq 0 ]; then return; fi
  if ! git ls-files --error-unmatch -- "$f" > /dev/null 2>&1; then
    # Untracked: every line is this commit's.
    written["$f:*"]=1
    return
  fi
  while IFS= read -r range; do
    start="${range%%,*}"; count="${range##*,}"
    [ "$range" = "$start" ] && count=1
    for ((i = 0; i < count; i++)); do written["$f:$((start + i))"]=1; done
  done < <(git diff -U0 "$diff_base" -- "$f" | sed -n 's/^@@ -[^ ]* +\([0-9,]*\) @@.*/\1/p')
  # During a merge a line is the commit's only if the other side lacks it too: the lines the
  # merge brings in were checked on the side that wrote them.
  if [ -n "$merge_head" ]; then
    local -A theirs=()
    while IFS= read -r range; do
      start="${range%%,*}"; count="${range##*,}"
      [ "$range" = "$start" ] && count=1
      for ((i = 0; i < count; i++)); do theirs["$((start + i))"]=1; done
    done < <(git diff -U0 --cached "$merge_head" -- "$f" \
      | sed -n 's/^@@ -[^ ]* +\([0-9,]*\) @@.*/\1/p')
    local key
    for key in "${!written[@]}"; do
      [[ "$key" == "$f:"* ]] || continue
      [ -n "${theirs["${key#"$f:"}"]:-}" ] || unset 'written[$key]'
    done
  fi
}
wrote_line() { # file line
  [ "$scoped" -eq 0 ] && return 0
  [ -n "${written["$1:*"]:-}" ] && return 0
  [ -n "${written["$1:$2"]:-}" ]
}
is_code() { [[ "$1" =~ \.(scala|java|py)$ ]]; }
is_text() { [[ "$1" =~ \.(scala|java|py|md|sh)$ ]] && [[ "$1" != */benchmarks/* ]] && [[ "$1" != sql/varka/papers/* ]]; }
is_varka() { [[ "$1" == sql/varka/* || "$1" == */varka/* ]]; }

docs_changed=0
for f in "${files[@]}"; do
  [ -f "$f" ] || continue
  scope_file "$f"
  [[ "$f" =~ \.md$ ]] && docs_changed=1
  if is_text "$f"; then
    # Non-ASCII outside string literals: drop "..." spans first, then look.
    while IFS= read -r line; do
      wrote_line "$f" "$line" && note "$f:$line: non-ASCII outside a string literal"
    done < <(sed -E 's/"([^"\\]|\\.)*"//g' "$f" | grep -n -P '[^\x00-\x7F]' | cut -d: -f1 \
      | while read -r n; do
          # Report the original line's number; sed kept line numbering.
          echo "$n"
        done)
  fi
  if is_code "$f"; then
    # `single_ok` is ruff's E501 exemption, and it applies to Python only: a line whose
    # content is one whitespace-separated chunk - a bare `"pyspark.sql.tests.very.long.name",`
    # in a module list, say - has no wrap point, so reporting it asks for an edit that cannot
    # be made. Scalastyle and checkstyle grant no such exemption, so Scala and Java stay
    # strict. Without this the scan fires on upstream files a merge merely carries along,
    # which teaches everyone to pass --no-verify.
    single_ok=0
    [[ "$f" =~ \.py$ ]] && single_ok=1
    while IFS= read -r hit; do
      wrote_line "$f" "${hit%%:*}" && note "$f:$hit: line over 100 columns"
    done < <(awk -v single_ok="$single_ok" 'length > 100 && $0 !~ /^[[:space:]]*(import|package) / && $0 !~ /https?:\/\// && !(single_ok && NF < 2) { print FNR ": " length " chars" }' "$f")
  fi
  if is_text "$f"; then
    # Every line, not only the commit's: see the header. `=======` alone is left out, since a
    # Markdown setext heading underlines with it.
    while IFS= read -r hit; do
      note "$f:$hit: merge-conflict marker"
    done < <(grep -n -E '^(<<<<<<<|>>>>>>>) ' "$f" | cut -d: -f1)
  fi
  if is_varka "$f" && is_text "$f"; then
    # In code any mention is a marker; in Markdown only the marker form is, since the notes
    # that state this rule have to name the words.
    if [[ "$f" =~ \.md$ ]]; then pattern='^[[:space:]]*(TODO|FIXME)\b|\b(TODO|FIXME):'
    else pattern='\b(TODO|FIXME)\b'; fi
    while IFS= read -r hit; do
      wrote_line "$f" "$hit" \
        && note "$f:$hit: TODO/FIXME marker; record it in the plan instead"
    done < <(grep -n -E "$pattern" "$f" | cut -d: -f1)
  fi
  if [[ "$f" =~ \.(scala|java|py|sh)$ ]] && [[ "$f" != dev/* ]] \
      && { is_varka "$f" || [[ "${f##*/}" == Varka* ]]; }; then
    # History in a comment: a line the commit adds whose comment says what the code used to do.
    # Only the comment is read - a whole comment line, or the text after `//` or `#` - so a
    # string literal or a test title is left alone. The instrumental "used to" passes: after a
    # form of "be", with at most one word between ("is also used to"), after "it's" or
    # "that's", and at the start of a comment line, where a wrapped sentence puts it.
    while IFS= read -r hit; do
      wrote_line "$f" "$hit" \
        && note "$f:$hit: a comment that narrates history ('used to', 'the old', \
'since VARKA-n'); say what the code does, and leave the history to the plan and git \
(sql/varka/AGENTS.md)"
    done < <(perl -ne '
      my $c;
      if (/^\s*(?:\/\/|\/?\*|#)(.*)$/) { $c = $1 } elsif (/(?:\/\/|#)(.*)$/) { $c = $1 }
      next unless defined $c;
      my $u = $c;
      $u =~ s/\b(?:is|are|be|been|being|was|were|it.s|that.s)\s+(?:\w+\s+)?used to\b//gi;
      $u =~ s/^\s*used to\b//i;
      print "$.\n" if $u =~ /\bused to\b/i || $c =~ /\bthe old\b/i || $c =~ /\bsince VARKA-\d+/i;
    ' "$f")
  fi
  if [[ "$f" == */src/main/* && "$f" =~ \.(scala|java)$ ]] \
      && { is_varka "$f" || [[ "${f##*/}" == Varka* ]]; } \
      && [[ ! "$f" =~ /(VarkaSegments|VarkaVectorSupport|VarkaMorsel)\.java$ ]]; then
    while IFS= read -r hit; do
      wrote_line "$f" "$hit" \
        && note "$f:$hit: raw .reinterpret(; map an address through VarkaSegments.map or \
VarkaVectorSupport.ofAddress, so the memory sanitizer sees it (VARKA-263)"
    done < <(grep -n -F '.reinterpret(' "$f" | cut -d: -f1)
  fi
done

# ruff answers for whole files, so a merge's Python is cut by file: the files whose content
# differs from both parents, which a resolution, an edit in the merge or two sides merged into
# one file make, and which so were never checked whole. A merge of Varka's master otherwise
# hands ruff every upstream file an earlier apache/spark sync carried, among them
# sql/gen-sql-functions-docs.py, which apache/spark does not format and dev/lint-python, whose
# paths leave it out, never checks. --force-exclude keeps pyproject.toml's exclusions (the
# generated *_pb2.py files) for files named on the command line, as CI's directory runs do.
py_files=()
for f in "${files[@]}"; do
  [ -f "$f" ] && [[ "$f" =~ \.py$ ]] || continue
  if [ -z "$merge_head" ] || [ -n "${merge_file["$f"]:-}" ]; then py_files+=("$f"); fi
done
if [ "${#py_files[@]}" -gt 0 ]; then
  # The pin of dev/requirements.txt, which the lint job of build_and_test.yml installs too; read
  # here so that the messages cannot drift from it. The ruff on PATH runs if it is at the pin, else
  # the venv's (VARKA_VENV, default ~/.venv-ruff, as dev/varka_ops/common.sh has it) if that one
  # is, so a hook run from a shell without the venv on PATH still lints.
  pin="$(grep -m1 '^ruff==' dev/requirements.txt 2> /dev/null || echo ruff)"
  venv="${VARKA_VENV:-$HOME/.venv-ruff}"
  ruff_bin=""; ruff_have=""
  for cand in "$(command -v ruff 2> /dev/null || true)" "$venv/bin/ruff"; do
    [ -n "$cand" ] && [ -x "$cand" ] || continue
    have="$("$cand" --version 2> /dev/null | awk '{print $2}')"
    if [ -z "$ruff_bin" ] || [ "ruff==$have" = "$pin" ]; then
      ruff_bin="$cand"; ruff_have="$have"
    fi
    [ "ruff==$have" = "$pin" ] && break
  done
  if [ -n "$ruff_bin" ] && [ "$ruff_bin" != "$(command -v ruff 2> /dev/null)" ]; then
    echo "varka_precommit: using $ruff_bin (ruff on PATH is missing or not at $pin)" >&2
  fi
  if [ -z "$ruff_bin" ]; then
    note "ruff not found on PATH or in $venv/bin: CI runs ruff check and ruff format over \
${#py_files[@]} Python file(s) with $pin (dev/requirements.txt's pin, which the Build's lint job \
installs); install it into a venv: python3 -m venv $venv && $venv/bin/pip install '$pin'"
  elif [ "$pin" != ruff ] && [ "ruff==$ruff_have" != "$pin" ]; then
    note "ruff: $ruff_bin is ruff ${ruff_have:-of an unknown version}, not $pin, the pin of \
dev/requirements.txt that the Build's lint job installs: $venv/bin/pip install '$pin'"
  else
    while IFS= read -r hit; do
      note "ruff check: $hit"
    done < <("$ruff_bin" check --force-exclude --output-format concise "${py_files[@]}" 2>&1 \
      | grep -E '^[^ ]+:[0-9]+:[0-9]+:')
    while IFS= read -r hit; do
      note "ruff format: $hit would be reformatted; run ruff format on it"
    done < <("$ruff_bin" format --check --force-exclude "${py_files[@]}" 2>&1 \
      | sed -n 's/^Would reformat: //p')
  fi
fi

# That no benchmark's text pins a CPU is a case of the CPU class tool's self-test.
if ! printf '%s\n' "${files[@]}" | grep -qx "dev/varka_cpu_class.py" \
    && printf '%s\n' "${files[@]}" \
      | grep -qE 'Benchmark\.(java|scala)$|^sql/varka/skills/benchmarking\.md$'; then
  if ! out="$(python3 dev/varka_cpu_class.py --selftest 2>&1)"; then
    echo "$out" | sed "s|^|varka_cpu_class selftest: |"
    findings=$((findings + 1))
  fi
fi

# The benchmark diff carries its own check of the one thing a reader cannot see
# it get wrong: a row key that collides silently drops a row from the requote,
# which is the closing step of every regeneration.
for tool in varka_bench_diff varka_bench_gate varka_lint varka_msg_check varka_matrix_shards \
    varka_session_lint varka_cpu_class varka_bench_sections varka_never_slower \
    varka_nanos_costs varka_never_slower_ci varka_zone_two_lane; do
  if printf '%s\n' "${files[@]}" | grep -qx "dev/$tool.py"; then
    if ! out="$(python3 "dev/$tool.py" --selftest 2>&1)"; then
      echo "$out" | sed "s|^|$tool selftest: |"
      findings=$((findings + 1))
    fi
  fi
done

# The scheduled-failure reporter's tests hold its issue/comment decision, which no run
# exercises until a night goes red.
if printf '%s\n' "${files[@]}" | grep -qE '^dev/varka_scheduled_failure(_test)?\.py$'; then
  if ! out="$(python3 dev/varka_scheduled_failure_test.py 2>&1)"; then
    echo "$out" | sed "s|^|varka_scheduled_failure tests: |"
    findings=$((findings + 1))
  fi
fi

# This script's own check, for the same reason: the column rule answers differently per
# language, and a change to it is invisible until a commit in some other worktree fires.
if printf '%s\n' "${files[@]}" | grep -qx "dev/varka_precommit.sh"; then
  if ! out="$("$0" --selftest 2>&1)"; then
    echo "$out" | sed "s|^|self: |"
    findings=$((findings + 1))
  fi
fi

# A committed results file must satisfy its invariants whatever its numbers are.
if printf '%s\n' "${files[@]}" | grep -qE '^sql/.*/benchmarks/Varka.*-results\.txt$'; then
  while IFS= read -r f; do
    out="$(python3 dev/varka_bench_gate.py "$f" 2>&1)" || {
      echo "$out" | sed 's/^/bench gate: /'
      findings=$((findings + 1))
    }
  done < <(printf '%s\n' "${files[@]}" | grep -E '^sql/.*/benchmarks/Varka.*-results\.txt$')
fi

# SKILLS.md is generated from the lesson files under sql/varka/skills/, so a lesson added
# without regenerating it leaves the index wrong rather than merely short - and the index is
# the only way anything finds a lesson.
if printf '%s\n' "${files[@]}" | grep -qE '^(SKILLS\.md|sql/varka/skills/.*\.md)$' \
    && [ -x dev/varka_toc.py ]; then
  out="$(dev/varka_toc.py --check SKILLS.md --from sql/varka/skills 2>&1)"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "$out" | sed 's/^/contents: /'
    findings=$((findings + rc))
  fi
fi

# The calibration table is printed from one file per entry under sql/varka/skills/calibration/
# (VARKA-384), so a malformed entry file - a field missing, a name that is not its task's - would
# drop or garble its row in every plan's reading of the table without anyone seeing it.
if printf '%s\n' "${files[@]}" \
    | grep -qE '^(sql/varka/skills/calibration/.*|dev/varka_calibration\.py)$' \
    && [ -x dev/varka_calibration.py ]; then
  out="$(dev/varka_calibration.py --check 2>&1)"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "$out" | sed 's/^/calibration: /'
    findings=$((findings + rc))
  fi
fi

# The two-lane record of the zone conversions is what its named runs render (VARKA-689).
two_lane_inputs='^(dev/varka_zone_two_lane\.py|sql/varka/plans/m9/results/VARKA-689-'
two_lane_inputs+='|sql/core/benchmarks/VarkaTimestamp[A-Za-z]*BaselineBenchmark-)'
if printf '%s\n' "${files[@]}" | grep -qE "$two_lane_inputs"; then
  out="$(python3 dev/varka_zone_two_lane.py --check 2>&1)" || {
    echo "$out" | sed 's/^/two-lane record: /'
    findings=$((findings + 1))
  }
fi

# A milestone counts its progress in the census and the cast matrix, rendered from the registry,
# the coverage table and a curated half (VARKA-328): a change to any input that leaves the committed
# files stale moves the milestone's headline without anyone seeing it. The docs file holds the
# census's support table (VARKA-353), so a hand edit of that block fails here. The catalogue check
# fails while a plan still cites a path the scope catalogue moved away from.
census_inputs='^(dev/varka_census\.py|dev/varka_catalogue_move\.sh|sql/varka/coverage\.json'
census_inputs+='|sql/varka/types\.tsv|docs/sql-varka\.md'
census_inputs+='|sql/varka/plans/.*'
census_inputs+='|sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka'
census_inputs+='/Varka([A-Za-z]*Conformance(Suite)?|CensusFiles)\.java'
census_inputs+='|sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/analysis'
census_inputs+='/FunctionRegistry\.scala)$'
if printf '%s\n' "${files[@]}" | grep -qE "$census_inputs"; then
  for check in "dev/varka_census.py --check" "dev/varka_catalogue_move.sh --check 9 10"; do
    out="$($check 2>&1)" || {
      echo "$out" | sed 's/^/census: /'
      findings=$((findings + 1))
    }
  done
fi

# Every exhaustive sweep is listed once in sql/varka/ci/sweeps.tsv, as the job that runs it can
# select it (VARKA-573): a change to a test source that reads a sweep property, to the manifest or
# to the script re-runs the check, so a sweep cannot go unscheduled unseen.
sweep_inputs='^(dev/varka_sweeps\.py|sql/varka/ci/sweeps\.tsv|sql/[a-z]+/src/test/.*\.(java|scala))$'
if printf '%s\n' "${files[@]}" | grep -qE "$sweep_inputs" && [ -x dev/varka_sweeps.py ]; then
  out="$(dev/varka_sweeps.py --check 2>&1)" || {
    echo "$out" | sed 's/^/sweeps: /'
    findings=$((findings + 1))
  }
fi

# The tool index lists every entry under dev/ whose name starts with varka (VARKA-702), and
# every such Python tool answers --help (VARKA-707): a commit that adds or changes one, or edits
# the index, re-runs the check, so a tool cannot land without its bullet or its usage. A commit
# that only deletes a tool is not in this hook's file list; the docs job, which runs the same
# check, catches the bullet it leaves behind.
tool_inputs='^(dev/varka[^/]*(/.*)?|sql/varka/\.agents/tools\.md)$'
if printf '%s\n' "${files[@]}" | grep -qE "$tool_inputs" && [ -x dev/varka_tools_lint.py ]; then
  out="$(dev/varka_tools_lint.py 2>&1)" || {
    echo "$out" | sed 's/^/tool index: /'
    findings=$((findings + 1))
  }
fi

# A lane is wired at sites no compiler checks (VARKA-474 2.3): a change to the lane's members,
# its compiler admission, the script or a site it walks re-runs the walk, so a site a new lane
# misses is a line here rather than a silent decline at run time. So does a change to any main
# file the script reads for switches over a lane (VARKA-803).
lane_inputs='^(dev/varka_new_lane\.py|sql/varka/plans/m9/census\.tsv|sql/varka/(fuzz/)?types\.tsv'
lane_inputs+='|sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/.*\.java'
lane_inputs+='|sql/core/src/main/java/org/apache/spark/sql/execution/.*\.java'
lane_inputs+='|sql/catalyst/src/test/.*/(VarkaFuzzTypes\.java|VarkaCoverageSuite\.scala'
lane_inputs+='|VarkaWidthAuditShapes\.scala)'
lane_inputs+='|sql/(catalyst|core)/src/test/java/.*/Varka[A-Za-z]*Benchmark\.java)$'
if printf '%s\n' "${files[@]}" | grep -qE "$lane_inputs" && [ -x dev/varka_new_lane.py ]; then
  # The whole report on a failure: its lines name the lane or type, and a failure of the script
  # itself (a moved file, a renamed column) prints no "missing" line at all.
  out="$(dev/varka_new_lane.py --check 2>&1)" || {
    echo "$out" | grep -v ': no site is missing' | sed 's/^/new lane: /'
    findings=$((findings + 1))
  }
fi

if [ "$docs_changed" -eq 1 ] && [ -x dev/varka_quote_check.py ]; then
  out="$(dev/varka_quote_check.py 2>&1)"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "$out" | grep -E 'ORPHAN|orphan' | sed 's/^/quote check: /'
    findings=$((findings + rc))
  fi
fi

# The structured rules (VARKA-492), over the same files and, when scoped, the same lines.
if [ -x dev/varka_lint.py ]; then
  while IFS= read -r hit; do
    [ -n "$hit" ] && note "$hit"
  done < <(dev/varka_lint.py "${lint_mode[@]}" 2>&1)
fi

# Answers belong in the expression harness and a session test checks a path (VARKA-509): a
# suite that compares many expressions' rows through a session pays the session's planning and
# task costs on every one. A whole-file check, since the count is the suite's, not a line's.
session_suites=()
for f in "${files[@]}"; do
  [ -f "$f" ] && [[ "$f" =~ /src/test/(scala|java)/.*/Varka[A-Za-z0-9_]*Suite\.(scala|java)$ ]] \
    && session_suites+=("$f")
done
# A suite the commit adds is held to the rule; a suite it changes fails only when the change
# takes it over the rule, so that editing a suite already over it, before it moves to the
# harness, is not blocked. The latter is printed, not counted.
if [ "${#session_suites[@]}" -gt 0 ] && [ -x dev/varka_session_lint.py ]; then
  for f in "${session_suites[@]}"; do
    hit="$(dev/varka_session_lint.py "$f" 2>&1)" && continue
    if git cat-file -e "HEAD:$f" 2>/dev/null &&
        ! dev/varka_session_lint.py "HEAD:$f" > /dev/null 2>&1; then
      echo "$hit" | sed 's/^/(over the rule before this change, not counted) /'
    else
      echo "$hit" | while IFS= read -r line; do [ -n "$line" ] && echo "$line"; done
      findings=$((findings + $(echo "$hit" | grep -c .)))
    fi
  done
fi

# A row is the only record of why a change exists, and nothing else checks what it cites
# (VARKA-473): a run whose head is another commit, a results file never committed, a section
# that moved, a repeated row number. The run-head check needs `gh`; the docs job runs it whole.
rows_re='^sql/varka/plans/(.*/PLAN\.md|m[0-9]+/rows/[0-9]+\.md)$'
# The lists whose accepted failures carry a row and a date (VARKA-805), and their two registries.
dated_re='^(dev/varka_ops/(accepted|merge-exceptions)\.tsv|dev/varka_scoped_suites\.sh'
dated_re+='|sql/varka/matrix/skips(\.tsv|\.d/.*)|sql/varka/fuzz/known_failures\.tsv)$'
if printf '%s\n' "${files[@]}" | grep -qE "$rows_re" && [ -x dev/varka_plan_lint.py ]; then
  out="$(dev/varka_plan_lint.py --check --offline 2>&1)"; rc=$?
  # The row files and the marker agree (VARKA-646); a no-op before a milestone moves its table.
  out2="$(python3 dev/varka_plan_rows.py check 2>&1)"; rc2=$?
  if [ "$rc" -ne 0 ] || [ "$rc2" -ne 0 ]; then
    { echo "$out"; echo "$out2"; } | sed 's/^/plan lint: /'
    findings=$((findings + rc + rc2))
  fi
fi
if [ -x dev/varka_plan_lint.py ] &&
    printf '%s\n' "${files[@]}" | grep -qE "$rows_re|$dated_re"; then
  out="$(dev/varka_plan_lint.py --dated 2>&1)"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "$out" | sed 's/^/plan lint: /'
    findings=$((findings + rc))
  fi
fi

if [ "$findings" -eq 0 ]; then
  echo "varka pre-commit: ${#files[@]} file(s), no findings"
else
  echo "varka pre-commit: $findings finding(s)"
fi
exit "$findings"
