# VARKA-692: A zone conversion shared across method groups

*Planned on 31 December 2026, before any run. A reader needs this file and `VARKA-657.md` 3.9.*

## 1. Where this came from

`hour(ts)`, `minute(ts)` and `second(ts)` read one `ToLocal`, which a kernel computes once in a loop
method. When a wide projection is split into several method groups, each group computes it again.
VARKA-198 stores the calendar's prefix in one group and loads it in the next. This row asks whether
the same pays for a zone node.

A second copy came with row 686: under the table form each node has its own copy of its zone's
table, 183712 bytes, even when two nodes read the same one.

## 2. The admission check, done

1. **By default the three fields are one group.** Outputs that share a whole node join a group up to
   the fused ceiling, which three fields do not reach. So two groups arise only in a wide
   projection, and what a store could save is bounded by one extra conversion for each further
   group.
2. **Which nodes can read one table.** `ToLocal` reads the table of a zone's instants. `ToInstant`,
   by either rule, and `ToInstantKept` read the table of its local times, whose layout depends on no
   node (`VarkaZoneData.toInstantTable`). A step form's arguments depend on the operand's range in
   the batch, so those cannot be shared.
3. **Where a table's place is read.** The emitter bakes `Program.first` into the class; the runner
   writes the table there once a task, and no batch writes it (`VarkaKernelRunner.fillBatchArgs`
   leaves a table alone). So two programs with one `first` read one table, and nothing else changes.

## 3. The design

### 3.1 The measurement: `VarkaZoneSharingBenchmark`

**Three fields**, under two steps, eight steps and the table:

| arm | what |
| :--- | :--- |
| one group | the default options |
| two groups | the group budget and the fused ceiling lowered to the least value that gives two loop methods, read from the class's bytes; the conversion is computed twice |
| stored | one kernel writes the hour, the minute and the local time, and a second one reads that column and writes the second. This is what a store and a load would do, and one kernel call a batch more |

**Several nodes under the table**: one, two and four `ToLocal` nodes over distinct columns, over ten
years and over 1900 to 2100. In one arm every node names one zone of the kernel. In the other each
names a zone of its own, and all are bound to `America/Los_Angeles`, so that the tables hold the
same data in separate memory.

### 3.2 One table for a zone and a line

`VarkaBatchArgs.layout` keeps one program a node, and under the table form gives the programs of one
zone and one line, instants or local times, the same `first`. `argsLength` ends at the greatest end
of a program and not at the last one's. The runner writes a table that two programs share once. It
is built with the measurement, in a commit of its own that can be taken out by itself. **Taken out
on 1 January 2027, by the rule of 6.1 (9.5).**

### 3.3 What is deliberately unchanged

The store and load for a zone node waits for the numbers. The step forms' arguments stay one a
node.

## 4. Files

`VarkaZoneSharingBenchmark`, over the base class of `VARKA-691.md`'s; `VarkaBatchArgs` and
`VarkaEvaluatorBase` for 3.2, and `VarkaZoneKernels`, whose helper sizes the arguments by the last
program.

## 5. Tests, and what each is for

For 3.2: the layout of nodes that share and of nodes that must not (another zone, the other line, a
step form), which a key without the line or the zone fails; a kernel of two nodes over one table
against the reference; and the runner's one write a table.

## 6. The measurement

On any x86 CPU at its own width and at 256 bits, twice each (`VARKA-691.md` 6.2). Not at 128 bits on
x86: there is no table there, and without AVX512DQ `minute` and `second` stay on the row path.

### 6.1 The rules, written before the runs

- **The store and the load** are built for a form if the stored arm's median is at most 0.90 of the
  two groups' in every run. Otherwise they are declined by name, with the numbers.
- **One table for several nodes** stays if in no run its median is over 1.05 of the separate
  tables', for two and for four nodes over both ranges. It needs no gain in time, since it saves
  183712 bytes a node a task. Otherwise the tables are separate again.

