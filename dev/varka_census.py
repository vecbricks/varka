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
"""The census of Spark's scalar expressions over the current milestone's type set (m8/PLAN.md 2).

  dev/varka_census.py            # rewrite the census, the cast matrix and the docs' support
                                 # table, print the summary
  dev/varka_census.py --check    # fail if any of the three differs from a fresh one
  dev/varka_census.py --summary  # print the counts only
  dev/varka_census.py --milestone 8 --summary  # a closed milestone's counts

The mechanical half reads `FunctionRegistry.scala`: every registered name, the class or builder
it registers and the registry section it sits in. The judgement half is census_curated.txt:
for each name whose inputs and result can all lie in the milestone's type set, the types it
admits there, its result, the types Varka fuses today, and what is left to do. Every other name
is excluded with a reason, by section or by name, below. Operators the parser or the analyzer
builds without a registry entry (CheckOverflow, SubtractTimestamps, try_cast, ...) are listed in
the curated file's [implicit] section, and those excluded with a reason in its
[implicit excluded] section.

The script fails rather than guess when the two halves disagree: a registered name with neither
a curated row nor an exclusion, a curated name the registry no longer has, a class named in the
census that the source does not define, an entry line in a registry section the parser did not
read, a type claimed as fused for a class that takes no operand of that type in any row of
`sql/varka/coverage.json` (each row lists its classes' operand types, so `year(d) = 2021 AND
i > 0` supports a date claim for Year and no int one; VARKA-328), and a cast pair the compiler
fuses that no row casts, or one a row casts that it does not fuse. Which casts fuse is not
curated: VarkaCastMatrixSuite asks the compiler and writes casts_fused.tsv, from which
casts.tsv's fused_today is derived (VARKA-486). Both the cast matrix and the coverage table
compile at emit level 2, an x86 session's (VarkaMatrixRuns.CREDIT, VARKA-343 part 343L), so a
fused cell or row means fused on an x86 host at that level; the unknown level still declines a
BIGINT conversion to a floating type. A type marked `~` is fused only
over a derived operand, and its note must quote the coverage row that shows it. A type marked
`^` is fused in part: one band or one form of it fuses (DECIMAL at one scale, say, while two
scales wait for a rescale), which a coverage row must show, but it is not counted as fused. It
goes to census.tsv's fused_in_part column and never to fused_today, so the done-when counts and
the need rule read it as unfused; the conformance harness lets such a form fuse without calling
it drift (VARKA-359.md 10.5). The cast aliases'
source types are not curated: they are the sources `legal()` allows. Nor are the fused types of
the cast entries (the aliases, `cast` and `try_cast`, marked `matrix`): they are derived from
casts_fused.tsv by matrix_fused() (VARKA-606).
So the census is regenerated, not edited, and a registry change upstream shows up here.

The census reaches users as the support table of docs/sql-varka.md (VARKA-353), a block this
script writes between its markers and --check holds to what it renders: per type and per family,
the math functions and the casts per mode, every cell read from the census, the cast probe and
coverage.json, so a new lowering moves the table in the same commit as the census.
"""

import argparse
import collections
import hashlib
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REGISTRY = (
    "sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/analysis/FunctionRegistry.scala"
)
COVERAGE = "sql/varka/coverage.json"
SOURCES = ["sql/catalyst/src/main/scala", "sql/catalyst/src/main/java", "sql/api/src/main/scala"]

TYPES = "sql/varka/types.tsv"


def types_rows(root=ROOT):
    """The type registry's rows, a dict per id, from its committed table (`sql/varka/types.tsv`,
    written by `VarkaTypesSuite` from `VarkaTypes`, VARKA-494)."""
    with open(os.path.join(root, TYPES), encoding="utf-8") as f:
        lines = [line.rstrip("\n") for line in f if line.strip() and not line.startswith("#")]
    header = lines[0].split("\t")
    return [dict(zip(header, line.split("\t"))) for line in lines[1:]]


# The census's types and their order are the registry's: every type it names.
ORDER = [r["census"] for r in types_rows() if r["census"] != "-"]


class Milestone(collections.namedtuple("Milestone", "number types new closed")):
    """One milestone's census. `types` are its census types in the census's order and `new`
    the ones the milestone adds, the rest being the types a lane read before it: a judgement
    about the milestone, not a fact of a type, so it stays here. `closed` is None while the
    milestone is open, and once it is closed the sha256 of each of its files as its close
    left them: the script then never writes them, --check holds them to it, and --milestone
    prints their counts.
    """

    def path(self, name):
        """A file of the milestone's, by its name in `FILES`."""
        return f"sql/varka/plans/m{self.number}/{name}"


# The files a milestone's census is: the census, its curated half, the cast matrix, the
# compiler's cast probe and the record of Spark's cast suites.
FILES = ("census.tsv", "census_curated.txt", "casts.tsv", "casts_fused.tsv", "casts_suites.tsv")
# From milestone 9, Spark's answers over the nanosecond timestamps too (nanos_admission()).
FILES += ("nanos_admission.tsv",)
# Milestone 8's types, owner's decision of 14 October 2026. "dec" is DECIMAL up to precision
# 38: an unscaled long up to precision 18 and a 128-bit lane pair above it.
M8_TYPES = ["bool", "byte", "short", "int", "bigint", "float", "double", "dec", "date", "ntz"]
M8_TYPES += ["time", "ym", "dt"]
M8_NEW = ["bool", "byte", "short", "float", "double", "dec", "ntz"]
# Milestone 8's files as its close left them (the tag varka-m8), by sha256.
M8_CLOSED = {
    "census.tsv": "9a83032c16fe179e4bae16717a56bf34367487625245b34af965ec12c8c8123e",
    "census_curated.txt": "74315bba85392f50e5a8d34476d7dde658937a8277718695894aa8a7b6030abe",
    "casts.tsv": "e23de942f10b69817eb5ee99a63e88db6ece373bbdbb2ee679a51117f66f1738",
    "casts_fused.tsv": "5ab5292c175b785d59fb871ccdbe783c9f84981737a2d08e93ff1cab735fd2a9",
    "casts_suites.tsv": "e1f44b62f146d928a50344d80d86d971d923da781760db279825af2977b7549f",
}
# The nanosecond timestamps, TIMESTAMP_NTZ(p) and TIMESTAMP_LTZ(p) with p from 7 to 9
# (m9/VARKA-660.md): one census type a kind, the precision a form of it, as TIME's is.
NS = ["ntz_ns", "ltz_ns"]
# The types that hold an instant; DATE, TIME and the NTZ timestamps hold a local time.
LTZ_KIND = {"ltz", "ltz_ns"}
MILESTONES = {
    8: Milestone(8, M8_TYPES, M8_NEW, M8_CLOSED),
    # Milestone 9 adds TIMESTAMP_LTZ, "ltz", and the nanosecond timestamps, NS, to milestone
    # 8's thirteen (m9/PLAN.md 2.4, m9/VARKA-660.md).
    9: Milestone(9, M8_TYPES + ["ltz"] + NS, ["ltz"] + NS, None),
}
# The milestone whose files this script writes and every reader reads (reader_errors()). To
# close it: record its files' sha256 in `closed`, add the next milestone and move CURRENT
# and the readers to it.
CURRENT = 9
MILESTONE = MILESTONES[CURRENT]
OUT = MILESTONE.path("census.tsv")
CURATED = MILESTONE.path("census_curated.txt")
NEW = MILESTONE.new
GROUPS = {
    "INTEGRAL": ["byte", "short", "int", "bigint"],
    "FLOAT": ["float", "double"],
    "NUM": ["byte", "short", "int", "bigint", "float", "double", "dec"],
    "IVL": ["ym", "dt"],
    "NS": NS,
    "ALL": ORDER,
}
NEEDS = ["done", "plumbing", "semantics", "ulp", "hard"]  # hard: empty since 14 October 2026
DECLINED = "owner's decision, 14 October 2026"

STRING = "STRING input or output: owner's decision, 14 October 2026"
NANOS = "nanosecond timestamps, precision 7 to 9: phase 2 of milestone 9, rows 661 and 675"
FOLDED = "a constant per query: folded to a literal before Varka sees it"
OPTIMIZER_ONLY = (
    "no query reaches Varka with it: the optimizer removes or adds it before Varka sees a plan;"
    " the owner's decision, 13 December 2026, superseding the answers of 30 October 2026"
    " (VARKA-337.md 8 point 5, for the two float entries) and 27 November 2026 (VARKA-622.md 2,"
    " for positive)"
)
RANDOM = "nondeterministic: seeded per partition, its answer depends on row order"

SECTION_EXCLUSIONS = {
    "stringExpressions": STRING,
    "collectionExpressions": "nested types (array, map, struct): no representation",
    "lambdaExpressions": "nested types (array, map, struct): no representation",
    "arrayExpressions": "nested types (array, map, struct): no representation",
    "structExpressions": "nested types (array, map, struct): no representation",
    "mapExpressions": "nested types (array, map, struct): no representation",
    "aggregateExpressions": "aggregate: Varka fuses scalar projections and filters",
    "windowExpressions": "window function: Varka fuses scalar projections and filters",
    "generatorExpressions": "generator: Varka fuses scalar projections and filters",
    "csvExpressions": "parses or produces STRING: owner's decision, 14 October 2026",
    "jsonExpressions": "parses or produces STRING: owner's decision, 14 October 2026",
    "routedSqlJsonFunctionEntries": "parses or produces STRING: owner's decision, 14 October 2026",
    "xmlExpressions": "parses or produces STRING: owner's decision, 14 October 2026",
    "urlExpressions": "parses or produces STRING: owner's decision, 14 October 2026",
    "variantExpressions": "VARIANT: outside the type set",
    "avroExpressions": "BINARY: outside the type set",
    "protobufExpressions": "BINARY: outside the type set",
    "dataSketchExpressions": "sketch state in BINARY: outside the type set",
    "spatialExpressions": "geospatial types: outside the type set",
    "vectorExpressions": "arrays of floats: nested types, no representation",
}

NAME_EXCLUSIONS = {
    # math
    "rand": RANDOM,
    "random": RANDOM,
    "randn": RANDOM,
    "uniform": RANDOM,
    "bin": STRING,
    "hex": STRING,
    "unhex": STRING,
    "conv": STRING,
    "positive": OPTIMIZER_ONLY,
    "e": FOLDED,
    "pi": FOLDED,
    # predicate
    "like": STRING,
    "ilike": STRING,
    "rlike": STRING,
    "regexp_like": STRING,
    "regexp": STRING,
    # datetime
    "try_to_timestamp": STRING,
    "try_to_date": STRING,
    "try_to_time": STRING,
    "to_timestamp": STRING,
    "to_date": STRING,
    "to_time": STRING,
    "to_timestamp_ntz": STRING,
    "to_timestamp_ltz": STRING,
    "to_unix_timestamp": STRING,
    "unix_timestamp": STRING,
    "from_unixtime": STRING,
    "date_format": STRING,
    "dayname": STRING,
    "monthname": STRING,
    "current_timezone": STRING,
    "try_make_interval": "CALENDAR INTERVAL result: outside the type set",
    "make_interval": "CALENDAR INTERVAL result: outside the type set",
    "current_date": FOLDED,
    "curdate": FOLDED,
    "current_time": FOLDED,
    "localtime": FOLDED,
    "localtimestamp": FOLDED,
    "current_timestamp": FOLDED,
    "now": FOLDED,
    "unix_nanos": NANOS,
    "window": "STRUCT result: nested types, no representation",
    "session_window": "STRUCT result: nested types, no representation",
    "window_time": "STRUCT input: nested types, no representation",
    # hash
    "crc32": "BINARY input: outside the type set",
    "md5": STRING,
    "sha": STRING,
    "sha1": STRING,
    "sha2": STRING,
    "xxh3_64": "BINARY input: outside the type set",
    "farm_fingerprint": "BINARY input: outside the type set",
    "xxh3_128": "BINARY input or output: outside the type set",
    # conversion
    "binary": "BINARY: outside the type set",
    "string": STRING,
    # misc
    "try_aes_decrypt": "BINARY: outside the type set",
    "aes_encrypt": "BINARY: outside the type set",
    "aes_decrypt": "BINARY: outside the type set",
    "hmac": "BINARY: outside the type set",
    "try_reflect": STRING,
    "reflect": STRING,
    "java_method": STRING,
    "assert_true": "NULL-typed result: raises or returns null, nothing to compute",
    "raise_error": "NULL-typed result: raises or returns null, nothing to compute",
    "uuid": RANDOM,
    "spark_partition_id": "a per-task fact, not a function of the row",
    "input_file_name": STRING,
    "input_file_block_start": "a per-file fact, not a function of the row",
    "input_file_block_length": "a per-file fact, not a function of the row",
    "monotonically_increasing_id": "a per-task counter, not a function of the row",
    "current_database": STRING,
    "current_schema": STRING,
    "current_catalog": STRING,
    "current_path": STRING,
    "current_user": STRING,
    "user": STRING,
    "session_user": STRING,
    "version": STRING,
    "typeof": STRING,
    "bitmap_count": "BINARY input: outside the type set",
    "bitmap_and": "BINARY: outside the type set",
    "bitmap_or": "BINARY: outside the type set",
    "bitmap_andnot": "BINARY: outside the type set",
    "bitmap_xor": "BINARY: outside the type set",
}


# Spark's own answer, per entry and nanosecond type, to "does the entry take a column of the
# type": written by row 661's suite from Spark's type check with
# spark.sql.timestampNanosTypes.enabled on (m9/PLAN.md 2.4), one answer a precision. The census
# takes a nanosecond type's admission from this file and from no hand list, so a sync of Spark
# moves the cells by itself.
NANOS_ADMISSION = MILESTONE.path("nanos_admission.tsv")
ADMISSION_HEADER = ["entry", "type", "p7", "p8", "p9", "result"]
ACCEPTED = "accepted"
# A cell that --asked wrote and the suite has not answered yet.
UNASKED = "?"
# The suite that asks Spark and writes the table's cells, and the switch that makes it write.
ADMISSION_SUITE = "VarkaNanosAdmissionSuite"
ADMISSION_REMEDY = (
    "run python3 dev/varka_census.py --asked, then VARKA_NANOS_ADMISSION_REGEN=true build/sbt"
    f" 'catalyst/testOnly *{ADMISSION_SUITE}'"
)


def nanos_admission(root=ROOT):
    """The admission table as {(entry, type): (the answers at precision 7, 8 and 9, result)}: an
    answer is "accepted" or the error class Spark rejects the call with; the result is the census
    type of the entry's result over that type, or "-".

    >>> import tempfile
    >>> with tempfile.TemporaryDirectory() as d:
    ...     path = os.path.join(d, NANOS_ADMISSION)
    ...     os.makedirs(os.path.dirname(path))
    ...     with open(path, "w") as f:
    ...         _ = f.write("entry\\ttype\\tp7\\tp8\\tp9\\tresult\\n")
    ...         _ = f.write("year\\tntz_ns\\taccepted\\taccepted\\taccepted\\tint\\n")
    ...     nanos_admission(d)
    {('year', 'ntz_ns'): (('accepted', 'accepted', 'accepted'), 'int')}
    """
    path = os.path.join(root, NANOS_ADMISSION)
    if not os.path.exists(path):
        return {}
    out = {}
    with open(path, encoding="utf-8") as f:
        for line in f.read().splitlines()[1:]:
            entry, t, p7, p8, p9, result = line.split("\t")
            out[(entry, t)] = ((p7, p8, p9), result)
    return out


# Entries no SQL text reaches, so no call can ask Spark about a type: since SPARK-62950 no
# `try_` function builds TryEval.
NOT_ASKED = {"try_eval"}


def asked_entries():
    """The entries the admission table has lines for, in the row order of census.tsv (the
    registered names in the registry's order, then the implicit operators in the curated file's):
    every curated entry that is not a cast entry, is not in NOT_ASKED and whose types hold a
    timestamp. It reads the registry and the curated file alone, so it works before the table
    exists."""
    sections = curated_sections()
    curated = {r[0]: r[1] for r in parse_table(sections["registered"], 7)}
    names = [(name, curated[name]) for _, name, _ in registry() if name in curated]
    names += [(r[0], r[3]) for r in parse_table(sections["implicit"], 9)]
    stamps = {"ntz", "ltz", *NS}
    asked = []
    for name, types in names:
        if name in CAST_ENTRY_MODES or name in NOT_ASKED or types == "legal" or name in asked:
            continue
        if stamps & set(expand(",".join(x for x in types.split(",") if not x.endswith("!")))):
            asked.append(name)
    return asked


def admission_skeleton(asked, admission):
    """The admission table's text for the entries `asked`, in their order: the answers
    `admission` has, and UNASKED where it has none (--asked writes this, and the suite then
    asks Spark for every line).

    >>> adm = {("year", NS[0]): ((ACCEPTED,) * 3, "-"), ("gone", NS[0]): ((ACCEPTED,) * 3, "-")}
    >>> print(admission_skeleton(["hour", "year"], adm).replace("\\t", " "), end="")
    entry type p7 p8 p9 result
    hour ntz_ns ? ? ? -
    hour ltz_ns ? ? ? -
    year ntz_ns accepted accepted accepted -
    year ltz_ns ? ? ? -
    """
    lines = ["\t".join(ADMISSION_HEADER)]
    for entry in asked:
        for x in NS:
            answers, result = admission.get((entry, x), ((UNASKED,) * 3, "-"))
            lines.append("\t".join([entry, x, *answers, result]))
    return "\n".join(lines) + "\n"


