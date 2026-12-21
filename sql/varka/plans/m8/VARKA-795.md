# VARKA-795: a warmed kernel allocates nothing a batch

*Written 19 December 2026 for part 795a, on master `658729b7ed2`. No JVM was started for this
part (the owner's rule of 17 December): the facts below come from reading the tree and the
plans, and what only a JVM settles is section 6's run.*

## 1. Where this came from

Row 795 of `m8/PLAN.md`, filed on 18 December 2026 by the owner's words of 17 and 18 December
from the split of #2230 (row 772) and #2233 (part 761c). Two hazards outside Varka's emitted
code put objects on the heap of a warmed kernel and vary from run to run with what C2 inlines:
every kernel maps `MemorySegment`s per batch and C2 sometimes keeps the JDK-internal
`reinterpretInternal` as a call (about 80 B a batch, `VARKA-772.md` 5), and C2 sometimes keeps
`DoubleVector.blend` as a call so each blend boxes a `double[]` (10 to 16 B a row, option matrix
run 50141307589 under `isa=arm`, `useAVX=2` with MAGIC and `splitDriver=false`). Three tests
that assert zero bytes wait for this row: #2230's `VarkaTableLookupAllocationSuite` hard-zero
form (commit `a9f396f45e6`), #2233's `warmedPortsAllocateNothing` (`VarkaMathPortSuite`,
`429fb09c9a1`) and row 774's `VarkaSinCosPortSuite.allocatesNothing` (`35dd8c6ca51`,
`62164e0a475`). None of the three is on master.

## 2. The admission check, done

The row's first step: *read whether each prologue site's address and size repeat across
batches; if they do, a segment cached per site keeps the bounds check.* Done by reading, on
master `658729b7ed2`.

**The sites.** `VarkaBodyEmitter` writes six `VarkaVectorSupport.ofAddress` calls
(`grep -c 'SUPPORT, "ofAddress", OF_ADDRESS'` prints 6): the scratch (`emitScratch`), a bitmap
mapped to its last whole word (`loadWholeWords`), an input's validity (`emitInputState`), a
narrowed input or output (`loadNarrowedSegment`), a decimal (`loadDecimalSegment`) and the
generic `loadSegment`. They run in the prologue of the driver and of each loop and epilogue
body. The engine's `VarkaVectorSupport` maps more of its own (`prepareOutputValidity`,
`zeroBitOutputData`, the validity reads), which is where #2230's `setValid` segments came from.

**Where an address comes from.** Each site reads one element of the runner's `long[]`s
(`srcData`, `srcValidity`, `dstData`, `dstValidity`) or the scratch address:

* An output's two addresses are `getDataBuffer().memoryAddress()` and
  `getValidityBuffer().memoryAddress()` of a vector that `VarkaEvaluatorBase.runKernel` makes
  with `allocate.allocate(...)` *for every output of every batch* (line 603 to 609), and hands
  downstream as an owned column. Whether two batches' addresses are equal is the allocator's
  reuse of freed memory, and a consumer that holds batches (a collect, a sort, a join's build
  side) gets distinct ones by construction.
* An input's addresses are the producer's Arrow vectors' (`VarkaKernelRunner.fill`), a fresh
  vector a batch from a reader that allocates one, the same one where a reader reuses its
  vectors. A derived input's buffer and the scratch are the runner's own and grow only when a
  batch is longer than any before.
* A size is a function of the batch length (`dataBytes`, `validityBytes`, `length * stride`), so
  it repeats while the length does: every full batch, not the last of a partition.

**What the check found.** Every test that holds the zero (`VarkaAtan2DispatchSuite.
allocatedPerRow`, and the three held ones) calls `kernel.run` over one set of arena buffers, so
every site's address and size repeat on every batch there. A segment cached per site would turn
all three tests green and say nothing of a query, where the output sites do not repeat unless
the allocator hands the same block back. A miss is worse than today's allocation: a cached
segment is stored in a field and so cannot be scalar-replaced, so it is 40 B a miss at every
site, where an uncached segment is free whenever C2 inlines `reinterpretInternal`. So:

1. A per-site cache is an optimisation of the sites that repeat and never a guarantee, and a
   query's allocation is not the tests'. It cannot be the row's whole answer.
