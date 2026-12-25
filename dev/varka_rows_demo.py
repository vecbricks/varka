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
"""Do branches that each add a coverage row merge with nothing to resolve? (VARKA-653.)

  dev/varka_rows_demo.py            # print each merge's conflicts; exit 1 if round 1 has any
  dev/varka_rows_demo.py --keep DIR # the same, leaving the scratch repository in DIR

The script copies the list files a row-adding task touches into a scratch repository with no
attributes file, so that git merges them as GitHub does, with no merge driver. On its one
commit it makes five branches, each adding one row as a task would: three siblings in one
family at one place and two rows in two other families. It merges the three siblings into the
base in each of their six orders and the other two in both orders, with `git merge-tree
--write-tree`, and prints the files in conflict. Where every order merges it also requires the
merged trees of all orders to be equal, and to be the tree that the same rows give when one
branch adds them all: a count over every row that two branches both raise by one merges with
no conflict and is then one short, which is a regeneration owed. Once the records exist,
`dev/varka_rows.py --check` must pass on the merged tree too.

It runs two rounds. In round 1 a branch writes what belongs to its coverage row: the row, its
generated records, the docs' row tables, a matrix skip. Round 1 decides the exit status. In
round 2 a branch also writes what the census needs of it: its entry's line of the curated
census, the census's line, and, until the docs' blocks are rendered apart, the support
table's count. Round 2 is printed and decides nothing: the census's files are another row's
to move (VARKA-653.md 4.9).

The script reads how a row is added from the tree it runs in, so no part of VARKA-653 edits
it: with records under sql/varka/rows it writes a row's records with `dev/varka_rows.py
--split`, the command the test JVM runs after a regeneration, on the views with the row
added; with the tool's `docs_blocks` it leaves the docs' row tables alone; with its `row_file`
it adds a `.row` file and not a line of the Scala table; with its `skip_file_errors` it adds a
skip file. A new row's SQL is a row of the table followed by ` -- demo row <n>`: no row of the
table holds a comment, so none can ever have that text, and its generated values are its
model's.
"""

import hashlib
import itertools
import json
import os
import shutil
import subprocess
import sys
import tempfile

from varka_generated_merge import render_json

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROWS = "sql/varka/rows"
try:
    import varka_rows
except ImportError:
    varka_rows = None
LAYOUT = {
    "records": os.path.exists(os.path.join(ROOT, ROWS, "_coverage.json")),
    "docs": hasattr(varka_rows, "docs_blocks"),
    "row_files": hasattr(varka_rows, "row_file"),
    "skips": hasattr(varka_rows, "skip_file_errors"),
}
SUITE = (
    "sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    "VarkaCoverageSuite.scala"
)
DOCS = "docs/sql-varka.md"
SKIPS = "sql/varka/matrix/skips.tsv"
TWO_LANE = "sql/varka/plans/m8/results/VARKA-612-refused.txt"
VIEWS = {
    "coverage": "sql/varka/coverage.json",
    "bytes": "sql/varka/emitted_bytes.json",
    "audit": "sql/varka/width_audit.json",
}
KINDS = ["refinement", "rendered", "proof", "exhaustive", "owed", "differential"]
SIBLINGS = "Integral casts"
ROW = 659


def census_folder(root):
    """The plans folder that holds the current census: the highest milestone with one."""
    for m in ("m9", "m8"):
        if os.path.exists(os.path.join(root, f"sql/varka/plans/{m}/census_curated.txt")):
            return f"sql/varka/plans/{m}"
    sys.exit("demo: no census_curated.txt under sql/varka/plans/m9 or m8")


def read(root, name):
    with open(os.path.join(root, name), encoding="utf-8") as f:
        return f.read()


def write(root, name, text):
    os.makedirs(os.path.dirname(os.path.join(root, name)), exist_ok=True)
    with open(os.path.join(root, name), "w", encoding="utf-8") as f:
        f.write(text)


def dump(value):
    return render_json(value) + "\n"


def sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def view(root, kind):
    """A view's document: the file's, or what the records under `root` assemble into."""
    if LAYOUT["records"]:
        return json.loads(varka_rows.assemble(kind, varka_rows.Disk(root)))
    return json.loads(read(root, VIEWS[kind]))


