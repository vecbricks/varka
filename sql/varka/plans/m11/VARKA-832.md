# VARKA-832: The walk and the lowerings on rows

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table), of `VARKA-830.md` (the analysis) and of `VARKA-831.md` (`Slots`), and
the repository's `AGENTS.md` files. Row F of `PLAN.md`; the design is that plan's 3.1. The code was
read at `3e7f493d8c8`; nothing was compiled or run. Milestones 9 and 10 change this code first, so
every build sheet begins with B0.*

Five parts, one after the other. **832a**: the rewrites before the analysis. **832b**: the walk of
values. **832c**: conditions and guards. **832d**: the family lowerings. **832e**: the body and loop
emitters, and the way in. After it the emitter reads rows only, and a kernel goes from the cache's
key to bytes without a record. No emitted byte changes.

## 1. Where this came from

Rows 830 and 831 gave the emitter's analysis, grouping and locals to the table. What is left is the
code that writes the instructions: `VarkaVectorWalk.emitValue` and `emitCond`, which call themselves
on a node's children, the lowerings of each family, `VarkaBodyEmitter`, and three rewrites that run
before the analysis: `VarkaDecimalLowering`, `VarkaDecimalIntArm` and `VarkaBatchArgs`.

## 2. The admission check, done

Read from the tree. `X:n` is line `n` of `X.java` in the package `varka`.

1. **The order in `emit`** (`VarkaLoopEmitter.java:400`): report to the observer; lay out the batch
   arguments; lower the decimal composites (`lowerAllAndShared`); narrow decimals (`IntArm.apply`);
   analyze. So the layout sees the outputs before the rewrites, and it must go on doing so.
2. **No lowering builds a node while it emits.** A search for constructions of the 74 types finds
   none in the walk, in `Slots`, in the body emitter and in the family lowerings, but for the pair
   of a `DecimalWord` (`VarkaVectorWalk.java:1035`), which row 831 finds by row. `VARKA-830.md` 2.6
   expected more. The one emitter class that builds is `VarkaDecimalLowering`, and
   `VarkaDecimalIntArm` builds leaves.
3. **Who calls the walk.** `emitValue(cb, node, dense, analysis, s, computed)` (`:176`) and
   `emitCond` (`:3065`) are called by each lowering for its children and by `VarkaBodyEmitter`.
   `computed` is a `HashSet` of records, asked and added to, never iterated.
4. **A weight is counted over the lowering.** `VarkaDecimalNodes` gives the three composites the
   weight `VarkaDecimalLowering.laneCalls(this)` (`:173`, `:235`, `:322`). For `WideMul` and
   `PairMul` equal nodes count once. For `ScaleDown` *the same object* counts once and equal nodes
   built twice count twice (`VarkaDecimalLowering.java:727`). In a table equal nodes are one row, so
   that count could drop. Whether it does for any entry is **not known**; step 1 of 832a finds out.
5. **`sharedWords`** (`:211`) is computed only with CSE off: the nodes that the words of one
   composite share. `emitted_bytes.json` does not pin that arm; the arms' lines that row 831 added
   to `class_digests.tsv` do.
6. **Planted faults** go through `emitPlantedForTest` into the lowering, and tests call
   `VarkaDecimalLowering.lower`, `lowerAll` and `productWord` about 35 times with records.
7. **The debug text.** `VarkaBodyEmitter.renderLineMap` (`:2413`) prints each node with the line
   numbers of its children, through the record form of `canonicalShallow` that row 828 left for this
   row; `renderOutputs` prints the outputs. Only `class_digests.tsv` sees both.
8. **The way in.** In production one caller emits: `VarkaShapeCacheImpl.java:291`, with
   `key.outputs()`. Row 828 made the key hold the kernel as `int[] cells` and side entries, and a
   test loads them into an empty table. The observer (`VarkaCompileObserver.emitted`, `:87`) and the
   trace (`VarkaEmitTrace.noteEmission`, `:124`) are given records and are read by tests alone.
9. **Batch arguments.** `Program(Zoned node, int first, int count)` is public, for the evaluator of
   milestone 9's row 682, which at the base commit does not use it yet. What a filler needs of the
   node is the zone's number and the operand's column.

## 3. The design

