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
   (VARKA-263) footing, which `VARKA-772.md` 5 left to the owner; part 795b asks for it.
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

## 4. Files

| file | what |
|---|---|
| `sql/core/src/test/scala/org/apache/spark/sql/execution/VarkaMappingRepeatSuite.scala` | the probe (new) |
| `sql/varka/plans/m8/VARKA-795.md` | this plan (new) |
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
* **795b**: the lead's decision on the all-memory segment (section 2, point 2), then its build
  behind a `VarkaEmitOptions` switch with the sized segment kept as the reference variant, and
  `emitted_bytes.json` regenerated.
* **795c**: the blend: `-XX:CompileCommand=PrintInlining` and `PrintIntrinsics` on the failing
  configurations of run 50141307589, naming the kernels whose compile keeps the call, then
  whether `VarkaVectorTemplateWarmup` or the emitted shape makes C2 intrinsify it.
* **795d**: the three held tests onto master (`git show a9f396f45e6`, `429fb09c9a1`,
  `35dd8c6ca51`), and the row's **Done when**: three full matrices green and 50 runs at 256 and
  512 bits.

## 9. Outcome

795 built on `varka-795` (part 795a): the plan and the probe, written on 19 December 2026 with no
JVM. The measurement is owed: the dispatch of section 6, which the lead makes. Predictions 1 to 3
are unscored until its lines are read.