def copy_lists(root, to):
    """Copies the files a row-adding task touches from `root` to `to`, and returns them."""
    folder = census_folder(root)
    names = [SUITE, DOCS, SKIPS, TWO_LANE, f"{folder}/census_curated.txt", f"{folder}/census.tsv"]
    if not LAYOUT["records"]:
        names += list(VIEWS.values())
    for extra in (ROWS, "sql/varka/matrix/skips.d"):
        for where, _, files in os.walk(os.path.join(root, extra)):
            names += [os.path.relpath(os.path.join(where, f), root) for f in files]
    copied = []
    for name in names:
        if os.path.exists(os.path.join(root, name)):
            os.makedirs(os.path.dirname(os.path.join(to, name)), exist_ok=True)
            shutil.copyfile(os.path.join(root, name), os.path.join(to, name))
            copied.append(name)
    return copied


def choose(root):
    """The five branches: (name, the new row's SQL, the row it is modelled on, the census entry
    it claims). A model is a row the suite writes as a literal `Row("<sql>"` and the docs page
    lists; the three siblings share one, the last such row of the family SIBLINGS (or of the
    family with the most such rows), and the other two take the first such row of the next two
    families. The entries are lines of the curated census: three neighbours and two far ones."""
    suite, docs = read(root, SUITE), read(root, DOCS)
    by_family = {}
    for e in view(root, "coverage")["expressions"]:
        sql = e["sql"]
        if f'\n      Row("{sql}"' in suite and f"\n| `{sql}` |" in docs and "|" not in sql:
            by_family.setdefault(e["family"], []).append(sql)
    if len(by_family) < 3:
        sys.exit("demo: fewer than three families have a row to model a new row on")
    first = SIBLINGS if SIBLINGS in by_family else max(by_family, key=lambda f: len(by_family[f]))
    others = [f for f in by_family if f != first][:2]
    models = [by_family[first][-1]] * 3 + [by_family[others[0]][0], by_family[others[1]][0]]
    curated = read(root, census_folder(root) + "/census_curated.txt")
    registered = curated.split("\n[registered]\n", 1)[1].split("\n[", 1)[0].splitlines()
    entries = [x.split("|")[0] for x in registered if x and not x.startswith("#")]
    entries = [entries[i] for i in (0, 1, 2, 10, 20)]
    names = ["sibling-1", "sibling-2", "sibling-3", "family-a", "family-b"]
    rows = {e["sql"] for e in view(root, "coverage")["expressions"]}
    out = []
    for n, (name, model, entry) in enumerate(zip(names, models, entries), 1):
        sql = f"{model} -- demo row {n}"
        if sql in rows:
            sys.exit(f"demo: the table holds a row {sql}")
        out.append((name, sql, model, entry))
    return out


def edit_lines(root, name, change):
    """Rewrites file `name` as `change(lines)` gives it; `change` must change something."""
    before = read(root, name).splitlines(keepends=True)
    after = change(list(before))
    if after == before:
        sys.exit(f"demo: no line of {name} matched; the file's form has changed")
    write(root, name, "".join(after))


def add_to_views(root, sql, model, at_end):
    """The three views with the row `sql` added as the suites would render it: its entries are
    its model's, after the model, or last in the model's family where the row is a file."""
    coverage, emitted, audit = (view(root, k) for k in ("coverage", "bytes", "audit"))
    rows = coverage["expressions"]
    at = next(i for i, e in enumerate(rows) if e["sql"] == model)
    record = rows[at]
    if at_end:
        # Rows added as files stand after the table's rows of the family, by their slugs.
        hand = varka_rows.hand_rows(varka_rows.Disk(root))
        name = (varka_rows.family_slug(record["family"]), varka_rows.slug(sql))

        def before(e):
            other = (name[0], varka_rows.slug(e["sql"]))
            return e["family"] == record["family"] and (other not in hand or other < name)

        at = max(i for i, e in enumerate(rows) if before(e))
    rows.insert(at + 1, {**record, "sql": sql, "executable": sql})
    order = [e["sql"] for e in rows]
    for section in emitted["lanes"].values():
        section["coverage"][sql] = section["coverage"][model]
        section["coverage"] = {k: section["coverage"][k] for k in order if k in section["coverage"]}
    if "option_arm_rows" in emitted:
        for by_lanes in emitted["option_arm_rows"].values():
            for lanes, digests in by_lanes.items():
                if model in digests:
                    digests[sql] = digests[model]
                    by_lanes[lanes] = {k: digests[k] for k in order if k in digests}
    else:
        # A digest over every row moves with each row added, to a value only a JVM computes.
        for arm in emitted["option_arms"].values():
            for lanes in arm:
                arm[lanes] = sha(arm[lanes] + sql)
    for width, shapes in audit["widths"].items():
        shapes[sql] = shapes[model]
        audit["widths"][width] = dict(sorted(shapes.items()))
    return record, {"coverage": coverage, "bytes": emitted, "audit": audit}


