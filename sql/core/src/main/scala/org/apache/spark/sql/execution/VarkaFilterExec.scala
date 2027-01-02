/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark.sql.execution

import java.lang.foreign.ValueLayout

import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

import org.apache.spark.{PartitionEvaluator, PartitionEvaluatorFactory, SparkException}
import org.apache.spark.internal.Logging
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{And, Attribute, BasePredicate, Expression, ExprId, IsNotNull, LeafExpression, Literal, NamedExpression, PredicateHelper, SortOrder, UnsafeProjection}
import org.apache.spark.sql.catalyst.expressions.codegen.{CodegenFallback, VarkaConjunctOrder, VarkaExpressionCompiler}
import org.apache.spark.sql.catalyst.plans.physical.Partitioning
import org.apache.spark.sql.catalyst.types.DataTypeUtils
import org.apache.spark.sql.execution.metric.SQLMetric
import org.apache.spark.sql.execution.vectorized.{OffHeapColumnVector, OnHeapColumnVector, WritableColumnVector}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.StructType
import org.apache.spark.sql.vectorized.ColumnarBatch
import org.apache.spark.util.ArrayImplicits._

/**
 * What the two Varka filter nodes share: the `FilterExec`-compatible output contract
 * and the ordering guarantee. The nullability tightening is copied from `FilterExec` rule for
 * rule - a column an `IS NOT NULL` conjunct guards reads as non-nullable downstream - because
 * the rewrite must not change what the planner believes about the columns.
 *
 * The node's `condition` holds only the conjuncts the mask kernel serves:
 * [[VarkaColumnarRule]] splits a mixed predicate and keeps the residual conjuncts in a row
 * `FilterExec` above, so within a Varka filter node the predicate is fully fused by
 * construction (and the evaluator falls back per batch if that ever fails to hold).
 *
 * A batch the kernel cannot serve is filtered row by row, and when the rule split residual
 * conjuncts off, with `wholeCondition` - the filter's whole condition in Spark's order - rather
 * than `condition`: Spark stops at the first false conjunct, so a fused conjunct that can raise
 * under ANSI - `make_date(2021, i, 1) < d` after `s = 'x'` - must not run on a row an earlier
 * residual conjunct rejects. The residual `FilterExec` above then passes every row it gets.
 *
 * The rule passes `wholeCondition` too where nothing is residual but the filter's condition is
 * not the left fold of its conjuncts, as in `a AND (b AND c)` (VARKA-608). Spark's uncompiled
 * predicate, with subexpression elimination on, keeps an `AND` of that tree which is itself a
 * common subexpression as one conjunct, and where a common subexpression is evaluated follows
 * from the conjuncts; the fold `(a AND b) AND c` has no such `AND`. The fallback evaluates the
 * tree Spark evaluates.
 */