def admission_errors(asked, admission):
    """The admission table's lines that no entry asks, the asked (entry, type) pairs it has no
    line for, and a table whose lines are not in the order of `asked`.

    >>> full = {(e, x): 1 for e in ("hour", "year") for x in NS}
    >>> admission_errors(["hour", "year"], full)
    []
    >>> del full[("year", NS[0])]
    >>> admission_errors(["hour", "year"], full)[0].split(": ", 1)[1].split(";")[0]
    'no line for year over ntz_ns'
    >>> adm = {**{("year", x): 1 for x in NS}, ("abs", NS[0]): 1}
    >>> [e.split(": ", 1)[1] for e in admission_errors(["year"], adm)]
    ['a line for abs over ntz_ns, which no entry asks']
    >>> adm = {(e, x): 1 for e in ("year", "hour") for x in NS}
    >>> admission_errors(["hour", "year"], adm)[0].split(": ", 1)[1].split(";")[0]
    'its lines are not in the row order of census.tsv'
    """
    want = [(entry, x) for entry in asked for x in NS]
    errors = [
        f"{NANOS_ADMISSION}: a line for {entry} over {x}, which no entry asks"
        for entry, x in admission
        if (entry, x) not in want
    ]
    errors += [
        f"{NANOS_ADMISSION}: no line for {entry} over {x}; {ADMISSION_REMEDY}"
        for entry, x in want
        if (entry, x) not in admission
    ]
    if list(admission) != [k for k in want if k in admission] and set(admission) <= set(want):
        errors.append(
            f"{NANOS_ADMISSION}: its lines are not in the row order of census.tsv; "
            + ADMISSION_REMEDY
        )
    return errors


def one_setting(answer):
    """(the ANSI setting that rejects, its error class) for an answer that Spark gives under one
    setting alone, the call being taken under the other; None for every other answer. The suite
    writes such an answer as "ANSI:<class>" or "LEGACY:<class>", and an answer that both settings
    reject as the one class or as "ANSI:<class>,LEGACY:<class>".

    >>> one_setting("ANSI:X.Y"), one_setting("LEGACY:X.Y")
    (('ANSI', 'X.Y'), ('LEGACY', 'X.Y'))
    >>> [one_setting(a) for a in (ACCEPTED, "X.Y", "ANSI:X.Y,LEGACY:Z", UNASKED)]
    [None, None, None, None]
    """
    m = re.fullmatch(r"(ANSI|LEGACY):([^,:]+)", answer)
    return m.groups() if m else None


def alone(name, admission):
    """For the entry `name`, each nanosecond type that is admitted and that Spark takes under one
    ANSI setting alone at some precision: {type: [(the setting that rejects, the clause of the
    census's reason column)]}. A row that fuses such a cell owes a kernel that declines under
    the rejecting setting and a test of that decline (the owner's answer of 27 November 2026,
    VARKA-661.md 13); row() holds a fused claim to it.

    >>> adm = {("year", NS[0]): (("ANSI:X.Y",) * 3, "-"),
    ...        ("year", NS[-1]): ((ACCEPTED, "LEGACY:Z", "ANSI:X.Y"), "-")}
    >>> for x, clauses in alone("year", adm).items():
    ...     for clause in clauses:
    ...         print(x, clause)
    ntz_ns ('ANSI', 'Spark takes ntz_ns under LEGACY alone: ANSI raises X.Y')
    ltz_ns ('ANSI', 'Spark takes ltz_ns under LEGACY alone at precision 9: ANSI raises X.Y')
    ltz_ns ('LEGACY', 'Spark takes ltz_ns under ANSI alone at precision 8: LEGACY raises Z')
    >>> alone("year", {("year", NS[0]): (("X.Y", "ANSI:X.Y", ACCEPTED), "-")}), alone("abs", adm)
    ({}, {})
    """
    out = {}
    for x in NS:
        answers = admission.get((name, x), ((UNASKED,) * 3, "-"))[0]
        split = [one_setting(a) for a in answers]
        if any(a != ACCEPTED and s is None for a, s in zip(answers, split)):
            continue  # not admitted: no line, no answer yet, or rejected under both settings
        clauses = []
        for setting, other in (("ANSI", "LEGACY"), ("LEGACY", "ANSI")):
            at = [str(7 + i) for i, s in enumerate(split) if s and s[0] == setting]
            if at:
                where = "" if len(at) == 3 else f" at precision {', '.join(at)}"
                why = " and ".join(dict.fromkeys(s[1] for s in split if s and s[0] == setting))
                clauses.append(
                    (setting, f"Spark takes {x} under {other} alone{where}: {setting} raises {why}")
                )
        if clauses:
            out[x] = clauses
    return out


def names_decline(note, setting):
    """Whether an entry's note names the test of the kernel's decline under the ANSI `setting`, in
    the form row() asks for: "declines under <setting>: <suite>, <test>", the suite a class name
    that ends in Suite and the test its name or its sentence, up to the note's next ";". The
    words alone name no test.

    >>> names_decline('a relabel; declines under ANSI: VarkaYearSuite, "year declines"', "ANSI")
    True
    >>> notes = ("declines under ANSI: ", "declines under ANSI: VarkaYearSuite",
    ...          "declines under ANSI: VarkaYearSuite, ; x", "declines under ANSI: , a test",
    ...          "declines under ANSI: Varka, a test", "declines under LEGACY: VarkaYearSuite, t")
    >>> [names_decline(n, "ANSI") for n in notes]
    [False, False, False, False, False, False]
    """
    return re.search(rf"declines under {setting}: \w+Suite, [^\s;][^;]*", note) is not None


def admit_nanos(name, t, admission, errors):
    """An entry's types `t` with the nanosecond types as Spark's own answer has them: (types,
    results, rejected). A nanosecond type is admitted when, at every precision, Spark accepts
    the entry over it under at least one ANSI setting; otherwise it leaves the types, and
    `rejected` says at which precisions Spark rejects it under both settings and with which
    error class. alone() says where one setting alone takes an admitted type. Only an entry that
    takes a timestamp is asked.

    >>> adm = {("year", NS[0]): ((ACCEPTED,) * 3, "int"),
    ...        ("year", NS[-1]): ((ACCEPTED, "X.Y", "X.Y"), "-")}
    >>> admit_nanos("year", ["date", "ntz"], adm, [])
    (['date', 'ntz', 'ntz_ns'], ['int'], ['ltz_ns at precision 8, 9: X.Y'])
    >>> errors = []
    >>> admit_nanos("hour", ["ntz"], {}, errors)[0], errors[0].startswith("hour: no line in")
    (['ntz'], True)
    >>> admit_nanos("abs", ["int"], adm, [])
    (['int'], [], [])
    >>> admit_nanos("try_eval", ["ntz", "ntz_ns"], {}, [])
    (['ntz'], [], [])
    >>> adm[("year", NS[-1])] = ((ACCEPTED, "ANSI:X.Y", "LEGACY:X.Y"), "-")
    >>> admit_nanos("year", ["date", "ntz"], adm, [])
    (['date', 'ntz', 'ntz_ns', 'ltz_ns'], ['int'], [])
    >>> adm[("year", NS[-1])] = ((ACCEPTED, "ANSI:X.Y,LEGACY:Z", "ANSI:X.Y"), "-")
    >>> admit_nanos("year", ["date", "ntz"], adm, [])[2]
    ['ltz_ns at precision 8: ANSI:X.Y,LEGACY:Z']
    >>> adm[("year", NS[-1])] = ((ACCEPTED, "X.Y", "Z"), "-")
    >>> admit_nanos("year", ["date", "ntz"], adm, [])[2]  # two classes, each named
    ['ltz_ns at precision 8, 9: X.Y and Z']
    """
    results, rejected = [], []
    if name in NOT_ASKED:
        return [y for y in t if y not in NS], results, rejected
    if not set(t) & {"ntz", "ltz", *NS}:
        return t, results, rejected
    for x in NS:
        answers, result = admission.get((name, x), ((UNASKED,) * 3, "-"))
        if UNASKED in answers:
            missing = "no line" if (name, x) not in admission else "no answer yet"
            errors.append(
                f"{name}: {missing} in {NANOS_ADMISSION} says whether Spark takes a {x}; "
                + ADMISSION_REMEDY
            )
            t = [y for y in t if y != x]
            continue
        both = [a for a in answers if a != ACCEPTED and one_setting(a) is None]
        no = [str(7 + i) for i, a in enumerate(answers) if a in both]
        if not no:
            t = sorted(set(t) | {x}, key=ORDER.index)
            if result != "-" and result not in results:
                results.append(result)
        else:
            t = [y for y in t if y != x]
            at = "" if len(no) == 3 else f" at precision {', '.join(no)}"
            why = " and ".join(dict.fromkeys(both))
            rejected.append(f"{x}{at}: {why}")
    return t, results, rejected


def nanos_owners(text, errors):
    """The curated file's section [nanos] as {entry: (the rows that owe its nanosecond types, the
    need they leave)}. An entry named twice is an error, as is a need the census does not know or
    `done`, which no cell that is owed has.

    >>> errors = []
    >>> nanos_owners("699|plumbing|= <\\n699,673|semantics|hour =", errors)["hour"], errors
    (('699,673', 'semantics'), ['[nanos] names = twice'])
    >>> _ = nanos_owners("699|done|=", errors)
    >>> errors[1]
    "[nanos]: need 'done' of rows 699"
    """
    owners = {}
    for rows, need, names in parse_table(text, 3):
        if need not in NEEDS[1:]:
            errors.append(f"[nanos]: need {need!r} of rows {rows}")
        for name in names.split():
            if name in owners:
                errors.append(f"[nanos] names {name} twice")
            owners[name] = (rows, need)
    return owners


def owe_nanos(name, t, fused, need, rows, note, owners, errors):
    """An entry's (need, rows, note) with its nanosecond types in them: the rows that owe the two
    types join the entry's, and while an admitted one is not fused the note says whose it is and
    the need is the harder of the entry's own and the one it leaves. An entry whose own line lists
    no other type (unix_nanos) says all three itself.

    >>> owners = {"year": ("673", "semantics")}
    >>> owe_nanos("year", ["date", *NS], ["date"], "done", "340", "a", owners, [])
    ('semantics', '340,673', 'a; ntz_ns, ltz_ns: row 673')
    >>> owe_nanos("year", ["date", *NS], ["date", NS[0]], "ulp", "340", "", owners, [])
    ('ulp', '340,673', 'ltz_ns: row 673')
    >>> owe_nanos("year", ["date", *NS], ["date", *NS], "done", "340,673", "a", owners, [])
    ('done', '340,673', 'a')
    >>> owe_nanos("year", ["date"], ["date"], "done", "340", "a", owners, [])
    ('done', '340', 'a')
    >>> errors = []
    >>> owe_nanos("hour", ["time", NS[0]], ["time"], "done", "340", "", owners, errors)
    ('done', '340', '')
    >>> errors
    ['hour: Spark takes ntz_ns, and no line of [nanos] names the row that owes it']
    """
    admitted = [x for x in t if x in NS]
    if not admitted or admitted == t:
        return need, rows, note
    if name not in owners:
        errors.append(
            f"{name}: Spark takes {', '.join(admitted)}, and no line of [nanos] names the row that"
            " owes it"
        )
        return need, rows, note
    owing, left = owners[name]
    held = [r for r in rows.split(",") if r]
    rows = ",".join(held + [r for r in owing.split(",") if r not in held])
    owed = [x for x in admitted if x not in fused]
    if owed:
        if need in NEEDS:
            need = max(need, left, key=NEEDS.index)
        said = f"{', '.join(owed)}: row{'s' if ',' in owing else ''} {owing.replace(',', ', ')}"
        note = "; ".join(x for x in (note, said) if x)
    return need, rows, note


def read(path):
    with open(os.path.join(ROOT, path), encoding="utf-8") as f:
        return f.read()


ENTRY_START = (
    r"\bexpression\[|\bexpressionBuilder\(|\bexpressionGeneratorBuilderOuter\(|"
    r"\bcastAlias\(|\.registryEntry\b"
)
# The cast aliases and the type each casts to: their admitted sources come from legal().
CAST_ALIASES = {
    "boolean": "bool",
    "tinyint": "byte",
    "smallint": "short",
    "int": "int",
    "bigint": "bigint",
    "float": "float",
    "double": "double",
    "decimal": "dec",
    "date": "date",
    "time": "time",
    "timestamp": "ltz",
}
# The modes each cast entry can run in. An alias and `cast` are a Cast under the session's mode,
# LEGACY or ANSI as spark.sql.ansi.enabled says, never TRY; `try_cast` is TRY alone.
CAST_ENTRY_MODES = {name: ("legacy", "ansi") for name in [*CAST_ALIASES, "cast"]}
CAST_ENTRY_MODES["try_cast"] = ("try",)


def registry():
    """(section, name, class) for every registered name, in registry order."""
    text = read(REGISTRY)
    # Only the section definitions: the guideline comment above them quotes example entries,
    # and the code below them builds other registries.
    start = text.index("private def conditionalExpressions")
    end = text.index("val expressions: Map[String, (ExpressionInfo, FunctionBuilder)]")
    text = text[start:end]
    entries = []
    section = None
    patterns = [
        (r'expression\[(\w+)\]\(\s*"([^"]+)"', lambda m: (m.group(2), m.group(1))),
        (r'expressionBuilder\(\s*"([^"]+)",\s*(\w+)', lambda m: (m.group(1), m.group(2))),
        (
            r'expressionGeneratorBuilderOuter\(\s*"([^"]+)",\s*(\w+)',
            lambda m: (m.group(1), m.group(2)),
        ),
        (r'castAlias\(\s*"([^"]+)",\s*(\w+)', lambda m: (m.group(1), "Cast")),
        (r"\b(CaseWhen|CreateStruct)\.registryEntry", None),
    ]
    combined = re.compile(
        r"private (?:def|val) (\w+)\s*:\s*Seq\[FunctionRegistryEntry\]|"
        + "|".join("(?:" + p + ")" for p, _ in patterns),
        re.S,
    )
    special = {"CaseWhen": "when", "CreateStruct": "struct"}
    for m in combined.finditer(text):
        if m.group(1):
            section = m.group(1)
            continue
        token = m.group(0)
        for p, fn in patterns:
            mm = re.match(p, token, re.S)
            if mm:
                if fn is None:
                    name, cls = special[mm.group(1)], mm.group(1)
                else:
                    name, cls = fn(mm)
                entries.append((section, name, cls))
                break
    # Every entry line the sections hold must have been read: a form the patterns above do not
    # know would otherwise drop out of the census without the "neither curated nor excluded"
    # check ever seeing it.
    expected = len(re.findall(ENTRY_START, text))
    if expected != len(entries):
        raise SystemExit(f"census: {expected} registry entries in the source, {len(entries)} read")
    return entries


def expand(spec):
    out = []
    for part in [p.rstrip("~") for p in spec.split(",") if p]:
        for t in GROUPS.get(part, [part]):
            if t not in ORDER:
                raise SystemExit(f"unknown type {t!r} in {spec!r}")
            if t not in out:
                out.append(t)
    return sorted(out, key=ORDER.index)


def curated_sections():
    """The curated file's sections, comments dropped."""
    sections = {}
    current = None
    for line in read(CURATED).splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        if line.startswith("[") and line.endswith("]"):
            current = line[1:-1]
            sections[current] = []
            continue
        sections[current].append(line)
    return {k: "\n".join(v) for k, v in sections.items()}


def parse_table(text, width):
    rows = []
    for line in text.strip().splitlines():
        # `||` is the bitwise-or operator's name; split on the first field by hand.
        if line.startswith("||"):
            parts = ["|"] + line[2:].split("|")
        else:
            parts = line.split("|")
        if len(parts) != width:
            raise SystemExit(f"malformed census line ({len(parts)} fields): {line}")
        rows.append([p.strip() for p in parts])
    return rows


def coverage_index():
    """The types each Catalyst class takes in some coverage row, from the row's operand list: a
    class is credited only with the types its own node takes (VARKA-328), not with every column
    its row reads, so `year(d) = 2021 AND i > 0` supports a date claim for Year and no int one.
    Also returned: each row's SQL to its classes, for the `~` claims, and the casts the rows
    perform, as (from, to, mode) in this file's type names."""
    data = json.loads(read(COVERAGE))
    index = collections.defaultdict(set)
    index["#sql"] = {}
    index["#casts"] = set()
    index["#bands"] = nanos_bands(data)
    index["#cast_bands"] = cast_bands(data)
    for row in data["expressions"]:
        for operand in row["operands"]:
            cls, t = operand.split(":")
            index[cls].add(t)
        index["#sql"][row["sql"]] = set(row["catalyst"])
        for cast in row["casts"]:
            pair, mode = cast.split(":")
            src, dst = pair.split(">")
            index["#casts"].add((src, dst, mode))
    return index


def defined_classes():
    names = set()
    pattern = re.compile(r"^\s*(?:case\s+)?(?:class|object)\s+(\w+)", re.M)
    for base in SOURCES:
        for dirpath, _, files in os.walk(os.path.join(ROOT, base)):
            for f in files:
                if f.endswith((".scala", ".java")):
                    with open(os.path.join(dirpath, f), encoding="utf-8") as fh:
                        names.update(pattern.findall(fh.read()))
    return names


