# VARKA-830: `Analysis` on rows

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table and its translator) and the repository's `AGENTS.md` files. Row D of
`PLAN.md`; the design is that plan's 3.1. The code was read at `3e7f493d8c8`.*

Two parts. **830a** gives the emitter's analysis a table and moves what it knows about single nodes.
**830b** moves what it knows about paths: which arm of a condition a check sits under, and what can
be refused.

## 1. Where this came from

Before Varka emits a kernel, `Analysis` walks its nodes once and writes down facts: which columns a
node reads, how deep it is, whether it can refuse a batch, who owns its validity word. The code that
emits reads the facts. They are kept in some twenty maps keyed by record. An e-graph hands out rows,
so the facts must be kept by row; and a fact by row is a cell of an array.

## 2. The admission check, done

1. **One analysis an emission.** Only the private `VarkaLoopEmitter.analyze` (`:295`) makes one. It
   runs, in this order: `analyzeRoot` for each output, `requireOneStride`, `collectArmContexts`,
   `collectRefusals`, `unqualifyArmCycles`, `collectWraps`, `planWordAlgebra`, `planBitmapPass`.
   `planMaterialized` and `stripPlan` run later, once the outputs are grouped. No test makes an
   `Analysis`; tests go through `VarkaLoopEmitter`'s `...ForTest` methods.
2. **The children are the same.** `analyze` (`Analysis.java:1859`) ends each case with
   `analyzeOp(node, skips, children...)`. For all 74 types the children named there are those of
   `VarkaVectorIR.childrenOf`, in that order (compared by a script). So one walk over a row's
   children serves every kind, and the special cases keep only their checks. `WideMul`, `ScaleDown`
   and `PairMul` never reach it: `VarkaDecimalLowering` replaced them.
3. **No order hangs on a hash.** `HashMap` and `HashSet` are iterated in five places of `Analysis`
   (`:522`, `:718`, `:1149`, `:1251`, `:1512`); each asks "is there one", "do all", or sets
   independent facts. What has an order already has it: `topoOrder` and `nullTestedConditions` are
   lists, and `planMaterialized` and `stripPlan` use `LinkedHashMap`s.
4. **One set goes by object**: `validityOnlyWidenings` (`:312`), the narrow widenings under a null
   test in a kernel on the long lane. Compiled kernels are interned, so equal is the same there
   already. Only IR built by hand can hold an equal widening elsewhere; `VarkaKernelPlan` refuses
   that one before `Analysis` is asked, and `VarkaVectorIRSharingSuite` pins it.
5. **Who reads the facts**: `Slots` (it reads `wordOwner` 25 times), `VarkaVectorWalk`,
   `VarkaBodyEmitter`, the family lowerings, and `VarkaLoopEmitter`, with records in hand. They move
   in rows 831 to 833.
6. **The readers hold records the analysis has not seen.** Lowerings build nodes while they emit and
   ask about them. Today a map answers `null` or false.
7. **`laneOf`, `narrowsAtStore` and the plan's refusals** come from `VarkaKernelPlan`, which works
   on records. This plan leaves it alone, and with it `VarkaEmitBudget` and `VarkaEmitCost`: row 831
   moves the three. Row 832 moves `VarkaDecimalLowering`, `VarkaDecimalIntArm` and `VarkaBatchArgs`.

## 3. The design

### 3.1 The mechanism

**The table.** `VarkaLoopEmitter.analyze` makes `var rows = new VarkaNodeRows()`, loads the outputs,
and passes both to `new Analysis(rows, outputRows, ...)`. It is a table of its own an emission, made
after the decimal lowering. It is not the compiler's table of row 829: a kernel often reaches the
emitter from the cache's key, on an executor, with no compile before it.

All rows are there before the analysis begins, so facts are arrays of the table's size, and **the
analysis adds no row**. An `assert` at its end compares the size.

**The walk** asks nothing of row numbers. `analyze(int row)` visits the outputs in their order and
children from the left, as today, and `topoOrder` becomes an `int[]` in the order of the visits.
Loops over "all nodes" go over `topoOrder`, never from 0 to the size.

**For the readers**, `Analysis` keeps methods that take a record:

```java
long columnsOf(VarkaVectorIR node);            // today analysis.columns.get(node)
WordOwner wordOwnerOf(VarkaVectorIR node);
Refusal refusalOf(VarkaVectorIR node);         // null when none, as the map answers
```

one for each map that other classes read, each `int row = rows.find(node)` and then the array.
`find` answers `NONE` for a node that is not in the table, and the method gives what the map gives
today for a missing key. `find` and not `row`: adding a lowering's own nodes would put them outside
the arrays. Reads of the fields outside `Analysis` become calls of these methods; nothing else in
those classes changes. They go with rows 831 to 833, as their callers begin to hold rows.

**Texts of refusals** print the record: `rows.record(row)`, whose `toString` is the bounded text of
today, and the class name is the kind's record name.

