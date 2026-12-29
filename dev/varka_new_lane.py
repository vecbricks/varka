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
"""Has every lane been wired at the sites no compiler checks, and is every switch over a lane
listed? (VARKA-474 2.3, VARKA-803 3.2.)

  dev/varka_new_lane.py --check            # every lane
  dev/varka_new_lane.py --check BYTE SHORT # these lanes

A new lane touches its `LaneType` member, one `Lane` entry, one `VarkaLaneArrow` entry, its IR
leaves and emitter arms, and its tests. The members, entries and arms are exhaustive switches, so
the compiler lists every one a new lane misses. The sites below are not: each compiles without the
lane and ignores it silently, so this script walks them. Per lane: the compiler's admission (the
registry puts a Spark type on it), the template warm-up's load of the lane's vector class, a fuzz
grammar leaf and a benchmark. Per Spark type on the lane: a coverage column and a census entry
fused today, so a new type on an existing lane - `TIMESTAMP_NTZ` on the long lane - is checked too,
though the lane's own sites are already wired. The catalyst suites read their columns from
`coverage.json`, which the coverage column is written to, so it is one site. It prints each site
with no case, with the file and what the site does. It cannot prove a case is right; it proves the
site was looked at. A type starts here at the registry: until it is on a lane, nothing knows of it.

The lanes are read from the code, not listed here: the `LaneType` members from `VarkaVectorIR`,
each lane's Vector API class from `Lane`, and the Spark types on each lane, with their census
names, from the type registry's committed table, `sql/varka/types.tsv` (`VarkaTypes`, the
compiler's admission).

The fuzz grammar site is read from the fuzzer's descriptor, `sql/varka/fuzz/types.tsv` (written by
`VarkaFuzzTypesSuite`, VARKA-352): a lane is wired once a type of it is `present` there, and is owed
to the row the descriptor names while its types are `owed`.

It also reads the main Java of `codegen` and of `sql/core`'s `execution` for every `switch` whose
labels are lanes. A fact about a lane belongs to `LaneType` or `Lane` (VARKA-803), so a switch
outside `Lane.java` is a decision of one family and is counted by file in LANE_SWITCHES: a count
that differs fails, and so does a lane switch with a `default` arm, in `Lane.java` too, since it
would give a new lane an answer without a word from the compiler; an unguarded `LaneType` or `Lane`
type pattern is such an arm. A switch over another enum may share the lanes' names: it is left out
when the file names no lane, when the selector shows the other type, or by a line in NOT_LANE. The
scan reads no `if` chain and no copied constant; review does. Its planted cases run first on every
`--check`.

Sites keyed by IR node kind rather than by lane - the cost model's feature names, the census
catalog of operators, the reference evaluator and the fuzz grammar's per-kind switches - need no
arm for a lane, or are exhaustive switches the compiler already checks, and are not walked. A
gap a later row owns is listed in OWED with that row and printed as owed, not as missing; the
exit status counts only omissions no row owns.
"""

import argparse
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CODEGEN = "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen"
CODEGEN_SCALA_TEST = "sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen"
IR = f"{CODEGEN}/varka/VarkaVectorIR.java"
LANE = f"{CODEGEN}/varka/Lane.java"
REGISTRY = f"{CODEGEN}/varka/VarkaTypes.java"
WARMUP = f"{CODEGEN}/varka/VarkaVectorTemplateWarmup.java"
FUZZ_TYPES = "sql/varka/fuzz/types.tsv"
COVERAGE_SUITE = f"{CODEGEN_SCALA_TEST}/varka/VarkaCoverageSuite.scala"
CENSUS = "sql/varka/plans/m9/census.tsv"
TYPES = "sql/varka/types.tsv"
BENCHMARKS = [
    "sql/catalyst/src/test/java/org/apache/spark/sql",
    "sql/core/src/test/java/org/apache/spark/sql",
]

