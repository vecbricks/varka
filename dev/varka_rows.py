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
"""A coverage row's generated records, one file a row, and the three files assembled from them.

  dev/varka_rows.py --views            # write the three views from the records, where they differ
  dev/varka_rows.py --split KIND [--from FILE]  # write KIND's records from its view's text
  dev/varka_rows.py --check            # fail unless the records are what --split would write
  dev/varka_rows.py --show KIND [REV]  # print a view, from the disk or from a revision
  dev/varka_rows.py --self-test

KIND is coverage, bytes or audit. A view is the file a suite renders and reads:
sql/varka/coverage.json (VarkaCoverageSuite), sql/varka/emitted_bytes.json
(VarkaEmittedBytesSuite) and sql/varka/width_audit.json (VarkaWidthAuditSuite). Git ignores the
views (VARKA-653): two branches that each add a coverage row would both insert lines at one
place of each, and GitHub's merge runs no merge driver. What is committed is under
sql/varka/rows: for the row with SQL text S in family F, the files F/S.json (its coverage
record), F/S.bytes.json (its method digests) and F/S.audit.json (its width-audit lines), F and
S each a slug; the audit's construction shapes under _construction; one file a class the
compiler admits under _admitted; and what belongs to no row in _coverage.json, _bytes.json and
_audit.json. A branch that adds a row adds that row's files and changes no other, so two such
branches merge with nothing to resolve and nothing to regenerate.

The order of a view's rows is not stored in one place, since two branches would both edit it:
a row of the Scala table names the row before it in its family as "after" ("" for the first),
and a row added as a file F/S.row comes after them, by its slug; the families of the Scala
table are listed in _coverage.json and a family made of row files alone comes after them, by
its title.
"""

import contextlib
import fcntl
import hashlib
import itertools
import json
import os
import re
import subprocess
import sys
import tempfile

from varka_generated_merge import render_json

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROWS = "sql/varka/rows"
VIEWS = {
    "coverage": "sql/varka/coverage.json",
    "bytes": "sql/varka/emitted_bytes.json",
    "audit": "sql/varka/width_audit.json",
}
HEADS = {"coverage": "_coverage.json", "bytes": "_bytes.json", "audit": "_audit.json"}
SUFFIX = {"coverage": ".json", "bytes": ".bytes.json", "audit": ".audit.json"}
CONSTRUCTION = "_construction"
ADMITTED = "_admitted"
SHAPE = "construction: "
TEMPORARY = ".rows-"
REGEN = "dev/varka_regen_generated.sh --all"


def slug(text, limit=40):
    """A file name for `text`: its letters and digits in lower case, every other run of
    characters one dash, cut to `limit`, then a dash and eight hex digits of its SHA-256, so
    that two texts never share a name and a name never depends on another row.

    >>> slug("CAST(i AS TINYINT)")
    'cast-i-as-tinyint-b36ebbbe'
    >>> slug("Integral casts", 0)
    '060e4c22'
    """
    stem = re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")[:limit].strip("-")
    digest = hashlib.sha256(text.encode("utf-8")).hexdigest()[:8]
    return f"{stem}-{digest}" if stem else digest


def family_slug(title):
    """A family's directory: its title's letters and digits, with no hash (a title is unique
    and a directory a reader can find by eye).

    >>> family_slug("TINYINT and SMALLINT widened to int, as values")
    'tinyint-and-smallint-widened-to-int-as-values'
    """
    return re.sub(r"[^a-z0-9]+", "-", title.lower()).strip("-")


def dump(value):
    return render_json(value) + "\n"


@contextlib.contextmanager
def lock(root):
    """One process at a time over the records and the views of `root`: several test JVMs of one
    checkout run this tool, and a listed record could be gone when it is read. The lock file is
    outside the tree, so that git never sees it."""
    where = hashlib.sha256(os.path.realpath(root).encode("utf-8")).hexdigest()[:16]
    path = os.path.join(tempfile.gettempdir(), f"varka-rows-{os.getuid()}-{where}.lock")
    fd = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