### 6.2 Predictions, registered before the runs

1. Two steps: the store does not pay. It costs a store and a load of eight bytes a row to save a
   conversion of about that price.
2. Eight steps and the table: the stored arm is under the two groups', but not under 0.90 of them,
   because the three fields' divisions are most of the work.
3. Over ten years one shared table and separate ones are level, as each part in use is about 9 KB.
   Over 1900 to 2100 with four nodes the shared table wins by a tenth or more: four tables are 735
   KB, more than a second-level cache of 512 KB.

## 7. Risks

1. The stored arm calls a second kernel, so it reads a little high. A result between 0.90 and 0.95
   is recorded as such and still declines.
2. Two nodes over one table and a third over another: a mistake in `first` reads the wrong zone.
   The tests of section 5 hold such a kernel.

## 8. Sequencing

The class, then 3.2, on one branch over `VARKA-691.md`'s; the runs; then the outcome.

## 9. Outcome

*Both runs of each width are read, 1 January 2027. The rules of 6.1 ask for two changes of code.
Each node has its own table again (9.5); the store and the load are planned (9.4).*

`VarkaZoneSharingBenchmark`, its files `VarkaZoneSharingBenchmark-jdk25-runner-*` in
`sql/catalyst/benchmarks/`. Every row of every kernel was `java.time`'s.

| bits | CPU, file | run | commit |
| ---: | :--- | :--- | :--- |
| 512 | EPYC 9V45, `epyc9v45` | 53116168122 | `7ce4e0dafcf` |
| 512 | Xeon 6975P-C, `intel-r-xeon-r-6975p-c` | 53116998950 | `9defec16f0e` |
| 256 | EPYC 9V45, `epyc9v45-256bit` | 53116176618 | `7ce4e0dafcf` |
| 256 | EPYC 9V74, `epyc9v74` | 53117005653 | `9defec16f0e` |

Between the two commits no emitter of a zone kernel changed. The EPYC 9V74 offered its JVM AVX2
alone, so its run is of an AVX2 host and not of an AVX-512 one held to 256 bits. Its three fields
take about six times the EPYC 9V45's time.

### 9.1 The store and the load

Three fields, nanoseconds a row, and the stored arm's median over the two groups', which the rule
holds to 0.90 in every run:

| form, bits, CPU | one group | two groups | stored | stored over two groups |
| :--- | ---: | ---: | ---: | ---: |
| two steps, 512, 9V45 | 1.07 | 1.28 | 1.28 | 0.996 |
| two steps, 512, 6975P-C | 3.66 | 3.94 | 3.93 | 0.997 |
| two steps, 256, 9V45 | 2.33 | 2.75 | 2.75 | 0.998 |
| two steps, 256, 9V74 | 13.7 | 17.1 | 16.8 | 0.985 |
| eight steps, 512, 9V45 | 1.44 | 2.03 | 1.62 | 0.798 |
| eight steps, 512, 6975P-C | 3.68 | 4.04 | 3.95 | **0.978** |
| eight steps, 256, 9V45 | 3.07 | 4.38 | 3.44 | 0.785 |
| eight steps, 256, 9V74 | 15.2 | 20.2 | 18.4 | **0.911** |
| the table, 512, 9V45 | 3.00 | 4.43 | 2.15 | 0.485 |
| the table, 512, 6975P-C | 4.81 | 7.10 | 4.79 | 0.674 |
| the table, 256, 9V45 | 5.22 | 8.37 | 4.18 | 0.499 |
| the table, 256, 9V74 | 17.1 | 22.6 | 20.1 | 0.889 |

- **Two steps: declined by name.** All four runs are over 0.90.
- **Eight steps: declined by name.** The second runs do not repeat the first: 0.978 and 0.911. The
  second is the case of section 7, risk 1: between 0.90 and 0.95, recorded, and still declined.