private[sql] trait VarkaFilterExecBase extends UnaryExecNode with PredicateHelper {

  def condition: Expression

  /**
   * The filter's own condition wherever the per-row fallback needs it rather than `condition`:
   * when the rule split residual conjuncts off it, or when it is not its conjuncts' left fold.
   */
  def wholeCondition: Option[Expression]

  /**
   * The session's emit settings, bound when the rule built the node (a constructor field, so
   * Spark's copies keep it): the planning-time classification and the tasks both use these, never
   * the conf as it stands when the plan runs, so the two cannot split the condition differently.
   */
  def sessionEmit: VarkaSessionEmit

  /**
   * What the per-row fallback evaluates: the filter's own condition where the rule passed it,
   * and the fused conjuncts' fold otherwise, in the order Spark's own `FilterExec` would
   * evaluate them here (VARKA-380). The generated predicate evaluates an `AND` tree as written,
   * which is Spark's order when the filter is not whole-stage compiled; when it is, codegen moves
   * the `IsNotNull` tests, and an `isnotnull(d)` written first would drop a row before a conjunct
   * that raises on it in Spark. Whether Spark compiles the filter is
   * `CollapseCodegenStages.supportCodegen`'s test, asked of this node: codegen on, no expression
   * that falls back, and no more columns than `spark.sql.codegen.maxFields`. A compiled filter goes
   * on past a NULL conjunct, as the `AND` tree does, unless
   * `spark.sql.legacy.filterShortCircuitOnNullConjunct` makes it drop the row there (SPARK-60315);
   * the setting is read as `FilterExec` reads it, from the session's conf when the plan executes,
   * and has no effect on a filter Spark does not compile.
   *
   * A compiled filter that eliminates common subexpressions evaluates one early only where a
   * conjunct always evaluates it, also in a condition of one conjunct (SPARK-60774).
   * `GeneratePredicate` does so for a condition that is an AND, and evaluates every common
   * subexpression of any other condition first. So a single conjunct is ANDed with TRUE here:
   * `year(d) > 2020 OR year(d) < 1990 OR make_date(2021, m, 1) > d OR make_date(2021, m, 1) < d0`
   * must not evaluate `make_date` on a row that `year(d) > 2020` keeps.
   */
  private[sql] def fallbackCondition: Expression = {
    val whole = wholeCondition.getOrElse(condition)
    if (compiledBySpark) {
      VarkaConjunctOrder.inCodegenOrder(
          whole, child.output, conf.legacyFilterShortCircuitOnNullConjunct) match {
        case single if !single.isInstanceOf[And] && fallbackEliminatesSubexpressions =>
          And(single, Literal.TrueLiteral)
        case ordered => ordered
      }
    } else {
      whole
    }
  }

  // Whether Spark would compile this filter, the test `fallbackCondition`'s comment describes.
  private[sql] def compiledBySpark: Boolean = {
    val fallsBack = wholeCondition.getOrElse(condition).exists {
      case _: LeafExpression => false
      case _: CodegenFallback => true
      case _ => false
    }
    conf.wholeStageEnabled && !fallsBack &&
      !WholeStageCodegenExec.isTooManyFields(conf, child.schema)
  }

  /**
   * Whether the per-row fallback eliminates common subexpressions, as Spark's filter would here
   * (VARKA-541). Where Spark does not compile the filter, its predicate is `Predicate.create`'s,
   * which follows `subexpressionElimination.enabled`. Where it does, the whole-stage code
   * eliminates them only on `FilterExec.eliminatesSubexpressions`, asked of a `FilterExec` of the
   * whole condition over this node's child, so that the split into `IsNotNull` checks and the
   * other conjuncts, and the test over the latter, are Spark's own. Without elimination a
   * conjunct short-circuits inside itself: `s = 'x' OR arr[5] > 0` never reads `arr[5]` on a row
   * whose `s` is 'x', even where a later conjunct shares `arr[5]`.
   */
  private[sql] def fallbackEliminatesSubexpressions: Boolean =
    if (compiledBySpark) {
      FilterExec(wholeCondition.getOrElse(condition), child).eliminatesSubexpressions
    } else {
      conf.subexpressionEliminationEnabled
    }

  /** Which common subexpressions the per-row fallback eliminates: those Spark's filter does. */
  private[sql] def fallbackSharing: VarkaFallbackPredicate.Sharing =
    if (!fallbackEliminatesSubexpressions) {
      VarkaFallbackPredicate.Sharing.NONE
    } else if (compiledBySpark) {
      VarkaFallbackPredicate.Sharing.FILTER_EXEC
    } else {
      VarkaFallbackPredicate.Sharing.PREDICATE
    }

  // The settings are an implementation detail of the node, not an argument a plan reader needs.
  override protected def stringArgs: Iterator[Any] =
    super.stringArgs.filterNot(_.isInstanceOf[VarkaSessionEmit])

  // Split out all the IsNotNulls from condition, exactly as FilterExec does.
  private lazy val notNullPreds = splitConjunctivePredicates(condition).filter {
    case IsNotNull(a) => isNullIntolerant(a) && a.references.subsetOf(child.outputSet)
    case _ => false
  }

  // The columns that will be filtered out by `IsNotNull` could be considered as not nullable.
  private lazy val notNullAttributes = notNullPreds.flatMap(_.references).distinct.map(_.exprId)

  override def output: Seq[Attribute] = outputWithNullability(child.output, notNullAttributes)

  // A filter neither reorders, renames nor repartitions: ordering AND partitioning forward
  // verbatim, exactly as FilterExec and ColumnarToRowExec forward them. (Neither is a
  // default: SparkPlan falls back to UnknownPartitioning - the task-21 review's second pass
  // corrected a comment here that claimed a pass-through default - and losing the child's
  // partitioning would reintroduce shuffles above a cached filtered relation.)
  override def outputOrdering: Seq[SortOrder] = child.outputOrdering

  override def outputPartitioning: Partitioning = child.outputPartitioning

  // One driver-side compilation serves every EXPLAIN render (task-21 review, second pass:
  // parity with the projection nodes' memoized classification). Rendered from the whole
  // condition where the rule split one: `condition` holds only the fused conjuncts, so it would
  // print every line as fused and the reason each residual conjunct was declined nowhere in the
  // plan (VARKA-313).
  @transient private[sql] lazy val fusionLines =
    VarkaFusionReport.predicateLines(wholeCondition.getOrElse(condition), child.output,
      VarkaColumnarToRowExec.emitOptions(sessionEmit), sessionEmit.admission)

  // The predicate the tasks compile (`VarkaFilterEvaluator.predicate`), compiled once on the
  // driver as they compile it, for the Spark differential's overflow pin
  // (`VarkaSparkDifferential.pinnedOptions`, which is why it is visible to `sql`): the kernel the
  // plan holds, rather than a compile of its own that could drift from the node's.
  @transient private[sql] lazy val classification =
    VarkaExpressionCompiler.compilePredicate(condition, child.output,
      VarkaColumnarToRowExec.emitOptions(sessionEmit), sessionEmit.admission)

  // The output's line of formatted EXPLAIN, for a node that says which columns it leaves out.
  protected def outputLine: Option[String] = None

  // The question for a filter is "why didn't my predicate fuse?", answered per conjunct.
  // The condition renders as FilterExec renders its own - a plain line, because
  // ExplainUtils.generateFieldString does not accept a bare expression (formatted EXPLAIN of
  // a Varka filter node would throw on exactly that).
  override def verboseStringWithOperatorId(): String = {
    val columns = ExplainUtils.generateFieldString("Input", child.output) +: outputLine.toSeq
    s"""
       |$formattedNodeName
       |${columns.mkString("\n")}
       |Condition : $condition
       |${ExplainUtils.generateFieldString("Varka", fusionLines)}
       |""".stripMargin
  }
}

