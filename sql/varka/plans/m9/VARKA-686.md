# VARKA-686: The table form of a zone conversion

*Planned on 26 November 2026. This plan stands alone: a builder needs this file and the
repository's `AGENTS.md` files, nothing else. The code facts below were checked on master
`176db41f369`. Part a's sections were read again on 29 December 2026, on master `7851da5fbac`
and on the branches of rows 657, 685, 688 and 690 that had not merged (5.1, "Read again"). The
sheets of parts b and c, and what they rest on in 4.1 and 4.3 to 4.9, were written again that day
against the top of that stack, `varka-690f-plus-days`; 5.2 and 5.3 say what changed and why.*

## 1. What this row is

Row 686 of `sql/varka/plans/m9/PLAN.md`: "The table form of a zone conversion". Its text: the
lowering with a packed bucket of 16 bytes and a clamped index, `zone_bucket.smt2`, and the form
as the ladder's last. Done when ten years of instants in no order decline no batch, a null
row's storage outside the table reads no memory outside it, and the packed table is measured
against three gathers.

It builds the form `TABLE` of the emit option `zoneForm`, for `ToLocal` (an instant to the
local time), and `TABLE_SCALAR`, the same table read with no gather. A batch whose range
holds more changes of offset than 8 steps cover takes `TABLE`.

What it gives the rows after it: to rows 690 and 693, the bucket's constants, the packing
and the kernel's read of a table (4.9); to row 691 (the forms measured), the form in
kernels, the benchmark class, and the form `TABLE_SCALAR`, which that row puts on the ladder for a
host with no gather if it wins (4.7).