LANE_HOME = f"{CODEGEN}/varka/Lane.java"
SCANNED = [CODEGEN, "sql/core/src/main/java/org/apache/spark/sql/execution"]

# The switches over a lane outside `Lane.java`, by file: each a fact's home in `LaneType`, or a
# decision one family makes for itself, which asks a new lane for an arm.
LANE_SWITCHES = {
    # LaneType's own facts: floatingBits, floatingValue, integralTwin.
    "VarkaVectorIR.java": 3,
    # GuardedRange.bitsOf and valueOf: a guard's bound to bits and back, `float` checked.
    "VarkaConversionNodes.java": 2,
    # integralDigits (a type's forType precision) and valueDigits (a lane value's digits).
    "VarkaDecimalCastCompiler.java": 2,
    # bitGet's operand compiler, and bitsSlot's literal table for a lane's bits.
    "VarkaNodeCompiler.java": 2,
    # digits: the largest k of 10^k.
    "VarkaRoundingCompiler.java": 1,
    # scaledHalfUp: how an interval's floating factor is read.
    "VarkaIntervalCompiler.java": 1,
    # analyze: which nodes a kernel driven at a lane admits.
    "Analysis.java": 1,
    # longNarrowRole: the long lane's role for a narrowing.
    "VarkaKernelPlan.java": 1,
    # sparkValue: the Java box of Spark's value, the registry's own fact.
    "VarkaTypes.java": 1,
}

# (file, member) -> why its switch, whose labels read as lane names, is over another enum: for one
# whose selector does not show the type.
NOT_LANE = {}

# (site, lane) -> the row that owns the gap.
OWED = {}


def read(path):
    with open(os.path.join(ROOT, path), encoding="utf-8") as f:
        return f.read()


def lane_types():
    """The LaneType members, in declaration order."""
    # The members up to the first `;`, each a bare name or a name with constructor arguments
    # (`INT(Kind.INTEGRAL, 32)`): the names are what stands at the start of each.
    m = re.search(r"enum LaneType\s*\{([^;]*);", read(IR))
    if not m:
        sys.exit(f"{IR}: no `enum LaneType` member list found")
    names = re.findall(r"(?:^|,)\s*([A-Z_][A-Z0-9_]*)\s*(?:\(|,|$)", m.group(1))
    if not names:
        sys.exit(f"{IR}: no `enum LaneType` member list found")
    return names


def vector_classes():
    """Each lane's Vector API class, from Lane's constants."""
    pairs = re.findall(
        r'\b[A-Z]+\(VarkaVectorIR\.LaneType\.([A-Z_]+),\s*"jdk\.incubator\.vector\.(\w+)"',
        read(LANE),
    )
    return dict(pairs)


def spark_types():
    """Each lane's Spark types: the type registry's entries read on a lane, from its committed
    table (`sql/varka/types.tsv`, written by `VarkaTypesSuite` from `VarkaTypes`). A decimal is
    read on its lane in bands of precision (`by_precision`), and is checked there like the rest."""
    out = {}
    for row in tsv_rows(TYPES):
        if row["admission"] in ("on_lane", "by_precision"):
            out.setdefault(row["lane"], []).extend(row["spark"].split(","))
    return out


def tsv_rows(path):
    """A committed table's rows, a dict per line by its header: the registry's
    (`sql/varka/types.tsv`) or the fuzz descriptor's (`sql/varka/fuzz/types.tsv`)."""
    lines = [line for line in read(path).splitlines() if line and not line.startswith("#")]
    header = lines[0].split("\t")
    return [dict(zip(header, line.split("\t"))) for line in lines[1:]]


def grammar_leaf_lanes():
    """The lanes the IR fuzzer draws a column leaf of, and for each other lane the rows its types'
    leaves are owed by. A lane is wired when some type of it has a `present` IR site."""
    drawn, owed = set(), {}
    for row in tsv_rows(FUZZ_TYPES):
        if row["lane"] == "-":
            continue
        if row["ir"] == "present":
            drawn.add(row["lane"])
        elif row["ir"].startswith("owed:"):
            owed.setdefault(row["lane"], set()).add(row["ir"][len("owed:") :])
    return drawn, {lane: rows for lane, rows in owed.items() if lane not in drawn}


