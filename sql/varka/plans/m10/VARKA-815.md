# VARKA-815: The partial aggregate operator

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Nothing was
compiled or run for this plan. Short names: `ES` is
`sql/core/src/main/scala/org/apache/spark/sql/execution`, `EJ` is
`sql/core/src/main/java/org/apache/spark/sql/execution`, `CG` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, and `ST` is
`sql/core/src/test/scala/org/apache/spark/sql/execution`.

**Section 3.2 to 3.6 is the contract of the milestone.** Rows 816 to 822 plug into it, and their
plans cite it. A builder who finds that it must change says so to the lead before changing it.

*28 December 2026, changes agreed for rows 818 to 821; where they differ from the text below, they
hold:* `VarkaKeyField` gets `nullable` (`VARKA-818.md` 3.1); `append` copies a template of the start
values (818 3.2); `VarkaAggregateUpdate` gets `buffersWritten()` and `buffersCleared()` (818 3.8);
the buffers get `release()`, which gives their memory back (`VARKA-819.md` 3.4); after refused
memory the fallback resumes at the refused row (819 3.4); a test hook refuses memory (819 3.5); the oracle pins Spark's adaptive partial aggregation off (818 5); and the
evaluator's column check admits string vectors for keys (`VARKA-820.md` 3.4).

*1 January 2027, from `READING_GROUPING.md` 6:* **one commit may cover several functions.** An
update is no longer "one function's work" but that of one function or of several (3.2), so that row
818's part F can add all sums of a row in one loop. This row makes one update a function, as before.

## 1. Where this came from

A fused filter hands its rows to Spark's aggregate, and most of the gain is lost there. Over 20
million cached rows the pi query took 606 ms in Spark, 736 ms with the filter alone fused, and 60 ms
once `count(*)` was fused too
(`VarkaCountBenchmark-jdk25-runner-epyc7763-fused-count-results.txt`). `VarkaFilterCountExec` does
that for one function with no key. This row builds the node that does it for any function: one node
below the shuffle that gives Spark's partial buffers bit for bit (`m10/PLAN.md` 2.5).

## 2. The admission check, done

1. **No new IR node and no change to the emitter are needed.** `VarkaExpressionCompiler
   .compilePartial` (`:171`) compiles a list of expressions, and `VarkaKernelEvaluator.project`
   (`EJ/VarkaKernelEvaluator.java:308`) runs it: computed entries come in fresh Arrow vectors and a
   bare column is forwarded with no copy. `VarkaEmitOptions.severalKernels` already splits a list
   that is too big for one method over several kernels (`VarkaKernelPart`). So the aggregate's
   arguments are a projection. The filter keeps the kernel it has, `VarkaFilterEvaluator.filterMask`
   (`EJ/VarkaFilterEvaluator.java:204`), which gives a bitmap and its count.
2. **A kernel raises no SQL error.** It returns a status, and a non-zero one means "this batch's
   outputs are not valid and the caller must recompute the batch on the row engine"
   (`CG/varka/VarkaFusedKernel.java:56`). `VarkaKernelRunner.invoke` (:314-325) turns it into a
   throw that every caller routes to its fallback. So computing an argument on a row that the filter
   rejects can cost a batch its kernel and can never give a wrong answer or a false error.
3. **Spark's buffer semantics can be reused whole for the fallback.** `AggregationIterator.scala`
   builds one mutable projection of the functions' `updateExpressions` over the buffer and the
   input, with a `FILTER` clause as `If(filter, update, buffer)` (:167-215). Given a buffer row that
   is a view of our memory, that projection is the fallback.
4. **A complete aggregate can be split again with public pieces.** `CombineAdjacentAggregation`
   made it from a partial and a final one by keeping the final one's distribution, attributes and
   results. 3.8 reverses each step. Two cases differ in the answer; 3.8 names them.
5. **What the check rejected.** A fold inside the filter's or the arguments' kernel (one loop from
   column to buffer) needs new IR roots, a carried state and new epilogues, for each function. It
   is not built. 3.2 keeps the place where it would go in.

*What still needs a run:* nothing before part A. Part D has the measured rule for the old node.

## 3. The design

### 3.1 The parts and how a batch moves

```
VarkaAggregateExec                 the node: Spark expressions, one child of batches
  VarkaAggregatePlanner            decides, at plan time, whether all of it can run; or why not
  VarkaAggregatePlan               what the tasks need, in ordinals: the planner's answer
  VarkaAggregateIterator           a partition: batches in, buffer rows out
    VarkaAggregateEvaluator        a batch: kernels, folds, or the fallback; once counted
      VarkaFilterEvaluator         the selection (exists)
      VarkaKernelEvaluator         arguments, FILTER masks, computed keys (exists)
      VarkaAggregateGroups         the group number of each row (one group here)
      List<VarkaAggregateUpdate>   one a function here; one may serve several (3.2)
      VarkaAggregateFallback       Spark's update expressions, row by row
    VarkaAggregateBuffers          the state, by column; both paths write it
```

One batch, on the kernel path:

1. **Compute.** The filter kernel gives the selection. The argument kernel gives a batch of inputs.
2. **Assign.** Each live row gets a group number. With no keys this is group 0 and costs nothing.
3. **Prepare.** Each function reads its inputs and the buffers and says whether it can take the
   batch. It may fold into memory of its own. It writes no buffer.