### 3.2 830a: facts about one node

| today | then |
| :--- | :--- |
| `columns` | `long[]` |
| `height`, `lineNumbers` | `int[]` |
| `skipping`, `analyzed`, `validityOnlyNarrow`, `validityOnlyWidenings` | `BitSet` |
| `topoOrder`, `nullTestedConditions` | `int[]` with a count |
| `wordOwner`, `pureWord` | `WordOwner[]`, `WordExpr[]` |

- `analyze`'s switch goes over `VarkaNodeKind` with no `default`. Kinds with no check of their own
  share one case. `analyzeOp(int row, boolean skips)` takes the children from the table. Its long
  test of which parents may have a condition as a child becomes a method
  `takesConditions(VarkaNodeKind)`, a switch with no `default`, beside `isFinishCondition(kind,
  index)`.
- The restricted operands are asked by row (`VarkaNodeFacts.props`, `admits(rows, row)` of row 829).
- `WordOwner.Own(node)` keeps its record, `rows.record(row)`: `Slots` compares and prints it until
  row 831.
- `ownerOf`, `pureOf`, `pureFold` and `planBitmapPass` go by row. `lineNumbers` is given in the
  order of `topoOrder`, as today.
- `registerInput`, `requireOneStride` and the input sets are by column number and stay.
- What 830b moves reads 830a's facts through rows and keeps its record maps for one pull request.

**Preloading, for a test.** `VarkaLoopEmitter.emitPreloadedForTest(...,
UnaryOperator<List<VarkaVectorIR>> order)`, a twin of `emit`. It lowers and narrows the outputs as
`emit` does (`lowerAllAndShared`, `VarkaDecimalIntArm.apply`), gives them to `order`, and loads the
nodes that come back into the table, in that order, before the outputs. A node can only follow its
children, and `row` loads missing children from the left. So `order` must list **every node,
children before parents, siblings in the order the test wants**; to list a root first would only
repeat the usual load.

### 3.3 830b: facts about paths

| today | then |
| :--- | :--- |
| `armChains` | `List<List<ArmStep>>[]` |
| `condReach`, `condReachInOrder` | `BitSet[]`; the order is that of `topoOrder` |
| `refusals`, `wrapAt` | `Refusal[]`, `BitSet` |
| `materialized`, the strip plan and its guards | the same maps, in first-met order, keyed by row |

- `collectReached(int row, BitSet into)` replaces the static one over records.
  `anyReadsCheckIntOverflow` loads its roots into a table of its own.
- `collectRefusals`, `collectWraps`, `unqualifyArmCycles`, `assignArmChain`, `planMaterialized`,
  `stripPlan` and `stripChainsAvailable` keep their order of visits and their early exits. `BitSet`s
  replace `HashSet`s only where 2.3 says that order is not used.
- **`ArmStep(IfElse node, boolean thenBranch)` keeps its record**, the one of `rows.record(row)`.
  `Slots`, the walk, `VarkaBodyEmitter` and three test classes read it; it goes by row with them.
  `refusalsForTest` and `guardsForTest` keep their form and translate through `rows.record`.
- `stripPlan` knows that its answer is stale by the size of `topoOrder` and of `armChains`. An array
  has no such size: `Analysis` counts the rows that were given a chain.

### 3.4 What is deliberately unchanged

What is analysed, in what order, and every refusal's text. `bodyUses` (counted by `Slots`),
`programOf` (`VarkaBatchArgs`) and `sharedWords` (`VarkaDecimalLowering`) stay keyed by record until
their owners move. `VarkaLoopEmitter.fitsBudgets` stays.

### 3.5 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/Analysis.java` | a, b | 3.2, 3.3 |
| `varka/VarkaLoopEmitter.java` | a, b | the table; preloading; the test methods |
| `varka/Slots.java`, `VarkaVectorWalk.java` | a, b | field reads become calls |
| `varka/VarkaBodyEmitter.java`, the family lowerings | a, b | the same |
| `VarkaAnalysisRowsSuite.java` (test, new) | a, b | section 5 |

Hand-kept lists: none.

## 5. Tests, and what each is for

What stays byte for byte: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json` and `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes
(`VarkaShapeCacheSuite` pins two), the reproduction texts (`VarkaReproductionSuite`), and
`sql/varka/egraph/class_digests.tsv` of row 827. Only the last sees a moved line number. Beside them
run the emitter suites, those that ask `refusalsForTest` and `guardsForTest` (`VarkaGuardEdgeSuite`,
`VarkaSmallTreeSuite` and the proofs among them), and the fuzz differential. New, in
`VarkaAnalysisRowsSuite`:

