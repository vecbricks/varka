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
"""Move IR node records out of VarkaVectorIR.java into their family's holder, and rename every
use (VARKA-807).

    dev/varka_move_nodes.py NAME...   # NAME: a family (Choice), a record (IfElse), or all

A record goes to Varka<Family>Nodes.java (the table FAMILIES), and its `permits` entry, imports,
qualified uses and javadoc links, in Java and Scala, are renamed with it, as are the pending
list of VarkaNodePropsSuite and the descriptors of sql/varka/mutation/notes.tsv. Records that
have already moved are not moved again, but uses of their old names (a rebased branch's) are
renamed. String literals and comments other than javadoc links are never rewritten: the old
names left in them are listed at the end, as is every line that was wrapped or is over 100
columns.
"""

import argparse
import os
import re
import subprocess
import sys

FAMILIES = {
    "Leaf": "ColumnRef DecimalColumn DecimalWord DecimalPair LiteralSlot WordConst NullValue",
    "Choice": "IfElse CondValue BoolOutput Greatest Least",
    "Conversion": "GuardedRange WidenLane NarrowLane ConvertLane ReinterpretLane",
    "Decimal": "WidenDecimal InterleaveDecimal WideMul ScaleDown PairMul",
    "Division": "ConstDivide BoundedDivide FloatRemainder",
    "Int": "IntArith IntNeg BitOp BitCount",
    "Hash": "HashStep CanonicalBits",
    "Math": "MathUnary Fma TableLookup MathBinary MathFinish",
    "Rounding": "RoundToIntegral RoundToScale CanonicalFloat",
    "Date": "GuardedDay AddDays SubDays DateDiff DayOfWeek WeekDay DayOfWeekIso NextDay ThursdayOf",
    "Chrono": "AddMonths MakeDate Year Month DayOfMonth Quarter DayOfYear LastDay TruncDate "
    "TruncDateDynamic WeekOfYear",
    "Cond": "Compare NullSafeEqual BoolColumn CondConst BoolCompare CondIf BoolNullSafeEq And Or "
    "Not CrossLane IsNotNull IsNull InRanges",
}
FAMILIES = {f: names.split() for f, names in FAMILIES.items()}
FAMILY_OF = {r: f for f, names in FAMILIES.items() for r in names}
CODEGEN = "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka"
PKG = "org.apache.spark.sql.catalyst.expressions.codegen.varka"
IR = f"{CODEGEN}/VarkaVectorIR.java"
SUITE = IR.replace("/main/", "/test/").replace("VarkaVectorIR", "VarkaNodePropsSuite")
NOTES = "sql/varka/mutation/notes.tsv"
CHECKS = ("requireInt", "requireNarrowOrInt", "requireSameLane")
LINK = r"(?:\{@link(?:plain)?|@see)\s+"
TOKEN = re.compile(
    r'"""(?s:.*?)"""|"(?:[^"\\\n]|\\.)*"|\'(?:[^\'\\\n]|\\.)\'|//[^\n]*|/\*(?s:.*?)\*/'
)
IMPORT = re.compile(r"^([ \t]*)import[ \t]+(static[ \t]+)?([\w.]+?)\.(\{[^}]*\}|\w+|\*);?\n", re.M)

wrapped = []  # "file:line" of every line this run wrapped or could not


def holder(record):
    return f"Varka{FAMILY_OF[record]}Nodes"


def blank(text):
    return re.sub(r"[^\n]", " ", text)


def code(text, scala):
    """`text` with comments and literals blanked, offsets kept; the code of a Scala
    interpolation `${...}` stays."""

    def mask(m):
        out = blank(m[0])
        if scala and m[0].startswith('"') and text[m.start() - 1 : m.start()].isalpha():
            for hole in re.finditer(r"\$\{[^{}]*\}", m[0]):
                out = out[: hole.start()] + hole[0] + out[hole.end() :]
        return out

    return TOKEN.sub(mask, text)


