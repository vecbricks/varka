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
"""Name the CPU class of a benchmark result, so that results are compared within one class.

    dev/varka_cpu_class.py slug MODEL [--width BYTES]
    dev/varka_cpu_class.py baseline CLASS --cpu MODEL [--width BYTES] [--java-options=OPTS]
    dev/varka_cpu_class.py --selftest

A class is what a results file's name carries after `-runner-`. `MODEL` is the CPU name as the
machine prints it; `--width` is the JVM's default `MaxVectorSize` in bytes, the one it picks with
no option. The EPYC 9V74 needs the width: GitHub's pool holds that model with AVX-512 (64 bytes)
and without (32), so it is two classes, and without the width it has none. A listed CPU whose JVM
picks another width than its own has a class of its own too (`epyc9v45vec256`). An unlisted CPU
(a Xeon) has a class of its own, made from its name. An empty name or "Unknown processor" has no
class, and `slug` prints nothing and exits 1.

`baseline` prints the results file of benchmark class CLASS that was measured by this machine's
class, relative to the current directory, the repository's root; it prints nothing when there is
none. CLASS may also be a results file's path, whose class it takes.

The self-test also reads the benchmark workflows: none may set a default for `expected-cpu`,
`benchmark.yml` must name its results files through `varka_bench_sections.py place`, no
benchmark's Javadoc or command in the benchmarking skill may pin an AMD EPYC, and the
surface's `require-datapath` defaults to `any`, under the step names `varka_surface_shards.py`
reads.
"""

import argparse
import os
import re
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# A model, as a substring of the machine's CPU name: (the slugs its file names use, the preferred
# first; its default vector width in bytes). The two 9V74 entries are one model at two widths.
CLASSES = {
    "AMD EPYC 7763": (("epyc7763", "7763"), 32),
    "AMD EPYC 9V74": (("epyc9v74", "9v74"), 32),
    "AMD EPYC 9V74 avx512": (("epyc9v74avx512",), 64),
    "AMD EPYC 9V45": (("epyc9v45", "9v45"), 64),
    "Neoverse-N2": (("arm",), 16),
    "AMD Ryzen AI 9 HX PRO 370": (("laptop",), 64),
}
TWO_WIDTHS = "AMD EPYC 9V74"
VECTOR_SIZE = re.compile(r"-XX:MaxVectorSize=(\d+)")


def _listed(model):
    """The CLASSES entries whose model the CPU name contains."""
    low = model.lower()
    return [v for k, v in CLASSES.items() if k.replace(" avx512", "").lower() in low]


def cpu_class(model, width=None):
    """The class of the CPU named `model` whose JVM picks `width` bytes by default, or None."""
    model = (model or "").strip()
    # `n/a` is what the surface driver writes where /proc/cpuinfo names no model.
    if not model or model.lower() in ("unknown processor", "n/a"):
        return None
    found = _listed(model)
    if found:
        if len(found) == 1:
            slugs, default = found[0]
            return slugs[0] if width in (None, default) else f"{slugs[0]}vec{width * 8}"
        return next((slugs[0] for slugs, default in found if default == width), None)
    name = re.split(r" \(|,", model)[0]
    name = re.sub(r"\s+\d+-Core Processor\s*$", "", name)
    return re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-") or None


# The three places a results file or its provenance names a machine.
ON_OS = re.compile(r" on (Linux|Mac OS X|Windows)\b")
CPU_LINE = re.compile(r"^\s*cpu:(.*)$")
VECTOR_LINE = re.compile(r"^\s*vector:\s*MaxVectorSize=(\d+)")
TABLE = re.compile(r"^(.*?):\s+Best Time\(ms\)")
RULE = re.compile(r"^={20,}\s*$")


def _first(pattern, lines):
    return next((m.group(1).strip() for m in map(pattern.match, lines) if m), "")


def _header(text):
    """The lines before the first table's own machine line: a file's header, if it has one."""
    out = []
    for line in text.splitlines():
        line = re.sub(r"^\[info\] ?", "", line)
        if ON_OS.search(line) or TABLE.match(line):
            break
        out.append(line)
    return out


def file_class(text, path, provenance=None):
    """The class of a file as a whole, from its header, its provenance or its name; for a file
    with no table to read it from."""
    probe = "probe:    Best Time(ms)\n"
    return tables("\n".join(_header(text)) + "\n" + probe, path, provenance)[0][2]