/**
 * The Varka filter with columnar output: per batch it runs the mask kernel - one
 * fused loop whose single output is the predicate's selection bitmap - and compacts the
 * selected rows into a fresh dense batch. That compaction is the v1 selected-batch contract
 * (milestone open question 2): what leaves this node is an ordinary `ColumnarBatch`, so every
 * consumer's invariants hold - a Varka projection stacks directly on top, and a row consumer
 * gets its transition fused into [[VarkaFilterColumnarToRowExec]], which skips the compaction
 * entirely by consuming the bitmap at the row boundary.
 *
 * Batch ownership follows [[VarkaProjectExec]]'s convention, with one difference the class doc
 * of the compaction records: a compacting filter owns every output column it actually
 * compacts, because a forwarded vector cannot be shortened. The exception is the one case
 * where nothing needs shortening - every row selected - where the child's columns are forwarded
 * untouched and the batch owns nothing.
 *
 * `required` holds the columns of the child that the projection above reads, where it does not
 * read all of them: of `SELECT i + 1 FROM t WHERE k > 5` that is `i`, and `k` is read by the
 * predicate alone. They are then this node's whole [[output]], in the child's order, whether a
 * batch is compacted, forwarded or filtered row by row, so an operator above that asked for
 * another column would fail to bind it. The predicate reads the child's batch and so is not
 * limited to them.
 *
 * A batch the kernel cannot serve falls back to the per-row predicate into a fresh writable
 * batch, mirroring [[VarkaProjectExec]]'s fallback. Where the predicate raises on a row of that
 * batch, the rows that passed before it leave as a shorter batch and the error is raised when the
 * next batch is asked for (VARKA-387): Spark runs a row through the filter and the operators above
 * it before reading the next row, so a projection above raises its own error on an earlier row
 * first, and a `LIMIT` that is satisfied by the earlier rows never meets the error at all.
 */