def comments(text):
    return [m for m in TOKEN.finditer(text) if m[0].startswith(("/*", "//"))]


def uses(text, name, scala):
    """Whether `text` names `name` bare: in code outside its imports, or in a javadoc link."""
    body = IMPORT.sub(lambda m: blank(m[0]), code(text, scala))
    if re.search(rf"(?<![\w.]){name}\b", body):
        return True
    return not scala and any(re.search(rf"{LINK}{name}\b", m[0]) for m in comments(text))


def imports(text):
    """[(match, static, prefix, [selector])] of the import statements."""
    found = []
    for m in IMPORT.finditer(text):
        sels = [s.strip() for s in m[4].strip("{}").split(",") if s.strip()]
        found.append((m, bool(m[2]), m[3], sels))
    return found


def render(indent, static, prefix, sels, scala):
    head = f"{indent}import {'static ' if static else ''}{prefix}."
    if not scala:
        return "".join(f"{head}{s};\n" for s in sels)
    if len(sels) == 1 and "=>" not in sels[0]:
        return f"{head}{sels[0]}\n"
    line = head + "{" + ", ".join(sels) + "}\n"
    if len(line) <= 101:
        return line
    rows = [f"{indent}  "]
    for s in sels:
        if len(rows[-1]) + len(s) > 96 and rows[-1].strip():
            rows.append(f"{indent}  ")
        rows[-1] += s + ", "
    return head + "{\n" + "\n".join(r.rstrip() for r in rows).rstrip(",") + "}\n"


def blocks(text):
    """[(start, end)] of the runs of consecutive import statements: a file's header, and each
    group inside a body."""
    found = []
    for m, *_ in imports(text):
        if found and not text[found[-1][1] : m.start()].strip():
            found[-1] = (found[-1][0], m.end())
        else:
            found.append((m.start(), m.end()))
    return found


def sort_key(prefix, sels):
    """Where scalastyle and the Java files put a statement: a braced one by its prefix."""
    braced = len(sels) > 1 or "=>" in sels[0]
    return f"{prefix}." if braced else f"{prefix}.{sels[0]}"


def add_import(text, static, prefix, sels, scala, indent=""):
    """`text` with an import of `sels` from `prefix` in its sorted place in the first block of
    Spark's imports at that indent, the file's header for an empty one."""
    have = {
        s
        for m, st, p, ss in imports(text)
        if p == prefix and st == static and m[1] == indent
        for s in ss
    }
    sels = [s for s in sels if s not in have]
    if not sels:
        return text
    new = render(indent, static, prefix, sels, scala)
    for start, end in blocks(text):
        inside = imports(text[start:end])
        spark = [i for i in inside if i[0][1] == indent and ".spark." in f".{i[2]}."]
        if spark:
            break
    else:
        if "\npackage " not in text:  # a block on its own, with nothing of Spark's left
            return text + new
        at = text.index("\n", text.index("\npackage ") + 1) + 2
        return text[:at] + new + text[at:]
    group = [(m, sort_key(p, ss)) for m, st, p, ss in spark if st == static]
    after = [m for m, key in group if key > sort_key(prefix, sels)]
    at = start + (
        after[0].start() if after else group[-1][0].end() if group else spark[0][0].start()
    )
    return text[:at] + new + text[at:]