# Classes a fused claim is checked against when the registered class is not the one the
# compiler sees: a RuntimeReplaceable rewritten before physical planning, or a builder.
VIA = {
    "ceil": "Ceil",
    "ceiling": "Ceil",
    "floor": "Floor",
    "ifnull": "Coalesce",
    "nvl": "Coalesce",
    "zeroifnull": "Coalesce",
    "nvl2": "If",
    "nullif": "If",
    "nullifzero": "If",
    "between": "GreaterThanOrEqual",
    "when": "CaseWhen",
    "date_diff": "DateDiff",
    "dateadd": "DateAdd",
    "day": "DayOfMonth",
    "dayofmonth": "DayOfMonth",
    "hour": ("HoursOfTime", "Hour"),
    "minute": ("MinutesOfTime", "Minute"),
    "second": ("SecondsOfTime", "Second"),
    "==": "EqualTo",
    "extract": "Extract",
    "date_part": "Extract",
    "datepart": "Extract",
    "time_from_millis": "TimeFromMillis",
    "time_from_micros": "TimeFromMicros",
    "make_timestamp": "MakeTimestampFromDateTime",
    "make_timestamp_ltz": "MakeTimestampFromDateTime",
    "make_timestamp_ntz": "MakeTimestampNTZ",
    "try_make_timestamp": "MakeTimestampFromDateTime",
    "try_make_timestamp_ltz": "MakeTimestampFromDateTime",
    "time_bucket": "TimeBucket",
}


def check_cls_of(name, cls):
    """The classes an entry's claim is checked against: VIA's, a tuple, or the entry's own.

    A name may be several classes: `hour` is `HoursOfTime` over a TIME and `Hour` over a
    TIMESTAMP_NTZ (VARKA-340), so its value in VIA is a tuple of both.
    """
    via = VIA.get(name, cls)
    return via if isinstance(via, tuple) else (via,)


def build():
    entries = registry()
    sections = curated_sections()
    curated = {r[0]: r for r in parse_table(sections["registered"], 7)}
    implicit = parse_table(sections["implicit"], 9)
    implicit_out = parse_table(sections.get("implicit excluded", ""), 4)
    cov = coverage_index()
    probe = casts_fused()
    admission = nanos_admission()
    classes = defined_classes()
    errors = []
    owners = nanos_owners(sections.get("nanos", ""), errors)
    nanos = (admission, owners)
    asked = asked_entries()
    for name in sorted(set(owners) - set(asked)):
        errors.append(f"[nanos] names {name}, which takes no timestamp or is not asked")
    seen = set()
    out = []
    for section, name, cls in entries:
        seen.add(name)
        if cls not in classes:
            errors.append(f"{name}: class {cls} is not defined in the sources")
        reason = NAME_EXCLUSIONS.get(name) or SECTION_EXCLUSIONS.get(section)
        if name in curated:
            if reason:
                errors.append(f"{name}: both curated and excluded ({reason})")
            claim = curated[name][1:]
            out.append(row(section, name, cls, *claim, cov, errors, probe, nanos))
        elif reason:
            out.append([name, cls, section, "out", reason, "", "", "", "", "", "", "", ""])
        else:
            errors.append(f"{name} ({section}, {cls}): neither curated nor excluded")
    for name in curated:
        if name not in seen:
            errors.append(f"{name}: curated but no longer registered")
    for name, cls, family, *claim in implicit:
        if cls not in classes:
            errors.append(f"{name}: class {cls} is not defined in the sources")
        r = row("implicit", name, cls, *claim, cov, errors, probe, nanos)
        r[2] = "implicit: " + family
        out.append(r)
    for name, cls, family, reason in implicit_out:
        if cls not in classes:
            errors.append(f"{name}: class {cls} is not defined in the sources")
        if name in {r[0] for r in implicit}:
            errors.append(f"{name}: both an implicit entry and excluded ({reason})")
        out.append(
            [name, cls, "implicit: " + family, "out", reason, "", "", "", "", "", "", "", ""]
        )
    errors += admission_errors(asked, admission)
    return out, errors


def row(section, name, cls, types, result, fused, need, rows, note, cov, errors, probe, nanos=None):
    """One census entry's row, each claim rule it breaks appended to `errors`.

    Each rule is shown failing on a planted claim (VARKA-504), against a coverage index whose one
    row is `year(d) = 2021`, a Year node over a date operand. The first claim is the true one, so
    a rule that reported everything would show here too.

    >>> cov = {"Year": {"date"}, "#sql": {"year(d) = 2021": {"Year"}}}
    >>> def claim(types, fused, need, note=""):
    ...     errors = []
    ...     row("datetimeExpressions", "year", "Year", types, "int", fused, need, "", note, cov,
    ...         errors, {})
    ...     return errors
    >>> claim("date", "date", "done")
    []
    >>> claim("date", "date,int", "plumbing")  # a fused type the entry does not admit
    ['year: fused type int is not among its types', \
'year: no coverage row has a Year node over a int operand']
    >>> claim("date,int", "date,int", "done")  # a claim no coverage row shows
    ['year: no coverage row has a Year node over a int operand']
    >>> claim("date,int", "date,int~", "done")  # a derived claim that quotes no row
    ['year: a ~ claim must quote a coverage row naming its class']
    >>> claim("date,int", "date,int~", "done", "as in `year(d) = 2021`")
    []
    >>> claim("date", "date,date^", "done")  # fused and fused in part at once
    ['year: type date is both fused and fused in part']
    >>> claim("date", "int^", "plumbing")  # fused in part outside the entry's types
    ['year: type int fused in part is not among its types', \
'year: no coverage row has a Year node over a int operand']
    >>> claim("date", "date", "plumbing")  # a need that the fused types contradict
    ["year: need plumbing disagrees with fused ['date'] of ['date']"]
    >>> claim("date", "", "unplanned")  # a need the census does not know
    ["year: unknown need 'unplanned'"]
    >>> def stamp(bands, fused="ntz_ns", need="done"):  # an entry of PRECISION
    ...     errors = []
    ...     c = {"TimestampAdd": {"ntz_ns"}, "#sql": {},
    ...          "#bands": {("timestampadd", "TimestampAdd", "ntz_ns"): bands}}
    ...     row("implicit", "timestampadd", "TimestampAdd", "ntz_ns", "same", fused, need, "",
    ...         "", c, errors, {})
    ...     return errors
    >>> stamp({"p7", "p8", "p9"})  # fault: a claim with every precision refused
    []
    >>> stamp({"p9"})[0].split(" column of ")[1]  # fault: a claim with a precision missing passes
    'precision 7, 8: mark it ntz_ns^'
    >>> stamp({"p9"}, "ntz_ns^", "semantics")  # fault: a claim in part held to every precision
    []

    The admission table's rules, each on a planted table: `row` is asked for its reason, types and
    result columns and for its errors. `asked` is the entry's line with `nanos`, the table and the
    owners of [nanos].

    >>> def asked(name, ntz, types="ntz", result="int", fused="", note="", got="-"):
    ...     adm = {(name, NS[0]): (ntz, got), (name, NS[-1]): (("X.Y",) * 3, "-")}
    ...     owners = {"year": ("673", "semantics")}
    ...     errors = []
    ...     r = row("datetimeExpressions", name, "Year", types, result, fused, "semantics", "",
    ...             note, {"Year": {"ntz", "ntz_ns"}, "#casts": set()}, errors, {}, (adm, owners))
    ...     return r[4:7], errors
    >>> yes, split = (ACCEPTED,) * 3, ("ANSI:X.Y",) * 3
    >>> asked("year", ("X.Y",) * 3, types="ntz,NS")  # a type typed by hand that Spark rejects
    (['Spark rejects ntz_ns: X.Y; Spark rejects ltz_ns: X.Y', 'ntz', 'int'], [])
    >>> asked("year", yes)[0][1:]  # a type Spark takes, which the curated line does not list
    ['ntz,ntz_ns', 'int']
    >>> asked("year", yes, result="ntz", got=NS[0])[0][2]  # the result type is the table's too
    'ntz,ntz_ns'
    >>> asked("year", split)[0][0].split("; ")[1]  # one ANSI setting alone: admitted, and said
    'Spark takes ntz_ns under LEGACY alone: ANSI raises X.Y'
    >>> asked("year", yes, fused="ntz_ns")[1]
    []
    >>> for f in (NS[0], NS[0] + "^"):  # a claim over it, whole or in part, owes the decline
    ...     e = asked("year", split, fused=f)[1]
    ...     print(len(e), e[0].split('"')[1])
    1 declines under ANSI: <suite>, <test>
    1 declines under ANSI: <suite>, <test>
    >>> asked("year", split, fused=NS[0], note="declines under ANSI: VarkaYearSuite, t")[1]
    []
    >>> asked("cast", yes, types="ntz,NS", fused="matrix")[0]  # a cast entry is the cast table's
    ['', 'ntz,ntz_ns,ltz_ns', 'int']
    """
    if (name in CAST_ALIASES) != (types == "legal") and section != "implicit":
        errors.append(f"{name}: a cast alias, and only one, takes its sources from legal()")
    if types == "legal":
        target = CAST_ALIASES[name]
        t = [src for src in ORDER if any(legal(src, target))]
        types = ",".join(t)
    if (name in CAST_ENTRY_MODES) != (fused == "matrix"):
        errors.append(f"{name}: a cast entry, and only one, takes its fused types from the matrix")
    # A type marked `!` is declined by the owner's decision: it leaves the types the entry admits
    # (and so the done-when denominator) and is recorded in the reason column instead.
    declined = expand(",".join(p[:-1] for p in types.split(",") if p.endswith("!")))
    t = expand(",".join(p for p in types.split(",") if p and not p.endswith("!")))
    # A nanosecond type is admitted by Spark's own answer (nanos_admission), not by this file;
    # a cast entry's types are the cast table's, which VarkaCastMatrixSuite holds to Cast.
    asked = nanos is not None and name not in CAST_ENTRY_MODES
    more, rejected, one = [], [], {}
    if asked:
        admission, owners = nanos
        t, more, rejected = admit_nanos(name, t, admission, errors)
        one = alone(name, admission)
    res = t if result == "same" else expand(",".join([result] + more))
    fused_by_matrix = fused == "matrix" and name in CAST_ENTRY_MODES
    if fused_by_matrix:
        fused = matrix_fused(name, t, probe, cov)
    # A type marked `^` is fused in part, and kept apart from the counted ones.
    partial = expand(",".join(p[:-1] for p in fused.split(",") if p.endswith("^")))
    f = expand(",".join(p for p in fused.split(",") if p and not p.endswith("^")))
    # A type marked `~` is fused in a coverage row whose operand of that type is derived (a
    # literal, or another expression's result) rather than a column; the note must quote that
    # row's SQL, and the row must name the class.
    derived = {p.rstrip("~") for p in fused.split(",") if p.endswith("~")}
    if derived:
        quoted = re.findall(r"`([^`]+)`", note)
        if not any(
            q in cov.get("#sql", {}) and c in cov["#sql"][q]
            for q in quoted
            for c in check_cls_of(name, cls)
        ):
            errors.append(f"{name}: a ~ claim must quote a coverage row naming its class")
    check_classes = check_cls_of(name, cls)
    for x in f:
        if x not in t:
            errors.append(f"{name}: fused type {x} is not among its types")
        # An identity needs no coverage row (pair_credit); TIME and DECIMAL to themselves are not.
        target = CAST_ALIASES.get(name)
        if x in derived or (fused_by_matrix and target == x and cast_kind(x, x)[0] == "identity"):
            continue
        if not any(x in cov.get(c, set()) for c in check_classes):
            classes = " or ".join(check_classes)
            errors.append(f"{name}: no coverage row has a {classes} node over a {x} operand")
    for x in f:
        if x in NS and name in PRECISION:
            held = cov.get("#bands", {})
            seen = set().union(*(held.get((name, c, x), set()) for c in check_classes))
            missing = [b[1:] for b in PRECISION_BANDS if b not in seen]
            if missing:
                errors.append(
                    f"{name}: its answer over {x} depends on the precision, and no coverage row"
                    f" holds its {PRECISION[name][1]} call over a column of precision"
                    f" {', '.join(missing)}: mark it {x}^"
                )
    for x in partial:
        if x not in t:
            errors.append(f"{name}: type {x} fused in part is not among its types")
        if x in f:
            errors.append(f"{name}: type {x} is both fused and fused in part")
        if not any(x in cov.get(c, set()) for c in check_classes):
            classes = " or ".join(check_classes)
            errors.append(f"{name}: no coverage row has a {classes} node over a {x} operand")
    # A type that Spark takes under one ANSI setting alone is admitted, and a claim over it owes
    # the other setting: a kernel that declines there by name, and the test of that decline,
    # which the note names by its suite and its name (names_decline).
    for x in [*f, *partial]:
        for setting, clause in one.get(x, []):
            if not names_decline(note, setting):
                errors.append(
                    f"{name}: {clause}, so a fused claim over {x} needs a kernel that declines"
                    f" under {setting} by name and a test of that decline: name the test in the"
                    f' note as "declines under {setting}: <suite>, <test>"'
                )
    if need not in NEEDS:
        errors.append(f"{name}: unknown need {need!r}")
    # A curated line's need leaves out the nanosecond types, which owe_nanos() adds, so an answer
    # of Spark's that moves rewrites no line.
    own = ([x for x in t if x not in NS] or t) if asked else t
    own_fused = [x for x in f if x in own or x not in NS]
    if (need == "done") != (set(own_fused) == set(own)):
        errors.append(f"{name}: need {need} disagrees with fused {own_fused} of {own}")
    if own != t:
        need, rows, note = owe_nanos(name, t, f, need, rows, note, owners, errors)
    lanes = [x for x in ORDER if x in NEW and (x in t or x in res)]
    return [
        name,
        cls,
        section,
        "in",
        "; ".join(
            ([f"declined {','.join(declined)}: {DECLINED}"] if declined else [])
            + ["Spark rejects " + r for r in rejected]
            + [clause for x in NS for _, clause in one.get(x, [])]
        ),
        ",".join(t),
        ",".join(res),
        ",".join(f),
        ",".join(lanes),
        need,
        rows,
        note,
        ",".join(partial),
    ]


HEADER = [
    "name",
    "class",
    "section",
    "scope",
    "reason",
    "types",
    "result",
    "fused_today",
    "new_lanes",
    "need",
    "rows",
    "note",
    "fused_in_part",
]


def render_rows(header, rows):
    return "\n".join("\t".join(r) for r in [header] + rows) + "\n"


def render(out):
    return render_rows(HEADER, out)


def decimal_representations():
    """The representations of `dec` each Catalyst class has a coverage row for: "long" where a row
    reads a column of precision 18 or less, "pair" where it reads one above (the lane pair).
    The census holds one `dec` type, so this is read off the columns a row names: a row that reads
    both counts for both, which over-credits the pair by the rows that mix them."""
    data = json.loads(read(COVERAGE))
    precision = {}
    for name, sql_type in data["columns"].items():
        m = re.match(r"decimal\((\d+)", sql_type)
        if m:
            precision[name] = int(m.group(1))
    reps = collections.defaultdict(set)
    for row in data["expressions"]:
        read_cols = {
            p
            for n, p in precision.items()
            if re.search(
                r"(?<![A-Za-z0-9_])" + re.escape(n) + r"(?![A-Za-z0-9_])", row["executable"]
            )
        }
        if not read_cols:
            continue
        found = {"long" if p <= 18 else "pair" for p in read_cols}
        for operand in row["operands"]:
            cls, t = operand.split(":")
            if t == "dec":
                reps[cls] |= found
    return reps


def decimal_representation_lines(scoped):
    """The summary lines that split the `dec` entries by the band of the coverage rows that
    exercise them: an entry counts for a band when a coverage row of one of the classes its claim
    is checked against (`check_cls_of`) reads a decimal column of that band. This is evidence of
    coverage, not of fusion: the census holds one `dec` type, so a fused claim does not say which
    representation it covers, and a row that reads both bands credits both."""
    reps = decimal_representations()
    admitted = [r for r in scoped if "dec" in r[5].split(",")]
    lines = ["decimal entries with a coverage row that reads a decimal column of the band:"]
    for rep, label in (("long", "up to 18, an unscaled long"), ("pair", "above 18, a lane pair")):
        n = sum(
            1 for r in admitted if any(rep in reps.get(c, set()) for c in check_cls_of(r[0], r[1]))
        )
        lines.append(f"  {label:28s} {n:4d} / {len(admitted)}")
    return lines


# The entries whose answer over a nanosecond timestamp depends on the type's precision. For
# each: the spellings of its call in SQL, the keyword its first argument must be for the answer
# to depend on the precision, the position of its timestamp argument, and what reads the
# precision in Spark. Every other entry reads the two words alone, so a kernel at one precision
# is the kernel at all three. A fused claim of a listed entry needs, for each precision 7, 8 and
# 9, a coverage row that holds such a call over a column of that precision (nanos_bands;
# m9/VARKA-660.md 4.4); until then it is fused in part. A coverage row is also a query of the
# coverage differential, so such a call is run against Spark's row path.
PRECISION = {
    # SqlBaseParser.g4, #timestampadd: name=(TIMESTAMPADD | DATEADD | DATE_ADD), unit=datetimeUnit.
    "timestampadd": (
        ("timestampadd", "dateadd", "date_add"),
        "NANOSECOND",
        2,
        "the NANOSECOND unit floors the sum to the type's step (DateTimeUtils.timestampAddNanos)",
    ),
}
PRECISION_BANDS = ("p7", "p8", "p9")
# A nanosecond type with its precision, as a cast's target is written in a coverage row's SQL.
CAST_TARGET = re.compile(r"timestamp_(ntz|ltz)\s*\(\s*([789])\s*\)", re.IGNORECASE)


def reads_precision(src, dst):
    """Whether a cast's answer depends on the target's precision: a nanosecond target, from a
    source that can hold digits below its step, which are TIME and the nanosecond types. Such a
    pair counts fused only with a coverage row that casts to each precision (cast_bands).

    >>> # Fault: a pair that reads the precision left out of the band, or one that does not in it.
    >>> [(s, d) for s in ORDER for d in ORDER if reads_precision(s, d)]
    [('time', 'ntz_ns'), ('time', 'ltz_ns'), ('ntz_ns', 'ntz_ns'), ('ntz_ns', 'ltz_ns'), \
('ltz_ns', 'ntz_ns'), ('ltz_ns', 'ltz_ns')]
    """
    return dst in NS and src in ("time", *NS)


