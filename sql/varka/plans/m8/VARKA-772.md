# VARKA-772: a table-lookup node in the IR

## 1. Where this came from

Row 772 of `m8/PLAN.md`, filed from `VARKA-771.md` 1.1 and 3.3: every exact port of Intel's x86
libm (rows 773 `tanh` and `cbrt`, 774 `sin` and `cos`) reads constant tables at a per-lane
integer index, two (`tanh`), three (`cbrt`), four (`sin`, `cos`) and about twenty (`tan`) lookups
a lane, and Varka's IR has no table. This row builds the node and its benchmark. It ports no
function.

## 2. The admission check, done

What has to be true: the Vector API's indexed load must exist at each width and take an `int[]`
index map, and a table must fit the emitted class's budget.

* JDK 25 source (`X-Vector.java.template`, `fromArray(species, a, offset, int[] indexMap,
  mapOffset)`): the index map is an `int[]`, loaded back as an index vector of the index species
  of the same shape, added to `offset`, and every lane is bounds-checked
  (`VectorIntrinsics.checkIndex`), so a lane outside the array throws for dead lanes too. So the
  lowering spills the index vector to an `int[]`, and the index must be in range on every lane.
* A probe loop over a 1024-entry table at 128, 256 and 512 bits (scratch, not committed) ran on
  this host's JDK 25 at all three widths and the gather has no per-species failure; its timings
  are not quoted (a claim traces to a committed results file: section 6).
* `<clinit>` bytes: a nonzero entry costs `dup`, an index constant (1 to 3 bytes), `ldc2_w` (3)
  and `dastore`: at most 8 bytes, so 960 entries are at most 7680 bytes, under the 8000-byte
  `HUGE_METHOD_LIMIT`. The node refuses a table over 960 entries, and a class holding several
  tables is checked after the build against that limit (section 5).
* What the check would have rejected: a gather that required a vector index (the API has none in
  JDK 25), and a table of the sizes in `VARKA-771.md` 3.3 that did not fit (`tan`'s 704 does;
  `tan` plus `tanh` in one class, 1216 entries, does not and splits into two kernels).

## 3. The design

### 3.1 The node, the tables, the two lowerings

`TableLookup(VarkaVectorIR index, List<Long> table, int hash)`, a `DOUBLE`-lane node over an
`INT`-lane index. The table is the raw bits of its doubles, held in the node as `InRanges`'
bounds are, so equal tables are equal to the bit, a NaN payload and `-0.0` included, the shape key
separates kernels that differ in one entry, and a `long` read is the same table through
`ReinterpretLane`. It is rendered in full by `canonical`. A table is 1 to 960 entries.

**Placement.** One `private static final double[]` per distinct table, named `TABLE<n>`, filled
in the class initialiser that `emitRangeTables` already writes (one `<clinit>`, extended), where
`InRanges` keeps its bounds (`Analysis.lookupTables`).

**Bounds: impossible by construction, then clamped for dead lanes.** The constructor accepts an
index of two forms only: a `NarrowLane` to `INT` over a `BitOp` `AND` with a `WordConst` in
`[0, size)` (in range on every lane, no check emitted), or a `GuardedRange` of mode `FAIL` inside
`[0, size)` (a live lane outside declines the batch). The guard speaks for live lanes only and
both lowerings read every lane, so for the guarded form the lowering clamps the index into the
table (`max(0)`, `min(size-1)`) first. Any other index is refused when the node is built.

**Gather.** The (clamped) index vector is spilled with `IntVector.intoArray` into one `int[]`,
the thread's own (`VarkaScratch.lookupSpill`, made once a thread, 16 ints or the host's widest
int vector: a warmed batch allocates nothing, at the price of a `ThreadLocal.get` a body), then
`DoubleVector.fromArray(species, table, 0, spill, 0)`.

**Per-lane loads.** The index vector is kept in a local and lane `k` of a zero vector gets
`table[index.lane(k)]` through `withLane`, unrolled over the baked lane count, so the kernel plan
refuses the form at an unbaked width as it does a per-lane math call.

**The choice.** The emit option `tableLookup` (`AUTO`, `GATHER`, `LANES`; default `AUTO`,
reason `MACHINE`, read only by this node). `AUTO` is `VarkaTableLookup.gatherPays`: the gather
at 4 lanes or more (256 bits) on a host with a hardware gather (`useAVX` unknown or at least 2),
the loads below and where the width is not baked. The rule is measured (16 December 2026, section
9): it stands as built.

