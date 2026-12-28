# VARKA-831: `Slots`, grouping and cost on rows

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table), section 3 of `VARKA-830.md` (the analysis) and the repository's
`AGENTS.md` files. Row E of `PLAN.md`; the design is that plan's 3.1. The code was read at
`3e7f493d8c8`; nothing was compiled or run. Milestones 9 and 10 change this code first, so every
build sheet begins with B0.*

Four parts, one after the other. **831a** moves the kernel's plan (which lane, which refusal),
**831b** the weights, the prices and the grouping, **831c** the planning half of `Slots` (which
words and how many uses), **831d** the locals `Slots` hands out. No emitted byte changes.

## 1. Where this came from

After row 830 the emitter's analysis keeps its facts by row of `NodeTable`. Three neighbours still
ask with a Java record in hand: `VarkaKernelPlan`, which picks the lane; `VarkaEmitBudget` and
`VarkaEmitCost`, which weigh nodes, with the grouping in `VarkaLoopEmitter` that adds the weights
up; and `Slots`, which gives each node its local variables. `VARKA-830.md` 2.7 and 3.4 leave them to
this row.

## 2. The admission check, done

Read from the tree. `X:n` is line `n` of `X.java` in the package `varka`.

1. **The plan.** `VarkaKernelPlan.of` (`VarkaKernelPlan.java:109`) walks the roots with an
   `ArrayDeque` and `HashSet`s. The sets fill other sets, maps by column number and maxima; no text
   and no choice depends on their order. It applies `VarkaDecimalIntArm.apply` itself, which is row
   832's class. `longNarrowRole` (`:973`) is the one exhaustive switch.