def rename_block(block, moved, scala, own, bare):
    """One run of imports with every import of a moved record naming its holder. `bare` maps a
    wildcard statement's (prefix, indent) to the records it has to import by name now."""
    added = {}  # (static, prefix, indent) -> selectors, placed after the old ones are gone
    for m, static, prefix, sels in reversed(imports(block)):
        parts = prefix.split(".")
        if "VarkaVectorIR" not in parts:
            continue
        at = parts.index("VarkaVectorIR")
        base, rest = parts[:at], parts[at + 1 :]
        for r in bare.get((prefix, m[1]), []) if set(sels) & {"_", "*"} else []:
            added.setdefault((False, ".".join([*base, holder(r)]), m[1]), []).append(r)
        if rest and rest[0] in moved:
            gone = {s: ".".join([*base, holder(rest[0]), *rest]) for s in sels}
        elif not rest:
            gone = {
                s: ".".join([*base, holder(name)])
                for s in sels
                if (name := s.split("=>")[0].strip()) in moved
            }
        else:
            gone = {}
        if not gone:
            continue
        kept = [s for s in sels if s not in gone]
        line = render(m[1], static, prefix, kept, scala) if kept else ""
        block = block[: m.start()] + line + block[m.end() :]
        for s, to in gone.items():
            if to.rsplit(".", 1)[-1] != own:
                added.setdefault((static, to, m[1]), []).append(s)
    for (static, prefix, indent), sels in sorted(added.items(), reverse=True):
        sels = sorted(sels)
        for group in [sels] if scala else [[s] for s in reversed(sels)]:
            block = add_import(block, static, prefix, group, scala, indent)
    return block


def bare_names(text, moved, scala, own):
    """For each wildcard import of the IR, the moved records that its scope names bare."""
    stmts = imports(text)
    taken = {s.split("=>")[-1].strip() for _, _, _, sels in stmts for s in sels}
    taken |= set(
        re.findall(r"\b(?:class|object|trait|type|record|interface)\s+(\w+)", code(text, scala))
    )
    found = {}
    for m, _, prefix, sels in stmts:
        if prefix.endswith("VarkaVectorIR") and set(sels) & {"_", "*"}:
            # A wildcard inside a body reaches that body only.
            end = closing(code(text, scala), m.end(), "{}", 1) if m[1] else len(text)
            scope = text[m.start() : end] if m[1] else text
            found[prefix, m[1]] = [
                r
                for r in sorted(moved)
                if r not in taken and holder(r) != own and uses(scope, r, scala)
            ]
    return found


def rename_imports(text, moved, scala, own):
    """`text` with every import of a moved record naming its holder, each new statement staying
    in the block of the one it replaces; a holder imports none of its own records."""
    bare = bare_names(text, moved, scala, own)
    for start, end in reversed(blocks(text)):
        block = rename_block(text[start:end], moved, scala, own, bare)
        text = text[:start] + block + text[end:]
    return text


def rename_qualified(text, moved, scala):
    """Every `VarkaVectorIR.X` in code or a javadoc link renamed; returns (text, holders)."""
    names = "|".join(sorted(moved, key=len, reverse=True))
    old = re.compile(rf"(?<![\w$])VarkaVectorIR(?=\s*\.\s*(?:{names})\b)")
    body = IMPORT.sub(lambda m: blank(m[0]), code(text, scala))
    at = [m.start() for m in old.finditer(body)]
    if not scala:
        link = re.compile(rf"{LINK}(?:{re.escape(PKG)}\.)?")
        for c in comments(text):
            for m in link.finditer(c[0]):
                hit = old.match(text, c.start() + m.end())
                if hit:
                    at.append(hit.start())
    used = set()
    for pos in sorted(at, reverse=True):
        record = re.match(r"VarkaVectorIR\s*\.\s*(\w+)", text[pos:])[1]
        if not text[:pos].rstrip().endswith("."):
            used.add(holder(record))
        text = text[:pos] + holder(record) + text[pos + len("VarkaVectorIR") :]
    return text, used