### 3.2 What is deliberately unchanged

No function is ported (rows 773, 774). No existing node, option default or emitted byte moves: a
kernel without a lookup emits what it did. A table of `long` is a `ReinterpretLane`; no `LONG`
lane table.

### 3.3 Registered op counts

Per lookup, gather form: one `lanewise` pair for a guarded index (none for the AND form), one
`intoArray`, one `fromArray`. Per-lane form: one `zero`, and per lane one `lane`, one
`withLane`. Printed with `dev/varka_emit.sh` once a compiler arm builds the node (rows 773, 774);
until then the emitter suites assert the call counts through the IR (5).

## 4. Files

| file | what |
|---|---|
| `varka/VarkaVectorIR.java` | the record, its switches |
| `varka/VarkaTableLookup.java` | the form rule |
| `varka/VarkaEmitOptions.java`, `VarkaEmitOption.java` | the option |
| `varka/Analysis.java`, `Slots.java`, `VarkaBodyEmitter.java`, `VarkaVectorWalk.java`, `VarkaLoopEmitter.java` | tables, locals, prologue, the lowerings, `<clinit>` |
| `varka/VarkaKernelPlan.java`, `VarkaRangeAnalysis.java`, `VarkaSameAnswer.java`, `VarkaChronoCompiler.java` | the node's rows in each switch |
| `sql/varka/matrix/option-classes.tsv` | the option's row (global: no compiler arm builds the node yet) |
| test tree: the registries (`VarkaReference`, `VarkaIrGrammar`, `VarkaSmtNodes`, ...), `VarkaTableLookupSuite` | tests (772a) |
| `VarkaTableLookupBenchmark` (+ its suite) and its results | the benchmark (772b) |

## 5. Tests, and what each is for

`VarkaTableLookupSuite` (JUnit): both forms and `AUTO` against the table read in Java, at index 0
and the last index, every lane count the host runs, a table with `-0.0` and NaN payloads; an
unbounded index and a guard wider than the table are refused; a live lane outside the guard
declines the batch; a dead lane outside it (a null row) does not throw; a planted wrong table is
caught by the same comparison (the test of the test); a class with tables over the method
budget is declined. `gatherSpillsIntoTheThreadsArray` reads the emitted class (ASM) of a
`GATHER` kernel at 2, 4 and 8 lanes, for an AND index, a guarded index and two lookups sharing one spill: no body makes an
`int[]` (`NEWARRAY` of `T_INT`), and every body that gathers (a `fromArray` over an `int[]` index
map) calls `VarkaScratch.lookupSpill`. Before the spill each such body began with
`newarray int`, so the test fails on that emitter.

