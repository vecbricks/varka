# Varka Milestone 11 Plan: e-graphs as the compiler's foundation

*Written 28 December 2026, while milestone 9 runs. The owner set the theme on 27 December 2026:
`m10/SCOPE.md` item 174. The decisions in section 1 are fixed; this plan works inside them. No row
starts, and no spike starts early, before milestones 9 and 10 close. The owner answered the
questions of section 8 on 1 January 2027; decisions 11 to 17 say what the answers changed. Question
14 came after that and is open.*

The rows have letters, and since 28 December 2026 the numbers 827 (A) to 852 (Z); 876 (AA) and 877
(AB) were added on 1 January 2027. Section 5 has both. Varka was read at master `255d642d054`, and
line numbers are of that commit. Most files named are in `sql/catalyst`, package
`org.apache.spark.sql.catalyst.expressions.codegen` and its subpackage `varka`. jegg was read at its
commit `2e13186`, and milestone 12's plan at commit `b0139a7e928` of its own branch; neither is in
this tree. Milestones 9 and 10 will add nodes and move lines, so each row counts again before it
starts.

Words used below:

- **Kernel**: the generated class that computes a batch of rows for one or more output expressions.
  A **lane** is one value's place in a vector register, and "the int lane" or "the long lane" its
  width. A **shape** is a kernel without the values of its literals.
- **IR**: the tree of typed nodes that a Spark expression is compiled to, before bytecode.
- **e-graph**: a table of nodes in which equal nodes are kept in one *class*. A node's children are
  classes, so one node stands for many trees.
- **Rule**: a pair of patterns that always give the same value. Applying a rule adds the other form
  to the class and removes nothing. Applying rules until nothing new appears is *saturation*.
- **Extraction**: choosing one node from each class that is needed, by cost.
- **Decline**: a kernel never raises an error. When a *guard* finds a value that would overflow or
  leave its range, the kernel gives the batch back, and Spark's row path computes it or raises.

## 1. The question, and what "done" means

**Can one structure hold every equal form of a value, and one cost decide for the whole kernel
which forms are used, with the answers Spark gives?** Today each such choice is made by hand and
alone: how a time zone is applied, how a division is done, on which lane a value lives, what is
shared between outputs, and most of the emit options.

**The owner's decisions (27 December 2026).**

1. **The theme**: e-graphs as the foundation of the compiler, before joins, a Parquet scan, strings
   or a code generator of our own.
2. **Six parts, in this order**: the IR as rows of flat arrays; a node for each meaningful step
   that several expressions share; the rewrites as rules; extraction by measured cost; facts on
   classes; lowerings and physical forms as members of one class.
3. **A gate after part 4.** Parts 5 and 6 are built only if the graph's kernels are no worse than
   today's in speed, emitted bytes and compile time, cold and warm, and better on a share of the
   shapes that is fixed beforehand (section 4).
4. **Varka owns the rows.** The range analysis, the shape key, the emitter and the e-graph read one
   table, whose schema is Varka's.
5. **jegg is ported, not depended on.** jegg is the owner's e-graph library. Its algorithms are
   written again over Varka's table, in a package that can later be taken out as a library. Until
   then jegg is the reference that the port is compared with.
6. **Shared steps, not every operation.** `Civil(d)` becomes a node; a multiply or a shift inside it
   does not.
7. **Exact answers.** No floating sum is commuted or associated, and no error is raised in another
   order. Each rule is proved for every input by the solvers of `sql/varka/proofs` before it is
   admitted, or carries the reason why it cannot be.
8. **A budget** of nodes and time for saturation; past it the compiler emits what it emits today.
9. **Forms of a column.** The Parquet source of milestone 12 returns Arrow batches whose columns may
   come in different forms, dictionary codes for example. Part 6 must name these forms as physical
   forms that extraction can choose between.
