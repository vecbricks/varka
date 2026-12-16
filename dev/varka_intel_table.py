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
"""Writes IntelSinCosTables.java from bionic's s_sin.S and s_cos.S (VARKA-774).

The data of the two files (sql/varka/third_party/intel-libm/, Intel's BSD 3-clause code) is read
here and nowhere else: the 64-entry table of four doubles, the polynomial coefficients, the
reduction constants and the scale factors of the small arguments. Nothing is typed by hand. The
script fails unless

  * both files hash to the values SOURCES.md names,
  * each label both files define holds the same words in both (the table is shared),
  * each packed constant used as a scalar has equal lanes where it must,
  * the immediate s_sin.S loads as pi/32's leading part equals s_cos.S's P_1 label,
  * the table is 2048 bytes, 64 entries of four doubles, and entry j agrees with its documented
    definition within 1e-15: C_hl + sigma is cos(j*pi/32) and S_hi + S_lo is sin(j*pi/32).

Each double is written as the bits of its two .long words (low word first, as the file stores
them), so no decimal or hexadecimal-float conversion is involved. The output is the same data as
vecbricks/vfdlibm's IntelSinCosTables (vfdlibm#221), extracted the same way.

  dev/varka_intel_table.py --write      regenerate IntelSinCosTables.java
  dev/varka_intel_table.py --check      fail if that file differs from what the sources give
  dev/varka_intel_table.py --self-test  the checks above, each against a planted fault
"""

import hashlib
import math
import os
import re
import struct
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "sql", "varka", "third_party", "intel-libm")
OUT = os.path.join(
    ROOT,
    "sql",
    "catalyst",
    "src",
    "main",
    "java",
    "org",
    "apache",
    "spark",
    "sql",
    "catalyst",
    "expressions",
    "codegen",
    "varka",
    "IntelSinCosTables.java",
)
SOURCES = os.path.join(SRC, "SOURCES.md")
SOURCE_FILES = ("s_sin.S", "s_cos.S")


def read_hashes():
    """The sha256 of each source, from the `sha256sum -c` lines of SOURCES.md."""
    with open(SOURCES) as f:
        found = {n: h for h, n in re.findall(r"^\s+([0-9a-f]{64})  (\S+\.S)$", f.read(), re.M)}
    if sorted(found) != sorted(SOURCE_FILES):
        raise ValueError("SOURCES.md names the hashes of %s" % sorted(found))
    return found


HASHES = read_hashes()
LICENCE = os.path.join(ROOT, "licenses", "LICENSE-intel-libm.txt")
SHARED = ["ONEHALF", "P_2", "SC_4", "Ctable", "SC_2", "SC_3", "SC_1", "PI32INV", "P_3", "SIGN_MASK"]


def read(name, files):
    raw = files[name]
    got = hashlib.sha256(raw).hexdigest()
    if got != HASHES[name]:
        raise ValueError("%s hashes to %s, SOURCES.md names %s" % (name, got, HASHES[name]))
    return raw.decode("ascii")


def labels(text):
    """label -> the 32-bit words of the .long lines between the label and its .type line."""
    out, cur = {}, None
    for line in text.splitlines():
        m = re.match(r"^([A-Za-z_][A-Za-z_0-9]*):\s*$", line)
        if m:
            cur = m.group(1)
            out[cur] = []
            continue
        if cur is None:
            continue
        m = re.match(r"^\s*\.long\s+(\d+)\s*$", line)
        if m:
            out[cur].append(int(m.group(1)))
        elif re.match(r"^\s*\.type\s", line):
            cur = None
    return {k: v for k, v in out.items() if v}


def doubles(words):
    if len(words) % 2:
        raise ValueError("an odd number of .long words")
    return [words[i] | (words[i + 1] << 32) for i in range(0, len(words), 2)]


def as_float(bits):
    return struct.unpack("<d", struct.pack("<Q", bits))[0]


def lanes(name, words, n, equal=False):
    d = doubles(words)
    if len(d) != n:
        raise ValueError("%s has %d doubles, not %d" % (name, len(d), n))
    if equal and d[0] != d[1]:
        raise ValueError("%s lanes differ" % name)
    return d[0] if n == 1 or equal else d