- **"the order of row numbers does not show"** (a). For K3, K2 and 200 fuzz shapes: the class
  emitted as usual, and three times with the kernel's nodes preloaded, are equal byte for byte. The
  three walk outputs and siblings from right to left, and in an order shuffled with two seeds. Many
  shapes, such as `year(col)`, have one order only, so no shape alone must differ: the test counts
  the shapes in which some node got another row number, and requires at least one in each of the
  three corpora for each of the three walks. Section 9 records the counts. It fails when a loop goes
  over rows instead of `topoOrder`. This is the test `PLAN.md` 3.1 asks for; rows 831 to 833 keep
  it.
- **"an unknown node is unknown"** (a). Each accessor, given a record that is not in the kernel,
  answers as the map did, and the table is not larger afterwards.
- **"the analysis adds no row"** (a), over the same shapes.
- **"every refusal says what it said"** (a, b). For each `throw` of `Analysis`: a kernel that
  reaches it and the text, committed in the first commit from the old code. Those that no kernel can
  reach are listed in the test with the reason.
- **"arm chains by row"** (b). For the shapes of `VARKA-79.md` 3.3 and 200 fuzz shapes with an
  `IfElse`, `guardsForTest` gives what it gave: compared with a digest committed from the old code.

## 6. The measurement

One pair run a part, against the merge base (a blank `base`); the benchmark also prints the bytes
allocated (row 845):

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f pair=true \
      -f rounds=5 -f class=VarkaEmissionBenchmark

**Rule.** While records and rows live side by side, a lookup by record costs more than it will. Up
to 10% slower: section 9 names it and row 833 must win it back, which its own run shows. Over 10%:
`find` is at fault, called for one node again and again; the caller keeps the row. A part does not
merge over 10%.

### 6.1 Predictions, registered before the run

1. No committed file moves.
2. 830a is up to 10% slower in "bytes only": `Slots` asks `wordOwner` once a node and use. 830b is
   within the noise.
3. The order test finds nothing in 830a and one loop in 830b.

## 7. Risks

1. **A refusal that is lost** emits a kernel that must not be. The committed texts and the fuzz
   differential are the net.
2. **`find` compares by content**, where a map with a record's cached hash was quick.
   `VarkaNodeRows` remembers each record object it has met; a lowering that builds the same node
   again pays the compare.
3. **`Analysis` is touched by most emitter work.** Milestone 11 has no other emitter row before 837;
   830a and 830b go one after the other, soon after each other.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 830a | the table, facts of one node | about 900 | 828, 829 | 836 |
| 830b | arms, refusals, strips | about 850 | 830a | 836 |

If 830a passes 1,000 lines, the word algebra (`wordOwner`, `pureWord`, the bitmap pass) becomes a
pull request between the two.

Owner's questions of `PLAN.md`: no answer changes this row. Were question 4 answered otherwise and
the graph dropped, this row would still stand: facts by row are worth having for themselves.

### 8.1 Part 830a, the build sheet

- **Title:** `[VARKA-830] Keep what the emitter knows of a node in arrays by row`
- **Branch:** `varka-830a-analysis-facts`, from master after 828 and 829 merged. **Builder:**
  Opus-class.
- **Size:** analysis 480, readers 120, loop emitter 60, tests 220, plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -c 'new Analysis(' -- '*/main/*VarkaLoopEmitter.java'` prints 1, and no other file has
   one.
2. `git grep -n 'analyzeOp(' -- '*/main/*varka/Analysis.java'`: for each type that milestones 9 and
   10 added, the children are those of `childrenOf`, in order. If one is not, its case keeps its own
   list and says why.
3. `git grep -nE '(Map|Set)<VarkaVectorIR' -- '*/main/*varka/Analysis.java'` lists the maps and
   sets. Each is in a table of 3.2 or 3.3, or in 3.4. A new one goes to 830a if it holds a fact of
   one node.

Counts that will have moved: how often other classes read each field:

    git grep -nE 'analysis\.(columns|wordOwner|pureWord|topoOrder|skipping|lineNumbers)\b'

Steps:

1. Commit the texts of the refusals and the suite's first form, green on the old code.
2. The accessors by record over the old maps, and every outside read through them. Nothing else
   moves.
3. The table and the preloading.
4. The walk, then the arrays, one table row of 3.2 a commit.
5. The order test.
6. The pair run; section 9.

### 8.2 Part 830b, the build sheet

- **Title:** `[VARKA-830] Follow arms, refusals and strip calls by row`
- **Branch:** `varka-830b-analysis-paths`, from master after 830a merged. **Builder:** Opus-class.
- **Size:** analysis 500, readers 60, test methods 60, tests 210, plan 20.

**B0.** The third command of 8.1 now prints only what 3.3 and 3.4 name. For each loop over a
`HashMap` or `HashSet` that milestones 9 and 10 added: does its result depend on the order? If so,
it is a fault of today's code; stop and report.

Steps:

1. Commit the digest of `guardsForTest` from the old code.
2. `collectReached` and the reach sets.
3. Arm chains; the test methods.
4. Refusals and wraps.
5. Materialized prefixes and the strip plan.
6. The pair run; section 9.

## 9. Outcome

Not started.