Merged before it starts: rows 682 and 683 (`ToLocal`, the batch arguments, the lowering,
the runner's fill), row 657 with row 678 (the first zoned kernels, the production zone data),
and for parts b and c the stack of rows 685, 688 and 690 (5.2). Row 684's sweep is not built, and no
part waits for it. Part a adds one method to row 678's class, `toLocalTable` (4.5).

The goals it serves (`m9/PLAN.md` 1.1), each with the item of 1.2 that it moves:

- G2, item 2: "over ten years of instants in no order in a daylight-saving zone the kernels
  of the fields, of the casts and of the sum with an interval decline no batch". This row moves
  the fields and `CAST(ts AS DATE)`, which read `ToLocal`. The casts to `TIMESTAMP` and the sum
  read `ToInstant`: for them the item waits on row 693 (4.9, risk 7). "The every-zone sweep
  passes in CI": the sweep gains both table forms.
- G7, item 10 and G1, item 1: not moved. A year holds 2 changes and takes `STEPS_2`, and no
  entry fuses or stops fusing. The row serves G7 only through row 691.

## 2. What an agent must know

**The idea.** A `TIMESTAMP` is a count of microseconds since the epoch in UTC, a long, called
an instant here. The local time is the instant plus the zone's offset at that instant. Row
682's forms add one offset and then one difference for each change inside the batch's
range: `ONE` (no change), `STEPS_2`, `STEPS_8`. Ten years of instants in no order span 20
changes in `America/Los_Angeles` (`sql/varka/spikes/zone-offset/results/facts.txt`), more
than 8 steps cover, so every such batch declines to Spark's row path. The table form has one
cost at any number of changes. It cuts the time from 1900 to 2100 into buckets of 2^39
microseconds, about 6.4 days. The closest two changes of one zone are 601200 s apart
(`facts.txt`), more than a bucket, so a bucket holds at most one change. A bucket stores
that change and the offsets before and after it. The kernel computes each row's bucket,
reads it, compares the instant with the change and adds one of the two offsets.

**Terms.** A *change* is an instant at which a zone's offset changes; an *offset* is local
time less UTC, whole seconds within 18 hours (`java.time.ZoneOffset`). A *batch argument* is
an entry of the kernel's `long[] longArgs` that the runner writes, after the literals; a
*program* is the run of them that one zone node reads, its first index and its count. A
*form* is the value of the emit option `zoneForm`: one form serves every zone node of a
kernel and is part of its shape key. The *ladder* is row 685's rule: each batch runs the
least form that covers the range of every program. A *bucket* is 2^39 microseconds of the
time line, and its 16 bytes in the table. A *gather* is a vector load whose lanes come from
places of one array, by an index a lane. A *decline* sends a batch to Spark's row path and
counts the reason; a *refusal* builds no kernel and records why. *Two, four, eight lanes*
are 64-bit vectors of 128, of 256 (the EPYC 7763 runners, AVX2) and of 512 bits (the laptop).

**The names this row reads.** From `VARKA-657.md` section 3 and the plans `VARKA-682.md` and
`VARKA-684.md`, as they stood on 26 November; 5.2 and 5.3 have the names as the stack has them.

| name | from | meaning |
| :--- | :--- | :--- |
| `VarkaVectorIR.ToLocal(instant, zone)` under `sealed interface Zoned` | 682 | the node; `zone` indexes `CompiledVarkaProjection.zones()` |
| `VarkaEmitOptions.ZoneForm { ONE, STEPS_2, STEPS_8 }` with `steps()`, the option `zoneForm`, `withZoneForm` | 682 | the form; row 685 adds `LADDER` |
| `VarkaBatchArgs.Program(node, first, count)`, `layout(outputs, numLiterals, options)`, `count(node, form)`, `neutral(program, args)`, `MAX_OFFSET_MICROS` | 682 | the layout; the first program starts at index `numLiterals` of `longArgs` |
| `VarkaZoneLowering.emitToLocal`, `laneCalls(form)` | 682 | the lowering and its count of lane calls |
| `VarkaBodyEmitter.emitBatchArgs`, `Slots.batchArgLocal`, `Slots.zoneTmp` | 682 | each argument loaded once into a long local; the vector local of a node |
| `VarkaZoneData` (`changes`, `toLocalArgs`), `VarkaZoneData.Provider`, `VarkaJavaTimeZoneData` | 682 | the zone data, and its reference over `java.time` in test scope |
| `VarkaKernelRunner.fill`, `STATUS_BATCH_ARGS`, the metric `batch-args`; `VarkaKernelPlan.Kind.ZONE_OPERAND` | 682 | the fill before each call, and its decline; the refusal of a zone node over a computed value |
| `VarkaZoneKernels` (`Kernel`, `Filler`, `Spec`, `sweep`, `production`), `VarkaZoneSweepSuite`, `VarkaZonePlantedFaultSuite`, `VarkaZoneFaults`; `VarkaTimestampZoneSuite`, `VarkaBatchArgRunnerSuite` | 684; 657, 682 | the sweep's harness and suites; the Spark-level suite, and the runner's suite |
| `VarkaKernelPlan.twoLaneMasksFallBack`, `VarkaHostIsa.host()` and its `Reading` (`arch`, `features`) | master | whether this x86 JVM has two 64-bit lanes or fewer; the JVM's own feature list |
| `VarkaZoneLadder` (`RUNGS`, `emitted`, `widest`), `VarkaZoneArgsPropertySuite` | 685, 684 | the ladder's forms in order and its last rung on a host; the property suite of the fill |

**The names this row adds.**

| name | where | meaning |
| :--- | :--- | :--- |
| `ZoneForm.TABLE`, `ZoneForm.TABLE_SCALAR` | `VarkaEmitOptions` | the form with gathers, and the form with scalar loads of each lane, for a host with no gather (4.7); `steps()` throws for both, so no reader takes one for `ONE` (4.4) |
| `VarkaZoneTable` | catalyst main, `codegen/varka` | the bucket's constants, the packing, the scalar lookup, `covers` (4.2) |
| `VarkaZoneData.toLocalTable(long[] args, int first)` | catalyst main | writes a zone's table; false when the zone has none |
| `VarkaZoneLowering.emitToLocalTable`, `emitToLocalTableScalar` | catalyst main | the gathers (4.3); the scalar form (4.7) |
| `VarkaBatchRanges.insideTable()`, `VarkaZoneLadder.table(...)`, `VarkaBatchArgs.readsLocalLine(outputs)` | sql/core; catalyst main | whether a batch is inside the table; whether a ladder has one; whether a kernel reads a local time (5.2, 5.3) |
| `VarkaZoneTable.gatherFallsBack(VarkaHostIsa.Reading)` | catalyst main | the host's flag: C2 compiles no gather of longs there (4.7) |
| `zone_bucket.smt2`, `VarkaProofFiles.zoneBucket()` | `sql/varka/proofs/`, catalyst tests | the proof (4.10) |
| `VarkaZoneTableSuite`, `VarkaZoneTableLanesSuite` | catalyst tests, Java, JUnit 5 | the table's data and the kernel; the kernel at lane overrides, in a JVM of its own (section 6) |
| `VarkaZoneTableBenchmark` | catalyst tests, Java | the measurement (section 7) |
| the census cells `long.gather`, `int.MIN`, `long.gather_then_int`, `long.int_then_gather` | `VarkaOperatorCensusCatalog` | whether C2 compiles the gather, and whether it makes an int gather box (4.1) |

**What the probe measured** (`sql/varka/spikes/zone-offset/results/forms.txt`: the laptop,
`America/Los_Angeles`, batches of 4096 instants in no order, nanoseconds a row by the best
round). A table of three arrays read by three gathers: 0.783 and 0.781 at eight lanes, 0.949
and 0.882 at four, 38.864 and 39.334 at two, over a year and over ten. Steps written out for
2 and for 8 changes: 0.086 and 0.289 at eight lanes, 0.148 and 0.755 at four, 13.020 and
62.542 at two. `java.time`'s offset: 10.293, 10.285 and 10.956.

**What the second probe measured** (`sql/varka/spikes/zone-offset/results/tables.txt` and
`tables-2.txt`, two runs; they land with pull request #1769 and may not be on master when
this plan merges). The same laptop, zone and batches; each number is the lesser of the two
runs, over ten years, at eight and at four lanes. 4.1 has the forms that hold a gather, and
4.7 the two-lane numbers. Every time is the laptop's Zen 5 core, and its four lanes are
`-XX:UseAVX=2`. The EPYC 7763 runners are not measured.

## 3. The admission check

Each fact was checked on `176db41f369` in `/home/max/proj/varka-657-plan-w`; the command
after it prints what its comment says. `V` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`, `E` is
`sql/core/src/main/java/org/apache/spark/sql/execution`, `T` is `V`'s twin under
`src/test/java` and `TS` under `src/test/scala`, and `J` is
`/home/max/proj/openjdk-build/jdk25/src/jdk.incubator.vector/share/classes/jdk/incubator/vector`.

1. **A kernel takes addresses and two argument arrays, and nothing else:**
   `VarkaFusedKernel.run(srcData, srcValidity, srcNullCount, dstData, dstValidity, int[]
   scalarArgs, long[] longArgs, length)`. Its comment gives the reason the descriptor does not
   grow: a wider one "would change the descriptor and the loads of every 32-bit kernel already
   emitted". A long-lane kernel never reads `scalarArgs`: "callers may pass an empty array".
   `scratchBytesPerRow()` is the pattern for what a kernel needs a row: a default method
   that answers 0, read by the runner, the warm-up and the reproduction. The runner keeps
   `scalarArgs` in a public final field.
2. **JDK 25's Vector API gathers from an array only.** `LongVector.fromArray(species, long[]
   a, int offset, int[] indexMap, int mapOffset)` is the gather. `fromMemorySegment` has two
   forms, plain and masked, and neither takes an index map.
3. **The gather takes its indices from an `int[]`, in a second int species, and checks
   them.** It loads the index map as `IntVector.species(vsp.indexShape())`, the int species
   with as many lanes as the long species has: half the long species' bits. Then
   `VectorIntrinsics.checkIndex(vix, a.length)`, two compares, an OR of masks and `anyTrue`,
   throws `IndexOutOfBoundsException` for an index outside the array. The check is on unless
   the JVM runs with `-Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0`.
4. **The emitter has no gather and no indexed load today.** Every column is read by
   `fromMemorySegment`; its only array loads are the constant tables of `VarkaMaskFromWord`.
   `VarkaGatherProbe`, in test scope, says "the emitter has no gather", with fact 2 as the
   reason.
5. **A long value becomes int lanes by one emitter method, into the int species of the same
   width.** `VarkaVectorWalk.emitShapeConversion(cb, Lane.LONG, Lane.INT, analysis)` emits
   `convertShape(L2I, <int species>, 0)`: the values land in the low half of the int lanes and
   the upper half is zero. The species comes from `emitConstantSpecies`, which is private. A
   second `IntVector` species in the JVM "makes the shared templates inline bimorphically"
   (`VarkaBodyEmitter.emitNarrowStore`'s comment).
6. **So the gather brings a second int species into the JVM, inside the JDK** (facts 3 and
   5), and the record says that can box. `sql/varka/skills/vector-api-and-width.md`: "an
   index-map gather boxes under either order at both widths". That is live on JDK 25:
   `VarkaAssemblySuite`'s self-test "the same gather boxes once a second species has been
   through the templates" asserts it at HEAD, and `VarkaAssemblyProbe.gatherLookup`'s comment
   says which shapes show it: "a bare add stays clean in a polluted JVM", an int index-map
   gather boxes. The operator census of JDK 25 on the laptop
   (`sql/varka/operator_census.json`) has no cell for a gather and none for an int `MIN`.
   Its cells `long.LSHR`, `long.ASHR` and `long.L2I` read `I` at 512, 256 and 128 bits;
   `long.GT`, a compare to a mask, reads `I` at 512 and 256 and `F` at 128.
7. **At two 64-bit lanes on x86 no mask compiles, of any element type.**
   `VarkaKernelPlan.twoLaneMasksFallBack` is true on x86 with two long lanes or fewer; its
   comment cites `match_rule_supported_vector` in `x86.ad`, which refuses the mask nodes at
   `vlen == 2`. The gather's own index check (fact 3) is a mask of two int lanes there, and a
   compare of the lookup is a mask of two long lanes. In `results/forms.txt` the probe's table
   ran at 38.864 and 39.334 ns a row there, slower than `java.time`'s 10.956.
8. **One lowering reads and replaces a lane at a time today:**
   `VarkaConversionLowering.emitScalarLanes`, with `VarkaDescriptors.LONG_LANE`; it needs a
   baked lane count. Emitted code calls a static method of a catalyst class
   (`VarkaScratch.forRows`), and the executor can read its own host: `VarkaHostIsa.host()`.
9. **A kernel's long arguments are copied in one place:** `VarkaKernelWarmup`'s job clones
   `longArgs` when a warm-up starts. A reproduction file holds the long list as text.
10. **The memory sanitizer sees mappings of native memory, not arrays:** "every mapping made
    on that thread". An index into a Java array is checked by the JVM instead (fact 3).
11. **The probe's table and its facts.** `ZoneForms.table` shifts `v.sub(BASE)` by `BUCKET`,
    converts with `L2I`, stores with `intoArray` and gathers three arrays, with no clamp.
    `facts.txt`: "11482 buckets, 89 KB at 8 bytes a bucket, 269 KB as ZoneForms' three
    arrays"; "closest two changes of one zone: 601200 s apart".
12. **Proof files.** A renderer of `VarkaProofFiles` writes a header, `rendered(logic)` and
    one `check(out, what, expect, body)` a check; `VarkaProofFilesSuite` rewrites a file
    under `VARKA_PROOFS_REGEN=true`; `dev/varka_prove.sh` pins Z3 5.1.0 and cvc5 1.4.1 and
    inserts `java.smt2`, which has `jlong.sub`, `jlong.ushr`, `jlong.shl`, `jlong.shr`,
    `jint.shl`, `l2i` and `jlong.and.low`.
13. **On AArch64 C2 has a gather only with SVE.** In JDK 25's `aarch64_vector.ad`,
    `Matcher::match_rule_supported_vector` returns false for `Op_LoadVectorGather` when
    `UseSVE == 0`, and `vm_version_aarch64.cpp` takes `sve` out of the feature list, which
    `VarkaHostIsa.Reading.features` holds; `hasFeature` reads one name of it. The fleet's
    Arm runner has SVE: the skills file records "Neoverse N2, ASIMD with SVE2", and that
    "the runner's JDK enables it".

**Fact 4 is out of date since row 772.** `VarkaVectorWalk.emitTableLookup` spills an int vector
into the thread's own `int[]`, `VarkaScratch.lookupSpill()`, and gathers doubles by it. Measured
there, the gather beats a load a lane from 256 bits up and loses at 128. And fact 1's `scalarArgs`
is read by a kernel of two lanes, for its int literals.

The commands, by fact (`H` is `/home/max/proj/openjdk-build/jdk25/src/hotspot/cpu/aarch64`):

    grep -c 'a long-lane kernel never reads it' $V/VarkaFusedKernel.java; grep -c 'default int scratchBytesPerRow() {' $V/VarkaFusedKernel.java; grep -c 'public final int\[\] scalarArgs;' $E/varka/VarkaKernelRunner.java   # 1: 1, 1 and 1
    grep -c 'LongVector fromMemorySegment(VectorSpecies<Long> species,' $J/LongVector.java; grep -A4 'LongVector fromMemorySegment(VectorSpecies<Long> species,' $J/LongVector.java | grep -c indexMap   # 2: 2 and 0
    grep -c 'IntVector.IntSpecies isp = IntVector.species(vsp.indexShape());' $J/LongVector.java; grep -c 'vix = VectorIntrinsics.checkIndex(vix, a.length);' $J/LongVector.java; grep -c 'VECTOR_ACCESS_OOB_CHECK", 2' $J/VectorIntrinsics.java   # 3: 4, 4 and 1
    grep -rl 'indexMap\|loadWithMap' $V/.. $E/varka $E/Varka*.java | wc -l                    # 4: 0
    grep -c 'private static void emitConstantSpecies(CodeBuilder cb, Lane lane, Analysis analysis)' $V/VarkaVectorWalk.java   # 5: 1
    grep -ci 'gather' $T/VarkaOperatorCensusCatalog.java; grep -c '"bin.int"' $T/VarkaOperatorCensusCatalog.java   # 6: 0 and 0
    grep -c 'index-map gather boxes' sql/varka/skills/vector-api-and-width.md; grep -c 'the same gather boxes once a second species' $TS/VarkaAssemblySuite.scala; grep -c 'a bare add stays clean in' $T/VarkaAssemblyProbe.java   # 6: 1, 1 and 1
    grep -c 'return host.x86() && preferredLongLanes <= 2;' $V/VarkaKernelPlan.java; grep -c 'table, three gathers' sql/varka/spikes/zone-offset/results/forms.txt   # 7: 1 and 6
    grep -c 'private static void emitScalarLanes(CodeBuilder cb, int v, Analysis analysis)' $V/VarkaConversionLowering.java; grep -c 'static final MethodTypeDesc LONG_LANE =' $V/VarkaDescriptors.java; grep -c '"forRows"' $V/VarkaLoopEmitter.java; grep -c 'public static Reading host()' $V/VarkaHostIsa.java   # 8: 1, 1, 1 and 1
    grep -A2 'case Op_LoadVectorGather:' $H/aarch64_vector.ad | grep -c 'UseSVE == 0'; grep -A2 'if (UseSVE < 1)' $H/vm_version_aarch64.cpp | grep -c 'CPU_SVE;'; grep -c 'Neoverse N2, ASIMD with SVE2' sql/varka/skills/vector-api-and-width.md   # 13: 1, 1 and 1
    grep -c 'this.longArgs = longArgs.clone();' $V/VarkaKernelWarmup.java; grep -c 'every mapping made on that thread' $V/VarkaMemorySanitizer.java   # 9 and 10: 1 and 1
    grep -c '11482 buckets' sql/varka/spikes/zone-offset/results/facts.txt; grep -c 'static void check(StringBuilder' $T/VarkaProofFiles.java   # 11 and 12: 1 and 1

**The proof sketch was run.** The 16 checks of 4.10 ran on 26 November 2026 under the pinned
Z3 5.1.0 and cvc5 1.4.1 with the logic `ALL`: each answered as 4.10 expects, each solver in
under a second for the file. Under `QF_NIA` cvc5 gave no answer after two minutes.

**What could not be checked.**

- No name of rows 682, 684, 657 or 685 is on master (`git grep -w -c
  'ToLocal\|VarkaBatchArgs\|VarkaZoneData' -- sql/catalyst/src sql/core/src` prints nothing).
  Row 685's names `VarkaZoneLadder`, `RUNGS`, `emitted` and `widest` are from its plan.
- Whether C2 compiles the gather with no allocation beside an int kernel (fact 6): part a's
  first step reads it, and stops the row if not. Whether it compiles `lane` and `withLane`
  of a long vector so at two lanes (4.7): part e's test reads it.
- Every time of section 7; the gather's cost on the EPYC 7763 and on the Arm runner; row
  678's data as built.

## 4. The design

### 4.1 Where the table lives: inside `longArgs`, after the batch arguments

The table of one zone node is its program: a run of `longArgs`. Under `TABLE` the count of a
`ToLocal` program is `VarkaZoneTable.LONGS`, 22964 longs, 183712 bytes. The kernel gathers
from `longArgs` itself, with the program's first index as the gather's `offset`.

| where | what it would take | verdict |
| :--- | :--- | :--- |
| inside `longArgs`, as the node's program | no new parameter; the layout of row 682 numbers it; the shape key does not change, since it holds `numLiterals` and the options | chosen |
| an array of its own, a new parameter of `run` | a new descriptor for every kernel, the interface's four `run` forms, every caller and every suite that calls a kernel (fact 1) | rejected |
| native memory, its address a batch argument | the Vector API has no gather from a segment (fact 2), so each lane would be read by a scalar load | rejected for this form; see 4.7 |

The runner owns `longArgs`, and a runner is one task's. A table is written once, when the
runner is built: it does not depend on the batch, and no task reads another's. The warm-up
clones the array when it starts (fact 9): 183712 bytes more for the life of one warm-up
job. A reproduction file holds the table as text, under half a megabyte.

**The indices** go through an `int[]` (fact 3): the thread's own, `VarkaScratch.lookupSpill()`,
which holds one int vector of any width. A body takes it once into a local, writes the indices of
one lane group and gathers by them at once, twice, and then the next. Two zone nodes of a body, and
a table look-up of row 772 beside them, share it, since each has gathered before the next one
writes. So no kernel needs an array from its runner, and an operand is computed once, where it is
read. That is the form of a computed operand; a plain column has an index map since part f (5.6).

**What the second probe measured** (section 2; ns a row over ten
years at eight and at four lanes):

| form | ns a row | verdict |
| :--- | :--- | :--- |
| the indices of the whole batch, in a pass before the gathers | 0.621, 0.829 | for a plain column: the owner's choice of 26 November and again of 30 December; part f builds it (5.6) |
| the indices beside each gather, in a scratch of one lane group | 0.673, 0.871 | built in part b; from part f on, for a computed operand |
| the same, in a new array each call | 0.675, 0.866 | no faster than the scratch, and it allocates per batch |
| the indices of 16 lane groups first; of 4 | 0.639, 0.846; 0.664, 0.942 | slower than the whole batch |
| the store of the next group's indices issued one group ahead, two arrays | 0.820, 1.136 | a measured loss at both widths |
| three arrays, three gathers | 0.773, 0.882 | slower at eight lanes, and 1.001 against 0.704 over the whole table |

At batches of 64 rows the whole-batch form costs 0.913 and 1.102 against 0.970 and 1.152
beside the gather, and at 10000 rows 0.624 and 0.786 against 0.675 and 0.868
(`tables-64.txt`, `tables-10000.txt`, one run each).

**The second int species** (fact 6) is the row's first risk. Part a's first step adds four
cells to the operator census and reads them. The row goes on only if the gather reads `I`
with no allocation, and an int index-map gather compiled after it does too, at 256 bits:
the shape that boxes whenever its templates are polluted (fact 6). If not, stop:
the lead decides between `TABLE_SCALAR` (4.7) at every width and leaving the gathers out.

### 4.2 The bucket and its constants: `VarkaZoneTable`

A new final class `V/VarkaZoneTable.java`, with no state:

    public static final int SHIFT = 39;                       // a bucket is 2^39 microseconds
    public static final long ORIGIN = -2_208_988_800_000_000L;   // 1900-01-01T00:00:00Z
    public static final long LIMIT = 4_102_444_800_000_000L;     // 2100-01-01T00:00:00Z
    public static final int BUCKETS = 11_482;
    public static final int LONGS = 2 * BUCKETS;              // 22964
    public static final int UNIT_SHIFT = 6;                   // an offset unit is 64 microseconds
    public static final int UNITS_A_SECOND = 15_625;          // 1_000_000 >> UNIT_SHIFT
    public static boolean covers(long least, long greatest)   // ORIGIN <= least, greatest < LIMIT
    public static int index(long instant)                     // the clamped bucket, 0 to BUCKETS - 1
    public static long word(int beforeSeconds, int afterSeconds)
    public static long offsetMicros(long word, boolean after)
    public static long toLocal(long[] args, int first, long instant)   // the scalar lookup
    public static boolean pack(long[] at, int[] offsetSeconds, long[] args, int first)
    public static final String NO_STEPS_REASON                // see 4.4; part b adds it
    public static boolean gatherFallsBack(VarkaHostIsa.Reading host)   // see 4.7; part c adds it

- **The buckets.** `BUCKETS` is the probe's count, `((LIMIT - ORIGIN) >>> SHIFT) + 2`, where
  the shift gives 11480. A live instant, from `ORIGIN` to `LIMIT - 1`, has a bucket from 0 to
  11480. Bucket 11481 is spare: no live instant reads it, and a clamped index may land on it.
- **A bucket is two longs.** With `b` the bucket and `first` the program's first index, word
  0, `args[first + 2 * b]`, is `at`: the instant of the bucket's change, or `Long.MAX_VALUE`
  where the bucket holds none. Word 1, `args[first + 2 * b + 1]`, holds the offset before the
  change in its high 32 bits and the offset after it in its low 32 bits, each a signed int in
  units of 64 microseconds. A bucket with no change holds the offset in force in both halves.
- **Why units of 64 microseconds.** Two offsets in microseconds, 38 bits each, do not fit
  one long, and a multiply of 64-bit lanes is no single instruction below AVX-512. An offset
  is whole seconds, and a second is 15625 times 64 microseconds: so an offset is seconds
  times 15625, at most 1012500000 in size, an int, and a shift by 6 gives microseconds.
- `word(before, after)` is `((long) (before * UNITS_A_SECOND) << 32) | ((after *
  UNITS_A_SECOND) & 0xFFFFFFFFL)`; it throws `IllegalArgumentException` for a second count
  outside plus and minus 64800. `offsetMicros(word, after)` is `((after ? word : word >>> 32)
  << 32) >> 26`: the chosen half at the top, then a shift that extends its sign.
- `index(instant)` is `Math.min((int) ((instant - ORIGIN) >>> SHIFT), BUCKETS - 1)`. The
  subtraction wraps near an end of a long; the logical shift then gives 0 to 2^25 - 1 for
  every long, so the cast keeps it and the `min` brings it into the table (4.10).
- `toLocal(args, first, x)` is `x + offsetMicros(args[first + 2 * b + 1], x >= args[first + 2
  * b])` with `b = index(x)`: the definition the kernel, the tests and the benchmark share.
- `pack(at, offsetSeconds, args, first)` writes the `LONGS` longs. `at` holds the zone's
  changes inside `[ORIGIN, LIMIT)` in microseconds, ascending; `offsetSeconds` has one entry
  more, the offset before the first change, then the offset after each. It returns false, and
  the zone then has no table, when two changes fall in one bucket. It throws
  `IllegalArgumentException` for lengths that do not match and for a change outside the
  range or out of order. It runs once a runner or once a zone, never per batch.

### 4.3 The lowering

`VarkaZoneLowering.emitToLocalTable` is the arm of `emitToLocal` in every body. With `v` the
operand's vector, `LS` the long species and `IS` the int species of the same width (fact 5), `args`
the kernel's `longArgs`, `first` the program's first index, a constant of the emitted class, and
`spill` the body's local of `VarkaScratch.lookupSpill()`:

| # | Vector API call | gives |
| ---: | :--- | :--- |
| 1 | `v.sub(ORIGIN)` | `t`, wrapping |
| 2 | `t.lanewise(LSHR, 39L)` | `u`, from 0 to 2^25 - 1 |
| 3 | `u.convertShape(L2I, IS, 0)` | the same as ints, in the low half of `IS` |
| 4 | `.min(BUCKETS - 1)` | the clamped bucket |
| 5 | `.lanewise(LSHL, 1)` | twice the bucket: the index of word 0 inside the program |
| 6 | `.intoArray(spill, 0)` | the lane group's indices |
| 7 | `LongVector.fromArray(LS, args, first + 1, spill, 0)` | `w`, word 1 of each lane's bucket |
| 8 | `w.lanewise(LSHR, 32L)` | `h`: the offset before, in the low half |
| 9 | `LongVector.fromArray(LS, args, first, spill, 0)` | `at`, word 0 |
| 10 | `v.compare(GE, at)` | the mask of lanes at or after their change |
| 11 | `h.blend(w, mask)` | the chosen half in the low 32 bits |
| 12 | `.lanewise(LSHL, 32L)` | the half at the top |
| 13 | `.lanewise(ASHR, 26L)` | the offset in microseconds |
| 14 | `.add(v)` | the local time |

So `laneCalls` of a `ToLocal` under `TABLE` is 14, and no call is on `VectorMask`.

The body keeps `v` in the node's `zoneTmp` (`dup`, `astore`) and uses descriptors the
emitter has: `Lane.LONG.lanewiseVI` for the `sub` and `Lane.INT.lanewiseVI` for the `min`;
`Lane.LONG.integral().lanewiseBinaryI()` and the int lane's for the shifts;
`VarkaVectorWalk.emitShapeConversion(cb, Lane.LONG, Lane.INT, analysis)` for call 3;
`Lane.LONG.compareVV`, `Lane.LONG.blend` and `Lane.LONG.lanewiseVV` for calls 10, 11 and 14.
One descriptor is new, the static `LongVector.fromArray(VectorSpecies, long[], int, int[], int)`,
whose species is `emitConstantSpecies(cb, Lane.LONG, analysis)`; `emitTableLookup` has the store.
Stack order in the body: call 7 leaves `w`; `dup`, call 8, `swap` leave `h, w`; `aload zoneTmp`,
`getstatic GE`, call 9 and call 10 leave `h, w, mask`; then calls 11 to 13, `aload zoneTmp` and call
14.

The same bytecode serves every body: dense, masked and the epilogue. A lane the body's mask
leaves out holds zero or a null row's storage, and its clamped index reads inside the table.
The gather is never masked, and an epilogue writes and reads a whole lane group of the spill.

### 4.4 The layout, and what the emitter must not do

- `VarkaBatchArgs.count(node, form)`: for a `ToLocal`, `VarkaZoneTable.LONGS` under a table form.
  `layout` is unchanged: programs follow each other, so the second zone node's table starts `LONGS`
  after the first's.
- **`steps()` of a table form throws** `IllegalStateException` with "the table form has no steps". A
  reader written for the step forms would take a count of 0 for `ONE`'s. So every reader tests for a
  table form first (5.2, step 2).
- **No table entry becomes a local.** `emitBatchArgs` loads every argument of a program into a long
  local: 22964 locals a node here. So under a table form `Slots.plan` gives a zone node an empty
  `batchArgLocal` and its `zoneTmp`, and `emitBatchArgs` emits no load.
- **`VarkaBatchArgs.neutral` is never called for a table program, and refuses one:** its zero base
  and padding steps would overwrite buckets, and a batch with no live row needs nothing. It throws
  `IllegalArgumentException` for a program whose count is `VarkaZoneTable.LONGS`.
- `VarkaEmitBudget.weightOf` returns `laneCalls(node, options)` already. `emitConstantSpecies` of
  `VarkaVectorWalk` loses `private`, for the lowering.

### 4.5 Where the table's data comes from

`VarkaZoneData` gains one method:

    /** Writes this zone's bucket table, VarkaZoneTable.LONGS longs from first; false when the
     *  zone has no table, because two of its changes fall in one bucket. */
    default boolean toLocalTable(long[] args, int first) { return false; }

- **It has a default,** which says that there is no table, so a batch declines. Without one, part
  a and the branches of rows 685 and 690 would merge with no conflict and then not compile: they
  add three more implementers (`VarkaBatchArgs.LocalLine` and two of the tests).
- **The reference**, `VarkaJavaTimeZoneData` in test scope: it walks
  `ZoneRules.nextTransition` from the second before `ORIGIN`, so that a change at `ORIGIN` is one
  of them, as it is one of `changesAt`'s, while the change's epoch second is
  below `LIMIT / 1_000_000`, takes `at` as the epoch second times 1000000 and the offsets from
  `getOffsetBefore()` and `getOffsetAfter()`, and calls `VarkaZoneTable.pack`.
- **Row 678's production data** must answer the same method: it gives `pack` its changes
  inside `[ORIGIN, LIMIT)` as sorted instants with their offsets, which row 678's line names
  ("its changes sorted on both time lines"): `VarkaChronoZoneChanges.changesAt(ORIGIN,
  LIMIT)` and `changeOffsets(ORIGIN, LIMIT)`, with the packed table kept by
  `VarkaChronoZoneChanges.memo` (`VARKA-678.md` 4.8). It may build the packed table once a zone in
  each JVM, lazily, and answer by `System.arraycopy`; it must not ship a table from the
  driver. `m9/PLAN.md` 2.2 prices the table at "89 KB at eight bytes a bucket"; the packed
  bucket is 16 bytes, so the table is twice that.
- **The evaluator** (`VarkaEvaluatorBase.newRunner`, in `sql/core`) writes each program's table
  once, by `zones[i].toLocalTable(longArgs, first)`, when it builds the runner, and keeps whether
  every program got one. Before a batch runs, `prepare` asks `VarkaBatchRanges.insideTable()`; a
  batch that is not inside, or a kernel with no table, declines with `STATUS_BATCH_ARGS`. The
  runner's `fillBatchArgs` passes over a table's program.

### 4.6 Edge cases

| case | what happens | what holds it |
| :--- | :--- | :--- |
| a null row over any long | its lane runs: the index is clamped, the gather reads inside the table, the sum may wrap, and the output's validity hides the row | checks 2 and 3 of 4.10; the suite's null rows over storage outside the table |
| an instant before 1900 or from 2100, live | `covers` is false. Under the ladder the batch takes a step form if at most 8 changes are in its range, which holds for any batch inside one stretch of a few years; else it declines with `STATUS_BATCH_ARGS` and takes the row path. A forced `TABLE` declines it | the runner's tests; the sweep's test of both ends |
| the ends of a long | never live under a table form; as a null row's storage, see the first line | the same |
| a zone with a fixed offset | no node at all: row 657 folds it | - |
| a batch with no live row | it is inside every table; no fill, the kernel runs, every row is null | the runner's test of an all-null batch between two live ones |
| two lanes of 64 bits on x86; AArch64 without SVE | the ladder takes no table form there until row 691 decides; a forced `TABLE_SCALAR` has no gather; a forced `TABLE` is right and slow: 4.7 | the cases of `table` in part c; test 16 |
| a batch shorter than a lane group | the epilogue writes and reads a whole group of the spill | test 8's lengths |
| AVX2 against AVX-512 | the same bytecode. AVX2 has no 64-bit arithmetic shift and C2 emulates call 13; the gather is one AVX2 instruction on both | the census cells; the benchmark at both widths |
| a zone whose two changes share a bucket | `pack` answers false; every batch of a forced `TABLE` declines; the ladder never picks `TABLE` for it. No zone of time-zone data 2026f is one (`facts.txt`) | the suite's made-up changes; the runner's test with a wrapper |
| `-Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0` | the JVM's check is off, and the clamp alone keeps a null row's index inside the table | checks 2 and 3 of 4.10 |

### 4.7 A host whose C2 has no gather: scalar loads, `TABLE_SCALAR`

At two lanes on x86 the gather's index check is a mask that C2 does not compile (fact 7),
and on AArch64 without SVE C2 has no gather (fact 13). In the second probe (`tables.txt`,
`tables-2.txt`) every gathered form at two lanes costs more than twice the 10.956 ns a row
of `java.time`'s offset (`forms.txt`), as the first probe's three gathers do (fact 7). So
the row builds a second table form, with no gather, no spill and no mask (part e, 5.5):

- **`ZoneForm.TABLE_SCALAR`**, lowered by `emitToLocalTableScalar`. The operand `v` stays in
  `zoneTmp`. For each lane `k` of the long species: `v.lane(k)`, `invokestatic
  VarkaZoneTable.toLocal(args, first, x)`, and a `broadcast` of it for lane 0, `withLane(k, <that>)`
  on the result for the others. It has the shape of `VarkaConversionLowering.emitScalarLanes` (fact
  8) and needs a baked lane count, as that does. The table and its fill are `TABLE`'s.
- **The host's flag.** `VarkaZoneTable.gatherFallsBack(host)` is
  `VarkaKernelPlan.twoLaneMasksFallBack(host)`, or an `arch` of `VarkaHostIsa.AARCH64` whose
  list was read (`readable()`) and has no `sve` (`hasFeature`). A list not read answers false.
- **The choice is static.** The ladder (4.8) reads the flag once on the executor, with no
  probe at run time. Neither form is refused for the host, so a suite and the option matrix emit
  both on any host; a forced `TABLE` on a host with no gather is right and slow.
- **Not on the ladder at two lanes yet.** The probe's 8.421 ns a row at two lanes is the
  offset alone, from a loop that still compares in vectors, and `java.time`'s offset costs
  10.956 there (`forms.txt`): a small margin. A whole kernel has more to gain: the row path
  of `hour` costs 25.360 at two lanes (`results/kernels.txt`). Row 691 measures the `TABLE_SCALAR`
  kernel against the row path and puts it on the ladder for such a host if it wins (P12).
  Until then the ladder stops at its last step form there, and a batch of more changes
  declines with `STATUS_BATCH_ARGS`. Where a gather is compiled the scalar loads lose, 1.686
  and 1.425 against 0.621 and 0.829.
- **The Arm runner** has SVE (fact 13), so the flag is false there, if the census reads its
  gather as `I` (5.2, the gate).

### 4.8 The ladder, and the threshold

- **Order.** The ladder's forms, cheapest first: `ONE`, `STEPS_2`, `STEPS_8`, then `TABLE` where the
  host compiles a gather (4.7), the session's masks do not fall back at two lanes, and every zone
  node of the kernel is a `ToLocal`. `TABLE` covers a batch when each program's zone has a table and
  `VarkaZoneTable.covers(least, greatest)`; it does not look at the count of changes.
- **No threshold.** The table is taken where no step form covers, so from 9 changes. In the probes
  the table loses to 8 steps at both widths: 0.871 against 0.755 at four lanes and 0.673 against
  0.289 at eight, and so it does in `vechrono` (5.3, point 2). Row 691 measures the cross-over in
  kernels and adds a threshold by width if it lies lower, which the house allows since row 600.

### 4.9 What this row leaves for row 690, and what declines by name

`ToInstant` and `ToInstantKept` read a local time, so their table is indexed on the local
time line, with the local thresholds of `VARKA-657.md` 2.4. Row 693 builds it, on this row's
constants, `word`, `offsetMicros`, `pack` and read of a table program. `facts.txt`
has the fact a local bucket needs: "closest two local thresholds of one zone: 601200 s apart".

- `ToInstant` and `ToInstantKept` exist on the stack. The plan refuses a tree that holds either
  under a table form (`VarkaKernelPlan.ZONE_LOCAL_TABLE_REASON`, part b),
  `VarkaBatchArgs.LocalLine.toLocalTable` throws `IllegalStateException("no table form reads the
  local line (VARKA-693)")`, and the ladder of a kernel that reads the local line
  (`VarkaBatchArgs.readsLocalLine`, part c) stops at `STEPS_8`.
- A zone node over a computed operand takes the table as a column does. A batch that the table does
  not cover declines with `STATUS_BATCH_ARGS`; no new status.

### 4.10 `zone_bucket.smt2`

Rendered by `VarkaProofFiles.zoneBucket()`, logic `ALL`, over `java.smt2`. Its constants
come from `VarkaZoneTable`, and the renderer guards none of them: checks 1, 6, 7 and 14 fail for
a wrong width, count of buckets or unit, and test 1 of 5.1 pins each. The header says what 4.2
and 4.3 say, and why the logic is `ALL` (section 3).
The fragments:

    O = -2208988800000000   LIM = 4102444800000000   N = 11482   B = 549755813888 (2^39)
    U = 1012500000 (64800 * 15625)                  P = 4294967296 (2^32)
    idx(x)     = (ite (< I (- N 1)) I (- N 1)) with I = (l2i (jlong.ushr (jlong.sub x O) 39))
    low(a)     = (ite (>= a 0) a (+ a P))            signed32(l) = (ite (>= l 2147483648) (- l P) l)
    W          = (declare-const h Int) (declare-const l Int)
                 (assert (and (<= (- 2147483648) h) (<= h 2147483647) (<= 0 l) (< l P)))
                 (define-fun w () Int (+ (* h P) l))
    unit64(s)  = (jlong.shr (jlong.shl s 32) 26)
    AB         = (declare-const b Int) (declare-const a Int)
                 (assert (and (<= (- U) b) (<= b U) (<= (- U) a) (<= a U)))

| # | what | expect | body |
| ---: | :--- | :--- | :--- |
| 1 | the bucket of an instant from 1900 to 2100 is its floor quotient by 2^39 from the origin, from 0 to BUCKETS - 2 | unsat | `x` with `O <= x < LIM`; not (`idx(x) = (div (- x O) B)` and `0 <= idx(x) <= N - 2`) |
| 2 | the clamped bucket of every long is inside the table | unsat | `x` a long; not `0 <= idx(x) <= N - 1` |
| 3 | before the clamp the shifted difference of every long is from 0 to 2^25 - 1, so the cast to an int keeps it | unsat | `x` a long; not `0 <= (jlong.ushr (jlong.sub x O) 39) < 33554432` |
| 4 | twice the clamped bucket does not wrap an int, and it and its neighbour are inside the program's run | unsat | `x` a long; not (`(jint.shl idx(x) 1) = 2 * idx(x)` and `2 * idx(x) + 1 <= 2 * N - 1`) |
| 5 | with no clamp an index leaves the table | sat | `x` a long; `I >= N` |
| 6 | the last instants before 2100 are in bucket BUCKETS - 2, so a table two buckets shorter would clamp them into the bucket before; one bucket shorter loses the spare alone | sat | `x` with `O <= x < LIM`; `(div (- x O) B) > N - 3` |
| 7 | an offset in whole seconds within 18 hours, in units of 64 microseconds, fits the half and gives its microseconds | unsat | `s` with `-64800 <= s <= 64800`; not (`64 * (s * 15625) = s * 1000000` and `-U <= s * 15625 <= U`) |
| 8 | the low half of a packed word is the offset after's low 32 bits, the shifted offset before is a multiple of 2^32, and the word is a long | unsat | AB; not (`(jlong.and.low a P) = low(a)` and `(jlong.shl b 32) = b * P` and `(jlong.in (+ (* b P) low(a)))`) |
| 9 | the signed value of an offset's low 32 bits is the offset | unsat | `a` with `-U <= a <= U`; not `signed32(low(a)) = a` |
| 10 | a word's low half moved to the top and shifted back by 26 is 64 times its signed value | unsat | W; not `unit64(w) = 64 * signed32(l)` |
| 11 | the logical shift by 32 leaves the high half's low 32 bits | unsat | W; not `(jlong.ushr w 32) = low(h)` |
| 12 | the select: at or after the change the low half, before it the high half | unsat | W, `x` and `at` longs; `sel = (ite (>= x at) w (jlong.ushr w 32))`; not `unit64(sel) = 64 * (ite (>= x at) signed32(l) h)` |
| 13 | a half one past an int does not unpack | sat | `a = 2147483648`; not `signed32((jlong.and.low a P)) = a` |
| 14 | two changes 601200 s apart, the closest of any zone, are in two buckets | unsat | `t`, `u` with `O <= t`, `u < LIM`, `u - t >= 601200000000`; `(div (- t O) B) = (div (- u O) B)` |
| 15 | two changes 2^39 - 1 microseconds apart can share a bucket | sat | the same with `u - t = 549755813887` |
| 16 | an instant from 1900 to 2100 plus an unpacked offset does not wrap | unsat | `x` with `O <= x < LIM`, `a` with `-U <= a <= U`; not `(jlong.add x (* 64 a)) = x + 64 * a` |

Checks 1 to 6 are the index; 5 and 6 show that the clamp and the last live bucket are
needed. Checks 7 to 13 are the packed word, 14 and 15 the bucket's width against the data's
fact, and 16 the sum, emitted with no overflow check. A no-change bucket gives one offset
for every long by check 12, since its halves are equal. The equality with `java.time` is no
SMT claim: it is a property of the JVM's data, and the sweep holds it.

## 5. The parts

Six pull requests, built in the order a, b, c, f, e, d: the bucket and its proof; the kernel; the
ladder and the sweep; the index map (5.6); the scalar form (5.5); the measurement, apart because the
lead dispatches it.
Each sheet follows `sql/varka/plans/m8/BUILD_SHEETS.md` in full. This file merges first, in a
plan-only pull request, so no part counts its lines. A JUnit run prints sbt's `Passed: Total N`
line; in "n + 3", n is the count B0 printed. No build branch is named `varka-686`, which held the
plan. Every shell starts with:

    export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
    V=sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka
    E=sql/core/src/main/java/org/apache/spark/sql/execution
    T=sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka
    TS=sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/varka
    S=sql/core/src/test/scala/org/apache/spark/sql/execution

### 5.1 Part a: the bucket, its data and its proof

Title `[VARKA-686] Pack a zone's offsets into 16-byte buckets, with their proof`; branch
`varka-686a-zone-table`, from master. About 700 counted lines.

**Read again on 29 December 2026.** The design holds. What changed, here and in 4.2 and 4.5:

- **`vechrono` has the table now** (`ZoneTable` and `TableLookup`, on `main`), so this part is a
  port. *Taken:* the constants, the word, the scalar lookup, the packing loop with its cursor, and
  the cases of `TableTest`. *Different:* one unit, microseconds, where the library has three; the
  table is a run of the caller's array, since a kernel gathers from `longArgs`; `pack` says false
  where the library keeps the second change to name it in an exception; and the clamp follows the
  cast to an int, where the library clamps the long. Check 3 of 4.10 makes the two clamps equal,
  and AVX2 has a minimum of ints and none of longs.
- **The data is row 678's as merged:** `VarkaChronoZoneChanges.changesAt`, `changeOffsets` and
  `memo`. `VarkaChronoZone` keeps the packed table in `memo`.
- **`VarkaZoneKernels` is not on master** (row 684's), so the suite walks the sets of rules of
  `VarkaChronoZoneFixtures`, the made-up ones among them.
- **The census cannot stop this part before it is written.** No JVM runs on the laptop now, so the
  cells are read where GitHub runs them: a push that touches the census starts `Varka width audit`,
  on x86 and on Arm. They gate part b, not this part, which emits nothing. The library's
  benchmark has answered half of the question: `tablePreferred`, two long gathers a lane group,
  allocates nothing at 256 bits on an EPYC 7763 and at 512 bits on a Xeon 8573C (`bench/results/`
  there, 25 December 2026). Whether an int gather in the same JVM then allocates is still open.
- **`long.gather` is a cell of the family of two species,** not of a new one. The JDK loads the
  indices into a second int species, and `VarkaOperatorCensusSuite` fails a cell of any other
  family where it sees one.
- **Constants that only parts b and c read come with them** (4.2).

**B0, the premises.** Each prints what its comment says, or the builder stops.

    ls $V/VarkaZoneTable.java sql/varka/proofs/zone_bucket.smt2 2>/dev/null | wc -l            # 0
    grep -c 'void toLocalArgs(long least, long greatest, int steps' $V/VarkaZoneData.java; ls $T/VarkaJavaTimeZoneData.java | wc -l   # 1 and 1
    git grep -l 'implements VarkaZoneData' -- sql/catalyst/src sql/core/src                   # every implementer: note them
    grep -c 'files.put("int_round.smt2"' $T/VarkaProofFiles.java                              # 1
    grep -c 'files.put("zone_step.smt2"' $T/VarkaProofFiles.java                              # 1, or 0 before row 684's part 2
    grep -ci 'gather' $T/VarkaOperatorCensusCatalog.java; grep -c 'private static final String TWO_SPECIES = "two species";' $T/VarkaOperatorCensusCatalog.java   # 0 and 1
    grep -c 'static void op_bin_int() {' $T/VarkaOperatorCensusProbe.java; grep -c 'case "bin.long" -> op_bin_long();' $T/VarkaOperatorCensusProbe.java   # 1 and 1

**Steps.**

1. **The census; it can stop the row, at part b.** `$T/VarkaOperatorCensusProbe.java`: two loops
   beside `op_bin_long`, and their cases beside `"bin.long"`. `op_gather_long`, case
   `"gather.long"`: for each lane group, `LongVector.fromArray(LS, LA,
   i).lanewise(VectorOperators.LSHR, 54L).convertShape(VectorOperators.L2I, IS, 0)`, cast to
   `IntVector`, `.min(1023)`, `.intoArray` of a static `int[]` of `IS.length()`; then
   `LongVector.fromArray(LS, <a static long[1024]>, 0, <that int[]>, 0).intoArray(LO, i)`.
   `op_two_intgather`, case `"two.intgather"`: `IntVector.fromArray(IS, <a static
   int[1024]>, 0, <a static int[ROWS] of indices from 0 to 1023>, i).intoArray(IO, i)`, the
   shape of `VarkaAssemblyProbe.gatherLookup` (fact 6). `$T/VarkaOperatorCensusCatalog.java`:
   a family `INT_LANEWISE = "int lanewise"` and, after the last entry of the family `TWO_SPECIES`:

        of("int", "MIN", INT_LANEWISE, "bin.int", "binaryOp", "686"),
        of("long", "gather", TWO_SPECIES, "gather.long", "loadWithMap", "686"),
        wide("long", "gather_then_int", TWO_SPECIES, "gather.long+two.intgather", "loadWithMap", "686", 256),
        wide("long", "int_then_gather", TWO_SPECIES, "two.intgather+gather.long", "loadWithMap", "686", 256),

   Part b does not start until the four cells are read at each width, as command 2 has them.
2. `$V/VarkaZoneTable.java`: new, as 4.2 has it, each constant and method with a comment that
   a reader new to the code can follow, and the class comment naming `zone_bucket.smt2`.
3. `$V/VarkaZoneData.java`: the method of 4.5. `$T/VarkaJavaTimeZoneData.java`: the reference
   of 4.5. Every other implementer that B0 listed: a production class builds `at` and
   `offsetSeconds` from its sorted changes inside `[ORIGIN, LIMIT)` and calls `pack`; a
   wrapper in the tests delegates. If a production class does not hold its changes as sorted
   instants with their offsets, stop.
4. `$T/VarkaProofFiles.java`: `zoneBucket()`:
   the header, `rendered("ALL")` and the 16 checks of 4.10, in order, under the texts written
   there. Add `files.put("zone_bucket.smt2", zoneBucket());` after the `zone_fold.smt2` line,
   and the method after `zoneFold()`. Render it (command 3) and add
   its row to the table of `sql/varka/proofs/README.md`.
5. `$T/VarkaZoneTableSuite.java`: new, the tests below.
6. `m9/rows/686.md`: it opens with `**Started**` and says parts b to d are left.

**Tests.** `VarkaZoneTableSuite`, JUnit 5, `@VarkaSuite(ownJvm = true)`, since the table that every
zone keeps is about 60 MB in all, each test with a `@DisplayName`. Tests 1 to 7, and three more
cases of the library's `TableTest`: `covers`, the layout of one bucket of `America/Los_Angeles`, and
a change at the first instant of a bucket. Test 4 also holds that a zone has a table exactly where no bucket holds two of
its changes.

| # | test | the failure only it catches |
| ---: | :--- | :--- |
| 1 | the constants are the probe's: 11482 buckets of 2^39 microseconds from 1900, the last instant before 2100 in bucket 11480 | a table two or more buckets short, whose last live instants the clamp would fold into the bucket before in silence |
| 2 | `word` and `offsetMicros` give back every offset from -64800 to 64800 seconds, as the offset before and as the offset after, beside each other offset of a sample | a half that loses its sign, or the two halves swapped |
| 3 | `index` is inside the table for `Long.MIN_VALUE`, `Long.MAX_VALUE`, `ORIGIN - 1`, `LIMIT`, and 100000 random longs, and equals the floor quotient inside the range | a wrapped subtraction that leaves the table |
| 4 | for every set of rules of the JVM, the reference's table answers `VarkaZoneTable.toLocal` as `java.time` answers at each change before 2100 (a microsecond before, at it, a microsecond after), at the first and the last instant of every bucket below `LIMIT`, at `ORIGIN` and at `LIMIT - 1`; the count of changes read is positive | a bucket that keeps the offset of the bucket before; a change put in the wrong bucket |
| 5 | `pack` answers false for two made-up changes 2^39 - 1 microseconds apart inside one bucket, and throws for changes out of order, a change at `LIMIT`, and arrays whose lengths do not match | a second change of a bucket dropped in silence, which is a wrong answer for newer zone data |
| 6 | a made-up zone with no change and the offset 20700 s: every bucket is `Long.MAX_VALUE` and both halves the one offset | a no-change bucket whose halves differ, wrong at `Long.MAX_VALUE` |
| 7 | every implementer of `VarkaZoneData` in main code writes the reference's table for every zone id, long for long; where main code has none, the test asserts that and reads no zone | production data that differs from `java.time` |

**Commands**, in order.

    VARKA_CENSUS_REGEN=true flock "$VARKA_HEAVY_LOCK" build/sbt 'catalyst/testOnly *VarkaOperatorCensusSuite'
    python3 -c "import json;d=json.load(open('sql/varka/operator_census.json'))['widths'];[print(b,c,d[b][c]['verdict'],d[b][c].get('bytes_per_row')) for b in sorted(d) for c in ('long.gather','int.MIN','long.gather_then_int','long.int_then_gather') if c in d[b]]"
        # at 256 and 512 each of the four cells prints I with at most 1.0 bytes a row; at 128 long.gather prints F, int.MIN prints I
    git diff -- sql/varka/operator_census.json | grep -c '^-.*verdict'                        # 0: no other cell moved
    VARKA_PROOFS_REGEN=true flock "$VARKA_HEAVY_LOCK" build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
    git status --short sql/varka/proofs                                                       # ?? zone_bucket.smt2 and M README.md, nothing else
    grep -c ': expect unsat")' sql/varka/proofs/zone_bucket.smt2; grep -c ': expect sat")' sql/varka/proofs/zone_bucket.smt2   # 12 and 4
    dev/varka_prove.sh --solver both zone_bucket.smt2                                         # z3 and cvc5: 16 checks, <t> s, holds
    dev/varka_prove.sh --lint
    flock "$VARKA_HEAVY_LOCK" build/sbt 'catalyst/testOnly *VarkaZoneTableSuite *VarkaProofFilesSuite'
        # [info] Tests: succeeded 1, failed 0, canceled 0, ignored 0, pending 0
        # [info] Passed: Total 12, Failed 0, Errors 0, Passed 12
    git diff --exit-code -- sql/varka/emitted_bytes.json sql/varka/coverage.json sql/varka/width_audit.json   # exit 0
    python3 dev/varka_push_check.py                                                           # exit 0

**Planted faults** (after the commit, each reverted): `>>> 38` for `>>> SHIFT` in `index`
(tests 1, 3 and 4 fail); the two halves swapped in `word` (tests 2 and 4 fail); `pack` keeping
the first of two changes in a bucket and answering true (test 5 fails).

**Done when** the commands print as above, the three faults fail the named tests, the Outcome
holds both solvers' times, and the size count is under 900. The Outcome gets the four cells at each
width before part b starts, and `operator_census.json` when the laptop may run a JVM again.
A check that a solver answers `unknown`, or one over 2 s, is a stop. **Not here:** no emit
option value, no `TABLE` anywhere, no change in `sql/core` but an implementer's one method.

### 5.2 Part b: the kernel

Title `[VARKA-686] Lower ToLocal through the bucket table: the form TABLE`; branch
`varka-686b-kernel`. About 785 counted lines. **Written again on 29 December 2026** against local
branch `varka-690f-plus-days` (5cf37f44f5b), the top of the time zone stack. The sheet reads
`varka-685c-ladder` (the ladder), `varka-688a-spans` to `varka-688d-int` (the ranges of an operand,
`VarkaBatchRanges`) and `varka-690a-to-instant` to `varka-690f-plus-days` (the local time nodes).

**The gate: this part does not start until the four census cells of part a are read at each width.**
The lead takes them from the artifact `operator-census-<arch>` of the workflow `Varka width audit`,
which a push of part a starts, reads them by the second command of 5.1, and writes them in section
11. An x86 runner gives every width up to its own, so 512 bits needs a runner with AVX-512: the pool
    gives one now and then, and a run on an EPYC 7763 has 256 and 128 alone.

| where | must read | if it does not |
| :--- | :--- | :--- |
| x86, 512 and 256 bits | all four cells `I`, at most 1.0 bytes a row | stop: a gather that boxes, or makes an int gather box, is no form of a kernel. The lead chooses between part e's form at that width and none |
| x86, 128 bits | `int.MIN` `I`; `long.gather` `F` | `int.MIN` not `I`: stop. `long.gather` `I`: go on, and tell the lead that the flag of 4.7 is too strict there |
| Arm, 128 bits | `int.MIN` `I`; `long.gather` `I`, with SVE | `long.gather` not `I`: go on, and part c's `gatherFallsBack` answers true for every AArch64 host |

At 128 bits the census has no cell of the two gathers together. The cell `long.gather` has the shape
the kernel emits: an index stored in an array of one lane group, then the gather.

**What this part settles**, with the reason for each. 4.1, 4.3, 4.4 and 4.5 say the same.

1. **The indices are spilled beside the gather, for every operand.** No kernel holds the indices of
   a whole batch. An operand may be computed since row 688, and a pass before the loops would
   compute it twice; the driver of a table's kernel maps no segment; and the `scalarArgs` that was
   to carry the map holds the int literals of a kernel of two lanes. The spill exists: row 772's
   `VarkaScratch.lookupSpill()`, the thread's own `int[]`, which `VarkaBodyEmitter.emitLookupSpill`
   loads once a body. It costs 0.673 against 0.621 ns a row at eight lanes and 0.871 against 0.829
   at four (4.1). So row 688 needs no part e and no `ZONE_TABLE_OPERAND_REASON`.
2. **A table over a local time is refused by the plan,** `VarkaKernelPlan.of`, with
   `Kind.ZONE_LOCAL_FORM` and `ZONE_LOCAL_TABLE_REASON`, the text of `VARKA-690.md` 4.9. Branch
   `varka-690b-kept` has the same refusal for the step forms, before part c of that row took it
   away: copy its shape. The compiler (`fitsBudgets`) and the emitter (`planOf`) both ask the plan
   before a tree is weighed or laid out, so the entry is left to the row path by name and nothing
   throws. A kernel has one form for every zone node, and this table is indexed by instants. The
   other way, eight steps for the local nodes of a table kernel, would make `emitted(options)`
   answer by node and would go when row 693 builds the second table. `LocalLine.toLocalTable`
   throws, so that a caller that passes the refusal by does not read the default's "no table".
3. **`steps()` of `TABLE` throws its own text,** and each caller asks for the table first (step 2).
   `Kernel.steps` is -1 for a table: no batch has fewer changes, so a caller that forgets declines.
4. **The table is written once, when the runner is built,** and nothing writes it again. The fill
   skips a table's program: it calls neither `neutral` nor `toLocalArgs`.
5. **The range test is in `VarkaEvaluatorBase.prepare`,** on the ranges `measure` has just worked
   out, and not in the runner's fill. `prepare` is where a batch is declined before a kernel is
   warmed or run, and where part c picks a rung.
6. **The clamp follows the cast to an int,** where `vechrono` clamps the long: AVX2 has a minimum of
   ints and none of longs, and check 3 of the proof makes the two equal.
7. **`TABLE_SCALAR` is not here.** No caller needs it before the measurement, and its arm of the
   matrix runs every test. It is part e (5.5).

**Taken from `vechrono`** (`main` at ce23bbd: `TableLookup.gather`, `ZoneTable`, `ZoneOffsets`): the
caller's scratch of one lane group, the order of the calls, the two gathers of one array at offsets
0 and 1, and the rule that the table is taken only where the range is covered. *Different:* the
clamp (point 6); one unit; the array is `longArgs`, so the gathers' offset is `first`; a batch
partly outside the table is declined, where the library works in blocks, since a kernel runs a batch
whole.

**B0, the premises.** Each prints what its comment says on the merged stack, or the builder stops.

    grep -c 'ONE(0), STEPS_2(2), STEPS_8(8), LADDER(-1);' $V/VarkaEmitOptions.java            # 1
    grep -c 'public static boolean pack(' $V/VarkaZoneTable.java                              # 1 (part a)
    grep -c 'public static int count(Zoned node, ZoneForm form)' $V/VarkaBatchArgs.java       # 1
    grep -c 'private record LocalLine' $V/VarkaBatchArgs.java; grep -c 'ZONE_LOCAL_FORM' $V/VarkaKernelPlan.java   # 1 and 0
    grep -c 'static int laneCalls(Zoned node, VarkaEmitOptions options)' $V/VarkaZoneLowering.java                 # 1
    grep -c 'public static int\[\] lookupSpill()' $V/VarkaScratch.java; grep -c 'private static void emitLookupSpill(' $V/VarkaBodyEmitter.java   # 1 and 1
    grep -c 'private static void emitConstantSpecies(' $V/VarkaVectorWalk.java                # 1
    grep -c 'private void prepare(ColumnarBatch input)' $E/VarkaEvaluatorBase.java; grep -c 'public int measure(' $E/varka/VarkaBatchRanges.java   # 1 and 1
    grep -c 'private void fillBatchArgs()' $E/varka/VarkaKernelRunner.java                    # 1
    git grep -n '\.steps()\|ZoneForm::steps' -- sql/catalyst/src/main sql/core/src/main      # Slots 1, VarkaBatchArgs 1, VarkaZoneLadder 1, VarkaZoneLowering 4, VarkaEvaluatorBase 1, VarkaKernelRunner 1, and VarkaMathContract 2, which is no zone's; one more is a stop
    git grep -n '\.steps()\|ZoneForm\.values()' -- sql/catalyst/src/test sql/core/src/test   # a test that may meet TABLE, by values() or by the matrix's options, gets a branch for it
    git grep -n 'VarkaBatchArgs.neutral(' -- sql/catalyst/src sql/core/src                    # every caller: VarkaKernelRunner and VarkaEmitDump may meet a table

**Steps.**

1. `$V/VarkaEmitOptions.java`: `TABLE(-1)` between `STEPS_8` and `LADDER` in `ZoneForm`. Its
   comment: the bucket table of `VarkaZoneTable`, for a batch of any number of changes from 1900 to
   2100. `steps()` throws `VarkaZoneTable.NO_STEPS_REASON`, "the table form has no steps", for
   `TABLE` and `LADDER_REASON` for `LADDER`. One sentence more in `@param zoneForm`, and one in
   `zoneStep`'s comment: it does not apply to a table.
2. The readers of the form in main code. `$V/VarkaBatchArgs.java`: `count` answers
   `VarkaZoneTable.LONGS` for a `ToLocal` under `TABLE` and throws `illegalState` with
   `ZONE_LOCAL_TABLE_REASON` for the two other nodes; `neutral` throws `illegalArgument` for a
   program of `LONGS` longs; `LocalLine.toLocalTable` throws `illegalState`, "no table form reads
   the local line (VARKA-693)". `$V/Slots.java`, in `plan`: under `TABLE` a zone node has an empty
   `batchArgLocal` and one `zoneTmp`, so `emitBatchArgs` loads nothing and needs no change; the
   method's last block gives `lookupSpill` a slot also where `vectorWalk` is true and the body holds
   a zone node under `TABLE`, once for both uses. It stays last, so no other kernel's slots move.
3. `$V/VarkaKernelPlan.java`: `Kind.ZONE_LOCAL_FORM` and `ZONE_LOCAL_TABLE_REASON`; in the loop of
   `of` over the nodes, after `ZONE_OPERAND`, a `ToInstant` or a `ToInstantKept` under `TABLE`.
4. `$V/VarkaZoneLowering.java`: `emitToLocal` goes to a new `emitToLocalTable` under `TABLE`, before
   it reads `steps()`: the 14 calls of 4.3. `laneCalls` is 14 for a `ToLocal` under `TABLE`, and
   throws for the two other nodes, as `count` does. `$V/VarkaVectorWalk.java`: `emitConstantSpecies`
   loses `private`. `$V/VarkaDescriptors.java` (or where `emitTableLookup` keeps its own): the
   gather of longs. `$V/VarkaScratch.java`: the comment of `lookupSpill` names its second user and
   that two gathers may read one spill.
5. `$E/varka/VarkaBatchRanges.java`: `measure` also works out `insideTable`, read by `public boolean
   insideTable()`: true unless some operand's range is unknown or some live one is outside
   `VarkaZoneTable.covers(least, greatest)`. A program with no live row does not count, so a batch
   of nulls alone is inside. An unknown range leaves `live[p]` false, so it is tested apart.
6. `$E/varka/VarkaKernelRunner.java`: `BatchProgram` gains a last component `boolean table`, and
   `fillBatchArgs` passes over a program that has it, before it looks at `ranges.live`.
   `$E/VarkaEvaluatorBase.java`: `Kernel` gains `boolean table` (its form is `TABLE`) and `boolean
   tabled` (every program's zone gave a table). `newRunner` sets `steps` to -1 for a table and,
   where it has `longArgs`, calls `zones[i].toLocalTable(longArgs, first)` for each program.
   `prepare`, for a forced form: a table's kernel declines with `STATUS_BATCH_ARGS` unless `tabled`
   and `ranges.insideTable()`; any other as today.
7. `$T/VarkaEmitDump.java`: a table's program is left as zeros and not given to `neutral`: a change
   at 0 and two offsets of 0, which run the same instructions.
8. The tests that meet the new value: "Tests that change", below.
9. `docs/sql-varka.md`: nothing. No session takes the form before part c.
10. `sql/varka/matrix/option-classes.tsv`, the line of `zoneForm`: the files that read it now.
    `m9/rows/686.md`: parts c to e are left. This file's section 11: what was built.

**Tests that change**, all since `ZoneForm.values()` or a list of forms now holds `TABLE`:

| test | change |
| :--- | :--- |
| `VarkaBatchArgsSuite.eachFormHasItsKey` | none in the code: one more form with a key of its own |
| `VarkaTimestampZoneSuite`, the four helpers that compute `limit`, and their tests over `ZoneForm.values()` | a helper `covered(zone, form, least, greatest)`: for `TABLE` whether `VarkaZoneTable.covers`, else the count against the steps. The tests over the casts to `TIMESTAMP` and over `ts` plus days skip `TABLE`: a forced table leaves them to the row path |
| `VarkaEmitOptionSuite`, the list of the zone's configurations | `zoneForm=TABLE` after `zoneForm=STEPS_8` |
| `VarkaEmitterBudgetSuite`, the rows of `ToLocal` | one more, `VarkaMatrix.base.withZoneForm(ZoneForm.TABLE)` |
| `VarkaZoneLadderSuite.ladderHasNoSteps` | the same for `TABLE`, whose text is not the ladder's |
| `VarkaBatchArgRunnerSuite.CountingZone` and the other wrapper there | `toLocalTable` delegates: the default would say "no table" |

**New tests.** `VarkaZoneTableSuite` (JUnit 5, `ownJvm`) has part a's; the numbers go on from them.
Options are `VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.TABLE)`. A hand table comes from
`VarkaZoneTable.pack`, and the expected row from `VarkaZoneTable.toLocal`, which part a holds to
`java.time`. No test of this suite emits at a lane override: a second species would spoil test 14.

| # | test | the failure only it catches |
| ---: | :--- | :--- |
| 8 | the kernel of `ToLocal(col)` over a hand table of three changes answers before, at and after each, at every length of `VarkaEmitterFixtures.LENGTHS`, with no null, some and all | the two gathers crossed, or the blend's arms; an epilogue that reads another group's spill |
| 9 | null rows that hold `Long.MIN_VALUE`, `Long.MAX_VALUE`, `ORIGIN - 1`, `LIMIT + 3 * 2^39` and -1, in a `longArgs` that ends with the table: status 0, no exception, live rows right | an index with no clamp, which the JVM's check turns into an exception and the runner into a fallback of the batch |
| 10 | a literal before the table and two zone nodes over two columns, each zone with offsets of its own: the first program starts at `numLiterals`, the second 22964 later | a gather whose offset forgets the literals or the first table; two nodes that read one spill at once |
| 11 | a kernel of two lanes: `NarrowLane(ToLocal(col))` beside an int sum with an int literal | a table kernel that takes `scalarArgs` or the int lane's species for its own |
| 12 | `ToLocal` over `col + literal` and over `greatest` of two columns | an index taken from a column where the operand is a value |
| 13 | `count` is 22964; `steps()` throws the table's text; `neutral` refuses the program; `VarkaKernelPlan.of` refuses `ToInstant` by each rule and `ToInstantKept`, alone and beside a `ToLocal`, by `ZONE_LOCAL_FORM`; `dataOf(ToInstant, zone).toLocalTable` throws | a table of instants read by local times: wrong by the offset near a change, and no batch declines |
| 14 | after a warm-up, 1000 calls of 1024 rows allocate under a byte a row by `VarkaAllocationSampler`; tagged `C2Code`, and only where `VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host())` is false | a gather that boxes in a kernel; a spill made in the body |
| 15 | `loopDense0` at the defaults: its bytes, 14 lane calls, two `fromArray`, one `intoArray`; tagged `PinsDefaults` | a lowering that grows unseen; an index worked out once for each gather |
| 16 | `VarkaZoneTableLanesSuite`, new, `ownJvm`: test 8 at lane overrides of two, four and eight, run where `VarkaSpeciesGuard` allows and verified elsewhere | a slip that one width alone shows |

In `VarkaBatchArgRunnerSuite`, under `withTask(ZoneForm.TABLE)`; a forced table is no rung, so these
use `assertServed` and `assertDeclined`, not `servedBy`:

| test | the failure only it catches |
| :--- | :--- |
| ten years of `America/Los_Angeles` in no order, a third of the rows null, are served, by `VarkaChronoZone.PROVIDER` too | a table that is not written, or one for another zone |
| a live row of July 2100 declines its batch, and so does one of 1899; the same rows null are served; a microsecond inside each end is served | a clamped index used for a live row; `insideTable` that counts a null row |
| a batch of nulls alone between two live ones: the third is right | a fill that writes over the table |
| two runners of one shape under two zones each answer by their own | a table shared between tasks |
| a zone whose `toLocalTable` is false: every batch declines, `batch-args` counts each, and no emission failure is counted | a kernel run over a table that was never written |
| a computed operand that `measure` calls unknown declines | an unknown range that reads as "no live row" and so as inside |
| a failed kernel's reproduction holds the table, is under 1 MB, and replays to the same class | a replay over an empty table |

**Planted faults.** Each is one edit after the commit, run and reverted; without a local JVM the
lead runs them on a scratch branch, and until then the Outcome says they are owed.

| fault | must fail |
| :--- | :--- |
| the call of `min` left out | 9, by an `IndexOutOfBoundsException` |
| `first` and `first + 1` swapped | 8, on every row |
| `LT` for `GE` | 8, on both sides of each change |
| `insideTable` always true | the runner's test of July 2100, by an hour |
| the table's branch of `fillBatchArgs` left out | the runner's first test: `toLocalArgs` is asked for -1 steps |
| the refusal left out of `VarkaKernelPlan.of` | 13 |

**What GitHub runs.** The pull request's Build has every suite above. The lead dispatches the option
matrix, which adds the arm `zoneForm=TABLE` by itself, since the diff adds a value, and runs every
test under it. There the coverage rows with a node of local times are left to the row path:
`CAST(ntzy AS TIMESTAMP)`, `CAST(dy AS TIMESTAMP)`, the two sums `ltzy + INTERVAL`, and the two
conditions over those casts. Tests fail by design for two reasons, and each such test gets a line in
`sql/varka/matrix/skips.tsv` with its own:

- *A test wants a node of local times fused.* Found by reading: tests of those rows in
  `VarkaCoverageSuite`, `VarkaCoverageHarnessSuite` and `VarkaCoverageDifferentialSuite`;
  `VarkaLaneTypeSuite`; in `VarkaZoneCompilerSuite` `literalOfDays`, `castOfNtz` and `castOfDate`,
  which compile under the matrix's options; and in `VarkaTimestampZoneQuerySuite` the test of the
  verbose `EXPLAIN`, whose reason is now the plan's and not the host's.
- *A test wants a decline that the table answers.* `VarkaTimestampZoneQuerySuite`, "a null under an
  old default takes that batch to the row engine by name": 1970 to 2021 is inside the table. Its
  line says "the table covers a batch of any number of changes".

    zoneForm=TABLE	<suite>	<test name>	fails	the table is of the instant line, so a node of local times is refused under it until VARKA-693

The group gets a line in `dev/varka_ops/accepted.tsv` with their count. The list is from reading,
with no run: a failure of either kind that it lacks is added, and one for any other reason is a
stop. The run gives the number of lines; 45 are in the estimate, and over 80 is a question for the
lead: point 2's other way needs none of the first kind.

**Generated files owed:** none may move. `emitted_bytes.json`, `coverage.json` and
`width_audit.json` are of the defaults, which this part does not touch; a change in one is a stop.

**Size.** Main code 260, `VarkaZoneTableSuite` 220, the lanes suite 60, the runner suite 110, the
other suites 60, the matrix files 50, plans 25: about 785. **Cut line:** above 900, the lanes suite
and the reproduction's test go to part c, in that order.

**Done when** Build and the matrix are green, the generated files stand, the size is under 1000, and
the Outcome holds test 15's bytes and the count of skip lines. **Not here:** no rung, no change to a
default, no `gatherFallsBack`, no `TABLE_SCALAR`, no benchmark.

### 5.3 Part c: the ladder's last form, and every zone

Title `[VARKA-686] Make the table the ladder's last form, and sweep it in every zone`; branch
`varka-686c-ladder`. About 560 counted lines. Needs part b, and nothing of row 684. **Written again
on 29 December 2026** against `varka-690f-plus-days`; the ladder is `varka-685c-ladder`'s.

**What this part settles.**

1. **`TABLE` is the last of `VarkaZoneLadder.RUNGS`, and `ADMISSION` stays `STEPS_8`,** the rung
   with the most lane calls: 18 against the table's 14. So the plan admits what it admits today and
   no generated file moves. The steps of the rungs are read from the step forms alone.
2. **`rung(changes, widest)` stays the rule of the steps, and the table is asked for after it.** The
   least step form that covers a batch is taken; only where none does, and the batch is inside the
   table, the table. The evaluator decides that, since the count of changes does not say where the
   batch is. There is no `tableFromChanges`: the steps win at eight changes in both of `vechrono`'s
   runs, 0.70 against 1.92 ns a value on an EPYC 7763 and 0.41 against 0.85 on a Xeon 8573C
   (`fouryears`, 8 changes; `shapes-and-table-2-epyc7763-2026-12-25.txt` and
   `shapes-and-table-xeon8573c-2026-12-25.txt`), and `ZoneOffsets.choose` has the same rule. A
   constant that says 9 everywhere is one more name for "no step form covers"; row 691 adds a
   threshold if its kernels cross lower.
3. **`widest` is the last step rung,** `STEPS_2` or `STEPS_8`, as today. Whether there is a table is
   a second answer, `VarkaZoneLadder.table(maskedTwoLanes, gatherFallsBack, readsLocalLine)`, true
   where all three are false. It takes facts and reads no host, so a test states every case on any
   machine.
   - `maskedTwoLanes` is the session's `declineTwoLaneConditions()`, resolved on the driver.
   - `gatherFallsBack` is `VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host())` on the executor
     (4.7).
   - `readsLocalLine` is `VarkaBatchArgs.readsLocalLine(outputs)`: some zone node is not a
     `ToLocal`. Such a kernel stops at the widest step form, for its fields too: one form serves
     every node.
4. **A gather that is compiled but slow needs no rule.** Past eight changes the other choice is the
   row path. On the EPYC 7763, whose gather is microcoded, two gathers cost 1.9 ns a value, one load
   a lane 2.6, and `java.time` about 20 (the same runs). Row 691 may still pick another table form
   there.
5. **The evaluator makes a kernel for the table only where it may run one,** so `anyRunner`, which
   builds the first kernel it can, never asks the emitter for a form the plan refuses.
6. **A table does not stand in for a step form that is warming.** `kernelReady` goes over the step
   rungs, as today. A year must not run the slower form for as long as its own is cold, and the loop
   then needs no range test. A table's kernel that is itself cold sends its batches to the row path,
   counted as the warm-up's.
7. **A table that fails to emit takes the batches that need it to the row path** by
   `batchHasKernel`, counted once as an emission failure; the step forms go on serving. A step rung
   that fails still gives way to a wider step rung, not to the table.

**B0, the premises.**

    grep -c 'STEPS_8(8), TABLE(-1), LADDER(-1)' $V/VarkaEmitOptions.java                      # 1
    grep -c 'public boolean insideTable()' $E/varka/VarkaBatchRanges.java                     # 1
    grep -c 'public static final ZoneForm ADMISSION = ZoneForm.STEPS_8;' $V/VarkaZoneLadder.java; grep -c 'public static int rung(int changes, int widest)' $V/VarkaZoneLadder.java   # 1 and 1
    grep -c 'private void takeRung(int need)' $E/VarkaEvaluatorBase.java                      # 1
    git grep -n 'VarkaZoneLadder' -- sql/catalyst/src/main sql/core/src/main                  # every reader of the rungs: a use of RUNGS not named in the steps is a stop
    git grep -n 'VarkaZoneLadder.RUNGS' -- sql/catalyst/src/test sql/core/src/test            # each is in the table of tests below, or is one more to change
    git grep -n 'assertDeclined\|STATUS_BATCH_ARGS\|"batch-args"' -- sql/core/src/test             # every decline a test asserts: see the rule under the tests that change
    git grep -n 'Form.lead(.*BatchCheck.ALL_FALL_BACK' -- sql/core/src/test/java             # seven lines: four become the check of step 6

**Steps.**

1. `$V/VarkaZoneTable.java`: `gatherFallsBack(VarkaHostIsa.Reading host)`, as 4.7 has it.
   `$V/VarkaHostIsa.java` needs nothing: `AARCH64` and `hasFeature` are open to the package.
2. `$V/VarkaBatchArgs.java`: `readsLocalLine(List<VarkaVectorIR> outputs)`, beside `zonesNeeded`.
3. `$V/VarkaZoneLadder.java`: `RUNGS`, the array of steps, `widest` by the form's name, `table`, and
   the class comment: the ladder's last form is taken by the range, not by a count.
4. `$E/VarkaEvaluatorBase.java`. In `plan()`: `table`, a field, and `kernels` over `RUNGS` without
   `TABLE` where it is false; it is the last, so no index moves. In `takeRung`: where `rung(need,
   widest)` is -1, a new `takeTable()`, in this order. It declines with `STATUS_BATCH_ARGS` unless
   `table` and `ranges.insideTable()`. It makes the table's kernel the current one and calls
   `runnerOf`. A null runner is a failed emission: it returns, and `batchHasKernel` sends the batch
   to the row path, as for a step form (point 7). A runner that is there and not `tabled` declines
   with `STATUS_BATCH_ARGS`. `need` is `NOT_COVERED` for a batch near an end of a long, which is
   never inside. The comments of `takeRung` and `kernelReady` say points 6 and 7.
5. `$E/VarkaExecMetrics.java`: no code. `RUNGS` gives the metric `numZoneFormBatches[TABLE]` and its
   text. `docs/sql-varka.md`, three places: the paragraph on the forms ("none, two or eight" and the
   count of classes a task looks up, now four); "What goes to the row engine", where a batch of more
   than eight changes goes there only if a value is before 1900 or from 2100 on, if the kernel also
   reads a local time, or if the host compiles no gather; and the metrics' list with the text of
   `batch-args`.
6. The baselines of row 655. `VarkaTimestampBaselineBase` gets `static BatchCheck
   instantsOverTenYears()`: `ALL_FALL_BACK` where
   `VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host())`, else `KERNEL`. `hour`, `minute` and
   `second` of `VarkaTimestampFieldsBaselineBenchmark` and `CAST(ts@ AS DATE)` of the casts' class
   take it. The casts to `TIMESTAMP` and `ts` plus a day keep `ALL_FALL_BACK`. The class comments
   that say the ten years span more changes than a form covers say which forms.
7. The tests. `m9/rows/686.md` and section 11.

**Tests that change:**

| test | change |
| :--- | :--- |
| `VarkaZoneLadderSuite` | the steps rise over the rungs but the last, which is `TABLE`; `ADMISSION` is the last step rung; `rung` of nine changes is still -1; new: `table` for the eight cases of its three facts, `gatherFallsBack` for readings made by hand (x86 at two lanes is the host's own answer; `aarch64` with `sve`, without it, and with a list not read) |
| `VarkaBatchArgsSuite.theFormSizesTheProgram`, `VarkaChronoZoneSuite`, `VarkaEmitterZoneSuite` (`forms()` and the cap), `VarkaLocalLineSuite` (`forms()`) | over the step forms alone, by a list `VarkaZoneLadderSuite` and they share: `RUNGS` without `TABLE` |
| `VarkaEmittedBytesSuite`, "every rung of the ladder emits every zoned shape" | a shape with a node of local times is left out under `TABLE` |
| `VarkaEmitterBudgetSuite`, the product of `RUNGS` and the local time nodes | without `TABLE` |
| `VarkaBatchArgRunnerSuite`, "the least form that covers it": nine changes | served, on rung 3, where the host's flag is false; declined where it is true. The test of a session at two lanes and that of local times still decline, unchanged |
| `VarkaKernelEvaluatorSuite`, "build no class twice" | one more entry, `Nil`: three small batches never emit the table |
| `VarkaTimestampZoneSuite`: `ladderDeclinesTenYears`, `computedFieldDeclinesTenYears`, `stepsAreTheLimit`, `daysOnAcrossTheChanges`, part b's `covered` | the first two are served, renamed, where the flag is false; the next two are over the step forms; `covered` knows the ladder. The helpers of the two casts to `TIMESTAMP` and of `ts` plus days read a local time: under the ladder their limit is the steps of `ADMISSION`, not of the last rung, which has none |
| `VarkaTimestampZoneQuerySuite`, the metrics' test | `numZoneFormBatches[TABLE]` is 0 for its three batches |
| `VarkaTimestampZoneQuerySuite`, "a null under an old default takes that batch to the row engine by name" | its batch spans 1970 to 2021, which the table covers: the default becomes one of 1890, so the test still holds the decline by name on every host; and a second query with the default of 1970 is served by `TABLE` where the flag is false. Its line in `skips.tsv` goes, with one from the count in `accepted.tsv` |

A test whose answer follows the host asserts both sides, by `gatherFallsBack`, and skips on neither.
The table above is from reading, with no run. The rule for a test it lacks: a decline under the
ladder of more than eight changes, inside 1900 to 2100, over instants alone, becomes served or
declined by the host's flag. A test of a forced step form, of a local time, or of the ends of a long
stays as it is. Any other test that turns red is a stop.

**New tests.**

| suite | test | the failure only it catches |
| :--- | :--- | :--- |
| `VarkaZoneTableSuite` | the kernel over the table of each set of rules of `VarkaChronoZoneFixtures`: one instant of every bucket, in no order, and a microsecond each side of every change, as one batch, against `java.time` | a bucket read rightly by `toLocal` and wrongly by a gather, in a zone no other test takes |
| `VarkaBatchArgRunnerSuite` | under the ladder, one task: a year, ten years, a week, ten years take rungs 1, 3, 0, 3; the table's class is looked up once | a ladder that stays on the table, or builds it for each batch |
| the same | under the ladder ten years with a live row of July 2100 decline, and four years across 2100 are served by steps | a batch outside answered from a clamped bucket; a table asked for before the steps |
| the same | a kernel of a `ToLocal` and a `ToInstant` over ten years declines by `batch-args`, and `emissionFailures` is 0 | a ladder that asks the plan for a form it refuses |
| the same | a zone with no table: ten years decline by `batch-args`, a year is served | a table's kernel run over zeros |
| the same | with an emission that fails, ten years take the row path twice, one emission failure and no `batch-args` are counted, and a week is served | a failed table that takes the other forms with it, or that is counted as a decline |
| the same | while `STEPS_2` is cold and the table is warm, a year waits | a year that runs on the table |
| `VarkaTimestampZoneQuerySuite` | ten years of `America/Los_Angeles` in no order, one row in ten null, `hour`, `minute`, `second` and `CAST(ts AS DATE)`: Spark's rows; no batch declines and `numZoneFormBatches[TABLE]` counts each, or, where the flag is true, each declines | G2's item 2; a metric that is registered and never counted |

**Planted faults**, run and reported as in part b:

| fault | must fail |
| :--- | :--- |
| `TABLE` before `STEPS_8` in `RUNGS` | `VarkaZoneLadderSuite`; the runner's sequence of rungs |
| `table` that ignores `gatherFallsBack` | the eight cases, on any host |
| `covers` with `<=` at `LIMIT` | part a's test of `covers` |
| `takeTable` without `insideTable` | the July 2100 test, on rows an hour off |
| `readsLocalLine` always false | the mixed kernel's test: one emission failure, and no `batch-args` |
| `kernelReady`'s loop taken to the last kernel | the test of a warm table beside a cold `STEPS_2` |

**What GitHub runs.** Build at 256 or 512 bits, by the runner, with the baselines' queries suites,
which fail if step 6 is wrong; the option matrix; and `Varka width audit` on Arm. No workflow runs
these suites at two lanes on x86: there the eight cases of `table` stand for the host, and part d's
128-bit run is the first to meet it.

**Generated files owed:** none may move, by point 1. The committed results of the two baseline
classes keep ten-year sections that timed the fallback; row 691 runs those classes again.

**Size.** Main code 120, tests 340, the baselines 25, docs 35, plans 40: about 560. **Cut line:**
above 900, the every-zone kernel test goes to part d.

**Done when** Build and the matrix are green, ten years decline no batch where the flag is false,
and the Outcome holds the time of the every-zone test. **What row 684 owes this row,** since its
sweep is not built: `TABLE` among the forms its sweep, property suite and planted faults run, by the
test of the form that part b's `covered` has. **Not here:** no change to a step form, no new status,
no table of the local line (row 693), no threshold (row 691).

### 5.4 Part d: the measurement and the close

Title `[VARKA-686] Measure the packed table against three gathers and the steps`; branch
`varka-686d-measure`. About 320 counted lines. Needs parts c and e. The lead dispatches the timed
runs; a builder commits what comes back.

**B0.** With `B=sql/catalyst/src/test/java/org/apache/spark/sql`: `ls
$B/VarkaZoneTableBenchmark.java` fails; `grep -c 'DRY_RUN_PROPERTY = "varka.bench.dryRun"'
$B/VarkaBenchmarkBase.java` and `grep -c 'TABLE(-1)' $V/VarkaEmitOptions.java` print 1.

**Steps.**

1. `$B/VarkaZoneTableBenchmark.java`: new, a Java class over `VarkaBenchmarkBase`, modelled
   on `VarkaLongLaneBenchmark`: the sections and data sets of section 7, the reference's zone
   data, the sanitizer off. The arm of three arrays is the probe's loop `ZoneForms.table`;
   the packed arms are the 14 calls of 4.3, with the whole batch's indices first and with
   calls 1 to 6 beside the gathers. Each arm's rows are checked against
   `VarkaZoneTable.toLocal` before it is timed. Where the host's flag (4.7) is true the
   `TABLE` kernel sections print that, untimed; the `TABLE_SCALAR` sections run everywhere.
2. The dry run (command 1), on the laptop. Then the lead dispatches, at both widths:

        gh workflow run benchmark.yml --repo vecbricks/varka --ref master -f pr=<n> -f create-commit=false -f class=VarkaZoneTableBenchmark -f jdk=25 -f expected-cpu="AMD EPYC 7763"
        gh workflow run benchmark.yml --repo vecbricks/varka --ref master -f pr=<n> -f create-commit=false -f class=VarkaZoneTableBenchmark -f jdk=25 -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16

   A run on another CPU is dispatched again. Commit both widths' results and provenance
   files under `sql/catalyst/benchmarks/`. A ratio under 1.3 is run again and read by
   minimums (`python3 dev/varka_bench_diff.py --within <file> --ab "<A>" "<B>"`).
3. `sql/varka/skills/vector-api-and-width.md`: a new `##` section on the index-map gather of
   a long array: its `int[]`, its second int species and the census, its index check, two
   lanes, SVE, the whole batch's indices first, and the measured losses of 4.1 with their files.
   Then `python3 dev/varka_toc.py SKILLS.md --from sql/varka/skills`.
4. This file's section 11 with every prediction scored, and row 686's line: `**Done**`.

**Commands.**

    flock "$VARKA_HEAVY_LOCK" build/sbt -batch "project catalyst" 'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' "Test/runMain org.apache.spark.sql.VarkaZoneTableBenchmark" > target/dry-686.log 2>&1; echo $?   # 0
    grep -c 'Exception' target/dry-686.log                                                    # 0
    python3 dev/varka_plan_lint.py --check --offline; python3 dev/varka_push_check.py         # both exit 0

**Done when** the dry run passes, both widths' results are committed, and each prediction of
section 7 has a score. **Not here:** no timed run on a shared laptop, no change to main code
and no threshold (row 691's), no number in a document that no results file holds.

### 5.5 Part e: the form with no gather, `TABLE_SCALAR`

Title `[VARKA-686] Read the zone table by one load a lane where no gather compiles`; branch
`varka-686e-scalar`. About 330 counted lines. After part c and before part d, which measures it. It
was in part b until 29 December 2026 (5.2, point 7). This is an outline and not yet a sheet: its B0,
steps and cut line are written when part c is built. Its price beyond the code is a second arm of
the matrix that runs every test.

- **The form** is 4.7's: the bucket table, read by `VarkaZoneTable.toLocal` for each lane.
  `vechrono` has measured two shapes of it. At two lanes `TableLookup.offset` puts lane 0 in by
  `broadcast` and lane 1 by `withLane`: 1.5 to 1.7 ns a value on an EPYC 9V74 at 128 bits, against
  about 16 for `java.time`. Going through a `long[]` costs 3.6 to 3.7
  (`all-forms-128bit-2-epyc9v74-2026-12-25.txt`). *Taken:* the first shape, for every lane count:
  `broadcast` of lane 0, then `withLane`. It needs no array.
- **Files.** `VarkaEmitOptions`: `TABLE_SCALAR(-1)` after `TABLE`. A method `ZoneForm.table()`, true
  for both, in place of each `== TABLE` of parts b and c but the ladder's: `count`, `neutral`,
  `Slots.plan` (no spill), the plan's refusal, `Kernel.table`.
  `VarkaZoneLowering.emitToLocalTableScalar`, with `laneCalls` of twice the baked lane count.
  `VarkaKernelPlan.of`: with no baked lane count the form is refused as a per-lane call is,
  `Kind.MATH_CALL` with a text of its own.
- **Tests.** Tests 8 to 13 and 16 of part b take both table forms; `VarkaTimestampZoneSuite` runs it
  through `ZoneForm.values()`; test 14 runs it on every host, for a lane read that boxes. Planted
  fault: lane 0's value in every lane (test 8). The matrix gains the arm `zoneForm=TABLE_SCALAR` and
  as many skip lines as `TABLE` has.
- **Not here:** no rung. Row 691 puts it on the ladder at two lanes on x86 if its kernel beats the
  row path (P12), and the library's numbers say to expect it.

### 5.6 Part f: the index map of a plain column

Title `[VARKA-686] Write a column's gather indices before the loops, in an index map`; branch
`varka-686f-index-map`, on part c. The owner's answer of 30 December 2026 (section 9). Parts b and c
stay as built: theirs is the form a computed operand keeps.

**The design.**

1. **What it is.** For each row, twice its instant's clamped bucket: calls 1 to 6 of 4.3, stored for
   the whole batch. The bodies keep the other eight calls, and gather by the map at the row they are
   at. `VarkaZoneIndexMap` has the layout, the pass and the growth, in one class.
2. **Where it lives: at the tail of `scalarArgs`,** the `int[]` that every `run` has. So there is no
   new parameter, which 4.1 rejects for the table. Map `m` starts at
   `numLiterals + m * (rows + 64)`. The int literals before it, which a kernel of two lanes reads,
   stay where they are. A map belongs to a column, so its bucket is the same in every zone's table.
3. **Who owns it: the runner.** Its array is made at the first batch and again only for a longer
   one, in `fill`, outside the kernel. The kernel says how long it must be,
   `VarkaFusedKernel.scalarArgsLength(rows)`, 0 for a kernel with no map. The callers that are no
   runner ask the same way through `VarkaZoneIndexMap.fit`: the warm-up, whose calls run more rows
   than a short batch has, the replay and the tests.
4. **Who writes it: the kernel's driver,** by a call of `VarkaZoneIndexMap.write` for each column,
   after the empty batch and the all-null shortcut and before the first loop or stage. A pass in
   the runner would have to be repeated by every other caller. It is hand-written vector code over
   the column's memory, as the range pass is (`LongRangeOps`), at the preferred width whatever
   width the kernel has. Each store is a whole int vector whose upper half the next one covers.
5. **Null rows** are read as any other. The clamp keeps the entry of any long inside the table, and
   part a's proof is of that arithmetic. So the pass takes no validity and no mask.
6. **The epilogue** gathers a whole vector of indices for its few rows. The 64 entries past the rows
   are zeros, more than any long vector has lanes, so it reads the first bucket for lanes nobody
   keeps, and the last store of the pass has room.
7. **Several zone nodes.** Two over one column, in two zones, share one map; two over two columns
   have two. A plain and a computed operand in one kernel: the first by its map, the second by its
   spill, and a body has the spill only for a computed one.
8. **Method groups.** Every loop, stage and epilogue works out its maps' starts from `length` once,
   as it does its segments, so the driver hands nothing on.
9. **What the sanitizer and the allocation test see.** The pass takes the column through
   `VarkaSegments.memory`, so the sanitizer checks the address and the bytes. The map is a Java
   array, whose bounds the JVM checks. The test's array is made before its calls, so a pass whose
   vectors box shows as bytes a row.
10. **The option: `zoneIndex`, `MAP` by default or `SPILL`,** read only under a table. Both are run
    against each other in every kernel test, and by the benchmark.

*Taken from `vechrono`:* nothing. The library spills one lane group, in the caller's scratch.

**Tests, and the fault that each one catches.**

| test | fault |
| :--- | :--- |
| every kernel test of `VarkaZoneTableSuite` and of the lanes' suite, in both forms | a gather at the wrong row of the map; an epilogue that starts at 0 |
| the map at every length, over the ends of a long, after 42s | a store over a literal or over the next map; a tail row left out |
| one map for a column in two zones, two for two columns, one beside a computed operand, none for a computed one; the rows of each, in one loop and in a loop an output | two columns that read one map; a body that looks for a map it has none of |
| `fit` | an array made for each batch; a literal lost |
| the allocation, in both forms | a pass that boxes |
| the loop's pin: 14 calls and 246 bytes by the spill, 8 and 210 by the map | indices worked out twice |
| the runner: batches of 65, 1001, 3, 1001 and 64 rows | an array that does not grow, or grows again |
| the warm-up of a map's kernel on 5 rows | a copy too short for its calls |

**Planted faults,** on a scratch branch: the start of map `m` without `m *` (two columns); the map's
gather without the row (every length past one lane group); `fit` left out of the warm-up; the fill
of the 64 zeros left out (the map's own test).

**The comparison** is `VarkaZoneIndexBenchmark`, one class for one dispatch a width, and its last
section is the map's median over the spill's: one zone and two, over ten years and over the whole
table. Its kernels do nothing but the local time, so it shows the most that the map can gain. The
laptop's loops said 0.92 at eight lanes and 0.95 at four. **If a runner says 1 or more at both
widths, the owner hears it, and the default becomes `SPILL`.**

**What it would take in row 693.** Its table of local times has an origin of its own, so `write`
takes the origin as a parameter, and a column read by both kinds of node needs a map for each. Only
the cast of a `TIMESTAMP_NTZ` column reads a plain column. The cast of a `DATE` is over its
midnight and a sum of days over a sum, both computed, so they spill.

**Generated files owed:** none may move: the defaults emit no table. **Done when** Build and the
matrix, with its arm `zoneIndex=SPILL`, are green, and the comparison is run at 256 and 512 bits.

## 6. Tests, proofs, fuzzing and coverage

Written on 26 November 2026. For parts b and c the tables of 5.2 and 5.3 replace it: the index map
is gone, and the suites of row 684 take the table when that row builds them.

| suite | language, module | what it holds | the failure only it catches |
| :--- | :--- | :--- | :--- |
| `VarkaZoneTableSuite`; `VarkaZoneTableLanesSuite` | Java, catalyst, JUnit 5 | the packing, the index, the reference's table against `java.time` in every set of rules; both forms' kernels over hand tables, null rows over storage outside the table, the pins, the allocation, the map's length check; the kernels at lane overrides, apart | a clamp or a packing that is wrong where no real zone shows it |
| `VarkaZoneArgsPropertySuite`, extended | Java, JUnit 5, catalyst | random zones, ranges and instants through the fill and the kernels of both table forms | a range the sweep's windows do not hold |
| `VarkaZoneSweepSuite`, extended | Java, catalyst | `TABLE` beside the step forms at every change from 1900 to 2100 at one second; every bucket in one batch; both ends of the range | a zone whose table differs from `java.time` |
| `VarkaZonePlantedFaultSuite`, extended | Java, catalyst | three broken tables | a sweep that cannot fail on a table |
| `VarkaBatchArgRunnerSuite`, extended | Scala, sql/core | the table written once a runner, the map grown to the longest batch, the declines, the all-null batch, the warm-up and the reproduction | a stale, shared or overwritten table, which no fallback catches; a map of the wrong length |
| `VarkaTimestampZoneSuite`, extended | Scala, sql/core | ten years in no order under the ladder, at each host kind | the row's done-when |
| `VarkaOperatorCensusSuite`, four cells | Java, catalyst | the gather and the int `MIN` as C2 compiles them, alone and beside an int gather | a gather that allocates on this JDK |

- **Proof:** `zone_bucket.smt2` (4.10), rendered from `VarkaZoneTable`'s constants.
- **Memory:** the suites run with the memory sanitizer, which does not see an array (fact
  10). The clamp, proved for every long, keeps a null row inside the table; the JVM's own
  check shows a missing clamp, since test 9 puts the table at the array's end.
- **Fuzzing** (of row 684's part to come: the fuzzer has no draw of a zone node yet): the IR fuzzer
  draws its options from `VarkaEmitOption.TABLE`, so from part b on it draws both table forms, fills
  them through `VarkaZoneKernels`' filler and compares with `VarkaReference`; a batch outside the
  table counts as declined. The Spark fuzzer draws the session zone, and the ladder picks the form.
  The matrix gains both forms.
- **Coverage and mutation:** `dev/varka_gen_coverage.sh` must show every branch of
  `VarkaZoneTable` and of the three new lowering methods reached. `dev/varka_pit.sh` reaches
  the lowering through `VarkaIrFuzzSuite`; the planted faults stand for the rest.

## 7. Measurement

`VarkaZoneTableBenchmark` (part d): batches of 4096 instants in no order, no nulls,
`America/Los_Angeles`; on the AMD EPYC 7763 runners at 256 and at 128 bits; the laptop adds
512 when it is idle. The control, listed first, is `java.time` a row. Data sets: 297 days (2
changes), 1389 days (8 changes), ten years (20 changes, 574 buckets, about 9 KB of the packed
table), and 1900 to 2100 (every bucket, 183712 bytes).

| A/B arm | sections |
| :--- | :--- |
| the packed table against three gathers, and the whole batch's indices against indices beside the gather, hand-written loops | "three arrays, three gathers", "packed, indices beside the gather" and "packed, indices of the whole batch", each over ten years and over 1900 to 2100 |
| a few kilobytes against the whole table | the same six sections, and "kernel TABLE" over ten years and over 1900 to 2100 |
| scalar loads against the control and against the gathers | "kernel TABLE_SCALAR" over ten years, at each width |
| the table against the steps, in kernels | "kernel STEPS_2" and "kernel TABLE" over 297 days; "kernel STEPS_8" and "kernel TABLE" over 1389 days |

**Predictions, registered on 26 November 2026, before any run of a kernel or of a runner's
CPU.** P5 to P7 and P12 were set after the second probe (section 2).

| # | prediction | scored by |
| ---: | :--- | :--- |
| P1 | the census reads `long.gather`, `int.MIN` and both two-species cells `I` with no allocation at 512 and at 256 bits on the laptop, and `long.gather` `F` at 128: yes | part a, command 2 |
| P2 | `zone_bucket.smt2`: 16 checks, each solver under 2 s for the file | part a, `dev/varka_prove.sh` |
| P3 | `loopDense0` of `(toLocal:0 col:0:long)` under `TABLE` at eight long lanes: 8 lane calls, no `VectorMask` call, between 170 and 240 bytes | part b's pin |
| P4 | no existing shape's emitted bytes move in parts a to c: yes | each part's `git diff --exit-code` |
| P5 | at 256 bits on the EPYC 7763, over ten years, the loop with the whole batch's indices costs less than the loop with the indices beside the gather: yes (0.829 against 0.871 on the laptop at four lanes); and the packed loop costs from 0.9 to 1.1 times the three-gather loop (0.871 against 0.882) | the first A/B arm |
| P6 | at 256 bits, over 1900 to 2100, the packed loop costs at most one and a half times its own cost over ten years | the second A/B arm |
| P7 | at 256 bits the `TABLE` kernel loses to `STEPS_2` at 2 changes: yes; at 8 changes it costs from 0.8 to 1.3 times the `STEPS_8` kernel, so this row moves no threshold. At 512 bits on the laptop `TABLE` loses to `STEPS_8` at 8 changes, as 0.621 against the probe's 0.289 says | the third A/B arm |
| P8 | a zone's table is 183712 bytes, 22964 longs, a runner and a zone node; a reproduction file with one table is under one megabyte | part b's runner tests |
| P9 | ten years in no order under `America/Los_Angeles` decline no batch at 256 bits and on the Arm runner, and every batch at 128 bits on x86 | part c's Spark test |
| P10 | test time: `VarkaZoneTableSuite` under 10 s; the sweep grows by under 3 s on the laptop; the seven runner tests add under 15 s | the suites' reported times |
| P11 | four pull requests, none over 850 counted lines | `python3 dev/varka_msg_check.py size` |
| P12 | at 128 bits on the EPYC 7763 the `TABLE_SCALAR` kernel over ten years costs less than the control, `java.time` a row: yes, by under two times. Whether the kernel of `hour(ts)` then beats Spark's row path, and the form goes on the ladder at two lanes, is row 691's to measure | the last A/B arm; row 691 |

**What the sheets of 29 December change in them.** The numbers stay as registered, and part d scores
them with these notes. P3: the indices are worked out in the body, so the pin is 14 lane calls, not
8, and more bytes. P5: its loops are still timed; the kernel is now the slower of the two by its own
prediction. P7: there is no threshold to move. P11: five pull requests. P12: part e's form.

P10 was set after reading `python3 dev/varka_calibration.py`: a JUnit class with no session
predicted at 5 s took 0.15 s (VARKA-328), the calendar sweep predicted at 20 s took 1.5 s
(VARKA-281), and a new sql/core suite's tests took 8.4 s (VARKA-244).
P5 to P7 and P12 rest on the laptop's probes: no results file has the EPYC 7763's gather.

## 8. Who builds it

`m9/PLAN.md` 1.4 has rows 682 to 692 built at full strength, and so is every part here: a
slip in the emitter's slots, the index pass or the runner's fill is a wrong answer that no
fallback catches. Part d is the lead's dispatches. No part serves G5.

## 9. Risks

1. **The gather boxes, or makes an int gather box** (fact 6: the record says it can). Part a's
   census cells and part b's test 14 hold it, and the gate of 5.2 stops the row before any kernel is
   built. The lever is `TABLE_SCALAR` at every width (4.7); the owner decides.
2. **Row 685 is built otherwise than `VARKA-657.md` 3.5 says:** part c's B0 and its stop.
3. **A table overwritten, never written, or loaded as 22964 locals:** `neutral`'s guard, the
   runner's tests of an all-null batch and of a zone with no table, and the bytes' pin (4.4).
4. **A spill that is read after another node has written it:** each node gathers twice right after
   its store (4.1); tests 8 and 10. With the JVM's index check switched off, the clamp and checks 2
   to 4 of the proof hold.
5. **Memory:** 183712 bytes a runner and a zone node, the same again during a warm-up, a
   table of text in a reproduction file (P8). A Java array is
   aligned to 8 bytes, so a bucket can lie across two cache lines; section 7 prices it.
6. **Newer zone data with two changes inside 2^39 microseconds:** `pack` answers false and
   the zone's batches decline; test 5 and the runner's wrapper test hold it.
7. **G2's item for the casts and the sum** needs row 693's table of the local time line
   (4.9). Until then those batches over ten years decline.
8. **The runners differ from the laptop.** The table starts at 9 changes until row 691 measures. The
   whole-batch gain that is given up is a ratio under 1.1; P5 scores it. A host with no gather that
   the flag does not name is right and slow, and test 14 fails on it in CI.
9. **A forced table arm breaks tests that assert a decline:** part b gives each
   its line in `skips.tsv`, and any other failure is a stop.

**Decided by the owner on 26 November 2026.** The table of the local time line is a new
row, 693, after row 690 (4.9). After the second probe: the runner owns an index map of the
batch's length, the kernel writes the whole batch's indices before its gathers (4.1), and a
host with no gather gets scalar loads, on the ladder when row 691 has measured them (4.7).

**For the owner, since the sheets of 29 December depart from that decision in one point.** The index
map of the batch's length is not built; the indices are spilled beside the gather (5.2, point 1).
*Options:* (a) the spill for every operand, which is the default the sheets have, at a measured loss
of 5 to 8 percent in the laptop's loops; (b) the map for a column operand and the spill for a
computed one, two lowerings, a new argument of the kernel, and about 250 lines. *Recommended:* (a),
and (b) only if part d shows a loss in a kernel that matters. The scalar loads stand, in a part of
their own (5.5). Answered on 30 December 2026: (b), both: the whole-batch index map for a plain
column, the spill beside the gather for a computed operand. Part f (5.6) builds the map.

## 10. The house rules that bind this row

From `sql/varka/AGENTS.md` and `BUILD_SHEETS.md`, those a builder here is likeliest to break:

- "never introduce a second species of a lane type" (`skills/vector-api-and-width.md`). The
  lowering converts into the int species of the kernel's own width; only the JDK's gather
  uses the half-width one, and part a reads what that costs.
- "No allocation, streams, lambdas or boxing on a path that runs per batch or per row." The
  table is written when a runner is built, and the spill is the thread's own (4.1).
- "A new bounded lowering comes with its proof file": `zone_bucket.smt2` merges before the
  kernel. A switch over an enum has no `default`: `laneCalls`, `emitToLocal`, `count`.
- A new catalyst suite is JUnit 5 under `@VarkaSuite`, each test with a `@DisplayName`,
  from `VarkaMatrixRuns.BASE`; a pin of emitted structure takes `PinsDefaults`. No generated
  file is edited by hand, `operator_census.json` among them. ASCII only.

Do not: add a table for a local time; add a threshold of changes; add a table form to
`pinnedArms`; put `TABLE_SCALAR` on the ladder; allocate in a kernel; pass a table
as a new parameter of `run`; map the table as a segment; run a timed benchmark beside other
agents; push, open a pull request or dispatch a workflow.

## 11. Outcome

To be written when the row closes.

### Part a, built on `varka-686a-zone-table`, 29 December 2026

`VarkaZoneTable`, `VarkaZoneData.toLocalTable` with the reference and the production data,
`zone_bucket.smt2`, the suite and the four cells of the census. Nothing calls the table yet.

- **The proof holds** under both pinned solvers: 16 checks, z3 0.06 s and cvc5 0.06 s on the
  laptop (P2). Under `QF_NIA` cvc5 answers `unknown` for two of them, so the logic is `ALL`. The
  committed file was rendered by a translation of `zoneBucket()` to Python, which gives
  `zone_fold.smt2` byte for byte from `zoneFold()`; `VarkaProofFilesSuite` compares it in CI.
- **A fact the port brought out:** the only bucket that starts at a whole second is the first,
  since 2^39 microseconds is a whole number of seconds only 15625 at a time. So no zone changes at
  the first instant of another bucket, and the test of that case gives `pack` the change itself.
- **The four cells**, read from run 52610079092 of `Varka width audit` on 30 December 2026: all as
  this plan expects. On an EPYC 9V45, `int.MIN`, `long.gather`, `long.gather_then_int` and
  `long.int_then_gather` are `I` with 0.0 bytes a row at 512 and at 256 bits; at 128 bits `int.MIN`
  is `I` and `long.gather` is `F`, 120 bytes a row. On the Arm runner, which has SVE, both are `I`.
  The files are `results/VARKA-686-census-52610079092-x86_64.json` and `-aarch64.json`.
- **Owed:** `operator_census.json`, on the laptop; the
  three planted faults, which need a JVM.

### Part b, built on `varka-686b-kernel`, 30 December 2026

The kernel of `ToLocal` under `zoneForm=TABLE`, the refusal of the nodes of local times under it,
the slots, the table written once when a runner is built, and the decline of a batch outside the
table. Nothing chooses the form yet. It is written without a JVM, so nothing here has run.

- **Test 15's bytes: 246** for `loopDense0` at eight long lanes, worked out by hand from the
  lowering; the same count by hand gives the committed 202 bytes of two steps by blends. A run that
  finds another number is read before the pin moves.
- **Skip lines: 22, not the 45 of the estimate.** `VarkaCoverageSuite` compiles under
  `VarkaMatrixRuns.CREDIT`, which no arm changes, and `VarkaCoverageDifferentialSuite` runs the
  first row of each family, which reads no local time, so neither has a line. The test of the
  verbose `EXPLAIN` has none: the host's rule declines the tree while it is built, before the plan
  is asked. One test that 5.2 lacks has a line, `VarkaFamilySwitchSuite`'s of each family's rows.
- **Owed:** the four cells of part a, before this part is opened; Build; the option matrix with its
  arm `zoneForm=TABLE`; the six planted faults of 5.2, on a scratch branch.

### Part c, built on `varka-686c-ladder`, 30 December 2026

The table is the ladder's last form: a batch that no form of steps covers takes it where the host
compiles a gather, the kernel reads instants alone and the batch lies from 1900 to 2100. It is
written without a JVM, so nothing here has run.

- **What it does for item 2 of `PLAN.md` 1.2 (G2).** Ten years of instants in no order decline no
  batch for `hour`, `minute`, `second` and `CAST(ts AS DATE)`. **What stays for row 693:** the casts
  of a `TIMESTAMP_NTZ` and of a `DATE` to `TIMESTAMP`, a sum with a day or more, and a field in the
  same kernel as one of them. All read local times, which have no table, and stop at eight changes.
- **Two things 5.3 lacks.** The baselines' queries suites also run their sections in a session that
  refuses two-lane conditions, which has no table: `refusing` gives the ten years of every fused
  form the check `ALL_FALL_BACK` there, and the fields' class calls it now. And the compiled table
  beside a cold `STEPS_2` is asserted on a host with no gather too, where the ten years decline.
- **Skip lines: 21,** one fewer than part b's, as 5.3 has it.
- **Not moved, and now short of the truth:** the note of `hour(ltzy)` in the coverage table says "up
  to eight steps a batch". It is rendered into `coverage.json`, so its text changes with the next
  change that renders the table.
- **No default moves,** so no `Default run:` line is owed. What `LADDER` does moves for the ten
  years of the four forms, at 256 and 512 bits and on Arm with SVE; at 128 bits on x86 nothing
  moves. The sections are those of `VarkaTimestampFieldsBaselineBenchmark` and
  `VarkaTimestampCastsBaselineBenchmark`.
- **Owed:** Build; the option matrix; the six planted faults of 5.3; the time of the every-zone
  kernel test.

### Part d, its first two runs, 31 December 2026

`VarkaZoneTableBenchmark`, merged as `ab6ba314838`, has run once at 512 bits and once at 128, on
that commit. The files are `results/VARKA-686-gathers-xeon8573c-results.txt` (run 53037976027) and
`results/VARKA-686-gathers-xeon6975p-128bit-results.txt` (run 53037985247), each with its provenance
file; `results/VARKA-686-gathers-scored.txt` has the ratios. The two CPUs differ, so no number of
one run is compared with one of the other. Every arm gave `java.time`'s rows in both.

**512 bits, Xeon 8573C,** nanoseconds a row; nothing but `java.time` allocates. The kernels are the
emitter's defaults, so `TABLE` writes the whole batch's indices first (`zoneIndex=MAP`):

| arm | 297 days | 1389 days | ten years | 1900 to 2100 |
| :--- | ---: | ---: | ---: | ---: |
| `java.time` a row | 19.12 | 21.41 | 22.23 | 34.12 |
| three arrays, three gathers | | | 1.02 | 1.48 |
| packed, indices beside the gather | | | 0.99 | 1.09 |
| packed, indices of the whole batch | | | 0.96 | 1.35 |
| kernel `TABLE` | 0.92 | 0.95 | 0.69 | 1.08 |
| kernel `STEPS_2` | 0.21 | | | |
| kernel `STEPS_8` | | 0.39 | | |

- **The packed table against three gathers.** Over ten years it reads 0.97 of their time with the
  indices beside the gather and 0.95 with the whole batch's first, inside each other's readings.
  Over the whole table it reads 0.74 with the indices beside the gather, whose slowest reading is
  below the three gathers' fastest, and 0.92 with the whole batch's first, where the readings
  overlap. Only the 0.74 is far enough from 1 for one run to state it.
- **The indices of the whole batch first** read 0.97 of the time over ten years and 1.24 over the
  whole table in these loops, and the readings overlap both times. In a kernel the question is part
  f's.
- **The steps stay cheaper where they cover a batch.** The `TABLE` kernel takes 4.41 times `STEPS_2`
  at 2 changes and 2.46 times `STEPS_8` at 8, so nothing here asks to change the ladder's order.
- **Not explained:** the `TABLE` kernel costs more over 297 and 1389 days than over ten years, 0.92
  and 0.95 against 0.69, and the readings do not overlap. And it takes 0.72 (ten years) and 0.80
  (the whole table) of the time of the loop written by hand to the same design, again with no
  overlap. So the loops compare layouts with each other and do not say what a kernel costs.

**128 bits, Xeon 6975P-C held to them by `-XX:MaxVectorSize=16`:**

| arm | ns a row | over `java.time` | bytes allocated a row |
| :--- | ---: | ---: | ---: |
| 297 days: `java.time` a row | 14.42 | 1.00 | 16 |
| 297 days: kernel `STEPS_2` | 29.99 | 2.08 | 232 |
| ten years: `java.time` a row | 17.09 | 1.00 | 16 |
| ten years: three arrays, three gathers | 96.29 | 5.63 | 572 |
| ten years: packed, indices beside the gather | 66.90 | 3.91 | 428 |
| ten years: packed, indices of the whole batch | 68.21 | 3.99 | 428 |

- **The kernel `STEPS_2` is slower than `java.time` here, and allocates.** Both turn an instant into
  local time and do no more, so this is no reading of a query: the probe's `hour` with two steps
  took 15.790 ns at two lanes against 25.444 for `java.time`, by
  `sql/varka/spikes/zone-offset/results/kernels.txt`. Batches reach this form on such a host. What
  to do about it is row 689's question, "Zone steps at two lanes", and no fix is drawn from it here.
- **The gathers lose at two lanes,** as 4.7 expected. Over 1900 to 2100 they take 3.67, 2.61 and
  2.64 times `java.time`'s time, in the order of the table.
- **Not timed, since no batch reaches them on this host:** `TABLE`, because C2 compiles no gather of
  longs at two lanes, and `STEPS_8`, because the ladder stops at `STEPS_2` where the masks of two
  longs fall back to Java (`VarkaZoneLadder.widest`). The masks of `STEPS_2` fall back there too.

**The predictions of section 7.** None of the four that part d scores has a score yet. P5, P6 and
most of P7 are about 256 bits on the EPYC 7763, the rest of P7 is about the laptop at 512, and P12
is about `TABLE_SCALAR`, which is not built. The nearest readings, at 512 bits on another CPU:

- P5 has the loop with the whole batch's indices cost less than the one with the indices beside the
  gather: 0.97 here, inside each other's readings. And it has the packed loop at 0.9 to 1.1 of the
  three gathers' time: 0.95 and 0.97 here.
- P6 has the packed loop cost at most one and a half times as much over the whole table as over ten
  years: 1.10 with the indices beside the gather, 1.41 with the whole batch's first. It speaks of
  the loop. The `TABLE` kernel, which the same A/B arm of section 7 names, reads 1.56.
- P7 has the table lose at 2 changes, as it does here. At 8 changes it has 0.8 to 1.3 times
  `STEPS_8` at 256 bits, and a loss at 512 on the laptop: 2.46 here.

**Left of part d** on that day: the runs at 256 and at 128 bits on an EPYC 7763; the laptop's 512
bits, for the end of P7; the sections of `TABLE_SCALAR`, which wait for part e; the lesson of 5.4's
step 3; and the scores. Each width here has one run, so a ratio under 1.3 is a reading and no claim
(`sql/varka/.agents/measurements.md`). The files are in `results/` and not in
`sql/catalyst/benchmarks/`, where 5.4 puts the EPYC 7763's.

### Part d at 256 bits, 1 January 2027

`VarkaZoneTableBenchmark` on an EPYC 7763, the CPU the predictions name, at `aec358b79c6`:
`sql/catalyst/benchmarks/VarkaZoneTableBenchmark-jdk25-runner-epyc7763-results.txt` (run
53116757560). Every arm gave `java.time`'s rows. Nanoseconds a row, medians over the stack depths:

| arm | 297 days | 1389 days | ten years | 1900 to 2100 |
| :--- | ---: | ---: | ---: | ---: |
| `java.time` a row | 24.1 | 25.7 | 26.2 | 32.2 |
| three arrays, three gathers | | | 3.01 | 4.37 |
| packed, indices beside the gather | | | 2.55 | 3.00 |
| packed, indices of the whole batch | | | 2.27 | 2.64 |
| kernel `TABLE` | 1.57 | 1.59 | 1.59 | 1.82 |
| kernel `STEPS_2` | 0.30 | | | |
| kernel `STEPS_8` | | 0.83 | | |

- **The packed table beats three gathers here.** With the whole batch's indices first it takes 0.76
  of their time over ten years and 0.61 over the whole table; with the indices beside the gather
  0.85 and 0.69. No two of these arms' readings overlap. By the house's band of 1.3 the 0.85 is not
  quoted as a gain before a second run.
- **The steps stay cheaper where they cover a batch**: the table takes 5.18 times `STEPS_2` at 2
  changes and 1.91 times `STEPS_8` at 8.
- **The cost over 297 and 1389 days that the 512-bit run could not explain is not seen here**: the
  kernel reads the same there as over ten years.

| # | score, at 256 bits on the EPYC 7763 |
| ---: | :--- |
| P5 | the first half holds: the whole batch's indices first take 0.89 of the other loop's time. The second is wrong: the packed loop takes 0.76 or 0.85 of three gathers' time and not 0.9 to 1.1, so the packing gains more than predicted |
| P6 | holds: 1.17 and 1.16 times for the two packed loops, and 1.15 for the kernel |
| P7 | holds at 2 changes. Wrong at 8: 1.91 times `STEPS_8`, where 0.8 to 1.3 was predicted. What was drawn from it holds: no threshold moves. Its end, 512 bits on the laptop, will not be read, since no Java runs there; a Xeon 8573C read 2.46 |
| P12 | not scored: part e is not built |

**Left of part d:** 128 bits on an EPYC 7763, where the Xeon's run above stands in; the sections of
`TABLE_SCALAR`, with part e; and the lesson of 5.4's step 3. Each width has one run on one CPU.

### Part f, built on `varka-686f-index-map`, 30 December 2026

The index map of a plain column, as 5.6 has it. It is written without a JVM, so nothing here has
run, and both of the loop's pins are worked out by hand.

- **No skip line is added.** The arm `zoneIndex=SPILL` answers alike, and it differs from the
  defaults only where the ladder takes the table.
- **Owed:** Build; the matrix; the four planted faults; `VarkaZoneIndexBenchmark` at 256 and 512
  bits, whose ratio says whether the default stands.

**The comparison, read on 31 December 2026:** it replaces the benchmark in "Owed" above. The map wins
in all eight cases, so by the rule of 5.6 the default stays `MAP`. The last section of each file, the
map's median over the spill's:

| kernel | 512 bits, EPYC 9V45 | 256 bits, EPYC 9V74 |
| :--- | ---: | ---: |
| one zone, ten years | 0.771 | 0.742 |
| one zone, 1900 to 2100 | 0.763 | 0.850 |
| two zones, ten years | 0.684 | 0.725 |
| two zones, 1900 to 2100 | 0.746 | 0.694 |

- **The files,** each of one run: `results/VARKA-686-index-epyc9v45-results.txt` (run 52817104033,
  commit `c16634555da`) and `results/VARKA-686-index-epyc9v74avx512-256bit-results.txt` (run
  52921840369, commit `4371a1a5503`), with a provenance file beside each. The classes of the index
  map, the table and the zone lowering are the same at both commits and in the merged part. Other
  classes of the emitter differ, and the kernels' bytes were not compared.
- **How sure it is.** There is one run a width. In each case the slowest of the map's readings is
  below the fastest of the spill's. The two columns are two CPUs, so they are not compared with each
  other. A size of the gain quoted from the smaller ones, 0.850 above all, needs a second run
  (`sql/varka/.agents/measurements.md`); the rule asks only which side of 1 they are on.
- **Not read:** an EPYC 7763, which has no AVX-512. The 256 bits here are a 9V74 that has it, held to
  32-byte vectors by `-XX:MaxVectorSize=32`.
- The laptop's loops had said 0.92 at eight lanes and 0.95 at four. The kernels here gain more, but on
  other CPUs, so whether the kernel or the CPU makes the difference is not known.

**A second run a width, 1 January 2027.** It corrects "the map wins in all eight cases" above: it
does so in those two runs, and not in every run. The map's median over the spill's:

| kernel | 512 bits, Xeon 6975P-C | 256 bits, Xeon 6973P-C |
| :--- | ---: | ---: |
| one zone, ten years | 1.074 | 0.794 |
| one zone, 1900 to 2100 | 1.100 | 0.793 |
| two zones, ten years | 0.921 | 0.706 |
| two zones, 1900 to 2100 | 0.946 | 0.697 |

- **The default stays `MAP`, by the rule of 5.6**, which asks for 1 or more at both widths. At 256
  bits the map wins in all four cases of both runs. Each width now has the two runs `VARKA-691.md`
  6.2 asks for, so this is final.
- **For the lead: at 512 bits one zone loses on this Xeon**, by 7% and 10%, and the readings of the
  two forms do not overlap. On the EPYC 9V45 the same cases gained 23% and 24%. So at 512 bits the
  CPU decides, and no rule asks for a default by CPU.
- The files are in `sql/catalyst/benchmarks/`:
  `VarkaZoneIndexBenchmark-jdk25-runner-intel-r-xeon-r-6975p-c` (run 53116126254) and
  `-intel-r-xeon-r-6973p-c-256bit` (run 53116135611), both at `7ce4e0dafcf`.