def wrap_line(line, scala):
    """`line` broken under 101 columns, or as it is where no safe break is."""
    indent = line[: len(line) - len(line.lstrip())]
    text = line.lstrip()
    if text.startswith(("* ", "//")):
        cut = line.rfind(" ", len(indent) + 3, 101)
        mark = "* " if text.startswith("* ") else "// "
        rest = indent + mark + line[cut + 1 :]
    else:
        masked = code(line, scala)
        # Scala ends a statement at a line's end, so there an operator stays on the first line.
        breaks = r"(?<=, )|(?<=\()(?!\))|" + (
            r"(?<= && )|(?<= \|\| )|(?<= \+ )" if scala else r"(?<= )(?=&& |\|\| |\+ |\? |: )"
        )
        cuts = [
            m.start() for m in re.finditer(breaks, masked) if len(indent) + 4 < m.start() <= 100
        ]
        if scala:
            cuts = [
                c
                for c in cuts
                if masked[:c].rstrip().endswith(("&&", "||", "+"))
                or masked[:c].count("(") > masked[:c].count(")")
            ]
        if not cuts:
            return line
        cut = cuts[-1]
        rest = indent + "    " + line[cut:]
    if cut <= len(indent):
        return line
    return line[:cut].rstrip() + "\n" + (rest if len(rest) <= 100 else wrap_line(rest, scala))


def wrap(path, before, after, scala):
    """Wrap the lines of `after` that the rename pushed over 100 columns."""
    long_before = {x for x in before.split("\n") if len(x) > 100}
    out = []
    for line in after.split("\n"):
        if len(line) > 100 and line not in long_before and not IMPORT.match(line + "\n"):
            new = wrap_line(line, scala)
            left = " LEFT OVER 100" if any(len(x) > 100 for x in new.split("\n")) else ""
            wrapped.append(f"{path}:{len(out) + 1}{left}: {line.strip()[:60]}")
            line = new
        out.extend(line.split("\n"))
    return "\n".join(out)


def rewrite(path, text, moved, ir_names):
    """The text of a file that is not the IR, with the uses of the moved records renamed."""
    scala = path.endswith(".scala")
    own = os.path.basename(path).split(".")[0]
    had_ir = uses(text, "VarkaVectorIR", scala)
    out = rename_imports(text, moved, scala, own)
    out, holders = rename_qualified(out, moved, scala)
    if f"/{CODEGEN.split('java/')[1]}/" not in path:
        for h in sorted(holders):
            out = add_import(out, False, PKG, [h], scala)
    if out == text:
        return text
    # Drop the imports of the IR that nothing reads any more.
    for m, static, prefix, sels in reversed(imports(out)):
        rest = sels
        if had_ir and not static and not uses(out, "VarkaVectorIR", scala):
            if prefix == PKG:
                rest = [s for s in sels if s != "VarkaVectorIR"]
        if scala and prefix.endswith("VarkaVectorIR") and sels == ["_"]:
            if not any(uses(out, n, scala) for n in ir_names):
                rest = []
        if rest != sels:
            new = render(m[1], static, prefix, rest, scala) if rest else ""
            out = out[: m.start()] + new + out[m.end() :]
    return wrap(path, text, out, scala)


def closing(masked, at, pair, depth=0):
    """The offset past the bracket closing the one at `at`, or, with `depth` 1, the one
    that `at` is inside of."""
    while True:
        depth += {pair[0]: 1, pair[1]: -1}.get(masked[at], 0)
        at += 1
        if not depth:
            return at


def records_in(text):
    """{name: (start, end)} of the records at depth one, each with its comment and the blank
    line after it."""
    masked, found = code(text, False), {}
    for m in re.finditer(r"^  record (\w+)", masked, re.M):
        start = m.start()
        lines = text[:start].split("\n")[:-1]
        while lines and lines[-1].strip().startswith(("/**", "*", "@")):
            start -= len(lines.pop()) + 1
        at = closing(masked, masked.index("(", m.end()), "()")
        at = closing(masked, masked.index("{", at), "{}")
        end = at + 1
        found[m[1]] = (start, end + 1 if text[end : end + 1] == "\n" else end)
    return found


