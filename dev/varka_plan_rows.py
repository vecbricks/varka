#!/usr/bin/env python3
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
"""A milestone plan's task table, kept one file a row (VARKA-646).

  dev/varka_plan_rows.py table [m8 ...]    # print the task table, in number order for rows/
  dev/varka_plan_rows.py row N             # print row N from whichever milestone holds it
  dev/varka_plan_rows.py check [m8 ...]    # are the row files and PLAN.md's marker consistent
  dev/varka_plan_rows.py split m8 [m9 ...] # the move: table lines to rows/<n>.md, verified
  dev/varka_plan_rows.py cross [--base REF]  # a branch made before the move crosses it
  dev/varka_plan_rows.py cross --finish    # after resolving a conflict of the merge cross made
  dev/varka_plan_rows.py --self-test

Two pull requests that edit neighbouring rows of one table conflict, since a three-way line merge
cannot tell neighbours from one row. When `m<n>/rows/` exists, each row is the file
`rows/<number>.md` holding the row's own table line, and `PLAN.md` holds a marker line
(`<!-- varka-task-table -->`) where the table was; the table is printed, not committed. Before
the move the table is in `PLAN.md` and every reader works on that too: the layout is chosen by
whether `rows/` exists. The tools that read the table (the plan lint, the issue mirror) take
their lines from `table_region` and `expanded_text` here.

`cross` is for a branch made before the move: it saves the branch's row edits, puts the table back
as the merge base had it, merges the base ref and writes the saved edits as row files. A row both
sides changed, or a number both added, is printed with its three lines and left to the author;
resolve it, then run `cross --finish`.
"""

import argparse
import glob
import json
import os
import re
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PLANS = "sql/varka/plans"
MARKER = "<!-- varka-task-table -->"
SENTENCE = (
    "The table is one file a row under `rows/`, named by the row's number; "
    "`dev/varka_plan_rows.py table` prints it and `row <n>` prints one row."
)
HEADER = "| task | what it is | where it came from | size |"
SEPARATOR = "| ---: | :--- | :--- | :--- |"
ROW = re.compile(r"^\| (\d+) \|")
FILE_NAME = re.compile(r"^(\d+)\.md$")
SAVED = "varka-plan-rows-cross.json"


def rel(path, root=ROOT):
    return os.path.relpath(path, root)


def plan_path(name, root=ROOT):
    """`m8` or `m8/PLAN.md` or a path -> the PLAN.md path."""
    if os.path.isfile(name):
        return os.path.abspath(name)
    return os.path.join(root, PLANS, name.removesuffix("/PLAN.md").strip("/"), "PLAN.md")


def all_plans(root=ROOT):
    return sorted(
        glob.glob(os.path.join(root, PLANS, "m*", "PLAN.md")),
        key=lambda p: int(re.search(r"/m(\d+)/", p).group(1)),
    )


def rows_dir(plan):
    return os.path.join(os.path.dirname(plan), "rows")


def uses_files(plan):
    return os.path.isdir(rows_dir(plan))


def row_files(plan):
    """[(number, path)] of the row files, in number order; other names are `check`'s."""
    found = []
    for name in os.listdir(rows_dir(plan)):
        m = FILE_NAME.match(name)
        if m and os.path.isfile(os.path.join(rows_dir(plan), name)):
            found.append((int(m.group(1)), os.path.join(rows_dir(plan), name)))
    return sorted(found)


def table_span(lines):
    """(first, end) indexes of the table, its header and separator included, or None. The plan
    has other tables whose first column is a number, so the table starts at `| task |`."""
    for i, line in enumerate(lines):
        if line.startswith("| task |"):
            j = i + 1
            while j < len(lines) and lines[j].startswith("|"):
                j += 1
            return i, j
    return None


