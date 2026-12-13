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
# Start a Varka task the way every task here starts: a worktree and branch off
# the base repository's master, and a plan file from the template with the
# sections the plans have converged on.
#
#   dev/varka_task_new.sh 37 "weekofyear by the Thursday rule"
#   dev/varka_task_new.sh 37 "..." --dir /somewhere/else
#   dev/varka_task_new.sh 357 --part 357a1 [--branch <name>] [--base <ref>] [--dry-run]
#
# Creates ../varka-<n> on branch varka-<n> at origin/master, writes
# sql/varka/plans/m<k>/VARKA-<n>.md there for the milestone whose PLAN.md task table holds the
# row `| <n> |` (the highest m<k> with a PLAN.md when no table has it yet, for a row about to be
# added) from sql/varka/plans/TEMPLATE_TASK.md,
# and installs the pre-commit check in that worktree. It does not commit: the
# first commit is the plan, once its admission check is done, per the template.
# Refuses to overwrite an existing plan file or reuse an existing branch.
#
# --part starts one part of a row that has a plan already, and writes no plan file. The branch
# is the one the part's sheet names (its "**Branch:** `varka-<part>-...`" line in the row's plan
# on origin/master; a plan of one part names it `--part <n>`), or --branch; the worktree is
# ../<branch>, or --dir. It is cut with --no-track from origin/master, or from --base. A sheet
# that says "from master after <parts> merged" is refused until each of those parts has a merged
# pull request (gh, by its sheet's branch) or a commit on origin/master whose subject is its
# sheet's title; a base it cannot read (another branch, a wait in words) is refused too, and
# --base <ref> skips the check. A sheet it cannot find needs both --branch and --base. It
# refuses a branch that exists here, on the base remote or on the fork (VARKA_FORK_REMOTE,
# default `fork`), naming who holds it. --dry-run prints what it would do and changes nothing
# but the fetch of origin/master.
set -euo pipefail
usage() { sed -n '17,/^[^#]/p' "$0" | sed '$d'; exit "${1:-2}"; }
case "${1:-}" in -h|--help) usage 0 ;; esac
[ "$#" -ge 2 ] || usage
n="$1"; shift
title=""
case "$1" in --*) ;; *) title="$1"; shift ;; esac
dir=""; part=""; want_branch=""; base_ref=""; dry=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help) usage 0 ;;
    --dir|--part|--branch|--base)
      [ "$#" -ge 2 ] || usage
      case "$1" in
        --dir) dir="$2" ;; --part) part="$2" ;;
        --branch) want_branch="$2" ;; --base) base_ref="$2" ;;
      esac
      shift 2 ;;
    --dry-run) dry=1; shift ;;
    *) usage ;;
  esac
done
if [ -n "$part" ]; then
  [ -z "$title" ] || { echo "--part takes no title: a part continues its row's plan" >&2; exit 2; }
else
  [ -n "$title" ] || usage
  [ -z "$want_branch$base_ref" ] && [ "$dry" -eq 0 ] \
    || { echo "--branch, --base and --dry-run go with --part" >&2; exit 2; }
fi
[[ "$n" =~ ^[0-9]+$ ]] || { echo "task number must be an integer, got '$n'" >&2; exit 2; }
root="$(git rev-parse --show-toplevel)"
remote="${VARKA_BASE_REMOTE:-origin}"

# One part's sheet, read from the row's plan on the base remote's master: the first
# "**Branch:** `varka-<part>` or `varka-<part>-...`" line, the heading above it (outside code
# fences), the "**Title:**" in the same paragraph, and the first sentence after the branch name
# up to the next bold, parenthesis or blank line ("from master after 357a1 merged"). The base is
# checkable (clean=1) when that sentence is empty, or names master and no other branch, and its
# waits, if any, are part ids alone. Prints key=value lines; exits 1 with no such line.
SHEET_PY='
import re, sys
part, text = sys.argv[1], sys.stdin.read()
m = re.search(r"\*\*Branch:\*\*\s*`(varka-" + re.escape(part) + r"(?:-[^`\s]*)?)`", text)
if not m:
    sys.exit(1)