class Disk:
    """The files under a root directory."""

    def __init__(self, root):
        self.root = root

    def read(self, rel):
        path = os.path.join(self.root, rel)
        if not os.path.exists(path):
            return None
        with open(path, encoding="utf-8") as f:
            return f.read()

    def names(self, rel):
        """Every file under `rel`, as paths relative to it, sorted, but for the temporary files
        of a run that was killed."""
        top = os.path.join(self.root, rel)
        found = []
        for where, _, files in os.walk(top):
            kept = [f for f in files if not f.startswith(TEMPORARY)]
            found += [os.path.relpath(os.path.join(where, f), top) for f in kept]
        return sorted(found)


class Planned:
    """The files of `tree` as they will be once `want` replaces the records of `kind`."""

    def __init__(self, tree, kind, want):
        self.tree, self.kind, self.want = tree, kind, want

    def read(self, rel):
        name = rel[len(ROWS) + 1 :]
        if owned(self.kind, name):
            return self.want.get(name)
        return self.tree.read(rel)

    def names(self, rel):
        kept = [n for n in self.tree.names(ROWS) if not owned(self.kind, n)]
        paths = [f"{ROWS}/{n}" for n in kept + list(self.want)]
        return sorted(p[len(rel) + 1 :] for p in paths if p.startswith(rel + "/"))


class Revision:
    """The files of a git revision, read with one `git ls-tree` and one `git cat-file`."""

    def __init__(self, root, rev):
        self.root, self.rev, self.blobs = root, rev, None

    def git(self, *args, text=None):
        out = subprocess.run(["git", *args], cwd=self.root, capture_output=True, input=text)
        if out.returncode:
            sys.exit(f"git {' '.join(args)}: {out.stderr.decode().strip()}")
        return out.stdout

    def load(self, rel):
        listing = self.git("ls-tree", "-r", "-z", self.rev, "--", rel).decode().split("\0")
        entries = [e.split("\t", 1) for e in listing if e]
        ids = "".join(meta.split()[2] + "\n" for meta, _ in entries).encode()
        data, at, self.blobs = self.git("cat-file", "--batch", text=ids), 0, {}
        for _, path in entries:
            end = data.index(b"\n", at)
            size = int(data[at:end].split()[2])
            self.blobs[path] = data[end + 1 : end + 1 + size].decode("utf-8")
            at = end + 1 + size + 1

    def read(self, rel):
        if self.blobs is None:
            self.load(ROWS)
        return self.blobs.get(rel)

    def names(self, rel):
        if self.blobs is None:
            self.load(ROWS)
        return sorted(p[len(rel) + 1 :] for p in self.blobs if p.startswith(rel + "/"))


def records(tree):
    """The coverage records in a view's order, each (family slug, row slug, record)."""
    head = json.loads(tree.read(f"{ROWS}/{HEADS['coverage']}") or '{"families": []}')
    found = {}
    for name in tree.names(ROWS):
        where, _, base = name.rpartition("/")
        if where.startswith("_") or not where or base.count(".") != 1:
            continue
        if base.endswith(".json"):
            record = json.loads(tree.read(f"{ROWS}/{name}"))
            found.setdefault(record["family"], []).append((where, base[: -len(".json")], record))
    listed = [t for t in head["families"] if t in found]
    titles = listed + sorted(t for t in found if t not in head["families"])
    out = []
    for title in titles:
        rows = found[title]
        # The table's rows, each after the one it names; a row no chain reaches (two rows
        # after one, a row after none) is put with the row files, and --check reports it.
        after = {r[2]["after"]: r for r in rows if "after" in r[2]}
        chain, at = [], ""
        while at in after and after[at] not in chain:
            chain.append(after[at])
            at = after[at][2]["sql"]
        out += chain + sorted((r for r in rows if r not in chain), key=lambda r: r[1])
    return out