4. **Commit.** Only if every function said yes, each writes the buffers. With one group the fold is
   done in prepare and commit stores it. With many groups (row 818 on) prepare only checks what can
   refuse, a bound over every group's buffer, and commit does the fold in place.

**Why prepare and commit are apart.** If function 1 wrote its buffer and function 2's bound then
failed, the fallback would add the batch to function 1 twice. So a refusal is possible until the
last prepare and not after. A commit does not refuse and does not throw. If one does throw, the task
must fail and give no answer, and today's code would not do that: `serveBatch` falls back on
whatever `isCatchable` admits, and `VarkaKernelRunner.isCatchable` (:627) admits every `NonFatal`
error, an `AssertionError` or an `Error` of our own included. The batch would be added twice. So:

- From the first commit to the end of the kernel path, the release of the arguments' batch included,
  `VarkaAggregateEvaluator` wraps any throwable in `VarkaAggregateCommitError extends Error`, with
  the cause. A decline or an assertion thrown there is wrapped like the rest. A fatal error
  (`!NonFatal`) passes as it is, since `isCatchable` refuses it already.
- `VarkaAggregateEvaluator` overrides `isCatchable` (`EJ/VarkaEvaluatorBase.java:1022`):
  `!(e instanceof VarkaAggregateCommitError) && super.isCatchable(e)`.

### 3.2 The functions: what rows 816, 817 and 822 implement

New, in `EJ`, all Java:

```java
/** One aggregate function as the tasks see it: ordinals and facts, no Catalyst expression. */
public sealed interface VarkaAggregateFunction extends Serializable permits VarkaCountFunction {
  /** The ordinal of its argument in the input batch, or -1 where it reads none (count(*)). */
  int input();
  /** The ordinal of its FILTER clause, a BOOLEAN input, or -1. */
  int mask();
  /** Its buffer's fields, in the order of Spark's aggBufferAttributes. */
  List<VarkaBufferField> fields();
  /** FREE: any order gives the same bits. ROW: a group's values go in row order (2.3). */
  VarkaFoldOrder order();
  /** Whether one group's buffer may be split in two and merged (the table of PLAN.md 2.6). */
  boolean splittable();
  /** The update over one partition's buffers; its first field is at `at`. */
  VarkaAggregateUpdate newUpdate(VarkaAggregateBuffers buffers, int at);
}

/** The work of one function, or of several, in one task. Used by one thread, a batch at a time. */
public interface VarkaAggregateUpdate {
  /** Reads; folds into its own scratch; false declines the batch for all. Writes no buffer. */
  boolean prepare(VarkaAggregateBatch batch);
  /** Writes the buffers. Neither refuses nor throws. */
  void commit(VarkaAggregateBatch batch);
}

/** The batch as the folds read it. */
public final class VarkaAggregateBatch {
  int rows();                      // the rows of the batch
  VarkaLive live(int function);    // the rows this function takes
  long data(int function);         // the address of its argument's values, 0 for none
  int width(int function);         // bytes a value: 1, 2, 4, 8, 16; 0 for a BOOLEAN's bitmap
  boolean oneGroup();              // no keys, or one group so far
  MemorySegment groups();          // an INT a row, -1 on a row that is not live; null if oneGroup
  long rowsBefore();               // an upper bound on the live rows of any function so far
}

/** A set of rows: `bits` null means every row. One bit a row, in whole 64-bit words. */
public record VarkaLive(@Nullable MemorySegment bits, int count) {}
```

- **One update for several functions.** `VarkaAggregateEvaluator.updatesOf(functions, buffers)`
  makes the task's list of updates, and it is the one place that says which functions share one.
  Here it calls `newUpdate` once a function. A shared update holds its members' updates: its
  `prepare` is true only if each member's is, and its `commit` writes all their buffers, by one loop
  or by each member's own `commit`. The evaluator prepares the whole list, then commits the whole
  list, so the rule of 3.1 does not change. *Why now:* rows 816 to 822 all write to this contract,
  and at few groups one loop over all sums of a row is exact for `DOUBLE` too (`VARKA-818.md`
  3.9.1).
- **Live rows.** A function takes the rows that are selected by the filter, pass its `FILTER`
  clause, and have a value that is not null. That is an AND of up to four bitmaps: the selection;
  the clause's data and its validity (a clause is true only where it is not null); the argument's
  validity. `VarkaSelectionBitmap.andInto` (`:78`) does the AND and `countSet` (`:103`) the count.
  The plan lists the distinct `(input, mask)` pairs, and each is made once a batch. **A pair with no
  mask whose argument has no null in the batch is the selection's own `VarkaLive` object**, and so
  for `count(*)`: two columns without nulls then show by identity that they take the same rows.
- **`rowsBefore`** is the rows the filter selected (all rows, with no filter) in the partition's
  earlier batches, on both paths, since the buffers were last empty. No function and no group can
  have taken more, so a guard on `rowsBefore() + rows()` is sound for each.
- **Where an argument's address comes from.** A bare column of the child is read where it lies in
  the input batch, and no kernel sees it. A computed entry comes from the arguments' kernel. The
  planner makes the split (3.5), so an aggregate over bare columns has no arguments child at all.
- **The folds are hand-written batch loops**, static methods in `CG/varka` beside `LongRangeOps`
  (`least`, `greatest` over a long column: the model for style, forms and tests). They take the
  data address, `VarkaLive` and a small `long[]` or `double[]` for the state. Rows 816 to 822 add
  them.