The runtime test moved to row 795 (owner's decision, 18 December 2026) and is kept at commit
`a9f396f45e6`: `VarkaTableLookupAllocationSuite`, test
`warmedGatherAllocatesLessThanItsSpill`. It held a warmed gathering kernel to less than the
spill's former size, 2 x (16 + 8 x lanes) bytes a batch (96 at four double lanes, 160 at eight),
driving rounds of 22,000 batches until a round of 2,000 read under the bound, for up to 30
seconds. It failed in option matrix run 50188058375 under `mathPortSinh=true`, and under
`useAVX=2` with MAGIC and `useAVX=3`: 160 B a batch, the excess two `NativeMemorySegmentImpl`
objects from `VarkaVectorSupport.ofAddress` (row 795's hazard), which no total-bytes bound
separates from the spill's 96 B. What follows is what that test found.

The 80 B is not the lookup's. Found locally with `-XX:ActiveProcessorCount=4` (the laptop reads
512-bit vectors too, and failed one run in two to four): a JFR `jdk.ObjectAllocationSample` of a
failing run names `NativeMemorySegmentImpl` allocated from `VarkaVectorSupport.setValid`
(`asSlice`) and `ofAddress` (`reinterpret`), both called from `prepareOutputValidity`, which
every kernel's `run` calls; nothing from the gather. They are two segment objects a batch
(2 x 40 B), which C2 removes by escape analysis only if it inlines every call between their
making and their last use. `-XX:CompileCommand=PrintInlining` shows `asSlice` and, in a body's
prologue, `ofAddress` as "failed to inline: low call site frequency" or "too big": the object is
made in the JDK's private `AbstractMemorySegmentImpl.reinterpretInternal` (61 bytes) or
`asSliceNoCheck`, which C2 inlines only where the caller's call-site profile is hot, and the
caller was compiled at tier 2, which keeps none, when C2 queued the body. With
`-XX:CompileCommand=inline,jdk.internal.foreign.AbstractMemorySegmentImpl::reinterpretInternal`
20 of 20 runs at 256 bits read zero. This is master's behaviour for every kernel, not a
property of the gather, and it is row 795's ("A warmed kernel allocates nothing a batch, whatever
C2 inlines"). So the moved test's bound was the spill's size, which 80 B of segments a batch passed at some
widths and 160 B did not; row 795 owns a bound of zero.
Two changes written for it do not ship with this part and are row 795's to take up or drop: the
plan's fill step writing `setValid`'s bytes through one static all-memory segment, and the
emitted bodies mapping their segments with `MemorySegment.ofAddress(...).reinterpret(...)`
themselves, which removed the 512-bit failures measured (0 of 50 against 5 of 50) and none of
the 256-bit ones.
The registry suites (`git grep -l -E 'getPermittedSubclasses|a node type was
added' sql/catalyst/src/test`) and the push check's R1 name the record.

## 6. The measurement

`VarkaTableLookupBenchmark`: a kernel of 2, 3, 4 and 20 lookups a lane, each form forced by the
option, at the width the JVM runs (one dispatch each for 128, 256 and 512 bits, set by
`-XX:MaxVectorSize`), over a seeded uniform and a clustered input class. A width the host cannot
run is not emulated: the dispatch for it needs a host that has it. The kernel of 20 lookups has
32-entry tables, since twenty tables of the sizes below (2400 entries) pass the 8000-byte
`<clinit>` budget the emitter declines at (the first dry run hit it at 17471 bytes), and they sit
in L1, where `tan`'s larger tables may not; the kernels of 2 to 4 lookups have tables of 64 to 256
entries. Lookups are summed pairwise, because a chain of 20 passes `MAX_CHAIN_DEPTH` 16. The EPYC
7763 has AVX2, so its rows are 128 and 256 bits; the 512-bit rows need an AVX-512 host (the
laptop) and are not on the runner: a gap closed on 16 December 2026 by
the EPYC 9V45 at 512 bits (section 9).

### 6.1 Predictions, registered before the run

1. At 128 bits (2 lanes) the per-lane loads beat the gather for 2 to 4 lookups: the spill and
   reload do not repay two lanes. The rule keeps loads there.
2. At 256 bits the gather wins from 3 lookups a lane up, and at 20 lookups by the most.
3. At 512 bits the gather wins at every count.

## 7. Risks

1. A shape-key collision on a table: the table is rendered whole (section 3.1).
2. `<clinit>` over the budget: the node refuses a table over 960 entries; a class of several is
   tested (5).
3. A dead lane's index throwing: the clamp; the null-row test (5).

## 8. Sequencing

Two parts, because the node, the option, the registries and the tests are 918 counted lines
and the benchmark would pass the 1000 cap (`dev/varka_msg_check.py size`).

* **772a** (built on `varka-772`): the plan, the node, the option, the two lowerings, the
  registries and `VarkaTableLookupSuite`. Row 772 stays **Started**: its Done-when needs 772b.
* **772b** (built on `varka-772b`; the benchmark, its suite and a dry run, no timings):
  `VarkaTableLookupBenchmark` and its small-scale suite (2, 3, 4 and 20 lookups a lane, each
  form, 128/256/512 bits), then the committed EPYC results, section 6's predictions scored
  and `gatherPays` set from them (section 9). Waits on 772a.
* **772c** (built on `varka-772-spill`; #2230): the spill is the thread's own array, and
  `VarkaTableLookupSuite` asserts from the emitted bytes that no body allocates an `int[]`. A
  runtime allocation test, and zero bytes a batch whatever C2 inlines, are row 795's (section 5).

## 9. Outcome

16 December 2026: part 772b is built on `varka-772b` (#2208), and its four EPYC runs are
committed: the 7763 at 256 bits (run 49672023166) and 128 bits (49672028443), the 9V45 at 512
bits (49672035708) and 256 bits (49738986781; the first dispatch, 49672042313, and two more
landed on other CPUs). Files: `VarkaTableLookupBenchmark-jdk25-runner-epyc7763-results.txt`,
`-runner-epyc7763-128bit-`, `-runner-epyc9v45-` (512 bits), `-runner-epyc9v45-256bit-`, each
with its provenance. Every row's check (both forms equal the Java table read bit for bit)
passed.

Rate, millions of rows a second, GATHER against LANES (the per-lane loads), the uniform input
(the clustered input agrees within 0.07 on the ratio but for the one cell below):

| host, width | 2 lookups | 3 lookups | 4 lookups | 20 lookups |
|---|---|---|---|---|
| 7763, 128 bits | 20.0 / 481.0 (0.04) | 13.5 / 379.9 (0.04) | 10.2 / 303.2 (0.03) | 1.9 / 56.7 (0.03) |
| 7763, 256 bits | 608.5 / 445.5 (1.37) | 414.1 / 293.3 (1.41) | 315.7 / 220.5 (1.43) | 66.8 / 44.0 (1.52) |
| 9V45, 256 bits | 1130.1 / 1019.2 (1.11) | 766.0 / 680.8 (1.13) | 624.5 / 505.8 (1.23) | 123.8 / 98.5 (1.26) |
| 9V45, 512 bits | 1140.4 / 862.0 (1.32) | 830.2 / 573.1 (1.45) | 584.5 / 408.7 (1.43) | 138.6 / 84.2 (1.65); clustered 70.2 / 84.1 (0.83) |

Predictions of 6.1:

1. **Met, far past it.** At 128 bits the loads beat the gather at 2, 3 and 4 lookups, and at 20, by
   24 to 30 times: the gather at two lanes costs 50 to 520 ns a row where the loads cost 2 to 18
   (not the spill: the 256-bit gather on the same host costs 1.6 ns; the 128-bit gather allocates
   3.9 to 39 MB a pass against the loads' 608 B, so it runs boxed, off C2's intrinsic, a cause not
   diagnosed here). A forced gather at 128 bits is a trap, not a small loss; `AUTO` keeps the loads
   there.
2. **Met.** At 256 bits the gather wins from 3 lookups up on both hosts (7763 1.41 to 1.52, 9V45
   1.13 to 1.26) and by the most at 20 (1.52, 1.26). It also wins at 2 (1.37, 1.11), which the
   prediction did not claim. The 9V45's ratios at 2 and 3 lookups are under 1.3, so they are one
   reading each; the direction agrees across both inputs and the two hosts.
3. **Missed in one cell.** At 512 bits the gather wins by best time at 2, 3 and 4 lookups (1.32 to
   1.45, both inputs; the averages are closer, 4 against 6, 5 against 8 and 11 against 11 ms, and
   the gather's stdev is 2 to 3) and at 20 on the uniform input (1.65), but loses at 20 on the
   clustered input (70.2 against 84.1, 0.83): the gather's rows there are bimodal (best 30 ms and
   average 61 on the uniform rows, best 60 on the clustered), so it is one cell of an unstable
   reading, not a finding about the gather. It is not re-run: the rule below does not turn on it,
   and no port has 20 lookups at 512 bits.

What the numbers decide: `gatherPays` stays as built (`useAVX` unknown or at least 2, and four lanes
or more). The 7763's AVX2 gather, which the rule's comment feared, pays at 256 bits by 1.37 to 1.52,
so on these two AMD parts the rule needs no vendor term; Intel and Arm (where `useAVX` is unknown,
so `AUTO` gathers) are not measured, and the tables are L1-resident, so a table that misses the
cache is not measured either. At 128 bits the loads' win is not close. The 512-bit rows are by best
time and the weakest reading (above), the 256-bit ones are firm. No code changes. Row 774: section
3.2 of `m8/VARKA-774.md` has its answer, a four-lookup gather pays at 256 bits (7763 1.43, 9V45
1.23) and, by best time, at 512 bits (9V45 1.43), and must not be forced at 128. Whether `tan`'s 20
lookups pay is for 774's own part to measure, on its real tables.

17 December 2026: part 772c ships the spill only: `VarkaScratch.lookupSpill()` replaces the
`int[]` each body made, and `VarkaTableLookupSuite` asserts from the emitted bytes that no body allocates an `int[]`
(section 5). The 80 B a batch left on some hosts is the kernels' segment objects, found
by JFR, and is row 795's. Row 772 stays **Done**.