2. The guarantee that holds whatever C2 inlines is the all-memory segment: one static
   `MemorySegment.NULL.reinterpret(Long.MAX_VALUE)` read at `address + offset`, which makes no
   object a batch. It gives up the sized segment's bounds check and so the memory sanitizer's
   (VARKA-263) footing, which `VARKA-772.md` 5 left to the owner; part 795b2 asks for it.
3. The production sampler allows 4096 B and one byte a row a batch
   (`VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES`), so 80 B a batch never warns a user. The
   hazard is the tests' zero, and the row's choice is between a guarantee and a tolerance the
   three tests state.

What the check would have rejected: the cache as the whole fix, which passes in the tests and
costs a query. Not yet read: whether the pooled allocator hands the same block back to a
consumer that releases each batch as it advances (the probe below measures it), and which
kernels' compiles keep `blend` as a call (part 795c, a runner measurement).

## 3. The design

### 3.1 Part 795a: the probe, and nothing else

`VarkaMappingRepeatSuite` (sql/core, ScalaTest) drives a Varka projection over 400 prebuilt
Arrow batches of 1024 rows, as a consumer does (read a batch, ask for the next, which releases
it), and reads each output's data and validity addresses and the length. It prints one line,
`VARKA-795 output sites: batches=... kernelBatches=... rows=... dataAddressRepeats=...
validityAddressRepeats=... sizeRepeats=...`, which the run's `run.log` carries. It changes no
main code, so the emitted bytes and the generated files do not move. Its two tests: the
counter's logic on four hand-made runs, and the query (every batch's length, the batch
count and the kernel having served most batches are asserted; the addresses are reported and
not asserted, since a malloc that reuses a block is neither right nor wrong).

The input sites are not measured: the suite builds all its inputs at once, so their addresses
are distinct by construction and say nothing of a reader. Section 2 reads them from the code.

### 3.2 What is deliberately unchanged

The emitter, `VarkaVectorSupport`, the kernels and every generated file (part 795b owns the
mapping, 795c the blend, 795d the three tests). `VarkaAllocationSampler`'s allowance stays.

### 3.3 Registered op counts

None: the emitter is untouched, so `emitted_bytes.json` must not move.

### 3.4 Parts 795b1 and 795b2: the all-memory segment in production

*Written 20 December 2026 on master `21aa7e06759`, with no JVM.* **The owner's decision, by the
owner's answer 15(a) of 20 December 2026:** (1) bodies read and write through one static all-memory
segment, `MemorySegment.NULL.reinterpret(Long.MAX_VALUE)`, at `address + offset`, so no segment
object is made a batch; (2) the sized segments stay under the memory sanitizer (VARKA-263), so a
sanitizer run keeps its bounds check; (3) a per-site output segment cache, as an optimisation
behind (1), held per thread or per kernel instance and never in the shared kernel class's state.
Three later answers of 20 December 2026 changed it: **21(a)** splits the work in two pull
requests; **22(a)** drops (3), the per-site cache, because the all-memory form holds no segment
object to cache (3.5); **23(a)** takes (2) back, as below.

**Split, by 21(a).** The work changes about thirty access sites in four emitter files, `Slots`,
the engine's validity helpers, the option plumbing and its hand-kept lists: over a pull request's
1000 counted lines. So **795b1** (branch `varka-795b1`, from master) is the plan and the engine's
address forms with their test, which no emitted body yet calls, only
`prepareOutputValidity` and `zeroBitOutputData`; **795b2** is the emitter, the option and
the suites, built on 795b1. Branch `varka-795b` holds both, 795b1's commits first.

**Merge hold.** 795b2 merges only after its benchmark pair, the segment `fill` against the memset
of `zeroAddr` and `setValidAddr` (risk (d); the third reading, 3.6, has not run on a benchmark yet), shows no slowdown: the lead's condition, which
the owner accepted. **795b1 holds too, by the owner's answer 27(a) of 20 December 2026:** its
helpers are called already, so it merges only after the benchmark of 3.6 shows no slowdown.