def tables(text, path, provenance=None):
    """[(section title, table name, class or None)] in file order.

    A table's machine is read from the first of: the line after its `... on Linux` line, the
    file's `cpu:` header, the provenance, the `-runner-<slug>` of a listed class in the file
    name. The width comes from a `vector:` line, in the file's header or in a provenance that does
    not name another CPU.
    """
    head = _header(text)
    head_cpu, head_width = _first(CPU_LINE, head), _first(VECTOR_LINE, head)
    prov = (provenance or "").splitlines()
    prov_cpu, prov_width = _first(CPU_LINE, prov), _first(VECTOR_LINE, prov)
    named = None
    for model, (slugs, _) in CLASSES.items():
        if TWO_WIDTHS not in model:
            for slug in slugs:
                if re.search(rf"-runner-{slug}(?=[-.])", os.path.basename(path)):
                    named = slugs[0]

    def classify(line_cpu):
        for cpu in (line_cpu, head_cpu, prov_cpu):
            if cpu and cpu.lower() != "unknown processor":
                width = head_width
                if not width and (not prov_cpu or _listed(prov_cpu) == _listed(cpu)):
                    width = prov_width
                return cpu_class(cpu, int(width) if width else None)
        return named

    lines = [re.sub(r"^\[info\] ?", "", line) for line in text.splitlines()]
    out, section, machine, i = [], "", "", 0
    while i < len(lines):
        line = lines[i]
        if (
            RULE.match(line)
            and i + 2 < len(lines)
            and not RULE.match(lines[i + 1])
            and RULE.match(lines[i + 2])
        ):
            section, machine = lines[i + 1].strip(), ""
            i += 3
            continue
        if ON_OS.search(line) and i + 1 < len(lines):
            machine = lines[i + 1].strip()
            i += 2
            continue
        m = TABLE.match(line)
        if m:
            out.append((section, m.group(1).strip(), classify(machine)))
            machine = ""
        i += 1
    return out


def section_classes(text, path, provenance=None):
    """{section title: the set of its tables' classes}; a section with no table has no entry."""
    out = {}
    for section, _, cls in tables(text, path, provenance):
        out.setdefault(section, set()).add(cls)
    return out


def width_suffixes(width, default):
    """The file-name suffixes a run at `width` bytes may have, the preferred first; [] when no
    file is kept at that width. A run at the host's default width is unsuffixed (and on a
    128-bit-only host also `-128bit`, which some committed files use)."""
    if width == default:
        return [""] + (["-128bit"] if width == 16 else [])
    if width == 16:
        return ["-128bit"]
    return ["-256bit"] if width == 32 and default > 32 else []


def file_names(stem, cls, java_options=""):
    """The names the results file of a run of class `cls` may have, the preferred first. `stem`
    is the plain file's name without `-results.txt`. [] when the run's vector width is not known
    or no file of a listed class is kept at it."""
    options = java_options or ""
    sizes = VECTOR_SIZE.findall(options)
    if not sizes and "UseAVX" in options:
        return []
    entry = next((v for v in CLASSES.values() if v[0][0] == cls), None)
    if entry is None:
        # An unlisted CPU: its default width is not known, so the suffix is the option alone.
        suffixes = [f"-{int(sizes[-1]) * 8}bit"] if sizes else [""]
        slugs = (cls,)
    else:
        slugs, default = entry
        suffixes = width_suffixes(int(sizes[-1]) if sizes else default, default)
    return [f"{stem}-runner-{slug}{w}-results.txt" for slug in slugs for w in suffixes]


def _measured_by(path, cls):
    """Whether the results file at `path` was measured by the class `cls` alone. A file of
    another class, such as a 9V74 one with no `vector:` line, is not; one with no table is taken
    at its name's word."""
    with open(path, encoding="utf-8") as f:
        text = f.read()
    provenance = None
    prov = re.sub(r"-results\.txt$", "-provenance.txt", path)
    if prov != path and os.path.isfile(prov):
        with open(prov, encoding="utf-8") as f:
            provenance = f.read()
    found = {c for _, _, c in tables(text, path, provenance)}
    return not found or found == {cls}


def baseline_file(name, cpu, width=None, java_options=""):
    """The committed results file of benchmark class `name` measured by the class of `cpu`,
    relative to the current directory, or None. `name` may be a results file's path: that file,
    when the class of `cpu` measured it, and else the class's own file of its benchmark. A name
    with no results file at all is an error, so that a typo is not read as a missing baseline."""
    klass = re.sub(r"-jdk\d+.*$|-results\.txt$", "", os.path.basename(name or ""))
    folders = [f"{module}/benchmarks" for module in ("sql/catalyst", "sql/core")]
    known = [
        folder
        for folder in folders
        if klass
        and os.path.isdir(folder)
        and any(re.match(rf"{re.escape(klass)}-.*results\.txt$", n) for n in os.listdir(folder))
    ]
    if not known:
        raise SystemExit(f"no results file of a benchmark named {name!r}")
    cls = cpu_class(cpu, width)
    if cls is None:
        return None
    if os.path.isfile(name) and _measured_by(name, cls):
        return name
    for folder in known:
        for path in file_names(f"{folder}/{klass}-jdk25", cls, java_options):
            if os.path.isfile(path) and _measured_by(path, cls):
                return path
    return None


