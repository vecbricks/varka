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
"""Replace some sections of a Spark benchmark results file and keep the rest as committed.

    dev/varka_bench_sections.py list FILE
    dev/varka_bench_sections.py splice OLD NEW --sections "title one,title two" [--out FILE]
    dev/varka_bench_sections.py place --cpu MODEL [--width BYTES] [--java-options=OPTS]
        [--sections "title one"] [--whole FILE] [FILE...]
    dev/varka_bench_sections.py --selftest

A results file is a run of sections, each opened by a rule of `=` characters, a title line (the
name the benchmark gave `runBenchmark`) and a second rule. A runner regeneration rewrites every
section of a class's file on whichever CPU the pool assigns, so a pull request that adds one
section replaces all the others' numbers with that machine's (VARKA-256, `m10/SCOPE.md` item 72;
it happened on 30 September 2026 and was spliced back by hand). This is the splice.

`splice` writes OLD with the named sections replaced by NEW's, in OLD's order; a named section
OLD lacks is appended; every other section is OLD's bytes, unchanged. It refuses two CPU classes
(`dev/varka_cpu_class.py`): a replaced section must have the class of the section it replaces,
an appended one a class OLD already holds, and an unknown class on either side is refused. A
file's `-provenance.txt` sibling is read for what the file does not say.

`place` names the files a run just wrote (those that differ from HEAD, or the files named) by the
machine that measured them, which is what the benchmark workflow runs after the benchmark.
`--cpu` is the machine's CPU name (blank reads /proc/cpuinfo) and `--width` the JVM's default
`MaxVectorSize`. A file whose name starts with `Varka`, or whose class has a committed runner
file, goes to `<Class>-jdk25-runner-<class>-results.txt`, with `-128bit`, `-256bit` and the like
for a run at another width than the machine's default, and its plain file is put back as
committed. Spark's own files keep their plain names.

A committed file is written over only by a run of the same JVM options, as its provenance
records them, -XX:MaxVectorSize and --add-modules apart; a run with others goes to a name tagged
`-opts<hash>`. A run that lacks sections or tables of the committed file, as one that crashed
part way does, leaves it and goes to a name tagged `-partial`; an empty file is dropped. Where the
committed file of the class's name holds another class's tables, a run without `--sections` goes to
a name tagged `-unmatched`.

With `--sections`, the named sections are spliced into the committed file of this class. When
there is none, the whole run is written under the class's name, and `--whole` lists the files
written that way. A named section the run's file does not have is an error that lists the titles
it has, since a misspelt title would otherwise silently keep the old numbers. A width that no
file is named for (`-XX:UseAVX` without `-XX:MaxVectorSize`) is an error with `--sections`; else
the file is left under its plain name with a warning.

Titles are matched exactly, ignoring surrounding space. The text before the first rule (the
provenance header of a file that has one) belongs to no section and is always OLD's.
"""

import argparse
import collections
import hashlib
import os
import re
import subprocess
import sys
import tempfile

from varka_cpu_class import CLASSES, cpu_class, file_class, file_names, section_classes, tables

RULE = re.compile(r"^={20,}\s*$")


def split_sections(text):
    """[(title, text)] in file order. The first entry's title is "" for the preamble, which is
    present only if there is text before the first rule."""
    lines = text.splitlines(keepends=True)
    starts = []
    i = 0
    while i + 2 < len(lines):
        if RULE.match(lines[i]) and not RULE.match(lines[i + 1]) and RULE.match(lines[i + 2]):
            starts.append((i, lines[i + 1].strip()))
            i += 3
        else:
            i += 1
    out = []
    if not starts:
        return [("", text)] if text else []
    if starts[0][0] > 0:
        out.append(("", "".join(lines[: starts[0][0]])))
    for k, (at, title) in enumerate(starts):
        end = starts[k + 1][0] if k + 1 < len(starts) else len(lines)
        out.append((title, "".join(lines[at:end])))
    return out


def parse_titles(spec):
    """The titles a `--sections` value names: separated by `|` (or newlines), since titles hold
    commas (126 of the 480 committed ones) and none holds a `|`. Blank entries and repeats go."""
    titles = []
    for part in spec.replace("\n", "|").split("|"):
        part = part.strip()
        if part and part not in titles:
            titles.append(part)
    return titles


