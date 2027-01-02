# VARKA-893: The links from a node to its SQL and to the line that emits it

*Planned on 1 January 2027. Code was read at `d900de4e1a4`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* `CG` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`; `EM` is its folder
`varka`; `TC` is the folder of `EM`'s path under `src/test`.

## 1. Where this came from

Row N of `PLAN.md`; the links are its 2.3. Rows 882 and 889 show them. The fourth link of 2.3, from
an instruction of the CPU to a node, is row 880's.

**Done when**, for each row of `coverage.json`, every IR node names its part of the SQL and the
lines of Varka that emit it; Spark's tree and Java stand beside Varka's forms; and no emitted byte
moved.

## 2. The admission check, done

1. **Spark knows the place of an expression in the text.** Each tree node has an `Origin` with
   `startIndex` and `stopIndex` (`sql/api`, `trees/origin.scala:31`). The parser sets it, and a
   transform keeps it for what a rule builds.
2. **Some expressions have none, or the wrong one.** `ReplaceExpressions.replace`
   (`optimizer/finishAnalysis.scala:58`) asks for `r.replacement` outside any origin. `hour(t)` is
   such a replacement: a `StaticInvoke` made by `HoursOfTime`. Varka's own compilers unwrap
   replacements too. So a missing origin is normal, and 3.1 must not depend on one.
3. **Varka's compile step has three recursions**: `compileNode` (`CG/VarkaNodeCompiler.java:302`),
   `compileCond` (`CG/VarkaConditionCompiler.java:898`) and `value`
   (`CG/VarkaDecimalCompiler.java:254`). All three get one object passed along, the `DeclineSink`.
   One compile makes one or a few of them (`CG/VarkaExpressionCompiler.java:471`, `:623`, `:766`,
   `:834`, `:1003`).
4. **A node may have several places.** Equal nodes are one node after interning, and the compiler
   makes nodes that no SQL part names, such as a guard.
5. **All method bodies of a class start in one file.** `EM/VarkaLoopEmitter.java` calls
   `withMethodBody` at 13 places (`:1013` to `:1282`). Two of them, `:1013` and `:1018`, build a
   trial class for its size; the others build the real one.
6. **The JDK lets a tool watch each instruction.** `CodeBuilder` is sealed and cannot be wrapped,
   but `CodeBuilder.transforming(transform, handler)` passes every element that the handler writes
   to the transform, at the moment it is written. So a stack walk inside the transform sees the
   Varka line that wrote it. Two traps, both for a method with a jump that is too long
   (`DirectCodeBuilder`, `build` and `fixShortJump`): the JDK runs the handler **a second time**,
   and it writes a conditional jump as **two** instructions. So a recorder must start again, and
   the count of elements is not the count of instructions in the class.
7. **One emission builds the class more than once.** `SizeLoop` (`EM/VarkaLoopEmitter.java:524`)
   builds, measures, and builds again with other groups. A recorder must keep the build that was
   returned.
8. **The emitter rewrites decimals before it numbers the nodes.** `emit` calls
   `VarkaDecimalLowering.lowerAllAndShared` and then `VarkaDecimalIntArm.apply`, and only then
   `analyze`. So for a decimal the nodes that have line numbers are not the nodes that the compile
   step made. `lowered.of(node)` leads from an old node to its new one.
9. **Both steps have a door for tests already.** `EM/VarkaEmitTrace.java` counts what an emission
   did, and `VarkaLoopEmitter.emitTraced` (`:394`) passes it in. `VarkaCompileObserver` is a
   listener that the compile step asks, with no change to a signature and nothing in the options.
10. **Spark's Java can be had without a session.** `GenerateUnsafeProjection` is in catalyst, and
    `CodeFormatter` prints its result with line numbers.

**What only a run settles**: how many nodes get a place of their own and how many only their
parent's. 6.1 has the guess.

## 3. The design

### 3.1 From a node to its part of the SQL

`CG/VarkaCompileTrace.java`, an interface with two methods:

    void enter(Expression expr);
    void leave(Expression expr, VarkaVectorIR root); // null where it did not compile

`DeclineSink` holds one; the default does nothing. **How a test hands it in**:
`VarkaCompileTrace.during(trace, body)`, public as the setter of `VarkaCompileObserver` is, since
the tests are in the package `varka`, sets a thread-local for the time of `body`, and the
constructor of `DeclineSink` reads it. So the five places that make a sink stay as they are. It is
*not* a field of `VarkaEmitOptions`: those are part of the shape key. The three recursions call it
at their start and end, each through one helper on the sink, so that no return path forgets it. To
keep the hot path clean, the three get a thin outer method, and today's body becomes the inner one.

The recorder is a test class, `TC/VarkaTraceRecorder.java`:

- It keeps a stack of the open expressions. **The place of an expression** is its own origin if
  that lies inside the place of the nearest open one that has a place; else it is that one's place.
  So a missing origin makes a place wider and never wrong, and an origin left from elsewhere is
  refused.
- On `leave`, `root` belongs to `expr`. So do the nodes below it that no inner `leave` has claimed.
- A node gets a **set** of places. "Own" is said of a node that was the root of some expression,
  "inside" of the others. The page shows both, in two strengths.
- A compile that is given up (an arm that tries a form and declines) leaves no claim: claims are
  kept in a list for each open expression and dropped when it leaves with null.
- Places are of the SQL text as the reader wrote it. Spark's parser counts from the start of that
  text, so nothing is shifted.

**Conditions are compiled more than once** (`predicateOnce`, and a conjunct alone before it joins).
Each time is a compile of its own for the recorder, and the nodes are compared by value, so the
claims of equal nodes join.

**Decimals** (section 2, point 8): a node that the emitter made gets the places of the old node
that it came from, as "inside". `VarkaDecimalLowering`'s result gets one method more for it,
`origins()`, from each new node to the old ones, filled where `of` is filled today.
`VarkaDecimalIntArm.apply` changes single nodes and hands on the same map.

A condition's nodes are `VarkaVectorIR.Cond`; the recorder takes both kinds by their shared parent
type, as the line numbers do.

### 3.2 From a node to the line that emits it

One hook in the emitter: the 11 `withMethodBody` calls of the real class go through a helper

    private static void body(ClassBuilder b, String name, MethodTypeDesc desc, int flags,
        VarkaEmitWatch watch, Consumer<CodeBuilder> handler)

which calls `b.withMethodBody` as today if `watch` is null, and wraps the handler in
`cb.transforming(watch.of(name), handler)` if not. `VarkaEmitWatch` is a small interface in `EM`.
It is a field of `VarkaEmitTrace`, null by default, so a test hands it in by `emitTraced`; no
configuration sets it.

The recorder, `TC/VarkaEmitRecorder.java`, notes for each instruction, in order:

- the line number in force, which is the node (`EM/VarkaVectorWalk.java:129`);
- the first three frames of `StackWalker` that are in package `...codegen.varka`, without those of
  the helpers that only pass an instruction on. That list of helpers is short, is written in the
  recorder, and is the place to correct when a link leads to a dull line.

The wrapped handler first calls `watch.start(name)`, which empties the record of that method. So
when the JDK runs the handler a second time, the record starts again with it. After each build of
`SizeLoop`, `watch.built(bytes)` puts the records away under those bytes, and the recorder uses the
ones whose bytes equal the class that `emitTraced` returned.

**From this the link is made**: node, to the distinct `file:line` that wrote its instructions, most
instructions first. Labels and line numbers are elements too and are not counted. No bytecode index
is needed: the list of instructions in 3.4, each with its index and its line, is read from the
built class, where the JDK's two-instruction jumps stand as they are.

A link into GitHub needs the commit: `.../blob/<commit>/<path>#L<line>`. A record holds path and
line; the commit is the book's.

