# VARKA-774: An exact vector `sin` and `cos` on x86, from Intel's BSD-licensed source

Row 774 is in `m8/PLAN.md` section 3. It left milestone 8 for item 142 of `m10/SCOPE.md` on 14
December 2026 and came back on 16 December 2026 by the owner's word, because the haversine post
(row 782) waits for it; its plan moved from `m10/` to `m8/` with it, and row 773 stays in
milestone 10 (3.7). This is its task plan, written before any code, by the plan-only change that adds it; the
row's own text, `m8/VARKA-771.md` 3.1 and 3.3 and `POST_HAVERSINE.md` (on branch `varka-782-haversine-post` until the post merges) are its inputs. Nothing in
sections 1 to 8 is built. Predictions are registered in 6.1 and scored in section 9 when the runs
exist.

## 1. Where this came from

Row 771's feasibility record (`m8/VARKA-771.md` 3.1) found `sin` and `cos` on x86 feasible with
caveats: HotSpot JDK 25 runs Intel's scalar library stubs, which are not fdlibm (VARKA-587:
21,203 of 1,048,576 `sin` lanes and 21,016 `cos` lanes differ from fdlibm), they use only
separately rounded SSE2 add, subtract and multiply with no fused multiply-add, and Intel's BSD
3-clause copy of the same code, bionic's `libm/x86_64/s_sin.S` and `s_cos.S`, gave `Math`'s bits
on 0 of 5,242,896 inputs per function (`m8/VARKA-771.md` 1.1). Row 774 is the port.

The case for building it now is the haversine post (`m8/POST_HAVERSINE.md`, on branch
`varka-782-haversine-post` while the post is open). After row 750's `atan2` port the kernel's only
per-lane calls are two `sin` and two `cos` a row. The figures are from committed files, all the
EPYC 7763 at 256 bits over 8192-row passes:

* `VarkaHaversineBenchmark-jdk25-runner-epyc7763-2-results.txt`, which exists only on that branch
  until the post merges: stock Spark 90.0 ns a row, the kernel with `atan2` the per-lane call 61.9,
  with `atan2` the fdlibm port 59.9 (1.5x Spark), and the Vector API's inexact `SIN/COS/ATAN2` 23.9
  (3.8x). The `atan2` port moves the kernel by 2 ns only: the four `sin` and `cos` calls are the
  cost.
* On master, `VarkaHaversineBenchmark-jdk25-runner-epyc7763-results.txt` reads 90.1 for Spark
  and 95.2 for the `atan2` port arm (0.9x: an earlier head, so not comparable with the branch's
  file), and `VarkaHaversineBenchmark-jdk25-runner-epyc7763-ceilings-results.txt` carries 23.9 for
  the Vector API arm and its exactness line, 1154 of 8192 rows differing from Spark's bits.

Section 9 scores against the committed results of 774c, not against the post's numbers.

The gap between 59.9 and 23.9 is what an exact vector `sin` and `cos` can take. The same two
functions are the core of every geodetic and signal query, so the port is not haversine's alone.

## 2. The admission check

Done by row 771: the bionic files equal `Math` on 5,242,896 inputs per function, 0 differences.
Two checks stay open and are 774a1's first commit:

* **Sin and cos bits are one JDK build's.** A later JDK can change its stubs. The start-up probe of
  3.4 turns the port off when it disagrees with `Math`. Its probe set is row 587's (3.7) plus the
  edges 3.1 names, which 774a1's first commit reads off the BSD source: a plan cannot fix an edge
  it has not verified.
* **Aarch64 is outside the port** (3.5). HotSpot's own `sin` and `cos` there are an FMA-fused
  fdlibm (`m8/VARKA-771.md` 3.2: 54,794 `sin` and 29,538 `cos` lanes differ from `StrictMath` in
  `VARKA-587-math-host-arm.txt`), so nothing here applies to it.

What the check would have rejected: an x86 library that differs from the BSD copy. It does not,
on the one JDK measured; nothing else is claimed.

## 3. The design

### 3.1 The source and the rule

The port is derived only from bionic's `s_sin.S` and `s_cos.S` (commit `5d4f0e6a26b6`'s lineage,
BSD 3-clause, Intel 2014), kept in the repository with their licence and the attribution it asks
for, under the layout part 774a1 builds for `s_sin.S` and `s_cos.S` and row 773 reuses for
`s_tanh.S` and `s_cbrt.S` (3.7). No other code is read for
it: not HotSpot's
`stubGenerator_x86_64_{sin,cos}.cpp` (GPLv2 only), not the JDK's, not any other library's. The
port keeps each operation and its grouping, uses no `Fma` node, and keeps the compensated sums
in the order the source has them (`m8/VARKA-771.md` 3.1, "sin", point 4).

Ranges, from the record (verified against the BSD source by 774a1's first commit, not by this plan):

* main path `2^-252 <= |x| < 90112`, branch-free in the vector: one reduction `x = N*(pi/32) + r`
  with three Cody-Waite parts, one 64-entry by 4-double table (2 KB, shared by `sin` and `cos`),
  four lookups a lane;
* the tiny arms and zero (blended in the vector) and, for `cos`, `1 - |x|` below the window;
* `|x| >= 90112`, NaN and the infinities: a per-lane `Math` call (3.3).

`sec` and `csc` are `1 / cos` and `1 / sin` in Spark, so they ride on the same two ports.

### 3.2 The table node

Every lookup uses row 772's table-lookup IR node (part 772a, built on `varka-772`, merged as #2152) and its
gather-or-per-lane-load lowering. This row adds no node of its own. It waits on 772a's merge and
on 772b's benchmark (merged results, below), which says whether four gathers a lane pay at 128,
256 and 512 bits on the EPYC 7763 (AVX2 gathers are slow on Zen 3).

Answered 16 December 2026 (`m8/VARKA-772.md` 9): a four-lookup gather pays at 256 bits (the 7763
1.43 times the per-lane loads, the 9V45 1.23) and at 512 bits (the 9V45 1.43), AVX2 on Zen 3
included (512 bits by best time), and at 128 bits it loses by 30 times, so the port gathers only
through `AUTO` and never forced to 128 bits.

### 3.3 The rare lanes

`|x| >= 90112` (Payne-Hanek, a looping integer path), NaN and infinities stay a per-lane `Math`
call through `MathFinish`, so the port is exact on them by being the call. The shape dispatch of
row 760 applies the same way: when a vector's lanes are all in the main window the emitted body
is the slim one with no per-lane step, and only a vector with a flagged lane takes the finishing
body. Row 760's form (the min/max test over the lanes, the slim body in the drive loop, never a
helper call that boxes) is the model, and 774b adopts it after row 760's own measurement; until
that merges, 774b is the blended form with the per-lane finish.