10. **Nothing is built before milestones 9 and 10 close**, jegg's missing cost over children's facts
    (its issue #122) included.

**The owner's decisions (1 January 2027)**, where they differ from what this plan had as its
default; section 8 has every answer:

11. **The gain counts at 512 bits.** In the owner's words: "Yes, I mostly care of 512 bits". The
    gate's gain must show there. At 256 and at 128 bits no kernel may get slower (section 4).
12. **After a no the graph is kept as a test tool** that looks for missed rewrites (section 4).
13. **The tests move to the node table too**, after the gate (row AB).
14. **The low word of a decimal product becomes a form** as well (row W, part 849c).
15. **Column forms are built as 3.6 says**, without the five simplifications that row X had planned.
16. **A trial comes early: three nodes are described once**, and the vector code, the scalar code
    and the solver's form are made from that one description (row AA, section 3.7).
17. **No trial of an "inventor"** that looks for new rules at night.

Decided later, and in no row here: whether scalar code of Varka's replaces Catalyst's code
generation, and whether Varka is used outside Spark.

### 1.1 Goals

- **G1. One table.** *Done when* no class under `src/main` reads a node as a Java record, and
  `emitted_bytes.json`, every committed shape hash, `coverage.json` and `width_audit.json` are byte
  for byte what they were before part 1.
- **G2. Shared steps are nodes.** *Done when* the emitter has no key of its own for the calendar
  prefix (`Slots.chronoPrefixTmp` is gone) and G1's files still have not moved.
- **G3. Rules with proofs.** *Done when* each rule names a proof that both solvers accept, or the
  reason it has none, and a suite fails for a rule with neither.
- **G4. Same answers.** *Done when* the fuzzers have run seven nights with the graph on and no
  mismatch is open.
- **G5. The gate is answered** with the numbers of section 4, committed, whichever way it goes.
- **G6. Fewer hand-made choices** (only after a yes). *Done when* three choices that are emit
  options or fixed forms today are members of a class, priced, and never slower than the default at
  512, 256 and 128 bits: the zone lookup, the division by a constant and the low word of a decimal
  product. **Two of them are real choices. The third is built for completeness**: no price is
  expected to pick the other low word, unless a run says otherwise (`VARKA-849.md` 2). And of the
  two, the zone lookup has had nothing to choose at the widths measured so far (`VARKA-848.md` 2).
- **G7. A column in its own form** (only after a yes). *Done when* a kernel takes a column as plain
  values, as a dictionary, as packed codes, as one value, as runs and as a base plus offsets, each
  correct against the plain form and read by nodes inside the kernel (3.6), and the plan gives
  milestone 12's scan the accepted forms with their costs.

### 1.2 What is out

- Joins, a Parquet scan, strings, the code generator of item 105. They come after, in no decided
  order.
- Equalities that hold only inside one arm of a condition. In `IF(x <> 0, a, b)` the graph does not
  learn `x <> 0` for `a`.
- Floating-point algebra of any kind, also as an option.
- Sharing one kernel between queries that differ in slot order (item 85 step 6). There is no corpus
  of real queries to measure the gain on.
- A solver at run time, parallel saturation, and extraction that proves its result optimal.

## 2. What exists today

### 2.1 A node

- `VarkaVectorIR.java:156` is a sealed interface. 74 records in 13 files named
  `Varka<Family>Nodes.java` implement it. Children are record components, so a kernel is a graph of
  Java objects.
- Records with children keep a structural hash, computed once (`hashOf`, `:611`). Constructors
  refuse trees of the wrong lane.
- Two nodes are equal by record equality. An equal copy costs a walk, so `sameStructure` (`:1538`)
  walks with a memo, and an `Interner` (`:1606`) makes equal nodes one object within a compile
  (`VarkaExpressionCompiler.java:607` and `:1007`). Two paths do not intern: the split of a
  predicate and the check that one entry fits a kernel alone (items 135 and 144).
- `childrenOf` (`:1672`) and `withChildren` (`:1765`) list every kind once more.
- `canonical` (`:1008`) prints a tree as text. The hash of that text is in committed files and in
  the names of generated classes.
- A literal's value is not in the IR. `LiteralSlot(index, lane)` points into a table, so queries
  that differ in a literal share a kernel.
- `VarkaShapeKey.java:60` is the key of the class cache: the output trees, the counts of inputs and
  literals, 88 emit options and a flag. It holds records.

How much code reads records, by grep at the base commit, so about:

| what | where | count |
| :--- | :--- | ---: |
| `case` or `instanceof` on a node record | 28 main files | 1,024 |
| of them in `Analysis`, `Slots`, `VarkaVectorWalk`, `VarkaRangeAnalysis` | | 442 |
| constructions in the compilers | main | 690 |
| constructions in the emitter, node files left out | main | 386 |
| constructions in tests | `sql/catalyst`, `sql/core` | 6,113 |

### 2.2 The rewrites, and where the order loses something

There is no rewrite stage. Each rewrite happens where its author needed it, once. (`X:n` is line `n`
of `X.java`.)

| rewrite | where | what the order loses |
| :--- | :--- | :--- |
| drop a check a range proves away | `VarkaNodeCompiler:1681` | a later guard cannot help |
| a day plus an offset | `VarkaChronoCompiler:569` | two shifts stay two additions |
| guard a calendar function's operand | the same, `:998`, `:1107` | placed per function |
| guard a date column | `VarkaRangeAnalysis:538` | other entries' guards are not seen |
| move a condition to another lane | `VarkaConditionCompiler:399`, `:657` | decided per conjunct |
| pick the kernel's lane | `VarkaExpressionCompiler:586` | earlier outputs decide for later ones |
| balance `AND`, `OR`; sort `IN` | `VarkaConditionCompiler:1340`, `:1266` | nothing known |
| split a decimal product into words | `VarkaDecimalLowering:175` | comes after other choices |
| short decimals on the int lane | `VarkaDecimalIntArm:67` | all outputs or none |
| share the calendar prefix | `VarkaChronoLowering:442` | the IR does not show it |
| group outputs into methods | `VarkaLoopEmitter:1357` | greedy in output order |

Three losses are visible in the code or its comments:

- **`year(add_months(d, k))`** splits the date into year, month and day, shifts the month, builds a
  day number, and splits that again.
- **`year(d), year(d2), month(d)`** computes the prefix of `d` twice. The comment at
  `VarkaLoopEmitter.java:1343` calls it a known limitation, and a suite pins it.
- **`a + b` and `b + a`** are two nodes. Item 137 lists what may be done about it.

How often any of this happens in real queries is **unmeasured**. Item 85 guesses that algebra alone
changes the cost of under one shape in ten, and that grouping is the larger gap.

**Two node kinds are ahead of their users.** At the base commit only tests build `BoundedDivide`
(`VarkaDivisionNodes.java:245`) and `ToLocal`; no compiler does. `ToLocal` gets its users in
milestone 9 (rows 682 to 690). `BoundedDivide` is a ready example of a form nobody chooses.

### 2.3 Costs

- `VarkaEmitBudget.java` holds hand-set weights and limits: the calendar prefix weighs 29 (`:640`),
  a group takes 16 (`:595`) or 400 where a prefix is shared (`:612`), a method 93 call sites
  (`:208`) and under 8,000 bytes (`:76`), past which HotSpot does not compile it.
- `VarkaEmitCostTable.java` holds fitted prices: **bytes and call sites, not time**, at 16 int lanes
  and default options. Some prices are negative (`And/INT`, `:55`). On methods of 2,000 to 7,999
  bytes the median error is 2.5% (`emit_cost_audit.json`).
- **No committed table gives the time of a node.** `m9/VARKA-662.md` 4.10 warns that a chain is not
  the sum of its parts, and row 662 times whole loops of one family.
- Sharing can lose. 64 outputs `year(d) + k` take 2.6 ns a row in 5 methods and 243.1 ns in one
  method past the call-site budget (`VarkaSharedPrefixBenchmark-jdk25-results.txt`).

### 2.4 Compile time and memory

All on one laptop (Ryzen AI 9 HX PRO 370), warm but for the last row, from September and October
2026, before much of milestone 8.

| step | time | file |
| :--- | :--- | :--- |
| expression to IR, 4 to 6 outputs | 4 to 9 us | `VarkaCompileBenchmark-jdk25-results.txt` |
| expression to IR, 60 mixed outputs | 229 us | the same |
| IR to bytes and a defined class, `year(d)` | 72 us | `VarkaEmissionBenchmark-jdk25-results.txt` |
| the same, four calendar outputs | 167 us | the same |
| IR to bytes, 100 outputs of four operations | 8.3 ms | the same |
| first run until the JIT is done, 16 outputs | 2 s | `VarkaColdPathBenchmark-jdk25-results.txt` |

- The IR is compiled **again in every task**: `VarkaKernelEvaluator.java:197` and
  `VarkaFilterEvaluator.java:135` call the compiler, and only then is the class cache asked.
- Memory allocated by one compile: **unmeasured**. A node's size is known from a spike that is no
  longer in the tree: 24 bytes as a record, 32 as a row (`m7/VARKA-291.md` 9.8).
- jegg's benchmark (its file ProjectionBenchmark-jdk25-results.txt), a projection of 64 nodes and
  20 rules. Limit of 200 nodes: 0.21 ms to saturate and extract warm, **8.7 ms cold**, 446 KB
  allocated. Limit of 1,000: 2.9 ms warm, **about 32 ms cold** (8 to saturate, 24 plus or minus 15
  to extract), 3.1 MB. Both runs stopped at their limit. For scale, a first run of 16 outputs takes
  105 ms, of 100 outputs 364 ms (`VarkaColdPathBenchmark-jdk25-results.txt`).

### 2.5 Where the code and the decisions disagree

The decisions stand. There are **eight** points, each with how the plan reads it.

1. **The compile-time half of the gate.** Saturation adds work: jegg's 0.21 ms is about three times
   what `year(d)` takes from expression to class. "No worse" read strictly on a warm compile of a
   new shape cannot be met. Nor can it cold: the band of a first run is under 3% for 32 outputs
   (143 ms), and jegg's 8.7 ms is 6%. Section 4 caps the added time instead; the owner agreed
   (question 1).
2. **A budget "of nodes and time".** With a clock, one query could compile to two kernels on two
   machines, and committed hashes would stop being stable. Item 11 forbids a wall-clock limit for
   that reason, and jegg has none. The plan counts work instead of time; the owner agreed
   (question 2).
3. **"Measured cost".** The only fitted prices are bytes, and some are negative, which jegg's
   extraction refuses. A table of times has to be made first (row P).
4. **"About 45 of the 65 operations"** that `year`, `month` and `day` share: the 65 of
   `m4/VARKA-32.md` is for four fields. Today's weights say 29 shared of 43 for the three. The
   reason for the node is unchanged.
5. **"No interface in the hot path"** and "facts and costs stay outside the package". Facts and
   costs are therefore called once per new row or per candidate through one abstract class with one
   implementation. Matching and rebuilding call neither.
6. **The table belongs to Varka, but the port may not import Varka's IR.** So the class that owns
   the columns sits in the port's package and knows a kind as an `int`. Varka's enum of kinds and
   its typed readers sit outside.
7. **The analysis speedup, 2.8 to 7 times**, was measured on a stand-in. It is not promised here.
8. **`PLAN_EGRAPH_PORT.md`** still says that Varka will depend on a released jegg. Row A corrects
   it.

## 3. Design

### 3.1 Part 1: one table

**The class.** `NodeTable`, final, in a new package `varka.egraph`. One table per compile, used by
one thread, dropped afterwards. A row id is an `int`, given in order of creation, so children always
have smaller ids than their parent. Eight `int[]` columns, 32 bytes a row:

| column | holds |
| :--- | :--- |
| `kind` | the number of the node kind |
| `c0`, `c1`, `c2` | child row ids, -1 for none |
| `w0`, `w1` | payload: small numbers, a long in two halves, or an index into a side list |
| `hash` | of kind, children and payload |
| `meta` | lane, count of children, whether something is in a side array |

- `PairMul`, `MathFinish` and `ScaleDown` can have more than three children. Theirs are in a side
  `int[]`, with offset and count in `c0` and `c1`.
- A payload that does not fit two words (`BigInteger`, lists, four ints) is one entry of a side list
  that keeps equal entries once, so equal payloads have equal indexes.
- `add(kind, children, payload)` returns the row that is already there or a new one. So **equal
  means the same id**, and interning is no longer a step that a path can forget. This closes items
  135 and 144.
- Rows are never changed or removed.

**Kinds.** An enum `VarkaNodeKind`, each with a fixed number that is never used again. Code that
handles every kind uses a `switch` *expression* over the enum with no `default`, which the compiler
still checks. What is lost is reading fields by a record pattern; a class of static readers
(`VarkaNodes.offset(t, row)`) takes its place. The checks that record constructors make, derived
fields such as `BoundedDivide.of`'s, and `props()` move to one builder method and one entry a kind.

**Positions.** Some code asks "is this very object the restricted operand of its parent"
(`VarkaRangeAnalysis.java:596`). With ids, two equal operands are one row. So the question becomes
"is operand number `i` of this kind restricted", asked by position. The condition of `MathFinish`,
exempted by position in `Analysis.java:2246`, already works this way.

**Records and the table side by side.** The table grows from the emitter backwards:

1. `VarkaNodeRows` translates records to rows and back. During the move the table also keeps the
   record of each row, so code that has not moved asks `record(row)` and works as before.
2. The emitter's entry point loads the outputs into a table. Consumers move one at a time: printing
   and keys, range analysis, `Analysis`, `Slots` and grouping (with `VarkaKernelPlan`,
   `VarkaEmitBudget` and `VarkaEmitCost`), the walk and its lowerings (with `VarkaDecimalLowering`,
   `VarkaDecimalIntArm` and `VarkaBatchArgs`).
3. The compilers build rows directly, a family at a time. The kept records are then dropped.
4. The records and the translator **move to the test tree**. 6,113 constructions in tests stay as
   they are, and the grammars, the shrinker and the reference evaluator go on reading records. A new
   node then needs a kind in main and a record in test; the exhaustive switches fail to compile
   until both exist.
5. **After a yes at the gate the tests build rows too** (question 5, row AB), and the records go.
   Not before: that no test was touched is the proof of part 1, and the gate compares kernels that
   the same tests hold.

A consumer is moved in one pull request, and its old code goes with it.

**How nothing moves.** Every pull request of part 1 is held to this list, with no file regenerated:

- `emitted_bytes.json`: the bytes of 1,099 coverage rows and of the fuzz shapes, at two widths and
  under the option arms;
- shape hashes and reproduction files: the canonical text is printed from rows and must be the same
  text;
- `coverage.json`, `width_audit.json`, `operator_census.json`, `emit_cost_audit.json`;
- a new suite: for every shape of `VarkaEmitCostCorpus` and every coverage row, records to rows to
  records gives an equal tree, and rows are equal exactly where records are.

Three orders must be kept for that, and each is written down in the code that keeps it: slots are
numbered at first use, outputs keep their order, and a shared node is emitted at its first use in a
walk from the left. Row ids must decide none of them. A test loads each shape with its nodes added
in another order and expects the same bytes.

**The shape key.** A row id means nothing outside its compile. The key therefore copies the rows
that the outputs reach, numbered in walk order, into one `int[]`, plus the side entries. Equality is
`Arrays.equals`, so no walk can be exponential. It must separate exactly what record equality
separates, also where the text does not: the dividend bound of `ConstDivide` is in the record and
not in the text.

### 3.2 Part 2: a node for each shared step

- **`Civil(d)`** stands for the split of a day into era, year, month and day. It has several
  results. In the table it is one row, and small rows read it: `YearOf(Civil(d))`, and so on. A
  reader's payload names the result.
- `Civil` itself has no single value, so nothing but a reader may have it as a child. `NodeTable`
  knows kinds only as numbers and cannot check that, so Varka's builder refuses any other parent,
  as it checks lanes. Rows that a rule adds do not pass the builder: the builder checks each rule's
  patterns when the rule is registered, and a variable that stands for a `Civil` may appear only
  under readers. In tests the whole graph is checked after saturation.
- **Which results are needed** is computed from the readers. That is how the month step is left out
  when nobody reads it, as `elideChronoMonth` does now. The three calendar options stay.
- **Its inverse**, `DayFromCivil(y, m, d)`, sits under `make_date`, `add_months` and `last_day`.
- **The same for** the local time under the clock fields (`ToLocal`), the Thursday of an ISO week
  and the two words of a wide product (`WideMul`).
- **The registers.** A shared row keeps up to 8 values alive. The table does not know that; the cost
  of part 4 does.

**Nothing moves here either.** The records in the test tree do not change: `Year(d)` stays one
record. Loading it into the table makes two rows, and printing two such rows gives the old text
`year(d)`. The text stays unambiguous because no other tree prints it. So shape hashes, reproduction
files and the grammars' draws stay as they are.

### 3.3 Part 3: the rewrites as rules

**The graph over the table.** The graph adds its own columns beside the rows: the parent link of the
union-find, the children of each row as classes, the next row of the same class, and the list of
parents. The rows stay as they were written. The first `n` rows are the kernel as the compiler built
it, so **today's kernel can always be taken from the table**, also after saturation has stopped.

- *Union-find*: the smaller row id wins, as in jegg, so class ids are stable.
- *Hash of nodes*: from (kind, child classes, payload) to a row.
- *Rebuilding*: a union changes the child classes of the parents. They wait in a list; after each
  round every parent on it is looked up again, and if an equal one exists the two classes are united
  too, until the list is empty.
- *Matching*: a pattern is a small program over kinds and child positions. The classes to try come
  from an index by kind, in id order.
- *Order*: one thread, no hash iteration order, no clock. One input gives one result.

**The port.** From jegg: `EGraph`, `EClass`, `UnionFind`, `Matcher`, `Pattern`, `Subst`, `Rewrite`,
`Runner`, `BackoffScheduler`, `RunLimits` and later `Extractor`. Left out until something needs
them: patterns over several roots and the generic language layer. The package imports nothing from
Varka outside itself, and a suite reads its sources and fails if it does. Its own tests come along.

**Compared with jegg without depending on it.** A script run by hand, in jegg's checkout at a pinned
commit, writes traces for jegg's own test terms: after each round, the class of each node and the
counts of nodes, classes and matches. The traces are committed as test data, and the port must
reproduce them. egg's MIT notice comes with the port, as it is in jegg's `NOTICE`.

**A rule** is a Java value outside the package: a name, a left and a right pattern, a side condition
or none, and a proof or the reason for having none.

**What "equal" means.** `VarkaSmtNodes` already gives each node an outcome of three parts: does the
lane decline, is the value non-null, and the value where it is not null. **Two forms are equal only
if, for every input, they decline on the same lanes, are non-null on the same lanes that do not
decline, and hold the same value where they are non-null.** A value stored under a null may differ:
a proof for each node shows that no parent reads it (`VARKA-838.md` 3.1). *The owner chose this on
1 January 2027 (question 6).* This is what makes classes safe:

- *Null semantics* are in the second part.
- *Errors*: a rule may not remove or add a decline. If "one side may decline" counted as equal, two
  different values could each be equal to a declining form and so to each other.
- A rule that would drop an overflow check needs a side condition which proves that the check never
  fires. In parts 3 and 4 the condition asks today's `VarkaRangeAnalysis`; in part 5 it reads a
  fact. Until part 5 it may use only an answer that needs no check elsewhere. The range of a bare
  date column (`CONTRACT`) does, since the caller must guard each column the analysis reports
  (`VarkaRangeAnalysis.java:271`). So does the range of a day moved by a column, which rests on a
  guard the emitter adds and the analysis does not report (`:644`). Allowed are literals, the types
  of narrow columns, results such as a month, and a child under a `GuardedRange` that declines; one
  that gives null instead bounds only the rows that are not null (`:362`).
- Item 137's stricter rules stand on top of that: operands of an integral `+`, `*`, `greatest` or
  `least` swap only where neither can raise; only wrapping sums are associated; no floating `+`,
  `*`, `greatest` or `least` is touched; an operand in a restricted position stays in it.
- A guard is not free and is not equal to its child. It stays a node.

**The first rules**, in two groups:

1. *Today's rewrites, said as rules*: those of 2.2 that are choices between equal forms, such as
   dropping a check, a week's truncation as a next-day step, moving a condition between lanes, and
   the lowering of decimal products. Given a kernel without one of these rewrites, the graph must
   find the form that the compiler builds today; row M tests that.
2. *New ones*, each with what it needs to be true:
   - `Civil(DayFromCivil(y, m, day))` is `(y, m, day)`, which is `year(add_months(d, k))`. Only for
     a real date inside the calendar's guarded range: `add_months` clamps the day first, and
     `make_date` gives null or declines on a date that does not exist. The nulls and declines of
     `d`, `k` and the guards stay.
   - `date_add(date_add(d, a), b)` is `date_add(d, a + b)`. For the plain, wrapping nodes this holds
     for every int (`VARKA-840.md` 2.1); a literal shift that can leave the int range is a checked
     sum, another node, which the rule does not match. It pays only if `a + b` is computed before
     the loop, which row N checks. A sum of two slots is already a legal day offset
     (`VarkaOperandPosition.DAY_OFFSET`).
   - `datediff(date_add(d, k), d)` is `k` only where `d` is not null and `date_add` cannot
     overflow. With a nullable `d` the right side is "`k`, null where `d` is null".
   - Swapping and grouping as above, for integers only, so NaN and `-0.0` do not arise.
   - *Added on 1 January 2027.* One date split, or one division by a constant, above an `IF` in
     place of one in each arm, where both days are in the split's range (`VARKA-840.md` 3.5). After
     the gate: of two bounds on one value the one that its range always meets goes (`VARKA-847.md`
     3.5). Both are kept only if they fire in K1, K3 or K4, and the first only if its measured pair
     gains as well.

**Proofs.** For each rule a file under `sql/varka/proofs` is generated: the pattern variables are
free, the side condition is assumed, and the solver looks for an input where the outcomes differ.
"None" is the proof. The per-node meanings come from `VarkaSmtNodes`, so rules and kernels are
proved against the same definitions. Files are checked on each pull request
(`dev/varka_prove.sh --lint`) and solved each night by both solvers. A rule whose proof does not end
in time carries that as its reason, an exhaustive check at 16 bits, and a random check at full
width. The owner's review admits it, not the suite.

**Limits.** All are counts, so they are the same everywhere: a row limit of 4 times the kernel's
rows and at most 1,000, 8 rounds, and jegg's backoff for a rule that matches too often. The cap
follows jegg's times (2.4): a small kernel stays near 9 ms cold, and only one of 250 rows may cost
32 ms, where the first run is long too. Row R sets the limits once all rules exist. A kernel that
reaches the row or round limit is emitted as today, by decision 8, though what the graph holds by
then is correct too. A kernel that already has over 250 rows does not start.

**Beside today's compiler.** An internal option, off by default, puts the graph between the
compilers and the emitter. In tests a comparing mode builds both kernels, runs both, and compares
their answers with each other and with Spark. Nothing old is removed before the gate.

**What other engines taught** (read on 1 January 2027: the rewrite rules and cost models of DuckDB,
DataFusion, Halide, Cranelift, Herbie, ClickHouse, Polars, Velox, Trino, StarRocks and Spark).

| point | taken? |
| :--- | :--- |
| `year(d)` or `trunc(d, part)` against a literal as a range of days | Spark does it for `year` since SPARK-62680, which the next sync brings; question 14 asks about the rest, 3.8 |
| one heavy step above an `IF` | taken: `VARKA-840.md` 3.5, part 840c |
| a bound that always holds goes | taken: `VARKA-847.md` 3.5, part 847c |
| a comparison that two ranges decide as TRUE or FALSE | rejected: right only without nulls, and the graph does not know that a column is never null |
| a quotient divided again; a remainder of a small value | rejected: the one chain is a time's minute and second, where 849a's multiply by a constant takes the second division; no small value has a remainder taken. 849a counts what is left (`VARKA-849.md` 3.2) |
| four more planted false rules | taken: three in `VARKA-838.md` 5, the one on division in `VARKA-849.md` 3.2 |
| draws at a comparison's literal and beside it | taken: `VARKA-838.md` 5 |
| an alarm for two constants in one class | taken: `VARKA-841.md` 3.1 |
| a second pattern before a general swap | taken: `VARKA-838.md` 3.4 |
| Cranelift's limits of five | rejected: our kernels are compiled once and run many times; `VARKA-844.md` 3.3 names them as a way out |
| a dense `IN` list as a range | rejected: whether the values are dense would be part of the shape, and no list written out in K3 is |
| Spark's repair of casts around a clock change (SPARK-63330) | rejected here: it comes with the next sync of Spark |
| `IF` in `IF`, two comparisons as one, a `CASE` of TRUE and FALSE | rejected: `VARKA-840.md` 3.6 |

**Not once per task.** Since tasks compile again (2.4), the graph's result is kept in a bounded map
of the JVM: from the compiled rows, the options and the literal values that conditions read, to the
chosen rows. The second task pays one lookup. Column and literal numbers are never changed by the
graph, so the evaluator binds batches as before.

### 3.4 Part 4: extraction by measured cost

**The table of times.** For each kind and lane: ns a row at 512 bits on the EPYC 9V45 and at 256 and
128 bits on the EPYC 7763, measured in a loop of its own and in a chain. The column for 512 bits is
measured and never copied from the one for 256, since the gate's gain is judged there.
`VARKA-662.md` 4.10 says a sum of node times is not the time of a loop. So the cost of a kernel has
four parts:

- for each method, the sum of its nodes' times, each shared node once;
- a fixed price for each method, its loop and its loads and stores;
- a price for each value kept alive past the registers the machine has;
- hard limits, not prices: 93 call sites and 8,000 bytes a method, predicted by today's fitted
  table as it is. Its negative prices do no harm in a limit, and a refit would move today's bytes.

The model is kept simple until its order is shown to be wrong. **It is accepted if**, over pairs of
kernels it was not fitted on that differ by more than 5% in measured time, it orders at least 85%
correctly at each of the three widths, and the pair of `VARKA-58` (0.58x) is among them. If not,
extraction uses the number of operations and bytes, and the report of the gate says so.

**The choice.** jegg's `extractAll` works on all outputs together: it takes the cheapest node of
each class first, then tries single changes and keeps those that lower the cost of the whole. The
port does the same, with Varka's cost. A node may not reach itself. On equal cost today's form wins,
so a kernel does not change without a gain. Then the smallest row id decides. That is the same on
every machine, since the graph is made over a fresh table filled in walk order from the shape key
(`VARKA-836.md` 3.1), and the kernel's own rows come first.

**Grouping.** Which outputs share a method is part of the same cost. After the forms are chosen,
outputs may move between methods while the cost falls. The projection's order is kept for the
caller; only the methods change. This is what can repair `year(d), year(d2), month(d)`.

**Never worse than today, by the model.** Today's kernel is also priced. If the new one is not
cheaper by at least 2%, today's is emitted.

### 3.5 Part 5: facts on classes (after a yes)

- A fact belongs to a class and holds for each of its forms. When two classes are united, both facts
  hold, so the result is the tighter one. That is how equalities sharpen ranges.
- **Range**: a lower and an upper bound as longs. The answer today depends on whether the consumer
  wants a day or an int (`VarkaRangeAnalysis.java:166`); the fact is per value, so that moves into
  the kind (item 85 step 3).
- **Nulls**: never null, or null exactly where these inputs are.
- **Offset**: this class is that class plus a constant, for wrapping integers. The Thursday shift, a
  frame of reference and `datediff(date_add(d, k), d)` are cases. The fact is about values that are
  not null; the two classes may differ in their nulls, and a rule that uses it must keep them.
- **Encoding**: which physical form the class's values have (3.6). Row X builds it, with the forms.
- **Unconditional or guarded.** A column's date range is not known; it is an obligation that is
  checked per batch (`CONTRACT`, `:181`). A fact from it is marked with its guard. A rule that uses
  it gives a kernel that is right only behind the guard. So **extraction runs once per set of
  assumptions**: one kernel for batches in range, one for the others. That is the ladder that
  milestone 9 builds by hand for zones (`m9/VARKA-657.md` 3.5), with ranges filled once a batch
  (row 688). At most four kernels per shape, the last place kept for the one that serves most
  batches (question 10).
- **Literal values** may be read by a fact, but then the value's range is part of the result's key.
- **Cost that reads children's facts**, jegg's issue #122: the cost gets the row and the facts of
  its child classes. A division costs less when its dividend is known to be small.

### 3.6 Part 6: lowerings and physical forms (after a yes)

**Lowerings.** A choice that is an emit option today becomes several forms in one class, each with a
price and, if needed, a fact as condition:

| choice today | forms in the class | condition |
| :--- | :--- | :--- |
| division by a constant | `ConstDivide`, `BoundedDivide` | range of the dividend |
| `zoneForm` | one offset, 2 steps, 8 steps, later a table | range of the batch |
| `decimalWideMulLow` | one multiply, or the sum of limb products | none; the machine's price |
| `decimalSignWord` | stays an option: nothing around it changes which is best | |
| `decimalIntLane`, the lane of a value | stays an option (question 13) | |

An option disappears only when the extraction's choice is as fast as the best arm at all three
widths. Options stay as test arms where a suite needs to force one.

**A date** as a day number or as its civil fields, and a **time** as nanoseconds or as seconds and a
rest, are forms of one class (row W). They exist inside kernels only, never in memory between
operators. Item 11's other two forms of a date, `yyyymmdd` and month number with day of month, are
left out: no source gives them and no rule here needs them.

**The forms of a column.** The same idea at the kernel's edge. The value is one, and a node says how
it is read:

| form | node | who gives it | what a kernel gains |
| :--- | :--- | :--- | :--- |
| plain values | `Column` | every source | the form every kernel takes |
| codes and a dictionary | `Decode(codes, dict)` | Arrow, 8-32 bits | work once a distinct value |
| packed codes | `Decode(Unpack(w, bits), dict)` | milestone 12 | no unpacked column in memory |
| one value for the batch | `Splat(slot)` | a run, a partition column | work once per batch |
| runs (value and end) | `Expand(values, ends)` | Arrow, run-end | work once per run |
| base plus small offsets | `Add(base, narrow)` | nobody yet (`VARKA-850.md` 3.5) | a narrower lane, for comparisons |
| derived codes | today's weekday and trunc-level leaves | the evaluator | there today |
| a narrower lane | today's widened columns | the evaluator | more rows a vector |
| no nulls in the batch | today's dense body | the evaluator | no masks |

The rules follow milestone 12's plan (its section 2.5): a function of a decoded column is the
decoding of the function over the dictionary, `f(Decode(c, dict)) = Decode(c, f(dict))`, and a
filter becomes a set of codes. `f` reads one such column and otherwise literals. This must hold:

- A dictionary may contain a value that no live row has. If `f` declines on it, the batch must not
  decline: the entry is marked, and only a row that reads the mark declines.
- NULL is not in the dictionary, so `f(NULL)` is computed beside it. The same goes for a run or a
  whole batch that is null.
- Two codes may hold equal values, `0.0` and `-0.0` or two NaNs among them. So a comparison is
  evaluated on the values, and codes are compared directly only if the dictionary has no such pair.
- `base + offset` is computed on the wide lane and must not overflow for a row that is not null.
- A sum of `DOUBLE` over a run still adds row by row, because the rounding is per addition.

**This is built as written** (the owner, 1 January 2027, question 12). `VARKA-850.md` 3 has the
nodes. Two notes on the reading:

- `Expand(values, ends)` is a `Decode` whose codes are the numbers of the runs, so it needs no
  lowering of its own.
- The narrow lane of `base + offset` is reached by *comparisons*: `base + x < k` is `x < k - base`,
  computed on the narrow lane and joined to the rest as a condition of another lane is today. Any
  other use of the value is computed on the wide lane, inside the loop. So the lane of a *value* is
  not a choice of the graph, as question 13 has it.

**What milestone 12 gets.** For each column of a kernel, the plan carries the forms it accepts with
a price each. The scan gives the cheapest one it has. A kernel is compiled for a form when the first
batch in that form arrives, under the same cap as in 3.5. Decoding to plain values is always
possible. Milestone 12's row on columns in their own form does not wait for this part; without it
the scan uses a fixed rule.

### 3.7 The trial: one description of a node

*New on 1 January 2027 (question 36 of the list that the owner answered that day). No scope document
has notes on the idea; this section and `VARKA-876.md` are its first.*

Today a node is described three times, by hand: the lowering that writes its vector code, the
`switch` arm of `VarkaReference` that computes one row in Java, and the arm of `VarkaSmtNodes` that
gives the solver its meaning, or the reason for having none. The three can drift apart, and a fourth
reader, a kernel in scalar code, would be a fourth description.

The trial writes **three nodes once**, over a small set of operations (add, compare, choose, shift,
"decline if"), and gives that set three implementations: one writes vector bytecode, one writes
scalar bytecode, one builds the solver's term. The three nodes are a checked `INT` sum, `greatest`
of two ints and the division of a long by a constant: a decline, a rule for nulls, and a node whose
best code depends on the machine.

- **It is made early**, beside row S's part 1, in the test tree. No main code changes. Its answer is
  read before row F's first part rewrites the lowerings, if it is there by then: row F does not wait
  for it. Row AB, which rewrites the reference and the solver's side, does.
- **`VarkaReference` stays written by hand.** If the check came from the same description as the
  kernel, one mistake in it would be in both, and no test would see it.
- **The stop rule**: one pull request and one correction. It is a yes if the vector code of all
  three nodes is today's, or differs in a named place and is no slower, the scalar code agrees with
  the reference, the solvers accept the form, and the lines get fewer. It is a no if one of these
  fails, or if a node needs a special case that only one of the three implementations understands in
  more than one of its steps (`VARKA-876.md` 3.4). A fourth node needs the owner's word.
- A yes changes no row by itself. The owner is shown the numbers and decides whether rows F and AB
  are planned again.

The scalar kernel of the trial says nothing about replacing Catalyst's code generation, which the
owner decides later.

### 3.8 A comparison with a year, as a range of days (question 14; in no row yet)

*New on 1 January 2027.* `year(d) = 2021` splits each day into year, month and day, about 30
operations, and then compares. `d >= DATE'2021-01-01' AND d < DATE'2022-01-01'` says the same with
two compares. DuckDB, DataFusion, Trino, ClickHouse and, since 1 January 2027, Spark rewrite it so.
What follows is the design for the forms that Spark leaves. In Varka it would be a choice of the
**compiler** and not a rule of the graph, for two reasons: it needs new literals, which the graph
cannot make, and it changes which batches decline (below), which a rule may not (3.3). So it needs
neither the graph nor the gate.

**What Spark does** (SPARK-62680, apache/spark#61204, 4b58c05715c of 1 January 2027; not in this
tree, it comes with the next sync). Its optimizer rule `UnwrapYearInBinaryComparison` **replaces**
the comparison in the plan; it does not only add a filter for the data source. It runs in the
operator optimization batches, just before `UnwrapCastInBinaryComparison`, on every expression of
every operator: filters, outputs, `CASE WHEN`, join conditions, the `FILTER` of an aggregate. It has
no option of its own.

| | Spark's rule |
| :--- | :--- |
| comparisons | `=`, `<`, `<=`, `>`, `>=` with an INT literal on either side. `<>` is `NOT` of `=`, and an `IN` of one value becomes `=`, so both are covered |
| DATE | yes: a column or a field of a struct; for the four inequalities also a computed day |
| `TIMESTAMP_NTZ` | yes: the cast to a date goes too, and the bounds are timestamps |
| `TIMESTAMP` | yes, unless the zone changes its offset within two days of 1 January of that year or the next |
| nulls | NULL where `d` is NULL, as before; a NULL literal is not matched, and other rules fold it |
| years | 1 to 9998. 9999 is left out because its upper bound, 1 January 10000, is written wrongly to JDBC sources |
| left as it is | `IN` of two values or more (SPARK-62689), `<=>`, `=` over a computed day, which would be computed twice, timestamps of 7 to 9 digits under `=`, and `trunc`, `date_trunc`, `quarter`, `month` |

**What the sync gives Varka without a line of its own.** A filter over an Arrow-cached table, an
output and a `CASE WHEN` with `year(d) = 2021` reach the compiler as two compares, and the cache can
skip whole batches by their bounds of `d`. That is from reading the code: nothing was run. Two
things to do in the sync:

- `VarkaFusedCountSuite` uses `year(d) = 2021` and day 3000000 to make a kernel decline. The range
  answers that day, so the case needs another condition, such as `year(d) IN (2021, 2023)`.
- The six entries of K3 with a year against a literal are all `= 2021` over a column. The coverage
  table compiles them without Spark's optimizer, so they keep their date split there, while a
  session no longer has it. A gain on them in the gate is then no gain for a user.

**What is left for Varka**: `IN` of two or three years, until SPARK-62689; `<=>`; year 9999; `=`
over a computed day, where a kernel computes the day once and so has no reason to refuse; and all of
`trunc`. No entry of K3 has any of them. `quarter(d) = 2` and `month(d) = 3` are true in many
separate ranges, one each year, so they have no form here. With the year beside them they would be
one range, `year(d) = 2021 AND quarter(d) = 2`; that is not designed.

**The forms.** `S(y)` is the first day of year `y`. `part` is WEEK, MONTH, QUARTER or YEAR. `NOT`
and `<>` need no line of their own, and `y op year(d)` is read from the other side first:

| | `year(d) op y` | `trunc(d, part) op c`, `c` the start of a part, `n` the next | the same, `c` no start; `n` the start after it |
| :--- | :--- | :--- | :--- |
| `=` | `d >= S(y) AND d < S(y+1)` | `d >= c AND d < n` | `d >= n AND d < c`, which is empty |
| `<` | `d < S(y)` | `d < c` | `d < n` |
| `<=` | `d < S(y+1)` | `d < n` | `d < n` |
| `>` | `d >= S(y+1)` | `d >= n` | `d >= n` |
| `>=` | `d >= S(y)` | `d >= c` | `d >= n` |
| `<=>` | that of `=`, AND `d IS NOT NULL` | the same | the same |
| `IN`, one to three literals, none of them NULL | an OR of the lines of `=` | the same | the same |

- **Taken only if every literal qualifies**: a year of 1 to 9999, or a date `c` in those years. Any
  other form stays as today: a NULL or a column in the `IN` list, for which the compiler declines
  today and must go on so (`year(d) IN (2021, NULL)` is NULL and not false for a day of 2020); a
  longer list; a format of `trunc` that is no literal or for which Spark gives NULL.
- The bounds are slots like any literal (`VarkaNodeCompiler.intSlot`). Equal values share a slot, so
  the empty range is written with `n` and `c`, two values as in the column beside it, and not as
  `d >= c AND d < c`. So all years share one kernel, and so do a `c` that starts its part and one
  that does not. In an `IN` two years in a row share a bound and make another shape than two years
  apart. The OR is built of compares and not of the node `InRanges`, which keeps its bounds in the
  shape.
- Over `TIMESTAMP_NTZ` the bounds are the same days in microseconds, in long slots.

**Why it is right.**

- *Nulls.* Each compare is null where `d` is, so the whole is, under a `NOT` and in a column too.
  The impossible `=` is an empty range and not FALSE, for that reason; DuckDB had it wrong
  (16d5390a6e). `<=>` is never null, hence its second half.
- *Errors under ANSI, `trunc`.* Spark raises where the start of the part would leave the int range,
  so for a day in the first part of it (`DateTimeUtils.checkTruncDate`). No compare would show that.
  So over a DATE the operand of the `trunc` form, **a column or a computed day, stands under a
  `GuardedRange` in mode `FAIL` of 0001-01-01 to 9999-12-31**, `CONTRACT_MIN_DAYS` to
  `CONTRACT_MAX_DAYS`, where no start can leave the range. Any other day sends the batch to the row
  engine, which answers or raises as Spark does. Over a column this is the guard that a calendar
  function puts there today. A computed day is compiled as an ordinary one and not under a calendar
  function, so a shift by a column is a checked sum (`VarkaChronoCompiler.shiftedDay`), and the
  guard stands on its result. The case to test is `trunc(date_add(d, k), 'MONTH') = c` with `d` =
  1920-01-01, `k` = -2147465381: the sum fits, four days above the least int, and Spark raises for
  its month. An NTZ needs no guard: its days are within 107 million of 1970, and no start leaves the
  range.
- *Errors under ANSI, `year`.* It never raises, so its form has no guard. What the day itself can
  raise stays: `date_add(d, k)` is the checked sum here too.
- *Far days.* The form of `year` holds for every int, so a day outside years 1 to 9999 is answered
  and no longer declines its batch. That is the change of declines named above.
- *Both ends.* The largest bound is the first day after the last part that `c` or `y` can name, 1
  January 10000, or Monday 3 January 10000 for a week. Both fit.
- *Time zones.* A DATE and an NTZ have none. **Not for `TIMESTAMP`**, which Spark's rule covers:
  clocks go back across midnight (America/St_Johns, 7 November 2010, 00:01) and a day can be missing
  (Pacific/Apia, 30 December 2011), so the order of instants is not that of local dates. Spark lost
  rows so and repaired its cast with conditions on the zone (SPARK-63330).
- *Nanoseconds.* **Not for timestamps of 7 to 9 digits**: they are two words, and a bound is a
  compare of both. Right in principle, and no expression of `coverage.json` asks for it.
- *Left out.* `month`, `quarter`, `dayofyear` and `weekofyear` start again each year, so they do not
  rise. `extract(YEAROFWEEK)` does, with the Monday of its first ISO week as the bound, and no
  expression of `coverage.json` compares it. `date_trunc` gives a timestamp of a zone: see above.

**How it is proved.**

1. The argument is: `F` never falls, and at the two bounds and the days before them it has the
   values named. Then the lines of the table hold for every `d`. Generated as `date_preimage.smt2`;
   tried by hand with the checks of `VARKA-838.md` 5: `unsat` under both solvers, and `sat` if `F`
   may fall.
2. That `F` never falls, and its values at the bounds, are shown by running Spark's own functions:
   - `truncDate`, whose form is guarded to years 1 to 9999: every one of these days, at each of the
     four levels, in `VarkaDatePreimageSuite`;
   - `getYear`, whose form is used on any day: the same days in the suite, and **every int once**,
     in the first section of the benchmark below, whose results file is committed. If one day fails,
     the form of `year` gets the guard of `trunc`, and far days decline as today.

   A run by hand of the `trunc` columns in Python, 342,670 compares with random literals and the
   days around each bound, found no difference. For an NTZ the cast to a date rounds down, so it
   never falls either.
3. **`VarkaDatePreimageSuite`** (catalyst, Java) runs each line of the table with the option on and
   off against `VarkaReference`: `d` null, each bound and one day beside it (one microsecond for an
   NTZ), years 1 and 9999, and a far day, with the condition as an output and under `NOT`. It
   asserts that the kernel of `year(d) IN (2021, 2023)` has no split, and that each form that is not
   taken has today's key: a list with a NULL, with a column, with four years, with year 0. The case
   of the hidden error must decline. *Planted*: FALSE in place of the empty range; `<=` for `<` at
   the upper bound; the guard of a computed day left out.
4. **`VarkaDifferentialSuite`** (`sql/core`) compares with Spark itself, as a filter and as a
   column, in both ANSI modes, `year(d) IN (2021, NULL)` and the hidden error among them.

**Measured by hand first.** Both sides can be written in SQL today, so the first step has no
compiler code: `year(d) IN (2021, 2023)` against its two ranges, and `trunc(d, 'MONTH') = c` against
its range, in the benchmark below, twice at 512 bits. A form whose range is not at most 0.90 of the
time in both runs is dropped there. The range by hand has no guard, so for `trunc` it is a best
case.

**What it must gain.** `VarkaDatePreimageBenchmark` (`org.apache.spark.sql`, extends
`VarkaBenchmarkBase`) times an option, `datePreimage`, off against on, twice at each width, on the
machines and with the commands of `VARKA-840.md` 6:

| pair | what | decides |
| :--- | :--- | :--- |
| 1 | `year(d) IN (2021, 2023)` | whether the form of `year` stays |
| 2 | `year(d)` and `year(d) IN (2021, 2023)`; `trunc(d, 'MONTH') = c OR month(d) = 3` | where it is taken |
| 3 | `trunc(d, 'MONTH') = c` | whether the form of `trunc` stays |

**The rule.** A pair *gains* if on/off is at most 0.90 at 512 bits in both runs. It *loses* if at
one width it is over 1.03 in both runs. These numbers are fixed here and wait for no other row; 3%
is the least that section 4 allows for noise.

- The form of `year` stays if pair 1 gains and loses nowhere. That of `trunc` stays if pair 3 does
  the same. Each is decided by its own pair.
- Pair 2 takes neither away. It has no form without a split, since another field of the same day is
  read. If one of its two kernels loses, the forms are not taken in a kernel that reads a field of
  the same day elsewhere, 40 lines more.

*Prediction*: pair 1 takes 15% to 35% of its time at 512 bits, pair 3 20% to 40%; pair 2 stays
within 3%.

**What it costs**: one pull request of about 730 counted lines, no fewer than before Spark's rule,
since an `IN` is made of the lines of `=`: the bounds, a class
`VarkaDatePreimage`, 120; the three places of `VarkaConditionCompiler` (`compare`, `nullSafeEqual`,
`inArm`) 100; the option by `ADDING_AN_OPTION.md` 50; the two suites 280; the benchmark 100; proof,
lists and plan 80. Its default is on, so `emitted_bytes.json`, `golden_corpus.json`, `coverage.json`
and `width_audit.json` are regenerated. Milestone 12 narrows a filter to a range of a column in the
same way (`m12/PLAN.md` 2.4) and could call the same class; `year(d) = 2024` reaches it as a range
from Spark.

## 4. The gate after part 4

**What is compared**: the kernel without the graph and with it, at one commit, with parts 1 and 2 in
both. This is the plan's reading of "today's": the gate judges rules and extraction. What parts 1
and 2 cost is judged against the commit of row S's part 1, before row A: both are measured in one
pair run on one machine. The numbers that row S commits are a record.

**On what:**

| corpus | size | what it says |
| :--- | :--- | :--- |
| K1, `VarkaEmitCostCorpus`, as audited | 2,259 shapes, 2,000 of them fuzz | breadth |
| K2, those of K1 that are not fuzz | 259 | several outputs, where sharing matters |
| K3, `coverage.json` | 1,099 rows | every supported expression, mostly one output |
| K4, what fuses of the TPC and milestone 10 queries | row S counts | real queries |

**Where, and what each width decides.** *The owner's answer to question 8 was "512 bits", which was
not one of the offered ones. It is read so, and the owner confirmed the reading on 1 January 2027
("Yes, I mostly care of 512 bits"): the gain must show at 512 bits, and at 256 and at 128 bits it is
enough that no shape gets slower.*

| width | machine, through `benchmark.yml` | decides |
| :--- | :--- | :--- |
| 512 bits | EPYC 9V45 | the gain (N6), and that nothing is slower (N2, N3) |
| 256 bits | EPYC 7763 | that nothing is slower (N2, N3) |
| 128 bits | EPYC 7763, `-XX:MaxVectorSize=16` | that nothing is slower (N2, N3) |

- **Which AVX-512 machine.** GitHub's pool has several, and they are not alike. By the probe of
  `HARDWARE.md` a 512-bit loop does 1.99 times the work of a 256-bit one on the EPYC 9V45, and 1.33
  to 1.36 times on two Xeons; the EPYC 9V74 comes with AVX-512 and without. A gain must not depend
  on the draw, so one class is named: the 9V45. It was 6 of 26 draws in the last days of December
  2026, more than the 7763.
- **A draw of another CPU.** Every run of the gate is pinned with `expected-cpu`, since each is
  compared with another run of its width. On another CPU the job stops before it builds, and the
  workflow sends it again an hour later, up to six attempts. If no 9V45 comes, the run is dispatched
  once more a day later. After three days the rule of milestone 12's plan (its 6.1) holds: the
  first CPU with 512 bits that a run with no pin draws takes the 9V45's place. **Then it takes it in
  every run at 512 bits**: the A/A run is made again on it, the prices for 512 bits too, and the
  verdict names the CPU. No run on one class is ever paired with a run on another.
- **What changes with the width.** A form is chosen by the prices of the width, so the kernels that
  differ from today's are not the same at 512 bits as at 256. The list of shapes to time is made for
  each width by itself. K1 to K4, the 259 of K2 and the cap of 250 rows are counted before
  any width is known and stay as they are.

Shapes with the same bytes under both compilers are equal and are not timed. Of the rest all are
timed, or 300 drawn with a fixed seed if there are more, K2 and K4 first. K2 is part of K1. K1 and
K3 come from different sources, but a fuzz shape may repeat another or be a coverage row, so 2,259
and 1,099 are counts of entries; row S counts the distinct shapes.

**Go on only if all of these hold:**

- **N1, answers.** No mismatch in the corpora and in seven nights of fuzzing.
- **N2, speed no worse.** The limit `t` comes from an A/A run (row S): today's kernels as two
  separately defined classes, timed as in the gate, for as many shapes and widths as the gate may
  time (300 and 3). A *run* is one dispatch, both arms in turn on one machine; a second run is
  another dispatch. **Each width has a `t` of its own**, since 512 bits are measured on another CPU:
  the largest slowdown that an A/A pair shows in *both* of two runs at that width, and at least 3%.
  A shape is suspect at a width if it is slower than `t` in both runs. With 900 comparisons one or
  two suspects by chance are expected, so suspects alone are timed in two more runs. A shape fails
  if it is slower than `t` in all four runs of a width, whichever width it is.
- **N3, bytes no worse**, at each of the three widths. No kernel's methods are larger in total than
  today's, and no method is newly over 8,000 bytes. So today's predicted bytes are a hard limit in
  extraction, and the gate measures the emitted ones.
- **N4, cold compile.** The first run of a query in a fresh JVM is at most 10% longer, for each
  size of `VarkaColdPathBenchmark`, measured on the runner with `VarkaFirstRunBenchmark` of row S.
- **N5, warm compile.** A repeated shape is no slower than today. A new shape takes at most 0.5 ms
  more at the median and 5 ms more at worst, once per JVM. jegg's times fit: 0.21 ms at a limit of
  200 nodes and 2.9 ms at 1,000. The JIT then needs about 2 s for a kernel of 16 outputs.
- **N6, better, at 512 bits.** At least 26 of the 259 shapes of K2 (one in ten) are faster by 5% or
  by `t`, whichever is more, in both runs at 512 bits. So is at least one entry of K4, and that one
  in two more runs too: with 200 noisy entries one is easily lucky twice (`VARKA-846.md` 3.9). What
  256 and 128 bits gain is reported and decides nothing. Shapes of K2 past the row cap of 3.3 stay
  in the 259 and count as not better. Row S counts them before the gate; if fewer than 52 shapes are
  under the cap, the owner is asked again before anything is timed.

One shape that fails N2 or N3 does not end it: it is studied, and either the price or the rule is
corrected **once**, then everything is measured again. A second failure is a no.

**Prediction, to be scored.** N1, N2 and N5 hold after the one correction. N3 and N4 are the
closest: the byte prediction is off by 2.5% to 9% at the median, and cold is 10%. N6 is met
by grouping and by the shared calendar steps, not by algebra, and in K4 by one or two entries.
*Added on 1 January 2027, with the gain at 512 bits*: N6 is easier to meet than at 256 and 128
together. A 512-bit kernel has 32 registers and not 16, so sharing pays more. N2 is harder, with a
third width where a shape may be slower by chance.

**If the answer is no**, this stays and this goes:

- Parts 1 and 2 stay. They are judged by G1 and G2, and they pay by themselves: one meaning of
  equal, no exponential walks, no private keys for the calendar.
- A single rule that won somewhere stays as an ordinary rewrite, with its proof.
- The table of times stays, and grouping by cost too if it alone passed N2 to N5.
- **The graph, the matcher, the rules and the extraction move to the test tree and become a tool**
  (question 4). Main code keeps nothing that calls them, and no option turns them on. The last
  commit that has them in main is written here.
- **What the tool does.** It runs K1 to K4 through the rules and prints each kernel for which the
  graph holds a form at least 2% cheaper by the prices, with the rules that lead to it: a *missed
  rewrite*. The fuzzers go on comparing the graph's kernels with today's, so the rules stay honest.
  `VARKA-846.md` 3.6 has the list of what moves, stays and goes.
- **What it may lead to.** A find is a prediction. It becomes a row of its own only when the two
  kernels have been timed and the cheaper form wins. Then it is an ordinary rewrite in its compiler.
- **What it costs**: about 5,700 lines and their tests are kept up with every new kind of node. When
  milestone 12 closes, the finds are counted, and the owner is told if there were none.
- Rows U to Y are withdrawn, and row AB: the tests go on writing records. Milestone 12 uses its
  fixed rule for column forms.

## 5. Tasks

Small and medium rows are one pull request; a large row is several. **Every code pull request is
under 1,000 counted lines**, tests and comments included; a file that only moves counts nearly
nothing. The number of parts is a guess that the row's own plan corrects. For the port it comes from
jegg's files, counted in lines at the commit above, with nothing taken off for what Varka's table
makes unnecessary:

| row | main | tests | sum | parts |
| :--- | ---: | ---: | ---: | :--- |
| J, graph (`EGraph`, `EClass`, `UnionFind`, lists) | 1,775 | 2,075 | 3,850 | 1 |
| J, matching (`Matcher`, `Pattern`, `Subst`, rules) | 2,152 | 1,521 | 3,673 | 2 |
| K, rounds, with jegg's rule sets as tests | 783 | 3,308 | 4,091 | 1, and 1 for the traces |
| Q, extraction | 1,023 | 1,201 | 2,224 | 3, and 1 for Varka's cost |

Row J has three parts and not the nine guessed first: `VARKA-836.md` 3.6 lists what Varka's table
makes unnecessary. Row K has two and not six: jegg's rule sets come as text in the traces
(`VARKA-837.md` 3.2).

jegg's patterns over several roots, its benchmarks and its tools for comparing with egg are not
ported. Row A has five parts because 74 kinds need their numbers, then their readers, checks,
`props()` (3,794 lines in the node files today) and a translator in both directions, in three parts,
then the proof on the corpora.

The table is one file a row under `rows/`, named by the row's number;
`dev/varka_plan_rows.py table m11` prints it and `row <n>` prints one row. A row says what it is
done with, what it waits for and its size. This document names a row by its letter; the letters and
the numbers are:

| row | number | what | parts | waits for |
| :--- | ---: | :--- | ---: | :--- |
| A | 827 | The table, the kinds, the builder, the translator | 5 | S part 1 |
| B | 828 | Text, hash and shape key from rows | 1 | A |
| C | 829 | Range analysis and operand positions on rows | 1 | A |
| D | 830 | `Analysis` on rows | 2 | B, C |
| E | 831 | `Slots`, grouping and cost on rows | 4 | D |
| F | 832 | The walk and the lowerings on rows | 5 | E |
| G | 833 | The compilers build rows; records move to tests | 15 | B, C; last two parts F |
| H | 834 | `Civil(d)`, its readers and its inverse | 2 | G's 833m |
| I | 835 | Local time, the ISO Thursday, wide products | 2 | H |
| J | 836 | Port: union-find, node hash, rebuilding, matching | 3 | A |
| K | 837 | Port: rounds, backoff, limits; jegg's traces | 2 | J |
| L | 838 | Rules as values, and their proofs | 2 | J, C |
| M | 839 | Today's rewrites as rules | 2 | H, K, L |
| N | 840 | The new rules | 3 | I, M |
| O | 841 | The graph beside the compiler; the kept results | 2 | Q, G but its last part; S |
| P | 842 | The table of times, at three widths | 1 | H, S |
| Q | 843 | Port of extraction, and Varka's cost | 4 | K; part 4 also M, P, S |
| R | 844 | Grouping by cost; then the limits | 2 | N, O; part 1 only Q |
| S | 845 | Baseline; the gate's corpora; the harness | 3 | milestones 9 and 10; part 2 also A |
| T | 846 | **The gate**; then the graph on, or out | 2 | G, R, S |
| U | 847 | Facts: range, nulls, offset; cost that reads them | 3 | T says yes |
| V | 848 | Guarded facts, one kernel per assumption | 1 | U |
| W | 849 | Lowerings as forms; a date as its fields; a time in two parts; the low word | 3 | U |
| X | 850 | Column forms: all of 3.6 that are not there today, as nodes | 8 | V |
| Y | 851 | Column forms: accepted forms and costs in the plan | 1 | X |
| Z | 852 | Results, documentation, the post | 1 | T; after a yes W, X, Y |
| AA | 876 | The trial: three nodes described once (3.7) | 1 | milestones 9 and 10 |
| AB | 877 | The tests build rows, and the records go | 16 | T says yes; AA |

Row W has fewer parts than first guessed, row X more, and row U others: an offset is a row of the
graph and no fact (`VARKA-847.md` 2.7); the int lane, the sign word and the forms of `trunc` are not
worth building (`VARKA-849.md` 2); row X had five parts until its five simplifications were refused
(question 12), and has eight with a node for each form (`VARKA-850.md` 8).

<!-- varka-task-table -->

**Goals to rows**: G1, A to G. G2, H and I. G3, L to N. G4, O and T. G5, P to T. G6, U to W. G7, X
and Y. Row AA serves none of them: it answers a question of its own. Row AB finishes what G1 began.

## 6. Order, and what runs side by side

| wave | side by side | why they do not meet |
| :--- | :--- | :--- |
| 1 | S part 1, then A; AA beside both | everything reads the table; AA is in the tests alone |
| 2 | B, C; J; S parts 2, 3 | keys, ranges, a separate package, a separate harness |
| 3 | D; G's first parts; K, L | emitter; compilers; package |
| 4 | E, then F; G | emitter files one after another, compilers beside |
| 5 | H; then I, M and P | calendar; rules; measurements |
| 6 | N; Q, then O, then R | rules; extraction |
| 7 | T, then U; then V and W; then X, Y; then Z | |
| 7, beside it | AB, a few files a pull request | it changes tests that no open row edits |

**The critical path** to the gate is S, A, B or C, D, E, F, G's 833m, H, then both P, Q, O and I, M,
N, then R and T. The port (J, K, L) is 7 pull requests beside part 1, so it must start right after
A.

`Analysis`, `Slots` and the walk are the files that most pull requests touch. During D, E and F no
other row may add a node kind. That is one more reason to start after milestones 9 and 10 close.

**AB and the close.** Row Z does not wait for AB, since no user sees it. The milestone closes after
both.

**Who builds.** A strong model plans A, J, L, Q and U, builds AA and reviews every rule. B to I and
most of AB are mechanical and tightly checked, so a cheaper model can build them.

**From milestone 9**: the zone nodes with users (rows 682 to 690), the ranges of a batch (688), and
the gate that nothing is slower than Spark (680), which N2 does not replace. **From milestone 10**:
its queries for K4, and the aggregate's nodes, which are then kinds like the others.

## 7. Risks

- **Part 1 is large and has no gain a user sees.** About 37 of the plan's pull requests change no
  byte. If it has to stop halfway, the safe places are after F (the emitter reads rows, the
  compilers build records) and after G.
- **Swapping and grouping make the graph explode.** They are the known cause, and a kernel that
  reaches the limit gets nothing. They are the last rules admitted, the backoff limits them, and
  row R counts the shapes that reach a limit.
- **The cost orders kernels wrongly.** Then extraction makes kernels slower with confidence. The 85%
  check, today's form on ties and the 2% margin are the defences; N2 is the judge.
- **The cold compile.** jegg's first run takes 9 to 32 ms, and Varka's kernel starts late already.
  If N4 fails, saturation can move behind the first batches: they run today's kernel, and the
  graph's replaces it. That is not planned, because it makes two kernels per shape normal.
- **A proof that no solver finishes**, most likely with 64-bit multiplication. The rule then waits
  or carries its reason; the milestone does not wait for it.
- **A false proof.** The meanings in `VarkaSmtNodes` are written by hand. The fuzzers compare with
  Spark itself, independently of them.
- **Milestone 12 changes its forms.** Rows X and Y read its plan again first.
- **The gain hangs on one kind of machine.** If the 9V45 leaves GitHub's pool, the rule of section 4
  names the next one, and everything at 512 bits is measured again. A machine rented for this would
  cost money and is the owner's to decide; the plan does not need one.
- **A form of a column is a gather in the loop** (row X), and gathers are slow on the EPYC 7763 and
  missing on some hosts. The price of the width decides, and the loop that decodes before the kernel
  stays as the other form. So the risk is work that seldom pays, and not a slower kernel.
- **Moving the tests may weaken them** (row AB). A test that was rewritten can go on passing and
  test less. Each part therefore shows that its suites emit the same kernels as before.
- **A tool that nobody reads** (after a no). Its report goes into the weekly run's summary, and the
  count at milestone 12's close is the check.

## 8. Questions for the owner

Each has the recommended answer first. **The owner answered questions 1 to 13 on 1 January 2027;
question 14 is open.** The answer stands under each question. Where it is not (a), the options are
left as they were written, and the answer says what changed.

**1. What does "no worse on compile time" mean at the gate?**
- (a) *As N4 and N5*: the first run at most 10% longer, a repeated shape no slower, a new shape at
  most 0.5 ms more at the median and 5 ms at worst. For: small beside the JIT's 2 s, and jegg's
  times fit. Against: a user could measure 10%, and a small kernel's warm compile may take several
  times as long, once per shape and JVM.
- (b) Strictly no slower, new shapes too. For: simple. Against: the graph adds work, so the answer
  is no before anything is measured.

**Answer (1 January 2027): (a).** N4 and N5 stand.

**2. May the budget count work instead of time?**
- (a) *Yes: rows, rounds and matches.* For: the same query gives the same kernel everywhere, and
  committed hashes stay stable. Against: a slow machine can take longer than hoped.
- (b) A clock as well. For: a hard bound. Against: a failure may not come back when run again.

**Answer (1 January 2027): (a).** The limits are counts.

**3. What share must be better?**
- (a) *One in ten of the 259 shapes with several outputs, by 5%, and one real query entry.* For: it
  is above what item 85 expects of algebra alone, so grouping has to work too. Against: the 259 are
  synthetic, and one real entry is a low bar.
- (b) One in ten of the real entries as well. For: users run those. Against: many are single
  comparisons with nothing to share, so this may measure the queries and not the compiler.
- (c) A share of all 3,358 entries of K1 and K3. Against: most are one small expression, and it
  cannot be met.

**Answer (1 January 2027): (a).** One in ten of K2, by 5%, and one entry of K4; counted at 512 bits
by the answer to question 8.

**4. If the answer is no, does the ported graph leave the main tree?**
- (a) *Yes; the table, shared nodes, proofs of kept rules and the times stay.* For: no unused
  compiler code to maintain. Against: bringing it back means a merge.
- (b) It stays as a test tool that looks for missed rewrites. For: it could find work for later.
  Against: about 5,700 lines and their tests kept for a use nobody has asked for.

**Answer (1 January 2027): (b).** After a no the graph stays, as a test tool that looks for missed
rewrites. Section 4, "If the answer is no", and `VARKA-846.md` 3.6 are written for it.

**5. Do the records stay in the test tree for good?**
- (a) *Yes, as the way tests write a tree.* For: 6,113 constructions, the grammars and the
  reproduction files stay untouched, which is also what proves part 1. Against: a new node is
  written down twice.
- (b) Move the tests too, after the gate. For: one description. Against: a very large change with no
  gain in what is tested.

**Answer (1 January 2027): (b).** The tests move to the node table too, after the gate: row AB
(`VARKA-877.md`). *The plan's reading, not the owner's word*: only after a yes. After a no the graph
is a tool of the tests, and the tests stay on records.

**6. What must two equal forms agree on?** New with `VARKA-838.md`; (a) is built unless the owner
says otherwise.
- (a) *The declines, the nulls, and the value where it is not null.* For: it is all a query can see,
  and a proof for each node shows that no node reads a value under a null. Against: one guard, the
  bound of a bare date column, does read them, and may send a batch to the row engine; no rule
  touches such a column.
- (b) The value under a null too. For: nothing to argue about. Against: it forbids the swap of
  `greatest` and `least` and the calendar rule of 3.3. `VARKA-838.md` 3.1 lists all that drops.

**Answer (1 January 2027): (a).** `VARKA-838.md` 3.1 stands as written.

**7. Does `year(add_months(d, k))` keep its rule if no shape of K1 and K3 has it?** New with
`VARKA-840.md`; (a) is the default.
- (a) *Yes, if a query of K4 has it or the measured kernel is faster by more than `t`.* For: people
  write it, and the corpora were not made to show it. Against: a rule that no corpus holds.
- (b) No, by the letter of "a rule that never fires is not kept".

**Answer (1 January 2027): (a).** The measured kernel of `VARKA-840.md` 6 decides if K4 has none.

**8. Must the gate's gain show at both widths?** New with `VARKA-846.md`; (a) is built.
- (a) *Yes: 26 of the 259 shapes and one real entry at 256 bits, and the same at 128.* For: users
  have both, and the runs are made anyway. Against: the 128-bit kernels have fewer registers, so
  sharing gains less there, and one weak width makes the answer no.
- (b) At 256 bits alone, 128 only for "no shape slower". For: closer to what most servers have.
  Against: a gain that half of the measured machines do not see.

**Answer (1 January 2027): "512 bits"**, in the owner's own words and not an offered answer. Read
as: the gain must show at 512 bits, and 256 and 128 bits keep the condition that no shape gets
slower. The owner confirmed it the same day: "Yes, I mostly care of 512 bits". Section 4 has the
machines, what happens on a draw of another CPU, and what it means for the counted shapes.

**9. After a yes, is the graph on by default at once?** New with `VARKA-846.md`; (a) is planned.
- (a) *Yes, in a pull request of its own, 846b.* For: rows 847 to 851 build on a graph that runs,
  and the gate measured exactly this setting. Against: every user gets it with the next release.
- (b) It stays an option until the milestone closes. For: more nights. Against: the later rows are
  measured on kernels that nobody runs.

**Answer (1 January 2027): (a).** Part 846b turns the graph on.

**10. How many kernels may a shape have?** New with `VARKA-848.md`; (a) is planned. Section 3.5 says
three; with row 686 the zone ladder alone has four forms.
- (a) *Four, the last place kept for the one that serves most batches.* For: milestone 9's ladder
  fits as it is, and the cap holds for column forms too. Against: a fourth kernel to compile in a
  task that meets every kind of batch.
- (b) Three, the last place kept in the same way. For: less for the JIT. Against: with batches of
  three spreads in one task, the third runs the table: 0.829 against 0.755 ns a row at four lanes,
  0.621 against 0.289 at eight.

**Answer (1 January 2027): (a).** Four; section 3.5 says so now.

**11. Is G6 met, if the price decides only one of today's options?** New with `VARKA-849.md`; (a) is
planned. The goal says three. The division by a constant is a real choice. The zone lookup's forms
are in one class, but on the laptop eight steps beat the table at both widths, 0.755 to 0.829 and
0.289 to 0.621 ns a row, so there is nothing to choose. The low word of a decimal product was within
7% either way, in one provisional run that 849a repeats.
- (a) *Yes: G6 then says "every option that a price can decide".* For: nothing is built for a count.
  A second choice comes by itself if on the runner the table beats eight steps at some width, or if
  the repeated run shows a gain. Against: less than the goal promised.
- (b) No: part 849c, about 350 lines, puts the low word into a class too. For: closer to the goal.
  Against: a rule that the price is not expected to pick at 256 or 128 bits, and still not three
  real choices.

**Answer (1 January 2027): (b).** Part 849c is built. G6 says honestly what that gives: two real
choices and one that is built for completeness, unless a run says otherwise.

**12. May column forms be built more simply than section 3.6 says?** New with `VARKA-850.md`; (a) is
planned. Each point departs from 3.5 or 3.6, two of them from its "This must hold". A single point
may be refused; the others stand without it, but the first two go together.
- (a) *Yes, in five points:*
  - no `Decode` node: a loop before the kernel decodes, since a kernel reads a column already;
  - no fact "encoding" on a class: with no such node there is nothing for it to describe;
  - no mark on a dictionary value that declines: the whole dictionary goes the plain way, since a
    kernel's status speaks for a batch;
  - no `f(NULL)` beside the dictionary: only what is null exactly where the column is runs once a
    value, and the rest runs by row, which is right for a null;
  - a base plus offsets is decoded and not read on a narrow lane: milestone 12's plan has no such
    form, so nothing would give it.

  For: no answer changes, and no new node, lowering or proof. Against: a store and a load a row, and
  one dead value that declines costs its dictionary the gain.
- (b) No: 3.6 as written. For: a gather inside the loop, and the gain kept beside a dead value.
  Against: a node kind with lowerings, and a second kind of kernel that marks rows; two or three
  parts more, for a source that does not exist yet.

**Answer (1 January 2027): (b).** Section 3.6 is built as written. All five points are undone in
`VARKA-850.md`, which has eight parts now: a node that decodes, the fact "encoding", a mark on a
value that declines, `f(NULL)` beside the dictionary, and a base plus offsets read inside the
kernel.

**13. May the choice between an int and a long lane stay out?** New with `VARKA-849.md`; (a) is
planned. Item 174 of `m10/SCOPE.md` names it among the choices that one cost should make.
- (a) *Yes; `decimalIntLane` stays an option.* For: ints ran at 0.64 to 1.06 of the best long form
  at 256 bits and at 0.45 at 128, so the cost would nearly always say long. Against: a choice by
  hand stays, and it must be opened again when a scan gives narrow columns.
- (b) No: two graphs a kernel, one a lane, and the cheaper kernel. For: item 174 as written.
  Against: twice the graph's time at each new shape.

**Answer (1 January 2027): (a).** `decimalIntLane` stays an option. The comparisons of 3.6 on the
narrow lane of a base plus offsets are no exception: the choice there is of a condition's lane,
which row 839 has, and not of a value's.

**14. Does Varka itself turn the comparisons with a year or a truncated date that Spark leaves into
ranges of days?** New on 1 January 2027, from the reading of other engines; **open**. Asked again on
the same day, after Spark merged SPARK-62680: its optimizer now does this for `year(d) = 2021` and
the four inequalities, everywhere in a plan, and the next sync brings it. Section 3.8 says what it
covers, what is left, and the design for that. It costs about 730 counted lines that no row has.

It is part of the old task VARKA-136 (`m10/SCOPE.md` item 39, `m5/PLAN.md` 2.71), which asked for
more. What becomes of it:

| VARKA-136 asked for | now |
| :--- | :--- |
| `year`, five comparisons | Spark does them |
| `year`, `IS NOT DISTINCT FROM` and short `IN` lists | this question. Spark plans the `IN` (SPARK-62689) |
| `trunc` of a date | this question; not in Spark |
| `date_trunc` | not here: it gives a timestamp of a zone. It stays in the catalogue |
| `unix_date` | nothing to do: it is the day itself, and its compare is one compare already |
| the casts | Spark does those that keep order (`UnwrapCastInBinaryComparison`); the rest stay in the catalogue |
| halving the domain for a function without an inverse | not needed for `year` and `trunc`. Milestone 12 plans it for block skipping |

- (a) *Measure by hand first, and build it if it gains 10% at 512 bits.* Row 136 comes back for what
  is left, and gets a plan file from 3.8. It waits for the close of milestones 9 and 10, as every
  row here, and for no row of this milestone; best it is merged before part 845a, or else after the
  last part of row G (833), which edits the same compiler. For: the measurement is cheap, and
  `trunc` has no other way to a range. Against: it will probably gain, and then 730 lines serve
  forms that no entry of K3 has, one of which Spark is about to take.
- (b) In milestone 12, with the skipping of blocks. For: by then it is known what Spark did with
  `IN`. Against: that milestone gets the common form from Spark already.
- (c) **Recommended.** *Never in Varka.* The sync brings the common form, and SPARK-62689 the `IN`.
  If `trunc` is wanted, it is better proposed to Spark as a rule beside `year`: there the data
  source skips files by it too, which a kernel cannot do. For: no code, no option and no new
  declines to keep. Against: until Spark has them, the forms that are left go on paying for the date
  split.