# The workflows that take `expected-cpu`, and the one that names its files through `place`.
PINNED_INPUT = (
    "benchmark.yml",
    "varka-accelerator-benchmark.yml",
    "varka-surface-benchmark.yml",
)
EXPECTED_CPU = re.compile(r"^      expected-cpu:\n((?:        .*\n)+)", re.MULTILINE)


def check_workflows(texts):
    """The findings on {file name: text} of the benchmark workflows: a default pin, or
    `benchmark.yml` not naming its results files by the machine."""
    findings = []
    for name in PINNED_INPUT:
        block = EXPECTED_CPU.search(texts[name])
        if not block:
            findings.append(f"{name}: no expected-cpu input found")
            continue
        default = re.search(r"^        default:(.*)$", block.group(1), re.MULTILINE)
        if not default or default.group(1).strip() not in ("''", '""'):
            findings.append(f"{name}: expected-cpu must have a blank default")
    if not re.search(r"^[^#\n]*varka_bench_sections\.py\"? place\b", texts["benchmark.yml"], re.M):
        findings.append("benchmark.yml: no `varka_bench_sections.py place` call")
    # What `place` refuses must still be packed and uploaded.
    for needed in ("|| PLACED=$?", 'exit "$PLACED"', "if: ${{ !cancelled() }}"):
        if needed not in texts["benchmark.yml"]:
            findings.append(f"benchmark.yml: a refused `place` would lose the output: no {needed}")
    surface = texts["varka-surface-benchmark.yml"]
    datapath = re.search(r"^      require-datapath:\n((?:        .*\n)+)", surface, re.MULTILINE)
    if not datapath or "        default: 'any'\n" not in datapath.group(1):
        findings.append("varka-surface-benchmark.yml: require-datapath must default to 'any'")
    from varka_surface_shards import GATE_STEP, RUN_STEP

    for step in (GATE_STEP, RUN_STEP):
        if f"name: {step}\n" not in surface:
            findings.append(f"varka-surface-benchmark.yml: no step named {step!r}")
    return findings


# `expected-cpu` given an AMD EPYC, however it is quoted.
PINNED_EPYC = re.compile(r"""expected-cpu(?:=|[ \t]+)[\\"']*AMD EPYC""")
# Where a dispatch is written for a reader to copy.
SKILL = "sql/varka/skills/benchmarking.md"


def check_commands(texts):
    """The findings on {path: text}: a command that pins a run to one EPYC. A benchmark is run on
    whatever CPU it draws; a model is named only to compare with a number stored from it."""
    return [
        f"{path}:{number}: pins an AMD EPYC"
        for path, text in sorted(texts.items())
        for number, line in enumerate(text.splitlines(), 1)
        if PINNED_EPYC.search(line)
    ]


def command_texts():
    """The benchmarking skill and every file with a Benchmark name under sql/, by path."""
    paths = [SKILL]
    for folder, _d, names in os.walk(os.path.join(ROOT, "sql")):
        paths += [
            os.path.relpath(os.path.join(folder, n), ROOT)
            for n in names
            if n.endswith(("Benchmark.java", "Benchmark.scala"))
        ]
    out = {}
    for path in paths:
        with open(os.path.join(ROOT, path), encoding="utf-8") as f:
            out[path] = f.read()
    return out


def read_workflows():
    out = {}
    for name in PINNED_INPUT:
        with open(os.path.join(ROOT, ".github/workflows", name), encoding="utf-8") as f:
            out[name] = f.read()
    return out