- **The table: the store and the load are to be built**, by the rule. All four runs are under 0.90,
  the last by a hundredth only. 9.4 is the plan. By section 2 it serves only a projection too wide
  for one group, over a batch with more than eight changes of its zone.
- **The doubt of the first runs, now narrower.** That the stored arm beats even one group did not
  repeat: 1.00 and 1.17 of its time. That two groups cost more over one than the conversion they
  repeat did: 2.29 ns more on the Xeon, where one node alone takes 0.63, and 5.49 against 1.69 on
  the EPYC 9V74. The rest is not the time of day, which the stored arm computes twice as well, and
  these runs do not say what it is. So what 9.4 saves in a kernel of its own is measured before it
  is on by default.

### 9.2 One table for several nodes

One zone's median over that of a zone each; the rule refuses 1.05 in any run:

| nodes, span | 512, 9V45 | 512, 6975P-C | 256, 9V45 | 256, 9V74 |
| :--- | ---: | ---: | ---: | ---: |
| 2, ten years | 0.989 | 1.000 | 0.976 | 0.984 |
| 4, ten years | 1.016 | **1.098** | 0.989 | 0.981 |
| 2, 1900 to 2100 | 1.004 | 0.966 | 0.998 | 0.961 |
| 4, 1900 to 2100 | 0.944 | 0.953 | 0.842 | 0.741 |

**By the rule the tables are separate again**, which 9.5 says how to do. One case of sixteen is over
the bound, and it is not noise within its run: the least of the shared arm's 512 stack depths, 2.42
ns, is over the greatest of the other's, 2.27.

**What the rule gives up, for whoever decides.** Separate tables cost 183712 bytes a node a task,
and over 1900 to 2100 four nodes then take 19% and 35% more time at 256 bits. The one loss is odd as
well: with a zone each, four nodes take 0.56 ns a node, less than the 0.63 of one node alone, and it
is that arm which is fast. The rule was written before the runs and has no clause for this, so to
keep the shared table is a new decision and not a reading.

### 9.3 The predictions

1. Two steps: holds. The store is level, 0.985 to 0.998.
2. Eight steps and the table, under the two groups' but not under 0.90: **wrong** for the table, in
   all four runs. For eight steps it is wrong on the EPYC 9V45 and holds on the two other CPUs.
3. Ten years level: holds but for the 1.098. Four nodes over 1900 to 2100 a tenth better: holds at
   256 bits, by 16% and 26%, and **wrong** at 512, by 6% and 5%.

### 9.4 The code the rule asks for: a store and a load of `ToLocal` under the table

