# Measurements, not adjectives

Any performance claim in code comments, plans or docs traces to a committed
benchmark result file. The methodology is fixed (`sql/varka/plans/m2/VARKA-14.md` 2.1): at least
five iterations over two-second windows, generated on an otherwise idle machine,
and any claim resting on a ratio under ~1.3x is re-run and compared by minimums
before it is written down. When a change moves committed numbers, regenerate the
affected results files in one run rather than patching quoted figures case by
case, and requote the docs from that run.

The tooling for that lives in `dev/`. `dev/varka_bench_regen.sh <module> <Class>`
regenerates one benchmark at both vector widths, refuses a busy machine, writes
the narrow run to a committed `-128bit-results.txt` companion and a provenance
sidecar (commit, JDK, kernel, CPU, load), and ends by diffing the wide file
against the committed one. `dev/varka_bench_diff.py` is that diff on its own:
before/after between two files, or a file and a git revision, of one CPU class (else
it exits 3), with the age of the pair, or A/B pairs inside
one file (`--within FILE --ab "label A" "label B"`), controls listed first.
Read the controls before anything else: a run whose scalar anchors are flat but
whose earliest sections all dropped was started on a machine still hot from a
test suite, and its numbers are the machine's, not the code's.

A diff's "moved 14.2%" means nothing on its own, because an unchanged file moves
too, and by a different amount per case: over ten runs the parity file's median
case moves 5%, its worst 227%. So a family's moves are read against its *band*,
a committed per-case tier (`<Class>-jdk25-band.txt` beside the results, from
`dev/varka_bench_band.py`) that the regen script's diff picks up by itself.
The rule for when a family gets one: **the first time someone has to read a
move in it**, not before. Then `dev/varka_bench_repeat.sh <module> <Class> 10
--band` runs the unchanged benchmark ten times on the quiet machine and writes
the band, `--narrow` the same for the 128-bit companion, and both are committed
with the results they band. Until a family has one the flat threshold applies,
and a move read against it is read with that said.

To show that a change made a kernel no slower, pair it against the merge base:
`dev/varka_bench_pair.sh <module> <Class>` (its header lists the options), or the CI pair run of
`skills/benchmarking.md`, "Start here", point 4, which also gives the threshold. The classes that
time a function, with their results files: `git grep -l '<f>(' -- 'sql/*Varka*Benchmark*'`.

To set a default from a 256-bit reading on an AVX2 host, read a stack-depth sweep of the arms,
by their medians, not one stack position: with the same machine code a kernel's timing can sit
1.3 to 1.7 times its median at particular depths, and a single reading can land in one
(`plans/m8/VARKA-715.md` 3.3 and 9; `skills/the-jit.md`, "A kernel can run twice as slowly at
some stack depths on AVX2, with the same code").

To dispatch `benchmark.yml` for a runner results file: `skills/benchmarking.md`, "Start here",
points 1 and 2 (the file names, the CPU class a run is named by, the provenance file, and when a
CPU is pinned: only for a claim against a number stored from that CPU). A run lands in the committed files through
`dev/varka_bench_sections.py`: `place` names the run's files by the CPU that measured them and
splices the named `sections` into that class's file in the workflow itself, and `splice OLD NEW --sections ...` does it by hand for a run that came back as
an artifact (the script's header; `plans/m8/VARKA-597.md` 4 and 11.5 are worked cases).

Two more guards. `dev/varka_bench_canary.sh` runs three fixed loops - a
compute-bound control, a cache-resident vector add, a memory-bound one - and
compares them with the committed baseline for this host; the regen script runs
it first and stops when the machine is not in its baseline state, because the
same code has measured its memory-bound kernels 20-27% apart on different days
with every compute-bound row flat. And `dev/varka_quote_check.py` checks that
every number with decimals quoted in the plans, the lesson files, the docs and the
README appears in a committed results file, now or in its history; the ones
that predate the tool are in `dev/varka_quote_allowlist.txt` with a reason
each, and that list only shrinks. It is a step of the gate.

**A comparison with stock Spark is with its newest feature release.** A new release is
switched by a row of the milestone in flight: the workflows' `STOCK_VERSION`, the comparisons
re-measured on the runners, the README and `BENCHMARKS.md` requoted from the new files, and the old release's files
kept as the record (a README line that still quotes the old release says so on purpose). A row
planned before the switch and not yet run measures against the new release. Row 552 switched
the chains from 4.2.0 to 4.3.0 (`plans/m8/VARKA-552.md`).

A regeneration ends with the requote: `dev/varka_bench_diff.py --git HEAD <file>
--requote` lists, under each moved row, every document line that quotes its old
number, and the regeneration is done when that list is empty or every line left
says on purpose that it quotes the number a change moved away from. The checks
that need volume run from `dev/varka_nightly.sh` - the canary, the fuzzer at ten
thousand iterations with the day's seed, the exhaustive sweeps, the guard against
the C2 deoptimization cycle, optionally the gate - into a dated log under
`target/varka-nightly/`.