def selftest():
    z3, z5 = "AMD EPYC 7763 64-Core Processor", "AMD EPYC 9V45 96-Core Processor"
    v74 = "AMD EPYC 9V74 80-Core Processor"
    assert cpu_class(z3) == "epyc7763" and cpu_class(z5) == "epyc9v45"
    # The same model is two classes, by the default width; without it, neither.
    assert cpu_class(v74, 32) == "epyc9v74" and cpu_class(v74, 64) == "epyc9v74avx512"
    assert cpu_class(v74) is None and cpu_class(v74, 16) is None
    # A listed CPU whose JVM picks another width than its own is not that CPU's class.
    assert cpu_class(z5, 64) == "epyc9v45" and cpu_class(z5, 32) == "epyc9v45vec256"
    assert cpu_class("Neoverse-N2") == "arm"
    assert cpu_class("AMD Ryzen AI 9 HX PRO 370 w/ Radeon 890M") == "laptop"
    assert cpu_class("") is None and cpu_class("Unknown processor") is None
    assert cpu_class("n/a") is None
    # An unlisted CPU keeps a class of its own; a comment and a core count go.
    xeon = "intel-r-xeon-r-platinum-8573c"
    assert cpu_class("Intel(R) Xeon(R) Platinum 8573C", 64) == xeon
    assert cpu_class("Intel(R) Xeon(R) Platinum 8573C (rev 2), 24 hardware threads") == xeon
    assert cpu_class("AMD EPYC 9B14 16-Core Processor") == "amd-epyc-9b14"

    def table(cpu, name="t"):
        return (
            f"OpenJDK 64-Bit Server VM 25 on Linux 6.17\n{cpu}\n"
            f"{name}:    Best Time(ms)   Avg Time(ms)\nrow\n"
        )

    def classes(text, path="X-results.txt", provenance=None):
        return [c for _, _, c in tables(text, path, provenance)]

    assert classes(table(z3) + table(z5)) == ["epyc7763", "epyc9v45"]
    # No CPU line: the file's header, then the provenance, then the name.
    bare = table("Unknown processor")
    assert classes("  cpu:   " + z5 + "\n\n" + bare) == ["epyc9v45"]
    assert classes(bare, provenance=f"cpu:         {z3}\n") == ["epyc7763"]
    assert classes(bare, "X-runner-arm-128bit-results.txt", "cpu:         \n") == ["arm"]
    assert classes(bare, "X-runner-arm-774e-results.txt") == ["arm"]
    assert classes(bare, "X-runner-epyc7763-results.txt") == ["epyc7763"]
    assert classes(bare) == [None]
    # A 9V74 needs the vector line; its name alone says nothing.
    assert classes(table(v74), "X-runner-9v74-results.txt") == [None]
    wide = "vector:      MaxVectorSize=64 UseAVX=3 (the JVM's defaults)\n"
    assert classes(table(v74), provenance=f"cpu: {v74}\n{wide}") == ["epyc9v74avx512"]
    assert classes(wide.replace("64", "32") + table(v74)) == ["epyc9v74"]
    # Another run's provenance does not give a 9V74 table its width.
    assert classes(table(v74), provenance=f"cpu: {z3}\n{wide}") == [None]
    narrow = f"cpu: {z5}\n{wide.replace('64', '32')}"
    assert classes(table(z5), provenance=narrow) == ["epyc9v45vec256"]
    assert file_class("prose\n", "X-runner-epyc7763-results.txt") == "epyc7763"
    assert file_class("prose\n", "X-results.txt", f"cpu: {z5}\n") == "epyc9v45"
    assert file_class("prose\n", "X-results.txt") is None
    # Sections carry their own tables' classes.
    rule = "=" * 40 + "\n"
    two = f"{rule}a\n{rule}{table(z3)}{rule}b\n{rule}{table(z5)}{rule}c\n{rule}prose\n"
    assert section_classes(two, "X") == {"a": {"epyc7763"}, "b": {"epyc9v45"}}

    stem = "d/X-jdk25"
    assert file_names(stem, "epyc7763")[:2] == [
        f"{stem}-runner-epyc7763-results.txt",
        f"{stem}-runner-7763-results.txt",
    ]
    assert file_names(stem, "epyc9v45", "-XX:MaxVectorSize=32")[0].endswith(
        "9v45-256bit-results.txt"
    )
    assert file_names(stem, "arm") == [
        f"{stem}-runner-arm-results.txt",
        f"{stem}-runner-arm-128bit-results.txt",
    ]
    assert file_names(stem, "epyc7763", "-XX:MaxVectorSize=64") == []
    assert file_names(stem, "epyc7763", "-XX:UseAVX=0") == []
    assert file_names(stem, "epyc9v74avx512") == [f"{stem}-runner-epyc9v74avx512-results.txt"]
    assert file_names(stem, xeon) == [f"{stem}-runner-{xeon}-results.txt"]
    assert file_names(stem, xeon, "-XX:MaxVectorSize=16") == [
        f"{stem}-runner-{xeon}-128bit-results.txt"
    ]

    workflows = read_workflows()
    assert check_workflows(workflows) == [], check_workflows(workflows)
    for name in PINNED_INPUT:
        pinned = dict(workflows)
        block = EXPECTED_CPU.search(pinned[name])
        changed = block.group(0).replace("default: ''", "default: 'AMD EPYC 7763'")
        pinned[name] = pinned[name].replace(block.group(0), changed)
        assert pinned[name] != workflows[name] and check_workflows(pinned), name
    unplaced = dict(
        workflows, **{"benchmark.yml": workflows["benchmark.yml"].replace(" place ", " x ")}
    )
    assert check_workflows(unplaced)
    lossy = workflows["benchmark.yml"].replace("|| PLACED=$?", "")
    assert check_workflows(dict(workflows, **{"benchmark.yml": lossy}))
    surface = workflows["varka-surface-benchmark.yml"]
    for old, new in (("default: 'any'", "default: '512'"), ("name: Run the surface", "name: x")):
        assert old in surface
        changed = dict(workflows, **{"varka-surface-benchmark.yml": surface.replace(old, new)})
        assert check_workflows(changed), old
    baseline_cases()
    commands = command_texts()
    assert len(commands) > 1 and check_commands(commands) == [], check_commands(commands)
    for pin in ('="AMD EPYC 7763"', "='AMD EPYC 9V45'", "=AMD EPYC 9V74", ' "AMD EPYC 7763"'):
        for quote in ("", '"'):
            line = f"-f {quote}expected-cpu{pin}"
            assert check_commands({"x": "one\n" + line}) == ["x:2: pins an AMD EPYC"], line
    assert check_commands({"x": 'the `expected-cpu` input; expected-cpu="Neoverse-N2"'}) == []
    print("varka_cpu_class: selftest passed")