- **The seam for an in-kernel fold.** `prepare` sees values in memory. If a later row wants one loop
  from column to buffer, it adds a kernel whose output is the folded state and an update that reads
  it; nothing else here changes.
- **The sealed list** makes `javac` name every `switch` that a new function needs.

### 3.3 The buffers: one layout that both paths write

```java
/** One field of a function's buffer. */
public record VarkaBufferField(DataType type, int words) {}   // words: 1, 2 or 3

public final class VarkaAggregateBuffers implements AutoCloseable {
  VarkaAggregateBuffers(List<VarkaBufferField> fields, VarkaAggregateMemory memory);
  int groups();
  boolean reserve(int groups);     // false: the memory was refused; what is held is unharmed
  int append();                    // a new group, its fields zeroed and null; needs reserve
  long values(int field);          // address: group g is at g * 8 * words
  long nulls(int field);           // address: one byte a group, 1 for null
  void clear();                    // no groups; keeps the memory
}

/** Where the buffers' memory comes from. */
public interface VarkaAggregateMemory extends AutoCloseable {
  /** `bytes` of memory holding what `old` held, or null when refused; `old` is then untouched. */
  @Nullable MemorySegment resize(@Nullable MemorySegment old, long bytes);
}
```

- **By column**, so that a kernel updates one field over many groups. A value takes 8 bytes a word
  whatever its type: an `INT` or a `BOOLEAN` is sign-extended, a `FLOAT` or `DOUBLE` is its raw
  bits. An address changes at `reserve`, so an update reads it anew each batch.
- **Decimals.** To 18 digits one word, the unscaled long. Above, two words, low first, two's
  complement. Three words only in the held form below.
- **Memory.** `VarkaArrowAggregateMemory` takes it from the evaluator's task allocator. Row 819 adds
  one over `TaskMemoryManager`, which may refuse.
- **The row view.** `VarkaBufferRow extends BaseGenericInternalRow` (Java; `rows.scala:30`) shows
  one group's fields as a Spark row: `at(int group)`, the getters by type, `setNullAt`, the setters
  and `setDecimal(i, value, precision)`. Spark's initial-value projection, its update projection and
  the output projection all go through it, so no function writes its own fallback, its own start
  values or its own output. The evaluator runs the initial-value projection on each group right
  after `append`.

**Two forms of a wide decimal, one flag.** Spark keeps a decimal sum in two ways. In a hash map or
an interpreted buffer it is *written* after each row, and `UnsafeRow.setDecimal` makes it null as
soon as it leaves its precision (`UnsafeRow.java:271`). In whole-stage code with no keys it is
*held* in a Java variable, unbounded, and only checked when the row is written at the end
(`AggregateCodegenSupport.scala:104-131`). The answers differ when a sum leaves 38 digits and comes
back. So the plan carries

```java
public enum VarkaBufferForm { WRITTEN, HELD }
```

and **the row view and the kernels read the same flag**: in `WRITTEN`, `setDecimal` nulls a value
past the precision as Spark's does; in `HELD`, it keeps it, in three words. If the view ignored the
flag, a fallback in the middle of a partition would change an answer.

*Which form Spark would have taken*, decided at plan time: `HELD` where there are no keys and
`WholeStageCodegenExec.compiles(conf, expressions, schemas)` (`:618`) is true of the aggregate's
expressions and its input and output types; `WRITTEN` otherwise. **A gap that stays:** Spark can
drop a compiled stage at run time, when a method passes `spark.sql.codegen.hugeMethodLimit` or the
code does not compile (`:1052-1073`). The planner cannot see that. Then Spark's own answer is
`WRITTEN`'s and Varka's is `HELD`'s, on a sum that leaves 38 digits and returns. Both answers were
seen on the released Spark 4.3.0 (`VARKA-817.md` 2.1). The gap is accepted and documented: Varka
gives the answer of the compiled stage, Spark's default (the lead's default, after advice, not the
owner's own words). `spark.sql.codegen.factoryMode=NO_CODEGEN` is no part of the gap: `compiles`
reads it. In this row no function has a decimal buffer; row 817 uses the flag.

### 3.4 The groups: what rows 818 to 821 implement

```java
public interface VarkaAggregateGroups extends AutoCloseable {
  enum Assigned { DONE, DECLINED, NO_MEMORY }
  /** Writes a group number for each live row of the batch, adding groups; the kernel path. */
  Assigned assign(VarkaAggregateBatch batch, ColumnarBatch inputs, VarkaLive selected);
  /** The group of one row's key, added if new, or -1 when memory is refused; the fallback. */
  int group(InternalRow keys);
  /** Shows group g's key as a row of the grouping attributes, for the output. */
  InternalRow key(int group);
  void clear();
}
```

This row has one implementation, `VarkaSingleGroup`: one group, present before the first batch, so
an empty partition still gives its row, as Spark's ungrouped aggregate does
(`HashAggregateExec.scala`, `doExecute`). An aggregate with keys is declined until row 818.

Three rules for the later rows:

- **`assign` may add groups and the batch may still be declined.** That is harmless: a new group
  holds the initial values, and every group added has a live row, which the fallback then finds
  through `group` in the same table.
- **`group` and `assign` read one table.** The kernel path packs keys, the fallback packs the same
  words from a row.
- **`NO_MEMORY` comes before any commit.** The iterator then gives out every group as a partial row,
  calls `clear` and offers the batch again (`m10/PLAN.md` 2.6). A second refusal on an empty table
  is Spark's out-of-memory error. In this row the arm throws `IllegalStateException`.