def column_types(path):
    """The Spark types a Scala suite declares a column of."""
    return set(re.findall(r'AttributeReference\("[^"]+",\s*(\w+)', read(path)))


def census_fused():
    names = set()
    lines = read(CENSUS).splitlines()
    col = lines[0].split("\t").index("fused_today")
    for line in lines[1:]:
        cells = line.split("\t")
        if len(cells) > col and cells[col]:
            names.update(cells[col].split(","))
    return names


def benchmark_sources():
    """Every Varka*Benchmark.java under a module's test sources, at any depth, but the spikes.

    A spike (`Varka*SpikeBenchmark.java`) times hand-written loops that price a design before
    the emitter is touched; a vector class it reads for its own arithmetic (577's spike divides
    in `DoubleVector`) says nothing of a lane's kernels being benchmarked, so it wires no site."""
    out = []
    for d in BENCHMARKS:
        for dirpath, _, files in os.walk(os.path.join(ROOT, d)):
            for f in sorted(files):
                spike = f.endswith("SpikeBenchmark.java")
                if f.startswith("Varka") and f.endswith("Benchmark.java") and not spike:
                    path = os.path.relpath(os.path.join(dirpath, f), ROOT)
                    out.append((path, read(path)))
    return out


# Comments, text blocks, strings and character literals, which may hold a brace or a `switch`.
NOT_CODE = re.compile(
    r"//[^\n]*|/\*.*?\*/"  # a line comment, a block comment
    r'|"""(?:\\.|[^\\])*?"""'  # a text block
    r'|"(?:\\.|[^"\\\n])*"'  # a string
    r"|'(?:\\.|[^'\\\n])+'",  # a character
    re.S,
)


def closing(text, start, open_char, close_char):
    """The index after the bracket that closes the one before `start`."""
    depth = 1
    i = start
    while depth and i < len(text):
        depth += {open_char: 1, close_char: -1}.get(text[i], 0)
        i += 1
    return i


# A file that switches over a lane names one of these: the type, or an accessor that returns it.
NAMES_A_LANE = re.compile(r"\b(?:LaneType|Lane)\b|\blane(?:Type)?\s*\(")
# A `LaneType` or `Lane` type pattern, and whether it has a guard.
LANE_PATTERN = re.compile(r"(?:\w+\.)*(?:LaneType|Lane)\s+\w+(\s+when\b.*)?", re.S)
# Calls whose answer is another enum: a type id, a Parquet type name, a kind.
OTHER_CALL = re.compile(r"(?:^|\.)(?:typeId|getPrimitiveTypeName|kind)\(\)$")
# A method, constructor or record header up to its brace, one level of parentheses inside.
HEADER = re.compile(r"\b(\w+)\s*\((?:[^;{}()]|\([^()]*\))*\)\s*(?:throws\s+[\w.,\s]+)?\{")


def enclosing(code, pos, header):
    """The name of the innermost block opened by `header` that holds `pos`, or None."""
    name = None
    for m in header.finditer(code, 0, pos):
        keyword = m.group(1) in ("if", "for", "while", "switch", "catch", "synchronized")
        if not keyword and closing(code, m.end(), "{", "}") > pos:
            name = m.group(1)
    return name


def another_enum(code, pos, selector):
    """Whether the selector of the switch at `pos` shows that it is not over a lane."""
    if OTHER_CALL.search(selector):
        return True
    if selector == "this":
        owner = enclosing(code, pos, re.compile(r"\benum\s+(\w+)[^{};]*\{"))
        return owner not in (None, "LaneType", "Lane")
    name = re.fullmatch(r"(?:this\.)?(\w+)", selector)
    if not name:
        return False
    declared = re.compile(rf"\b([A-Z]\w*|var)\s+{name.group(1)}\s*(?=[=;,):]|->)")
    types = declared.findall(code, 0, pos)
    return bool(types) and types[-1] not in ("var", "LaneType", "Lane")