def baseline_cases():
    """`baseline_file` in a scratch tree."""
    z3, v74 = "AMD EPYC 7763 64-Core Processor", "AMD EPYC 9V74 80-Core Processor"
    table = "OpenJDK 25 on Linux 6.17\n{}\nt:    Best Time(ms)\nrow\n"
    here = os.getcwd()
    with tempfile.TemporaryDirectory() as tmp:
        os.chdir(tmp)
        try:
            bench = "sql/catalyst/benchmarks"
            os.makedirs(bench)
            for name, cpu in (("X-jdk25-runner-7763", z3), ("X-jdk25-runner-9v74", v74)):
                with open(f"{bench}/{name}-results.txt", "w", encoding="utf-8") as f:
                    f.write(table.format(cpu))
            old = f"{bench}/X-jdk25-runner-7763-results.txt"
            assert baseline_file("X", z3, 32) == old
            # A path names its class, whatever CPU's file it is.
            assert baseline_file(f"{bench}/X-jdk25-runner-epyc9v45-results.txt", z3) == old
            assert baseline_file("X", "AMD EPYC 9V45") is None
            # A named file of this class is read itself, not the class's plain one.
            with open(f"{bench}/X-jdk25-runner-epyc7763-2-results.txt", "w") as f:
                f.write(table.format(z3))
            named = f"{bench}/X-jdk25-runner-epyc7763-2-results.txt"
            assert baseline_file(named, z3, 32) == named
            for typo in ("Y", ""):
                try:
                    baseline_file(typo, z3)
                    raise AssertionError(f"{typo!r} was read as a benchmark with no baseline")
                except SystemExit as e:
                    assert "no results file" in str(e), e
            # The 9V74 file has no `vector:` line, so it is no baseline.
            assert baseline_file("X", v74, 32) is None
            with open(f"{bench}/X-jdk25-runner-9v74-provenance.txt", "w", encoding="utf-8") as f:
                f.write(f"cpu: {v74}\nvector: MaxVectorSize=32 UseAVX=2\n")
            assert baseline_file("X", v74, 32) == f"{bench}/X-jdk25-runner-9v74-results.txt"
        finally:
            os.chdir(here)


def main():
    if "--selftest" in sys.argv:
        selftest()
        return
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawTextHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("slug")
    p.add_argument("model")
    p.add_argument("--width", type=int)
    p = sub.add_parser("baseline")
    p.add_argument("name")
    p.add_argument("--cpu", required=True)
    p.add_argument("--width", type=int)
    p.add_argument("--java-options", default="")
    args = ap.parse_args()
    if args.cmd == "baseline":
        found = baseline_file(args.name, args.cpu, args.width, args.java_options)
        if found:
            print(found)
        return
    cls = cpu_class(args.model, args.width)
    if cls is None:
        sys.exit(1)
    print(cls)


if __name__ == "__main__":
    main()