def splice(old, new, titles):
    """OLD with the sections `titles` taken from NEW; see the module doc.

    A title may name several sections of a file (a loop that calls `runBenchmark` with one name):
    NEW's sections of that title, in order, take the place of OLD's first one, and OLD's others
    go. A title OLD lacks is appended.
    """
    new_by = {}
    for title, body in split_sections(new):
        if title:
            new_by.setdefault(title, []).append(body)
    missing = [t for t in titles if t not in new_by]
    if missing:
        raise SystemExit(f"no such section in the new file: {missing}; it has {list(new_by)}")
    out = []
    placed = set()
    for title, body in split_sections(old):
        if title in titles:
            if title not in placed:
                out.extend(new_by[title])
                placed.add(title)
        else:
            out.append(body)
    for title in titles:
        if title not in placed:
            out.extend(new_by[title])
            placed.add(title)
    return "".join(out)


def check_classes(old, old_path, old_provenance, new, new_path, new_provenance, titles):
    """Refuses a splice of `titles` from NEW into OLD that would mix two CPU classes, or take
    or replace a section whose class is not known; see the module doc."""
    old_by = section_classes(old, old_path, old_provenance)
    new_by = section_classes(new, new_path, new_provenance)
    held = set().union(*old_by.values()) if old_by else set()
    if not old_by:
        held = {file_class(old, old_path, old_provenance)} - {None}
    for title in titles:
        have, was = new_by.get(title, set()), old_by.get(title, set())
        # A section the old file has tables in is replaced like for like; else it is appended.
        ok = have == was if was else have <= held
        if not ok or None in have or None in was:
            raise SystemExit(
                f"section {title!r}: {new_path} has the CPU classes {sorted(map(str, have))} and "
                f"{old_path} has {sorted(map(str, was or held))} there; a results file is spliced "
                "only within one known class (dev/varka_cpu_class.py)"
            )


def sibling(path):
    """The path of the provenance beside a results file, or None."""
    m = PLAIN.match(path)
    return m.group("stem") + "-provenance.txt" if m else None


def read_sibling(path):
    prov = sibling(path)
    if not prov or not os.path.exists(prov):
        return None
    with open(prov, encoding="utf-8") as f:
        return f.read()