case class VarkaFilterExec(
    condition: Expression,
    child: SparkPlan,
    wholeCondition: Option[Expression] = None,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.of(SQLConf.get),
    required: Option[Seq[Attribute]] = None)
    extends VarkaFilterExecBase
    with SafeForKWayMerge {

  @transient private lazy val requiredIds: Option[Set[ExprId]] =
    required.map(_.map(_.exprId).toSet)

  private def gives(column: Attribute): Boolean =
    requiredIds.forall(_.contains(column.exprId))

  // Chosen from the filter's columns by id, not taken from `required`: they have the nullability
  // that the condition's `IS NOT NULL` conjuncts give them. The ordering and partitioning stay
  // the child's also where they name a column that is not given: they still hold of the rows, and
  // the projection above maps them to its own columns.
  override def output: Seq[Attribute] = super.output.filter(gives)

  override protected def outputLine: Option[String] =
    required.map(_ => ExplainUtils.generateFieldString("Output", output))

  override def supportsColumnar: Boolean = true

  /**
   * This filter for a projection of `projectList` directly above it: it gives only the columns
   * the list reads. Where the list reads all of them it is this node, and so it is where the
   * list reads none, so that a batch always has a column.
   */
  private[sql] def narrowedTo(projectList: Seq[NamedExpression]): VarkaFilterExec = {
    val read = projectList.flatMap(_.references).map(_.exprId).toSet
    val kept = child.output.filter(column => read.contains(column.exprId))
    if (kept.isEmpty || kept.size == child.output.size) {
      this
    } else {
      val narrowed = copy(required = Some(kept))
      // A copy has no tags, and the link to the logical plan is one.
      narrowed.copyTagsFrom(this)
      narrowed
    }
  }

  /** The node that hands a row consumer the rows and the columns this one gives in batches. */
  private[sql] def toRowNode: VarkaFilterColumnarToRowExec =
    VarkaFilterColumnarToRowExec(condition, child, required.map(_ => output), wholeCondition,
      sessionEmit)

  override protected def withNewChildInternal(newChild: SparkPlan): VarkaFilterExec = {
    copy(child = newChild)
  }

  // The shared node vocabulary; no residual-entry metric - a filter's residual is a visible
  // row FilterExec above it - and numOutputRows counts selected rows.
  override lazy val metrics: Map[String, SQLMetric] =
    VarkaExecMetrics.nodeMetrics(sparkContext, true).asScala.toMap

  // `supportsRowBased` is false because this node is columnar, so the transition rule never
  // asks it for rows: it inserts a to-row transition above instead, which the columnar rule
  // then fuses into `VarkaFilterColumnarToRowExec`.
  override protected def doExecute(): RDD[InternalRow] = {
    throw SparkException.internalError(s"$nodeName does not produce rows")
  }

  override protected def doExecuteColumnar(): RDD[ColumnarBatch] = {
    val evaluatorFactory = new VarkaFilterEvaluatorFactory(
      condition,
      child.output,
      conf.offHeapColumnVectorEnabled,
      conf.varkaClassDumpDirectory,
      longMetric("numOutputRows"),
      longMetric("numInputBatches"),
      VarkaExecMetrics.fromNode(metrics.getOrElse(_, null)),
      sessionEmit = sessionEmit,
      warmupEnabled = conf.varkaWarmupEnabled,
      wholeCondition = Some(fallbackCondition),
      readsArrowCache = VarkaColumnarRule.readsArrowCache(child),
      fallbackSharing = fallbackSharing,
      keptOrdinals = Some(child.output.zipWithIndex.collect { case (a, i) if gives(a) => i }))
    if (conf.usePartitionEvaluator) {
      child.executeColumnar().mapPartitionsWithEvaluator(evaluatorFactory)
    } else {
      child.executeColumnar().mapPartitionsWithIndexInternal { (index, batches) =>
        val evaluator = evaluatorFactory.createEvaluator()
        evaluator.eval(index, batches)
      }
    }
  }
}