A plan; nothing is built. The lines are those of `8ba869313d5`, under
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/`.

**Why VARKA-198's own path does not serve as it stands.** It is keyed by a calendar node's date
(`isChrono` in `Slots.loadedPrefixDate`), moves six int vectors a region
(`VarkaChronoLowering.emitPrefixTransfer`, `Analysis.SCRATCH_VECTORS`), and is off in a kernel that
holds both lanes (`mixed()` in `Analysis.planMaterialized`), such as `hour(ts), year(ts)`. What a
zone node leaves is one vector of the driving lane. So it gets one plane of its own in the same
scratch.

**The scope** is `ToLocal`, the one node measured, and the emission whose form is `TABLE`
(`VarkaZoneLadder.emitted`). The emission of the steps does not change by a byte. `ToInstant` and
`ToInstantKept` are left out by name.

| place | what |
| :--- | :--- |
| `Analysis.java` 610, 625 | beside `materialized`, a map `storedLocals` from a `ToLocal` to its producing group, its plane and the groups that touch it |
| `Analysis.java` 1347, `planMaterialized` | fills it before the early return on `mixed()`: the `ToLocal`s that two or more groups reach, the first group the producer. |
| `Analysis.java` 1396, 1401, 1581 | `hasScratch`, `scratchBytesPerRow` and the strip's first plane count one plane for each |
| `VarkaBodyEmitter.java` 449, `emitScratch` | the same planes in the size of the segment |
| `VarkaBodyEmitter.java` 1784 | the stored nodes are cleared for each lane group, as `storedPrefixes` are |
| `VarkaZoneLowering.java` 162, `emitToLocalTable` | in the producer, a store after the add; in a later group, the load in place of the operand, the gathers and the add |
| `VarkaChronoLowering.java` 560, 594 | `emitPrefixTransfer`'s single load and store, with the epilogue's mask, and `emitScratchOffset`, moved where both lowerings reach them and given the lane |
| `Slots.java` 1382 to 1406 | the scratch's local in a body that touches a plane |
| `Slots.java` 1792 and its callers at 760, 1697, 1829, 1892, 2153 | the walks that count uses and live words stop at a loaded `ToLocal`, and visit its operand only for a validity word, as `visitsLoadedDate` (1781) does. No index map is asked for there either |
| `VarkaLoopEmitter.java` 1552, 1704, 1868, and `GroupOps.walk` at 2081 | a `ToLocal` of an earlier group weighs one load and not `VarkaZoneLowering.laneCalls`, so the grouping sees the price it pays |
| `VarkaEmitCost.java` 88, `VarkaEmitMechanism.java` 60 | a feature and two mechanisms for it, as the prefix has |
| `VarkaEmitOption.java` 545, `VarkaEmitOptions.java` | an option `materializeZoneLocal`, off until its run is read |

**A calendar prefix is never stored beside a local time.** A local time is of the long lane and the
prefix of the int lane, so a kernel with both is `mixed()`, and VARKA-198's half stays off there.
The planes have the strip's alone beside them.

**What must hold.** The producer runs over the same rows first: the driver runs the loop methods in
group order and the epilogues after them, which `planMaterialized` already rests on. The range check
of a guarded operand runs in the producer. A lane that is not live holds any value in the plane, as
after the gathers. A kernel with no crossing keeps its bytes and its seven arguments.

**The tests.** Two and three groups over one `ToLocal`, with and without nulls, lengths around a
lane group, against `java.time`; a guarded operand; two zones; a kernel with the scalar strip, whose
planes follow; a kernel of both lanes; the steps' bytes unchanged. Planted faults: a consumer that
reads the other node's plane, and an epilogue that stores without its mask. Then `VarkaKernelWarmup`
and the evaluators, which size the scratch by `scratchBytesPerRow` and need no change, are run once
over such a kernel.

**The measurement before the default:** a fourth arm of `VarkaZoneSharingBenchmark`, two groups with
the option on, twice a width. It is on by default if its median is at most 0.90 of the two groups'
in every run, which is the rule of 6.1 over the code itself.

### 9.5 A table for each node, built on 1 January 2027

**The commit `3a3805386c7`, which 3.2 kept apart for this, is taken out**, over its five files.
`layout` gives every program a place of its own, `argsLength` ends at the last one, and the runner
writes each table once a task. The emitter is not touched: it reads `Program.first` as before.

- **What moves:** the class of a kernel with two nodes over one zone and line, whose gathers read
  other constants; and its arguments, longer by 183712 bytes for each such node.
- **The tests.** `everyNodeHasItsOwnTable` holds the places of six nodes, five of them over two
  tables, and fails if two share one. In `VarkaBatchArgRunnerSuite` a task over the same six writes
  six tables and is held to `java.time`. To plant: give the second node the first's place, or write
  one table too few; the first is caught by both, the second by the runner's.
- **`VarkaZoneSharingBenchmark` is unchanged.** Its arm "one zone" now reads copies, so that the
  next run must find the two arms level, and its ratio of four nodes over ten years shows whether
  the 1.098 belonged to the shared table.

To keep one table stays open as a new decision (9.2), and this commit can be reverted for it.