### 3.1 The rule for every part

A method that took a record takes `int row` in the same place; the table comes from `analysis.rows`.
Names, order of calls and order of emitted instructions stay. A record pattern `case AddDays n ->`
becomes `case ADD_DAYS ->` of a `switch` over `VarkaNodeKind` with no `default`, and `n.days()`
becomes `VarkaNodes.days(t, row)`. A text prints the row through `VarkaRowText`.

**The bridge inside the walk.** `emitValue(cb, int row, ...)` and `emitCond(cb, int row, ...)` are
the real methods from 832b and 832c on. Until 832e a record form of each stays for callers that have
not moved, one line: `emitValue(cb, analysis.rows.find(node), ...)`, throwing if the answer is
`NONE`. A moved caller never goes through it. `computed` is a `BitSet` from 832b on, for all.

### 3.2 832a: before the analysis

**One table an emission.** `emit` makes `var rows = new VarkaNodeRows()`, loads the outputs, and the
three rewrites add their rows to it. `analyze` gets it with the final outputs. Rows that a rewrite
left behind stay in the table and nothing meets them: every loop goes over `topoOrder`. The arrays
of `Analysis` are made after the rewrites, so they are long enough. `emitPreloadedForTest` of row
830 rewrites in a table of its own, takes `record` of the results, and fills the emission's table in
the order it is asked for, so its test says what it said.

**`VarkaDecimalLowering`** over rows:

```java
record Lowered(int[] outputs, BitSet sharedWords) {}
static Lowered lowerAllAndShared(VarkaNodeRows rows, int[] outputs, VarkaEmitOptions options,
    Set<PlantedFault> faults);
static int lower(VarkaNodeBuilder b, int row, VarkaEmitOptions options,
    Set<PlantedFault> faults);
```

`lower` switches on the three kinds. The networks (`columnSum`, `productWord`, `signWord` and the
helpers `mul`, `add`, `bit`) take the builder and rows. The order in which they build is free: no
committed file sees a row number. The memo is an `int[]` by row. In `collectWords` the key that
gathers the words of one composite stays as it is, over rows; row 835 replaces it by a row.

**Weights** no longer need a node: `laneCalls(Word word, boolean rightOneLimb)`, `laneCalls(int
words, int word, boolean rightLong, Sign sign)` and `laneCalls(int size, int k, ScaleRound round,
int word, BigInteger bound)`, called by the records with their fields and by `VarkaNodeFacts` with a
row's. They lower over plain columns in a table of their own, once per entry. For `ScaleDown`: if
step 1 finds an entry where counting by object and by equality differ, that entry gets its number in
a small table in the class, `UNSHARED_CALLS`, with a comment on why; the emission is not concerned,
only the weight. `RoundToScale` and `RoundToIntegral` get their case in `VarkaNodeFacts` in the same
way, so `props` never asks for a record again. **The zone node** needs nothing new:
`VarkaZoneLowering.laneCalls(options)` (`:124`) has no node among its parameters.
`VarkaNodeFacts.props` calls it with the default options for the kind `TO_LOCAL`, as the record does
(`VarkaZoneNodes.java:69`), and the row form of `weightOf` (row 831) with the options it was given,
where the record form does at `VarkaEmitBudget.java:966`.

**`VarkaDecimalIntArm.apply(rows, int[] roots, options)`** returns the same array when it does not
apply. The bridge in `VarkaKernelPlan.of` (row 831) goes.

**`VarkaBatchArgs`**: `layout(rows, int[] outputs, numLiterals, options)` gives `Layout(int[] nodes,
List<Program> programs)`, and `Program(VarkaNodeKind kind, int zone, int operandColumn, int first,
int count)` is plain data. `Analysis.programOf(row)` looks in `nodes`.

**Tests that lower by hand** (2.6) call a new test class `VarkaLowered`, which has today's three
signatures over records: load, lower, `rows.record`.

### 3.3 832b, 832c, 832d

- **832b**: `line`, `emitValue` with its switch, and the arithmetic, column, decimal, math, table,
  bit and pick methods it calls in `VarkaVectorWalk`.