def sql_code(sql):
    r"""A coverage row's SQL with its string literals and its comments blanked, so that a word
    inside one is no code. A doubled quote and a backslash escape stay inside a literal, and in a
    raw literal, R'...', a backslash is a character. Two forms of SqlBaseLexer.g4 are not read: a
    $$...$$ string and a comment inside a comment.

    >>> sql_code("f(a, 'it''s NANOSECOND') > b").split()  # fault: a string read as code
    ['f(a,', ')', '>', 'b']
    >>> sql_code("a /* NANOSECOND */ > b -- NANOSECOND").split()  # fault: a comment read as code
    ['a', '>', 'b']
    >>> sql_code(r"f('it\'s NANOSECOND', a)").split()  # fault: a string ended at an escaped quote
    ['f(', ',', 'a)']
    >>> sql_code(r"f(R'\', a, 'b')").split()  # fault: a raw string's backslash read as an escape
    ['f(', ',', 'a,', ')']
    """
    literal = r"""\b[rR]'[^']*'|\b[rR]"[^"]*"|'(?:[^'\\]|\\.|'')*'|"(?:[^"\\]|\\.|"")*\""""
    return re.sub(literal + r"|/\*.*?\*/|--[^\n]*", " ", sql, flags=re.DOTALL)


def sql_calls(code, names):
    """The calls of the functions `names` in `code` (sql_code's result), in any case and at any
    depth: (name in lower case, the call's arguments). A call whose brackets do not close is
    left out.

    >>> # Faults: a split at a nested call's comma; a nested or a mixed-case call missed; a call
    >>> # that does not close kept.
    >>> sql_calls("g(TimestampAdd(HOUR, f(i, 1), n7)) > dateadd(DAY, 1, d", ("timestampadd",
    ...           "dateadd"))
    [('timestampadd', ['HOUR', 'f(i, 1)', 'n7'])]
    """
    out = []
    for m in re.finditer(r"\b(" + "|".join(names) + r")\s*\(", code, re.IGNORECASE):
        depth, start, args = 1, m.end(), []
        for i in range(m.end(), len(code)):
            if code[i] == "(":
                depth += 1
            elif code[i] == ")":
                depth -= 1
                if depth == 0:
                    out.append((m.group(1).lower(), args + [code[start:i].strip()]))
                    break
            elif code[i] == "," and depth == 1:
                args.append(code[start:i].strip())
                start = i + 1
    return out


def bare_column(text, columns):
    """The column `text` is, when it is one column's name and nothing more, with or without
    brackets around it; else None. An argument that is a cast or a call or a sum has a type the
    census does not know, so it is no column here.

    >>> # Faults: a bracketed column refused; a sum or a call taken for the column inside it.
    >>> [bare_column(t, {"n7", "i"}) for t in ("n7", " ( n7 ) ", "n7 + i", "f(n7)", "x")]
    ['n7', 'n7', None, None, None]
    """
    name = text.strip()
    while name.startswith("(") and name.endswith(")"):
        name = name[1:-1].strip()
    return name if name in columns else None


def nanos_bands(data):
    """Per listed entry, Catalyst class and nanosecond type, the precisions at which a coverage
    row shows the entry's dependence: {(entry, class, type): {"p7", ...}}. A precision counts
    when the row's SQL, its strings and comments apart, holds a call of the entry (PRECISION's
    spellings, in any case) whose first argument is the keyword and whose timestamp argument is
    a bare column of that precision. The class is an operand of the row that takes the
    column's type. Any other row counts for nothing, and so does any other argument: a cast, a
    call or a sum in the timestamp's place has a precision the census does not know.

    >>> def bands(*sqls):
    ...     data = {"columns": {"n7": "timestamp_ntz(7)", "n8": "timestamp_ntz(8)",
    ...                         "n9": "timestamp_ntz(9)", "i": "bigint"},
    ...             "expressions": [{"executable": s, "operands": ["TimestampAdd:ntz_ns"]}
    ...                             for s in sqls]}
    ...     return sorted(nanos_bands(data).get(("timestampadd", "TimestampAdd", "ntz_ns"), ()))
    >>> bands("concat('timestampadd(NANOSECOND, i, n7)', 'x') = 'x'")  # fault: a call in a string
    []
    >>> bands("n7 = n7 /* timestampadd(NANOSECOND, i, n7) */")  # fault: a call in a comment
    []
    >>> # Fault: a call of another unit counted.
    >>> bands("timestampadd(NANOSECOND, i, n9) > timestampadd(HOUR, i, n7)")
    ['p9']
    >>> bands("timestampadd(NANOSECOND, i, n9) = n7")  # fault: a column outside the call counted
    ['p9']
    >>> # Fault: the column inside a cast, or inside another call, taken for the argument.
    >>> bands("timestampadd(NANOSECOND, i, CAST(n9 AS TIMESTAMP_NTZ(7)))")
    []
    >>> bands("timestampadd(NANOSECOND, i, timestampadd(HOUR, i, n7))")
    []
    >>> # Fault: a call Spark takes refused, for its spelling, case, nesting or brackets.
    >>> bands("timestampadd(nanosecond, i, n7)", "date_trunc('DAY', DateAdd(NANOSECOND, i, n8))",
    ...       "DATE_ADD(NANOSECOND, 0, (n9))")
    ['p7', 'p8', 'p9']
    """
    columns = {n: column_type(t) for n, t in data["columns"].items()}
    columns = {n: tb for n, tb in columns.items() if tb[0] in NS}
    bands = collections.defaultdict(set)
    for row in data["expressions"]:
        code = sql_code(row["executable"])
        for entry, (names, keyword, at, _) in PRECISION.items():
            for _, args in sql_calls(code, names):
                column = bare_column(args[at], columns) if len(args) > at else None
                if column is None or args[0].upper() != keyword:
                    continue
                t, band = columns[column]
                for operand in row["operands"]:
                    cls, takes = operand.split(":")
                    if takes == t:
                        bands[(entry, cls, t)].add(band)
    return bands


def cast_bands(data):
    """Per cast pair that reads its target's precision, the precisions the coverage rows cast
    to: {(from, to): {"p7", ...}}. A precision counts when the row performs the pair's cast (its
    `casts`) and its SQL, its strings and comments apart, holds a cast written CAST(x AS T),
    TRY_CAST(x AS T) or x::T, where T is the target type at that precision and x is a bare
    column of the pair's source type. A cast of another source, a typed literal, a cast the
    analyzer adds and a cast of anything but a column count for nothing. So does a cast that
    can floor no value: to 7 or 8 from a column with no more digits than that, and to the
    column's own type and precision, which the analyzer removes.

    >>> def bands(sql, *casts):
    ...     data = {"columns": {"t": "time(9)", "u": "time", "d": "date", "n9": "timestamp_ntz(9)"},
    ...             "expressions": [{"executable": sql, "casts": [c + ":ansi" for c in casts]}]}
    ...     return {k: sorted(v) for k, v in cast_bands(data).items()}
    >>> # Fault: a cast in a string counted.
    >>> bands("CAST(t AS TIMESTAMP_NTZ(9)) <> 'CAST(t AS TIMESTAMP_NTZ(7))'", "time>ntz_ns")
    {('time', 'ntz_ns'): ['p9']}
    >>> # Fault: a cast credited to another source the row casts.
    >>> bands("CAST(t AS TIMESTAMP_NTZ(9)) = CAST(n9 AS TIMESTAMP_NTZ(7))", "time>ntz_ns",
    ...       "ntz_ns>ntz_ns")
    {('time', 'ntz_ns'): ['p9'], ('ntz_ns', 'ntz_ns'): ['p7']}
    >>> # Fault: a band for a pair that reads no precision.
    >>> bands("CAST(t AS TIMESTAMP_NTZ(8)) = CAST(d AS TIMESTAMP_NTZ(9))", "time>ntz_ns",
    ...       "date>ntz_ns")
    {('time', 'ntz_ns'): ['p8']}
    >>> # Fault: a typed literal's precision counted.
    >>> bands("CAST(t AS TIMESTAMP_NTZ(9)) < TIMESTAMP_NTZ(8) '2020-01-01'", "time>ntz_ns")
    {('time', 'ntz_ns'): ['p9']}
    >>> # Fault: a cast Spark takes refused, for its form, its case, its spaces or its brackets.
    >>> bands("t::TIMESTAMP_NTZ(8) < try_cast((t) AS timestamp_ntz ( 7 ))", "time>ntz_ns")
    {('time', 'ntz_ns'): ['p7', 'p8']}
    >>> # Fault: a cast that is not among the row's `casts` counted.
    >>> bands("CAST(t AS TIMESTAMP_LTZ(7)) IS NULL", "time>ntz_ns")
    {}
    >>> # Fault: a cast that the analyzer removes counted.
    >>> bands("CAST(n9 AS TIMESTAMP_NTZ(9)) = CAST(n9 AS TIMESTAMP_NTZ(7))", "ntz_ns>ntz_ns")
    {('ntz_ns', 'ntz_ns'): ['p7']}
    >>> # Fault: a precision shown by a column with no digit below it, here a TIME(6).
    >>> bands("CAST(u AS TIMESTAMP_NTZ(8)) = CAST(u AS TIMESTAMP_NTZ(9))", "time>ntz_ns")
    {('time', 'ntz_ns'): ['p9']}
    >>> # Fault: a function that is no cast, or a cast of a sum, counted.
    >>> bands("to_timestamp_ntz(t, 7) = n9 OR CAST(n9 + t AS TIMESTAMP_NTZ(7)) = n9",
    ...       "time>ntz_ns", "ntz_ns>ntz_ns")
    {}
    """
    columns = {n: column_type(t)[0] for n, t in data["columns"].items()}
    # A type that is written with no precision has 6, as TIME does.
    digits = {n: re.search(r"\((\d)\)", t) for n, t in data["columns"].items()}
    digits = {n: int(m.group(1)) if m else 6 for n, m in digits.items()}
    bands = collections.defaultdict(set)
    for row in data["expressions"]:
        code = sql_code(row["executable"])
        found = []
        for _, args in sql_calls(code, ("cast", "try_cast")):
            parts = re.split(r"\s+AS\s+", args[0], flags=re.IGNORECASE) if len(args) == 1 else []
            if len(parts) == 2:
                found.append(parts)
        found += re.findall(r"(\w+)\s*::\s*(timestamp_(?:ntz|ltz)\s*\(\s*[789]\s*\))", code, re.I)
        performed = {tuple(cast.split(":")[0].split(">")) for cast in row["casts"]}
        for operand, target in found:
            m = CAST_TARGET.fullmatch(target.strip())
            column = bare_column(operand, columns)
            if m and column:
                src, dst, to = columns[column], m.group(1).lower() + "_ns", int(m.group(2))
                floors = digits[column] > to
                if to == 9:  # nothing is below its step: any cast shows it but an identity
                    floors = (src, digits[column]) != (dst, to)
                if reads_precision(src, dst) and (src, dst) in performed and floors:
                    bands[(src, dst)].add(f"p{to}")
    return bands


def precision_lines(scoped, data):
    """The summary lines of what depends on the precision: for each nanosecond type, how many
    listed entries have a matching row of the coverage table `data` at every precision, and how
    many of the cast pairs that read their target's precision have one.

    >>> def lines(*precisions):
    ...     data = {"columns": {f"n{p}": f"timestamp_ntz({p})" for p in "789"} | {"t": "time(9)"}}
    ...     sql = "timestampadd(NANOSECOND, 5, n{0}) > CAST(t AS TIMESTAMP_NTZ({0}))"
    ...     data["expressions"] = [{"executable": sql.format(p), "casts": ["time>ntz_ns:ansi"],
    ...                             "operands": ["TimestampAdd:ntz_ns"]} for p in precisions]
    ...     entry = ["timestampadd", "TimestampAdd", "", "in", "", "ntz,ntz_ns,ltz_ns"]
    ...     return [line.split()[-3] for line in precision_lines([entry], data)[1:]]
    >>> lines(7, 9)  # fault: an entry or a pair counted with a precision missing
    ['0', '0', '0']
    >>> lines(7, 8, 9)  # faults: a whole one not counted; one type's rows counted for the other
    ['1', '0', '1']
    """
    bands, casts = nanos_bands(data), cast_bands(data)
    every = set(PRECISION_BANDS)
    lines = ["nanosecond entries and cast pairs whose answer depends on the precision, with a"]
    lines[0] += " matching coverage row at each of 7, 8 and 9:"
    for t in NS:
        held = [r for r in scoped if r[0] in PRECISION and t in r[5].split(",")]
        n = sum(
            1
            for r in held
            if any(bands.get((r[0], c, t), set()) >= every for c in check_cls_of(r[0], r[1]))
        )
        lines.append(f"  {t:28s} {n:4d} / {len(held)}")
    pairs = [(s, d) for s in ORDER for d in ORDER if reads_precision(s, d)]
    n = sum(casts.get(pair, set()) >= every for pair in pairs)
    lines.append(f"  {'cast pairs':28s} {n:4d} / {len(pairs)}")
    return lines


def pair_counts(scoped):
    """The (entry, type) pairs of the in-scope rows, per type: (admitted, fused today), each a
    Counter. The summary's "pairs by type" and the support table's by-type columns read this."""
    pairs = [(r, t) for r in scoped for t in r[5].split(",") if t]
    admitted = collections.Counter(t for _, t in pairs)
    fused = collections.Counter(t for r, t in pairs if t in r[7].split(","))
    return admitted, fused


def summary(out, milestone=MILESTONE, bands=True):
    """The counts of a census's rows. `bands` adds the decimal and the nanosecond lines, which
    read today's coverage table and so are left out of a closed milestone's summary."""
    registered = [r for r in out if not r[2].startswith("implicit")]
    lines = []
    sections = collections.Counter(r[2] for r in registered)
    ins = collections.Counter(r[2] for r in out if r[3] == "in")
    lines.append(f"registered names: {len(registered)}, in {len(sections)} sections")
    lines.append(f"distinct registered classes: {len({r[1] for r in registered})}")
    implicit = [r for r in out if r[2].startswith("implicit")]
    lines.append(f"implicit operators: {len(implicit)}")
    scoped = [r for r in out if r[3] == "in"]
    lines.append(f"in scope: {len(scoped)} entries ({len({r[1] for r in scoped})} classes)")
    lines.append("")
    lines.append("section: registered / in scope")
    for s, n in sections.items():
        lines.append(f"  {s}: {n} / {ins.get(s, 0)}")
    implicit_in = [r for r in implicit if r[3] == "in"]
    lines.append(f"  implicit: {len(implicit)} / {len(implicit_in)}")
    lines.append("")
    reasons = collections.Counter(r[4] for r in out if r[3] == "out")
    lines.append("excluded, by reason:")
    for reason, n in reasons.most_common():
        lines.append(f"  {n:4d}  {reason}")
    lines.append("")
    need = collections.Counter(r[9] for r in scoped)
    lines.append("in scope, by need: " + ", ".join(f"{k} {need.get(k, 0)}" for k in NEEDS))
    per_type, per_type_fused = pair_counts(scoped)
    total, total_fused = sum(per_type.values()), sum(per_type_fused.values())
    lines.append(f"(entry, type) pairs: {total}, fused today {total_fused}")
    lines.append("pairs by type (fused today / admitted):")
    for t in milestone.types:
        tag = "new" if t in milestone.new else "existing"
        lines.append(f"  {t:7s} {tag:8s} {per_type_fused.get(t, 0):4d} / {per_type.get(t, 0)}")
    if bands:
        lines.extend(decimal_representation_lines(scoped))
        lines.extend(precision_lines(scoped, json.loads(read(COVERAGE))))
    full = [r for r in scoped if r[9] == "done"]
    lines.append(f"entries fused for every admitted type: {len(full)}")
    some = [r for r in scoped if r[7]]
    lines.append(f"entries fused for at least one type: {len(some)}")
    return "\n".join(lines) + "\n"


# ---- the cast matrix ----------------------------------------------------------------------

CASTS_OUT = MILESTONE.path("casts.tsv")
INTEGRAL = ["byte", "short", "int", "bigint"]
NUMERIC = INTEGRAL + ["float", "double", "dec"]
WIDTH = {"byte": 8, "short": 16, "int": 32, "bigint": 64}
# Exactly representable integers: a float holds 24 bits, a double 53.
MANTISSA = {"float": 24, "double": 53}