def lane_switches(source, lanes):
    """(line, has a default arm, member) of each switch in `source` over a lane: its labels are
    lane names, bare or qualified by `LaneType` or `Lane`, or type patterns of those, beside
    `null` and `default`. So a switch over type ids that names a type no lane has is not one."""
    code = NOT_CODE.sub(lambda m: re.sub(r"[^\n]", " ", m.group(0)), source)
    if not NAMES_A_LANE.search(code):
        return []
    label = re.compile(rf"(?:(?:\w+\.)*(?:LaneType|Lane)\.)?(?:{'|'.join(lanes)})")
    out = []
    for m in re.finditer(r"\bswitch\s*\(", code):
        i = closing(code, m.end(), "(", ")")
        brace = re.compile(r"\s*\{").match(code, i)
        if not brace or another_enum(code, m.start(), code[m.end() : i - 1].strip()):
            continue
        body = code[brace.end() : closing(code, brace.end(), "{", "}") - 1]
        # The switch's own arms: what is nested in braces is blanked.
        top, depth = [], 0
        for c in body:
            depth -= c == "}"
            top.append(c if depth == 0 or c == "\n" else " ")
            depth += c == "{"
        top = "".join(top)
        labels, patterns = [], 0
        default = bool(re.search(r"\bdefault\b\s*(?:->|:)", top))
        for case in re.finditer(r"\bcase\b(.*?)(?:->|(?<!:):(?!:))", top, re.S):
            # A pattern is read whole, since its guard may hold commas.
            pattern = LANE_PATTERN.fullmatch(case.group(1).strip())
            if pattern:
                patterns += 1
                default = default or not pattern.group(1)
                continue
            for one in case.group(1).split(","):
                one = one.strip()
                if one == "default":
                    default = True
                elif one != "null":
                    labels.append(one)
        if (labels or patterns) and all(label.fullmatch(one) for one in labels):
            line = code.count("\n", 0, m.start()) + 1
            out.append((line, default, enclosing(code, m.start(), HEADER)))
    return out


def switch_findings(sources, lanes, expected, not_lane):
    """The findings over `sources`, a {path: text} of the scanned files, against `expected` and
    the exemptions `not_lane`."""
    findings, counts, where, exempted = [], {}, {}, set()
    for path, source in sources.items():
        name = os.path.basename(path)
        for line, default, member in lane_switches(source, lanes):
            if (name, member) in not_lane:
                exempted.add((name, member))
                continue
            if default:
                findings.append(
                    f"{path}:{line}: a switch over a lane has a `default` arm: name every lane "
                    f"(over another enum? add ({name!r}, {member!r}) to NOT_LANE)"
                )
            if path != LANE_HOME:
                counts[name] = counts.get(name, 0) + 1
                where.setdefault(name, []).append(f"{path}:{line} in {member}")
    for key in sorted(set(not_lane) - exempted, key=str):
        findings.append(f"stale NOT_LANE entry: {key} has no such switch; remove its line")
    for name in sorted(set(counts) | set(expected)):
        have, want = counts.get(name, 0), expected.get(name, 0)
        if have != want:
            at = ", ".join(where.get(name, [])) or "none found"
            findings.append(
                f"{name}: {have} switches over a lane, LANE_SWITCHES lists {want} ({at}): a fact "
                "of a lane belongs to LaneType or Lane; a family's own decision is listed there, "
                "and a switch over another enum in NOT_LANE"
            )
    return findings