Row 818's many-groups rule reads `VarkaAggregateFunction.splittable` of every function.

### 3.5 The plan: how keys, functions and buffers are described

```java
/** The planner's answer, sent to the tasks. Ordinals are into `inputs`' output. */
public record VarkaAggregatePlan(
    Seq<NamedExpression> inputs,             // arguments, FILTER clauses, keys, each once
    List<VarkaKeyField> keys,                // empty in this row
    List<VarkaAggregateFunction> functions,
    VarkaBufferForm form,
    boolean completeOrigin) implements Serializable {}
/** One key: its input, its type, and its bytes when packed. Row 818 gives it its first use. */
public record VarkaKeyField(int input, DataType type) implements Serializable {}
```

`inputs` holds the computed arguments, the bare columns, and a `BOOLEAN` entry for each `FILTER`
clause, which the compiler writes as a data bitmap and a validity bitmap (`BoolOutput`). Equal
expressions, by `semanticEquals`, share an entry, so `sum(x)` and `avg(x)` read one column. A column
under `count(x)` alone may have any type: only its validity is read, through
`ArrowColumnVector.getValueVector().getValidityBuffer()`. It goes in as a bare attribute.

An ordinal in `inputs` is resolved once a task: `VarkaAggregateEvaluator` hands the computed
entries, in order, to one `VarkaKernelEvaluator`, and keeps for each bare entry its ordinal in the
child's output. With no computed entry it makes no arguments child.

### 3.6 The planner

`EJ/VarkaAggregatePlanner.java`, `static Answer plan(Request r)`, where `Answer` is a sealed pair,
`Planned(VarkaAggregatePlan)` and `Declined(VarkaDecline)`. The request holds the grouping
expressions, the aggregate expressions, the condition, the child's output, the session's emit
settings, the form and `completeOrigin`. In order:

1. Every aggregate expression: mode `Partial`, not `DISTINCT`, a `DeclarativeAggregate`.
2. `functionOf(AggregateFunction f, ..)`, a `switch` over Spark's classes. Here one arm: `Count`.
   `count(*)`, and `count(c1, .., cn)` where no child is nullable, read no argument, as Spark's own
   update does (`Count.scala:94-104`); `count(x)` reads `x`; a count of several children, some
   nullable, reads no argument and has as its `mask` the `BOOLEAN` entry `c1 IS NOT NULL AND ..`,
   with the clause added by `AND` if there is one; a null literal declines. Any other class:
   `Declined("no kernel for " + prettyName + " over " + type)`.
3. Its argument and clause join `inputs`. **An argument that can raise is guarded by its filter.**
   A division by a column that is zero only on rows the filter rejects would decline each batch
   under ANSI. So where `VarkaConjunctOrder.canRaise(arg)` (`:672`, made public) holds with
   decimal `+`, `-` and `*` taken as safe, and there is a filter or a clause, the entry is
   `If(condition AND clause, arg, null)`: `guardUnderArm` then asks the guard of the arm's rows only
   (`CG/varka/Analysis.java:872-890`). If the wrapped entry does not compile, the plain one is used.
   Decimal arithmetic is left plain because `canRaise` calls all of it raising, and q6 would pay
   for its filter twice.
4. `compilePartial(inputs, ..)`: an entry that is neither compiled nor forwarded declines the
   aggregate with the compiler's own reason. **All or nothing.**
5. A form or a complete origin that a function cannot answer (3.8) declines.

The rule and the node call the same method, as `VarkaFilterExec` does with `compilePredicate`, so
what was admitted is what runs.

### 3.7 The node, the rule, the switch and the reasons

`ES/VarkaAggregateExec.scala` (Scala, since it is a `SparkPlan`):

```scala
case class VarkaAggregateExec(
    groupingExpressions: Seq[NamedExpression],
    aggregateExpressions: Seq[AggregateExpression],   // mode Partial
    resultExpressions: Seq[NamedExpression],          // grouping attributes ++ buffer attributes
    projectList: Option[Seq[NamedExpression]],        // the projection absorbed below, or None
    condition: Option[Expression],                    // the filter absorbed, all of it fused
    wholeCondition: Option[Expression],               // as VarkaFilterExecBase has it
    form: VarkaBufferForm, completeOrigin: Boolean,
    child: SparkPlan, sessionEmit: VarkaSessionEmit)
  extends UnaryExecNode with PartitioningPreservingUnaryExecNode
```

Output, `producedAttributes`, `stringArgs` and the partitioning follow
`VarkaFilterCountExec.scala:60-100`. It requires no distribution, as a partial aggregate does.

**The rule.** One arm in `VarkaColumnarRule.postColumnarTransitions`, before the two count arms:
`case agg: HashAggregateExec if conf.varkaAggregateEnabled => VarkaAggregateRewrite(agg)`. The new
object `ES/VarkaAggregateRewrite.scala` keeps the rule file small. It

- refuses a streaming aggregate, `initialInputBufferOffset != 0`, mixed modes, a mode other than
  all `Partial` or all `Complete`, and, for `Partial`, result expressions that are not the plain
  attributes above (a `Complete` one keeps its own, 3.8);