def committed(path):
    r = subprocess.run(["git", "show", f"HEAD:{path}"], capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


def changed_results():
    """The results files a run wrote: those that differ from HEAD and the new, untracked ones."""
    out = []
    for cmd in (
        ["git", "diff", "--name-only", "--", "*benchmarks/*-results.txt"],
        ["git", "ls-files", "--others", "--exclude-standard", "--", "*benchmarks/*-results.txt"],
    ):
        r = subprocess.run(cmd, check=True, capture_output=True, text=True)
        out += [p for p in r.stdout.split() if p and p not in out]
    return out


PLAIN = re.compile(r"^(?P<stem>.*)-results\.txt$")
WIDTH_SUFFIXES = ("", "-128bit", "-256bit")


def placed_stem(path, is_committed):
    """The name of `path` without `-results.txt` when the run's numbers go to a file named for
    its CPU class: a Varka class, or one with a committed runner file. Else None."""
    m = PLAIN.match(path)
    if not m or "-runner" in os.path.basename(path):
        return None
    stem = m.group("stem")
    if os.path.basename(stem).startswith("Varka"):
        return stem
    slugs = [s for names, _ in CLASSES.values() for s in names]
    held = any(
        is_committed(f"{stem}-runner-{s}{w}-results.txt") for s in slugs for w in WIDTH_SUFFIXES
    )
    return stem if held else None


def baseline(names, cls):
    """(name, its committed text) of the first of `names` that is committed and holds `cls`, or
    (None, None). A file with no table is taken at its name's word."""
    for name in names:
        old = committed(name)
        if old is None:
            continue
        held = section_classes(old, name, committed(sibling(name)))
        if not held or any(cls in classes for classes in held.values()):
            return name, old
    return None, None


def other_options(java_options):
    """The JVM options that change what a run measures beyond its width: all but
    -XX:MaxVectorSize and --add-modules, which the file names and every Vector API run have."""
    rest = re.sub(r"-XX:MaxVectorSize=\d+|--add-modules[= ]\S+|<none>", " ", java_options or "")
    return tuple(sorted(rest.split()))


def recorded_options(provenance):
    """other_options of the run a provenance describes; none when it records none."""
    m = re.search(r"extra-java-options=(.*)$", provenance or "", re.MULTILINE)
    return other_options(m.group(1) if m else "")


def tagged(names, tag):
    return [n[: -len("-results.txt")] + f"-{tag}-results.txt" for n in names]


def shortfall(old, new, titles):
    """The sections of OLD, among `titles` when there are any, that NEW lacks or has fewer tables
    of, as a run of a class that crashed part way writes them. Titles are compared without the
    version of a library they name, which moves with each release. An OLD with no section is
    compared by its count of tables."""

    def key(title):
        return re.sub(r"\b\d+\.\d+\.\d+\b", "*", title)

    def count(text):
        found = collections.Counter(key(section) for section, _, _ in tables(text, ""))
        return {key(t): found[key(t)] for t, _ in split_sections(text) if t}, found.total()

    (was, before), (have, now) = count(old), count(new)
    if not was:
        return [""] if now < before or not new.strip() else []
    wanted = {key(t) for t in titles} or set(was)
    return [t for t, n in was.items() if t in wanted and have.get(t, -1) < n]


def cpuinfo_model():
    """The model name /proc/cpuinfo gives, "" on a machine that gives none (Arm)."""
    with open("/proc/cpuinfo", encoding="utf-8") as f:
        m = re.search(r"^model name\s*:\s*(.*)$", f.read(), re.MULTILINE)
    return m.group(1).strip() if m else ""


def place(titles, files, cpu, width=None, java_options=""):
    """Names each regenerated file by the CPU class that measured it; see the module doc. Returns
    the files that got the whole run for want of a baseline to splice `titles` into. Every file
    is checked before any is removed or written, so an error leaves the run's output as it is."""
    cpu = cpu or cpuinfo_model()
    if not cpu:
        raise SystemExit("the CPU is not known: --cpu is blank and /proc/cpuinfo names none")
    cls = cpu_class(cpu, width)
    machine = f"cpu: {cpu}\n" + (f"vector: MaxVectorSize={width}\n" if width else "")
    # [(path the run wrote, path to write or None, its text, whether it counts as written)]
    plans, whole, notes, held_titles = [], [], [], False
    for path in files or changed_results():
        if not os.path.exists(path):
            notes.append(f"{path}: no committed version, left as it is")
            continue
        with open(path, encoding="utf-8") as f:
            new = f.read()
        have = {t for t, _ in split_sections(new) if t}
        present = [t for t in titles if t in have]
        if present and len(present) < len(titles):
            lacking = [t for t in titles if t not in have]
            raise SystemExit(f"{path}: lacks the sections {lacking}; it has {sorted(have)}")
        stem = placed_stem(path, lambda p: committed(p) is not None)
        if stem is None:
            # Spark's own file, under its plain name: with sections, spliced into itself.
            old = committed(path)
            if not titles or old is None:
                continue
            if present:
                held_titles = True
                plans.append((path, path, splice(old, new, titles)))
                notes.append(f"{path}: sections {titles} taken from the run")
            else:
                plans.append((path, path, old))
                notes.append(f"{path}: holds none of the sections; restored to HEAD")
            continue
        plain = committed(path)
        if titles and not present:
            plans.append((path, path, plain))
            notes.append(f"{path}: holds none of the sections; put back as committed")
            continue
        if not new.strip():
            plans.append((path, path, plain))
            notes.append(f"::warning::{path}: the run wrote nothing; put back as committed")
            continue
        names = file_names(stem, cls, java_options) if cls else []
        if not names:
            why = (
                f"{path}: no file is named for a run on {cpu!r} with MaxVectorSize {width} and "
                f"the options {java_options!r}"
            )
            if titles:
                raise SystemExit(why + "; pass -XX:MaxVectorSize (16, 32 or the host's default)")
            notes.append(f"::warning::{why}; left under its plain name")
            continue
        target, old = baseline(names, cls)
        # A baseline is written over only by a run with the options it was measured with.
        options = other_options(java_options)
        if target and options != recorded_options(committed(sibling(target))):
            digest = hashlib.sha1(" ".join(options).encode()).hexdigest()[:8]
            names = tagged(names, "opts" + digest)
            notes.append(
                f"::warning::{path}: other JVM options than the baseline's; see {names[0]}"
            )
            target, old = baseline(names, cls)
        result = new
        short = shortfall(old, new, titles) if target else []
        if short:
            # The committed file stays; what the run did write is kept beside it.
            names, target = tagged([target], "partial"), None
            notes.append(
                f"::warning::{path}: lacks sections or tables of the committed file: {short}; "
                f"the run is written to {names[0]} instead"
            )
        if titles and target:
            result = splice(old, new, titles)
            check_classes(old, target, committed(sibling(target)), new, path, machine, titles)
            notes.append(f"{target}: sections {titles} taken from {path}, the rest as committed")
        else:
            if not target and not short and committed(names[0]) is not None:
                why = f"{names[0]}: its committed tables are not of the class {cls}"
                if titles:
                    raise SystemExit(why)
                names = tagged(names, "unmatched")
                notes.append(f"::warning::{why}; the run is written to {names[0]} instead")
            target = target or names[0]
            if titles:
                whole.append(target)
                notes.append(f"{target}: the whole run is written, not spliced")
            else:
                notes.append(f"{target}: written from {path}")
        held_titles = True
        plans.append((path, target, result))
        plans.append((path, path, plain))
    if titles and not held_titles:
        raise SystemExit(f"no regenerated file holds the sections {titles}")
    for _, dest, text in plans:
        if text is None:
            os.remove(dest)
        else:
            with open(dest, "w", encoding="utf-8") as f:
                f.write(text)
    for note in notes:
        print(note)
    return whole


def selftest():
    def sec(title, body):
        rule = "=" * 96 + "\n"
        return f"{rule}{title}\n{rule}\n{body}\n"

    a1, b1, c1 = sec("a", "old a\n"), sec("b", "old b\n"), sec("c", "old c\n")
    a2, b2, d2 = sec("a", "new a\n"), sec("b", "new b\n"), sec("d", "new d\n")
    old = "preamble\n" + a1 + b1 + c1
    new = a2 + b2 + d2
    assert [t for t, _ in split_sections(old)] == ["", "a", "b", "c"]
    # Only b replaced: a and c are old's bytes, in old's order, the preamble kept.
    assert splice(old, new, ["b"]) == "preamble\n" + a1 + b2 + c1
    # Two named, one of them new to old: appended last.
    assert splice(old, new, ["a", "d"]) == "preamble\n" + a2 + b1 + c1 + d2
    # Nothing named: old, byte for byte.
    assert splice(old, new, []) == old
    # A name the new file lacks is an error that names what it has.
    try:
        splice(old, new, ["c"])
        raise AssertionError("expected a refusal")
    except SystemExit as e:
        assert "['a', 'b', 'd']" in str(e), e
    # A file without rules is one preamble and nothing can be named in it.
    assert split_sections("plain\n") == [("", "plain\n")]
    # The rules must be a rule, a title, a rule: a table's dashes do not open a section.
    assert [t for t, _ in split_sections(sec("x", "-----\nrow\n"))] == ["x"]
    # Titles with commas are named by `|`; repeats and blanks go.
    assert parse_titles("x, y|z|| z |") == ["x, y", "z"]
    # A title that names several sections: the new ones, in order, take the first old one's place.
    old2 = a1 + sec("loop", "old 1\n") + b1 + sec("loop", "old 2\n")
    new2 = sec("loop", "new 1\n") + sec("loop", "new 2\n") + sec("loop", "new 3\n")
    assert splice(old2, new2, ["loop"]) == (
        a1 + sec("loop", "new 1\n") + sec("loop", "new 2\n") + sec("loop", "new 3\n") + b1
    )
    # Naming a section twice appends it once.
    assert splice(old, new, ["d", "d"]) == old + d2
    class_cases(sec)
    place_cases(sec)
    print("varka_bench_sections: selftest passed")


def table(cpu):
    """One table as the harness prints it, measured on `cpu`."""
    return f"OpenJDK 25 on Linux 6.17\n{cpu}\nt:    Best Time(ms)   Avg Time(ms)\nrow\n"


def class_cases(sec):
    """`check_classes`: a splice stays within one known class."""
    z3, z4, z5 = "AMD EPYC 7763", "AMD EPYC 9V74", "AMD EPYC 9V45"

    def refused(old, new, titles, old_prov=None, new_prov=None):
        try:
            check_classes(old, "O-results.txt", old_prov, new, "N-results.txt", new_prov, titles)
        except SystemExit:
            return True
        return False

    old = sec("a", table(z3)) + sec("b", table(z3))
    for cpu in (z4, z5, "Unknown processor"):
        new = sec("a", table(cpu)) + sec("d", table(cpu))
        assert refused(old, new, ["a"]) and refused(old, new, ["d"]), cpu
    same = sec("a", table(z3)) + sec("d", table(z3))
    assert not refused(old, same, ["a", "d"])
    # An unknown class on the old side refuses too: a 9V74 with no vector line.
    nine = sec("a", table(z4))
    wide = f"cpu: {z4}\nvector:      MaxVectorSize=64 UseAVX=3\n"
    assert refused(nine, nine, ["a"], None, wide)
    assert not refused(nine, nine, ["a"], wide, wide)
    # A mixed file is refreshed section by section, and takes a section of a class it holds.
    mixed = sec("a", table(z3)) + sec("b", table(z5))
    new = sec("a", table(z3)) + sec("b", table(z5)) + sec("d", table(z5))
    assert not refused(mixed, new, ["a", "b", "d"])
    assert refused(mixed, sec("a", table(z5)), ["a"])
    # A file with no table takes a section of the class its name or provenance says.
    add = sec("d", table(z3))
    for name, prov in (("O-runner-epyc7763-results.txt", None), ("O-results.txt", f"cpu: {z3}")):
        check_classes(sec("a", "prose\n"), name, prov, add, "N-results.txt", None, ["d"])
    assert refused(sec("a", "prose\n"), add, ["d"])
    # A crashed run's file: a section or a table short of the committed one, or nothing.
    two = sec("a", table(z3) + table(z3)) + sec("b", table(z3))
    assert shortfall(two, two, []) == []
    assert shortfall(two, sec("a", table(z3) + table(z3)), []) == ["b"]
    assert shortfall(two, sec("a", table(z3)) + sec("b", table(z3)), []) == ["a"]
    assert shortfall(two, sec("a", table(z3)), ["b"]) == ["b"] and shortfall(two, "", []) != []
    # A library's new version in a title is no missing section, and a file with no section is
    # compared by its tables.
    was, now = (sec(f"exp, vfdlibm {v} and the port", table(z3)) for v in ("0.2.0", "0.3.3"))
    assert shortfall(was, now, []) == [] and shortfall(was, sec("log", table(z3)), []) != []
    assert shortfall(table(z3), two, []) == [] and shortfall(table(z3) * 4, two, []) == [""]
    # The laptop's regeneration splices two temporary copies, with no name or sibling to read.
    run = sec("a", table("AMD Ryzen AI 9 HX PRO 370 w/ Radeon 890M"))
    assert not refused(run, run, ["a"])


def place_cases(sec):
    """`place` in a scratch repository: a class whose committed file is named for its runner and
    its legacy spelling, one with no runner-named file, a run with no baseline of its class, and a
    narrow run with no companion."""
    for key in [k for k in os.environ if k.startswith(("GIT_", "GITHEAD_"))]:
        del os.environ[key]
    env = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
    d = "sql/core/benchmarks/"
    wide = d + "XBenchmark-jdk25-runner-epyc7763-results.txt"
    narrow = d + "XBenchmark-jdk25-runner-epyc7763-128bit-results.txt"
    plain = d + "XBenchmark-jdk25-results.txt"
    other = d + "YBenchmark-jdk25-results.txt"
    legacy = d + "ZBenchmark-jdk25-runner-7763-results.txt"
    legacy_plain = d + "ZBenchmark-jdk25-results.txt"
    fresh = d + "WBenchmark-jdk25-runner-epyc7763-results.txt"
    fresh_plain = d + "WBenchmark-jdk25-results.txt"
    bare = d + "VBenchmark-runner-epyc7763-results.txt"
    bare_plain = d + "VBenchmark-results.txt"
    varka = d + "VarkaQBenchmark-jdk25-runner-epyc7763-results.txt"
    varka_plain = d + "VarkaQBenchmark-jdk25-results.txt"
    old_9v74 = d + "TBenchmark-jdk25-runner-9v74-results.txt"
    tabled_plain = d + "TBenchmark-jdk25-results.txt"
    misnamed = d + "UBenchmark-jdk25-runner-epyc7763-results.txt"
    misnamed_plain = d + "UBenchmark-jdk25-results.txt"
    committed_text = "preamble\n" + sec("a", "old a\n") + sec("b", "old b\n")
    run_text = sec("a", "new a\n") + sec("b", "new b\n")
    spliced = "preamble\n" + sec("a", "old a\n") + sec("b", "new b\n")
    epyc = "AMD EPYC 7763"
    zen5 = "AMD EPYC 9V45"
    z5 = d + "PBenchmark-jdk25-runner-epyc9v45-results.txt"
    z5_256 = d + "PBenchmark-jdk25-runner-epyc9v45-256bit-results.txt"
    z5_128 = d + "PBenchmark-jdk25-runner-epyc9v45-128bit-results.txt"
    z5_plain = d + "PBenchmark-jdk25-results.txt"
    arm = d + "QBenchmark-jdk25-runner-arm-results.txt"
    arm_128 = d + "RBenchmark-jdk25-runner-arm-128bit-results.txt"
    lone = d + "NBenchmark-jdk25-runner-epyc9v45-results.txt"
    lone_plain = d + "NBenchmark-jdk25-results.txt"
    arm_plain = d + "QBenchmark-jdk25-results.txt"
    arm_128_plain = d + "RBenchmark-jdk25-results.txt"
    here = os.getcwd()

    def git(*args):
        subprocess.run(["git", *args], check=True, capture_output=True, env=env)

    def write(path, text):
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)

    def read(path):
        with open(path, encoding="utf-8") as f:
            return f.read()

    def run(titles, cpu, options="", width=None, files=()):
        if width is None:
            default = next((w for m, (_, w) in CLASSES.items() if m in cpu), None)
            width = None if "9V74" in cpu else default
        return place(titles, list(files), cpu, width, options)

    with tempfile.TemporaryDirectory() as tmp:
        os.chdir(tmp)
        try:
            os.makedirs(d)
            for path in (
                wide,
                narrow,
                other,
                legacy,
                fresh,
                bare,
                z5,
                z5_256,
                z5_128,
                arm,
                arm_128,
                lone,
                varka_plain,
            ):
                write(path, committed_text)
            v74 = "AMD EPYC 9V74 80-Core Processor"
            write(old_9v74, sec("a", table(v74)) + sec("b", table(v74)))
            write(misnamed, sec("a", table(zen5)) + sec("b", table(zen5)))
            git("init", "-q", ".")
            git("add", "-A")
            git("-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-qm", "base")
            # A checked run splices the wide or the narrow file; the probe's CPU check is a
            # substring one, so the long spelling of the model names the same runner.
            for cpu, options, written in (
                (epyc, "", wide),
                ("AMD EPYC 7763 64-Core Processor", "", wide),
                (epyc, "--add-modules jdk.incubator.vector -XX:MaxVectorSize=16", narrow),
                (epyc, "-XX:MaxVectorSize=32", wide),
            ):
                write(plain, run_text)
                run(["b"], cpu, options)
                assert read(written) == spliced, (options, read(written))
                assert not os.path.exists(plain), options
                for path in (wide, narrow):
                    if path != written:
                        assert read(path) == committed_text, (options, path)
                git("checkout", "-q", "--", ".")
            # The EPYC 9V45 (512-bit by default): no flag or 64 is the plain runner file, 32 the
            # `-256bit` one, 16 the `-128bit` one (the failed 9V45 runs of VARKA hyperbolic port).
            for options, written in (
                ("", z5),
                ("-XX:MaxVectorSize=64", z5),
                ("--add-modules jdk.incubator.vector -XX:MaxVectorSize=32", z5_256),
                ("-XX:MaxVectorSize=16", z5_128),
            ):
                write(z5_plain, run_text)
                run(["b"], zen5, options)
                assert read(written) == spliced, (options, read(written))
                assert not os.path.exists(z5_plain), options
                for path in (z5, z5_256, z5_128):
                    if path != written:
                        assert read(path) == committed_text, (options, path)
                git("checkout", "-q", "--", ".")
            # The Arm runner: 128-bit only, its committed file plain or with `-128bit`.
            for plain_name, written in ((arm_plain, arm), (arm_128_plain, arm_128)):
                for options in ("", "-XX:MaxVectorSize=16"):
                    write(plain_name, run_text)
                    run(["b"], "Neoverse-N2", options)
                    assert read(written) == spliced and not os.path.exists(plain_name), options
                    git("checkout", "-q", "--", ".")

            def refuses(name, cpu, options, width=None):
                write(name, run_text)
                try:
                    run(["b"], cpu, options, width)
                    raise AssertionError(f"expected a refusal at {cpu!r} {options!r}")
                except SystemExit as e:
                    assert os.path.basename(name) in str(e), (options, e)
                    if "UseAVX" in options:
                        assert "UseAVX" in str(e), e
                # Nothing is removed or written when the run is refused.
                assert read(name) == run_text
                assert subprocess.run(["git", "diff", "--quiet"], env=env).returncode == 0
                os.remove(name)

            # A width no file is named for: the sections cannot be placed.
            refuses(z5_plain, zen5, "-XX:MaxVectorSize=8")
            refuses(z5_plain, zen5, "-XX:UseAVX=0")
            refuses(arm_plain, "Neoverse-N2", "-XX:MaxVectorSize=32")
            refuses(plain, epyc, "-XX:MaxVectorSize=64")
            refuses(plain, epyc, "-XX:UseAVX=0")
            # A 9V74 whose default width is not known has no class.
            refuses(plain, "AMD EPYC 9V74", "")
            # Without sections such a run keeps its plain name, and the job goes on.
            write(plain, run_text)
            assert run([], epyc, "-XX:UseAVX=0") == []
            assert read(plain) == run_text and read(wide) == committed_text
            os.remove(plain)

            # No baseline of the run's class: the whole run goes under the class's name, the
            # other classes' files and the plain file stay as committed.
            v74 = "AMD EPYC 9V74 80-Core Processor"
            xeon = "Intel(R) Xeon(R) Platinum 8573C"
            for cpu, width, options, name, made in (
                (zen5, 64, "", plain, "X~epyc9v45"),
                (epyc, 32, "", z5_plain, "P~epyc7763"),
                (v74, 32, "", plain, "X~epyc9v74"),
                (v74, 64, "", plain, "X~epyc9v74avx512"),
                (zen5, 64, "-XX:MaxVectorSize=32", lone_plain, "N~epyc9v45-256bit"),
                (epyc, 32, "-XX:MaxVectorSize=16", fresh_plain, "W~epyc7763-128bit"),
                (xeon, 64, "", plain, "X~intel-r-xeon-r-platinum-8573c"),
            ):
                made = d + made.replace("~", "Benchmark-jdk25-runner-") + "-results.txt"
                write(name, run_text)
                assert run(["b"], cpu, options, width) == [made], made
                assert read(made) == run_text and not os.path.exists(name), made
                for path in (wide, narrow, z5, fresh, lone):
                    assert read(path) == committed_text, (made, path)
                os.remove(made)

            # A Varka class with a plain committed file only: that file is the laptop's and
            # stays; the run is named for the machine, with and without sections.
            for titles in ([], ["b"]):
                write(varka_plain, run_text)
                run(titles, epyc, "", 32)
                assert read(varka_plain) == committed_text and read(varka) == run_text, titles
                os.remove(varka)
            # Without sections the committed file of this class is rewritten, in its own
            # spelling, and Spark's own file keeps its plain name.
            write(legacy_plain, run_text)
            write(other, run_text)
            assert run([], epyc, "", 32) == []
            assert read(legacy) == run_text and not os.path.exists(legacy_plain)
            assert read(other) == run_text
            git("checkout", "-q", "--", ".")

            # A class with no runner-named file: its own committed file, spliced as before; a
            # file of a placed class that holds none of the titles is put back.
            write(other, run_text)
            write(plain, sec("z", "z\n"))
            run(["b"], epyc, "", 32)
            assert read(other) == spliced and not os.path.exists(plain)
            git("checkout", "-q", "--", ".")
            # The legacy spelling of the runner's name holds the same CPU's files.
            write(legacy_plain, run_text)
            run(["b"], epyc, "", 32)
            assert read(legacy) == spliced and not os.path.exists(legacy_plain)
            git("checkout", "-q", "--", ".")
            # The plain name without a -jdkNN segment (JDK 21) is accepted too.
            write(bare_plain, run_text)
            run(["b"], epyc, "", 32)
            assert read(bare) == spliced and not os.path.exists(bare_plain)
            git("checkout", "-q", "--", ".")

            # A 9V74 run beside a 7763 baseline, and beside a 9V74 file with no vector line,
            # which is no baseline: neither is touched.
            tabled = sec("a", table(v74)) + sec("b", table(v74))
            write(tabled_plain, tabled)
            made = d + "TBenchmark-jdk25-runner-epyc9v74-results.txt"
            assert run(["b"], v74, "", 32) == [made]
            assert read(made) == tabled and read(old_9v74) == tabled
            os.remove(made)
            # A committed file whose tables are of another class is not spliced into.
            write(misnamed_plain, sec("a", table(epyc)) + sec("b", table(epyc)))
            try:
                run(["b"], epyc, "", 32)
                raise AssertionError("expected a refusal for a misnamed file")
            except SystemExit as e:
                assert "UBenchmark-jdk25-runner-epyc7763-results.txt" in str(e), e
            # Without sections the run is kept beside it.
            before = read(misnamed)
            run([], epyc, "", 32)
            beside = misnamed.replace("-results", "-unmatched-results")
            assert read(misnamed) == before and "7763" in read(beside)
            os.remove(beside)
            # The first run of a class takes the class's name, whatever its options.
            made = d + "XBenchmark-jdk25-runner-epyc9v74avx512-results.txt"
            write(plain, run_text)
            run([], v74, "-XX:CompileCommand=inline,x.*::*", 64)
            assert read(made) == run_text
            os.remove(made)
            # A run with other JVM options leaves the baseline, with and without sections; one
            # with the options its provenance records writes over it.
            flag = "-XX:CompileCommand=inline,x.*::*"
            vector = "--add-modules jdk.incubator.vector -XX:MaxVectorSize=32 "
            for titles in ([], ["b"]):
                write(plain, run_text)
                assert bool(run(titles, epyc, flag, 32)) == bool(titles)
                assert read(wide) == committed_text and not os.path.exists(plain), titles
                (made,) = [p for p in os.listdir(d) if "-opts" in p]
                assert read(d + made) == run_text, made
                os.remove(d + made)
            write(sibling(wide), f"inputs: jdk=25 extra-java-options={flag}\n")
            git("add", sibling(wide))
            git("-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-qm", "prov")
            write(plain, run_text)
            run(["b"], epyc, vector + flag, 32)
            assert read(wide) == spliced
            git("checkout", "-q", "--", ".")
            write(plain, run_text)
            run([], epyc, "", 32)
            assert read(wide) == committed_text and [p for p in os.listdir(d) if "-opts" in p]
            git("clean", "-qfd")
            # A run that is a section short, or empty, keeps the committed file.
            part = wide.replace("-results", "-partial-results")
            git("rm", "-q", sibling(wide))
            git("-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-qm", "noprov")
            for titles in ([], ["a"]):
                write(plain, sec("a", "new a\n") if not titles else sec("b", "new b\n"))
                if titles:
                    write(wide, sec("a", table(epyc)) + sec("b", "old b\n"))
                    git(
                        "-c",
                        "user.email=t@example.com",
                        "-c",
                        "user.name=t",
                        "commit",
                        "-qam",
                        "tabled",
                    )
                    write(plain, sec("a", "no table\n"))
                before = read(wide)
                run(titles, epyc, "", 32)
                assert read(wide) == before and os.path.exists(part), titles
                os.remove(part)
            write(plain, "")
            run([], epyc, "", 32)
            assert not os.path.exists(plain) and not os.path.exists(part)
            git("checkout", "-q", "--", ".")
            # A path that does not exist is skipped with a message, not opened.
            try:
                run(["b"], epyc, "", 32, [d + "Missing-jdk25-results.txt"])
                raise AssertionError("expected a run with no splice")
            except SystemExit as e:
                assert "no regenerated file holds the sections" in str(e), e
        finally:
            os.chdir(here)