- **832c**: `emitCond` with its switch, comparisons, ranges, the boolean forms, `emitArmContext`,
  `emitArmStep`, the guards (`emitRangeGuard`, `emitValueRangeGuard`, `emitGuardCollect`), and in
  `VarkaBodyEmitter` the prologue's checks, `emitChainConditions` and `errorNodes`, which are about
  conditions and guards.
- **832d**: `VarkaChronoLowering`, `VarkaConversionLowering`, `VarkaDivisionLowering`,
  `VarkaFloatRemainderLowering`, `VarkaHashLowering`, `VarkaRoundingLowering`,
  `VarkaScaleRoundingLowering`, `VarkaZoneLowering`. `chronoChild(row)` is child 0 of the ten
  calendar kinds; the switch stays so that a new kind must say so.

### 3.4 832e: bodies, and the way in

- The rest of `VarkaBodyEmitter`, `VarkaStripEmitter`, and the loop, driver and size code of
  `VarkaLoopEmitter` take `int[] outputs`. `renderLineMap` calls `VarkaRowText.shallow`,
  `renderOutputs` calls `VarkaRowText.exact`. The record forms of `emitValue`, `emitCond` and
  `canonicalShallow`, and the `get(VarkaVectorIR)` of `VarkaRowInts` and `VarkaRowTemps`, go.
- **`VarkaShapeKey.load(VarkaNodeRows rows)`** gives the outputs' rows in an empty table, from the
  cells and side entries. `VarkaLoopEmitter.emit(String className, VarkaShapeKey key, String
  sourceFile, String planFragment)` is what the cache calls.
- **The record forms of `emit`**, some seven with the `...ForTest` methods, stay with today's
  signatures and load. 140 calls in tests use them. Row 833 moves them out of main.
- `VarkaCompileObserver.emitted` and `VarkaEmitTrace.noteEmission` get the rows; their listeners in
  tests ask `rows.record`. Neither costs anything when nobody listens.

### 3.5 What is deliberately unchanged

Every emitted instruction, line number and debug text. The key by which the calendar prefix is
shared (row 834). `VarkaShapeKey.outputs()`, which `VarkaReproduction` and `VarkaSizeAdmission`
still read, and the compilers (row 833). `VarkaSameAnswer`.

### 3.6 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/VarkaDecimalLowering.java`, `VarkaDecimalIntArm.java`, `VarkaBatchArgs.java` | a | 3.2 |
| `varka/VarkaNodeFacts.java`, `VarkaDecimalNodes.java`, `VarkaRoundingNodes.java` | a | weights by field |
| `varka/VarkaLoopEmitter.java`, `VarkaKernelPlan.java`, `Analysis.java` | a, e | one table; the way in |
| `VarkaLowered.java` (test, new) and its callers | a | 3.2 |
| `varka/VarkaVectorWalk.java` | b, c | 3.3 |
| the eight lowerings of 3.3 | d | |
| `varka/VarkaBodyEmitter.java` | c, e | |
| `varka/VarkaStripEmitter.java`, `Lane.java`, `VarkaRowInts.java`, `VarkaRowTemps.java` | e | |
| `varka/VarkaShapeKey.java`, `VarkaShapeCacheImpl.java` | e | `load`; the call |
| `varka/VarkaCompileObserver.java`, `VarkaEmitTrace.java` | e | rows |

Hand-kept lists: none. No generated file is regenerated.

## 5. Tests, and what each is for

**What stays byte for byte**: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json`, `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes
(`VarkaShapeCacheSuite`), the reproduction texts (`VarkaReproductionSuite`) and `class_digests.tsv`
with its arms.

| mistake | caught by |
| :--- | :--- |
| children emitted in another order, a field swapped | `emitted_bytes.json`; the differential fuzz |
| a line number, the line map, the debug text | `class_digests.tsv` only |
| a composite's word lowered wrongly | `VarkaWideMulSuite`, `VarkaPairMulSuite`, `VarkaScaleDownSuite` |
| a weight of a composite | test 1; `emit_cost_audit.json` |
| the words' shared nodes with CSE off | the digests' `cse=false` line |
| a planted fault that no longer bites | the suites that plant it, which expect a mismatch |

New:

1. **"a decimal composite weighs what it weighed"** (a), in `VarkaDecimalOpCountSuite`: for every
   entry the compiler can ask for (each `k`, size, rounding, word and bound of `VarkaDecimalScale`,
   and all of `WideMul` and `PairMul`), the weight against numbers committed from the old code. It
   fails where the two ways of counting differ (2.4).
2. **"the layout is taken before the rewrites"** (a), in `VarkaBatchArgsSuite`: a kernel with two
   zone nodes and a decimal product between them has the programs in the order of the outputs, equal
   to those the evaluator lays out from the compiled projection.
3. **"a kernel emitted from its key"** (e), in `VarkaShapeKeySuite`: for K2, K3 and 200 fuzz shapes
   a sequence, the class made from `key.load` in an empty table equals the one made from the
   outputs.
4. **"the emitter holds no record"** (e): a suite over the sources of `VarkaVectorWalk`, `Slots`,
   `VarkaBodyEmitter`, `VarkaStripEmitter` and every `*Lowering.java` that refuses `VarkaVectorIR`
   other than as the owner of an enum, and any `Varka<Family>Nodes`. Row 833 widens it to all of
   main.
5. **"the order of row numbers does not show"** runs in each part as it is.

## 6. The measurement

**During the row**, one pair run of `VarkaEmissionBenchmark` a part against the merge base, as in
`VARKA-831.md` section 6. A part up to 5% slower is named in section 9; over that it is mended.

**At the end** (832e), IR to bytes against the commit of row 845's part 1. Its number is in
`VARKA-845.md` section 9:

    gh pr view <845a's number> -R vecbricks/varka --json mergeCommit
    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f create-commit=false -f pair=true -f base=<the 845a commit> \
      -f rounds=5 -f threshold=5 -f class=VarkaEmissionBenchmark

and the same with `VarkaFirstRunBenchmark` (`rounds=3` if a class takes over 30 minutes), and one
A/A run of each on the part's own commit (`-f base=HEAD`). The bytes allocated are in the artifact
`benchmark-pair-VarkaEmissionBenchmark`.

**Rule.** A case is slower if it is so by more than 3% and by more than the widest change of its A/A
run. The done when is "not slower, or the reason is recorded". A slower case is looked into once: a
row looked up twice, a table that grows from 64, an array made once a body. What is left is recorded
here with its cause. Milestones 9 and 10 are in both commits, since 845a merges after them.

### 6.1 Predictions, registered before the run

1. No committed file moves.
2. Step 1 of 832a finds no entry whose two counts differ.
3. 832a is within the noise for kernels without decimals.
4. At the end IR to bytes is within 3% of 845a for small kernels and 5% to 15% faster at 100 outputs
   and more; bytes allocated fall by a fifth. The records' maps were a part of the time and most of
   the rest is the Class-File API, which does not change.

## 7. Risks

1. **`row` and `slot` are both `int`.** A local's number passed as a row compiles. The kind's reader
   throws for a wrong kind, and a swapped pair moves the bytes. Name parameters `row` and `slot`,
   never `n`.
2. **832c and 832d are wide and dull**, where a field is easily read from the wrong child. The
   differential fuzz and the digests are run before the pull request opens, not after.
3. **The lowering's table grows** by the network of each composite. A decimal kernel has hundreds of
   rows; the arrays of `Analysis` grow with them. The pair run has a decimal case; if it is slower
   by more than the rule allows, `analyze` copies the reachable rows into a new table.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 832a | lowering, int arm, batch arguments | about 850 | 831d | 833's families, 836 |
| 832b | values | about 850 | 832a | the same |
| 832c | conditions and guards | about 800 | 832b | the same |
| 832d | the family lowerings | about 750 | 832b | 832c |
| 832e | bodies, the way in, the pair run | about 850 | 832c, 832d | 833's families |

`PLAN.md` guessed four parts. The walk alone is 3,385 lines, and a converted line counts twice, so
values and conditions are two. If 832b passes 1,000 lines, the decimal loads and the math methods go
with 832d.

Owner's questions of `PLAN.md`: no answer changes this row.

### 8.1 Part 832a, the build sheet