def legal(src, dst):
    """(LEGACY, ANSI) legality, transcribed from Cast.canCast and Cast.canAnsiCast for the type
    set; TRY follows Cast.canTryCast, which for atomic types is canAnsiCast. The census's own
    check is row 328: a suite holds this function's answers to Cast's over every pair.

    >>> [legal("ltz", t) for t in ("bool", "int", "date", "ym", "ltz")]
    [(True, False), (True, True), (True, True), (False, False), (True, True)]
    >>> types = M8_TYPES + ["ltz"]
    >>> sum(any(legal(a, b)) for a in types for b in types if "ltz" in (a, b))
    23
    >>> sum(legal(a, b)[1] for a in types for b in types if "ltz" in (a, b))
    21
    >>> [legal(NS[0], t) for t in ("int", "bool", "dt", "date", "time", "ltz", NS[-1], NS[0])]
    [(False, False), (False, False), (False, False), (True, True), (True, True), (True, True), \
(True, True), (True, True)]
    >>> types = M8_TYPES + ["ltz"] + NS
    >>> sum(all(legal(a, b)) for a in types for b in types if {a, b} & set(NS))
    20
    """
    if src == dst:
        return True, True
    num = NUMERIC
    if src in NS or dst in NS:
        other = dst if src in NS else src
        # A nanosecond timestamp casts to and from DATE, TIME and the four timestamps, in every
        # mode alike; to no number, BOOLEAN or interval.
        ok = other in NS + ["date", "ntz", "time", "ltz"]
        return ok, ok
    if "ltz" in (src, dst):
        other = dst if src == "ltz" else src
        zoned = num + ["date", "ntz", "time"]
        # TIMESTAMP with BOOLEAN, either way, is canCast's alone.
        return other in zoned + ["bool"], other in zoned
    legacy = (
        (dst == "bool" and (src in num or src == "date"))
        or (src == "bool" and dst in num)
        or (src in num and dst in num)
        or (src == "date" and dst in num)
        or (src == "date" and dst == "ntz")
        or (src == "ntz" and dst == "date")
        or (src == "time" and dst in INTEGRAL + ["dec", "ntz"])
        or (src == "ntz" and dst == "time")
        or (src in ("ym", "dt") and dst in INTEGRAL + ["dec"])
        or (src in INTEGRAL + ["dec"] and dst in ("ym", "dt"))
    )
    ansi = (
        (dst == "bool" and src in num)
        or (src == "bool" and dst in num)
        or (src in num and dst in num)
        or (src == "date" and dst == "ntz")
        or (src == "ntz" and dst == "date")
        or (src == "time" and dst in INTEGRAL + ["dec", "ntz"])
        or (src == "ntz" and dst == "time")
        or (src in ("ym", "dt") and dst in INTEGRAL + ["dec"])
        or (src in INTEGRAL + ["dec"] and dst in ("ym", "dt"))
    )
    return legacy, ansi


def cast_kind(src, dst):
    """What the cast does to a value: the class the matrix in m8/PLAN.md 2.2 sorts it into."""
    if src == dst:
        if src == "ym":
            return (
                "relabel or unit narrowing",
                "MONTH end field keeps the count; YEAR divides by 12",
            )
        if src == "dt":
            return "relabel or unit narrowing", "SECOND end field keeps the micros; coarser divides"
        if src == "time":
            return "relabel or truncation", "wider precision keeps the nanos; narrower floors"
        if src in NS:
            return (
                "relabel or truncation",
                "a wider precision keeps the nanoseconds; a narrower one floors them to its step",
            )
        if src == "dec":
            return "rescale", "scale up multiplies by 10^k; scale down rounds HALF_UP; overflow"
        return "identity", ""
    if src in NS or dst in NS:
        return ns_cast_kind(src, dst)
    if "ltz" in (src, dst):
        return ltz_cast_kind(src, dst)
    if dst == "bool":
        if src == "date":
            return "always null", "LEGACY returns null for every date"
        return "test", "x != 0 (a NaN is true)"
    if src == "bool":
        return "select", "1 or 0; DECIMAL(p, s) with p = s overflows"
    if src == "date" and dst in NUMERIC:
        return "always null", "LEGACY returns null for every date"
    if src in INTEGRAL and dst in INTEGRAL:
        if WIDTH[dst] > WIDTH[src]:
            return "widening", "sign extension, exact"
        return "narrowing", "LEGACY wraps; ANSI raises CAST_OVERFLOW; TRY nulls"
    if src in INTEGRAL and dst in MANTISSA:
        if WIDTH[src] < MANTISSA[dst]:
            return "widening", "exact"
        return "rounding", "round to nearest even, as the JVM converts; no error"
    if src in MANTISSA and dst in MANTISSA:
        if src == "float":
            return "widening", "exact"
        return "rounding", "round to nearest even; overflow to infinity, no error"
    if src in MANTISSA and dst in INTEGRAL:
        if dst == "bigint":
            note = (
                "LEGACY saturates, NaN to 0; ANSI and TRY range-check on the double against"
                " Long.MaxValue.toDouble, which is 2^63, so 2^63 passes and saturates; NaN raises"
                " or nulls"
            )
        elif dst == "int":
            note = (
                "LEGACY saturates, NaN to 0; ANSI and TRY range-check on the double against"
                " 2^31 - 1 exactly; NaN raises or nulls"
            )
        else:
            note = (
                "LEGACY saturates to int then wraps; ANSI and TRY range-check, NaN raises or nulls"
            )
        return "truncation", note
    if src in INTEGRAL and dst == "dec":
        return (
            "scale up",
            "exact; overflow past p - s digits: LEGACY null, ANSI NUMERIC_VALUE_OUT_OF_RANGE",
        )
    if src == "dec" and dst == "bigint":
        return (
            "truncation",
            "toward zero, exact; LEGACY keeps the low bits, ANSI raises CAST_OVERFLOW",
        )
    if src == "dec" and dst in INTEGRAL:
        return (
            "truncation",
            "toward zero; LEGACY exact, keeping the low bits; ANSI and TRY range-check the"
            " truncated value exactly at every precision (Decimal.roundToNumeric, over a"
            " long-backed and a BigDecimal-backed value alike)",
        )
    if src == "dec" and dst == "double":
        return (
            "rounding",
            "BigDecimal.doubleValue: at scale 0 one conversion of the unscaled long, and at scale"
            " 1 or more one division of two exact doubles up to precision 15; the exact arm (366)"
            " past 15",
        )
    if src == "dec" and dst == "float":
        return (
            "rounding",
            "BigDecimal.floatValue: at scale 0 one conversion of the unscaled long, and at scale"
            " 1 or more the exact double quotient narrowed once up to precision 7; round-to-odd"
            " or the exact arm (366) past 7",
        )
    if src in MANTISSA and dst == "dec":
        return (
            "shortest digits",
            "Decimal(double) is the double's shortest decimal: a lanewise guard from the rounding"
            " interval and an integer arm in lanes, the exact shortest-digits path for the rest"
            " (346)",
        )
    if src == "date" and dst == "ntz":
        return (
            "scale up",
            "days times micros per day; past 106,751,991 days multiplyExact raises under LEGACY"
            " and ANSI, TRY nulls",
        )
    if src == "ntz" and dst == "date":
        return "floor division", "floorDiv by micros per day, exact"
    if src == "ntz" and dst == "time":
        return "floor modulo", "floorMod by micros per day, to nanos, truncated to the precision"
    if src == "time" and dst == "ntz":
        return (
            "session date",
            "the date comes from CURRENT_DATE, a literal after ComputeCurrentTime",
        )
    if src == "time" and dst in INTEGRAL:
        return "floor division", "floorDiv by nanos per second; narrower targets range-check"
    if src == "time" and dst == "dec":
        return "rescale", "nanos as DECIMAL(14, 9), HALF_UP to the target scale"
    if src in ("ym", "dt") and dst in INTEGRAL:
        return (
            "unit division",
            "truncating division by the end field's unit; narrower targets check",
        )
    if src == "ym" and dst == "dec":
        return "unit division", "the month count divided to the end field's unit, truncating"
    if src == "dt" and dst == "dec":
        return "unit division", "to the end field's unit; a SECOND end keeps six decimals"
    if src in ("byte", "short") and dst in ("ym", "dt"):
        return "scale up", "times the unit, exact: no value of the source overflows"
    if src == "int" and dst == "ym":
        return (
            "scale up",
            "times the unit; a YEAR end overflows past 178,956,970 (multiplyExact in int): raises"
            " under LEGACY and ANSI, TRY nulls; a MONTH end never",
        )
    if src == "int" and dst == "dt":
        return (
            "scale up",
            "times the unit; a DAY end overflows past 106,751,991: raises under LEGACY and ANSI,"
            " TRY nulls; the other ends never",
        )
    if src == "bigint" and dst == "ym":
        return (
            "scale up",
            "times the unit and narrowed to int (toIntExact); overflow raises under LEGACY and"
            " ANSI, TRY nulls",
        )
    if src == "bigint" and dst == "dt":
        return (
            "scale up",
            "times the unit in a long; overflow raises under LEGACY and ANSI, TRY nulls",
        )
    if src == "dec" and dst in ("ym", "dt"):
        return "rescale", "to the unit, HALF_UP; overflow raises under LEGACY and ANSI, TRY nulls"
    return "?", ""


def ns_cast_kind(src, dst):
    """cast_kind for a pair of two types with a nanosecond timestamp on one side or on both, from
    Cast.castToTimestampNTZNanos, castToTimestampLTZNanos and the nanosecond cases of
    castToTimestamp, castToTimestampNTZ, castToDate and castToTime. A value is two words: the
    microseconds, and the nanoseconds within the microsecond, 0 to 999. Only a cast to a
    nanosecond type reads a precision, the target's.

    >>> [ns_cast_kind(*p)[0] for p in (("ntz", NS[0]), (NS[-1], "ltz"), (NS[0], NS[-1]))]
    ['widening', 'floor division', 'local to instant']
    >>> cast_kind("date", NS[-1])[0], cast_kind(NS[0], "time")[0], cast_kind("time", NS[0])[0]
    ('local to instant', 'floor modulo', 'session date')
    """
    zoned = (src in LTZ_KIND) != (dst in LTZ_KIND)
    if src == "time":
        return (
            "session date",
            "the date comes from CURRENT_DATE in the session zone, a literal after"
            " ComputeCurrentTime; the nanoseconds of the day are floored to the target precision"
            + ("; then local to instant" if zoned else ""),
        )
    if dst == "time":
        if zoned:
            return (
                "instant to local",
                "the local time of day in the session zone, in nanoseconds, truncated to the"
                " precision",
            )
        return (
            "floor modulo",
            "floorMod of the microsecond word by micros per day, to nanos, plus the second word;"
            " truncated to the precision",
        )
    if src == "date":
        if zoned:
            return (
                "local to instant",
                "midnight of the day in the session zone, with a second word of zero; a midnight"
                " inside a gap takes the gap's end (daysToMicros)",
            )
        return (
            "scale up",
            "days times micros per day, with a second word of zero; the overflow is DATE to"
            " TIMESTAMP_NTZ's",
        )
    if dst == "date":
        if zoned:
            return (
                "instant to local",
                "the local date of the microsecond word in the session zone (microsToDays)",
            )
        return "floor division", "floorDiv of the microsecond word by micros per day, exact"
    if zoned:
        way = "local to instant" if dst in LTZ_KIND else "instant to local"
        if src in NS and dst in NS:
            words = "the second word floored to the target precision"
        else:
            words = "a second word of zero" if dst in NS else "the second word dropped"
        return way, "the microsecond word converted in the session zone (convertTz); " + words
    if dst in NS:
        return "widening", "the microseconds, with a second word of zero: exact"
    return (
        "floor division",
        "the microsecond word alone: the floor of the nanoseconds by a thousand, exact in every"
        " mode",
    )


def ltz_cast_kind(src, dst):
    """cast_kind for a pair with TIMESTAMP_LTZ on one side, from Cast.castToTimestamp and the
    TimestampType case of each other castTo method. A pair with DATE, TIMESTAMP_NTZ or TIME
    reads the session time zone; the sixteen with a number or a BOOLEAN read none.

    >>> ltz_cast_kind("date", "ltz")[0], cast_kind("date", "ltz")[0], cast_kind("ltz", "int")[0]
    ('local to instant', 'local to instant', 'floor division')
    """
    if src == "bool":
        return "select", "1 microsecond or 0"
    if src in INTEGRAL:
        return (
            "scale up",
            "seconds times a million by TimeUnit.SECONDS.toMicros, which saturates at a long's"
            " ends: no error in any mode",
        )
    if src in MANTISSA:
        return (
            "truncation",
            "seconds times a million in double, truncated toward zero; LEGACY saturates and"
            " nulls a NaN or an infinity; ANSI and TRY range-check the product and reject a NaN"
            " or an infinity",
        )
    if src == "dec":
        return (
            "scale up",
            "seconds times a million, then BigDecimal.longValue: what is below a microsecond"
            " is dropped and a product past a long keeps its low 64 bits, in every mode",
        )
    if src == "date":
        return (
            "local to instant",
            "midnight of the day in the session zone; a midnight inside a gap takes the gap's"
            " end (daysToMicros)",
        )
    if src == "ntz":
        return (
            "local to instant",
            "the local time in the session zone: the earlier offset in an overlap, a time in a"
            " gap moved later by the gap's length (convertTz)",
        )
    if src == "time":
        return (
            "session date",
            "the date comes from CURRENT_DATE in the session zone, a literal after"
            " ComputeCurrentTime; then local to instant",
        )
    if dst == "bool":
        return "test", "t != 0"
    if dst == "bigint":
        return "floor division", "floorDiv of the microseconds by a million, exact"
    if dst in INTEGRAL:
        return (
            "floor division",
            "floorDiv of the microseconds by a million, then a range check: LEGACY and TRY null,"
            " ANSI raises CAST_OVERFLOW",
        )
    if dst in MANTISSA:
        return (
            "rounding",
            "the microseconds divided by a million in double; FLOAT narrows that quotient",
        )
    if dst == "dec":
        return (
            "rescale",
            "the microseconds as DECIMAL(19, 6), HALF_UP to the target scale; overflow: LEGACY"
            " null, ANSI NUMERIC_VALUE_OUT_OF_RANGE",
        )
    if dst == "date":
        return (
            "instant to local",
            "the local date in the session zone: the instant plus the zone's offset,"
            " floor-divided by a day (microsToDays)",
        )
    if dst == "ntz":
        return "instant to local", "the instant plus the session zone's offset (convertTz)"
    if dst == "time":
        return (
            "instant to local",
            "the local time of day in the session zone, truncated to the precision",
        )
    return "?", ""


# The proof of a pair that reads the session time zone: the sweep over every zone the session can
# name, at each change of offset (m9/PLAN.md 2.2): from an instant to a local time, and back.
ZONE_PROOF = "zone sweep (VarkaZoneSweepSuite) over every zone's changes, and the fuzzer"
LOCAL_PROOF = "zone sweep (VarkaZoneLocalSweepSuite) over every zone's changes, and the fuzzer"


def cast_proof(src, dst):
    """How a pair is proven: exhaustion where the source has at most 32 bits; SMT for an integer
    rule over a 64-bit source; sampled regions and the fuzzer for a double source and for a
    64-bit source rounding to a floating type, which floating-point theory does not decide in
    useful time (VARKA-241.md); the sweep of every zone where the pair reads the session time
    zone, which no proof over one long decides."""
    if (src in LTZ_KIND) != (dst in LTZ_KIND) and {src, dst} & {"date", "ntz", "time", "ntz_ns"}:
        return LOCAL_PROOF if dst in LTZ_KIND else ZONE_PROOF
    if src in ("bool", "byte", "short", "int", "date", "ym", "float"):
        return "exhaustion"
    if src in ("bigint", "dt", "time", "ntz", "ltz", "dec", *NS) and dst not in ("float", "double"):
        return "SMT (dev/varka_prove.sh) for the integer rule, sampled regions and the fuzzer"
    return "sampled regions and the fuzzer"


def cast_rows(src, dst):
    lanes = {src, dst}
    # The nanosecond types' pairs are row 674's (m9/PLAN.md 3); the cast to the microseconds of
    # the same kind is row 699's first kernel over the two words.
    if lanes & set(NS):
        return "699,674" if (src, dst) in (("ntz_ns", "ntz"), ("ltz_ns", "ltz")) else "674"
    # TIMESTAMP_LTZ's pairs are row 669's (m9/PLAN.md 3), but the first kernel of each zone
    # conversion: the cast to DATE is row 657's, the casts from DATE and TIMESTAMP_NTZ row 690's.
    if "ltz" in lanes:
        if (src, dst) == ("ltz", "date"):
            return "657,669"
        return "690,669" if dst == "ltz" and src in ("date", "ntz") else "669"
    # A year-month interval's casts to a decimal are row 672's.
    if (src, dst) == ("ym", "dec"):
        return "672"
    # The other decimal and interval casts, and the coarser day-time interval casts, are row
    # 103's casts step (VARKA-103.md 8, settlement 5).
    if lanes in ({"dec", "ym"}, {"dec", "dt"}) or (src, dst) == ("dt", "dt"):
        return "103"
    if "dec" in lanes:
        if dst in ("byte", "short", "int"):
            return "350,364"
        if dst in ("float", "double"):
            return "350,364,366"
        if src in ("float", "double"):
            return "346,350,364"
        return "350,364"
    if lanes & {"float", "double"}:
        return "343"
    if lanes & {"ntz"}:
        return "338" if lanes <= {"date", "ntz"} else "340"
    if lanes <= set(INTEGRAL + ["bool"]):
        return "332,28" if lanes & {"bigint"} and lanes & {"byte", "short", "int"} else "332"
    if lanes & {"ym", "dt"}:
        return "103,332"
    # An identity is the optimizer's, and the register leaves it to this row (VARKA-332.md 0).
    if src == dst and src != "time":
        return "332"
    # A TIME to an integral type, its whole seconds of the day (m9/PLAN.md 2.7).
    if src == "time" and dst in INTEGRAL:
        return "659"
    # A TIME to a coarser TIME, a quotient and a product (VARKA-672.md 3.1, part c).
    if src == "time" and dst == "time":
        return "873"
    # A DATE to BOOLEAN or an integral type, null on every row under LEGACY: it stays declined.
    if src == "date" and dst in INTEGRAL + ["bool"]:
        return "873"
    return "unclaimed"


# What the compiler fuses, per form pair and mode: written by VarkaCastMatrixSuite, which compiles
# every legal cast between two forms of the census's types (each interval field range, three time
# precisions, two decimals, three precisions of each nanosecond timestamp) and fails when the
# compiler's answers move from the file (VARKA-486).
# casts.tsv's fused_today is derived from it, so a claim cannot drift from the compiler.
CASTS_FUSED = MILESTONE.path("casts_fused.tsv")
FUSED_MODES = ["legacy", "ansi", "try"]