def assemble(kind, tree):
    """The view of `kind` as the records under `tree` give it, or None with no head file."""
    head_text = tree.read(f"{ROWS}/{HEADS[kind]}")
    if head_text is None:
        return None
    head = json.loads(head_text)
    rows = records(tree)

    def record(family, row, suffix):
        text = tree.read(f"{ROWS}/{family}/{row}{suffix}")
        return json.loads(text) if text is not None else None

    if kind == "coverage":
        names = [n[: -len(".json")] for n in tree.names(f"{ROWS}/{ADMITTED}")]
        doc = {k: v for k, v in head.items() if k != "families"}
        doc["expressions"] = [{k: v for k, v in r.items() if k != "after"} for _, _, r in rows]
        doc["catalyst_classes_admitted"] = sorted(names)
        return dump(doc)
    if kind == "bytes":
        held = [(r["sql"], record(f, s, SUFFIX["bytes"])) for f, s, r in rows]
        held = [(sql, r) for sql, r in held if r is not None]
        doc = {k: v for k, v in head.items() if k in ("generated_by", "description")}
        doc["coverage_rows_skipped"] = head["coverage_rows_skipped"]
        doc["lanes"] = {}
        for lanes, section in head["lanes"].items():
            coverage = {sql: r["lanes"][lanes] for sql, r in held if lanes in r["lanes"]}
            doc["lanes"][lanes] = {"coverage": coverage, **section}
        doc["option_arms"] = head["option_arms"]
        if "option_arm_rows" in head:
            doc["option_arm_rows"] = {
                arm: {
                    lanes: {
                        sql: r["arms"][arm][lanes]
                        for sql, r in held
                        if lanes in r.get("arms", {}).get(arm, {})
                    }
                    for lanes in head["option_arm_rows"][arm]
                }
                for arm in head["option_arm_rows"]
            }
        return dump(doc)
    shapes = [record(f, s, SUFFIX["audit"]) for f, s, _ in rows]
    for name in tree.names(f"{ROWS}/{CONSTRUCTION}"):
        shapes.append(json.loads(tree.read(f"{ROWS}/{CONSTRUCTION}/{name}")))
    shapes = sorted((s for s in shapes if s is not None), key=lambda s: s["shape"])
    doc = {k: v for k, v in head.items() if k != "widths"}
    doc["widths"] = {
        w: {s["shape"]: s["widths"][w] for s in shapes if w in s["widths"]} for w in head["widths"]
    }
    return dump(doc)


def split(kind, view, hand):
    """The files `view`, a view's text, splits into, as {path under ROWS: text}. `hand` holds
    the (family slug, row slug) of each row added as a file, which names no row before it."""
    doc = json.loads(view)
    out = {}
    if kind == "coverage":
        families, last, seen = [], {}, set()
        for e in doc["expressions"]:
            f, s = family_slug(e["family"]), slug(e["sql"])
            if not f:
                sys.exit(f"rows: the family title {e['family']!r} has no letter or digit")
            if e["sql"] in seen:
                sys.exit(f"rows: the view holds the row {e['sql']!r} twice")
            seen.add(e["sql"])
            record = dict(e)
            if (f, s) not in hand:
                if e["family"] not in families:
                    families.append(e["family"])
                record["after"] = last.get(e["family"], "")
                last[e["family"]] = e["sql"]
            out[f"{f}/{s}.json"] = dump(record)
        own = ("expressions", "catalyst_classes_admitted")
        head = {k: v for k, v in doc.items() if k not in own}
        head["families"] = families
        out[HEADS[kind]] = dump(head)
        for name in doc["catalyst_classes_admitted"]:
            out[f"{ADMITTED}/{name}.json"] = dump({})
    return out