before = text[: m.start()]
heading, fenced = "", False
for line in before.splitlines():
    if line.startswith("```"):
        fenced = not fenced
    elif not fenced and re.match(r"#+ ", line):
        heading = line.lstrip("#").strip()
para = re.split(r"\n\s*\n", before)[-1]
titles = re.findall(r"\*\*Title:\*\*\s*`([^`]+)`", para)
rest = re.split(r"\*\*|\(|;|\n\s*\n", text[m.end():])[0]
clause = re.split(r"\. ", " ".join(rest.split()))[0].strip(" ,.")
waits = []
clean = int(not clause or (
    re.search(r"\bfrom `?(origin/)?master\b", clause) is not None
    and re.search(r"`varka-|\bon top of\b|\bstack", clause) is None))
after = re.search(r"\bafter\b(.*)", clause)
if after:
    pid = r"\b\d+[A-Za-z]\w*\b"
    waits = re.findall(pid, after.group(1))
    left = re.sub(pid + r"|\band\b|\bmerged\b|[,.\s]", "", after.group(1))
    clean = int(clean and bool(waits) and not left)
print("branch=" + m.group(1))
print("heading=" + heading)
print("title=" + (" ".join(titles[-1].split()) if titles else ""))
print("clause=" + clause)
print("waits=" + " ".join(waits))
print("clean=%d" % clean)
'

# The plan file of row <n> on the base remote's master, or nothing.
plan_of() {
  git -C "$root" ls-tree -r --name-only "$remote/master" sql/varka/plans \
    | grep "/VARKA-$1\.md$" | head -1 || true
}

# Reads part $1's sheet into s_branch, s_heading, s_title, s_clause, s_waits, s_clean and
# s_plan; returns 1 when its row has no plan or the plan no branch line for it.
read_sheet() {
  local row="${1%%[!0-9]*}" out line
  s_branch=""; s_heading=""; s_title=""; s_clause=""; s_waits=""; s_clean=1
  s_plan="$(plan_of "$row")"
  [ -n "$s_plan" ] || return 1
  out="$(git -C "$root" show "$remote/master:$s_plan" | python3 -c "$SHEET_PY" "$1")" || return 1
  while IFS= read -r line; do
    case "$line" in
      branch=*) s_branch="${line#*=}" ;; heading=*) s_heading="${line#*=}" ;;
      title=*) s_title="${line#*=}" ;; clause=*) s_clause="${line#*=}" ;;
      waits=*) s_waits="${line#*=}" ;; clean=*) s_clean="${line#*=}" ;;
    esac
  done <<< "$out"
}

# Who holds branch $1, if anyone: a local branch (and its worktree), or a branch on the base
# remote or the fork (and its pull request, when gh answers). Prints one line each; nothing
# when the name is free.
holders() {
  local b="$1" wt r url pr heads
  if git -C "$root" show-ref --quiet "refs/heads/$b"; then
    wt="$(git -C "$root" worktree list --porcelain \
      | awk -v ref="branch refs/heads/$b" '/^worktree /{w=substr($0, 10)} $0==ref{print w}')"
    echo "a local branch here${wt:+, checked out in $wt}"
  fi
  for r in "$remote" "${VARKA_FORK_REMOTE:-fork}"; do
    url="$(git -C "$root" remote get-url "$r" 2>/dev/null)" || continue
    # An unreachable remote is a holder that cannot be ruled out, not a free name.
    if ! heads="$(git -C "$root" ls-remote --heads "$r" "refs/heads/$b" 2>/dev/null)"; then
      echo "unknown: the remote $r ($url) did not answer; retry when it does"
    elif [ -n "$heads" ]; then
      pr="$(gh pr list --repo "$repo" --head "$b" --state all --limit 1 \
        --json number,state,author --jq '.[] | "#\(.number), \(.state), by \(.author.login)"' \
        2>/dev/null || true)"
      echo "the remote $r ($url)${pr:+, pull request $pr}"
    fi
  done
}