- finds the batches below, by `inputOf(child)`: a `VarkaFilterColumnarToRowExec` gives its child,
  its condition and its narrowing; `ColumnarToRowExec(c)` gives `c`; a cached scan that serves both
  rows and batches gives itself; a `VarkaColumnarToRowExec(list, c)` gives `c` and `list`; a
  `ProjectExec(list, below)` gives `inputOf(below)` with the lists composed. In each case the
  batches must be `arrowFriendly` (`VarkaColumnarRule.scala`, made `private[sql]`). Anything else,
  a residual `FilterExec` among them, declines: "part of the filter is Spark's";
- substitutes the absorbed projection into the arguments for the kernels, and keeps it for the
  fallback. An absorbed entry that can raise and is read only under a `FILTER` clause declines,
  since Spark's order of the two is its code generator's.

`SortAggregateExec` and `ObjectHashAggregateExec` are left to Spark.

**The switch.** `spark.sql.codegen.varka.aggregate.enabled`, internal, `VARKA_AGGREGATE_ENABLED` in
`SQLConf.scala` beside `VARKA_FUSED_COUNT_ENABLED` (:4012), with the same version and
`.withBindingPolicy(ConfigBindingPolicy.NOT_APPLICABLE)`. Default **false** in parts A to C and
**true** in part D.

**The reasons.** A declined aggregate gets the reason as a tree tag,
`VarkaAggregateRewrite.DECLINED: TreeNodeTag[VarkaDecline]`. Tags survive a node's copies. Formatted
`EXPLAIN` prints it as one more field of the aggregate, `Varka: left to Spark, <reason>`, by three
lines in `BaseAggregateExec.verboseStringWithOperatorId` (:46), printed only where the tag is set.
With Varka off no tag is set, so Spark's golden files stay. Row 824 runs Spark's suites with Varka
on: there an `EXPLAIN` golden file may show the line, and 824 decides how to compare it. Row 814's
probe reads the tag. `VarkaAggregateExec` prints its keys, its functions, each input's
`VarkaFusionReport` line, and the filter's lines.

### 3.8 A complete aggregate, split again

For an aggregate whose functions are all `Complete`, the rewrite gives, in one stage:

```scala
val partial = VarkaAggregateExec(
  agg.groupingExpressions,
  agg.aggregateExpressions.map(_.copy(mode = Partial)),
  agg.groupingExpressions.map(_.toAttribute) ++
    agg.aggregateExpressions.flatMap(_.aggregateFunction.inputAggBufferAttributes),
  ..., completeOrigin = true, child)
agg.copy(
  groupingExpressions = agg.groupingExpressions.map(_.toAttribute),
  aggregateExpressions = agg.aggregateExpressions.map(_.copy(mode = Final, filter = None)),
  initialInputBufferOffset = agg.groupingExpressions.length,
  child = partial)
```

`requiredChildDistributionExpressions`, `aggregateAttributes` and `resultExpressions` stay. This is
what `AggUtils.planAggregateWithoutDistinct` builds, less the exchange: `filter = None` is its rule
for a final aggregate, and `BaseAggregateExec.inputAttributes` binds the buffers from the end of the
child's output. Each partition gives one partial row a group, and the final aggregate merges it into
an empty buffer.

**Is a merge into an empty buffer the identity?** For `count`, `sum`, `min`, `max`, `bit_*` and
averages it gives the partial's own bits: `0 + n`, `coalesce(null, s)`, and for a `DOUBLE` sum
`0.0 + s`, where `s` is never `-0.0` since it began at `0.0`. The exceptions, for the rows that add
the functions:

1. **An ungrouped decimal sum past 38 digits under ANSI.** Spark's complete aggregate still holds
   the value, and `checkOverflowInSum` raises from `toPrecision`; a final one reads a null and
   raises `overflowInSumOfDecimalError`: another error for the same query
   (`DecimalExpressionUtils.java:41-52`). So with `completeOrigin`, form `HELD` and ANSI, the node
   itself calls `checkOverflowInSum` on such a value before it writes the row. Row 817 builds it.
2. **An ungrouped decimal average whose sum passes 38 digits.** Held whole, Spark divides it and may
   give an answer; written as a partial row it is null. No later step can repair that, so with
   `completeOrigin` and `HELD` an average whose sum type is capped (`p + 10 > 38`) declines. Row 817
   builds it. No target query has one.
3. **`stddev*` and `var*`:** the merge recomputes `avg` and may change its last bit, which their
   answers do not read (`n` and `m2` alone). Row 822 confirms it with a test.

### 3.9 One batch, counted once

`EJ/VarkaAggregateEvaluator.java extends VarkaEvaluatorBase`. It owns the two existing evaluators as
children, each with its own allocator and task listener as today, and never calls *their*
`serveBatch`. Its own `serveBatch` wraps the whole batch, so a batch is one kernel batch or one
fallback in the metrics.

- `fusedPlan()` is empty. `canRun` asks each child that exists, and checks the bare columns itself:
  an `ArrowColumnVector` whose vector has the batch's row count and, where the values are read,
  passes the test of `isArrowBacked` (:973), whose body for one column becomes a protected static.
  `kernelReady` asks every child, as `VarkaKernelEvaluator.kernelReady` (:278) does with its parts.
  `emissionFailed` is any child's. `kernelIdentity` already copes with no plan; `identityEntries`
  renders the functions. An error record built for this evaluator then has no shape hash and no
  families, which `errorContext` allows.
- `recordRefusedBatch` (`EJ/VarkaEvaluatorBase.java:940`) tests `plan() != null`. It becomes
  `servesKernels()`, protected, `plan() != null` by default and `true` here.