**The switch.** A boolean emit option `allMemorySegment` (`Reason.REFERENCE`, drawn in general,
tag `sizedSegments` when false; the default is `true`). Both values
are emitted by one code path: *the sized form is the reference variant and its bytes are the
emitter's today's, byte for byte.* The form a body takes is `allMemory(analysis)` =
`options.allMemorySegment() && options.misdescribeDataBytes() == 0`, read at emit time. **By the
owner's answer 23(a) the sanitizer does not choose the form**, because the option matrix runs
every test JVM with `-Dvarka.sanitizeMemory=true` (`dev/varka_matrix.sh`): keyed to the sanitizer,
the all-memory form would run in no matrix configuration, and `VarkaEmittedBytesSuite` in the
matrix would hash the sized form against the committed all-memory bytes. **The cost:** in the
default configuration an all-memory body's reads are not bounds-checked under the sanitizer;
writes that overrun are still caught by the canaries past each buffer Varka allocates, and the
engine helpers keep their `checkMapped`/`ofAddress` checks. The matrix runs `allMemorySegment=false`
as one of its configurations (the option is drawn in general, so `VarkaMatrixRuns.configurations`
lists it, and `emissionKey` leaves it distinct from the defaults), so the sized form is read under
the sanitizer there. The planted `misdescribeDataBytes` fault keeps the sized form, since its
fault is a wrong size of that segment.

**What changes in an all-memory body.**

* Each segment local (`srcSeg`, `srcValSeg`, `dstSeg`, `dstValSeg`, `scratchSeg`) holds the
  buffer's address as a `long`, two slots wide, where today it holds a `MemorySegment`. Mapping
  is `param[index]` stored, with no `ofAddress`. The no-null path's `aconst_null` is `0L`.
* An access that was `aload seg; <offset>; get/into/from` is
  `getstatic AllMemory.SEGMENT; lload base; <offset>; ladd; get/into/from`. One funnel in
  `VarkaBodyEmitter` (`pushSegment`, `addBase`) is every site's way in, so the sized form is the
  same calls with `aload` and no `ladd`.
* A validity helper that derives its byte offset from a row takes the base address, not a
  segment: the engine gains a sibling of each, named with the suffix `Addr` (`validityBitsAt16Addr`,
  `orPartialValidityBitsAtAddr`, `putValidityWordAddr`, ...), with a `long` first where the
  original has a `MemorySegment`; the emitter calls the sibling by `VarkaBodyEmitter.bitmapName`
  and the descriptor of the original with its first parameter changed to `long`
  (`bitmapForm`). A suffix and not an overload, so that `VarkaVectorSupportWidthTest`'s lookup of
  a helper by name still finds one method. `byteAt`, `shortAt`, `putByteAt` and `putShortAt` take
  a segment and an offset already, and get the static segment and an absolute offset.
* A helper that sized a segment (`zero`, `setValid`, `copyColumnValidity`, `and`/`or` column
  validity and their `Into` forms) gets an address form over the static segment
  (`MemorySegment.copy`, or a memset for the zero and the fill: the third reading, 3.6): no `asSlice`, no `ofAddress`, no
  `fill`, none of which is free of an object or of the whole of memory. `zeroAddr` takes the byte count the
  emitter pushes (the whole-word or the nominal size, as the segment it replaces was mapped at).
  The table driver's `prepareOutputValidity` and `zeroBitOutputData` run in both forms, so they
  are rewritten onto the address forms for both, each mapping they make checked by the
  sanitizer's `checkMapped` as `ofAddress` checked it; the sized column helpers stay for the
  sized bodies.
* `misdescribeDataBytes` (a planted wrong segment size) keeps the sized form, since its fault is
  caught by the segment's bounds: `VarkaBodyEmitter.allMemory` reads it beside the option.
* Not built here: `TruncLevelLeaf`, `WeekdayLeaf`, `SelectionVectorOps` and `VarkaKernelWarmup`
  map their own segments through `VarkaSegments.map`; a kernel that calls one still makes that
  segment a batch. `allMemorySegment` is not in `C2_OPTIONS`: its reference value must not run
  the allocation tests (`C2Code`) the default holds to zero.