# Has part $1 landed: a merged pull request from its sheet's branch, or a commit on the base
# remote's master whose whole subject is its sheet's title, with the " (#<n>)" a squash merge
# adds (so a revert, or a longer title that holds this one, does not count).
landed() {
  read_sheet "$1" || return 1
  [ -n "$(gh pr list --repo "$repo" --head "$s_branch" --state merged --limit 1 \
    --json number --jq '.[].number' 2>/dev/null || true)" ] && return 0
  [ -n "$s_title" ] && git -C "$root" log --format=%s "$remote/master" \
    | python3 -c 'import re, sys
t = re.escape(sys.argv[1])
sys.exit(not any(re.fullmatch(t + r"( \(#\d+\))?", s.rstrip("\n")) for s in sys.stdin))' "$s_title"
}

start_part() {
  local row="${part%%[!0-9]*}" branch base held w waits clean clause heading plan
  # A row whose plan is one part names it by the row alone: `--part 683`, `varka-683-build`.
  [ "$row" = "$n" ] && [[ "$part" =~ ^[0-9]+([A-Za-z][A-Za-z0-9]*)?$ ]] \
    || { echo "part '$part' is not a part of row $n (357a1 is a part of row 357)" >&2; exit 2; }
  repo="$(git -C "$root" remote get-url "$remote" \
    | sed -E 's#\.git$##; s#.*[:/]([^/]+/[^/]+)$#\1#')"
  git -C "$root" fetch -q "$remote" master
  plan="$(plan_of "$n")"
  [ -n "$plan" ] || { echo "row $n has no plan file on $remote/master; start it without --part" >&2
    exit 1; }
  if ! read_sheet "$part"; then
    [ -n "$want_branch" ] && [ -n "$base_ref" ] || {
      echo "$plan has no \"**Branch:** \`varka-$part...\`\" line, so its base is unread too;" \
        "name both with --branch and --base" >&2
      exit 1; }
  fi
  heading="$s_heading"; clause="$s_clause"; waits="$s_waits"; clean="$s_clean"
  branch="${want_branch:-$s_branch}"; local sheet_branch="$s_branch"
  [ -n "$dir" ] || dir="$(dirname "$root")/$branch"
  # git -C reads a relative path from the root; the user wrote it from the current directory.
  dir="$(realpath -m "$dir")"

  held="$(holders "$branch")"
  if [ -n "$held" ]; then
    if grep -qv '^unknown: ' <<< "$held"; then
      echo "branch $branch is taken; ask its holder first:" >&2
    else
      echo "cannot tell whether branch $branch is free:" >&2
    fi
    sed 's/^/  /' <<< "$held" >&2
    exit 1
  fi
  [ ! -e "$dir" ] || { echo "$dir already exists" >&2; exit 1; }

  if [ -n "$base_ref" ]; then
    base="$base_ref"
  elif [ "$clean" != 1 ]; then
    echo "the sheet's base is \"$clause\", which this script cannot check;" \
      "check it and pass --base <ref>" >&2
    exit 1
  else
    base="$remote/master"
    for w in $waits; do
      landed "$w" || { echo "the sheet's base is \"$clause\": part $w has not merged" \
        "(its branch: ${s_branch:-not found in its sheet}); wait, or pass --base <ref>" >&2
        exit 1; }
    done
  fi
  git -C "$root" rev-parse -q --verify "$base^{commit}" > /dev/null \
    || { echo "--base $base is not a commit here" >&2; exit 1; }

  local verb="" hooks=installed sha
  [ "$dry" -eq 0 ] || { verb="would make "; hooks="would install"; }
  sha="$(git -C "$root" rev-parse --short=11 "$base")"
  if [ "$dry" -eq 0 ]; then
    git -C "$root" worktree add -q --no-track -b "$branch" "$dir" "$base"
    if [ -x "$dir/dev/varka_precommit.sh" ]; then
      (cd "$dir" && dev/varka_precommit.sh --install-hook > /dev/null)
    fi
  fi
  if [ -z "$sheet_branch" ]; then heading="no sheet for $part"
  elif [ -z "$heading" ]; then heading="no heading above its branch line"; fi
  cat <<MSG
${verb}worktree: $dir (branch $branch at $base, $sha, no upstream)
hooks:    $hooks (dev/varka_precommit.sh --install-hook)
sheet:    $plan, "$heading"${clause:+; its base: $clause}
next:     follow the sheet and continue the plan that exists, no second plan file;
          before a push: dev/varka_ops/AGENTS.md (sql/varka/.agents/pull-requests.md,
          "The gate, the review and the push").
MSG
  exit 0
}