def add_row_files(root, sql, model):
    """One row added to the three files that hold every row."""
    record, views = add_to_views(root, sql, model, at_end=False)
    for kind, doc in views.items():
        write(root, VIEWS[kind], dump(doc))
    return record


def add_row_records(root, sql, model):
    """One row added as a regeneration writes it: the three views with the row are handed to
    `dev/varka_rows.py --split`, as the test JVM's door hands them, and the views it writes back
    are removed, since git ignores them."""
    record, views = add_to_views(root, sql, model, at_end=LAYOUT["row_files"])
    if LAYOUT["row_files"]:
        name = f"{ROWS}/{varka_rows.family_slug(record['family'])}/{varka_rows.slug(sql)}.row"
        lines = [f"sql: {sql}", f"family: {record['family']}", f"form: {record['form']}"]
        write(root, name, "\n".join(lines) + "\n")
    tool = os.path.join(ROOT, "dev/varka_rows.py")
    for kind in ("coverage", "bytes", "audit"):
        rendered = os.path.join(root, f".rendered-{kind}.json")
        write(root, f".rendered-{kind}.json", dump(views[kind]))
        args = [sys.executable, tool, "--root", root, "--split", kind, "--from", rendered]
        out = subprocess.run(args, capture_output=True, text=True)
        if out.returncode:
            sys.exit(f"demo: {' '.join(args)}: {out.stdout}{out.stderr}")
        os.remove(rendered)
    for path in VIEWS.values():
        os.remove(os.path.join(root, path))
    return record


def types_of(record):
    return list(dict.fromkeys(o.split(":")[1] for o in record["operands"]))


def add_to_docs(root, sql, model, record):
    """The row's line in the docs' coverage table, and its types' lines of the counts."""
    kind = record["verified"].split(":")[0]
    types = types_of(record)

    def change(lines):
        out = []
        for line in lines:
            cells = [c.strip() for c in line.split("|")]
            if len(cells) == 10 and cells[1].strip("`") in types and cells[2].isdigit():
                cells[2] = str(int(cells[2]) + 1)
                at = 3 + KINDS.index(kind)
                cells[at] = str(int(cells[at]) + 1)
                line = "| " + " | ".join(cells[1:-1]) + " |\n"
            out.append(line)
            if line.startswith(f"| `{model}` |"):
                out.append(line.replace(f"`{model}`", f"`{sql}`", 1))
        return out

    edit_lines(root, DOCS, change)


def add_to_two_lane_census(root):
    """The count of value rows in the header of the two-lane census, one more."""

    def change(lines):
        out = []
        for line in lines:
            words = line.split()
            if line.startswith("# ") and words[2:3] == ["of"] and words[3].isdigit():
                words[3] = str(int(words[3]) + 1)
                line = " ".join(words) + "\n"
            out.append(line)
        return out

    edit_lines(root, TWO_LANE, change)


def add_to_suite(root, sql, model):
    def change(lines):
        at = next(i for i, x in enumerate(lines) if x.startswith(f'      Row("{model}"'))
        return lines[:at] + [f'      Row("{sql}"),\n'] + lines[at:]

    edit_lines(root, SUITE, change)


def add_skip(root, sql, family):
    test = f"{family}: {sql} matches the row engine under both consumers"
    line = f"checkIntOverflow=false\tVarkaCoverageHarnessSuite\t{test}\tfails\tthe demo's skip\n"
    if LAYOUT["skips"]:
        name = f"varka-{ROW}-{varka_rows.slug(test)}.tsv"
        write(root, f"sql/varka/matrix/skips.d/{name}", line)
    else:
        # At the end of the file, where a task that knows no better place puts it.
        edit_lines(root, SKIPS, lambda lines: lines + [line])