2. **Who asks the plan**: `CompiledVarkaProjection.java:114` and `:143`, `VarkaExpressionCompiler`
   (`admission` and the predicate's lane), `Analysis`, and `VarkaLoopEmitter.planOf` (`:180`). About
   150 calls in tests pass records.
3. **Questions over a whole tree** that plan and budget ask are static methods of `VarkaVectorIR`:
   `lanesIn` (`:417`), `holdsReinterpret`, `holdsFinish`, `narrowValuesIn`, `needsNarrowSpecies`,
   `unwidened`, `inputOrdinal` and `writesBitmaps`.
4. **The price is a running sum of doubles.** `VarkaEmitCost.Tally.count` adds a price for each
   feature as `GroupOps` meets it. Addition of doubles depends on the order, so the order of the
   walk must stay: the output, then the nodes parent first and children from the left, and at a
   calendar node the node, its prefix, its month step, then the date below.
5. **The grouping's walk** looks a word's other half up by building a record: `nodes.contains(
   w.sibling())` (`VarkaLoopEmitter.java:1974`). `ExactRuns` (`:1566`) keeps its answer by the
   identity of the list of outputs.
6. **`Slots` holds 22 maps from a record to its locals**, one to its arm chains (`armChainsByNode`,
   `:209`) and 7 sets of records (`Slots.java:185` to `:556`). Outside, about 170 places read them,
   all in the form `s.wordRef.get(node)`, most in `VarkaVectorWalk`. Some depend on `null` for
   "none" (`guardTmp`, `sharedSlot`).
7. **No local is numbered in hash order.** Locals are given in a loop over `analysis.topoOrder`, or
   over the body's nodes sorted by line number (`:930` to `:943`). Loops over the `HashSet` of body
   nodes fill sets, sorted maps and counts. In `bodyUses` (`:1597`) the first calendar node of a
   prefix is the one that visits the date; which one it is does not change the counts.
8. **One edge is found by object.** `sameNode` (`:1573`) asks whether a child is the skipped one.
   The skipped child is always the date of a calendar node or the only child of a null test. In all
   ten calendar types the date is child 0. So "child 0" says the same, and holds when equal children
   are one row: `add_months(x, x)` skips the first and visits the second, as today.
9. **A decimal pair's locals** are keyed by a `DecimalPair` built for the purpose (`:1229`), which
   is not a node of the kernel, so it has no row.
10. **`Slots` is made once a body**, and a wide kernel has some hundred bodies. Arrays as long as
    the table, one a map, would make its cost grow with the square of the kernel.
11. **What the committed files see.** `emitted_bytes.json` pins some option arms, but neither CSE
    off, nor `shareChronoPrefix`, `materializeChronoPrefix`, `elideUnreadLocals`, `stripCalls` or
    `truncDate`; `class_digests.tsv` of row 827 has the defaults at 8 lanes only. This row moves
    code that runs only under such options. 3.2 closes the gap.

Not checked, and the builder's first step: whether milestones 9 and 10 added maps or loops (B0).

## 3. The design

### 3.1 The rule for every part

A moved method takes `(VarkaNodeRows rows, int row)` or `int[] outputs` in place of the record. It
keeps its name and order of visits. A `switch` over records becomes one over `VarkaNodeKind` with no
`default`. Fields are read through `VarkaNodes`, weights through `VarkaNodeFacts.props`.

A record form stays where a caller that has not moved needs it. It is one line: load the nodes into
a new `VarkaNodeRows`, call the row form. Row 833 decides what becomes of it.

### 3.2 831a: the net, then the plan

**The net first.** `VarkaClassDigestSuite` gets one line an option arm: `arm/<name>` and the hash
over all class files of K2 and of the first 200 shapes of each fuzz sequence, emitted under the arm.
The arms are all of `VarkaEmitOption.TABLE`'s, by `arms`, so a new option is in by itself, and one
at `lanesOverride` 4. A shape that an arm declines counts with its reason. This is the first commit,
made from the old code. If the suite then takes over 60 seconds on the runner, the arms use K2
alone.

**Questions over a tree** (2.3) get row forms in `VarkaNodeFacts`, same names: `Set<LaneType>
lanesIn(rows, row)` and so on. The record forms stay for the compilers.

**`VarkaKernelPlan`**: `of(VarkaNodeRows rows, int[] roots, VarkaEmitOptions options)`, and row
forms of `admit`, `refusalOf`, `driveOf`, `emissionLane`, `mixedLanes`, `narrowStoreParts`,
`narrowsAtStore` and `laneOf`. `storeNarrowings` is a `BitSet`.

*The int arm of decimals*, until row 832 moves it: `of` gives it `rows.record` of each root and
loads what it returns, `rows.rows(...)`. In an emission the arm has been applied already and returns
the same list, so no row is added to the analysis' table; the assertion of row 830 on its size holds
that.

`Analysis` passes its own rows. `VarkaExpressionCompiler` passes `sink.rows()`;
`CompiledVarkaProjection` uses the record form.

### 3.3 831b: weights, prices, groups

- `VarkaEmitBudget`: `weightOf`, `chainDepthCap`, `chainDepthExcess`, `foldExcess`, `isStripCall`,
  `stripLevel`, `stripWalks` and `isChrono` by row; memos are `int[]` or `BitSet[]` made for one
  question over one kernel. No constant moves.
- `VarkaEmitCost`: `kindOf(rows, row)`; `Tally.output(rows, root, lane)` and `node(rows, row)`; the
  months are a `BitSet` of dates, or of nodes when prefixes are not shared. A comment on `count`
  says that the order of additions is part of the answer (2.4).
- `VarkaLoopEmitter`: `groupOutputs`, `bestPartitionStarts`, `ExactRuns` (by identity of the
  `int[]`), `runsFrom`, `GroupOps`, `fitsBudgets`, `bitmapPassCounts` and `budgetWalk` by row.
  `GroupOps.nodes`, `prefixes` and `earlier` are `BitSet`s. The other half of a word is asked of
  `VarkaNodeBuilder.finder(t)`, which answers `NONE` and adds nothing.
- `fitsBudgets` is called by `VarkaExpressionCompiler` and `VarkaMathCompiler` with `sink.rows()`.

### 3.4 831c: words and uses

- `WordOwner.Own(int row)` and `ArmStep(int row, boolean thenBranch)`: `Analysis` stops asking
  `rows.record` for them. Texts print `rows.record(row)` as before.
- `planWordRef`, `assertWordAlgebraAgrees`, `guardedWord`, `guardScratch`, `liveWords` with
  `WordWalk`, `bodyUses`, `nullTestedChild`, `epilogueReadsMask`, `emittedNodes`, `visitsLoadedDate`
  and `loadedPrefixDate` by row. Sets become `BitSet`s, but for `WordWalk.deferred`, whose order of
  insertion is used: a list with a `BitSet` beside it.
- `sameNode` goes. The skipped edge is a child number, 0 or none, and the loop over children goes by
  number.
- `bodyUses` is an `int[]`, kept in the analysis under the same key (output, group, dense).
- `FragmentKey(kind, int date, Object word)`. `armChainsByNode` becomes an array by row, made only
  in a body that asks for it.

### 3.5 831d: the locals

One new class, `VarkaRowInts`, final, package-private: a map from row to int by open addressing,
`-1` for "none", sized by what is put in and not by the kernel (2.10). About 50 lines:

```java
int at(int row);                          // NONE when absent
boolean has(int row);
void put(int row, int value);
@Nullable Integer get(VarkaVectorIR node); // until row 832: find, then at; null when absent
```

and `VarkaRowTemps` over it for the maps to `int[]`: `int[] at(int row)`, `put(int row, int[])`,
`get(VarkaVectorIR node)`. The 22 maps become these two. Their names stay, so the 170 readers of 2.6
compile as they are; row 832 turns each into `at(row)` and deletes both `get`s. The sets become
`BitSet`s behind methods `ownsWord(node)`, `ownsCond(node)`.

A decimal pair's locals are put under the row of the first of its two words that is met. The other
word finds them by the finder's row of its sibling (3.3).

### 3.6 What is deliberately unchanged

Which locals are given and in what order. Every weight, price, limit and refusal text. The walk and
the lowerings, but for the calls named above. The word in `FragmentKey` (`Slots.java:2017`):
dropping it would change bytes.

### 3.7 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaClassDigestSuite` (test), `class_digests.tsv` | a | the arms' lines |
| `varka/VarkaNodeFacts.java` | a | questions over a tree |
| `varka/VarkaKernelPlan.java` | a | 3.2 |
| `varka/Analysis.java` | a, c | the plan's calls; `Own` and `ArmStep` by row |
| `VarkaExpressionCompiler.java` | a, b | the calls |
| `VarkaMathCompiler.java` | b | the calls of `fitsBudgets` |
| `varka/VarkaEmitBudget.java`, `VarkaEmitCost.java` | b | 3.3 |
| `varka/VarkaLoopEmitter.java` | a, b | `planOf`; the grouping |
| `varka/Slots.java` | c, d | 3.4, 3.5 |
| `varka/VarkaRowInts.java`, `VarkaRowTemps.java` (new) | d | 3.5 |
| `varka/VarkaBodyEmitter.java`, `VarkaVectorWalk.java` | c, d | `ArmStep`, reads of sets |

Hand-kept lists: none. `class_digests.tsv` is registered already by row 827 and is regenerated once,
in the first commit of 831a, with `VARKA_DIGEST_REGEN=true`; its old lines must not move. New
classes are annotated for nulls and not added to `dev/varka_nullaway_pending.txt`.

## 5. Tests, and what each is for

**What stays byte for byte**: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json`, `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes
(`VarkaShapeCacheSuite`), the reproduction texts (`VarkaReproductionSuite`) and `class_digests.tsv`.
For this row:

| mistake | caught by |
| :--- | :--- |
| another lane, or a refusal lost or reworded | `coverage.json`; `VarkaKernelPlanSuite` |
| a weight or a price on the wrong node | `emit_cost_audit.json`; `VarkaEmitterBudgetSuite` |
| prices added in another order | `emit_cost_audit.json` where a group is near a limit; 5.2 |
| a local given at another moment | `emitted_bytes.json`; the digests |
| a mistake only under an option | the arms' lines of the digests |
| a loop over row numbers | "the order of row numbers does not show" |

New or changed:

1. **"the plan by row is the plan by record"** (a), in `VarkaKernelPlanSuite`. For K2, K3 and 200
   fuzz shapes a sequence, each root alone and each kernel whole: refusal text, lane, lane counts,
   groups and `laneOf` of every node, against values committed from the old code as one hash a
   corpus. The kernels in it that are refused are counted, and at least 20 are required.
2. **"a price does not depend on how the table was filled"** (b), in `VarkaEmitCostSuite`. The
   tallies of K2 (`talliesForTest`) compared bit for bit, by `Double.doubleToLongBits`, with a hash
   committed from the old code, for the usual load and for the preloaded orders of row 830. It fails
   if the walk's order changes, which no committed file shows until a group crosses a limit.
3. **"a column that is both date and count"** (c), in `VarkaUnreadLocalsSuite`: `add_months(x, x)`
   built by hand, beside `month(x)` in a second group, with the prefix materialized. Its bytes equal
   a hash from the old code. The test pins the bytes of a kernel with one column in both places, and
   no more: each of the four loops skips one edge and then goes on with all others, so to look for
   the edge by row, as `sameNode` does by object, is right too, and passes.
4. **"a pair's locals are found from either word"** (d), in `VarkaDecimalWordSuite`: a kernel that
   reads the high word first and one that reads the low word first.
5. **`VarkaRowIntsSuite`** (d, new): absent answers `NONE`, growth keeps entries, and 10,000 random
   puts agree with a `HashMap`.
6. **"the order of row numbers does not show"** of `VarkaAnalysisRowsSuite` runs in each part as it
   is.

## 6. The measurement

One pair run a part, against the merge base:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f pair=true \
      -f rounds=5 -f class=VarkaEmissionBenchmark

and for 831a and 831b the same with `VarkaCompileBenchmark`, since the compiler asks both.

**Rule.** No case slower than 3% and than the widest change of row 845's A/A run. A case that is, up
to 5%: section 9 names it, and row 832 removes its cause, a lookup by record. Over 5%, or any growth
with the size of the kernel along the ladder of 25 to 400 outputs: look for an array as long as the
table that is made once a body, and mend it before merging.

### 6.1 Predictions, registered before the run

1. No committed file moves but for the arms' new lines.
2. 831b makes the ladder's 100 outputs and more faster, 5% or so: the grouping copies `BitSet`s
   where it copied `HashSet`s.
3. 831d is within the noise: the maps are cheaper and each read by record costs a `find`.

## 7. Risks

1. **A `null` that meant something.** `guardTmp.get(node) == null` becomes `!has(row)`; an `Integer`
   unboxed by accident throws. While `get` is there nothing changes for the readers.
2. **`rows.record` of a root** in the bridge of 3.2 costs a rebuild for a kernel the compiler never
   loaded. It is one call a plan, and row 832 removes it.
3. **Memos kept too long.** The levels of the strip are shared by a group's walks today. They are
   kept as long as before, no longer.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 831a | the arms' digests; the kernel's plan | about 800 | 830b | 833a, 836 |
| 831b | weights, prices, groups | about 900 | 831a | 833b to 833i |
| 831c | words and uses | about 800 | 831b | the same |
| 831d | the locals | about 650 | 831c | the same |

`PLAN.md` guessed three parts. A converted line counts twice, once removed and once added, and
`Slots` alone has about 250 such lines, so it is two.

831a and 833a both change calls in `VarkaExpressionCompiler`, a few lines each; the second to merge
resolves them. If 831b passes 1,000 lines, `VarkaEmitBudget` and `VarkaEmitCost` go first and the
grouping follows, with record forms between them.

Owner's questions of `PLAN.md`: no answer changes this row.

### 8.1 Part 831a, the build sheet

- **Title:** `[VARKA-831] Plan a kernel's lane from rows of the node table`
- **Branch:** `varka-831a-kernel-plan`, from master after 830b merged. **Builder:** Opus-class.
- **Size:** plan 420, facts 110, callers 60, tests 190, plan file 20.

**B0.** Structure (any other answer: stop and report):

1. `git ls-files '*VarkaNodeRows.java' '*VarkaNodeFacts.java' '*VarkaClassDigestSuite*'` names one
   file each.
2. `git grep -c 'VarkaDecimalIntArm.apply' -- '*/main/*VarkaKernelPlan.java'` prints 1.
3. `git grep -n 'Set<VarkaVectorIR>\|Map<VarkaVectorIR' -- '*/main/*VarkaKernelPlan.java'`: no loop
   over one of them chooses a text or a first node.

Counts that will have moved: `git grep -c 'VarkaKernelPlan\.' -- 'sql/*/src/test/*'`.

Steps:

1. The arms' lines of the digests, from the old code; the hash of test 1.
2. The questions over a tree, by row.
3. `longNarrowRole`, then the refusals, then `of`; the record forms last.
4. The callers. The pair runs; section 9.

### 8.2 Part 831b, the build sheet

- **Title:** `[VARKA-831] Weigh and group outputs by row`
- **Branch:** `varka-831b-grouping`, from master after 831a merged. **Builder:** Opus-class.
- **Size:** budget 260, cost 60, loop emitter 360, callers 40, tests 150, plan file 20.

**B0.** `git grep -n 'VarkaVectorIR' -- '*/main/*VarkaEmitBudget.java'
'*/main/*VarkaEmitCost.java'`: each method it shows is in 3.3. A new one follows the rule of 3.1.
`git grep -n 'void month(' -- '*/main/*VarkaEmitCost.java'` still finds the month's method.

Steps: the hash of test 2 from the old code; the budget; the cost; `GroupOps`; the grouping round
it; `fitsBudgets` with its callers; the pair runs; section 9.

### 8.3 Part 831c, the build sheet

- **Title:** `[VARKA-831] Decide words and uses by row`
- **Branch:** `varka-831c-words`, from master after 831b merged. **Builder:** Opus-class.
- **Size:** slots 520, analysis 50, readers 90, tests 120, plan file 20.

**B0.** In each call that `git grep -n 'sameNode(' -- '*/main/*varka/Slots.java'` prints (four
today), the skipped child is a date or the child of a null test. A kind with another skipped edge:
stop and report. For every calendar kind, `chronoChild` is child 0 of `childrenOf`.

Steps: the hash of test 3; `Own` and `ArmStep`; `WordWalk` and `liveWords`; `bodyUses` and
`emittedNodes`; the rest of 3.4; the pair run; section 9.

### 8.4 Part 831d, the build sheet

- **Title:** `[VARKA-831] Hand out locals by row`
- **Branch:** `varka-831d-locals`, from master after 831c merged. **Builder:** Sonnet-class.
- **Size:** slots 330, the two classes 110, readers 50, tests 140, plan file 20.

**B0.** `git grep -nE '(Map|Set)<VarkaVectorIR' -- '*/main/*varka/Slots.java'` prints the fields
that 3.5 turns over, and no local variable of a planning walk. No loop goes over one of the maps:
`git grep -nE '(entrySet|keySet|values)\(\)' -- '*/main/*varka/Slots.java'`.

Steps: the two classes with their suite; the maps, a few a commit; the decimal pair; the sets; the
pair run; section 9.

## 9. Outcome

Not started.