/**
 * `keptOrdinals` are the ordinals in `childOutput` of the columns the output batches have, in
 * their order; without it they have every column.
 */
private[sql] class VarkaFilterEvaluatorFactory(
    condition: Expression,
    childOutput: Seq[Attribute],
    offHeapColumnVectorEnabled: Boolean,
    classDumpDirectory: Option[String],
    numOutputRows: SQLMetric,
    numInputBatches: SQLMetric,
    varkaMetrics: VarkaExecMetrics,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.DEFAULTS,
    warmupEnabled: Boolean = false,
    wholeCondition: Option[Expression] = None,
    readsArrowCache: Boolean = false,
    fallbackSharing: VarkaFallbackPredicate.Sharing = VarkaFallbackPredicate.Sharing.ofSession(),
    keptOrdinals: Option[Seq[Int]] = None)
    extends PartitionEvaluatorFactory[ColumnarBatch, ColumnarBatch] with Logging {

  override def createEvaluator(): PartitionEvaluator[ColumnarBatch, ColumnarBatch] = {
    new PartitionFilterEvaluator
  }

  private class PartitionFilterEvaluator
      extends PartitionEvaluator[ColumnarBatch, ColumnarBatch] {

    private val kernels = new VarkaFilterEvaluator(
      condition, childOutput, offHeapColumnVectorEnabled, "Filter",
      classDumpDirectory, varkaMetrics, sessionEmit, warmupEnabled, readsArrowCache)

    // The per-row predicate and converter behind the fallback, eliminating common
    // subexpressions as the driver resolved (`fallbackSharing`). Lazy: a task the kernel serves
    // end to end never pays the Janino compile.
    private lazy val fallbackPredicate: BasePredicate = {
      val predicate = VarkaFallbackPredicate.create(
        wholeCondition.getOrElse(condition), childOutput, fallbackSharing)
      predicate.initialize(partitionIdx)
      predicate
    }
    // The output's columns: both paths below take them from here.
    private val kept: Array[Int] = keptOrdinals.getOrElse(childOutput.indices).toArray
    private val keptColumns: Seq[Attribute] = kept.toImmutableArraySeq.map(childOutput(_))
    private lazy val keptProjection = UnsafeProjection.create(keptColumns, childOutput)
    private val outputSchema: StructType = DataTypeUtils.fromAttributes(keptColumns)
    private lazy val converter = VarkaRowToColumn(outputSchema)
    private var partitionIdx: Int = 0

    // The predicate's error on a row of the batch just returned, held back while the rows before
    // it are consumed (see `fallback`), and raised by the iterator in place of any further batch.
    // Never cleared: a consumer that asks again gets the error again, never a row after it.
    private var pendingError: Throwable = null

    override def eval(
        partitionIndex: Int,
        inputs: Iterator[ColumnarBatch]*): Iterator[ColumnarBatch] = {
      assert(inputs.length == 1)
      partitionIdx = partitionIndex
      val batches = inputs.head
      new Iterator[ColumnarBatch] {
        // Same one-batch-at-a-time discipline as VarkaProjectExec: released before the next
        // input batch is requested. Two things depend on that ordering. The
        // selection buffer is task state, so the previous batch must be done before the mask
        // is overwritten - and an all-selected batch *forwards* the child's
        // vectors rather than copying them, so an output batch can alias input memory that a
        // buffer-reusing child recycles on its next(). Release-before-next is what makes both
        // sound; reordering it (prefetching input, holding two batches) is a use-after-free
        // on exactly the all-selected batches.
        private var current: ColumnarBatch = null

        override def hasNext: Boolean = {
          raisePending()
          val more = batches.hasNext
          if (!more) {
            releaseCurrent()
          }
          more
        }

        override def next(): ColumnarBatch = {
          raisePending()
          releaseCurrent()
          val input = batches.next()
          numInputBatches += 1
          current = filterBatch(input)
          numOutputRows += current.numRows()
          current
        }

        // Checked before the child is asked for anything, since the child may be exhausted while
        // an error is pending.
        private def raisePending(): Unit = {
          if (pendingError != null) {
            releaseCurrent()
            throw pendingError
          }
        }

        private def releaseCurrent(): Unit = {
          if (current != null) {
            kernels.release(current)
            current = null
          }
        }
      }
    }

    // The evaluator's serveBatch runs the shared per-batch dispatch and cause accounting
    // (task-21 review, both passes) and routes every degradation to the fallback.
    private def filterBatch(input: ColumnarBatch): ColumnarBatch = {
      kernels.serveBatch[ColumnarBatch](input,
        () => {
          val batch = kernels.filterCompact(input, kept)
          VarkaExecMetrics.inc(varkaMetrics.varkaBatches)
          batch
        },
        () => fallback(input))
    }

    /**
     * Filters the input batch row by row into a fresh writable batch - the same conversion
     * [[VarkaProjectExec]]'s fallback does, gated by the predicate. Tracked by the kernel
     * evaluator so one task-completion listener covers both kinds of output batch.
     *
     * When the predicate raises on a row and an earlier row passed, the loop stops there: the
     * batch is cut to the rows that passed, no later row is read, and the error waits in
     * `pendingError` for the iterator to raise once those rows are consumed. The operator above
     * then meets the rows before the error, as Spark's row-at-a-time pipeline would hand them to
     * it. With no earlier row passed, or for an error outside the predicate, the error is raised
     * at once.
     */
    private def fallback(input: ColumnarBatch): ColumnarBatch = {
      val capacity = math.max(input.numRows(), 1)
      // Nothing would free off-heap vectors made once the task has ended.
      val offHeap = offHeapColumnVectorEnabled && !kernels.taskEnded
      val vectors: Seq[WritableColumnVector] = if (offHeap) {
        OffHeapColumnVector.allocateColumns(capacity, outputSchema).toImmutableArraySeq
      } else {
        OnHeapColumnVector.allocateColumns(capacity, outputSchema).toImmutableArraySeq
      }
      val batch = new ColumnarBatch(vectors.toArray)
      try {
        val writable = vectors.toArray[WritableColumnVector]
        val rows = kernels.inputRows(input)
        var rowCount = 0
        var stopped = false
        while (!stopped && rows.hasNext) {
          val row = rows.next()
          val selected = try {
            fallbackPredicate.eval(row)
          } catch {
            case NonFatal(e) if rowCount > 0 =>
              pendingError = e
              stopped = true
              false
          }
          if (selected) {
            converter.convert(keptProjection(row), writable)
            rowCount += 1
          }
        }
        batch.setNumRows(rowCount)
      } catch {
        case e: Throwable =>
          // Attach a cleanup failure to the error being reported rather than replacing it:
          // ColumnarBatch.close loops its columns unguarded, so one throwing column would
          // otherwise strand the rest and lose the conversion error that actually matters.
          try {
            batch.close()
          } catch {
            case NonFatal(c) => e.addSuppressed(c)
          }
          throw e
      }
      kernels.track(batch)
    }
  }
}