def add_to_census(root, entry, record):
    """What the census needs of a row-adding task: the task's number on its entry's line of
    the curated census and of the census, and, while a branch writes the docs' blocks, one more
    row for each of the row's types in the last cell of the docs' support table, which counts
    the coverage rows that read a type."""
    folder = census_folder(root)

    def curated(lines):
        return [
            x.rstrip("\n") + f"; row {ROW}\n" if x.startswith(entry + "|") else x for x in lines
        ]

    def census(lines):
        return [
            x.rstrip("\n") + f"; row {ROW}\n" if x.startswith(entry + "\t") else x for x in lines
        ]

    def support(lines):
        out = []
        for line in lines:
            cells = [c.strip() for c in line.split("|")]
            types = [f"(`{t}`)" for t in types_of(record)]
            if len(cells) == 10 and cells[1].endswith(tuple(types)) and cells[8].isdigit():
                cells[8] = str(int(cells[8]) + 1)
                line = "| " + " | ".join(cells[1:-1]) + " |\n"
            out.append(line)
        return out

    edit_lines(root, f"{folder}/census_curated.txt", curated)
    edit_lines(root, f"{folder}/census.tsv", census)
    if not LAYOUT["docs"]:
        edit_lines(root, DOCS, support)


def add_row(root, sql, model, entry, with_census):
    """Everything a task that fuses the row `sql` writes to the shared lists."""
    if LAYOUT["records"]:
        record = add_row_records(root, sql, model)
    else:
        record = add_row_files(root, sql, model)
    if not LAYOUT["docs"]:
        add_to_docs(root, sql, model, record)
        if record["form"] == "projection":
            add_to_two_lane_census(root)
    if not LAYOUT["row_files"]:
        add_to_suite(root, sql, model)
    add_skip(root, sql, record["family"])
    if with_census:
        add_to_census(root, entry, record)


class Repo:
    """A scratch repository that reads no configuration and no attributes."""

    def __init__(self, top):
        self.top = top
        self.env = {
            "PATH": os.environ["PATH"],
            "HOME": top,
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_CONFIG_SYSTEM": os.devnull,
            "GIT_DIR": os.path.join(top, "repo.git"),
            "GIT_AUTHOR_NAME": "demo",
            "GIT_AUTHOR_EMAIL": "demo@localhost",
            "GIT_COMMITTER_NAME": "demo",
            "GIT_COMMITTER_EMAIL": "demo@localhost",
            "GIT_AUTHOR_DATE": "2026-11-27T00:00:00Z",
            "GIT_COMMITTER_DATE": "2026-11-27T00:00:00Z",
        }
        self.git("init", "-q", "--bare", self.env["GIT_DIR"])

    def git(self, *args, env=None, check=True):
        out = subprocess.run(
            ["git", *args], env={**self.env, **(env or {})}, capture_output=True, text=True
        )
        if check and out.returncode:
            sys.exit(f"demo: git {' '.join(args)}: {out.stderr.strip()}")
        return out

    def commit(self, work, message, *parents):
        """A commit of the directory `work`, on `parents`."""
        env = {"GIT_WORK_TREE": work, "GIT_INDEX_FILE": os.path.join(self.top, "index")}
        if os.path.exists(env["GIT_INDEX_FILE"]):
            os.remove(env["GIT_INDEX_FILE"])
        self.git("add", "-A", ".", env=env)
        tree = self.git("write-tree", env=env).stdout.strip()
        return self.commit_tree(tree, message, *parents)

    def commit_tree(self, tree, message, *parents):
        args = [x for p in parents for x in ("-p", p)]
        return self.git("commit-tree", tree, *args, "-m", message).stdout.strip()

    def merge(self, ours, theirs):
        """(tree, conflicted files) of merging commit `theirs` into commit `ours`."""
        out = self.git(
            "merge-tree", "--write-tree", "--name-only", "--no-messages", ours, theirs, check=False
        )
        if out.returncode not in (0, 1):
            sys.exit(f"demo: git merge-tree: {out.stderr.strip()}")
        lines = out.stdout.strip().split("\n")
        return lines[0], sorted(set(lines[1:])) if out.returncode else []

    def tree_of(self, commit):
        return self.git("rev-parse", commit + "^{tree}").stdout.strip()

    def extract(self, tree, to):
        """The files of `tree` written under the directory `to`."""
        os.makedirs(to)
        env = {"GIT_WORK_TREE": to, "GIT_INDEX_FILE": os.path.join(self.top, "index-x")}
        self.git("read-tree", tree, env=env)
        self.git("checkout-index", "-a", "-f", env=env)