def extract(files):
    """The generated text, from {file name: bytes}; ValueError on any failed check."""
    sin, cos = read("s_sin.S", files), read("s_cos.S", files)
    ls, lc = labels(sin), labels(cos)
    for name in SHARED:
        if ls[name] != lc[name]:
            raise ValueError("label %s differs between s_sin.S and s_cos.S" % name)
    imm = re.findall(r"movq\s+\$0x([0-9a-f]{16}),\s*%r8", sin)
    if len(imm) != 1:
        raise ValueError("s_sin.S has %d immediates for P_1" % len(imm))
    p1 = int(imm[0], 16)
    if doubles(lc["P_1"]) != [p1] or doubles(ls["P_1"]) != [p1]:
        raise ValueError("P_1 of s_sin.S differs from s_cos.S's label")
    table = doubles(ls["Ctable"])
    if len(table) != 256:
        raise ValueError("Ctable has %d doubles, not 256" % len(table))
    for j in range(64):
        c, s_hi, s_lo, sigma = (as_float(b) for b in table[4 * j : 4 * j + 4])
        b = j * math.pi / 32
        if abs(c + sigma - math.cos(b)) > 1e-15 or abs(s_hi + s_lo - math.sin(b)) > 1e-15:
            raise ValueError("Ctable entry %d does not hold cos and sin of %d*pi/32" % (j, j))
    scalars = [
        (
            "ONEHALF",
            lanes("ONEHALF", ls["ONEHALF"], 2, True),
            "0.5 as both lanes; the sign of x is OR-ed into it",
        ),
        ("PI32INV", lanes("PI32INV", ls["PI32INV"], 1), "32/pi"),
        ("P_1", p1, "pi/32, leading 32 bits (an immediate in s_sin.S, a label in s_cos.S)"),
        ("P_2", lanes("P_2", ls["P_2"], 2, True), "pi/32, second 32 bits"),
        ("P_3", lanes("P_3", ls["P_3"], 1), "pi/32, remaining 53 bits"),
        (
            "ALL_ONES",
            lanes("ALL_ONES", ls["ALL_ONES"], 1),
            "0.111...1 in binary, s_sin.S's factor for a subnormal x",
        ),
        ("TWO_POW_55", lanes("TWO_POW_55", ls["TWO_POW_55"], 1), "2^55"),
        ("TWO_POW_M55", lanes("TWO_POW_M55", ls["TWO_POW_M55"], 1), "2^-55"),
        ("ONE", lanes("ONE", lc["ONE"], 1), "1.0; s_cos.S's small-argument result is ONE - |x|"),
    ]
    pairs = [(n, lanes(n, ls[n], 2)) for n in ("SC_4", "SC_3", "SC_2", "SC_1")]
    with open(LICENCE) as f:
        licence = "".join(" * " + line if line.strip() else " *\n" for line in f)
    with open(os.path.join(ROOT, "dev", "java-file-header")) as f:
        header = f.read().rstrip("\n")
    w = [
        header
        + """

/*
 * Generated by dev/varka_intel_table.py from sql/varka/third_party/intel-libm/s_sin.S and
 * s_cos.S: DO NOT EDIT. Regenerate with `dev/varka_intel_table.py --write`.
 *
 * The constants below are Intel's, read from bionic's s_sin.S and s_cos.S, which carry this
 * notice (also licenses/LICENSE-intel-libm.txt):
 *
"""
        + licence.rstrip("\n")
        + """
 */
package org.apache.spark.sql.catalyst.expressions.codegen.varka;

/**
 * The constants of Intel's {@code sin} and {@code cos} as the bits of the doubles in bionic's
 * {@code s_sin.S} and {@code s_cos.S} (VARKA-774). Generated by {@code dev/varka_intel_table.py};
 * do not edit.
 *
 * <p>Sources, by SHA-256:
 *
 * <ul>
 *   <li>s_sin.S %s
 *   <li>s_cos.S %s
 * </ul>
 *
 * <p>{@link #CTABLE} is the files' {@code Ctable}: 64 entries of four doubles, entry {@code j}
 * for the angle {@code j*pi/32}, in the order {@code [C_hl, S_hi, S_lo, sigma]}: {@code C_hl +
 * sigma} is the cosine, {@code S_hi + S_lo} the sine, and {@code sigma} a power of two.
 *
 * <p>The table is read-only data: a write to an element changes every port that reads it.
 */
final class IntelSinCosTables {
  private IntelSinCosTables() {}"""
        % (HASHES["s_sin.S"], HASHES["s_cos.S"])
    ]

    def const(name, bits, doc):
        w.append("")
        w.append("  /** %s. */" % doc)
        w.append("  static final double %s = Double.longBitsToDouble(0x%016XL);" % (name, bits))

    for name, bits, doc in scalars:
        const(name, bits, doc)
    for name, (lo, hi) in pairs:
        const(name + "_LO", lo, "{@code %s}, the low lane" % name)
        const(name + "_HI", hi, "{@code %s}, the high lane" % name)
    w += [
        "",
        "  /** The 64 entries of four doubles, entry j at index 4*j. */",
        "  static final double[] CTABLE = new double[256];",
        "",
        "  private static final long[] CTABLE_BITS = {",
    ]
    for i in range(0, 256, 4):
        w.append("    " + ", ".join("0x%016XL" % b for b in table[i : i + 4]) + ",")
    w += [
        "  };",
        "",
        "  static {",
        "    for (int i = 0; i < CTABLE.length; i++) {",
        "      CTABLE[i] = Double.longBitsToDouble(CTABLE_BITS[i]);",
        "    }",
        "  }",
        "}",
    ]
    return "\n".join(w) + "\n"