**Files.** `VarkaVectorSupport.java` (engine; `AllMemory` holder, overloads), `VarkaBodyEmitter`,
`VarkaVectorWalk`, `VarkaStripEmitter`, `VarkaChronoLowering`, `Slots`, `VarkaDescriptors`,
`VarkaEmitOptions`, `VarkaEmitOption`, `sql/varka/matrix/option-classes.tsv`, the test readers of
the emitted stream that key on `ofAddress` (`VarkaUnreadLocalsTrim`, `VarkaEmitDump`,
`VarkaEmitterTestSupport`), `VarkaEmitOptionSuite`, a new engine test of the address forms
(`VarkaVectorSupportAddressFormTest`), and this plan.

**Tests.** The address forms equal the segment forms on every length 0 to 200 and every lane width
(the engine test); the option's two values emit and answer alike (the fuzzer draws it; the matrix
runs `allMemorySegment=false`); a planted mapping fault keeps a body
sized (`VarkaMemorySanitizerEndToEndSuite` runs unchanged and must pass).

**The price tables.** `VarkaEmitCostSuite`'s committed tables are read off emitted classes, so
they move with the bytes: the lead runs `VARKA_COST_REGEN=true build/sbt 'catalyst/testOnly
*VarkaEmitCostSuite'` and `dev/varka_regen_generated.sh --all`, and the plan says what moved.