/**
 * The Varka filter fused with its to-row transition: the plan a row consumer gets,
 * the way [[VarkaColumnarToRowExec]] is the row form of [[VarkaProjectExec]]. Per batch it
 * runs the mask kernel and then emits only the selected rows during the row conversion -
 * '''no compaction at all''': the selection bitmap is consumed at the row boundary, which is
 * the second half of the v1 selected-batch contract and the cheap path for the survey's
 * dominant `WHERE`-plus-aggregate shape.
 *
 * The node is not `CodegenSupport`; whole-stage codegen splits at this boundary, exactly as at
 * [[VarkaColumnarToRowExec]] - the read-back cost this path measures and accepts. And exactly as
 * there, the [[ColumnarToRowTransition]] tag carries the caveat that this transition is NOT
 * semantics-free: machinery that strips a topmost transition must convert this node to
 * [[VarkaFilterExec]] instead (the cache serializer does), or it silently drops the filter -
 * the wrong-cached-view bug this guards against.
 *
 * `narrowing` is the projection above this node, absorbed, when its consumer wants
 * fewer columns than the predicate reads. A filter forwards every column it was given, so
 * `SELECT d FROM t WHERE d < d2` leaves a `Project [d]` above this node - Spark's column
 * pruning cannot remove it, because with two columns below it is not redundant - and that
 * projection cost twice over: an operator boundary out of this node's row iterator, and a
 * row conversion over `d2` as well as `d`, whose result the projection immediately discarded.
 * Holding the list here pays neither: [[output]] is the projected schema, and the one
 * `UnsafeProjection` this node already built converts exactly the columns asked for.
 *
 * It is `None` whenever the shapes are equal - a one-column predicate's projection is
 * redundant and Spark removed it long before this rule ran - so every shape that fused before this
 * plans and runs exactly as it did.
 */