def ir_members(text):
    """(nested type names, {static method or field name: (is private, is a method)})."""
    masked = code(text, False)
    types = re.findall(r"^  (?:sealed |final )?(?:enum|interface|class) (\w+)", masked, re.M)
    # A static method or a field of an interface; its abstract and default methods are reached
    # through the node itself and need no import.
    members = {}
    for m in re.finditer(
        r"^  (?! )(private )?(?:static [^=;{(]*?(\w+)\("
        r"|(?:static )?(?:final )?[\w<>\[\]]+ (\w+) =)",
        masked,
        re.M,
    ):
        members[m[2] or m[3]] = (bool(m[1]), bool(m[2]))
    return types, members


def holder_head(family):
    """The comment and the opening line of the holder of `family`."""
    return (
        f"/**\n * The IR's {family.lower()} nodes. A namespace for them in the package, not a"
        " type of the IR: each is a\n * {@link VarkaVectorIR}, listed in its `permits`.\n */\n"
        f"public interface Varka{family}Nodes {{\n"
    )


def holder_records(family, old, coming):
    """The records of the holder `old`, name to text. The holder is written anew from them, so
    this stops at anything else in it, and at a record that is also `coming` from the IR."""
    name = f"Varka{family}Nodes"
    found = records_in(old)
    both = sorted(set(found) & set(coming))
    if both:
        sys.exit(f"{', '.join(both)}: in both the IR and {name}; remove one of the two")
    unlisted = sorted(set(found) - set(FAMILIES[family]))
    if unlisted:
        sys.exit(f"{', '.join(unlisted)}: in {name}, not in the script's FAMILIES; add it there")
    head, _, rest = old.partition(holder_head(family))
    for a, b in found.values():
        rest = rest.replace(old[a:b], "", 1)
    if not head or rest.split() != ["}"]:
        sys.exit(f"{name}: holds more than its records and the script's own comment")
    return {r: old[a:b] for r, (a, b) in found.items()}