- A decline or failure in a child is thrown again with the child's identity, as
  `VarkaKernelPart.blamed` (:116) does; that method becomes a static of the base class.
- The kernel path releases the arguments' batch in a `finally`, after the commits; a release that
  fails after a commit is a commit error (3.1).
- **The fallback** (`VarkaAggregateFallback`): `inputRows(input)`; the whole condition by
  `VarkaFallbackPredicate`, given unbound with the child's output and the node's `fallbackSharing`,
  as in `VarkaFilterCountExec`'s evaluator; the
  absorbed projection, if any; then `groups.group(keys)`, the view set to that group, and Spark's
  update projection over `JoinedRow(view, row)`. Built on first use, since most tasks never need it.
  An error it raises is Spark's own and fails the task.
- **Four test hooks**, statics of `VarkaAggregateEvaluator` that a suite sets and resets as it does
  `VarkaColumnarToRowExec.setFailKernelForTesting`. `setFallbackForTesting(IntPredicate byBatch)`:
  chosen batches take the fallback after `prepare`, the latest point a decline can come.
  `setUpdateWrapperForTesting(UnaryOperator<VarkaAggregateUpdate>)` wraps each update as it is made:
  `VarkaAggregateFunction` is sealed and `VarkaAggregateUpdate` is not, so this is how a test plants
  a refusal or a throw. `setUpdateJoinerForTesting(UnaryOperator<List<VarkaAggregateUpdate>>)` is
  applied to the list of `updatesOf`, so that a test can join two. `setRowsBeforeForTesting(long)`
  presets `rowsBefore`, for the guards of rows
  816 and 817.

`VarkaAggregateIterator` drains its input, then gives one row a group:
`UnsafeProjection(grouping attributes ++ buffer attributes)` over `JoinedRow(groups.key(g), view)`.

Metrics: `VarkaExecMetrics.nodeMetrics` as the count node has, `numAggregatedRows` (live rows, both
paths) and `numGroups`.

### 3.10 What is deliberately unchanged

The emitter, the IR and `emitted_bytes.json`; `VarkaFilterColumnarToRowExec` and every projection
node; Spark's `HashAggregateExec`. `DISTINCT`, streaming and sort aggregates stay Spark's. Op
counts: no kernel changes, so none is registered.

**Two readings of the milestone plan**, recorded because its words can be read otherwise. Section
2.5 says the arguments run "in the same kernel where they fit one": here the arguments share a
kernel among themselves and the filter keeps its own. Section 4 says this row "adds nodes" and so
waits for milestone 9's row 807: it adds no IR node, so 807 is only a check of file names.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaAggregateFunction.java`, `VarkaCountFunction.java` | 3.2 | A1 |
| `EJ/VarkaAggregateUpdate.java` | 3.2 | A1 |
| `EJ/VarkaAggregateBatch.java`, `VarkaLive.java`, `VarkaFoldOrder.java` | 3.2 | A1 |
| `EJ/VarkaAggregateBuffers.java`, `VarkaBufferField.java`, `VarkaBufferRow.java` | 3.3 | A1 |
| `EJ/VarkaAggregateMemory.java`, `VarkaArrowAggregateMemory.java` | 3.3 | A1 |
| `EJ/VarkaAggregateGroups.java`, `VarkaSingleGroup.java`, `VarkaBufferForm.java` | 3.4 | A1 |
| `EJ/VarkaAggregatePlan.java`, `VarkaAggregatePlanner.java` | 3.5, 3.6 | A2 |
| `EJ/VarkaKeyField.java` | 3.5 | A2 |
| `EJ/VarkaAggregateEvaluator.java`, `VarkaAggregateFallback.java` | 3.9 | A2 |
| `EJ/VarkaAggregateCommitError.java`, `VarkaAggregateIterator.java` | 3.1, 3.9 | A2 |
| `ES/VarkaAggregateExec.scala`, `VarkaAggregateRewrite.scala` | 3.7 | A3 |
| `ES/VarkaColumnarRule.scala`, `SQLConf.scala` | the arm, the switch | A3 |
| `EJ/VarkaEvaluatorBase.java` | the hooks of 3.9 | A2 |
| `J/benchmark/VarkaCountBenchmark.java`, `J` as in `VARKA-813.md` | the arm, two sections | C |
| `ES/aggregate/BaseAggregateExec.scala` | the reason | D |
| `ES/VarkaFilterCountExec.scala` | deleted | D |

**Hand-kept lists.** `isVarkaNode` in `ST/VarkaSharedSessions.scala:434` and in
`VarkaSqlBenchmarkBase.java:484`, and the lists in `VarkaFilterBenchmark.java:141` and
`VarkaInExpressionBenchmark.java:111`; `sql/varka/MAP.md` (:146, :250); the options table of
`docs/sql-varka.md` (:2938); row 814's `isVarkaAggregate`; `sql/varka/ci/suite-times.tsv`.

## 5. Tests, and what each is for

**The oracle of the whole milestone**, `ST/VarkaAggregateOracle.scala` (part A3). It takes a query,
finds the `VarkaAggregateExec`, runs it on each partition, and runs Spark's own `HashAggregateExec`
in `Partial` mode, built from the same expressions over the same child's rows. It compares the
**partial rows** as bytes: with no keys row by row, with keys after sorting by key. The reference
runs under `WholeStageCodegenExec` where the node's form is `HELD`, and by `doExecute` where it is
`WRITTEN`, and the oracle runs every query in both settings of `spark.sql.codegen.wholeStage`. A
final answer can hide a wrong buffer; this cannot. It fails if the plan has no Varka aggregate.

