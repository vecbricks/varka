# VARKA-898: One odd row leaves, and the batch stays

*Planned on 1 January 2027. Varka was read at `a13b96683dc`; every `file:line` is of that commit.
Its code is that of `7ce4e0dafcf`, the last batch of milestone 9, which was not on `master` that
day. Nothing was compiled or run for this plan.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `EJ` is
`sql/core/src/main/java/org/apache/spark/sql/execution`. The words *odd*, *guard*, *pre-pass* and
*row path* are those of `PLAN.md`. **Marked** is new: a text on which Spark's cast would raise.

## 1. Where this came from

Row C of `PLAN.md`; the design is its 3.3, and the bars are G2 and G5. Every kernel that reads text
(rows 899 to 904) stands on this one. It brings no kernel for users: until row 899 the compiler
declines every cast of a text, as today, and the tests put a stand-in in the kernel's place.

**Done when**, with the stand-in for dates, a batch with odd rows stays in the kernel in every shape
but those of the short list (3.6); a text that Spark never reads raises nothing; one that it reads
raises Spark's own error; and the query does not lose against the row path at 100% odd rows.

## 2. The admission check, done

1. **A pre-pass exists, and today one bad row sends the batch back.** `WeekdayLeaf` fills an `INT`
   column from a column of text before the kernel runs. Under ANSI it answers `DECLINED` at the
   first bad name, and `VarkaKernelRunner.fill` throws `VarkaBatchDeclined(STATUS_DERIVED_INPUT)`
   (`EJ/varka/VarkaKernelRunner.java`, the `switch` over the kind). It raises nothing itself, since
   Spark may never read that row.
2. **A computed input is 4 bytes a row in five places**: `VarkaKernelScratch.ensureDerived` (:85),
   the sanitizer's guard in `fill` (`len * 4L`), `capture` in the same class, `inputWidths`
   (`EJ/VarkaEvaluatorBase.java:1406`), and the kinds themselves (`CG/varka/VarkaDerivedKind.java`).
   Row 820 needs a bitmap there and changes `capture` and `inputWidths` for it
   (`../m10/VARKA-820.md` 3.2).
3. **A guard is qualified by the arms of `IfElse` and by nothing else**: `assignArmChain`
   (`CG/varka/Analysis.java:838`) makes a chain longer only at an `IfElse`. A chain is a list of
   `ArmStep(IfElse node, boolean thenBranch)` (:2397), and a node keeps at most `MAX_ARM_CHAINS` = 4
   (:556). `emitArmStep` in `CG/varka/VarkaVectorWalk.java` reads the condition's mask: known true
   for the then arm, the rest for the other. The masked body has a word for "known false" too
   (`kf`).
4. **Spark goes on after a null.** `And` evaluates its right side unless the left is false, and a
   compiled filter goes on to the next conjunct after a null one (SPARK-60315, the comment on
   `generatePredicateCode` in `basicPhysicalOperators.scala`, point 3). So "the left is not false"
   is the right test, and "the left is true" would lose errors.
5. **Four places where a narrower guard would return rows while Spark raises.** All were found by
   reading, and each has a rule in 3.5:
   - *The tests for null move.* A compiled filter takes the conjuncts `x IS NOT NULL` out and runs
     each just before the first conjunct that reads `x`, or last (points 1 and 6 of the same
     comment). In `x IS NOT NULL AND CAST(s AS DATE) > d` the cast runs first, on rows where `x` is
     null too.
   - *A common expression runs early.* `EquivalentExpressions` counts both sides of an `AND` and an
     `OR` as always evaluated while `spark.sql.subexpressionElimination.skipForShortcutExpr` is
     false, its default (`SQLConf.scala:2183`). In `SELECT s <> '' AND CAST(s AS DATE) > d, CAST(s
     AS DATE)` Spark makes the cast for every row. In a filter it does so just before the first
     conjunct that holds the cast (point 4), even where that one holds it in an arm of an `IF` that
     is not taken. So only the conjuncts before that first one protect it.
   - *A repeated `AND` is one conjunct.* Where Spark does not compile the filter into the stage,
     `generateConjunctsWithSubexprCodes` (`CodeGenerator.scala:2457`) keeps an `AND` of the chain
     whole if it is written again elsewhere, and makes the cast inside it before its left side
     (SPARK-61197, and the comment on `fallbackHoistsIntoAnAnd` in `VarkaFilterExec.scala:134`).
     Then `s <> ''` protects nothing in `s <> '' AND CAST(s AS DATE) < d AND IF(s <> '' AND CAST(s
     AS DATE) < d, ..)`.
   - *A null test that reads no value.* `CAST(s AS DATE) IS NULL` must raise under ANSI for `hello`.
     `compileValidity` (`CG/VarkaConditionCompiler.java`) takes a null test over a bare `ColumnRef`
     only, and a marked input is a node of its own (3.4), so such a test declines. Over a
     comparison, `(CAST(s AS DATE) > d) IS NULL`, `Analysis.guardUnderNullTest` (:505) already
     forces the body that runs the guard.