- **Title:** `[VARKA-832] Lower decimals and lay out batch arguments by row`
- **Branch:** `varka-832a-lowering`, from master after 831d merged. **Builder:** Opus-class.
- **Size:** lowering 420, int arm 60, batch arguments 80, facts 60, emitter 50, tests 160, plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -c 'VarkaDecimalLowering.lowerAllAndShared(' -- '*/main/*VarkaLoopEmitter.java'` has
   the call of production; any other is on a way in for tests.
2. `git grep -ln 'laneCalls(' -- 'sql/catalyst/src/main'` names `VarkaDecimalLowering`,
   `VarkaZoneLowering`, the node files, `VarkaNodeFacts` and `VarkaEmitBudget`. For any other file:
   if its `laneCalls` takes a node, it gets a form by fields too; if not, there is nothing to do.
3. `git grep -n 'VarkaBatchArgs\.' -- 'sql/core/src/main/*'`: milestone 9's evaluator is expected
   here. It must need no more of a node than `Program` holds in 3.2; what is missing becomes a
   component.
4. A composite that milestone 9 or 10 added is lowered in the same class; it becomes a fourth case.

Steps:

1. A test over the old code that counts each entry both ways, and the numbers of test 1.
2. `laneCalls` by field; the five cases of `VarkaNodeFacts`.
3. The one table; the lowering; `VarkaLowered`; the callers in tests.
4. The int arm; the bridge of row 831 out. The batch arguments with test 2.
5. The pair run; section 9.

### 8.2 Part 832b, the build sheet

- **Title:** `[VARKA-832] Emit values by row`
- **Branch:** `varka-832b-values`, from master after 832a merged. **Builder:** Opus-class.
- **Size:** walk 700, callers 90, tests 40, plan 20.

**B0.** In each `*Lowering.java`, the walk and the body emitter, this prints nothing (2.2): `git
grep -nE 'new (BitOp|IntArith|WordConst|ColumnRef|LiteralSlot|WidenLane|GuardedRange)[(]'`. A
lowering of milestone 9 or 10 that builds a node while it emits: stop and report, since `Analysis`
has no facts of such a row.

Steps: `computed` as a `BitSet`; `emitValue` by row with the record form beside it; the methods, one
family a commit, the digests after each; the pair run; section 9.

### 8.3 Part 832c, the build sheet

- **Title:** `[VARKA-832] Emit conditions and guards by row`
- **Branch:** `varka-832c-conditions`, from master after 832b merged. **Builder:** Opus-class.
- **Size:** walk 560, body emitter 180, tests 40, plan 20.

**B0.** `git grep -n 'void emitCond(' -- 'sql/catalyst/src/main'` prints one line. `ArmStep` holds a
row.

Steps: `emitCond` and its record form; comparisons; ranges; boolean forms; arms and guards; the body
emitter's part; the pair run; section 9.

### 8.4 Part 832d, the build sheet

- **Title:** `[VARKA-832] Lower each family by row`
- **Branch:** `varka-832d-families`, from master after 832b merged. **Builder:** Sonnet-class.
- **Size:** calendar 280, conversion and division 200, the other five 190, tests 40, plan 20.

**B0.** `git ls-files '*/main/*varka/*Lowering.java'` names the eight of 3.3 and the decimal one. A
new one is taken along; two new ones over 200 lines each make a part of their own.

Steps: one lowering a commit; the digests after each; the pair run; section 9. It may change calls
in `VarkaVectorWalk` that 832c moves too; the second to merge resolves them.

### 8.5 Part 832e, the build sheet

- **Title:** `[VARKA-832] Emit a kernel from its key without records`
- **Branch:** `varka-832e-way-in`, from master after 832c and 832d merged. **Builder:** Opus-class.
- **Size:** body emitter 300, loop emitter 240, key and cache 90, the rest 60, tests 130, plan 30.

**B0.** `git grep -nF 'VarkaLoopEmitter.emit(' -- 'sql/*/src/main/*'` prints no call but the
cache's. `git grep -nF 'get(VarkaVectorIR' -- '*/main/*VarkaRow*.java'` shows the forms by record of
`VarkaRowInts` and `VarkaRowTemps`, which this part removes.

Steps: `load` with test 3; `int[] outputs` through the loop emitter; the body emitter; the record
forms out; observer and trace; test 4; the runs of section 6 against 845a; section 9, the reasons
included.

## 9. Outcome

Not started.