def split_keyed(kind, view, family_of):
    """As `split`, for the two views keyed by a row's SQL; `family_of` maps it to its family's
    slug, and a width-audit shape that is no row goes under CONSTRUCTION."""
    doc = json.loads(view)
    out = {}

    def place(sql):
        if sql not in family_of:
            sys.exit(f"rows: {sql!r} has no coverage record; regenerate {VIEWS['coverage']} first")
        return family_of[sql]

    if kind == "bytes":
        rows = {}
        for lanes, section in doc["lanes"].items():
            for sql, methods in section["coverage"].items():
                rows.setdefault(sql, {"sql": sql, "lanes": {}})["lanes"][lanes] = methods
        for arm, by_lanes in doc.get("option_arm_rows", {}).items():
            for lanes, digests in by_lanes.items():
                for sql, digest in digests.items():
                    arms = rows.setdefault(sql, {"sql": sql, "lanes": {}}).setdefault("arms", {})
                    arms.setdefault(arm, {})[lanes] = digest
        for sql, record in rows.items():
            out[f"{place(sql)}/{slug(sql)}.bytes.json"] = dump(record)
        head = {k: v for k, v in doc.items() if k != "option_arm_rows"}
        head["lanes"] = {
            n: {k: v for k, v in section.items() if k != "coverage"}
            for n, section in doc["lanes"].items()
        }
        if "option_arm_rows" in doc:
            head["option_arm_rows"] = {a: list(w) for a, w in doc["option_arm_rows"].items()}
        out[HEADS[kind]] = dump(head)
        return out
    shapes = {}
    for width, by_shape in doc["widths"].items():
        for shape, lines in by_shape.items():
            shapes.setdefault(shape, {"shape": shape, "widths": {}})["widths"][width] = lines
    for shape, record in shapes.items():
        where = CONSTRUCTION if shape.startswith(SHAPE) else place(shape)
        out[f"{where}/{slug(shape)}.audit.json"] = dump(record)
    head = {k: v for k, v in doc.items() if k != "widths"}
    head["widths"] = list(doc["widths"])
    out[HEADS[kind]] = dump(head)
    return out


def hand_rows(tree):
    """The (family slug, row slug) of each row added as a file."""
    names = tree.names(ROWS)
    return {tuple(n[: -len(".row")].split("/")) for n in names if n.endswith(".row")}


def family_of(coverage):
    """Each row's family slug, by the row's SQL, from the coverage view's text."""
    return {e["sql"]: family_slug(e["family"]) for e in json.loads(coverage)["expressions"]}


def expected(tree, kind, view):
    """What --split writes for `kind` from `view`, its view's text: {path under ROWS: text}."""
    if kind == "coverage":
        return split("coverage", view, hand_rows(tree))
    coverage = assemble("coverage", tree)
    if coverage is None:
        sys.exit(f"rows: no {ROWS}/{HEADS['coverage']}; split the coverage view first")
    return split_keyed(kind, view, family_of(coverage))


def owned(kind, name):
    """Whether the file `name` under ROWS is one --split writes for `kind`."""
    where, _, base = name.rpartition("/")
    if name == HEADS[kind]:
        return True
    if where == ADMITTED:
        return kind == "coverage"
    if not where or base.endswith(".row"):
        return False
    if where == CONSTRUCTION:
        return kind == "audit"
    # The coverage record's suffix ends the other two kinds' names too, so they are asked first.
    for other in ("bytes", "audit"):
        if base.endswith(SUFFIX[other]):
            return kind == other
    return kind == "coverage" and base.endswith(".json")


def write_if_changed(path, text):
    """Writes `text` to `path` through a rename, unless the file already holds it."""
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            if f.read() == text:
                return False
    os.makedirs(os.path.dirname(path), exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(path), prefix=TEMPORARY)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(text)
        os.replace(tmp, path)
    except BaseException:
        os.unlink(tmp)
        raise
    return True


def refuse_a_loss(kind, tree, want, view):
    """Exits, before anything is written, unless the records `want` give `view` back."""
    again = assemble(kind, Planned(tree, kind, want))
    if again == view:
        return
    pairs = itertools.zip_longest(view.splitlines(), again.splitlines())
    line, (old, new) = next((n, p) for n, p in enumerate(pairs, 1) if p[0] != p[1])
    sys.exit(
        f"rows: the records of {kind} would not give the view back. Line {line} is {old!r} and "
        f"would be {new!r}. A family's rows stand together, and {VIEWS['coverage']} gives the "
        "other two views their order: regenerate it first if the table changed."
    )