def table_region(plan, root=ROOT):
    """The table's lines as (where, line): `m8/PLAN.md:1190` or `m8/rows/646.md:1`."""
    if uses_files(plan):
        out = []
        for _, path in row_files(plan):
            with open(path, encoding="utf-8") as f:
                out += [(f"{rel(path, root)}:{i}", s.rstrip("\n")) for i, s in enumerate(f, 1)]
        return out
    with open(plan, encoding="utf-8") as f:
        lines = f.read().splitlines()
    span = table_span(lines)
    if span is None:
        return []
    return [(f"{rel(plan, root)}:{i + 1}", lines[i]) for i in range(*span)]


def numbered(region):
    """number -> [line] of the numbered rows of a region."""
    rows = {}
    for _, line in region:
        m = ROW.match(line)
        if m:
            rows.setdefault(int(m.group(1)), []).append(line)
    return rows


def render(plan):
    """The table as Markdown: the header, then each row, in number order for rows/."""
    if not uses_files(plan):
        return "".join(line + "\n" for _, line in table_region(plan))
    return "\n".join([HEADER, SEPARATOR] + [line for _, line in table_region(plan)]) + "\n"


def expanded_text(plan):
    """PLAN.md's text with the marker line replaced by the rendered table, for a reader that
    parses the whole plan; the text itself when the table is still in it."""
    with open(plan, encoding="utf-8") as f:
        text = f.read()
    if uses_files(plan) and MARKER in text:
        text = text.replace(MARKER, render(plan).rstrip("\n"), 1)
    return text


def cells_ok(line):
    """Four cells, counted from the right as the plan lint does: a row's text may hold a `|`."""
    s = line.strip()
    if not (s.startswith("|") and s.endswith("|")):
        return False
    rest, _ = s[1:-1].rsplit("|", 1) if "|" in s[1:-1] else ("", "")
    rest, _ = rest.rsplit("|", 1) if "|" in rest else ("", "")
    return "|" in rest


def check_plan(plan, root=ROOT):
    """The findings about one plan's row files and marker."""
    name, found = rel(plan, root), []
    with open(plan, encoding="utf-8") as f:
        lines = f.read().splitlines()
    has_marker = MARKER in lines
    if not uses_files(plan):
        if has_marker:
            found.append(f"{name}: the marker is there and there is no rows/ directory")
        return found
    if not has_marker:
        found.append(f"{name}: rows/ exists and the marker line {MARKER} is not in the plan")
    if table_span(lines):
        found.append(f"{name}: the table is in both PLAN.md and rows/")
    for entry in sorted(os.listdir(rows_dir(plan))):
        path = os.path.join(rows_dir(plan), entry)
        where = rel(path, root)
        m = FILE_NAME.match(entry)
        if not m or not os.path.isfile(path) or str(int(m.group(1))) != m.group(1):
            found.append(f"{where}: not a row file (<number>.md, no leading zero)")
            continue
        with open(path, encoding="utf-8") as f:
            text = f.read()
        if text.count("\n") != 1 or not text.endswith("\n"):
            found.append(f"{where}: a row file is one line and a newline")
            continue
        row = ROW.match(text)
        if not row or row.group(1) != m.group(1):
            found.append(f"{where}: the line does not start with `| {m.group(1)} |`")
        elif not cells_ok(text):
            found.append(f"{where}: the line does not have four cells")
    return found