### 3.3 Spark's own forms

`TC/VarkaSparkForms.scala`, for an expression over the table's columns:

- the tree as the analyzer gives it, and the tree that Varka's compiler gets;
- the Java of `GenerateUnsafeProjection` for a projection, and of `GeneratePredicate` for a
  condition, formatted. It is the row path's code for the expression alone, **without** the code of
  a scan around it. The page says so: a query shows its whole stage by `EXPLAIN CODEGEN`.

### 3.4 One command, and one form

`dev/varka_emit.sh "<sql>" --links <file>` writes one JSON file for one expression. With
`--filter`, which part 881a adds, it does so for a condition compiled by `compilePredicate`.
Without it `VarkaEmitDump` calls `compilePartial` alone, and the 430 conditions of `coverage.json`
(2 January 2027) would show a kernel that no filter runs.

    { "sql", "catalyst": [...], "nodes": [ {"line": 2, "text": "divc:3600000000000",
        "sql": [{"from": 0, "to": 7, "own": true}], "emitted_by": [{"file", "line", "count"}] } ],
      "methods": { "loopDense0": [ {"bci": 12, "line": 2, "text": "..."} ] },
      "spark": { "analyzed": [ {"depth": 0, "text": "hourstime(t)", "sql": {"from": 0, "to": 7}} ],
                 "compiled": [ ... ], "java": "..." } }