def run_orders(repo, base, names, commits):
    """Merges `names` into `base` in every order; returns (conflicted files, merged trees)."""
    conflicted, trees = set(), set()
    for order in itertools.permutations(names):
        head, failed = base, []
        for step, name in enumerate(order, 1):
            tree, failed = repo.merge(head, commits[name])
            if failed:
                print(f"  {' then '.join(order)}: merge {step} conflicts in {len(failed)} file(s)")
                conflicted.update(failed)
                break
            head = repo.commit_tree(tree, f"merge {name}", head, commits[name])
        if not failed:
            print(f"  {' then '.join(order)}: no conflict")
            trees.add(repo.tree_of(head))
    return conflicted, trees


def run_round(top, title, with_census):
    """One round over the five branches; returns the files in conflict or stale."""
    print(title)
    os.makedirs(top)
    repo = Repo(top)
    work = os.path.join(top, "base")
    copied = copy_lists(ROOT, work)
    base = repo.commit(work, "base")
    branches = choose(work)
    print(f"  base: {len(copied)} files, no attributes file, no merge driver")
    commits = {}
    for name, sql, model, entry in branches:
        branch = os.path.join(top, name)
        shutil.copytree(work, branch)
        add_row(branch, sql, model, entry, with_census)
        commits[name] = repo.commit(branch, name, base)
        changed = repo.git("diff", "--name-only", base, commits[name]).stdout.split()
        print(f"  branch {name}: adds {sql}, changes {len(changed)} file(s)")
    owed = set()
    groups = [("three siblings of one family", [b[0] for b in branches[:3]])]
    groups.append(("two rows of two families", [b[0] for b in branches[3:]]))
    for group, names in groups:
        print(f"  {group}:")
        files, trees = run_orders(repo, base, names, commits)
        for name in sorted(files):
            print(f"  in conflict: {name}")
        owed |= files
        if files:
            continue
        if len(trees) != 1:
            print(f"  the orders give {len(trees)} different trees")
            owed.add("(the merged tree depends on the order)")
            continue
        # What one branch that adds the same rows would commit.
        whole = os.path.join(top, "whole-" + names[0])
        shutil.copytree(work, whole)
        for branch in branches:
            if branch[0] in names:
                add_row(whole, *branch[1:], with_census)
        wanted = repo.commit(whole, "whole", base)
        stale = repo.git("diff", "--name-only", next(iter(trees)), wanted).stdout.split()
        for name in stale:
            print(f"  merged with no conflict and stale, a regeneration owed: {name}")
        owed |= set(stale)
        if LAYOUT["records"]:
            out = os.path.join(top, "merged-" + names[0])
            repo.extract(next(iter(trees)), out)
            tool = os.path.join(ROOT, "dev/varka_rows.py")
            check = subprocess.run(
                [sys.executable, tool, "--root", out, "--check"], capture_output=True, text=True
            )
            print(f"  dev/varka_rows.py --check on the merged tree: exit {check.returncode}")
            sys.stdout.write(check.stderr)
            if check.returncode:
                owed.add("(dev/varka_rows.py --check)")
    print(f"  files in conflict or stale in some order: {len(owed)}")
    return owed


def main(argv):
    if "-h" in argv or "--help" in argv:
        print(__doc__)
        return 0
    keep = argv[2] if argv[1:2] == ["--keep"] and len(argv) == 3 else None
    if argv[1:] and keep is None:
        print(__doc__, file=sys.stderr)
        return 2
    top = os.path.abspath(keep) if keep else tempfile.mkdtemp(prefix="varka-rows-demo-")
    if keep and os.path.exists(top) and os.listdir(top):
        sys.exit(f"demo: {top} is not empty")
    print(f"layout: {', '.join(k for k, v in LAYOUT.items() if v) or 'every list in one file'}")
    own = run_round(os.path.join(top, "1"), "round 1, the coverage row's lists:", False)
    run_round(os.path.join(top, "2"), "round 2, with what the census needs (not counted):", True)
    print(f"round 1: {len(own)} file(s) in conflict or stale")
    if not keep:
        shutil.rmtree(top)
    return 1 if own else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