def split_plan(plan, root=ROOT):
    """The move: the table's lines to rows/<n>.md, the table replaced by a sentence and the
    marker. Read back, the rendering equals the old table in number order, or nothing is
    written."""
    if uses_files(plan):
        raise SystemExit(f"{rel(plan, root)} already has rows/")
    with open(plan, encoding="utf-8") as f:
        text = f.read()
    lines = text.split("\n")
    span = table_span(lines)
    if span is None:
        raise SystemExit(f"{rel(plan, root)} has no task table")
    old = lines[span[0] : span[1]]
    if old[:2] != [HEADER, SEPARATOR]:
        raise SystemExit(f"{rel(plan, root)}: the table's header is not the house's")
    body = old[2:]
    rows = numbered([("", line) for line in body])
    if len(body) != sum(len(v) for v in rows.values()) or any(len(v) > 1 for v in rows.values()):
        raise SystemExit(
            f"{rel(plan, root)}: a table line is not a numbered row, or a number repeats"
        )
    directory = rows_dir(plan)
    os.makedirs(directory)
    for n, (line,) in rows.items():
        with open(os.path.join(directory, f"{n}.md"), "w", encoding="utf-8") as f:
            f.write(line + "\n")
    expected = "\n".join([HEADER, SEPARATOR] + [rows[n][0] for n in sorted(rows)]) + "\n"
    if render(plan) != expected:
        raise SystemExit(f"{rel(plan, root)}: the rows read back differently; nothing kept")
    lines[span[0] : span[1]] = [SENTENCE, "", MARKER]
    with open(plan, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    return len(rows)


def git(root, *args, check=True):
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    out = subprocess.run(["git", "-C", root, *args], capture_output=True, text=True, env=env)
    if check and out.returncode != 0:
        raise SystemExit(f"git {' '.join(args)}: {out.stderr.strip() or out.stdout.strip()}")
    return out


def git_dir(root):
    return os.path.join(root, git(root, "rev-parse", "--git-dir").stdout.strip())


def table_at(root, ref, path):
    """The numbered rows of `path` at a ref, or None when the file is absent or has no table
    or the layout there is files."""
    out = git(root, "show", f"{ref}:{path}", check=False)
    if out.returncode != 0:
        return None
    lines = out.stdout.split("\n")
    span = table_span(lines)
    if span is None:
        return None
    return lines[span[0] : span[1]]


def cross(root, base, finish):
    saved = os.path.join(git_dir(root), SAVED)
    if finish:
        if not os.path.isfile(saved):
            raise SystemExit("nothing to finish: no saved row edits")
        return apply_saved(root, saved, finish=True)
    if os.path.isfile(saved):
        raise SystemExit("saved row edits of an unfinished cross exist: run cross --finish")
    if git(root, "status", "--porcelain").stdout.strip():
        raise SystemExit("the working tree is not clean; commit first")
    mb = git(root, "merge-base", "HEAD", base).stdout.strip()
    changes, restore = {}, []
    for plan in all_plans(root):
        path = rel(plan, root)
        if uses_files(plan):
            continue
        before, after = table_at(root, mb, path), table_at(root, "HEAD", path)
        if before is None or after is None or before == after:
            continue
        if not git(root, "ls-tree", "-d", base, f"{os.path.dirname(path)}/rows").stdout.strip():
            print(f"{base} still has the table of {path} in the plan; nothing to cross yet")
            return 0
        old, new = (numbered([("", x) for x in t[2:]]) for t in (before, after))
        edits = {}
        for n in sorted(set(old) | set(new)):
            was, now = old.get(n, [None])[0], new.get(n, [None])[0]
            if was != now:
                edits[str(n)] = [was, now]
        if edits:
            changes[path] = edits
            restore.append((plan, before))
    if not changes:
        print("no row edits in the plan tables against the merge base; merging the base")
    with open(saved, "w", encoding="utf-8") as f:
        json.dump(changes, f)
    for plan, before in restore:
        with open(plan, encoding="utf-8") as f:
            lines = f.read().split("\n")
        span = table_span(lines)
        lines[span[0] : span[1]] = before
        with open(plan, "w", encoding="utf-8") as f:
            f.write("\n".join(lines))
    if restore:
        git(root, "commit", "-aq", "-m", "[VARKA] Take this branch's row edits out of the table")
    merged = git(root, "merge", "--no-edit", base, check=False)
    if merged.returncode != 0:
        print(merged.stdout + merged.stderr)
        print("the merge conflicts outside the task table: resolve it, commit the merge, then run")
        print("dev/varka_plan_rows.py cross --finish   (the row edits are saved)")
        return 1
    return apply_saved(root, saved)


def read_row(path):
    if not os.path.isfile(path):
        return None
    with open(path, encoding="utf-8") as f:
        return f.read().rstrip("\n")


def apply_saved(root, saved, finish=False):
    """Write the saved row edits as row files. With `finish` the author has resolved the merge
    and the rows by hand, so a row that matches neither side is taken as resolved."""
    if (
        os.path.exists(os.path.join(git_dir(root), "MERGE_HEAD"))
        or git(root, "diff", "--name-only", "--diff-filter=U").stdout.strip()
    ):
        raise SystemExit("the merge is not finished: resolve and commit it, then cross --finish")
    with open(saved, encoding="utf-8") as f:
        changes = json.load(f)
    conflicts, touched, wrote = [], [], 0
    for path, edits in changes.items():
        directory = rows_dir(os.path.join(root, path))
        if not os.path.isdir(directory):
            raise SystemExit(f"{path}: the merged tree has no rows/; is the base the moved master?")
        for n, (was, now) in edits.items():
            target = os.path.join(directory, f"{n}.md")
            cur = read_row(target)
            if cur == now or (finish and cur != was):
                continue
            if cur == was:
                if now is None:
                    os.remove(target)
                else:
                    with open(target, "w", encoding="utf-8") as f:
                        f.write(now + "\n")
                touched.append(target)
                wrote += 1
            else:
                conflicts.append((rel(target, root), was, cur, now))
    for where, was, cur, now in conflicts:
        print(f"conflict in {where}; the row file is left as master has it")
        for label, line in (("base", was), ("master", cur), ("branch", now)):
            print(f"  {label}: {line}")
    if wrote:
        git(root, "add", "-A", "--", *touched)
        git(root, "commit", "-q", "-m", "[VARKA] Write this branch's row edits as row files")
    if not conflicts:
        os.remove(saved)
    print(f"{wrote} row file(s) written, {len(conflicts)} conflict(s)")
    return 1 if conflicts else 0


def _write(root, path, text):
    full = os.path.join(root, path)
    os.makedirs(os.path.dirname(full), exist_ok=True)
    with open(full, "w", encoding="utf-8") as f:
        f.write(text)


def _read(root, path):
    with open(os.path.join(root, path), encoding="utf-8") as f:
        return f.read()


def _row(n, text="text"):
    return f"| {n} | {text} | origin `x|y` | small |"


def _commit(root, message):
    git(root, "add", "-A")
    git(root, "commit", "-qm", message)


def _conflicts(root, a, b):
    return git(root, "merge-tree", "--write-tree", a, b, check=False).returncode != 0


def selftest():
    failures = []

    def case(name, ok):
        print(("ok   " if ok else "FAIL ") + name)
        if not ok:
            failures.append(name)

    P = f"{PLANS}/m8/PLAN.md"
    R = f"{PLANS}/m8/rows"
    numbers = (604, 578, 30, 10, 20)
    rows = [_row(n) for n in numbers]
    prose = "\n".join(f"line {i}" for i in range(12))
    text = f"# Plan\n\n{prose}\n\n{HEADER}\n{SEPARATOR}\n" + "\n".join(rows) + "\n\n## 4\n\nend\n"
    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.join(tmp, "repo")
        os.makedirs(root)
        for args in (("init", "-q", "-b", "master"), ("config", "user.email", "t@example.com")):
            git(root, *args)
        git(root, "config", "user.name", "t")
        _write(root, P, text)
        _commit(root, "base")
        plan, table_head = os.path.join(root, P), git(root, "rev-parse", "HEAD").stdout.strip()

        # 1 and 2: the move is a round trip in number order, and the plan reads as before.
        before = numbered(table_region(plan))
        split_plan(plan, root)
        want = "\n".join([HEADER, SEPARATOR] + [_row(n) for n in sorted(numbers)]) + "\n"
        case(
            "split: the rendering is the table in number order, byte for byte", render(plan) == want
        )
        case("split: the rows are the old table's", numbered(table_region(plan)) == before)
        case(
            "split: the expanded plan holds the table at the marker",
            want.strip() in expanded_text(plan),
        )
        case("split: check passes", check_plan(plan, root) == [])
        _commit(root, "move")
        moved = git(root, "rev-parse", "HEAD").stdout.strip()

        # 6: check refuses each malformed case.
        bad = {
            "two lines": (f"{R}/10.md", _row(10) + "\n" + _row(10) + "\n"),
            "a wrong number": (f"{R}/10.md", _row(11) + "\n"),
            "three cells": (f"{R}/10.md", "| 10 | a | b |\n"),
            "a stray file": (f"{R}/notes.md", "x\n"),
            "a leading zero": (f"{R}/010.md", _row(10) + "\n"),
            "no marker": (P, expanded_text(plan)),
        }
        for label, (path, content) in bad.items():
            _write(root, path, content)
            case(f"check refuses {label}", len(check_plan(plan, root)) >= 1)
            git(root, "checkout", "-q", "--", ".")
            git(root, "clean", "-fdq")
        _write(tmp, "norows/" + P, "# P\n\n" + MARKER + "\n")
        case(
            "check refuses a marker with no rows/",
            len(check_plan(os.path.join(tmp, "norows", P), tmp)) == 1,
        )

        # 3 and 4: the conflicts the row names, the table layout being the control.
        for layout, base, expect in (("table", table_head, True), ("files", moved, False)):

            def conflict(a, b):
                return _conflicts(root, f"{a}-{layout}", f"{b}-{layout}") == expect

            def branch(name, n, add):
                git(root, "checkout", "-q", "-B", f"{name}-{layout}", base)
                if layout == "table":
                    body = _read(root, P)
                    body = body.replace(_row(20), _row(20) + "\n" + _row(n)) if add else body
                    _write(root, P, body.replace(_row(n), _row(n, "" if add else "edited")))
                else:
                    _write(root, f"{R}/{n}.md", _row(n, "" if add else "edited") + "\n")
                _commit(root, name)

            branch("a", 900, True)
            branch("b", 901, True)
            case(f"{layout}: rows added after one last row conflict: {expect}", conflict("a", "b"))
            branch("c", 604, False)
            branch("d", 578, False)
            case(f"{layout}: neighbouring rows 604 and 578 conflict: {expect}", conflict("c", "d"))

        # 5: cross, with the master of the move.
        git(root, "checkout", "-q", "-B", "master", moved)
        for n, new in ((20, "master edit"), (30, "master edit"), (77, "master added")):
            _write(root, f"{R}/{n}.md", _row(n, new) + "\n")
        _commit(root, "master edits")

        def feature(name, edits):
            git(root, "checkout", "-q", "-B", name, table_head)
            body = _read(root, P)
            for old, new in edits:
                body = body.replace(old, new)
            _write(root, P, body)
            _commit(root, name)

        def is_row(n, text="text"):
            return _read(root, f"{R}/{n}.md") == _row(n, text) + "\n"

        def two(a, b):
            return [(_row(a), _row(a, "branch edit")), (_row(b), _row(b) + "\n" + _row(99))]

        feature("f1", two(10, 20) + [("line 1\n", "line 1 edited\n")])
        case("cross: a branch with no shared row crosses clean", cross(root, "master", False) == 0)
        case("cross: the changed row is the branch's", is_row(10, "branch edit") and is_row(99))
        case("cross: master's edit stays", is_row(20, "master edit"))
        case("cross: the branch's prose edit stays", "line 1 edited" in _read(root, P))
        case(
            "cross: the result is checked and clean",
            not check_plan(plan, root) + git(root, "status", "--porcelain").stdout.split(),
        )
        feature("f2", two(30, 20)[:1] + [(_row(20), _row(20) + "\n" + _row(77, "branch added"))])
        case(
            "cross: a row changed by both and a number added by both",
            cross(root, "master", False) == 1,
        )
        case(
            "cross: a conflicting row stays as master has it",
            is_row(30, "master edit") and is_row(77, "master added"),
        )
        try:
            cross(root, "master", False)
            again = True
        except SystemExit:
            again = False
        case("cross: a second run while edits are saved is refused", not again)
        _write(root, f"{R}/30.md", _row(30, "both edit") + "\n")
        _commit(root, "resolved by hand")
        case(
            "cross --finish takes a hand-resolved row as resolved",
            cross(root, "master", True) == 0 and is_row(30, "both edit"),
        )
        feature("f3", two(10, 20)[:1])
        case(
            "cross: a base that has not moved is left alone",
            cross(root, table_head, False) == 0 and _read(root, P).count("branch edit") == 1,
        )
        git(root, "checkout", "-q", "-B", "master", "master")
        _write(root, P, _read(root, P).replace("line 3\n", "line 3 master\n"))
        _commit(root, "master prose")
        feature("f4", [("line 3\n", "line 3 branch\n"), (_row(10), _row(10, "branch edit"))])
        case(
            "cross: a conflict outside the table stops it, edits saved",
            cross(root, "master", False) == 1,
        )
        try:
            cross(root, "master", True)
            early = True
        except SystemExit:
            early = False
        case("cross --finish refuses while the merge is open", not early)
        merged = _read(root, P)
        _write(root, P, re.sub(r"<<<<<<<.*?>>>>>>>[^\n]*\n", "line 3 both\n", merged, flags=re.S))
        _commit(root, "resolved")
        case(
            "cross --finish writes the saved rows",
            cross(root, "master", True) == 0 and is_row(10, "branch edit"),
        )
    print(f"self-test: {len(failures)} failed" if failures else "self-test: all cases passed")
    return len(failures)


def names(args, root=ROOT):
    return [plan_path(n, root) for n in args] if args else all_plans(root)


def main():
    p = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    p.add_argument("--self-test", action="store_true", help="run the tool's cases")
    sub = p.add_subparsers(dest="command")
    for name, help_ in (
        ("table", "print the task table"),
        ("check", "report inconsistent row files"),
        ("split", "move the table into row files"),
    ):
        s = sub.add_parser(name, help=help_)
        s.add_argument("plans", nargs="*", help="m8, m9 or a PLAN.md path (default: every plan)")
    s = sub.add_parser("row", help="print one row")
    s.add_argument("number", type=int)
    s = sub.add_parser("cross", help="carry a branch's row edits across the move")
    s.add_argument("--base", default="origin/master")
    s.add_argument("--finish", action="store_true", help="after resolving the merge")
    args = p.parse_args()
    if args.self_test:
        return selftest()
    if args.command == "table":
        sys.stdout.write("".join(render(plan) for plan in names(args.plans)))
    elif args.command == "row":
        hit = False
        for plan in all_plans():
            milestone = re.search(r"/m(\d+)/", plan).group(1)
            for line in numbered(table_region(plan)).get(args.number, []):
                print(f"m{milestone}: {line}")
                hit = True
        return 0 if hit else 1
    elif args.command == "check":
        found = [f for plan in names(args.plans) for f in check_plan(plan)]
        if found:
            print("\n".join(found))
        return min(len(found), 255)
    elif args.command == "split":
        if not args.plans:
            p.error("split names the plans to move")
        for plan in names(args.plans):
            print(f"{rel(plan)}: {split_plan(plan)} row file(s)")
    elif args.command == "cross":
        return cross(ROOT, args.base, args.finish)
    else:
        p.print_help()
    return 0


if __name__ == "__main__":
    sys.exit(main())
