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

`VarkaBatchArgs.layout` keeps one program a node, and under the table form gives the programs of
one zone and one line, instants or local times, the same `first`. `argsLength` ends at the greatest
end of a program and not at the last one's. The runner writes a table that two programs share once.
It is built with the measurement, in a commit of its own that can be taken out by itself.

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

*One run a width is read, 1 January 2027. The second of each, 53116998950 and 53117005653, is owed.*

`VarkaZoneSharingBenchmark` on an EPYC 9V45 at `7ce4e0dafcf`, in `sql/catalyst/benchmarks/`:
`VarkaZoneSharingBenchmark-jdk25-runner-epyc9v45-results.txt` at 512 bits (run 53116168122) and
`VarkaZoneSharingBenchmark-jdk25-runner-epyc9v45-256bit-results.txt` at 256 (run 53116176618). Every
row of every kernel was `java.time`'s.

### 9.1 The store and the load

Three fields, nanoseconds a row, and the stored arm's median over the two groups', which the rule
holds to 0.90:

| form, bits | one group | two groups | stored | stored over two groups |
| :--- | ---: | ---: | ---: | ---: |
| two steps, 512 | 1.07 | 1.28 | 1.28 | 0.996 |
| two steps, 256 | 2.33 | 2.75 | 2.75 | 0.998 |
| eight steps, 512 | 1.44 | 2.03 | 1.62 | 0.798 |
| eight steps, 256 | 3.07 | 4.38 | 3.44 | 0.785 |
| the table, 512 | 3.00 | 4.43 | 2.15 | 0.485 |
| the table, 256 | 5.22 | 8.37 | 4.18 | 0.499 |

- **Two steps: declined by name, and final.** The rule needs 0.90 in every run, and two runs are
  over it.
- **Eight steps and the table: the rule is met so far, and the verdict waits** for the second run a
  width. If they agree, the rule asks for code: a store and a load of a zone node between method
  groups, under these two forms. By section 2 it can serve only a projection too wide for one group.
- **A doubt about what the arm measures.** Two groups cost more over one than the conversion they
  repeat: 1.44 ns more under the table at 512 bits, where one node alone takes 0.66, and 3.15
  against 0.98 at 256. And under the table the stored arm beats even the one group, by 0.72 and
  0.80. So part of the gain is not the conversion saved, and these runs do not say what it is. It is
  worth finding before the store is built, as a cheaper loop of one group may be the better change.

### 9.2 One table for several nodes

One zone's median over that of a zone each; the rule refuses 1.05:

| nodes, span | 512 bits | 256 bits |
| :--- | ---: | ---: |
| 2, ten years | 0.989 | 0.976 |
| 4, ten years | 1.016 | 0.989 |
| 2, 1900 to 2100 | 1.004 | 0.998 |
| 4, 1900 to 2100 | 0.944 | 0.842 |

**The shared table stays so far.** A second run over 1.05 in any case would still undo it.

### 9.3 The predictions

1. Two steps: holds. The store is level, 0.996 and 0.998.
2. Eight steps and the table: **wrong**. The stored arm is under 0.90 of the two groups' in all
   four.
3. Ten years level: holds, 0.976 to 1.016. Four nodes over 1900 to 2100 a tenth better: holds at 256
   bits, by 16%, and **wrong** at 512, by 6%.