# A planted source for each way the scan has to fail or pass: (what, the text, the findings).
PLANTS = [
    ("a new switch", "int f(LaneType l) { return switch (l) { case INT -> 1; }; }", 1),
    (
        "a default arm",
        "void f(Lane l) { switch (l) { case Lane.LONG: g(); break; default: h(); } }",
        2,
    ),
    (
        "a guarded pattern beside a lane name",
        "int f(LaneType l) { return switch (l) { case INT -> 1;"
        " case LaneType t when g(t, 0) -> 2; default -> 3; }; }",
        2,
    ),
    (
        "an unguarded pattern, which is a default arm",
        "int f(LaneType l) { return switch (l) { case INT -> 1;"
        " case VarkaVectorIR.LaneType t -> 2; }; }",
        2,
    ),
    (
        "null beside a lane name and patterns",
        "int f(Lane l) { return switch (l) { case null, LONG -> 1;"
        " case Lane t when t.isNarrow() -> 2; case Lane t -> 3; }; }",
        2,
    ),
    (
        "guarded patterns alone",
        "int f(LaneType l) { return switch (l) { case LaneType t when t.isNarrow() -> 1;"
        " case LaneType t when !t.isNarrow() -> 2; }; }",
        1,
    ),
    ("a switch over VarkaTypeId", "switch (id) { case DATE, INT -> 1; default -> 2; }", 0),
    (
        "a type id's primitive labels",
        "void f(LaneType l, VarkaTypeId id) {"
        " switch (id) { case FLOAT, DOUBLE -> g(); default -> h(); } }",
        0,
    ),
    (
        "another enum's own switch",
        "enum ScaleOut { DOUBLE; LaneType f() {"
        " return switch (this) { case DOUBLE -> null; default -> null; }; } }",
        0,
    ),
    (
        "a Parquet type name in a file that names a lane",
        "void f(LaneType l) { switch (c.getPrimitiveTypeName())"
        " { case FLOAT, DOUBLE -> g(); default -> h(); } }",
        0,
    ),
    (
        "a file that names no lane",
        "void f() { switch (read()) { case FLOAT, DOUBLE -> g(); default -> h(); } }",
        0,
    ),
    (
        "a switch in a comment, a string and a nest",
        '// switch (l) { case INT -> 1; }\nString s = "switch (l) {";\n'
        "switch (node) { case Ref r -> { switch (r.lane()) { case BYTE -> {} } } }",
        1,
    ),
]

# The same for an exemption: (what, the text, the findings), with `digits` of the file exempted.
EXEMPT_PLANTS = [
    (
        "an exempted member",
        "int digits(LaneType l) { return switch (o.out()) { case DOUBLE -> 1; default -> 2; }; }",
        0,
    ),
    ("a stale exemption", "int digits(LaneType l) { return 0; }", 1),
]


def plant_failures(lanes):
    """The planted cases the scan gets wrong: each is one file that lists no switch."""
    out = []
    exempt = {("Planted.java", "digits"): "planted"}
    cases = [(plant, {}) for plant in PLANTS] + [(plant, exempt) for plant in EXEMPT_PLANTS]
    for (what, source, want), not_lane in cases:
        got = switch_findings({"Planted.java": source}, lanes, {}, not_lane)
        if len(got) != want:
            out.append(f"self-test: {what}: {len(got)} findings, not {want}: {got}")
    return out


def check_switches():
    """Prints the switch scan's findings and returns how many."""
    lanes = lane_types()
    sources = {}
    for top in SCANNED:
        for dirpath, _, files in os.walk(os.path.join(ROOT, top)):
            for f in sorted(files):
                if f.endswith(".java"):
                    path = os.path.relpath(os.path.join(dirpath, f), ROOT)
                    sources[path] = read(path)
    findings = plant_failures(lanes) + switch_findings(sources, lanes, LANE_SWITCHES, NOT_LANE)
    for finding in findings:
        print(finding)
    if not findings:
        print(f"lane switches: no site is missing ({sum(LANE_SWITCHES.values())} listed)")
    return len(findings)