Each line of Spark's trees has its place in the SQL, by the recorder's rule of 3.1, so that row 889
can mark it; where an expression has no place of its own, that of its parent. A node that the
decimal lowering made has `"from"`, the numbers of the nodes it came from, by `origins`. The Java
is text without places.

It is the form that rows 882 and 889 read. It is made on demand for the deep set, and by 5.4 for
every row. It is not committed for every row: a file with line numbers of Varka's sources would go
stale with every edit of the emitter. For the deep set it is committed, by row 882, and row 883's
check says when it is old.

### 3.5 What is deliberately unchanged

Every emitted byte, the shape key, `VarkaDebugInfo`, and what production does: with no watch and no
trace the code takes the branches of today, and each call to the empty trace is one virtual call in
the compile step and none in a kernel. Queries get no new link; `EXPLAIN` is the same. No option,
no configuration, no op count.

## 4. Files

| file | part | what |
|---|---|---|
| `CG/VarkaCompileTrace.java`, `CG/DeclineSink.java`, the three compilers, `EM/VarkaDecimalLowering.java`, `EM/VarkaDecimalIntArm.java` | a | 3.1 |
| `TC/VarkaTraceRecorder.java` and its suite | a | 3.1 |
| `EM/VarkaLoopEmitter.java`, `EM/VarkaEmitTrace.java`, `EM/VarkaEmitWatch.java` | b | 3.2 |
| `TC/VarkaEmitRecorder.java` and its suite | b | 3.2 |
| `TC/VarkaSparkForms.scala`, `TC/VarkaEmitDump.java`, `dev/varka_emit.sh` | c | 3.3, 3.4 |
| `VarkaLinksSuite` (catalyst tests, Java) | c | 5.4 |

Hand-kept lists: `MAP.md` for the two new classes of main; the usage text of `dev/varka_emit.sh`
and its bullet in `sql/varka/.agents/tools.md`; the emitter's coverage ledger in
`sql/varka/coverage`, if milestone 9 left it a list of lines.

## 5. Tests, and what each is for

1. `VarkaTraceRecorderSuite`, over expressions with known places: `hour(t) + minute(t)`: the two
   divisions have different places, `+` has the whole text; `d + 1 > d2 AND d + 1 < d3`: the shared
   node `d + 1` has two places; an expression with blanks and line breaks; `hour(t)` after
   `ReplaceExpressions`, where the place must come from the parent; a decimal sum, whose lowered
   nodes all have a place; an arm that tries a form and gives it up. *Fails if a node is given to a
   part that did not make it.*
2. `VarkaEmitRecorderSuite`: for `hour(t)` the division's lines are in the lowering that divides,
   named by class and method, not by number. A method whose jump is too long is recorded once and
   not twice. The emitter's own methods stay far under that size, so the test wraps a method of its
   own, with 40,000 bytes between a jump and its target, and checks by a counter that the handler
   ran twice. A kernel whose groups are split, so that the class is built again, has the records of
   the class that was returned.
3. **No byte moves**: in `VarkaLinksSuite`, the class with the watch equals the class without it,
   for every row. And `emitted_bytes.json` does not change, which the existing suite holds.
