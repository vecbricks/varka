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

**Gather.** The (clamped) index vector is spilled with `IntVector.intoArray` into one `int[]`
made in each body's prologue (twice the 64-bit lane count: the int vector of the kernel's width;
one array a body, not a lane group), then `DoubleVector.fromArray(species, table, 0, spill, 0)`.

**Per-lane loads.** The index vector is kept in a local and lane `k` of a zero vector gets
`table[index.lane(k)]` through `withLane`, unrolled over the baked lane count, so the kernel plan
refuses the form at an unbaked width as it does a per-lane math call.

**The choice.** The emit option `tableLookup` (`AUTO`, `GATHER`, `LANES`; default `AUTO`,
reason `MACHINE`, read only by this node). `AUTO` is `VarkaTableLookup.gatherPays`: the gather
at 4 lanes or more (256 bits) on a host with a hardware gather (`useAVX` unknown or at least 2),
the loads below and where the width is not baked. The rule is provisional: row 774 sets it from
the committed benchmark (6.1).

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
budget is declined. The registry suites (`git grep -l -E 'getPermittedSubclasses|a node type was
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
laptop) and are not on the runner: a gap the lead must close (16 December 2026: section 9 owes
the EPYC 9V45 at 512 bits for it).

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

## 9. Outcome

16 December 2026: part 772b is built on `varka-772b`. `VarkaTableLookupBenchmark` and its suite
check both forms bit for bit against the Java table read, and a dry run at 512 bits passed all
four sections (2, 3, 4 and 20 lookups a lane, a uniform and a clustered input each). No timing
is committed. Owed: the EPYC 7763 at 256 bits (the runner's default) and at 128 bits
(`-XX:MaxVectorSize=16`), and the EPYC 9V45 at 512 and 256 bits; their results files score
section 6.1 and set `gatherPays`, and row 774 waits on them.