# The pairs that fuse only inside another operator, never as a bare cast over a column, each with
# the coverage row that shows it. The probe must say the pair declines; one that starts to fuse
# bare leaves this list.
CONTEXT_CASTS = {
    # Empty since VARKA-332 (#1858) fused CAST(int AS INTERVAL DAY) bare and VARKA-360 (360b2) the
    # decimal rescale; a pair that fuses only inside another operator goes here again.
}

# The pairs that fuse only from a form the coverage table has no column of, so that no row over
# its columns can cast them as a plan does: the probe holds every form, and a row writing the cast
# over a literal shows nothing, since the optimizer folds it. A pair that LEGACY alone allows is
# here too, since the table resolves its rows under ANSI. Each must still fuse in the probe; one
# that a coverage row comes to cast leaves this list.
UNSHOWN_CASTS: dict[tuple[str, str], str] = {
    ("bool", "ltz"): "legal under LEGACY alone (row 669)",
    ("ltz", "bool"): "legal under LEGACY alone (row 669)",
    ("ntz_ns", "date"): "the table has no nanosecond column before row 699's part c",
    ("ntz_ns", "ntz"): "the table has no nanosecond column before row 699's part c",
    ("ntz_ns", "time"): "the table has no nanosecond column before row 699's part c",
    ("ntz_ns", "ltz"): "the table has no nanosecond column before row 699's part c",
    ("ltz_ns", "date"): "the table has no nanosecond column before row 699's part c",
    ("ltz_ns", "ntz"): "the table has no nanosecond column before row 699's part c",
    ("ltz_ns", "time"): "the table has no nanosecond column before row 699's part c",
    ("ltz_ns", "ltz"): "the table has no nanosecond column before row 699's part c",
    ("date", "ntz_ns"): "the table has no nanosecond column before row 699's part c",
    ("date", "ltz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ntz", "ntz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ntz", "ltz_ns"): "the table has no nanosecond column before row 699's part c",
    ("time", "ntz_ns"): "the table has no nanosecond column before row 699's part c",
    ("time", "ltz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ltz", "ntz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ltz", "ltz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ntz_ns", "ntz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ntz_ns", "ltz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ltz_ns", "ntz_ns"): "the table has no nanosecond column before row 699's part c",
    ("ltz_ns", "ltz_ns"): "the table has no nanosecond column before row 699's part c",
}


def casts_fused(root=ROOT):
    """Per (from, to) and per mode: how many of its form pairs are legal, and how many fuse.

    >>> import tempfile
    >>> with tempfile.TemporaryDirectory() as d:
    ...     path = os.path.join(d, CASTS_FUSED)
    ...     os.makedirs(os.path.dirname(path))
    ...     with open(path, "w") as f:
    ...         _ = f.write("from\\tto\\tfrom_type\\tto_type\\tlegacy\\tansi\\ttry\\n")
    ...         _ = f.write("ym\\tint\\tY\\tINT\\tfused\\tfused\\tfused\\n")
    ...         _ = f.write("ym\\tint\\tYM\\tINT\\tdeclined\\tdeclined\\tdeclined\\n")
    ...     casts_fused(d)
    {('ym', 'int'): ({'legacy': 2, 'ansi': 2, 'try': 2}, {'legacy': 1, 'ansi': 1, 'try': 1})}
    """
    out = {}
    with open(os.path.join(root, CASTS_FUSED), encoding="utf-8") as f:
        lines = f.read().splitlines()
    for line in lines[1:]:
        src, dst, _, _, *answers = line.split("\t")
        legal_forms, fused = out.get((src, dst), ({m: 0 for m in FUSED_MODES}, {}))
        fused = fused or dict.fromkeys(FUSED_MODES, 0)
        for mode, answer in zip(FUSED_MODES, answers):
            legal_forms[mode] += answer != "illegal"
            fused[mode] += answer == "fused"
        out[(src, dst)] = (legal_forms, fused)
    return out


def fused_cells(probe, src, dst):
    """casts.tsv's fused_today and fused_forms for one pair: the modes in which some form fuses,
    and "all" when every form legal in each of them fuses there, else how many do per mode
    ("2 of 3", or "LEGACY 2 of 3, ANSI 1 of 3" where the modes differ)."""
    if (src, dst) in CONTEXT_CASTS:
        return "", "context: " + CONTEXT_CASTS[(src, dst)]
    legal_forms, fused = probe.get((src, dst), ({}, {}))
    modes = [m for m in FUSED_MODES if fused.get(m)]
    if not modes:
        return "", ""
    if all(fused[m] == legal_forms[m] for m in modes):
        return ",".join(m.upper() for m in modes), "all"
    counts = {m: f"{fused[m]} of {legal_forms[m]}" for m in modes}
    forms = (
        next(iter(counts.values()))
        if len(set(counts.values())) == 1
        else ", ".join(f"{m.upper()} {c}" for m, c in counts.items())
    )
    return ",".join(m.upper() for m in modes), forms


# The mode a coverage row's cast runs in, to the legal() answer that admits it.
MODE_LEGAL = {"legacy": 0, "ansi": 1, "try": 1}


# The census types a kernel reads, from the registry's admission: an identity cast over any
# other is no fused pair, since its column does not load.
READ = {r["census"] for r in types_rows() if r["admission"] not in ("declined", "owed")}


def pair_credit(probe, cov, src, dst, modes, read=None):
    """How far the cast src -> dst fuses under the given modes: None where it is legal in none of
    them, "all" where every form legal in each mode that admits it fuses there and a coverage row
    casts it, "part" where some form fuses in some such mode and a coverage row casts it, else "".
    An identity (cast_kind's) over a type a kernel reads (`read`, by default READ) is "all" with no
    fused form and no coverage row: the analyzer removes it before a cast exists, so it never
    reaches Varka (the owner's decision, 11 November 2026); over a type no kernel reads it is "".
    A pair that fuses only inside another operator (CONTEXT_CASTS) is "".

    >>> probe = {("ym", "int"): ({"legacy": 3, "ansi": 3, "try": 3},
    ...                          {"legacy": 2, "ansi": 2, "try": 2}),
    ...          ("bool", "byte"): ({"legacy": 1, "ansi": 1, "try": 1},
    ...                             {"legacy": 1, "ansi": 1, "try": 1}),
    ...          ("byte", "int"): ({"legacy": 1, "ansi": 1, "try": 1},
    ...                            {"legacy": 1, "ansi": 0, "try": 0})}
    >>> cov = {"#casts": {("ym", "int", "ansi"), ("bool", "byte", "ansi"), ("byte", "int", "ansi")}}
    >>> [pair_credit(probe, cov, s, d, ("legacy", "ansi"))
    ...  for s, d in [("bool", "byte"), ("ym", "int"), ("byte", "int"), ("bool", "bool")]]
    ['all', 'part', 'part', 'all']
    >>> [pair_credit(probe, {"#casts": set()}, s, d, ("legacy", "ansi"))
    ...  for s, d in [("bool", "byte"), ("int", "int")]]
    ['', 'all']
    >>> pair_credit(probe, cov, "date", "int", ("try",)) is None
    True
    >>> pair_credit(probe, cov, "int", "int", ("ansi",), read={"date"})  # no kernel reads it
    ''
    >>> probe = {("time", "ntz_ns"): ({"ansi": 9}, {"ansi": 9})}  # every form fuses
    >>> cov = {"#casts": {("time", "ntz_ns", "ansi")}, "#cast_bands": {("time", "ntz_ns"): {"p9"}}}
    >>> pair_credit(probe, cov, "time", "ntz_ns", ("ansi",))  # fault: one precision is enough
    'part'
    >>> cov["#cast_bands"][("time", "ntz_ns")] = {"p7", "p8", "p9"}
    >>> pair_credit(probe, cov, "time", "ntz_ns", ("ansi",))  # fault: all three are not enough
    'all'
    """
    admitted = [m for m in modes if legal(src, dst)[MODE_LEGAL[m]]]
    if not admitted:
        return None
    shown = any((src, dst) == (s, d) for s, d, _ in cov["#casts"])
    if cast_kind(src, dst)[0] == "identity":
        return "all" if src in (READ if read is None else read) else ""
    if (src, dst) in CONTEXT_CASTS or not shown:
        return ""
    legal_forms, fused = probe.get((src, dst), ({}, {}))
    if all(0 < fused.get(m, 0) == legal_forms.get(m) for m in admitted):
        # A pair that reads its target's precision is fused only when a coverage row casts to
        # each precision: the probe compiles each form, and only a coverage row is run.
        cast_to = cov.get("#cast_bands", {}).get((src, dst), set())
        if reads_precision(src, dst) and not cast_to >= set(PRECISION_BANDS):
            return "part"
        return "all"
    return "part" if any(fused.get(m) for m in admitted) else ""


def matrix_fused(name, sources, probe, cov):
    """A cast entry's fused types, in the curated file's notation, derived from the compiler's
    cast matrix (casts_fused.tsv) rather than curated, so the credit cannot drift from it
    (VARKA-606). The entry counts by source type (m8/PLAN.md 2.1): a source counts fused when
    every pair from it the entry can run is "all" under the modes the entry runs in
    (CAST_ENTRY_MODES), and fused in part (`^`) when it is not but some such pair fuses at least
    in part. An alias runs one pair from each source, to its target; `cast` and `try_cast` run
    every legal pair from it. An identity counts fused (pair_credit), so an alias credits its own
    type, and the identity from a source neither blocks it for `cast` and `try_cast` nor, alone,
    marks it fused in part.

    >>> matrix_fused("tinyint", ["bool", "short", "int", "bigint", "float"], {
    ...     ("bool", "byte"): ({"legacy": 1, "ansi": 1}, {"legacy": 1, "ansi": 1}),
    ...     ("short", "byte"): ({"legacy": 1, "ansi": 1}, {"legacy": 1, "ansi": 0})},
    ...     {"#casts": {("bool", "byte", "ansi"), ("short", "byte", "ansi")}})
    'bool,short^'
    >>> matrix_fused("tinyint", ["byte"], {}, {"#casts": set()})  # its identity
    'byte'
    >>> matrix_fused("try_cast", ["bool"], {}, {"#casts": set()})
    ''
    """
    modes = CAST_ENTRY_MODES[name]
    dsts = [CAST_ALIASES[name]] if name in CAST_ALIASES else ORDER
    out = []
    for src in sources:
        credits = {dst: pair_credit(probe, cov, src, dst, modes) for dst in dsts}
        credits = {dst: c for dst, c in credits.items() if c is not None}
        if credits and all(c == "all" for c in credits.values()):
            out.append(src)
        elif any(c for dst, c in credits.items() if cast_kind(src, dst)[0] != "identity"):
            out.append(src + "^")
    return ",".join(out)


def cast_band_errors(cov, probe):
    """A pair that reads its target's precision, whose every form the compiler fuses in some mode
    and which a coverage row casts, has such a row at each precision (cast_bands). casts.tsv records
    the probe alone and calls the pair `all`, so without this rule nothing would fail.

    >>> def lacks(forms, *bands):
    ...     pair = ("time", "ntz_ns")
    ...     cov = {"#casts": {(*pair, "ansi")}, "#cast_bands": {pair: bands}}
    ...     found = cast_errors(cov, {pair: ({"ansi": 9}, {"ansi": forms})})
    ...     return [e.split(" and ")[1] for e in found if "every form" in e]
    >>> lacks(9, "p9")  # fault: a pair fused whole passes with a precision not shown
    ['no coverage row shows precision 7, 8']
    >>> lacks(9, "p7", "p8", "p9")  # fault: a pair shown at every precision fails
    []
    >>> lacks(3, "p9")  # fault: a pair fused in part is held to every precision
    []
    """
    errors = []
    for src, dst in sorted({(s, d) for s, d, _ in cov["#casts"] if reads_precision(s, d)}):
        shown = cov.get("#cast_bands", {}).get((src, dst), ())
        lacks = [b[1:] for b in PRECISION_BANDS if b not in shown]
        if lacks and fused_cells(probe, src, dst)[1] == "all":
            errors.append(
                f"the compiler fuses every form of cast {src} to {dst} and no coverage row shows"
                f" precision {', '.join(lacks)}"
            )
    return errors


def cast_errors(cov, probe):
    """Comet's rule over the probe and the coverage table, per mode: a pair the compiler fuses has
    a coverage row casting it, unless it is on UNSHOWN_CASTS, a pair no fixture column can show,
    which stays on that list only while that holds; a row's cast is legal in its mode and not an
    identity, which the analyzer removes before a cast exists; and a pair a row casts fuses in
    that mode, or fuses only inside another operator (CONTEXT_CASTS), where the probe must find it
    declined."""
    errors = []
    cast = cov["#casts"]
    for src, dst, mode in sorted(cast):
        if mode not in MODE_LEGAL or not legal(src, dst)[MODE_LEGAL[mode]]:
            errors.append(f"a coverage row casts {src} to {dst} under {mode}, where it is illegal")
        elif cast_kind(src, dst)[0] == "identity":
            errors.append(f"a coverage row casts {src} to {dst}, an identity")
        elif (src, dst) not in CONTEXT_CASTS and not probe.get((src, dst), ({}, {}))[1].get(mode):
            errors.append(f"a coverage row casts {src} to {dst} under {mode}, which never fuses")
    for (src, dst), (_, fused) in sorted(probe.items()):
        shown = any((src, dst) == (s, d) for s, d, _ in cast)
        if any(fused.values()) and not shown and (src, dst) not in UNSHOWN_CASTS:
            errors.append(f"the compiler fuses cast {src} to {dst} and no coverage row casts it")
        if (src, dst) in UNSHOWN_CASTS and (shown or not any(fused.values())):
            errors.append(f"cast {src} to {dst}: take it off UNSHOWN_CASTS")
        if (src, dst) in CONTEXT_CASTS and any(fused.values()):
            errors.append(f"cast {src} to {dst} fuses bare: take it off CONTEXT_CASTS")
    for src, dst in CONTEXT_CASTS:
        if not any((src, dst) == (s, d) for s, d, _ in cast):
            errors.append(f"cast {src} to {dst} is in CONTEXT_CASTS and no coverage row casts it")
    for src, dst in UNSHOWN_CASTS:
        if (src, dst) not in probe:
            errors.append(f"cast {src} to {dst} is in UNSHOWN_CASTS and the probe never emits it")
    return errors + cast_band_errors(cov, probe)


# The verdicts of Spark's cast suites run under Varka, per suite, form pair and mode, written by
# the VarkaCastWithAnsiOffSuite, VarkaCastWithAnsiOnSuite and VarkaTryCastSuite subclasses
# (VARKA-368): a second witness beside the matrix, over the forms Spark's own tests reach.
CASTS_SUITES = MILESTONE.path("casts_suites.tsv")


def casts_suites(root=ROOT):
    """The record's lines as (suite, from, to, from_type, to_type, mode, verdict, reason), or
    none when the file is absent."""
    path = os.path.join(root, CASTS_SUITES)
    if not os.path.exists(path):
        return []
    with open(path, encoding="utf-8") as f:
        return [tuple(line.split("\t")) for line in f.read().splitlines()[1:] if line]


def fused_forms(root=ROOT):
    """casts_fused.tsv's answer per (from_type, to_type, mode): fused, declined or illegal."""
    out = {}
    with open(os.path.join(root, CASTS_FUSED), encoding="utf-8") as f:
        for line in f.read().splitlines()[1:]:
            _, _, src, dst, *answers = line.split("\t")
            for mode, answer in zip(FUSED_MODES, answers):
                out[(src, dst, mode)] = answer
    return out


def suites_errors(lines, forms, probe):
    """The suites' record against the matrix (VARKA-368 2.7). A form casts_fused.tsv calls fused
    in a mode, which the suites exercise bare in that mode, is fused there in the record; and a
    pair whose every form fuses in a mode ("all" in casts.tsv's fused_forms) has no form, inside
    the matrix or outside it, that the suites find declined in that mode. A cast of a form to
    itself is not held to the pair's claim: the analyzer removes it before a cast exists, so the
    matrix never asks about it. Returns (errors, warnings); a warning is a form the suites find
    fused that the matrix calls declined, which can only mean the two compiled different
    expressions.

    >>> forms = {("INT", "BIGINT", "ansi"): "fused", ("INT", "SMALLINT", "ansi"): "declined"}
    >>> probe = {("int", "bigint"): ({"ansi": 1}, {"ansi": 1})}
    >>> def line(f, t, v):
    ...     return ("S", "int", "bigint", f, t, "ansi", v, "" if v == "fused" else "why")
    >>> e, w = suites_errors([line("INT", "BIGINT", "declined")], forms, probe)
    >>> e[0].startswith("S: CAST(INT AS BIGINT) in ansi is fused in casts_fused.tsv"), w
    (True, [])
    >>> e, w = suites_errors([line("INT", "INTx", "declined")], forms, probe)
    >>> "every form of int to bigint fuses in ansi: why" in e[0]
    True
    >>> suites_errors([line("INT", "INT", "declined")], forms, probe)
    ([], [])
    >>> suites_errors([line("INT", "SMALLINT", "fused")], forms, probe)[1][0].endswith("tsv")
    True
    """
    errors, warnings = [], []
    for suite, src, dst, src_type, dst_type, mode, verdict, reason in lines:
        cast = f"{suite}: CAST({src_type} AS {dst_type}) in {mode}"
        matrix = forms.get((src_type, dst_type, mode))
        if verdict != "fused" and matrix == "fused":
            errors.append(
                f"{cast} is fused in casts_fused.tsv, and the suites find it {verdict}: " + reason
            )
        elif verdict == "fused" and matrix == "declined":
            warnings.append(f"{cast} is fused in the suites and declined in casts_fused.tsv")
        elif (
            verdict != "fused"
            and matrix is None
            and src_type != dst_type
            and "-"
            not in (
                src,
                dst,
            )
        ):
            modes, claim = fused_cells(probe, src, dst)
            if claim == "all" and mode.upper() in modes.split(","):
                errors.append(
                    f"{cast} is {verdict} in the suites, and every form of {src} to "
                    f"{dst} fuses in {mode}: {reason}"
                )
    return errors, warnings