def report(label, gaps, checked, owed_keys):
    """Prints one lane's or type's gaps; returns how many no row owns, stale OWED lines too."""
    missing = 0
    names = {name for name, _, _ in gaps}
    for site, key in OWED:
        if key == owed_keys and site not in names:
            print(f"{label}: stale OWED entry: the {site} site is wired; remove its line")
            missing += 1
    if not gaps:
        print(f"{label}: no site is missing ({checked} checked)")
        return missing
    for name, path, what in gaps:
        owner = OWED.get((name, owed_keys))
        if owner:
            print(f"{label}: owed by {owner}: {name} ({path}): {what}")
        else:
            print(f"{label}: missing: {name} ({path}): {what}")
            missing += 1
    return missing


def check(lanes_wanted):
    members = lane_types()
    vectors = vector_classes()
    types = spark_types()
    missing = 0
    for lane in members:
        if lane not in vectors:
            print(f"{LANE}: no Lane constant names LaneType.{lane}")
            missing += 1
    census_name = {}
    for row in tsv_rows(TYPES):
        for t in row["spark"].split(","):
            census_name[t] = row["census"]
    for lane, names in types.items():
        for t in names:
            if census_name.get(t, "-") == "-":
                print(f"{TYPES}: {t} is on {lane} and has no census name")
                missing += 1

    leaves, leaf_owed = grammar_leaf_lanes()
    for lane, rows in leaf_owed.items():
        owner = f"row {', '.join(sorted(rows))} (the fuzz descriptor, {FUZZ_TYPES})"
        OWED[("fuzz grammar", lane)] = owner
    coverage = column_types(COVERAGE_SUITE)
    fused = census_fused()
    warmup = read(WARMUP)
    benches = benchmark_sources()

    for lane in lanes_wanted:
        if lane not in members:
            print(f"{lane}: not a LaneType member ({', '.join(members)})")
            missing += 1
            continue
        lane_spark = types.get(lane, [])
        vector = vectors.get(lane, "")
        vector_call = re.compile(rf"\b{vector}\.") if vector else None
        # The lane's own sites: what is per species or per IR leaf, not per Spark type.
        lane_sites = [
            (
                "compiler admission",
                REGISTRY,
                "the type registry puts a Spark type on the lane",
                bool(lane_spark),
            ),
            (
                "template warm-up",
                WARMUP,
                f"a block loading the lane's {vector or 'vector class'}",
                bool(vector) and f"{vector}.fromMemorySegment" in warmup,
            ),
            ("fuzz grammar", FUZZ_TYPES, "a type of the lane the IR fuzzer draws", lane in leaves),
            (
                "benchmark",
                "Varka*Benchmark.java",
                "a benchmark class that reads the lane: its IR, a Spark type of it, or its "
                "Vector API class",
                any(
                    f"LaneType.{lane}" in src
                    or (vector_call is not None and vector_call.search(src))
                    or any(f"DataTypes.{t}" in src for t in lane_spark)
                    for _, src in benches
                ),
            ),
        ]
        gaps = [(name, path, what) for name, path, what, ok in lane_sites if not ok]
        missing += report(lane, gaps, len(lane_sites), lane)
        # Each Spark type's own sites: a new type on an existing lane is checked here, since
        # the lane's sites above are already wired by the types before it.
        for t in lane_spark:
            name = census_name.get(t)
            type_sites = [
                (
                    "coverage table",
                    COVERAGE_SUITE,
                    f"a {t} column, so a coverage row can read one",
                    t in coverage,
                ),
                (
                    "census",
                    CENSUS,
                    f"an entry fused today for {name or t}",
                    name is not None and name in fused,
                ),
            ]
            gaps = [(n, path, what) for n, path, what, ok in type_sites if not ok]
            missing += report(f"{lane}/{t}", gaps, len(type_sites), t)
    return missing


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument(
        "--check",
        nargs="*",
        metavar="LANE",
        required=True,
        help="the lanes to check; every LaneType member when none is named",
    )
    args = ap.parse_args()
    lanes = args.check or lane_types()
    missing = check_switches() + check(lanes)
    sys.exit(1 if missing else 0)


if __name__ == "__main__":
    main()