def load():
    out = {}
    for name in SOURCE_FILES:
        with open(os.path.join(SRC, name), "rb") as f:
            out[name] = f.read()
    return out


def set_word(raw, label, n, value):
    """`raw` with the n-th .long word after `label:` set to `value`."""
    start = raw.index(("\n%s:\n" % label).encode()) + 1
    words = list(re.finditer(rb"\.long\s+(\d+)", raw[start:]))
    m = words[n]
    return raw[: start + m.start(1)] + str(value).encode() + raw[start + m.end(1) :]


def self_test():
    """Each check fails, with its own message, on a planted fault. A fault past the hash check
    gets the hash it needs, so only the check under test can refuse it."""
    files = load()
    extract(files)
    p1 = b"0x3fb921fb54400000"
    both = lambda f: {n: f(raw) for n, raw in files.items()}  # noqa: E731
    faults = [
        ("hash", "a changed byte", {**files, "s_cos.S": files["s_cos.S"].replace(b"C", b"D", 1)}),
        (
            "differs between",
            "a shared label word",
            {**files, "s_cos.S": set_word(files["s_cos.S"], "SC_1", 0, 1)},
        ),
        (
            "does not hold",
            "a table word in both files",
            both(lambda raw: set_word(raw, "Ctable", 1, 1072693248)),
        ),
        (
            "P_1",
            "the P_1 immediate",
            {**files, "s_sin.S": files["s_sin.S"].replace(p1, p1[:-1] + b"1")},
        ),
        (
            "lanes differ",
            "ONEHALF's lanes in both files",
            both(lambda raw: set_word(raw, "ONEHALF", 0, 1)),
        ),
    ]
    saved = dict(HASHES)
    for message, what, bad in faults:
        if bad == files:
            raise SystemExit("self-test: the fault changes nothing: " + what)
        if message != "hash":
            for name, raw in bad.items():
                HASHES[name] = hashlib.sha256(raw).hexdigest()
        try:
            extract(bad)
        except ValueError as e:
            if message not in str(e):
                raise SystemExit("self-test: %s failed with another message: %s" % (what, e))
            continue
        finally:
            HASHES.update(saved)
        raise SystemExit("self-test: a planted fault went through: " + what)
    print("ok")


def main():
    mode = sys.argv[1] if len(sys.argv) == 2 else ""
    if mode == "--self-test":
        return self_test()
    if mode in ("-h", "--help"):
        print(__doc__)
        return
    if mode not in ("--write", "--check"):
        sys.exit(__doc__)
    try:
        text = extract(load())
    except (ValueError, KeyError, OSError) as e:
        sys.exit("varka_intel_table: %s: %s" % (type(e).__name__, e))
    if mode == "--write":
        with open(OUT, "w", newline="\n") as f:
            f.write(text)
        print("wrote", os.path.relpath(OUT, ROOT))
    else:
        with open(OUT) as f:
            if f.read() != text:
                sys.exit("%s differs from what the sources give; run --write" % OUT)
        print("ok")


if __name__ == "__main__":
    main()