CAST_HEADER = ["from", "to", "legacy", "ansi", "try", "kind", "semantics", "proof"]
CAST_HEADER += ["fused_today", "rows", "fused_forms"]


def cast_matrix():
    probe = casts_fused()
    out = []
    for src in ORDER:
        for dst in ORDER:
            lg, an = legal(src, dst)
            if not (lg or an):
                continue
            kind, note = cast_kind(src, dst)
            if kind == "?":
                raise SystemExit(f"cast {src} -> {dst} is legal but has no kind")
            fused, forms = fused_cells(probe, src, dst)
            out.append(
                [
                    src,
                    dst,
                    "yes" if lg else "no",
                    "yes" if an else "no",
                    "yes" if an else "no",
                    kind,
                    note,
                    cast_proof(src, dst),
                    fused,
                    cast_rows(src, dst),
                    forms,
                ]
            )
    return out


def cast_summary(rows, types=len(ORDER)):
    lines = []
    lines.append(f"cast pairs over the {types} types: {types**2} ordered, {len(rows)} legal")
    lg = sum(r[2] == "yes" for r in rows)
    an = sum(r[3] == "yes" for r in rows)
    lines.append(f"legal under LEGACY: {lg}, under ANSI and TRY: {an}")
    lines.append(f"legal under LEGACY only: {sum(r[2] == 'yes' and r[3] == 'no' for r in rows)}")
    kinds = collections.Counter(r[5] for r in rows)
    lines.append("by kind: " + ", ".join(f"{k} {n}" for k, n in kinds.most_common()))
    proofs = collections.Counter(r[7].split(" ")[0].rstrip(":") for r in rows)
    lines.append("by proof: " + ", ".join(f"{k} {n}" for k, n in proofs.most_common()))
    lines.append(f"fused today, at least in part: {sum(bool(r[8]) for r in rows)}")
    return "\n".join(lines) + "\n"


# ---- the support table --------------------------------------------------------------------

# The users' table of the census (VARKA-353): a block of docs/sql-varka.md this script writes and
# --check holds to what it renders, beside the blocks VarkaCoverageSuite writes there.
DOCS = "docs/sql-varka.md"
SUPPORT = "support table"
SUPPORT_MARKS = (f"<!-- BEGIN generated {SUPPORT} -->\n", f"<!-- END generated {SUPPORT} -->\n")
REGEN = "python3 dev/varka_census.py"
# The two representations of a decimal (m8/PLAN.md 2.8): an unscaled long up to precision 18,
# a 128-bit lane pair above it.
BANDS = {"p18": "to precision 18", "p38": "precision 19 to 38"}
SIMPLE_COLUMN_TYPES = {
    "boolean": "bool",
    "tinyint": "byte",
    "smallint": "short",
    "int": "int",
    "bigint": "bigint",
    "float": "float",
    "double": "double",
    "date": "date",
    "timestamp_ntz": "ntz",
    "timestamp": "ltz",
}


def column_type(declared):
    """The census type of a coverage column's declared type, and its band for a decimal and for
    a nanosecond timestamp, read from the type rather than the column's name.

    >>> [column_type(t) for t in ["decimal(18,2)", "decimal(19,2)", "interval day to second"]]
    [('dec', 'p18'), ('dec', 'p38'), ('dt', None)]
    >>> column_type("time(6)"), column_type("interval year")
    (('time', None), ('ym', None))
    >>> column_type("timestamp_ntz(7)"), column_type("TIMESTAMP_LTZ(9)")
    (('ntz_ns', 'p7'), ('ltz_ns', 'p9'))
    >>> column_type("decimal(40,2)")
    Traceback (most recent call last):
    SystemExit: census: coverage column type 'decimal(40,2)' has no census type
    """
    d = declared.strip().lower()
    m = re.fullmatch(r"decimal\((\d+),\s*\d+\)", d)
    if m and 1 <= int(m.group(1)) <= 38:
        return "dec", "p18" if int(m.group(1)) <= 18 else "p38"
    if d in SIMPLE_COLUMN_TYPES:
        return SIMPLE_COLUMN_TYPES[d], None
    m = re.fullmatch(r"timestamp_(ntz|ltz)\(([789])\)", d)
    if m:
        return m.group(1) + "_ns", "p" + m.group(2)
    if re.fullmatch(r"time(\(\d\))?", d):
        return "time", None
    m = re.fullmatch(r"interval (year|month)( to month)?", d)
    if m:
        return "ym", None
    if re.fullmatch(r"interval (day|hour|minute|second)( to (hour|minute|second))?", d):
        return "dt", None
    raise SystemExit(f"census: coverage column type {declared!r} has no census type")


def columns_read(sql, columns):
    """The columns a coverage row's SQL names: identifiers outside its quoted literals that are
    column names, so `d` in `trunc(d, 'MM')` is read and `1L` names no `L`.

    >>> sorted(columns_read("d + INTERVAL '1 d' DAY < x2 AND 1L > l", {"d", "x2", "l", "L"}))
    ['d', 'l', 'x2']
    """
    bare = re.sub(r"'[^']*'|\"[^\"]*\"", " ", sql)
    return {w for w in re.findall(r"(?<![\w.])[A-Za-z_]\w*", bare) if w in columns}


def coverage_by_type(data):
    """Per census type, the coverage rows that read a column of it; `dec` is split by band under
    the keys "p18" and "p38", and a row reading both bands counts under "p38", the band whose
    lane pair it needs.

    >>> data = {"columns": {"d18": "decimal(18,2)", "d18b": "decimal(18,2)",
    ...                     "d38": "decimal(38,2)", "i": "int"},
    ...         "expressions": [{"executable": "d18 > 0"}, {"executable": "d38 IS NULL"},
    ...                         {"executable": "d18b < d38 AND i > 0"}]}
    >>> c = coverage_by_type(data)
    >>> c["dec"], c["p18"], c["p38"], c["int"]
    (3, 1, 2, 1)
    """
    columns = {name: column_type(t) for name, t in data["columns"].items()}
    counts = collections.Counter()
    for row in data["expressions"]:
        read = columns_read(row["executable"], columns)
        counts.update({columns[c][0] for c in read})
        bands = {columns[c][1] for c in read if columns[c][0] == "dec"}
        if bands:
            counts["p38" if "p38" in bands else "p18"] += 1
    return counts


def owner_declined(r):
    """The types an in-scope entry's reason declines by the owner's decision."""
    m = re.match(r"declined ([\w,]+): ", r[4])
    return m.group(1).split(",") if m else []


def left_reason(r, t):
    """Why an in-scope entry leaves type `t` unfused, the class derived from its census row: fused
    in part (the `^` column), or owed to the rows it names, with the need beside them. None where
    `t` is fused. A type the owner declined is not among the entry's types at all (owner_declined).

    >>> row = ["x", "X", "s", "in", "", "int,dec", "", "int", "", "semantics", "359", "", ""]
    >>> left_reason(row, "dec"), left_reason(row, "int")
    ('owed to row 359 (semantics)', None)
    >>> left_reason(row[:12] + ["dec"], "dec")
    'fused in part'
    """
    if t in r[7].split(","):
        return None
    if t in r[12].split(","):
        return "fused in part"
    rows = [x for x in r[10].split(",") if x]
    if not rows:
        return f"owed, no row named ({r[9]})"
    return f"owed to row{'s' if len(rows) > 1 else ''} {', '.join(rows)} ({r[9]})"


def row_key(x):
    m = re.match(r"(\d+)(.*)", x)
    return (int(m.group(1)), m.group(2)) if m else (1 << 30, x)


def cell(text):
    return str(text).replace("|", "\\|")


def table(header, rows, align):
    out = ["| " + " | ".join(header) + " |", "| " + " | ".join(align) + " |"]
    out += ["| " + " | ".join(cell(c) for c in r) + " |" for r in rows]
    return "\n".join(out) + "\n"


def lanes_of(t):
    """A census type's lanes as the type registry states them, its words per value by band."""
    r = next(r for r in types_rows() if r["census"] == t)
    if r["lanes"] == "-":
        return r["storage"]
    if ":" in r["words"]:
        words = [w.split(":") for w in r["words"].split(",")]
        by = ", ".join(f"{n} to precision {p[1:]}" for p, n in words)
        return f"{r['lanes'].replace(',', ', ')}, words per value: {by}"
    return r["lanes"].replace(",", ", ")


def by_type(scoped, cov, order=None):
    """The by-type table's rows: one per census type, in registry order.

    >>> scoped = [
    ...     ["=", "EqualTo", "s", "in", "", "int,dec", "", "int", "", "plumbing", "348", "", "dec"],
    ...     ["/", "Divide", "s", "in", "declined dec: x", "int", "", "", "", "semantics", "359",
    ...      "", ""]]
    >>> for r in by_type(scoped, {"int": 4, "dec": 3, "p18": 1, "p38": 2}, ["int", "dec"]):
    ...     print(r[2:])
    [2, 1, 0, 'semantics 1', 0, 4]
    [1, 0, 1, '', 1, '3: 1 to precision 18, 2 at precision 19 to 38']
    """
    spark = {r["census"]: r["spark"] for r in types_rows()}
    admitted, fused = pair_counts(scoped)
    out = []
    for t in order or ORDER:
        reasons = [(r, left_reason(r, t)) for r in scoped if t in r[5].split(",")]
        part = sum(why == "fused in part" for _, why in reasons)
        left = collections.Counter(r[9] for r, why in reasons if why and why != "fused in part")
        rows = cov.get(t, 0)
        if t == "dec":
            p18, p38 = cov.get("p18", 0), cov.get("p38", 0)
            rows = f"{rows}: {p18} {BANDS['p18']}, {p38} at {BANDS['p38']}"
        out.append(
            [
                f"`{spark.get(t, t)}` (`{t}`)",
                lanes_of(t),
                admitted.get(t, 0),
                fused.get(t, 0),
                part,
                ", ".join(f"{k} {n}" for k, n in sorted(left.items())),
                sum(t in owner_declined(r) for r in scoped),
                rows,
            ]
        )
    return out


def family_name(section):
    if section.startswith("implicit: "):
        return section[len("implicit: ") :] + ", no registry entry"
    return section.removesuffix("Expressions")


def by_family(scoped):
    """The by-family table's rows: one per census section, in census order.

    >>> scoped = [
    ...     ["a", "A", "mathExpressions", "in", "", "int,double", "", "int,double", "", "done",
    ...      "", "", ""],
    ...     ["b", "B", "mathExpressions", "in", "", "int,dec", "", "int", "", "semantics",
    ...      "359,348", "", ""]]
    >>> by_family(scoped)
    [['math', 2, 1, 2, 0, 'dec', '348, 359']]
    """
    out = []
    for section in dict.fromkeys(r[2] for r in scoped):
        rows = [r for r in scoped if r[2] == section]
        owed = {t for r in rows for t in r[5].split(",") if left_reason(r, t)}
        named = {x for r in rows if r[9] != "done" for x in r[10].split(",") if x}
        out.append(
            [
                family_name(section),
                len(rows),
                sum(r[9] == "done" for r in rows),
                sum(bool(r[7]) for r in rows),
                sum(bool(r[12]) for r in rows),
                ", ".join(t for t in ORDER if t in owed),
                ", ".join(sorted(named, key=row_key)),
            ]
        )
    return out


# The bound a math function computes to under spark.sql.codegen.varka.math.ulpContract.enabled,
# per host library, is row 367's contract; until it commits one, every function reads this.
NO_CONTRACT = "exact; no contract"
CONTRACT_ROW = "367"


def math_rows(scoped):
    """The math functions whose departure from Spark's answer would need a ulp contract (need
    `ulp`), grouped by the rows that fuse them: their names, the rows, the types fused today, the
    answer by default and under the opt-in mode.

    >>> scoped = [["sin", "Sin", "m", "in", "", "double", "", "", "", "ulp", "367,356", "", ""],
    ...           ["cos", "Cos", "m", "in", "", "double", "", "", "", "ulp", "367,356", "", ""]]
    >>> math_rows(scoped)
    [['`sin`, `cos`', '356', 'none', "Spark's, bit for bit", 'exact; no contract']]
    """
    groups = {}
    for r in scoped:
        if r[9] == "ulp":
            rows_of = (x for x in r[10].split(",") if x and x != CONTRACT_ROW)
            key = ", ".join(sorted(rows_of, key=row_key))
            groups.setdefault(key, []).append(r)
    out = []
    for key, rows in sorted(groups.items(), key=lambda kv: row_key(kv[0])):
        fused = {t for r in rows for t in r[7].split(",") if t}
        out.append(
            [
                ", ".join(f"`{r[0]}`" for r in rows),
                key,
                ", ".join(t for t in ORDER if t in fused) or "none",
                "Spark's, bit for bit",
                NO_CONTRACT,
            ]
        )
    return out


def form_label(form):
    """A cast form for a footnote, a decimal by its band rather than its probe precision."""

    def band(m):
        return "DECIMAL " + BANDS["p18" if int(m.group(1)) <= 18 else "p38"]

    return re.sub(r"DECIMAL\((\d+),\s*\d+\)", band, form)


def cast_forms(root=ROOT):
    """Per (from, to) and mode, the declined forms of casts_fused.tsv as "FROM to TO"."""
    out = collections.defaultdict(list)
    with open(os.path.join(root, CASTS_FUSED), encoding="utf-8") as f:
        for line in f.read().splitlines()[1:]:
            src, dst, from_type, to_type, *answers = line.split("\t")
            for mode, answer in zip(FUSED_MODES, answers):
                if answer == "declined":
                    label = f"{form_label(from_type)} to {form_label(to_type)}"
                    if label not in out[(src, dst, mode)]:
                        out[(src, dst, mode)].append(label)
    return out


def cast_cell(probe, shown, src, dst, mode):
    """One cell of a mode's cast matrix, by that mode's own legality: blank where the mode rejects
    the pair, `=` for an identity, `context` for a pair that fuses only inside another operator
    where a coverage row casts it in this mode (`shown`, coverage_index's "#casts"), else
    `fused`, `declined` or `k of n` forms.

    >>> probe = {("dt", "dt"): ({"ansi": 2}, {"ansi": 1}), ("date", "int"): ({"legacy": 1}, {}),
    ...          ("int", "dt"): ({"ansi": 2, "try": 2}, {"ansi": 0, "try": 0})}
    >>> shown = {("int", "dt", "ansi")}
    >>> CONTEXT_CASTS[("int", "dt")] = "a context-only pair, for this example"
    >>> [cast_cell(probe, shown, *p) for p in [("dt", "dt", "ansi"), ("date", "int", "legacy")]]
    ['1 of 2', 'declined']
    >>> [cast_cell(probe, shown, "date", "int", m) for m in ("ansi", "try")]
    ['', '']
    >>> [cast_cell(probe, shown, *p) for p in [("int", "int", "try"), ("int", "dt", "ansi"),
    ...                                        ("int", "dt", "try")]]
    ['=', 'context', 'declined']
    >>> del CONTEXT_CASTS[("int", "dt")]
    >>> cast_cell({}, shown, "int", "bigint", "ansi")
    Traceback (most recent call last):
    SystemExit: census: cast int to bigint is legal under ansi and the probe has no form of it
    """
    if not legal(src, dst)[MODE_LEGAL[mode]]:
        return ""
    if cast_kind(src, dst)[0] == "identity":
        return "="
    if (src, dst) in CONTEXT_CASTS and (src, dst, mode) in shown:
        return "context"
    legal_forms, fused = probe.get((src, dst), ({}, {}))
    n, k = legal_forms.get(mode, 0), fused.get(mode, 0)
    if not n:
        raise SystemExit(
            f"census: cast {src} to {dst} is legal under {mode} and the probe has no form of it"
        )
    return "fused" if k == n else "declined" if not k else f"{k} of {n}"


def cast_tables(probe, shown, forms):
    """The three cast matrices, each under its own `<details>`, with a footnote per cell fused
    in part naming the cast's kind and its declined forms."""
    out = []
    for mode in FUSED_MODES:
        rows, notes = [], []
        for src in ORDER:
            cells = [cast_cell(probe, shown, src, dst, mode) for dst in ORDER]
            rows.append([f"`{src}`"] + cells)
            for dst, c in zip(ORDER, cells):
                if " of " in c:
                    declined = "; ".join(forms[(src, dst, mode)])
                    kind = cast_kind(src, dst)[0]
                    notes.append(f"* `{src}` to `{dst}` ({kind}), {c} forms; declined: {declined}")
        out.append(f'<details markdown="1">\n<summary>{mode.upper()}</summary>\n')
        out.append(
            table(["from \\ to"] + [f"`{t}`" for t in ORDER], rows, [":---"] * (len(ORDER) + 1))
        )
        if notes:
            out.append("\n" + "\n".join(notes) + "\n")
        out.append("\n</details>\n")
    return "\n".join(out)