### 3.4 Flags, probe and default

One emit flag per port, `mathPortSin` and `mathPortCos`, off until the default is decided, as
`mathPortSinh` and the others are (`m8/VARKA-357.md` 12.1, decision 2). The port is chosen only
where `Math` runs
Intel's library (an x86 HotSpot), decided when the compiler starts by comparing the port with
`Math` on the fixed probe set; it falls back to the per-lane call on any difference and on every
non-x86 host. A test plants a mismatch and expects the fallback.

### 3.5 Arm and `tan`

The repository records that on aarch64 `sin` and `cos` are HotSpot's own FMA-fused stubs and that
they stay per-lane `Math` calls (`m8/VARKA-771.md` 9). This row leaves Arm out: no port, the
flags decline there, so the emitted kernel is unchanged and no Arm run is scheduled (it would
compare a kernel with itself; the post's Arm runs are on a Neoverse V3 anyway). A fused port for
Arm would be a row of its own, opening with the measured question of whether Arm's stubs can be
reproduced.

`tan` (`s_tan.S`, about 20 lookups a lane) is left out by this plan. Row 774's text lets it join
only if gathers pay at that count; row 772b's file (32-entry tables in L1) does not decide it for
`tan`'s real tables, so it is decided by adding a part here, and until then `tan` keeps its
per-lane call.

### 3.6 The reference and the cross-link

`vfdlibm` (github.com/vecbricks/vfdlibm) is the reference and test oracle for every other port
here, but fdlibm's `sin` is not Intel's, so it cannot be this port's oracle. The oracle is `Math`
itself on x86, the only definition of the bits. Whether `vfdlibm` also gains Intel's algorithm
(a scalar Java transliteration of the BSD source, so the port is testable on hosts where `Math`
differs and the bits are reviewable) was the owner's question 1: on 16 December 2026 the owner
answered yes, as vfdlibm#220 (a scalar Java `sin` and `cos` from the BSD source, equal to `Math` on
x86 JDK 25). The two repos link both ways, vfdlibm#220 here and row 774 in the issue
(`m8/VARKA-357.md` does this for `tanh`, vfdlibm#195), and the `vfdlibm` change merges first:
774a2's tests use it as the oracle beside `Math`.

### 3.7 Row 773's layout and probe, folded into 774a1, and what is unchanged

Decided on 16 December 2026 (the owner's order of work): row 774 no longer waits on row 773. What
row 773 would own for the two ports to share, the directory and licence layout of the Intel-headed
sources, the `dev/.rat-excludes` entry, and the start-up probe's framework (the fixed probe set and
the fall-back when a port and `Math` disagree), is built by part 774a1 (section 8), for `sin` and
`cos` first. Row 773 has no plan file (checked on `origin/master` `1d284b77413`: no
`VARKA-773.md` in any milestone's folder), stays in milestone 10 (`m10/SCOPE.md` item 142), and
when it starts it reuses 774a1's layout and probe and adds only `tanh` and `cbrt`'s constants and
probe inputs. Its row text in `m8/PLAN.md` still says it owns the layout; that sentence is owed a
correction by the change that next edits row 773, which this plan-only change does not touch.

Unchanged: the existing fdlibm ports and their flags, `MathFinish`, the cost model of row 335,
the Vector API arm, and `tan`, `tanh` and `cbrt`.

### 3.7.1 The bionic sources on disk

The BSD sources are not copied here; 774a1 copies them, with their licence, into the layout. What
is on this machine, checked on 16 December 2026:

* `/home/max/proj/varka-771-bsd`, the path the owner's brief named, is a worktree of this
  repository on branch `varka-771-bsd` (head `f0d41793584`) and holds no `.S` file; commit
  `5d4f0e6a26b6` is not an object in it (`git cat-file -t` fails). The sources are in the scratch
  area `/home/max/varka-ops/scratch/bionic-libm/`: `s_sin.S` (sha256
  `ffbd626bd9ac87764214b7731451c8b6906308cc1ac0bce6fd31f32c631b1738`), `s_cos.S` (sha256
  `1ebdd577f3714a7af2366a7ec4b12fe6699bb91baa09473e1a50203d3cffb48a`), `s_tan.S`, `s_tanh.S` and
  `s_cbrt.S`, each headed "Copyright (c) 2014, Intel Corporation" with the BSD terms. That folder
  is no git checkout, so it cannot prove that the bytes are the commit's; no clone of bionic is
  on the machine. 774a1's first commit therefore records the sha256 of each file it copies and
  asks the owner for a bionic checkout at `5d4f0e6a26b6` (or its lineage) to compare against; a
  builder downloads nothing.
* Table constants are extracted by a script from the `.S` files into a generated Java table, never
  typed by hand (774a1); the script checks its output against the documented definition of the
  table (sin and cos of `j*pi/32` split in parts), which `m8/VARKA-771.md` 1.1 found to hold on 62
  to 64 of 64 entries, so the entries that differ are the source's, kept as the source has them.

### 3.8 Registered op counts

None yet. 774a2 prints each port's IR node counts and emitted bytes with `dev/varka_emit.sh` and
records them here; the estimate is about 57 floating-point operations and four lookups a lane
(`m8/VARKA-771.md` 3.3).

## 4. Files

Named by the sheets of 774a1 (layout, table, script, probe) and 774a2 (the ports), not here: `VarkaMathPort.java` (the two ports), the table constants and
their licence file with a `dev/.rat-excludes` entry (774a1's layout),
`VarkaMathPortSuite` and `VarkaMathExactSuite` (the tests), the `mathPortSin` and
`mathPortCos` options and the registry and census lists they touch
(`sql/varka/ADDING_AN_OPTION.md` step 5), and `VarkaHaversineBenchmark` for 774c.

## 5. Tests, and what each is for

1. The port, with the per-lane finish of 3.3 in place, against `Math` on the row 587 probe inputs,
   then on a billion seeded inputs per
   function on an x86 runner at 128, 256 and 512 bits, including `+-0`, NaN payloads, the
   infinities, the subnormals and both sides of `2^-252` and `90112`: it catches a mistyped
   constant or a regrouped sum, the main risk.
2. Planted faults, one per kind (a constant's last bit, a swapped compensated sum, an FMA): each
   must fail test 1, as row 747's three planted faults do.
3. The start-up probe turns the port off under a planted mismatch; the flag off gives today's
   per-lane call bit for bit.
4. A kernel with a flagged lane and one with none give the same bits as the per-lane call.
5. The registry suites that walk every node and option, and `VarkaEmitterBudgetSuite`'s size
   check for the haversine kernel (risk 3): the kernel's emitted method size is asserted and
   printed. A kernel over 8,000 bytes is regrouped and then declined by design
   (`m6/VARKA-87.md` 2.2); that is prediction 4's outcome and starts row 776, so the test records
   the size and fails only when the kernel declines for another reason.

## 6. The measurement

`VarkaHaversineBenchmark` gains the port arm beside the per-lane arm and the Vector API arm; a
`sin` and a `cos` microbenchmark arm in `VarkaHyperbolicPortBenchmark`'s shape reads each port
against the call and against `Math` per row, at 256 and 512 bits, committed. Runs are dispatched
on `vecbricks/varka` runners: the EPYC 7763 (the reference), and the EPYC 9V45 for 512 bits; no Arm
run (3.5). The control row is the per-lane arm of the same file.

### 6.1 Predictions, registered before the run

Prices, derived from section 1's file: the kernel is the rest of the row `R`, the `atan2` port
`A` and four calls. The Vector API arm's 23.9 ns is `R + A` plus four inexact vector `sin` and
`cos` (about 2 to 4 ns each, 8 to 16 in all), which puts `R + A` at 8 to 16 ns. Then 59.9 =
`R + A` + four per-lane calls puts a call at about 11 to 13 ns, which agrees with the control: five
`Math` calls in the scalar loop with no row cost 74.9 ns, about 15 each, `atan2` the dearest.

1. A bare exact `sin` or `cos` port reads about 4 to 6 ns a row against the per-lane call's 11 to
   13 (`m8/VARKA-771.md` 9 for the port's price): 2 to 3 times faster. Eight ns or more says
   gathers are slow on the 7763 (the 772b results favour the gather, 3.2).
2. Haversine at 256 bits on the 7763 reads `R + A` plus four ports, 8 to 16 plus 16 to 24: a band
   of **24 to 40 ns a row**, centred near 32, 2.2 to 3.7 times Spark's 90.0. The 28 to 32 ns
   (about 3 times) the owner's brief gave is the middle of that band, and holds only if the
   ports read at the low end of prediction 1. This is a prediction to measure, not a fact; a
   reading above 40 ns says the gathers or the method budget, not the arithmetic.
3. On the haversine query every row's bits equal Spark's: 0 of 8192 differ, against 1154 for the
   Vector API.
4. The haversine kernel stays under the 8,000-byte method budget with four ports inline; if it
   does not (four copies of about 57 flops and a table each), row 776's chain is the fallback,
   and row 776 starts then.

The default is the rule of `m8/VARKA-357.md` 12.6, unchanged, so 774d invents none: the flag
turns on when, in both 256-bit runs, the call's time is at least 1.3 times the port's on the
`ordinary` table and on the `one row in 64 special` table, and on the `every row special` table
the port's is at most 1.3 times the call's; a reading within 1.3x is a tie and keeps the call. As
amended on 29 November 2026 (`VARKA-715.md` 3.3), the times are the medians of
`VarkaStackSweepBenchmark`'s two 256-bit files, and the sweep wins where it and the probe's best
times disagree, so 774c adds `sin` and `cos` arms to the stack sweep and commits both runs. The
third condition is the one that decides: `sinh` and `cosh` cleared the first two and failed it
(12.6's verdict of 357b6). The shape dispatch of 774b is what is meant to bring the
every-row-special class within 1.3x.

## 7. Risks

1. **Bit-exactness of the reduction.** A wrong grouping of the three Cody-Waite parts or of the
   compensated sums shows as a few differing lanes in a billion; test 1 at that volume is the
   only check that sees it, and the planted faults prove the check can fail.
2. **The large-argument path.** `|x| >= 90112` stays a call; data with many such lanes (random bit
   patterns) loses the gain. The shape dispatch bounds the loss to the call's cost, which row 760
   measures for `sinh`; row 774's own every-lane-special class must read no slower than the call.
3. **Code size.** Four ports of about 57 flops and four table reads each in one haversine kernel
   may pass the 8,000-byte method budget (`DontCompileHugeMethods`); the `sinh + cosh + tanh`
   composite already reads 9,016 bytes. Test 5 measures it; row 776 is the way out.
4. **Gather cost.** 4 gathers a lane through an `int[]` index map may cost more than the arithmetic
   on Zen 3; row 772b measured it (3.2): the gather pays at 256 bits.
5. **The JDK moves.** The probe of 3.4 is the guard; a JDK whose stub changes turns the port off.
6. **Licence and provenance.** A reader of HotSpot's stub could taint the port; the rule of 3.1
   names the only source, and the review of the port's PR checks that no constant came from
   elsewhere.

## 8. Sequencing

Parts, each its own pull request. Sizes are estimates in counted lines; the PR cap is 1000 and no
part here is planned past about 700. The sheets are written when the part starts. Order: vfdlibm#220
(in `vecbricks/vfdlibm`, Intel's `sin` and `cos` as a scalar Java reference, the oracle, merging
first), then 774a1, then 774a2, then 774b and 774c in either order, then 774d. Row 772's part 772a
is merged (#2152), so the table node exists. Each part's branch line reads ``**Branch:**
`varka-<part>-<topic>` from master`` for `dev/varka_task_new.sh --part`.

* **774a1** the shared layout and probe, for `sin` and `cos` first (row 773's work, folded in on
  16 December 2026, 3.7): the Intel-headed sources and their licence and attribution under one
  directory, the `dev/.rat-excludes` entry, the script that extracts the table constants from the
  `.S` files into a generated table (never typed by hand) with its check against the table's
  documented definition, the table itself (the 64 by 4 doubles, about 250 lines if counted), and
  the start-up probe's framework: the fixed probe set (row 587's inputs plus the edges 3.1 names,
  read off the BSD source in this part's first commit), the comparison with `Math` and the
  fall-back, tested by planting a mismatch. No port yet. About 520 counted lines (30 layout and
  exclusion, 120 script, 250 table, 120 probe framework); if the table's file counts as generated,
  about 270. Medium. Branch `varka-774a1-bsd-layout`. Waits on vfdlibm#220 (merged first, as the order above says) and on the owner's bionic
  checkout for the hash comparison of 3.7.1.
* **774a2** the `sin` and `cos` ports with their per-lane finish for `|x| >= 90112`, NaN and
  infinities (3.3's blended form), behind `mathPortSin` and `mathPortCos`, the two options' lists
  (`sql/varka/ADDING_AN_OPTION.md` step 5), tests 1 to 5 with vfdlibm#220 as the oracle beside
  `Math`. About 560 counted lines (the ports 220, the options and registry lists 80, the tests
  260). Large. Branch `varka-774a2-sin-cos`. Waits on 774a1 and vfdlibm#220.
  **Its first vector gate, before anything else is measured:** bit identity with `Math` (the zero-allocation
  half of this gate moved to row 795 on 18 December, see section 9), under `isa=avx2` as well as
  the defaults. The headline host, the EPYC
  7763, has no AVX512DQ, where a `D2L` in the reduction boxes, which sank #2166's dispatch; the
  reduction's `N` (`x = N*(pi/32) + r`, `|N|` at most about 917,000 for `|x| < 90112`) therefore
  takes an int conversion (`D2I`), never `D2L`, and the gate fails the port that boxes.
* **774b** the shape dispatch of row 760's form for the finish, after row 760 merges: no bits
  change; it exists for the every-row-special class and so the default. About 250 lines. Medium.
* **774c** the harness arms: `sin` and `cos` in `VarkaStackSweepBenchmark` and in
  `VarkaHyperbolicPortBenchmark`'s shape, the port arm in `VarkaHaversineBenchmark`, and the
  committed 7763 and 9V45 runs. About 300 lines. Medium. Needs 774a2, and 774b for the
  every-row-special class at its final form.
* **774d** the default by 12.6's rule, the docs and the census (`sec`, `csc`). About 150 lines.
  Small. The haversine post's closing figure is row 782's, which waits on this row: 774d hands it
  the committed numbers and writes none of the post.

It unblocks the haversine class's exact kernel (row 782's post, which since 16 December 2026
waits for this row: its post cannot close before 774d hands it the numbers), every query over `sin`, `cos`,
`sec` and `csc`, and a clean test of row 776 on a real kernel.

## Questions for the owner

1. Answered 16 December 2026: `vfdlibm` gains a scalar Java form of Intel's `sin` and `cos` from
   the BSD source as the reference (vfdlibm#220), beside `Math` on an x86 runner.
2. 774a2 starts with the blended finish of 3.3 and 774b adds row 760's shape dispatch after it merges: is that the order? (This plan assumes yes; 774a2 does not wait on the answer unless it is no.)

## 9. Outcome

*16 December 2026, part 774a1 built* (branch `varka-774a1`): the layout, the table script and the
probe framework; no port, no option, no emitted code. What exists:

* `sql/varka/third_party/intel-libm/`: `s_sin.S` and `s_cos.S` byte for byte (the sha256 of 3.7.1,
  checked by `sha256sum -c` and by the script), `SOURCES.md` (provenance), `licenses/LICENSE-intel-libm.txt`,
  entries in `LICENSE` and `LICENSE-binary`, and `intel-libm/*` in `dev/.rat-excludes`. No `NOTICE`
  entry: Intel's terms ask only for the notice, which the licence file, the `.S` headers and the
  generated Java carry. Row 773 adds `s_tanh.S` and `s_cbrt.S` to the directory.
* `dev/varka_intel_table.py` (`--write`, `--check`, `--self-test`; `--check` runs in CI's docs
  job) writes `IntelSinCosTables.java` beside the emitter: `CTABLE` (64 entries of four doubles,
  `[C_hl, S_hi, S_lo, sigma]`) and every scalar the ports need (`P_1` to `P_3`, `PI32INV`, the
  `SC_1` to `SC_4` lanes, `ONEHALF`, `ALL_ONES`, `TWO_POW_55`, `TWO_POW_M55`, `ONE`). Checks: the
  hashes; the shared labels equal in both files; `P_1`'s immediate in `s_sin.S` equals `s_cos.S`'s
  label; the table is 256 doubles and every entry agrees with `cos` and `sin` of `j*pi/32` within
  1e-15 (`C_hl + sigma` is the cosine and `S_hi + S_lo` the sine). Its output has the same
  constants, in the same order, as vfdlibm#221's generated table (compared on 17 constants and
  256 table words).
* `VarkaMathProbe` and `VarkaMathProbeSuite`: the fixed probe set (`sinCosInputs`, about 3 thousand
  inputs: the edges below, then 6 by 256 draws: row 587's four kinds with its seed, not its exact
  values, and two over `[-90112, 90112)` and `2^-252` to `2^17`) and `probe(osArch, port,
  reference, inputs)`, whose verdict says no on any raw-bit difference and on any non-x86 host.
  An empty set and a port that throws say no too. Tested by planting one wrong input, at the first, a
  middle and the last position.

**What reading the source confirmed and added.** The main path's test in both files is
`(hi32(x) & 0x7FFF0000) - 0x30300000 <= 0x10C50000` unsigned: a test of the top 16 bits of `|x|`,
which must lie in `[0x3030, 0x40F5]`, that is `2^-252 <= |x| < 90112` (`0x40F6000000000000`), as
the files' comment and 3.1 say; the window is a top-16-bit test, so its edges are exact bit
patterns, and the probe set holds both sides of each. Below the window the files split on the top
16 bits: zero and subnormals (`top16 == 0`, where `s_sin.S` multiplies by a constant just under
one) and the other tiny values (scaled by `2^55`); `s_cos.S` has one arm, `1 - |x|`. In the table,
`S_hi + S_lo` is the sine itself, not twice it (the comment's "2 * 53-bit sin" reads as 53 bits
twice); the script's check against `cos` and `sin` of `j*pi/32` found it.

*16 December 2026, the pin moved* (branch `varka-vfdlibm-033`): vfdlibm 0.3.3, which adds
`IntelSinCos.sin` and `IntelSinCos.cos` (vfdlibm#220), replaces 0.3.2 in `sql/catalyst/pom.xml` and in
`VFDLIBM_VERSION` of `VarkaMathPortBenchmark` and `VarkaHyperbolicPortBenchmark` (`VarkaPowPortBenchmark`
takes the first's). The committed results files keep 0.3.2 in their names and labels. This is the
follow-up the vfdlibm side of the order in section 8 waited on; 774a2 now has its oracle.

Not built: parts 774b to 774d. Section 6.1's predictions are scored here by 774c and 774d after the
runs, and nothing above is rewritten to match them.

*16 December 2026, part 774a2 built* (branch `varka-774a2`, on `varka-774a1`): the two ports behind
`mathPortSin` and `mathPortCos`, off by default until 774d. What exists:

* `VarkaMathIntelSinCos`, the IR port and its scalar twin (the operation order of the `.S` files,
  which the start-up probe holds to `Math`); `VarkaMathPort.sin` and `cos`, and
  `answersSparksCall(SIN|COS)` true only on an x86 JDK 25 whose probe found no difference, so the
  flags decline on aarch64 and on any other JDK by the existing gate. `sec` and `csc` ride the
  same ports (`reciprocal` in `VarkaMathCompiler`).
* The shape: the reduction `N` is one `D2I` and its double one `I2D` (no `D2L`); the index is
  `NarrowLane(AND(WidenLane(N), 63))` (for `cos`, `N + 16` before the mask), shared by four
  `TableLookup`s of 64 entries (the table's four columns), so `TableLookup.indexIsTotal` holds and
  `VarkaTableLookup` decides the gather (AUTO). The tiny arms are blends; the root is `MathFinish`
  by `Math.sin` or `Math.cos` on `|x| >= 90112`, NaN and the infinities.
* **A correction to 3.1 and the probe's comment:** `s_sin.S` splits its tiny arms on the exponent
  field being zero (`shrl $20; cmpw $3325`), that is `|x| < 2^-1022`, not on a top word of zero:
  subnormals up to `0x000FFFFFFFFFFFFF` take `x * 0.111...1`.
* The oracle is `Math` on x86 and the scalar twin. vfdlibm 0.3.2, which Varka pinned when this
  part was built, has no `IntelSinCos`; the pin has since moved to 0.3.3 (above), and
  `IntelSinCos` joins the tests and the benchmark's vfdlibm arm in a follow-up.
* Registered op counts (3.8), `dev/varka_emit.sh` at 4 lanes: `sin` is 99 IR lines (finish
  included) and `cos` 93, each with four 64-entry lookups and six conversions; the dense loop
  method is 1,137 bytes for `sin` and 1,071 for `cos`, the masked one 1,359 and 1,244, with 84
  and 78 `DoubleVector` calls, and the class's `<clinit>`, which fills the four tables, is 1,684.
  Each method is far under the 8,000-byte budget at 2, 4 and 8 lanes in both lookup forms (the
  largest, `sin` at 8 lanes with per-lane loads, 1,937). A body carries 107 vector call sites
  against the call-site budget of 93, so C1 refuses it: a fact for 774b and 774d.
* Size: this part is about 1,000 counted lines, over the 600 aimed at (the licence headers of the
  Intel-derived file and the gate suite); a split would put the flags after the port.
* The gather's `int[]` index spill was a new array a body call (96 to 256 bytes a batch); it is
  now one array a thread (`VarkaScratch.lookupSpill`), so a warmed batch allocates 0 bytes, which
  `VarkaTableLookupSuite` asserts (`VarkaSinCosPortSuite`'s test moved to row 795, section 9). That change to row 772's lowering is
  its own branch, `varka-772-spill`, between 774a1 and this part.
* The template warm-up gained `IntVector.intoArray` (the spill), the indexed
  `DoubleVector.fromArray` (the gather) and `DoubleVector.zero` (the per-lane form's start):
  `VarkaWarmupReachSuite` named the first two at 0 calls in the Build of #2248.
  The gather alone released `VarkaKernelWarmupSuite`'s wide shape in #2248's Build: on the laptop
  the shape was released in every probe with the gather (sbt twice, direct probes at 16, 32 and
  64 bytes) and compiled in the two runs without it, with or without the spill and the zero.
  Its half-width index class is a second receiver class in the shared int templates. The warm-up
  now calls the gather at the preferred width and at 128, 256 and 512 bits, three or more index
  classes on every host (the 64-bit species builds no index vector), and the shape compiled in
  every probe at the three widths and in the three suites' sbt run
  (`VARKA-389.md` 8.4a is the mechanism's family).

*16 December 2026, part 774c built* (branch `varka-774c`, on `varka-774a2`): the harness arms,
no committed run yet (the EPYC runs are dispatched on the pull request, `774c-dispatch.txt`).

* `VarkaHyperbolicPortBenchmark` gains `SIN` and `COS` as its fifteenth and sixteenth `Fn` (seeds
  14 and 15; no earlier function's draw moves): Spark's `Sin` and `Cos`, the per-lane `Math` call
  kernel and the port (`VarkaMathPort.sin` and `cos`), with `Math` as the oracle in place of
  `StrictMath` (on x86 JDK 25 `Math.sin` is Intel's stub) and no vfdlibm arm (vfdlibm 0.3.3's
  `IntelSinCos` is not wired in). The four classes are `ordinary x in [-10, 10)`, the window
  `[-90112, 90112)` (every lane on the main path), one row in 64 special and every row special,
  a special lane being tiny, subnormal, zero, a window edge, `|x| >= 90112`, NaN or an
  infinity. Every arm is held to `Math` bit for bit after the settle and before timing, and each
  arm's allocation in a pass is printed, as for the other functions. The function filter
  `-Dvarka.bench.functions=` (VARKA-760b's, on master) limits a run to `sin,cos`.
* `VarkaStackSweepBenchmark` sweeps `sin` and `cos`, port and call, beside its control on the
  three classes 12.6 reads (ordinary, one in 64 special, every row special:
  `VarkaHyperbolicPortBenchmark.sinCosRuleInputs()`), and the rule's inputs section gives the
  call's median over the port's for each.
* `VarkaHaversineBenchmark` gains the Intel ports (`withMathPortSin` and `withMathPortCos` on)
  with the `atan2` call, with the `atan2` port, with the `atan2` call under `stripCalls`, and the
  all-port kernel at a 256-bit species on a host wider than 256 bits. An arm is taken only where
  no `sin` or `cos` call is left in the compiled tree, and is held to vanilla Spark's raw bits.

Read off the dry runs (laptop, 256 and 512 bits; not measurements):

* Every `sin` and `cos` arm is bit-identical to `Math` on all four classes, and the haversine
  kernel with the `sin` and `cos` ports and the `atan2` call is bit-identical to Spark on both
  classes. Allocation in a warmed pass: 0 bytes for Spark, the call kernel and the port on the
  ordinary and window classes, **but the port allocates 33 to 36 MB a pass at 256 bits (24 to
  26 MB at 512) on the one-in-64 and every-row-special classes**, which hold `Math` finish
  lanes: the blended finish boxes on a vector with a flagged lane. That is what 774b's shape
  dispatch is for, and 774d's rule would fail the port on those classes until it lands.
* The kernel with all five ports (four `sin` and `cos`, one `atan2`) keeps the `atan2` call at
  the defaults, so the all-port haversine arms are left out with a note. The arms that run are
  the `sin` and `cos` ports with the `atan2` call; the prediction of 24 to 40 ns for all ports
  cannot be measured before row 776. *This bullet first said the cause was the 8,000-byte method
  budget (a 9,570-byte masked loop); the 774b ceiling runs below correct it: the cause is the
  ports' chain-depth cap.*
* The `stripCalls` arms (existing and new) were not taken in the dry run (scratch of 0 bytes a
  row on this base), so they are left out there as well.

Section 6.1's predictions stay unscored until the runs are committed.

*16 December 2026, part 774b built* (branch `varka-774b`, on `varka-774c`): the shape dispatch of
row 760's form for the finish, behind `mathPortDispatch` as `sinh`'s is (no new option, no new
mechanism).

* `VarkaMathIntelSinCos.dispatched` and `VarkaMathPort.sinCosDispatched`: the body is the main
  path alone in every lane (no tiny arms), and the one-operand `MathFinish` takes the lanes
  outside `2^-252 <= |x| < 90112` (the tiny arms, zero and subnormals included, NaN and the
  infinities) to `Math.sin` or `Math.cos`, which the finish makes only where such a lane is. The
  condition is two compares joined by `Or`. The bits are the blended port's and `Math`'s: the
  only lanes that move are the tiny ones, which become the call.
* `VarkaMathCompiler.dispatches` generalizes from `sinh` to `sin` and `cos` (so `sec` and `csc`):
  under `mathPortDispatch`, with or without their own flag, where the options bake a double lane
  count. Unlike `sinh` it has no `convertsFallBack()` gate: the reduction is `D2I` and `I2D`,
  which x86 has at every level, so `isa=avx2` dispatches (a test compiles at `UseAVX` 2 and 3).
* What the dry runs showed, which corrects 774c's reading. The 24 to 36 MB a pass on the
  special classes of 774c's dry runs were a harness artefact: the dry run settled a kernel on the
  ordinary class alone, so a kernel whose finish holds a rare-lane branch carried it as a trap
  and the first special lane deoptimized it into the interpreter, which boxes. With each class
  settled before its allocation is read (this part's change to the dry run), the laptop's 256-bit
  dry run reads 0 B on all four classes for the call, the blended port and the dispatched port
  alike; `VarkaSinCosPortSuite`'s sampler (20,000 warm batches) read 0 B for the blended port
  before this part. The dispatch is therefore not what removes an allocation; what it changes is
  the body: the main path alone, no tiny arms, so a tiny or zero lane is a call. Whether that is
  faster on the special classes is for 774c's EPYC runs, with `-Dvarka.bench.blendedSinCos=true`
  as the before arm. CI's Build and option matrix verify the part; no local suite ran after the
  last edit, and the 512-bit and `isa=avx2` dry runs were not taken.

*18 December 2026, why the all-port kernel keeps the `atan2` call* (part 774b's ceiling arms,
`VarkaHaversineBenchmark`, the budget-lifted all-port kernel): what declines the `atan2` port in
the kernel with the `sin` and `cos` ports is the ports' chain-depth cap of 64
(`VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH`), which the port gate checks first. The `atan2` port alone
is 49 levels over operands that hold the `sin` and `cos` ports, so the tree passes 64 before any
method is sized. The all-port kernel the first dry run measured, 9,570 bytes in its masked loop
(how that build got past the cap is not recorded), is over the 8,000-byte method budget too, so
lifting the cap alone would meet the budget next; no run lifts one limit alone. Prediction 4
(section 6.1, the kernel stays under 8,000 bytes) is scored by this: with the cap lifted the
kernel is over it, and what row 776's chain would have to fit is both limits. The arm is built
with `withMethodByteBudget(1 << 20)` and `withMaxChainDepth(256)`, and timed only on a JVM with
`-XX:-DontCompileHugeMethods`, since a method over 8,000 bytes is otherwise never compiled. It is
a ceiling, not a setting.

The runs (vecbricks/varka benchmark runs on #2248): the all-port kernel with the depth cap and
the budget lifted against the `sin` and `cos` ports with the `atan2` call.

| run | host | all ports, lifted (ms) | `sin`/`cos` ports and `atan2` call (ms) |
| --- | --- | ---: | ---: |
| 50182671202 | EPYC 7763 | 274 ms | 205 ms |
| 50187436896 | EPYC 9V45, 512 bits (noisy) | 258 ms | 96 ms |
| 50184199750 | EPYC 9V45, 256 bits | 109 ms | 107 ms |

The all-port kernel is no faster on any host and slower on two, so `atan2` stays a per-lane call
beside the `sin` and `cos` ports, which is what row 774 ships (the owner's decision of 18 December
2026); the cap is not raised for it.

*18 December 2026, the warmed sin and cos allocation test moved to row 795.* By the owner's word
of 18 December (as for #2230's and #2233's tests), `VarkaSinCosPortSuite`'s "a warmed sin or cos
kernel allocates nothing a batch, on rows of the window and on rows with a call" is out of 774a2
and owned by row 795. It is kept at commit `35dd8c6ca51`, in
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaSinCosPortSuite.java`
(the test `allocatesNothing` and its helper `allocatedPerRow`, with the `EVERY_ROW_SPECIAL` shape).
The evidence is option matrix run 50300921207 (vecbricks/varka), bin b004, configuration
`denseValidityOnce=false,validityByBitmap=false,validityOrFirst=false` on an EPYC 9V74 at 512 bits:
"SIN WINDOW: 160000 bytes over 2000 batches of 1024 rows, 0.078125 a row
(conversionsFallBack=true)". That is a fixed 80 bytes a batch, the per-batch `MemorySegment`
residue that row 795 owns, not the port. The "zero allocation per batch" gate in the part's
description above and the sentence in the 774a1 outcome that `VarkaSinCosPortSuite` asserts it
are therefore row 795's to close; the suite's other tests are unchanged.
Only the `SIN WINDOW` result of that run is recorded here: the every-row-special shape's result is
not, so the per-lane-call lanes of sin and cos have no allocation guard until row 795 restores the
test. Row 795's text does not yet list it among its held-back tests; its next edit adds
`VarkaSinCosPortSuite.allocatesNothing`, kept at `35dd8c6ca51`, and counts it in "Done when".
In 774b the moved test also ran the dispatched form (`forms(fn)`) and the `ONE_IN_64` shape; that
version is at `62164e0a475` (774b's head before this move).

*18 December 2026, part 774d built* (branch `varka-774d`, on `varka-774b`): the defaults, the docs and
the census, with the default **conditional on the committed runs**. Section 6.1's rule
(`VARKA-357.md` 12.6) needs committed EPYC runs of the merged form, which do not exist yet. What
exists is diagnostic, uncommitted (scratch of the builder, an older base) and covers the haversine
kernel's ordinary class only, with the `atan2` call kept: the 7763 reads 97.0 ns a row for Spark
and 48.2 with the ports, the 9V45 58.9 and 25.2 at 256 bits and 55.8 and 23.0 at 512 (25.1 with
AVX-512 off). Those say the port wins on ordinary lanes; they say nothing about the one-in-64 and
every-row-special classes, which the rule's third condition reads, and they are not a basis for any
claim until committed. The flip is therefore built to what they predict and is **not confirmed**.
It is the commit `Turn mathPortSin and mathPortCos on by default`, which drops cleanly (the docs
paragraph, the seven coverage rows, the census notes and the tests that read the defaults go with
it); the other commits stand without it.

**The dispatches that confirm it** (after 774b merges; none is made here), each on the EPYC 7763
and the EPYC 9V45 at 256 and, on the 9V45, 512 bits, and which form each times:

| dispatch | form of the port it times |
| --- | --- |
| `VarkaStackSweepBenchmark`, the two 256-bit files the rule reads the medians of | the blended port (`VarkaMathPort::sin` and `cos`), the form the default ships |
| `VarkaHaversineBenchmark` | the compiler's, under the options: the blended port at the defaults |
| `VarkaHyperbolicPortBenchmark -Dvarka.bench.functions=sin,cos -Dvarka.bench.blendedSinCos=true` | the blended port, the shipped form |
| the same without `blendedSinCos` | the shape-dispatched form (774b), the before and after pair |

So the rule's medians are the blended form's. 774b's dispatch is meant for the every-row-special
class, and the default here does not use it: `mathPortDispatch` is also `sinh`'s switch, and
turning it on would build `sinh`'s port, which 12.6 refused. If the runs favour the dispatched form
for `sin` and `cos`, that needs a per-function option or a compiler change, a decision for the
owner, not a part of this one.

What the part does:

* `mathPortSin` and `mathPortCos` default to true (their tags `noPortSin` and `noPortCos`). The
  compiler still keeps the call off an x86 JDK 25 whose probe agrees, and where the port would box
  or not fit the budgets (`portAllowed`).
* `VarkaHaversineBenchmark`'s control arms set the two flags off, so each arm's one difference is
  the one it names; no benchmark arm changes meaning.
* `sec` and `csc` fuse as `1 / cos` and `1 / sin` over the same ports, tested by
  `VarkaMathCompilerSuite.theDefaultsBuildTheSinAndCosPorts` (a finish and no call at the defaults,
  the call with the flag off). They were already fused as calls, so there is no new census entry
  and no new coverage row: the existing rows `sin(x)`, `cos(x)`, `sec(x)`, `csc(x)`,
  `sin(x) * 2.0D + cos(x2)`, `sin(i)` and `sin(x) < 0.5D` take a new form, `exact: Intel libm
  port emitted as IR`, and their port-arm claim is tested by `VarkaCoverageSuite`'s port-arm test,
  which now reads the finish of `sin` or `cos` as the Intel port mark (the fdlibm ports' mark, a bit
  reinterpretation, is not in them), gives the two functions their own gate, and covers the
  condition row through `compilePredicate`.
* Docs: `docs/sql-varka.md`'s math paragraph and the seven coverage rows (hand-edited with
  `coverage.json`; the regeneration decides); the census notes of `sin`, `cos`, `sec` and `csc`.
* Owed to CI's regeneration, not edited by hand: `emitted_bytes.json`, `width_audit.json`, and the
  128-bit lanes column of the seven coverage rows, which the emitted kernels decide.
* **Call sites.** 774a2 recorded that a port body carries 107 vector call sites against the
  budget of 93, so C1 refuses it. `VarkaEmitBudget.CALL_SITE_BUDGET`'s documentation says what the
  emitter does with a method over it: it splits a group only while the group holds more than
  `HEAVY_GROUP_OUTPUTS` outputs, never costs a kernel, and leaves a narrow group over the budget
  to C2 ("a method C2 compiles in seconds still beats the row fallback"). A single `sin` or `cos`
  is such a group, so the default costs a wait for C2 on a short query and nothing at steady state;
  the benchmark runs time steady state after the settle and do not see the wait. It is not
  compared with `asin` and `atan2`, which are on by default, and is not measured here.

Haversine's closing figure (row 782) takes its numbers from the committed runs, not from this
part; 774d hands it them after the runs and writes none of the post.

### Part 774e: the port below AVX-512

*20 December 2026, built* (branch `varka-774e`, on master `b020da0266c`). **The owner's decision of
20 December 2026: turn off the Intel `sin` and `cos` port on AVX2.**

Part 774d turned `mathPortSin` and `mathPortCos` on by the rule of `VARKA-357.md` 12.6, which
measured `sin` alone on the EPYC 7763 (AVX2, emit level 2), where the port won. The haversine
query, which mixes the port with an `atan2` call, then measured on master `b020da0266c`
(*measured on 20 December, files to follow*):

| Host | Width | Instruction set | Port arm, ns a row | Spark, ns a row | Port over Spark |
|---|---|---|---|---|---|
| EPYC 7763 | 256 | AVX2 | 117.6 | 90.4 | 0.8x (a loss) |
| Laptop, `-XX:UseAVX=2 -XX:MaxVectorSize=32` | 256 | AVX2 | 55.4 | 53.1 | 1.0x |
| Laptop | 256 | AVX-512 | 21.1 | 53.3 | 2.5x |
| EPYC 9V45 | 512 | AVX-512 | 25.3 | 55.8 | 2.2x |

The same laptop at the same 256 bits wins 2.5x with AVX-512 and ties on AVX2, so the loss comes
from the instruction set, not the width.

**The rule.** The `sin` and `cos` port, in its blended form and in its `mathPortDispatch` form
(so `sec` and `csc` too), is taken only where the emit level is unknown
(`VarkaEmitOptions.USE_AVX_UNKNOWN`, which includes Arm, where the probe declines anyway) or at
least `VarkaEmitOptions.AVX512_LEVEL`. The unknown level is also what a session keeps on an x86 host
whose feature list it could not read, which therefore keeps the port: the owner's rule, accepted. Below that, levels 0 to 2, the per-lane `Math.sin` or
`Math.cos` call stays, whatever `mathPortSin`, `mathPortCos` and `mathPortDispatch` say. The flags
keep their default `true`; AVX-512 hosts and Arm are unchanged. The gate is one predicate,
`VarkaMathCompiler.intelSinCosPays`, read in `flagged`.

**At the session's level.** On the laptop forced to `-XX:UseAVX=2 -XX:MaxVectorSize=32`, with the
benchmark's port arms set to `withUseAVX(2)` for the run (an edit not committed), the sin and cos
port read 70.2 and 57.0 ns a row in two JVMs against Spark's 53.5 and 53.2: 0.8 and 0.9 times
Spark's speed, so the loss holds at the level an AVX2 session resolves to, not only at the
unknown level the committed arms use.

**What moves.** The ports were the one builder of a `TableLookup` in a compiled kernel, so below
level 3 no kernel the compiler builds holds one. The matrix still keys level 0 apart from level 2
(`VarkaMatrixRuns.emissionKey`'s `NO_GATHER_USE_AVX` class is kept, and with it the matrix's
`useAVX=0` configuration): the emitter still reads the level for a `TableLookup`, and
`VarkaEmittedBytesSuite` emits the oracle's rows, compiled once at the defaults' unknown level
where the port is built, at each arm's level; the likely difference, not confirmed by a dump, is
that at 16 lanes level 0 reads the table a lane at a time where level 2 gathers. A first build of this part folded the class away and that suite failed
(20 December 2026, `useAVX=0 at 16 lanes`); keeping it changes no matrix file.
`VarkaTableLookup.gatherPays` keeps its AVX2 rule for a hand-built `TableLookup`.
`VarkaHaversineBenchmark`'s port arms keep the defaults' unknown level, so they measure the port
ungated and the AVX2 loss stays reproducible there (only a comment changes); `VarkaStackSweepBenchmark` and
`VarkaHyperbolicPortBenchmark` build the port's IR directly, bypass the compiler's gate and
measure the port's own cost, unchanged.

Tests: `VarkaMathCompilerSuite.sinAndCosKeepTheCallBelowAvx512` (levels 0, 1 and 2 keep the call,
level 3 and the unknown level take the port, the flag off keeps the call at every level, with and
without `mathPortDispatch`).

### Part 774e: the haversine runs on master

*21 December 2026.* `VarkaHaversineBenchmark` on master `f96bd8bb7d6`, after part 774e (#2298),
JDK 25, 512 passes over 8192 rows, best of the timed passes, in ns a row:

| Run | Width | Data | Spark | `stripCalls`, `atan2` the port | `stripCalls`, `atan2` the call | Intel `sin` and `cos` port (ungated) |
|---|---|---|---|---|---|---|
| EPYC 7763, `-774e` | 256 | world | 90.2 | 49.8 (1.81x) | 56.5 | 118.5 (0.76x) |
| EPYC 7763, `-774e` | 256 | nearby | 81.7 | 49.8 (1.64x) | 49.6 | 105.6 (0.77x) |
| EPYC 7763, `-774e-2` | 256 | world | 89.5 | 67.6 (1.32x) | 56.7 | 116.9 (0.77x) |
| EPYC 7763, `-774e-2` | 256 | nearby | 81.6 | 50.1 (1.63x) | 49.6 | 105.7 (0.77x) |
| EPYC 7763, `-128bit-774e` | 128 | world | 90.1 | - | 56.1 | - |
| EPYC 7763, `-128bit-774e` | 128 | nearby | 81.6 | - | 51.8 | 284.3 (0.29x) |
| Arm, `-774e` | 128 | world | 83.2 | 57.3 (1.45x) | 64.5 | - |
| Arm, `-774e` | 128 | nearby | 63.3 | 47.6 (1.33x) | 44.6 | - |

The files are `sql/catalyst/benchmarks/VarkaHaversineBenchmark-jdk25-runner-<run>-results.txt`
with their provenance. Every kernel arm answers Spark's bits on all 8192 rows of both data sets.

* The Intel port, which the benchmark's arms build ungated, still loses on the EPYC 7763 (0.76x
  to 0.77x at 256 bits): part 774e's gate keeps it off below AVX-512, and these runs confirm it.
* `-774e-2`'s world arm with the `atan2` port reads 283 ms best against 209 ms in `-774e`, with an
  average of 1329 ms: one unsteady run, not a change of code (the same commit, the nearby data
  steady at 50.1). The haversine post's 1.76x was measured before part 774e; `-774e` reads 1.81x.
* A second 128-bit run was dispatched and landed on other CPUs five times (an EPYC 9V74 last);
  one 128-bit run is recorded.

*27 December 2026, the wide shape still released, and the gather's index `add` now warmed on
every int species.* `VarkaKernelWarmupSuite`'s wide shape ended RELEASED in the option matrix now
and then, its last probe at 884,736 bytes each time. The gather's index vector is an int vector of
another species than the kernels', and its `add(offset)` goes through
`IntVector.lanewiseTemplate`. On some JVM starts C2 compiles that template guarding on one
receiver class, an index vector trips the guard (`speculate_class_check`, bci 131), and the
template keeps a decompile count; the wide kernel's compiles then read sums of 227 to 268 against
the cutoff of 201, keep virtual calls and box (`VARKA-389.md` 8.4a's mechanism). Three failing
starts of three logged showed the trap and four passing starts did not; the build before #2271
trapped in 0 of 320 starts and master then in 13 of 320. It needs no unwarmed kernel first: a
probe without one released in 1 of 52 starts at default options. The template warm-up now calls
`add(int)` on a zero vector of all four int species in every round (`indexVectors`).

This is not what `VARKA-373.md` section 9 rejected. There the whole warm-up was fed the 128-bit
species beside the preferred one, every operation at every shared site, under a 4-lane override,
and releases rose from 14-16 to 62 of 100. Here one operation, the one the gather already calls,
gets the four index species; `add` of a vector keeps the preferred class alone. The template it
reaches is still shared, so the difference is one of amount, which the runs below check at the
preferred species. The 4-lane override arm was not run again.

The wide shape's probe on a laptop, 4 CPUs, `-XX:UseAVX=2`, 120 s deadline: master released in
7 of 332 starts, the change in 0 of 213. `VarkaSparkFuzzSuite`'s warm arm, its first 100
compositions, preferred species, one run each, released of all verdicts:

| Run | Base | master | with the change |
|---|---|---|---|
| AVX-512, first | `460e31b8986` | 9 of 160 | 5 of 160 |
| AVX-512, second | `9e758402ad1` | 8 of 168 | 6 of 168 |
| AVX2 (`-XX:UseAVX=2`) | `9e758402ad1` | 21 of 168 | 18 of 168 |

The change releases no more than master in any pair; single runs this close show no gain either.