*Part A1, `EJ` test tree, no session:*

- **`VarkaAggregateBuffersSuite`**: every type set and read through the view, null and not, over 1,
  63 and 1,000 groups; values survive `reserve`; a refused `reserve` leaves the values. A decimal
  past its precision is null in `WRITTEN` and kept in `HELD`: fails if the view ignores the flag.
- **`VarkaCountFunctionSuite`**: count over all, none, a random half, 1, 63, 64, 65 rows; `prepare`
  leaves the buffer's bytes as they were: fails if it writes early.

*Part A2, `VarkaAggregateEvaluatorSuite` in the `EJ` test tree*, over Arrow batches made by hand, as
the suites of the filter evaluator do: the evaluator's buffers equal a plain loop's, with and
without a filter; the planted refusal and the throwing commit below; each batch counted once. **`two
counts under one update`**: joined by the hook of 3.9, they give the buffers of two apart. If the
second member refuses, neither buffer changes and the fallback adds the batch once. The joined
update is the test's own, so this checks the evaluator alone: it fails if a commit comes before the
last `prepare`.

*Part A3, `ST/VarkaAggregateExecSuite.scala` and `VarkaAggregateQuerySuite.scala`:*

- **`count(*) with and without a filter equals Spark's partial rows`**, 1 and 4 partitions, empty
  partitions, an empty table, ANSI on and off.
- **`a random fallback inside a partition changes no answer`**: 200 seeds of the hook over 20 small
  batches. The case that fails without 3.1's rule: two counts, the second wrapped
  so that its `prepare` refuses every third batch after the first said yes.
- **`a decline, a kernel failure and a warm-up batch are each counted once`**, with the hooks
  `VarkaFilterCountExecSuite.scala:91-116` uses.
- **`what does not match stays Spark's, with its reason`**: the queries of `UNMATCHED` in
  `ST/VarkaFusedCountSuite.scala` that no part admits yet; a residual filter; `DISTINCT`; streaming.
- **`a commit that throws fails the task`**, by the same wrapper: the first count commits and the
  second's `commit` throws, once each a `RuntimeException`, an `AssertionError` and a
  `VarkaBatchDeclined`. The task fails with `VarkaAggregateCommitError`, the fallback has not run,
  and the fallback counters are 0. Fails without the override of `isCatchable`. A throw from
  `prepare` still falls back and counts the batch once.

*Part B:*

- **`count(x) over every type`**: each census type, `STRING`, `BINARY`, `ARRAY`, `STRUCT` and `MAP`.
- **`two columns without nulls take the selection itself`**: one `VarkaLive` object; a null in one
  of them, or a clause, and it has its own.
- **`FILTER is a mask of its own`**: two counts, two clauses, one filter; clauses that are null.
- **`one bad row that the filter rejects declines no batch`**: `count(a div b) .. WHERE b <> 0`,
  ANSI on, with zeros in `b`: 0 fallbacks. Fails without the `If` of 3.6.
- **`one bad row that is selected raises Spark's error`**, the same query without the filter.
- **`many arguments run in several kernels`**: enough wide arguments that `partialPlan()` has parts.

*Part C:*

- **`a complete aggregate is split and answers alike`**: one partition; grouping through an exchange
  on the key stays Spark's until 818; `HAVING`, expressions over the count, AQE on and off, the
  merge rule on and off. It asserts one stage and no exchange between the two.
- **`the final half is what AggUtils plans`**: the split plan of a query equals, field by field, the
  plan of the same query with `COMBINE_ADJACENT_AGGREGATION_ENABLED` off, less the ids.

*Part D:* `VarkaFusedCountSuite` and `VarkaFilterCountExecSuite` run against the new node, with each
test kept: only the class they look for, and the two that assert `Complete` mode on the node, which
now assert the split. `EXPLAIN` tests for the node and for a declined aggregate.

Both vector widths, by the suites' forced species where a kernel runs.

## 6. The measurement

`VarkaCountBenchmark` gets a fourth arm in part C, `varka (SIMD), aggregate node`, beside the fused
count, so that one run on one machine compares them. Its three sections are the committed count
times: 60 ms, 14 ms and 11 ms. Its tables have one partition, so no part before C can run there. Two
more sections join in the same part: `count(x)` with a filter, and `count(*) FILTER (WHERE ..)`
alone. Dispatch as in `VARKA-813.md` 6, both widths.

**The rule for retiring the old node (part D).** In one run on the EPYC 7763, by the best times, the
new arm is at most 1.05 times the fused count in each of the three sections, or within 1 ms. If one
is not, run `dev/varka_bench_pair.sh sql/core VarkaCountBenchmark`. If the pair run confirms a loss,
the cause is found and fixed before part D; the old node is not deleted while it is faster.

### 6.1 Predictions, registered before the run

1. The new node equals the fused count within 5% in all three sections: it runs the same mask kernel
   and the same `countSet`, and adds a few calls a batch.
2. `count(*)` with no filter costs almost nothing a row, since a batch's row count answers it.
3. The 128-bit file has the same order of the arms.

## 7. Risks

1. **The contract is wrong for grouping.** It was checked on paper against 2.6's array index, hash
   table, pass-through and spill, and not in code. Row 818's plan is written after part B merges,
   and may change `VarkaAggregateGroups`, which has one implementation then.