case class VarkaFilterColumnarToRowExec(
    condition: Expression,
    child: SparkPlan,
    narrowing: Option[Seq[NamedExpression]] = None,
    wholeCondition: Option[Expression] = None,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.of(SQLConf.get))
    extends VarkaFilterExecBase
    with VarkaFusedTransition
    with SafeForKWayMerge {

  // The projected schema when this node absorbed a projection, and the filter's own otherwise.
  override def output: Seq[Attribute] =
    narrowing.map(_.map(_.toAttribute)).getOrElse(super.output)

  /**
   * The columnar-out node computing what this one computes, which has to carry the absorbed
   * projection too: a sibling that dropped it would hand the cache a wider
   * schema than the plan promised, which is the same class of error as a dropped filter and is why
   * [[VarkaFusedTransition]] asks for "exactly what this transition
   * computes" rather than "the kernels this transition runs".
   */
  override def columnarSibling: SparkPlan = {
    val filter = VarkaFilterExec(condition, child, wholeCondition, sessionEmit)
    narrowing.map(list => VarkaProjectExec(list, filter.narrowedTo(list), sessionEmit))
      .getOrElse(filter)
  }

  override protected def withNewChildInternal(newChild: SparkPlan): VarkaFilterColumnarToRowExec = {
    copy(child = newChild)
  }

  // The shared node vocabulary; no residual-entry metric - a filter's residual is a visible
  // row FilterExec above it - and numOutputRows counts selected rows.
  override lazy val metrics: Map[String, SQLMetric] =
    VarkaExecMetrics.nodeMetrics(sparkContext, false).asScala.toMap

  override def doExecute(): RDD[InternalRow] = {
    val evaluatorFactory = new VarkaFilterToRowEvaluatorFactory(
      condition,
      child.output,
      narrowing,
      conf.varkaClassDumpDirectory,
      longMetric("numOutputRows"),
      longMetric("numInputBatches"),
      VarkaExecMetrics.fromNode(metrics.getOrElse(_, null)),
      sessionEmit = sessionEmit,
      warmupEnabled = conf.varkaWarmupEnabled,
      wholeCondition = Some(fallbackCondition),
      readsArrowCache = VarkaColumnarRule.readsArrowCache(child),
      fallbackSharing = fallbackSharing)
    if (conf.usePartitionEvaluator) {
      child.executeColumnar().mapPartitionsWithEvaluator(evaluatorFactory)
    } else {
      child.executeColumnar().mapPartitionsWithIndexInternal { (index, batches) =>
        val evaluator = evaluatorFactory.createEvaluator()
        evaluator.eval(index, batches)
      }
    }
  }
}