**Registered op counts.** At the default an unpinned body drops one `invokestatic ofAddress` and
adds one `getstatic` per access, so each kernel's op count falls by the mapping calls it had and
its emitted bytes grow by about 3 B per access (`getstatic` 3, `lload` 2 against `aload` 1 or 2,
`ladd` 1, less the call's 3). `emitted_bytes.json` moves for every row; it is regenerated by the
lead (`dev/varka_regen_generated.sh --all`). The sized arm is the old bytes and is pinned.

**What the owner's choice gives up.** A sized segment raised `IndexOutOfBoundsException` on an
emitter or mapping bug, which the kernel's fallback turned into a row-engine answer; the all-memory
segment has no bound, so the same bug reads or writes memory, and only the sanitizer (off in
production) restores the check. This is the loss `VARKA-772.md` 5 left to the owner and answer
15(a) accepts. The table driver (`prepareOutputValidity`, `zeroBitOutputData`) writes by address in
both values of the option, so `allMemorySegment=false` is the reference form of the *bodies*, with
the sanitizer's check on its mappings.

**Coverage.** Every lane, sanitized or not, emits the all-memory form at the defaults and the
sized form under `allMemorySegment=false`; `VarkaAllMemorySegmentSuite` pins both forms.
`VarkaUnreadLocalsTrim` counts reference stores only, so the VARKA-239
census no longer sees an unread buffer local in the all-memory form (a `long`); the sized form's
assertions are unchanged. `zeroAddr` and `setValidAddr` memset where the segment forms
were `fill` (the third reading, 3.6): the benchmark of 3.6 prices them (risk (d)).

**Risks.** (a) No JVM: a verifier clash (a long local read as a reference at a merge) shows in the
Build as a `VerifyError` in every kernel; the `0L` for `aconst_null` and the two-slot width are the
two places. (b) A test that expects a segment bounds error with the sanitizer off now reads
memory: it must pin `allMemorySegment=false` or run sanitized; none is weakened. (c) A kernel's
slot numbers move under the new default (two-wide locals), which `emitted_bytes.json` records.
(d) C2 folds a constant segment's checks, so the loop's cost should not rise: benchmark on CI
(`skills/benchmarking.md`) before the cache is built.

**Size.** 795b1 counts about 810 lines, 795b2 about 500.

### 3.5 The per-site cache: dropped

Dropped by the owner's answer 22(a) of 20 December 2026. After 795b2 an output site's `address`
and `size` are `long`s in the body and the body keeps no segment object, so the cache would have
nothing to hold in the all-memory form; it could only cache the sized segment of the reference
variant, which no production run takes.

### 3.6 The benchmark for the merge hold

*By the owner's answer 27(a) of 20 December 2026.* #2292 (795b1) rewrites
`VarkaVectorSupport.prepareOutputValidity` and `zeroBitOutputData` for every kernel, from segment
`zero`, `setValid` and `fill` calls to address forms, so a small benchmark of the
helpers decides the hold of 3.4, for 795b1 and 795b2 alike: each merges only if the benchmark shows
no slowdown against master.

**The class.** `VarkaOutputValidityBenchmark` (catalyst test tree, `VarkaBenchmarkBase`). It calls
the engine's two public helpers with the plan strings `VarkaBodyEmitter.outputPlan` bakes, over
four outputs and four source bitmaps, so it uses only what master has and the one class runs on
master and on the branch unchanged. Each source column has one null in every eight rows, so no
column short-circuits to a fill or a zero. Its sections, and the arm each drives:

| section | arm |
|---|---|
| all-valid fill | `PLAN_FILL`, `setValid` |
| zeroed validity | `PLAN_ZERO`, `zero` at the nominal bytes |
| zeroed validity by words | `PLAN_ZERO_WORDS`, `zero` at the whole words |
| one column's validity copied | `PLAN_COPY`, `copyColumnValidity` |
| two columns' validity and-ed, or-ed | `PLAN_AND`, `PLAN_OR` of two: the column helpers |
| four columns' validity and-ed, or-ed | the same, then two `Into` calls each |
| `zeroBitOutputData`, BOOLEAN outputs | the boolean data bitmaps' zero |

Each section runs at a full batch (4096 rows), at a batch cut short (4061 rows, a bitmap that is
no whole number of words) and at a cache-resident count (sixteen batches less the same, 8 KB a
bitmap). It times the helpers alone, so a kernel's batch dilutes a
change in them: the benchmark reads the helpers' own cost, which is the sensitive reading.

**The runs.** Four dispatches of `benchmark.yml` on vecbricks/varka, each with `class`
`VarkaOutputValidityBenchmark`, `jdk` 25 and `expected-cpu` "AMD EPYC 7763", so all three are on
that CPU:

1. 256 bits on the branch: `pr` is #2292 (795b1, which holds the helpers' new code);
2. 128 bits on the branch: the same with `extra-java-options` `-XX:MaxVectorSize=16`;
3. the baseline, 256 and 128 bits: the class alone on `origin/master` (the class
   file of the branch's head put on a branch from master), as a pull request of its own, and the two dispatches of 1
   and 2 with its number. A pair run does not serve: master lacks the class, and a pair takes no
   `extra-java-options`.

**The rule.** No section is slower than master by more than the run's noise, 10%, at either
width, by the sections' Rate in `dev/varka_bench_diff.py` between the baseline's results file and
the branch's. A section past it holds the merge of 795b1 and of 795b2, and is rerun once before
it is read as a regression. This is the owner's answer 27(a) of 20 December 2026.

**The first reading failed (20 December 2026).** The 256-bit run of 795b1's first head
(999b308e3a4) is run 50568965423, master's baseline is run 50568949120. Branch rate over master
rate: `zeroBitOutputData` 0.04 to 0.10; all-valid fill 0.13 to 0.31; `PLAN_ZERO` 0.31 to 0.56;
`PLAN_ZERO_WORDS` 0.29 to 0.47; copy, and, or and the `Into` forms 1.01 to 1.29. Only the bulk
set and zero forms lost: `zeroAddr` and `setValidAddr` stored one `long` a time where master's
`fill` is a bulk set (`setMemory0`). `zeroBitOutputData` lost most though it calls the same
`zeroAddr`; its body adds only a `charAt` loop and a no-op `checkMapped`, so the likely causes
are `zeroAddr`'s `long`-indexed loop and a 1 ms, mostly warm-up run: the rerun says.

**The fix.** `zeroAddr` and `setValidAddr` copy, 8 KB a time (first head; the second reading below moves the pages to native memory), from a static heap page of zeros
or of 0xFF with the static `MemorySegment.copy`, which allocates nothing (no `asSlice`, no
`reinterpret`) and ends in `copyMemory0`, as the copy forms that read 1.01 to 1.29 do. The tail
byte and byte count are as before; the rule above applies to the rerun.

**The second reading (20 December 2026).** Run on an EPYC 7763 (branch head 9e831d1008f against
master's baseline; rates, plus is faster), every section was faster: zeroed validity +16 to
+210%, by words +19 to +71%, copy, and, or +3 to +23%, `zeroBitOutputData` +31 to +77%. The
all-valid fill (`PLAN_FILL`, `setValidAddr`) was not: -5%, -20%, -18% at 256 bits and -9%, -20%,
-30% at 128 bits (4096, 4061, 65501 rows a call), past the 10% of the rule. Likely cause, from
JDK 25: master's fill is `asSlice(...).fill`, which ends in `UNSAFE.setMemory` and C2's
`inline_unsafe_setMemory` (`library_call.cpp`), a write-only stub call with a narrow memory
effect when the destination is a raw address; ours copies from an 8 KB heap array, and
`inline_unsafe_copyMemory` gives a copy a narrow effect only if neither side `has_wide_mem`: a
heap source whose base C2 cannot type as a primitive array counts as wide, so the call is a
barrier on all memory, and the copy also reads what a fill does not. The zero form still won
as master's `zero` pays more than that. **The change:** the two pages are native memory from
`Arena.global()` and `fillFromPage` copies native to native through `AllMemory.SEGMENT`, as
`copyValidityAddr` does (+3 to +23%); both bases are then null. `zeroAddr` takes the same pages
(a narrower memory effect cannot cost it). Still no per-call object. This is from reading, not
a run: the hold benchmark is the test, and if the fill is still past 10% the next form is
`Platform.setMemory` (the bulk set itself) behind a decision on its use. 795b1 built on
`varka-795b1`.

**The third reading (21 December 2026).** The native pages did not fix it. Rates, plus is faster,
at head 703663d8fb4 on an EPYC 7763: `PLAN_FILL` at 128 bits +4.1% (4096 rows a call), -16.2%
(4061), -18.0% (65501); at 256 bits +4.6%, -21.0%, -22.1%. Master's fill is `asSlice(...).fill`,
which ends in `Unsafe.setMemory`, so a copy that reads a page is the extra work. **The change:**
the owner chose a memset, byte 0 for `zeroAddr` and 0xFF for `setValidAddr`, and the pages,
`fillFromPage`, `BULK_PAGE_BYTES` and the `Arena` import are gone. The memset is Arrow's
`MemoryUtil.setMemory(long, long, byte)`, not Spark's `Platform.setMemory`: both call
`Unsafe.setMemory(address, size, value)`, but the engine is a standalone module whose one
dependency is Arrow and `Platform` is in `spark-unsafe`, so using it would add a dependency to
the engine's pom. The owner says if `Platform` is wanted anyway. The tail byte is unchanged
(`setValidAddr` writes the low `rows % 8` bits of the byte after the whole bytes, and nothing
past them). From reading, not a run: the hold benchmark decides. 795b1 built on `varka-795b1`.

## 4. Files

| file | what |
|---|---|
| `sql/core/src/test/scala/org/apache/spark/sql/execution/VarkaMappingRepeatSuite.scala` | the probe (new) |
| `sql/varka/plans/m8/VARKA-795.md` | this plan (new) |
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaOutputValidityBenchmark.java` | the merge hold's benchmark (3.6; new) |
| `sql/varka/engine/src/main/java/org/apache/spark/sql/varka/vector/VarkaVectorSupport.java` | the address forms (795b1) |
| `sql/varka/engine/src/test/java/org/apache/spark/sql/varka/vector/VarkaVectorSupportAddressFormTest.java` | their test (new) |
| `sql/varka/plans/m8/PLAN.md` | row 795's state and a line for part 795a |

## 5. Tests, and what each is for

* `a site that keeps its address and size reads as repeating, one that moves does not`: the
  counter on runs of equal, moving, alternating and single values; a counter that compared the
  wrong neighbours or counted the first batch would fail it.
* `the output sites of a multi-batch query, counted as a consumer reads it`: the probe. It fails
  if the kernel serves under half the batches (a warm-up that never ends) or if a batch is
  not 1024 rows; a non-Arrow output is skipped and a non-fixed-width Arrow one throws.

Both run at the host's width. The probe builds its factory directly, with the session's emit
defaults and no SQL conf, as the suite beside it does, so the matrix's platforms reach it only as
the JVM flags they set (`isa=...` is a platform: the defaults under fixed instruction-set flags):
the four lines differ by host JVM, which is what the allocator's reuse and the hazard depend on,
and not by emitted form.

## 6. The measurement

One dispatch of `varka-option-matrix.yml` on the pull request's head, for the probe's suite
only (scope `changed`), at the configurations `defaults`, `isa=avx2`, `isa=w128` and `isa=arm`
(`dev/varka_matrix.sh --list` prints the names; the workflow's `configs` input takes them). The
result is the line `VARKA-795 output sites:` in each unit's `run.log` under
`varka-option-matrix-<bin>`; part 795b copies the four lines into section 9, and a results
file is owed for any number with a decimal.

### 6.1 Predictions, registered before the run

1. The output data address repeats on at least 90% of the kernel batches at every platform:
   the allocator is pooled and the probe releases each batch before the next is made.
2. The validity address repeats as often as the data address, since both come from one
   allocation each batch and are freed together.
3. The data buffer's capacity repeats on every pair (`sizeRepeats` equals `kernelBatches` minus
   one), since every batch has one length.

The rule these decide: if 1 and 2 hold, a per-site cache is worth building for the *outputs*
of a pipelined consumer, as an optimisation behind the all-memory segment; if they fail, the
cache is dropped and 795b is the all-memory segment alone. Either way the guarantee needs
the owner's word on the bounds check (section 2, point 2).

## 7. Risks

1. The probe is written without a compile (no JVM this part): a Scala or import error shows in
   the Build, not here. The check is the Build's compile of `sql/core` tests.
2. `VarkaOwnedArrowColumnVector` may hand a batch whose vector the cast to
   `BaseFixedWidthVector` refuses (a decimal or a bit output); the probe's project is a date
   add, whose output is a `DateDayVector`.
3. A pooled allocator can make prediction 1 true on the runner and false for a real consumer;
   section 2 already says the probe speaks for a pipelined consumer only.

## 8. Sequencing

* **795a** (this part, branch `varka-795`, from master): the plan and the probe. Size about 280
  counted lines. Builder: Sonnet-class. Done when the Build compiles it and the dispatch above
  prints the four lines.
* **795b1** (branch `varka-795b1`, from master; builder Sonnet-class): the engine's address forms
  and their test (3.4, the owner's answer 21(a)). No emitted body calls them yet, so no generated file
  moves; the engine's two output helpers do, so it merges only after 3.6's benchmark.
* **795b2** (branch `varka-795b`, 795b1's commits first): the all-memory segment behind the
  `allMemorySegment` option, the sized segment as the reference value (the owner's answers 15(a)
  and 23(a)), `emitted_bytes.json` regenerated. It merges after 795b1 and after its benchmark pair
  shows no slowdown (3.4, "Merge hold"). The per-site cache is dropped (3.5).
* **795c**: the blend: `-XX:CompileCommand=PrintInlining` and `PrintIntrinsics` on the failing
  configurations of run 50141307589, naming the kernels whose compile keeps the call, then
  whether `VarkaVectorTemplateWarmup` or the emitted shape makes C2 intrinsify it.
* **795d**: the three held tests onto master (`git show a9f396f45e6`, `429fb09c9a1`,
  `35dd8c6ca51`), and the row's **Done when**: three full matrices green and 50 runs at 256 and
  512 bits.

## 9. Outcome

795 built on `varka-795` (part 795a): the plan and the probe, written on 19 December 2026 with no
JVM. 795a's measurement is option matrix run 50537621983 on vecbricks/varka (PR #2281, merged),
which printed, identically in all 25 configurations:
`VARKA-795 output sites: batches=400 kernelBatches=400 rows=1024 dataAddressRepeats=399
validityAddressRepeats=399 sizeRepeats=399`.

Predictions (section 6.1), scored on 20 December 2026: **1 holds** (the data address repeats on
399 of 399 pairs of kernel batches, 100%, over the 90% bar); **2 holds** (the validity address
repeats as often, 399); **3 holds** (`sizeRepeats` 399 is `kernelBatches` minus one). By 6.1's rule
a per-site cache is worth building as an optimisation behind the all-memory segment.

795b1 built on `varka-795b1` and 795b2 on `varka-795b` (20 December 2026, with no JVM), by the
owner's answers 15(a), 21(a) and 23(a) of 20 December 2026: the all-memory segment in production,
the sized one the option's reference value and not chosen by the sanitizer; the per-site cache is
dropped by 22(a) (3.4, 3.5).