def move_with_coverage(root, want):
    """Moves the other two kinds' records of each row whose family changed its directory."""
    top = os.path.join(root, ROWS)
    rows = [n[: -len(".json")].split("/") for n in want if not n.startswith("_")]
    family = {row: where for where, row in rows}
    for name in Disk(root).names(ROWS):
        where, _, base = name.rpartition("/")
        row = base.split(".")[0]
        other = owned("bytes", name) or owned("audit", name)
        if other and not where.startswith("_") and where and family.get(row, where) != where:
            os.makedirs(os.path.join(top, family[row]), exist_ok=True)
            os.replace(os.path.join(top, name), os.path.join(top, family[row], base))


def sweep(root):
    """Removes the temporary files that a killed run left. The caller holds the lock."""
    for where, _, files in os.walk(os.path.join(root, ROWS)):
        for f in files:
            if f.startswith(TEMPORARY):
                os.remove(os.path.join(where, f))


def do_split(root, kind, source):
    """Writes the records of `kind` from the view in the file `source`, removes the records it
    no longer gives, and writes the views again."""
    with lock(root):
        return split_locked(root, kind, source)


def split_locked(root, kind, source):
    with open(source, encoding="utf-8") as f:
        view = f.read()
    want = expected(Disk(root), kind, view)
    refuse_a_loss(kind, Disk(root), want, view)
    sweep(root)
    if kind == "coverage":
        move_with_coverage(root, want)
    top = os.path.join(root, ROWS)
    changed = sum(write_if_changed(os.path.join(top, name), text) for name, text in want.items())
    gone = 0
    for name in Disk(root).names(ROWS):
        if name not in want and owned(kind, name):
            os.remove(os.path.join(top, name))
            gone += 1
    print(f"rows: split {kind}: {changed} written, {gone} removed, {len(want)} in all")
    write_views(root)
    return 0


def views(root=ROOT):
    """Writes each view the records give, where the file differs; returns the paths written.
    Every tool that reads a view calls this first, and so does the test JVM (VarkaRowFiles)."""
    with lock(root):
        return write_views(root)


def write_views(root):
    tree = Disk(root)
    written = []
    for kind, rel in VIEWS.items():
        text = assemble(kind, tree)
        if text is not None and write_if_changed(os.path.join(root, rel), text):
            written.append(rel)
    return written


def check(root):
    """The findings of --check: the views as the records give them must split back into the
    records, so no record is missing, left over, misnamed or written in another form."""
    tree = Disk(root)
    errors = []
    views = {kind: assemble(kind, tree) for kind in VIEWS}
    if views["coverage"] is None:
        return [f"no {ROWS}/{HEADS['coverage']}"]
    hand = hand_rows(tree)
    families = family_of(views["coverage"])
    want = split("coverage", views["coverage"], hand)
    for kind in ("bytes", "audit"):
        if views[kind] is not None:
            try:
                want.update(split_keyed(kind, views[kind], families))
            except SystemExit as e:
                return [str(e.code).removeprefix("rows: ")]
    for name in tree.names(ROWS):
        if name.endswith(".row"):
            if name[: -len(".row")] + ".json" not in want:
                errors.append(f"{ROWS}/{name} has no coverage record; run {REGEN}")
        elif name not in want:
            errors.append(f"{ROWS}/{name} is no row's record; run {REGEN}")
        elif tree.read(f"{ROWS}/{name}") != want[name]:
            errors.append(f"{ROWS}/{name} is not as a regeneration writes it; run {REGEN}")
    rows = set(families)
    for kind in ("bytes", "audit"):
        if views[kind] is None:
            continue
        doc = json.loads(views[kind])
        sections = doc["lanes"] if kind == "bytes" else doc["widths"]
        skipped = set(doc.get("coverage_rows_skipped", []))
        for key, section in sections.items():
            have = set(section["coverage"] if kind == "bytes" else section)
            have = {s for s in have if not s.startswith(SHAPE)}
            for sql in sorted(rows - have - skipped)[:3]:
                errors.append(f"{VIEWS[kind]} at {key} lacks the row {sql!r}; run {REGEN}")
            for sql in sorted(have - rows)[:3]:
                errors.append(f"{VIEWS[kind]} at {key} holds {sql!r}, no row; run {REGEN}")
    return errors