4. `VarkaLinksSuite`, over every row of `coverage.json`, a condition by `compilePredicate` and as a
   projection, both: each node of the IR that has a line number has at least one place and at least
   one emitting line; each place lies inside the text; each file exists and has that many lines. A
   node that truly emits nothing, such as one folded into its parent, is on a list in the suite, by
   kind and with the reason; a stale entry fails.
5. A planted fault for each link, tried once and written in the pull request: the trace's call
   removed from `compileCond`; the wrap removed from one `body` call. Test 4 must go red.

## 6. The measurement

No speed is claimed, and two are checked, since the hooks are in two places:

- **893a**: `VarkaCompileBenchmark`, which times `compile` and `compilePredicate`. The trace's
  calls are there.
- **893b**: `VarkaEmissionBenchmark`, which builds its IR by hand and times `VarkaLoopEmitter.emit`
  alone. It cannot see 893a's change, but the helper `body` and the test for a null watch are in
  what it times.

Each with `dev/varka_bench_pair.sh catalyst <class>`, base and branch on one CPU. *The rule*: if a
case is slower by more than the spread of that tool's run of base against base, the hook is made
cheaper before the part merges.

Section 9 gets two counts from test 4, over all rows: nodes with a place of their own, and nodes
with their parent's only.

### 6.1 Predictions, registered before the run

1. Neither time moves by more than the spread of base against base.
2. Over two thirds of the nodes have a place of their own. The rest are guards, widenings and what
   `between` or `CASE` unfold into.
3. At most five kinds of node end on the list of test 4.

## 7. Risks

1. *Milestone 11 rewrites this ground.* It builds the IR as rows of a table (rows 827, 832, 833),
   so a node is a number, and equal nodes are one when they are made. The design stays: `leave`
   gets the row's number. 3.1's rule on unclaimed nodes needs the order of making, which the table
   gives.
2. *The gate of row 846 lets a graph choose among equal forms.* A chosen node may come from a rule
   and not from the SQL. Then the recorder must ask the graph which original node the class belongs
   to. If 846 said yes, read 3.1 again with that in mind, and tell the lead if the sizes grow.
3. *A place is too wide to help*, the whole text for everything. Count 2 of section 6 shows it. The
   cure is an origin set where a replacement is asked for, in our compilers and not in Spark's
   `ReplaceExpressions`.
4. *`StackWalker` for each instruction is slow.* It is a tool's path. If test 4 takes over two
   minutes, sample the rows of one family each run and do all of them nightly.

## 8. Sequencing

It waits for 880, whose page shows whether the format is right, and for the close of milestone 11.
Part c also waits for part 881a, the dump as a filter; 881a waits for no part of this row.

**Check again before you start:** (1) the three recursions of section 2, point 3: after row 833 the
compilers build rows, perhaps through one builder, and one hook there may be better than three; (2)
where `canonicalShallow` and `lineNumbers` live (rows 828 and 830); (3) the list of
`withMethodBody` calls; (4) the outcome of row 846; (5) row 877: whether test classes still see IR
records; (6) where decimals are lowered: milestone 11 may do it with rows of the table, which then
keep their origin; (7) the JDK of the build: if it is not 25, read `CodeBuilder.transforming` again
in its documentation.

### 8.1 Part 893a: from a node to the SQL

**Title:** `[VARKA-893] Trace each IR node to its part of the SQL`
**Branch:** `varka-893a-node-to-sql`, from `master`
**Size:** about 750 counted lines: main 230, tests 520.

### 8.2 Part 893b: from a node to the line that emits it

**Title:** `[VARKA-893] Trace each IR node to the Varka lines that emit it`
**Branch:** `varka-893b-node-to-source`, from `master`
**Size:** about 600 counted lines: main 120, tests 480.

It shares no file with 893a and can be built beside it.

### 8.3 Part 893c: Spark's forms, and the command

**Title:** `[VARKA-893] Print Spark's forms and all links of an expression`
**Branch:** `varka-893c-links-command`, from `master` after 881a, 893a and 893b merged
**Size:** about 750 counted lines: the forms 150, the command 250, the suite 350.

## 9. Outcome

Not started.