6. **"A filter below a projection" is not about the guard.** `PLAN.md` 3.3 says that the filter must
   qualify it. A Varka projection reads the batches that `VarkaFilterEvaluator.filterCompact` has
   made, with the rows removed, so its pre-pass sees only those that are left. The other two callers
   of `filterMask` give rows or a count and no batch. The trouble is another one: `filterCompact`
   copies fixed widths into Arrow vectors, and a column of text by `compactGeneric`, row by row,
   into Spark's own vectors. `isArrowBacked` (`EJ/VarkaEvaluatorBase.java`) refuses those. So in
   `SELECT CAST(s AS DATE) FROM t WHERE s <> ''` **the projection always takes the row path**,
   unless the filter kept every row. Part 898d closes that.
7. **The check of allocations** (`VarkaKernelRunner.java:407-445`) is not around `fill`, so the
   objects that Spark's function makes do not trip it.
8. **The order of conjuncts.** `VarkaConjunctOrder.errorFreeNode` says that every cast which is no
   widening can raise. For a cast of text that is true under ANSI alone.

9. **A boolean choice is another node.** `IF`, `CASE` and `COALESCE` over booleans become `CondIf`
   (`VarkaConditionCompiler.foldChoice`, :640), to which `assignArmChain` gives no step. So today a
   guard in an arm of `IF(e, CAST(s AS DATE) > d, false)` is not qualified at all.
10. **`BETWEEN` is not two conjuncts.** It is a `With`, and `RewriteWithExpression` moves its cast
    into a projection below the filter. So `s <> '' AND CAST(s AS DATE) BETWEEN a AND b` becomes a
    filter, a projection with the cast and a second filter. Item 6 applies to it: it needs 898d.
11. **Two shapes never reach the kernel under ANSI.** `COALESCE(CAST(s AS DATE), d)` and
    `CAST(s AS DATE) IS NULL` want a bare `ColumnRef`, and there the cast is an `Unmarked`. Both are
    declined at planning. Without ANSI and for `TRY_CAST` the input is a `ColumnRef`, and they fuse.

**What the check changed in the size.** The first count of this row was 900 lines. Item 6 was not in
it, and items 5 and 9 make the reach of the guard a part of its own. Section 8 sums to 3,440.

## 3. The design

### 3.1 The input

A cast of a text is described by a record, as row 820 describes a match, and lives in the same list
of the compiler's sink, under keys of the same kind:

```java
/** One cast of a text column. Equal records share one input. */
record VarkaTextCast(int ordinal, Target target, boolean ansi, @Nullable String zone) {
  enum Target { DATE }   // rows 899 to 904 add theirs
}
```

Row 820 makes the fourth component of `VarkaDerivedInput` a `VarkaStringMatch`. It becomes a sealed
interface, `VarkaTextSource`, that permits both records.

| new kind of `VarkaDerivedKind` | buffer | what |
| :--- | :--- | :--- |
| `TEXT_INT` | 4 bytes a row | dates, later `INT` and smaller |
| `TEXT_LONG` | 8 bytes | timestamps, times, `BIGINT`, decimals |
| `TEXT_DOUBLE`, `TEXT_FLOAT` | 8 and 4 bytes | row 903's |
| `TEXT_BOOLEAN` | a bit | row 901's |
| `TEXT_MARKS` | a bit, never null | the marks of another input (3.4) |