private[sql] class VarkaFilterToRowEvaluatorFactory(
    condition: Expression,
    childOutput: Seq[Attribute],
    narrowing: Option[Seq[NamedExpression]],
    classDumpDirectory: Option[String],
    numOutputRows: SQLMetric,
    numInputBatches: SQLMetric,
    varkaMetrics: VarkaExecMetrics,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.DEFAULTS,
    warmupEnabled: Boolean = false,
    wholeCondition: Option[Expression] = None,
    readsArrowCache: Boolean = false,
    fallbackSharing: VarkaFallbackPredicate.Sharing = VarkaFallbackPredicate.Sharing.ofSession())
    extends PartitionEvaluatorFactory[ColumnarBatch, InternalRow] with Logging {

  override def createEvaluator(): PartitionEvaluator[ColumnarBatch, InternalRow] = {
    new PartitionFilterToRowEvaluator
  }

  private class PartitionFilterToRowEvaluator
      extends PartitionEvaluator[ColumnarBatch, InternalRow] {

    // The filter evaluator never compacts here, so the off-heap flag is moot; passing false
    // keeps the constructor honest about what this node allocates (nothing but the bitmap).
    private val kernels = new VarkaFilterEvaluator(
      condition, childOutput, false, "FilterToRow", classDumpDirectory, varkaMetrics,
      sessionEmit, warmupEnabled, readsArrowCache)

    // The emitted rows hold their own bytes (an UnsafeProjection copy), so they outlive the
    // input batch exactly as VarkaColumnarToRowExec's rows do; the fallback predicate is the
    // per-row form of the whole condition (see VarkaFilterExecBase). Both lazy.
    // the absorbed projection's expressions where there is one, and the identity over
    // every child column otherwise - the same object either way, so the narrowed shape costs
    // nothing extra and the unnarrowed one is byte for byte what it was.
    private lazy val toUnsafe =
      UnsafeProjection.create(narrowing.getOrElse(childOutput), childOutput)
    private lazy val fallbackPredicate: BasePredicate = {
      val predicate = VarkaFallbackPredicate.create(
        wholeCondition.getOrElse(condition), childOutput, fallbackSharing)
      predicate.initialize(partitionIdx)
      predicate
    }
    private var partitionIdx: Int = 0

    override def eval(
        partitionIndex: Int,
        inputs: Iterator[ColumnarBatch]*): Iterator[InternalRow] = {
      assert(inputs.length == 1)
      partitionIdx = partitionIndex
      inputs.head.flatMap { input =>
        numInputBatches += 1
        process(input)
      }
    }

    // The evaluator's serveBatch runs the shared per-batch dispatch and cause accounting
    // (task-21 review, both passes) and routes every degradation to the fallback.
    private def process(input: ColumnarBatch): Iterator[InternalRow] = {
      kernels.serveBatch[Iterator[InternalRow]](input,
        () => {
          val selection = kernels.filterMask(input)
          VarkaExecMetrics.inc(varkaMetrics.varkaBatches)
          selectedRows(input, selection)
        },
        () => fallback(input))
    }

    /**
     * The selected rows of the batch, in order: one sequential pass over the batch's rows,
     * skipping every row whose selection bit is unset. The conversion to the caller's own
     * bytes happens before the iterator advances, because `rowIterator` reuses its row.
     * The bitmap is copied, since these rows are read outside `serveBatch` and the end of the task
     * can free the kernel's buffer meanwhile. Bit `r % 8` of byte `r / 8` is row `r`'s.
     */
    private def selectedRows(input: ColumnarBatch, selection: VarkaSelection)
        : Iterator[InternalRow] = {
      val rows = kernels.inputRows(input)
      val bits = selection.mask.toArray(ValueLayout.JAVA_BYTE)
      new Iterator[InternalRow] {
        private var index = -1
        private var pending: InternalRow = null
        advance()

        private def advance(): Unit = {
          pending = null
          while (pending == null && rows.hasNext) {
            val row = rows.next()
            index += 1
            if ((bits(index >>> 3) >>> (index & 7) & 1) != 0) {
              pending = row
            }
          }
        }

        override def hasNext: Boolean = pending != null

        override def next(): InternalRow = {
          if (pending == null) {
            throw new NoSuchElementException("next on an exhausted selection iterator")
          }
          val result = toUnsafe(pending)
          // Counted as emitted, not per batch (task-21 review, second pass): pre-charging
          // the batch's whole selected count overcounts under early termination and
          // double-counts when a later throw routes the batch to the fallback.
          numOutputRows += 1
          advance()
          result
        }
      }
    }

    private def fallback(input: ColumnarBatch): Iterator[InternalRow] = {
      kernels.inputRows(input).asScala.filter { row =>
        val selected = fallbackPredicate.eval(row)
        if (selected) numOutputRows += 1
        selected
      }.map(toUnsafe)
    }
  }
}