def test_splits(root, coverage, texts):
    """What a split must keep or refuse, on the records of `self_test`; returns the failures."""
    failures = []

    def do(kind, text):
        source = os.path.join(root, "source.json")
        with open(source, "w", encoding="utf-8") as f:
            f.write(text)
        try:
            do_split(root, kind, source)
        except SystemExit as e:
            return str(e.code)
        return ""

    def views_are(want, what):
        for kind, text in want.items():
            if assemble(kind, Disk(root)) != text:
                failures.append(f"{what}: the {kind} view changed")
        failures.extend(f"{what}: {e}" for e in check(root))

    def with_rows(*rows):
        made = [{"sql": sql, "family": family, "note": ""} for sql, family in rows]
        return dump({**coverage, "expressions": made})

    do("coverage", texts["coverage"])
    views_are(texts, "a second split of coverage")
    renamed = texts["coverage"].replace("Integer arithmetic", "Sums")
    do("coverage", renamed)
    views_are({**texts, "coverage": renamed}, "a family renamed")
    do("coverage", texts["coverage"])
    views_are(texts, "a family named back")
    left = os.path.join(root, ROWS, ADMITTED, TEMPORARY + "x")
    open(left, "w").close()
    views_are(texts, "a killed run's file")
    do("audit", texts["audit"])
    if os.path.exists(left):
        failures.append("a killed run's file is not swept")
    refused = {
        "would not give the view back": ("coverage", with_rows(("a", "F"), ("b", "G"), ("c", "F"))),
        "holds the row 'a' twice": ("coverage", with_rows(("a", "F"), ("a", "F"))),
        "'new' has no coverage record": ("audit", texts["audit"].replace("abs(i)", "new")),
        "'newer' has no coverage record": ("bytes", texts["bytes"].replace("abs(i)", "newer")),
    }
    for message, (kind, text) in refused.items():
        said = do(kind, text)
        if message not in said:
            failures.append(f"a split does not say {message!r} but {said!r}")
        views_are(texts, f"after the refusal {message!r}")
    with tempfile.TemporaryDirectory() as other:
        os.makedirs(os.path.join(other, "sql/varka"))
        rows = (
            ("z", "Casts (int)"),
            ("a", "Casts (int)"),
            ("y", "Casts, int"),
            ("b", "Casts, int"),
        )
        source = os.path.join(other, VIEWS["coverage"])
        with open(source, "w", encoding="utf-8") as f:
            f.write(with_rows(*rows))
        do_split(other, "coverage", source)
        if assemble("coverage", Disk(other)) != with_rows(*rows):
            failures.append("two titles of one directory lose their rows' order")
    for failure in failures:
        print(f"self-test: {failure}")
    return len(failures)


