# Intel's `sin` and `cos` for x86_64, as bionic carried them (rows 774 and 773)

`s_sin.S` and `s_cos.S` are Intel's x86_64 `sin` and `cos` from AOSP's bionic libm
(`libm/x86_64/`), under Intel's BSD 3-clause licence (the notice heads each file; the same text
is in `licenses/LICENSE-intel-libm.txt`). They are the only source Varka's `sin` and `cos` ports
are written from: never HotSpot's stubs (GPLv2), never OpenJDK, glibc or any other library. They
are reference data only: kept byte for byte as received, never assembled, never in a jar.

Provenance: both files are byte for byte `libm/x86_64/s_sin.S` and `s_cos.S` of
`https://android.googlesource.com/platform/bionic` at commit `5d4f0e6a26b6` (31 October 2014,
"Add the optimized implementation of 18 math functions for x86 and x86_64 respectively"), as
checked on 16 December 2026 in `vecbricks/vfdlibm`, `reference/bionic-libm-x86_64/SOURCES.md`,
which holds the file history. The same two files are kept there for `vecbricks/vfdlibm#220`.

`sha256sum -c` in this directory checks the copies:

    ffbd626bd9ac87764214b7731451c8b6906308cc1ac0bce6fd31f32c631b1738  s_sin.S
    1ebdd577f3714a7af2366a7ec4b12fe6699bb91baa09473e1a50203d3cffb48a  s_cos.S

`dev/varka_intel_table.py` reads them, checks these hashes, and writes the generated
`IntelSinCosTables.java` under `sql/catalyst/.../codegen/varka/`. Row 773 adds `s_tanh.S` and
`s_cbrt.S` here, with their hashes.