def support_block(out, cov, probe, forms):
    """The text between the support table's markers."""
    scoped = [r for r in out if r[3] == "in"]
    parts = [
        f"Written by `dev/varka_census.py` from the census (`{OUT}`, `{CASTS_OUT}`), the"
        f" compiler's cast probe (`{CASTS_FUSED}`) and `{COVERAGE}`; regenerate it with"
        f" `{REGEN}`, and `{REGEN} --check` fails while it is stale.\n",
        "#### By type\n",
        "A form is *fused* where the compiler fuses it at emit level 2, the level an x86 session"
        " without AVX512DQ resolves to; level 3 converts in one instruction what level 2"
        " converts by exact forms. A session whose level is unknown (another architecture, an"
        " unread CPU feature list, or a 64-bit species under 256 bits without AVX512DQ) declines"
        " a BIGINT conversion to FLOAT or DOUBLE unless it names a level with"
        " `spark.sql.codegen.varka.emit.useAVX`. "
        "An entry is a function or operator of the census; a type counts *fused* for it only"
        " when every form of the entry over that type fuses, and *in part* when some form does."
        " *Left, by need* is the rest by what fusing it takes (`plumbing`, a compiler arm and IR on"
        " lanes that exist; `semantics`, Spark's overflow, NaN, rounding or scale rules; `ulp`, a"
        " math function exact to Spark's answer); the family table names the plan rows that"
        " owe them. *Declined* are the entries the owner's decision keeps off the type."
        " *Coverage rows* are the rows of the coverage table below that read a column of the"
        " type; a row reading decimals of both bands counts at 19 to 38, whose lane pair it"
        " needs.\n",
        table(
            ["Type", "Lanes", "Entries", "Fused", "In part", "Left, by need", "Declined"]
            + ["Coverage rows"],
            by_type(scoped, cov),
            [":---", ":---"] + ["---:"] * 3 + [":---", "---:", ":---"],
        ),
        "#### By family\n",
        "One row per section of Spark's function registry, and per family of the operators the"
        " parser builds with no registry entry: its entries in scope, those fused for every type"
        " they admit, those fused for at least one, those fused in part for some type, the types"
        " still owed and the plan rows the unfinished entries name.\n",
        table(
            ["Family", "Entries", "Every type", "Some type", "In part", "Types owed", "Rows"],
            by_family(scoped),
            [":---"] + ["---:"] * 4 + [":---", ":---"],
        ),
        "#### Math functions\n",
        "The math functions that do not fuse yet, by the plan row that fuses them (the ones"
        " that fuse today are named above and compute Spark's answer exactly): what each will"
        " return by default once fused, and the bound it will compute to with"
        " `spark.sql.codegen.varka.math.ulpContract.enabled` true, which the host library's"
        f" contract (row {CONTRACT_ROW}) states.\n",
        table(
            ["Functions", "Row", "Fused for", "By default", "Under the ulp contract"],
            math_rows(scoped),
            [":---"] * 5,
        ),
        "#### Casts by mode\n",
        "One matrix per evaluation mode, rows the source type and columns the target, each cell"
        " by that mode's own legality: blank where the mode rejects the cast, `=` for an identity"
        " the analyzer removes, `context` where the cast fuses only inside another operator, as a"
        " coverage row (compiled under ANSI) shows, and"
        " otherwise how many of the probe's forms (interval unit pairs, decimal precisions and"
        " scales) fuse. LEGACY is the mode with `spark.sql.ansi.enabled` false, ANSI with it true,"
        " and TRY is `try_cast`. A fused cell is fused on an x86 host at emit level 2, as above.\n",
        cast_tables(probe, coverage_index()["#casts"], forms),
    ]
    return "\n".join(parts)


def splice(text, block):
    """`text` with the support table's block replaced by `block`.

    >>> b, e = SUPPORT_MARKS
    >>> splice("a\\n" + b + "old\\n" + e + "z\\n", "new\\n")
    'a\\n<!-- BEGIN generated support table -->\\nnew\\n<!-- END generated support table -->\\nz\\n'
    >>> splice("a\\n", "new\\n")
    Traceback (most recent call last):
    SystemExit: census: docs/sql-varka.md has no support table block
    """
    begin, end = SUPPORT_MARKS
    i, j = text.find(begin), text.find(end)
    if i < 0 or j < i or text.count(begin) != 1:
        raise SystemExit(f"census: {DOCS} has no {SUPPORT} block")
    return text[: i + len(begin)] + block + text[j:]


# Every landed type is held to the conformance contract (VARKA-484, VARKA-475.md 3.1): a suite
# Varka<Name>ConformanceSuite over VarkaTypeConformance, or the row that owes it, both named in
# the type registry (VarkaTypes' conformance). A landed type is one Varka reads today. A type the
# committed census marks fused anywhere has landed too, so a new type's registry entry must name
# its suite or owner when its first claim lands.
CONFORMANCE_DIR = (
    "sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka"
)
# Each landed type's conformance suite, `Varka<name>ConformanceSuite`, and the row that owes a
# suite not yet written: the registry's `conformance` and `conformance_row` columns.
CONFORMANCE_SUITE = {r["census"]: r["conformance"] for r in types_rows() if r["conformance"] != "-"}
CONFORMANCE_OWED = {
    r["census"]: r["conformance_row"] for r in types_rows() if r["conformance_row"] != "-"
}


def conformance_errors(root=ROOT):
    """A landed type with neither a conformance suite nor an owner, or an owner and a suite.

    >>> import tempfile
    >>> with tempfile.TemporaryDirectory() as d:
    ...     os.makedirs(os.path.join(d, CONFORMANCE_DIR))
    ...     for t in sorted(CONFORMANCE_SUITE.keys() - CONFORMANCE_OWED.keys() - {"short"}):
    ...         name = f"Varka{CONFORMANCE_SUITE[t]}ConformanceSuite.java"
    ...         open(os.path.join(d, CONFORMANCE_DIR, name), "w").close()
    ...     conformance_errors(d)
    ['short (SmallInt) is a landed type with no VarkaSmallIntConformanceSuite and no owing row']
    """
    errors = []
    if MILESTONE.types != ORDER or not set(MILESTONE.new) <= set(ORDER):
        errors.append(f"milestone {CURRENT}'s types are not the registry's census types {ORDER}")
    census = os.path.join(root, OUT)
    if os.path.exists(census):
        with open(census) as f:
            rows = [line.rstrip("\n").split("\t") for line in f][1:]
        fused = {t for r in rows if len(r) > 7 for t in r[7].split(",") if t}
        for t in sorted(fused - CONFORMANCE_SUITE.keys()):
            errors.append(
                f"{t} is fused in the census and its VarkaTypes entry names no conformance"
            )
    for t, name in CONFORMANCE_SUITE.items():
        suite = f"Varka{name}ConformanceSuite"
        present = os.path.exists(os.path.join(root, CONFORMANCE_DIR, suite + ".java"))
        if not present and t not in CONFORMANCE_OWED:
            errors.append(f"{t} ({name}) is a landed type with no {suite} and no owing row")
        if present and t in CONFORMANCE_OWED:
            owner = CONFORMANCE_OWED[t]
            errors.append(f"{t} has {suite}: its VarkaTypes entry still says row {owner} owes it")
    return errors


def closed_errors(root=ROOT, milestones=None):
    """Each file of a closed milestone that is not as its close left it, by its sha256.

    >>> import tempfile
    >>> m = Milestone(7, ["int"], [], {"census.tsv": hashlib.sha256(b"a\\n").hexdigest()})
    >>> with tempfile.TemporaryDirectory() as d:
    ...     os.makedirs(os.path.join(d, "sql/varka/plans/m7"))
    ...     missing = closed_errors(d, [m])
    ...     for text in ("a\\n", "b\\n"):
    ...         with open(os.path.join(d, m.path("census.tsv")), "w") as f:
    ...             _ = f.write(text)
    ...         print(closed_errors(d, [m]) == missing, len(closed_errors(d, [m])))
    False 0
    True 1
    >>> missing[0].startswith("sql/varka/plans/m7/census.tsv is not as milestone 7's close left")
    True
    """
    errors = []
    for m in milestones or MILESTONES.values():
        for name, want in (m.closed or {}).items():
            path = os.path.join(root, m.path(name))
            got = None
            if os.path.exists(path):
                with open(path, "rb") as f:
                    got = hashlib.sha256(f.read()).hexdigest()
            if got != want:
                errors.append(
                    f"{m.path(name)} is not as milestone {m.number}'s close left it. Move an edit"
                    f" of it to {MILESTONES[CURRENT].path(name)} first"
                    f" (skills/working-in-this-repo.md), since this discards it:"
                    f" git checkout varka-m{m.number} -- {m.path(name)}"
                )
    return errors


# The files that name the census and cast files by a fixed path: each must name the current
# milestone's and no other's, so that a milestone's close moves them all or fails here. The Java
# suites read the folder from VarkaCensusFiles.
CENSUS_FILES_JAVA = (
    "sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka"
    "/VarkaCensusFiles.java"
)
READERS = (
    ".github/workflows/varka-fuzz.yml",
    "README.md",
    "dev/varka_generated_merge.py",
    "dev/varka_matrix_scope.py",
    "dev/varka_new_lane.py",
    "dev/varka_nightly.sh",
    "dev/varka_precommit.sh",
    "dev/varka_regen_generated.sh",
    "dev/varka_regen_inputs.py",
    "docs/sql-varka.md",
    "sql/varka/.gitattributes",
    "sql/varka/ADDING_AN_EXPRESSION.md",
    "sql/varka/MAP.md",
    CENSUS_FILES_JAVA,
)
READER_NAMES = re.compile(
    r'plans(?:/|",\s*")m(\d+)(?:/|",\s*")(?:census|casts|nanos_admission)|MILESTONE = "m(\d+)"'
)


def reader_errors(root=ROOT, current=CURRENT, readers=READERS):
    """Each reader that names a milestone's census or cast files other than the current one's,
    or names none. A line that names a closed milestone's file and says "milestone <n>" itself
    is a record of that milestone and stays. The generated support table is not read: this
    script writes it from the current milestone's paths and --check holds it to what it renders,
    so a stale block must not stop the run that rewrites it.

    >>> import tempfile
    >>> with tempfile.TemporaryDirectory() as d:
    ...     for name, text in (("a.sh", "x sql/varka/plans/m9/casts_suites.tsv"),
    ...                        ("b.py", 'join(root, "plans", "m8", "casts_fused.tsv")'),
    ...                        ("C.java", 'String MILESTONE = "m8";'), ("d.md", "no file"),
    ...                        ("f.md", "milestone 8 closed on plans/m8/census.tsv\\nnow m9"),
    ...                        ("g.md", SUPPORT_MARKS[0] + "plans/m8/casts.tsv\\n"
    ...                         + SUPPORT_MARKS[1] + "plans/m9/casts.tsv")):
    ...         with open(os.path.join(d, name), "w") as f:
    ...             _ = f.write(text)
    ...     names = ("a.sh", "b.py", "C.java", "d.md", "e.sh", "f.md", "g.md")
    ...     for e in reader_errors(d, 9, names):
    ...         print(e)
    b.py names milestone 8's census files, and the census is milestone 9's
    C.java names milestone 8's census files, and the census is milestone 9's
    d.md is listed as a reader of the census files and names none
    e.sh is listed as a reader of the census files and is missing
    """
    errors = []
    for path in readers:
        full = os.path.join(root, path)
        if not os.path.exists(full):
            errors.append(f"{path} is listed as a reader of the census files and is missing")
            continue
        named, wrong, generated = set(), set(), False
        with open(full, encoding="utf-8") as f:
            for line in f:
                if line in SUPPORT_MARKS:
                    generated = line == SUPPORT_MARKS[0]
                if generated:
                    continue
                for a, b in READER_NAMES.findall(line):
                    n = int(a or b)
                    named.add(n)
                    closed = n in MILESTONES and MILESTONES[n].closed is not None
                    if n != current and not (closed and f"milestone {n}" in line):
                        wrong.add(n)
        if not named:
            errors.append(f"{path} is listed as a reader of the census files and names none")
        for n in sorted(wrong):
            errors.append(
                f"{path} names milestone {n}'s census files, and the census is milestone"
                f" {current}'s"
            )
    return errors


def closed_summary(m, root=ROOT):
    """A closed milestone's summary, from its two committed tables alone.

    >>> import tempfile
    >>> m = Milestone(7, ["int", "date"], ["date"], {})
    >>> census = [["year", "Year", "datetimeExpressions", "in", "", "date", "int", "date", "date",
    ...            "done", "", "", ""],
    ...           ["hex", "Hex", "mathExpressions", "out", "STRING"] + [""] * 8]
    >>> casts = [["int", "int", "yes", "yes", "yes", "identity", "", "exhaustion", "", "332", ""]]
    >>> with tempfile.TemporaryDirectory() as d:
    ...     os.makedirs(os.path.join(d, "sql/varka/plans/m7"))
    ...     tables = (("census.tsv", HEADER, census), ("casts.tsv", CAST_HEADER, casts))
    ...     for name, head, rows in tables:
    ...         with open(os.path.join(d, m.path(name)), "w") as f:
    ...             _ = f.write(render_rows(head, rows))
    ...     text = closed_summary(m, d).splitlines()
    >>> [line for line in text if line.startswith(("in scope:", "  int ", "  date ", "cast p"))]
    ['in scope: 1 entries (1 classes)', '  int     existing    0 / 0', \
'  date    new         1 / 1', 'cast pairs over the 2 types: 4 ordered, 1 legal']
    >>> any(line.startswith("decimal entries") for line in text)
    False
    """
    rows = {}
    for name in ("census.tsv", "casts.tsv"):
        with open(os.path.join(root, m.path(name)), encoding="utf-8") as f:
            rows[name] = [line.split("\t") for line in f.read().splitlines()[1:]]
    return (
        summary(rows["census.tsv"], m, bands=False)
        + "\n"
        + cast_summary(rows["casts.tsv"], len(m.types))
    )


def closed_main(args):
    """--milestone for a milestone that is not the current one: its counts from its committed
    files, or its files held to its close. Nothing is rendered: the registry, the coverage table
    and the compiler have moved on since its close."""
    m = MILESTONES.get(args.milestone)
    if m is None or m.closed is None:
        print(f"census: no closed milestone {args.milestone}", file=sys.stderr)
        return 2
    if args.check:
        errors = closed_errors(milestones=[m])
        for e in errors:
            print("census: " + e, file=sys.stderr)
        return 1 if errors else 0
    if not args.summary:
        print(
            f"census: milestone {m.number} is closed and its files are not rewritten; --summary"
            " prints its counts and --check holds its files to its close",
            file=sys.stderr,
        )
        return 2
    sys.stdout.write(closed_summary(m))
    return 0


# --check's exit status when the committed files are only behind their inputs, which a
# regeneration fixes; 1 is for what no regeneration can.
STALE = 3


def stale(files, committed):
    """For each rendered file whose committed text (`committed(path)`) differs, the message that
    names it and the command that rewrites it: a hand edit of one cell of the support table is a
    stale docs file.

    >>> b, e = SUPPORT_MARKS
    >>> fresh = "x\\n" + b + "| a | 1 |\\n" + e
    >>> stale({DOCS: fresh}, {DOCS: fresh}.get)
    []
    >>> stale({DOCS: fresh}, {DOCS: fresh.replace("| 1 |", "| 2 |")}.get)
    ['census: docs/sql-varka.md is stale; run dev/varka_census.py']
    """
    return [
        f"census: {path} is stale; run dev/varka_census.py"
        for path, text in files.items()
        if committed(path) != text
    ]


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--check", action="store_true", help="fail if the committed file is stale")
    ap.add_argument("--summary", action="store_true", help="print the counts only")
    ap.add_argument("--self-test", action="store_true", help="run the doctests and stop")
    ap.add_argument(
        "--asked",
        action="store_true",
        help="rewrite the admission table's lines for the entries the census asks, and stop",
    )
    ap.add_argument(
        "--milestone",
        type=int,
        default=CURRENT,
        help="a closed milestone, for its --summary or --check (default: the current one)",
    )
    args = ap.parse_args()
    if args.self_test or args.check:
        import doctest

        failed, _ = doctest.testmod()
        if failed or args.self_test:
            return 1 if failed else 0
    if args.milestone != CURRENT:
        return closed_main(args)
    if args.asked:
        if not set(NS) <= set(ORDER):
            missing = " or no ".join(NS)
            print(f"census: {TYPES} has no {missing}: regenerate it first", file=sys.stderr)
            return 1
        asked = asked_entries()
        text = admission_skeleton(asked, nanos_admission())
        with open(os.path.join(ROOT, NANOS_ADMISSION), "w", encoding="utf-8") as f:
            f.write(text)
        new = sum(UNASKED in line.split("\t") for line in text.splitlines())
        lines = len(asked) * len(NS)
        print(f"{NANOS_ADMISSION}: {len(asked)} entries, {lines} lines, {new} to ask")
        return 0
    out, errors = build()
    # A census that read no registry or no curated row would agree with an empty committed file.
    if not any(r[3] == "in" for r in out):
        errors.append("no entry is in scope: the census read nothing")
    errors += cast_errors(coverage_index(), casts_fused())
    suite_errors, suite_warnings = suites_errors(casts_suites(), fused_forms(), casts_fused())
    errors += suite_errors
    for w in suite_warnings:
        print("census: warning: " + w, file=sys.stderr)
    errors += conformance_errors()
    errors += closed_errors()
    errors += reader_errors()
    if errors:
        for e in errors:
            print("census: " + e, file=sys.stderr)
        return 1
    casts = cast_matrix()
    probe = casts_fused()
    cov = coverage_by_type(json.loads(read(COVERAGE)))
    block = support_block(out, cov, probe, cast_forms())
    files = {OUT: render(out), CASTS_OUT: render_rows(CAST_HEADER, casts)}
    files[DOCS] = splice(read(DOCS), block)
    if args.check:
        found = stale(files, read)
        for message in found:
            print(message, file=sys.stderr)
        return STALE if found else 0
    if not args.summary:
        for path, text in files.items():
            with open(os.path.join(ROOT, path), "w", encoding="utf-8") as f:
                f.write(text)
    sys.stdout.write(summary(out))
    sys.stdout.write("\n" + cast_summary(casts))
    return 0


if __name__ == "__main__":
    sys.exit(main())