def main():
    if "--selftest" in sys.argv:
        selftest()
        return
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawTextHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("list")
    p.add_argument("file")
    p = sub.add_parser("splice")
    p.add_argument("old")
    p.add_argument("new")
    p.add_argument("--sections", required=True)
    p.add_argument("--out")
    p = sub.add_parser("place")
    p.add_argument("--cpu", required=True)
    p.add_argument("--width", default="")
    p.add_argument("--java-options", default="")
    p.add_argument("--sections", default="")
    p.add_argument("--whole", help="write here the files that got the whole run")
    p.add_argument("files", nargs="*")
    args = ap.parse_args()
    titles = parse_titles(getattr(args, "sections", ""))
    if args.cmd == "list":
        with open(args.file, encoding="utf-8") as f:
            for title, _ in split_sections(f.read()):
                if title:
                    print(title)
    elif args.cmd == "splice":
        with open(args.old, encoding="utf-8") as f:
            old = f.read()
        with open(args.new, encoding="utf-8") as f:
            new = f.read()
        result = splice(old, new, titles)
        check_classes(
            old, args.old, read_sibling(args.old), new, args.new, read_sibling(args.new), titles
        )
        if args.out:
            with open(args.out, "w", encoding="utf-8") as f:
                f.write(result)
        else:
            sys.stdout.write(result)
    else:
        width = int(args.width) if args.width else None
        whole = place(titles, args.files, args.cpu, width, args.java_options)
        if args.whole:
            with open(args.whole, "w", encoding="utf-8") as f:
                f.write("".join(f"{p}\n" for p in whole))


if __name__ == "__main__":
    main()