def holder_text(family, chunks, ir, old, still):
    """The holder of `family` over its records' text, with the imports that text needs."""
    name = f"Varka{family}Nodes"
    types, members = ir_members(ir)
    body = "\n".join(chunks[r].rstrip("\n") + "\n" for r in FAMILIES[family] if r in chunks)

    def link(m):
        if m[2] not in members or re.search(rf"\b{m[2]}\s*\(", code(body, False)):
            return m[0]
        return f"{m[1]}VarkaVectorIR#{m[2]}"

    body = re.sub(rf"({LINK})#(\w+)", link, body)
    static, plain = set(), set()
    for member, (private, method) in members.items():
        if re.search(rf"(?<![\w.]){member}" + (r"\s*\(" if method else r"\b"), code(body, False)):
            if private:
                sys.exit(f"{name}: uses {member}, private in the IR; move it first")
            static.add(f"{PKG}.VarkaVectorIR.{member}")
    static |= {f"{PKG}.VarkaNodeChecks.{c}" for c in CHECKS if uses(body, c, False)}
    plain |= {f"{PKG}.VarkaVectorIR.{t}" for t in types if uses(body, t, False)}
    for record, family_of in FAMILY_OF.items():
        if record not in chunks and uses(body, record, False):
            owner = "VarkaVectorIR" if record in still else holder(record)
            plain.add(f"{PKG}.{owner}.{record}")
    for _, is_static, prefix, sels in imports(old + ir):
        for s in sels:
            if "VarkaVectorIR" not in prefix and uses(body, s, False):
                if not re.search(r"Varka\w+Nodes|VarkaNodeChecks$", prefix):
                    (static if is_static else plain).add(f"{prefix}.{s}")
    lines = [f"import static {i};" for i in sorted(static)] + [""] * bool(static)
    java = sorted(i for i in plain if i.startswith("java"))
    spark = sorted(i for i in plain if i.startswith("org.apache."))
    lines += [f"import {i};" for i in java] + [""] * bool(java)
    lines += [f"import {i};" for i in spark] + [""] * bool(spark)
    license_ = ir[: ir.index("\npackage ")]
    return (
        f"{license_}\npackage {PKG};\n\n"
        + "\n".join(lines)
        + "\n"
        + holder_head(family)
        + f"\n{body}}}\n"
    )


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def put(path, text):
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def move(names):
    ir = read(IR)
    there = records_in(ir)
    unknown = sorted(set(there) - set(FAMILY_OF))
    if unknown:
        print("records with no family in FAMILIES, left in the IR:", ", ".join(unknown))
    move_now = sorted((n for n in names if n in there), key=lambda n: there[n][0])
    still = set(there) - set(move_now)
    moved = set(FAMILY_OF) - still
    holders = {}
    for family in FAMILIES:
        chunks = {r: ir[there[r][0] : there[r][1]] for r in move_now if FAMILY_OF[r] == family}
        if not chunks:
            continue
        path = f"{CODEGEN}/Varka{family}Nodes.java"
        old = read(path) if os.path.exists(path) else ""
        if old:
            chunks |= holder_records(family, old, chunks)
        holders[path] = holder_text(family, chunks, ir, old, still)
    ir_types, ir_static = ir_members(ir)
    ir_names = ir_types + list(ir_static) + sorted(still)

    out = ir
    for r in reversed(move_now):
        out = out[: there[r][0]] + out[there[r][1] :]
    before = out
    out, _ = rename_qualified(out, moved, False)
    for r in sorted(moved):
        if uses(out, r, False):
            out = add_import(out, False, f"{PKG}.{holder(r)}", [r], False)
    for m, static, prefix, sels in reversed(imports(out)):
        if not uses(out, sels[0], False) and uses(ir, sels[0], False):
            out = out[: m.start()] + out[m.end() :]
    put(IR, wrap(IR, before, out, False))
    for path, text in holders.items():
        put(path, wrap(path, "", rewrite(path, text, moved, ir_names), False))

    listed = subprocess.run(
        ["git", "ls-files", "-co", "--exclude-standard", "*.java", "*.scala"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout.split("\n")
    for path in sorted(filter(None, listed)):
        if path != IR and path not in holders:
            text = read(path)
            if "VarkaVectorIR" in text:
                new = rewrite(path, text, moved, ir_names)
                if new != text:
                    put(path, new)

    pending = "".join(f'\n      "{r}",' for r in sorted(still)).rstrip(",")
    block = re.compile(r"(STILL_IN_THE_IR = List\.of\().*?(\);)", re.S)
    put(SUITE, block.sub(lambda m: m[1] + pending + m[2], read(SUITE)))
    notes = read(NOTES)
    for r in sorted(moved):
        notes = notes.replace(f"/VarkaVectorIR${r};", f"/{holder(r)}${r};")
    put(NOTES, notes)
    report(moved, len(move_now))


def report(moved, count):
    names = "|".join(sorted(moved, key=len, reverse=True))
    print(f"moved {count} records; {len(FAMILY_OF) - len(moved)} stay in the IR")
    if moved:
        left = subprocess.run(
            [
                "git",
                "grep",
                "--untracked",
                "-nP",
                rf"VarkaVectorIR[.$]({names})\b",
                "--",
                "sql",
                "dev",
                ":!sql/varka/plans",
                ":!*.txt",
            ],
            capture_output=True,
            text=True,
        ).stdout.splitlines()
        print(f"old names left, in strings, comments and other files: {len(left)}")
        for line in left:
            print("  " + line[:170])
    print(f"lines wrapped: {len(wrapped)}")
    for line in wrapped:
        print("  " + line)


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("names", nargs="+", metavar="NAME", help="a family, a record, or all")
    args = parser.parse_args()
    names = []
    for name in args.names:
        if name == "all":
            names += list(FAMILY_OF)
        elif name in FAMILIES:
            names += FAMILIES[name]
        elif name in FAMILY_OF:
            names.append(name)
        else:
            parser.error(f"{name} is not a family, a record or 'all'")
    os.chdir(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    move(names)


if __name__ == "__main__":
    main()