2. **Three allocators a task** (the node's and two children's). Each closes with its own listener,
   as today's nodes do; the leak check of the Arrow allocator is on in every suite.
3. **The absorbed projection changes which rows raise.** 3.7's decline covers it, and the test with
   one bad row.
4. **A fork's change to `BaseAggregateExec.scala`** conflicts at an upstream sync. It is three
   lines.
5. **Milestone 9's row 680** (the never-slower gate) does not time an aggregate. Until row 824 adds
   the shapes, 6's rule is the only guard.

## 8. Sequencing

Six pull requests in a line; none runs beside another. The row waits for the owner's target, which
follows row 813. **What 813 can change here:** nothing in parts A1 to B. A target that no aggregate
below the shuffle can reach, or a split in which the updates are a small part of the time, goes to
the owner before A1, since it questions the milestone and not this design; 814 is wanted first but
does not block. **What a builder re-checks first**, in each part: row 807 may have moved node
records (`ls CG/varka/Varka*Nodes.java`), which matters only for an import of `BoolOutput`; and the
line numbers of 3.7 and 3.9, by `git grep` of the names.

Counted lines include tests. Every new Varka class is Java but for the node, the rewrite and the
ScalaTest suites. Commands: `build/sbt 'sql/testOnly *VarkaAggregate*'`, then
`'sql/testOnly *VarkaFusedCountSuite *VarkaFilterCountExecSuite'`.

Each part starts with the same three premises, and stops with a word to the lead if one fails:
`grep -n "abstract class VarkaEvaluatorBase" EJ/VarkaEvaluatorBase.java`; `git grep -n
"isCompleteCountStar" -- ES` finds the arms of the old node (until part D); the part before it is on
`master`.

### 8.1 Part A1: the contract and the buffers

**Title:** `[VARKA-815] Hold aggregate buffers that kernels and rows both write`
**Branch:** `varka-815a1-aggregate-buffers` from `master`
**Size:** about 750 lines. **Waits for:** the owner's target from row 813.

Write the types of 3.2 to 3.4 with `VarkaCountFunction` and the two suites. Nothing calls them yet.
`BaseGenericInternalRow` leaves few methods abstract: `genericGet`, `numFields`, `setNullAt`,
`update`, `copy`. Implement the typed setters too, since the generated projections call them.

### 8.2 Part A2: the evaluator

**Title:** `[VARKA-815] Fold a batch into aggregate buffers, or fall back into them`
**Branch:** `varka-815a2-aggregate-evaluator` from `master` after 815a1 merged
**Size:** about 690 lines.

1. The planner with `count(*)` alone, and `VarkaAggregatePlan`.
2. The hooks of `VarkaEvaluatorBase` (3.9), then the evaluator with the filter child alone, its
   `isCatchable` and the wrapping of 3.1.
3. The fallback and the iterator, then the four test hooks and the suite.

### 8.3 Part A3: the node

**Title:** `[VARKA-815] Run an ungrouped count(*) in the partial aggregate node`
**Branch:** `varka-815a3-aggregate-node` from `master` after 815a2 merged
**Size:** about 750 lines.

1. The switch, off; run the config audit suite.
2. The node, then the rewrite for `Partial` mode and the rule's arm.
3. The oracle and the two suites.

### 8.4 Part B: arguments and clauses

**Title:** `[VARKA-815] Count arguments and FILTER clauses in the aggregate node`
**Branch:** `varka-815b-aggregate-arguments` from `master` after 815a3 merged
**Size:** about 720 lines.

The arguments child, `VarkaLive` with four bitmaps, `count(x)`, `FILTER`, step 3 of 3.6, and the
cases of `inputOf` with a projection.

### 8.5 Part C: the complete aggregate

**Title:** `[VARKA-815] Split a complete aggregate so that Varka runs its half`
**Branch:** `varka-815c-complete-split` from `master` after 815b merged
**Size:** about 550 lines.

3.8 and its tests; then the benchmark's fourth arm and its two sections, and a run at both widths.
This is the run that 6's rule reads.

### 8.6 Part D: the reasons, and the old node goes

**Title:** `[VARKA-815] Retire the fused count node for the aggregate node`
**Branch:** `varka-815d-retire-count` from `master` after 815c merged
**Size:** about 600 lines, most of them deletions. **Waits for:** 6's rule met.

1. The tree tag, the line in `BaseAggregateExec` and the node's `EXPLAIN`, with their tests.
2. Default the switch to true.
3. Delete `VarkaFilterCountExec.scala`, the two arms and three helpers of the rule (:181-201,
   :385-433), and `spark.sql.codegen.varka.fusedCount.enabled`, which is internal and in no release.
4. Move the tests; update the benchmarks' node lists and arms, `MAP.md`, `docs/sql-varka.md` (:2815
   and the options table) and `skills/emitter-and-ir.md` (:1146).
5. In row 814's `VarkaAggregateCensusSuite`: `declineOf(plan)` reads the tag
   `VarkaAggregateRewrite.DECLINED` in place of its constant; `isVarkaAggregate` accepts
   `VarkaAggregateExec` in place of the deleted node; the test of a cell that always falls back uses
   the new node.
6. Regenerate row 814's probe: ungrouped `count(*)` and `count(x)` turn `fused`, and each declined
   cell shows its reason. Run the config audit suite, since a config goes.

## 9. Outcome

Not started.