[ -z "$part" ] || start_part

branch="varka-$n"
[ -n "$dir" ] || dir="$(dirname "$root")/varka-$n"

if git -C "$root" show-ref --quiet "refs/heads/$branch"; then
  echo "branch $branch already exists; pick up the existing worktree instead" >&2; exit 1
fi
[ -e "$dir" ] && { echo "$dir already exists" >&2; exit 1; }
git -C "$root" fetch -q "$remote" master
# A task's plan lives with the milestone whose table holds its row. Two milestones can have a
# PLAN.md at once (the next one is planned while the current one runs), so the highest one is
# only the fallback for a row not yet in any table. The grep reads its whole input rather than
# `grep -q`: under pipefail, -q's early exit kills `git show` with SIGPIPE on a long PLAN.md and
# the match would read as a failure.
plans="$(git -C "$root" ls-tree --name-only "$remote/master" sql/varka/plans/ \
  | grep -E '/m[0-9]+$' | sed -E 's|.*/m||' | sort -n)"
milestone=""; held=""
for k in $plans; do
  # The row is a file when the milestone keeps its table one file a row (VARKA-646), a table
  # line otherwise; both are read from the ref, not the working tree. A row that milestone
  # marks "Moved" (to a later one, or "Moved back" to an earlier one) is only a record of the
  # move: the live row is taken from the highest milestone that does not mark it so.
  line="$(git -C "$root" show "$remote/master:sql/varka/plans/m$k/rows/$n.md" 2>/dev/null)" \
    || line="$(git -C "$root" show "$remote/master:sql/varka/plans/m$k/PLAN.md" 2>/dev/null \
      | grep "^| $n |" || true)"
  [ -n "$line" ] || continue
  held="$k"
  # The first bold marker is the row's state (as dev/varka_issues.py reads it).
  marker="$(sed -E 's/^[^*]*\*\*([^*]*)\*\*.*/\1/' <<< "$line")"
  case "$marker" in Moved*) ;; *) milestone="$k" ;; esac
done
[ -n "$milestone" ] || milestone="$held"
if [ -z "$milestone" ]; then
  for k in $plans; do
    git -C "$root" cat-file -e "$remote/master:sql/varka/plans/m$k/PLAN.md" 2>/dev/null \
      && milestone="$k"
  done
fi
[ -n "$milestone" ] || { echo "no sql/varka/plans/m<k>/PLAN.md on $remote/master" >&2; exit 1; }
plan="sql/varka/plans/m$milestone/VARKA-$n.md"
if git -C "$root" ls-tree -r --name-only "$remote/master" sql/varka/plans | grep "/VARKA-$n\.md$" > /dev/null; then
  echo "$plan already exists on $remote/master; this task has a plan;" \
    "start one of its parts with --part <part-id>" >&2
  exit 1
fi

git -C "$root" worktree add -q -b "$branch" "$dir" "$remote/master"
mkdir -p "$(dirname "$dir/$plan")"
sed -e "s/<n>/$n/g" -e "s/<title>/$title/" "$dir/sql/varka/plans/TEMPLATE_TASK.md" > "$dir/$plan"
if [ -x "$dir/dev/varka_precommit.sh" ]; then
  (cd "$dir" && dev/varka_precommit.sh --install-hook > /dev/null)
fi
cat <<MSG
worktree: $dir (branch $branch at $(git -C "$dir" rev-parse --short=11 HEAD))
plan:     $plan, from the template - fill sections 1-8 before the code
next:     the milestone row for VARKA-$n, marked Planned with the plan file linked;
          the admission check into section 2; dev/varka_emit.sh for section 3.3's counts;
          then the first commit is the plan.
MSG