def self_test():
    import doctest

    failed, _ = doctest.testmod()
    coverage = {
        "generated_by": "g",
        "columns": {"i": "int"},
        "expressions": [
            {"sql": "abs(i)", "family": "Integer arithmetic", "note": "a|b"},
            {"sql": "-i", "family": "Integer arithmetic", "note": ""},
            {"sql": "i < 3", "family": "Predicates", "note": ""},
        ],
        "catalyst_classes_admitted": ["Abs", "LessThan", "UnaryMinus"],
    }
    digests = {sql: {"<class>": sql} for sql in ("abs(i)", "-i", "i < 3")}
    emitted = {
        "generated_by": "g",
        "coverage_rows_skipped": [],
        "lanes": {"4": {"coverage": digests, "fuzz": {"blocks": ["x"]}}},
        "option_arms": {"useAVX=2": {"4": "f"}},
        "option_arm_rows": {"useAVX=2": {"4": {"abs(i)": "a", "i < 3": "p"}}},
    }
    audit = {
        "generated_by": "g",
        "host": {"cpu": "c"},
        "widths": {
            "128": {"-i": [], "abs(i)": ["n"], "construction: x": [], "i < 3": []},
            "256": {"-i": [], "abs(i)": [], "construction: x": [], "i < 3": []},
        },
    }
    with tempfile.TemporaryDirectory() as root:
        texts = {"coverage": dump(coverage), "bytes": dump(emitted), "audit": dump(audit)}
        os.makedirs(os.path.join(root, "sql/varka"))
        for kind, text in texts.items():
            with open(os.path.join(root, VIEWS[kind]), "w", encoding="utf-8") as f:
                f.write(text)
        for kind in VIEWS:
            do_split(root, kind, os.path.join(root, VIEWS[kind]))
        for kind, text in texts.items():
            if assemble(kind, Disk(root)) != text:
                print(f"self-test: the {kind} view does not come back from its records")
                failed += 1
        if check(root):
            print(f"self-test: a fresh split fails the check: {check(root)}")
            failed += 1
        failed += test_splits(root, coverage, texts)
        # A row added as a file comes after its family's rows, whatever its slug.
        family = os.path.join(root, ROWS, "integer-arithmetic")
        added = {"sql": "+i", "family": "Integer arithmetic", "note": ""}
        with open(os.path.join(family, slug("+i") + ".row"), "w", encoding="utf-8") as f:
            f.write("sql: +i\n")
        with open(os.path.join(family, slug("+i") + ".json"), "w", encoding="utf-8") as f:
            f.write(dump(added))
        order = [e["sql"] for e in json.loads(assemble("coverage", Disk(root)))["expressions"]]
        if order != ["abs(i)", "-i", "+i", "i < 3"]:
            print(f"self-test: a row file is out of place: {order}")
            failed += 1
        # Each planted fault is named: a record left over, one missing, one reformatted.
        plants = {
            "is no row's record": lambda: open(os.path.join(family, "x-0.bytes.json"), "w").close(),
            "lacks the row '+i'": lambda: None,
            "is not as a regeneration writes it": lambda: open(
                os.path.join(family, slug("-i") + ".json"), "a", encoding="utf-8"
            ).write("\n"),
        }
        for message, plant in plants.items():
            plant()
            if not any(message in e for e in check(root)):
                print(f"self-test: the check does not say {message!r}: {check(root)}")
                failed += 1
    print("self-test: " + ("FAILED" if failed else "ok"))
    return 1 if failed else 0


def main(argv):
    if "-h" in argv or "--help" in argv:
        print(__doc__)
        return 0
    root = ROOT
    if "--root" in argv:
        at = argv.index("--root")
        root = os.path.abspath(argv[at + 1])
        argv = argv[:at] + argv[at + 2 :]
    if argv[1:] == ["--views"]:
        for rel in views(root):
            print(f"rows: wrote {rel}")
        return 0
    if argv[1:2] == ["--split"] and len(argv) in (3, 5) and argv[2] in VIEWS:
        if len(argv) == 5 and argv[3] != "--from":
            return 2
        source = argv[4] if len(argv) == 5 else os.path.join(root, VIEWS[argv[2]])
        return do_split(root, argv[2], source)
    if argv[1:] == ["--check"]:
        errors = check(root)
        for e in errors:
            print("rows: " + e, file=sys.stderr)
        return 1 if errors else 0
    if argv[1:2] == ["--show"] and len(argv) in (3, 4) and argv[2] in VIEWS:
        tree = Revision(root, argv[3]) if len(argv) == 4 else Disk(root)
        text = assemble(argv[2], tree)
        if text is None:
            sys.exit(f"rows: no {ROWS}/{HEADS[argv[2]]} there")
        sys.stdout.write(text)
        return 0
    if argv[1:] == ["--self-test"]:
        return self_test()
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