`VarkaDerivedKind` gets `bits()`, 1, 32 or 64, and the five places of item 2 ask it. A test parser
tries the kinds that have no user in this row.

### 3.2 The pre-pass

`CG/varka/TextColumn.java`, one static `fill`, 64 rows at a time:

1. the words of the live rows, by `StringLoadOps.texts` of row 897, which takes texts of any length;
2. `TextLanes.parse` gives the values of the block, and a long with a bit for each accepted row;
3. `odd = live & ~accepted`. If it is not 0, each set bit is patched (3.3);
4. the validity word is `accepted` or the patched rows that have a value.

```java
/** A parser of blocks. The load and the patch are not its business. */
interface TextLanes {
  int words();                 // 1 to 4, what the load has to bring
  long parse(long words, long lengths, long out);   // addresses
}
```

A null or odd row may leave any value in the block. A last block under 64 rows is given lengths of
0, which every parser must refuse.

**Where a kernel comes from.** `TextLanes.of(VarkaTextCast)` is a `switch` over the target that
gives empty for each in this row. The compiler asks it, and declines with "no kernel reads DATE from
text yet". `TextLanes.forTesting` puts the stand-in there, as `VarkaColumnarToRowExec
.setEmitOptionsForTesting` does for options. The stand-in, `PlainDateLanes`, a loop over ten bytes,
is in the test tree, so no build for users can hold it.

**In the compiler**, `VarkaTextCompiler.castArm`: a `Cast` whose child is a bare `BoundReference` of
any `StringType`.  No cast here reads the collation. A computed string declines, by name. The new
family `TEXT_CAST("text cast", "textCast", ..)` turns the casts off alone.

### 3.3 The patch

`TextPatches` has one method a target. For `DATE` it makes a `UTF8String` over the bytes
(`UTF8String.fromAddress`) and calls `SparkDateTimeUtils.stringToDate`, the function that the code
which Spark generates calls (`Cast.scala:2372`). It gives a value, or nothing:

| mode | nothing means |
| :--- | :--- |
| `TRY_CAST`, and `CAST` without ANSI | the row is null |
| `CAST` under ANSI | the row is **marked**: valid, with the value 1, and its bit in the marks is set |

The marked row has to be valid: a guard is ANDed with the validity of its node, so a null row would
hide the error. Its value is 1, not 0: a marked row that nobody asks for still goes through the
kernel's arithmetic, and a 0 would trip the guard of a division. Under ANSI the patch calls
`stringToDate` and not `stringToDateAnsi`, which would build an exception for each marked row.

### 3.4 The mark as a guard

`Unmarked(ColumnRef child, BoolColumn marks, Reach reach, List<Cond> before)`, a node beside
`GuardedRange` in `CG/varka/VarkaConversionNodes.java`. Its value is the child's. Its guard condemns
the lanes whose mark is set, with a reason of its own, `Refusal.TEXT_ERROR`, and a status bit, the
first that is free. The batch goes back, and Spark's cast raises with its query context.

Only casts under ANSI get the node and the second input. The others are plain `ColumnRef`s: nothing
can raise, and a null test over one is the null test of the column, which is right.

*Why not a value that means "marked"*, with the guard that exists (`GuardedRange`)? It needs no new
node and no second input, but `BOOLEAN` has no value to spare, and `DOUBLE` would need a NaN of its
own. One form for all is less to prove.

`marks` is an input with no nulls, filled by the same call as its column; the input of the values is
interned first, so it is filled first.

### 3.5 How far the guard reaches

`ArmStep` becomes `GuardStep(Cond condition, Side side)`, with four sides:

| side | the guarded node is | evaluated where the condition is |
| :--- | :--- | :--- |
| `THEN`, `ELSE` | in an arm of an `IfElse`, as today, or of a `CondIf` | known true; not known true |
| `AFTER_AND` | in the right of an `And` | not known false |
| `AFTER_OR` | in the right of an `Or` | not known true |

`assignArmChain` makes the chain longer at an `And` and an `Or` for their **right** child alone, and
at a `CondIf` for its two arms. The left child, or the condition, is emitted first in all three
(`emitCond`), so its masks are there. The condition of a `CondIf` keeps the chain from outside, as
that of an `IfElse` does. So a boolean `COALESCE(v, w)`, where `v` stands in the test and in the
first arm, leaves `v` with the outer chain alone, which is right: Spark always evaluates `v`.
Everything else of the chains stays: the limit of 4, the cycles, the nodes inside their own
condition.

**Only `Unmarked` uses the new steps.** Each other guard drops those of `And`, `Or` and `CondIf`
from its chains when it asks for them (`armChainsOf`), so no kernel of today changes by a byte.
Whether overflow and division should follow is a row of its own.

`Reach` says which of the new steps a guard may use. The compiler sets it, one for a cast in the
whole operator, the smallest that any of its uses allows:

| reach | when | uses |
| :--- | :--- | :--- |
| `ALL` | the cast is written once in the operator | every `And` and `Or` |
| `CONJUNCTS` | written twice or more, in a filter | one chain: the conjuncts in `before`. No arms and no inner `And` or `Or` |
| `ARMS` | written twice or more in a projection; or once, in a conjunct that is a null test | arms alone |

"Written twice" counts by `semanticEquals` over all expressions of the operator, in the kernel or
not. It is wider than Spark's own rule and never narrower. The rule for a repeated `AND` is used
whether Spark compiles the filter or not, as the compiler does not know which.

**`before` is an explicit list**, empty but for `CONJUNCTS`. The analysis cannot find these
conjuncts in the tree: the nodes that `andFold` makes look like a user's `AND`, and equal ones are
one node. So the compiler writes them down. It compiles a filter's conjuncts in order, and when it
meets the first one that holds the cast it notes how many conditions are in the fold so far; the
node's list stays empty. **The list is filled at the end**, when all conjuncts are compiled, with
those first conditions as they are then, without the tests for null. The end matters: a later
conjunct on another lane makes `predicateOnce` lift every condition before it (`onIntLaneAll`,
`liftAllLong`, `CG/VarkaExpressionCompiler.java:1081-1091`) and so rebuild them. A list filled
earlier would name nodes that are in the kernel no more, and the guard would be wide for good. The
filling goes from the first conjunct to the last, so a list never holds an unfilled node, and the
interner then visits the lists too. Each tree that `fitsBudgets` is asked about gets its lists
filled the same way first, so what is admitted is what is built. The list is empty where one of the
conjuncts with the cast is itself a null test, since Spark moves those. And it leaves out what
stands to the left of the cast inside an `AND` that is written twice: for Spark that `AND` is one
conjunct. Three rules keep this safe:

- *It is no child.* `childrenOf` does not return it, so no walk over values or ranges sees it. The
  node's key, its canonical form and the analysis ask for it by name. Its conditions are the very
  nodes of the fold, so nothing is computed twice.
- *The analysis makes one chain of it*, a step `AFTER_AND` a condition, and only in a body that
  emits all of them before the node.
- *A split takes it away.* Where the filter is cut into several roots, each root that does not begin
  with the whole list gets the node again with an empty `before`, and the reach stays `CONJUNCTS`:
  no chain at all, not even the arms, since Spark makes the cast before it looks at them. That holds
  for a later root with the second use of the cast too. The guard is then wide, line 3 of 3.6.

**The tests for null go to the right.** A filter's conjuncts are folded in order into one balanced
`And` (`andFold`, `CG/VarkaExpressionCompiler.java:1107` and :1137). Where one of them holds an
`Unmarked`, the fold becomes `And(fold(the others, in order), fold(the null tests))`. A null test is
then to the left of nothing and protects nothing, as in Spark. The answer does not depend on the
order. Without an `Unmarked` the fold is what it is.

**The shape that matters most**, `WHERE s <> '' AND CAST(s AS DATE) > d`, is then one kernel: row
820's match on the left, the cast on the right, side `AFTER_AND`. A batch with empty strings stays.

### 3.6 Where the guard stays too wide: the short list

The answer is right in all of these. A batch with a marked row that Spark does not read goes back:

1. a cast written twice or more in a projection, to the right of an `AND` or `OR`;
2. a cast in a null test over a comparison, such as `(CAST(s AS DATE) > d) IS NULL`;
3. a filter split by size into several roots (`CG/VarkaExpressionCompiler.java:1150-1215`), where
   the condition is in another body (`armChainsIn`);
4. more than 4 chains, a cycle of guards, a guard inside its own condition;
5. `spark.sql.legacy.filterShortCircuitOnNullConjunct`, where Spark drops a row at a null conjunct;
6. a conjunct that the kernel does not take, if it runs after the kernel (`VarkaConjunctOrder`);
7. a null that stops Spark before it reads the text: `d > CAST(s AS DATE)` with `d` null, where
   Spark evaluates the left side first, and a filter's test for null of a column beside the cast.

Not on the list, since no batch gets that far: the two shapes of item 11, which are declined when
the query is planned.

The list is a constant in the test tree with a name a line, `VarkaWideGuards`. Row 909's fuzzer
fails on a needless decline whose shape is on no line of it.

### 3.7 Strings that a filter keeps

`filterCompact` gets a branch for a `VarCharVector` of the batch's row count: count the bytes of the
selected rows from the offsets, allocate once, copy each run of selected rows by one copy, write the
offsets and the validity. 32-bit offsets are enough, since the source had them. Vectors with 64-bit
offsets and view vectors stay with `compactGeneric`.

Whoever reads the strings by row next reads them through Arrow then. Section 6 measures that. If it
loses, the branch is taken only where the operator above has a derived input over that column, which
`VarkaColumnarRule` knows when it plans, and the filter node carries the ordinals.

### 3.8 Giving up, and counting

- **Giving up.** For each text input the evaluator holds a number, `skip`. After a batch whose odd
  rows are more than half of its live rows, `skip` is 63. While it is above 0 the pre-pass calls
  Spark's function for every live row and does not load a word. Then one batch tries the lanes
  again. Null rows are not counted on either side.
- **Two metrics.** `text rows by Spark` counts the patched rows. `needless declines` counts the
  batches that went back with `TEXT_ERROR` alone and whose row path then ended without an error. The
  row path of `VarkaColumnarToRowExec` gives an iterator that is read later, outside `serveBatch`,
  so there the count is taken when the iterator has given its last row.

### 3.9 What is deliberately unchanged

- `WeekdayLeaf` and `TruncLevelLeaf` keep their rule: nobody waits for a change there.
- The reach of every other guard (3.5). `large` and view vectors. A text that is the input of
  another expression. Dictionaries: `PLAN.md` 3.4 wants each distinct text parsed once, and no
  vector that Varka reads today has codes; row 858 brings them, and a row after it, outside this
  milestone, parses by them (`PLAN.md` 8.3).

### 3.10 Registered op counts

`Unmarked` adds no lane operation to the value: one read of the mark's word, one mask made from it,
and the guard's `and` and `or`. A kernel with no `Unmarked` keeps its bytes; a recorded count that
moves is a fault of this row.

## 4. Files

| file | what | part |
|---|---|---|
| `CG/varka/VarkaTextCast.java`, `VarkaTextSource.java`, `CG/VarkaDerivedInput.java`, `CG/varka/VarkaDerivedKind.java` | 3.1 | a |
| `CG/varka/TextColumn.java`, `TextLanes.java`, `TextPatches.java` | 3.2, 3.3 | a |
| `CG/VarkaTextCompiler.java`, `CG/VarkaFamily.java`, `CG/VarkaConjunctOrder.java` | 3.2; item 8 of section 2 | a |
| `EJ/varka/VarkaKernelRunner.java`, `VarkaKernelScratch.java`, `EJ/VarkaEvaluatorBase.java` | the five places | a |
| `CG/varka/VarkaConversionNodes.java`, `Analysis.java`, `Slots.java`, `VarkaVectorWalk.java`, `VarkaFusedKernel.java` | 3.4 | b |
| `Analysis.java`, `VarkaVectorWalk.java`, `VarkaBodyEmitter.java`, `CG/VarkaExpressionCompiler.java` | 3.5 | c |
| `EJ/VarkaFilterEvaluator.java` | 3.7 | d |
| `EJ/VarkaExecMetrics.java`, `EJ/varka/VarkaFallbackAccounting.java`, `EJ/VarkaEvaluatorBase.java` | 3.8 | e |
| `sql/core` tests: `benchmark/VarkaTextCastBenchmark`, its queries' suite, the results | section 6 | f |

**Lists kept by hand.** For the node: every `switch` of `VarkaVectorIR`, the reference interpreter
`VarkaReference`, `VarkaIrGrammar`, and the lists of `sql/varka/ADDING_AN_EXPRESSION.md`. For
`ArmStep`: `VarkaLoopEmitter.GuardForTest`, and in the tests `VarkaSmtNodes`, `VarkaSmtSamples`,
`VarkaGuardSpecs` and `VarkaGuardEdgeSuite`. For the kinds: `VarkaInputVectors`,
`VarkaCoverageCompositionFuzzSuite`, `VarkaReproduction`. For the status: `STATUS_BITS` and its
names in `VarkaFallbackAccounting`. For the family: `VarkaFamilySwitchQuerySuite`, and the config's
suite.

## 5. Tests, and what each is for

- **`TextColumnSuite`** (a; twin at 128 bits): the pre-pass against `stringToDate` called a row. 0
  to 130 rows; no odd row, one at each place of a block, all; null rows with garbage in their
  offsets' bytes; the last text ends at the buffer's last byte. *Fails if a patch lands on another
  row or on a null one.*
- **`VarkaTextInputSuite`** (a): each kind of 3.1 through a whole query with a test parser; a batch
  of 10,000 rows after one of 10. *Fails if a buffer is sized for 4 bytes a row.*  A reproduction
  with a text input plays again.
- **`without a kernel a cast declines`** (a): with no stand-in, and for the reason of 3.2.
- **`VarkaTextErrorSuite`** (b, grows in c): a table of shape, mode and text. Each line also says
  *kernel* or *declined*, and how many batches were served and how many went back; all three are
  asserted, so that a line cannot pass on the row path unseen. Under ANSI the whole error is
  Spark's: class, message, parameters, query context. Without ANSI and for `TRY_CAST`, null.
  Shapes: a bare output; an arm of `IF` and `CASE`, read and not; `(CAST(s AS DATE) > d) IS NULL`,
  *which fails if the guard is not run there*; and under ANSI, as *declined*, `COALESCE` over the
  cast and `IS NULL` of it (item 11), which are *kernel* in the other two modes.
- **`a marked row is not null`** (b): the output `CAST(s AS DATE) > d` with `d` null beside a marked
  `s`. Spark evaluates the left side first and raises. *Fails if a validity hides the mark.*
- **The same table for `AND` and `OR`, and for boolean `IF`, `CASE` and `COALESCE`** (c): left or
  condition true, false and null, by 0 and 1 marked rows. *A null on the left fails if the guard
  asks for "true". `COALESCE(CAST(s AS DATE) > d, e)` with a marked row fails if its first arm
  narrows the guard.*
- **`a split filter`** (c): enough conjuncts for two roots, the cast in the second and then in both.
  The answer and the error are Spark's, and the batch goes back. *Fails if a root uses a condition
  that it does not emit.*
- **The four traps** (c), each a query where Spark raises: `x IS NOT NULL AND CAST(s AS DATE) > d`
  with `x` null beside a marked `s`; the two-column projection of section 2; the same cast in two
  conjuncts, with a conjunct before and between them, and once more with the first use in an arm
  that is not taken, `IF(e, CAST(s AS DATE) > d, false)`; the query with the repeated `AND` of
  section 2. Each first asserts that the plan has a Varka node with the cast in its kernel, since
  the row path raises too. The first three run with compiled stages and without. The last runs
  without them alone (`spark.sql.codegen.wholeStage=false`): with them `VarkaColumnarRule.scala:460`
  leaves such a filter to Spark, and nothing would be tested. *Each fails if its rule of 3.5 is
  taken out; the part shows that once, on a copy.*
- **`a later conjunct on another lane`** (c): `s <> '' AND CAST(s AS DATE) > a AND CAST(s AS DATE)
  < b AND k > 5L`, `k` a `BIGINT`, a tenth of the strings empty. The kernel takes all four, every
  batch is served, and with one `hello` the error is Spark's. The same with a `DOUBLE` in place of
  `k`, which goes through `acrossKinds`. *Fails if the list is filled before the last lift.*
- **`IN over a cast`** (c): `CAST(s AS DATE) IN (..)` with three literals, one `hello` in the batch:
  Spark's error. The compiler makes an `Or` of three compares of it, and the cast, written once,
  stands in the right arm of two. Spark always reads it. *Fails if an `Or` of an `IN` narrows the
  guard.* And `d IN (DATE'2026-01-05', CAST(s AS DATE))` declines, since an element is no literal.
- **`the headline query`** (c): `s <> '' AND CAST(s AS DATE) > d`, a tenth of the strings empty:
  every batch is served, `needless declines` is 0 from part e on.
- **`no kernel moved`** (b, c): the recorded classes and counts of all suites are as they were.
- **`VarkaFilterStringsSuite`** (d): a filter that keeps none, one, every second, all but one and
  all rows; strings of 0 to 40 bytes, nulls; then a cast above it: the projection runs in the
  kernel, and nothing leaks when the allocation is refused. Then `s <> '' AND CAST(s AS DATE)
  BETWEEN a AND b`: the plan is filter, projection, filter, each of them Varka's, and no batch goes
  back. *Fails if the strings leave Arrow between the first two.*
- **`giving up`** (e): 200 batches of odd rows call the lanes 4 times; two good batches bring them
  back. `needless declines` is 1 for a batch of line 1 of 3.6, and 0 for a batch that raises.

## 6. The measurement

`VarkaTextCastBenchmark` in `sql/core`, dispatched on `benchmark.yml`, by the rules of
`../m12/PLAN.md` 6.1 with its class `VarkaTrialRuns`; the EPYC 7763 and the EPYC 9V45, and 128 bits
by `-XX:MaxVectorSize=16`. 2 million rows from the Arrow cache, dates of 10 bytes, one row in 31
null. The stand-in reads the dates.

ANSI is the default, and under it the first `hello` ends the query. So each section names its cast.
`max` is always over a subquery, `SELECT max(v) FROM (SELECT .. AS v FROM t)`: written in one level
the cast is part of the aggregate, and both arms would time the row path. Before it times an arm,
the class asserts that the plan has its Varka node, or none for the row path, and after it that no
batch went back where none should.

| section | the cast, the odd texts | arms |
| :--- | :--- | :--- |
| `max`, odd rows 0, 1, 10 and 100% | `TRY_CAST`; half `2026-1-5`, half `hello` | row path, kernel; at 100% also with no giving up |
| `max`, the same shares | `CAST` under ANSI; `2026-1-5` alone | row path, kernel |
| `max`, 0% | `CAST` under ANSI | the kernel with the walk over odd rows, and with none |
| `max`, a third each `2026-01-05`, `2026-01-05 10:15:30`, `2026-1-5` in turn | `CAST` under ANSI; the last two are odd | row path, kernel |
| `max`, long strings: odd texts of 200 bytes, at 10 and 100% | `TRY_CAST` | row path, kernel |
| `max(d)` over `s <> '' AND CAST(s AS DATE) > d` | `CAST` under ANSI; a tenth of the texts empty, none odd beside them | row path, kernel, kernel with reach `ARMS` |
| `max(v)` over the cast `WHERE i < k`, keeping 1, 50 and 99% | `CAST` under ANSI; none | row path, 3.7 on, 3.7 off |
| `SELECT s .. WHERE i < k`, by `toRdd().count()`, so that each string is read into a row | no cast | the same three |

The two last sections are `VarkaFilterStringsBenchmark`, which 898d brings and runs; the others are
898f. **898f runs before 899a starts**, since its rule governs every kernel after it.

**The rule of the row** (`PLAN.md` section 4, C). At 1% and 10% the query's extra time is at most
what Spark's function takes for those rows, by the 100% section, plus 10%. At 100% it does not
"lose". Both hold for both casts, and the section of long strings "loses" at neither share. If one
fails on a CPU, no kernel of rows 899 to 904 is built on this and the lead gets the numbers.

**The rule of 3.7:** if the last section "loses" on a CPU, the narrow form is taken.

### 6.1 Predictions, registered before the run

1. The walk over odd rows costs under 2% of the query with none.
2. An odd row costs Spark's function and under 5 ns more: a string object and a store.
3. With no giving up the 100% section loses 3 to 10%; with it, under 2%. The stand-in is the slow
   case: the `plain` form takes 14.617 ns a date on the EPYC 9V45, and the lanes 1.925
   (`results/vechrono-parse-forms.txt`).
4. The headline query with reach `ARMS` is slower than the row path, since each batch is done twice.
5. Copying runs of strings beats the row by row copy at 50% and 99%, and is equal at 1%.

## 7. Risks

1. *A fifth trap.* Spark may evaluate a cast in a place that section 2 does not know. The guard
   would then be too narrow, and rows would come back where Spark raises: the worst fault this row
   can have. The fuzzer of row 909 starts here for that reason, with `AND`, `OR`, repeats and null
   tests, and compares errors. If one is found that has no simple rule, `Reach.ALL` is given up and
   part c keeps `CONJUNCTS`, which still has the headline query.
2. *Other values of a marked row*: 1 is not safe for every guard (`1 - x` under a range). Such a
   guard is as wide as it is today; if the metric shows it often, it goes on the list of 3.6.
3. *Two inputs for one column* count against `MAX_INPUTS`, 64, and a cast to `TIMESTAMP` in a zone
   takes three (row 900). Part b has a query at the limit.

## 8. Sequencing

Six parts. a, b, c in order; d needs a; then e, and f last. 898a also needs 897a, for texts of any
length.

**Check again before you start:**

- part 820b merged: the fourth component of `VarkaDerivedInput`, `STRING_MATCH`, the sink's list and
  its keys. If 820 took another way, 3.1 follows it;
- `StringLoadOps.texts`: its arguments and what it says of rows that are not live;
- the free bits of the status: 0 to 9 are the kernel's and 10 to 13 the runner's in this tree;
- whether milestone 11 (row 842 and its neighbours) moved the predicate's fold or `Analysis`; if the
  compiler has one place for "who is evaluated when", 3.5 belongs there;
- the comment on `generatePredicateCode`: seven points on 1 January 2027. A new one may be a trap;
- the default of `skipForShortcutExpr`. If it is true by then, the second trap is smaller, and the
  rule stays, since a user can set it.

| part | title | branch | lines |
| :--- | :--- | :--- | ---: |
| 898a | `[VARKA-898] Fill a typed column from text, odd rows by Spark's own function` | `varka-898a-text-input` from `master` after 820b and 897a | 850 |
| 898b | `[VARKA-898] Send a batch back only for a bad text that is read` | `varka-898b-text-marks` after 898a | 650 |
| 898c | `[VARKA-898] Let AND and OR protect a text that Spark does not read` | `varka-898c-guard-reach` after 898b | 840 |
| 898d | `[VARKA-898] Keep a filter's strings in Arrow for the kernel above it` | `varka-898d-filter-strings` after 898a | 450 |
| 898e | `[VARKA-898] Stop trying lanes on a column of odd texts` | `varka-898e-give-up` after 898c and 898d | 350 |
| 898f | `[VARKA-898] Measure what odd texts cost a query` | `varka-898f-benchmark` after 898e | 300 |

The lines of 898d hold its benchmark, 100 of the 450. 898f has the class, a suite that runs each of
its queries over 1,000 rows, the results files, and section 9 with the verdict.

Each part is green alone, since nothing of it is reached without the stand-in. 898d is the
exception: it changes filters that run today, so its benchmark is run before it merges. 898c starts
with the four traps as tests, which pass then, since the guard is still wide.

Commands: `build/sbt 'catalyst/testOnly *TextColumn* *VarkaGuard*'`, then `build/sbt 'sql/testOnly
*VarkaText* *VarkaFilter*'`; the family brings a config, so also `build/sbt 'hive/testOnly
*SparkConfigBindingPolicySuite'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
