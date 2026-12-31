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
import org.apache.spark.sql.catalyst.expressions.{And, Attribute, AttributeSeq, BasePredicate, BindReferences, EquivalentExpressions, Expression, ExprUtils, IsNotNull, LeafExpression, NamedExpression, PredicateHelper, SortOrder, UnsafeProjection}
import org.apache.spark.sql.catalyst.expressions.codegen.{CodegenFallback, ExpressionCanonicalizer, VarkaConjunctOrder, VarkaExpressionCompiler}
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
 * predicate keeps an `AND` of that tree which is itself a common subexpression as one conjunct,
 * and with subexpression elimination on calls the subexpressions inside it before its first
 * operand (SPARK-61197); the fold `(a AND b) AND c` has no such `AND`, so the two could differ
 * on which conjunct runs first. The fallback evaluates the tree Spark evaluates.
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
   */
  private[sql] def fallbackCondition: Expression =
    fallbackConditionUnder(conf.legacyFilterShortCircuitOnNullConjunct)

  /** `fallbackCondition` under the given setting of the legacy NULL-conjunct conf. */
  private def fallbackConditionUnder(legacy: Boolean): Expression = {
    val whole = wholeCondition.getOrElse(condition)
    if (compiledBySpark) VarkaConjunctOrder.inCodegenOrder(whole, child.output, legacy) else whole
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

  /**
   * Whether the fallback would evaluate a subexpression that can raise ahead of conjuncts Spark's
   * compiled filter evaluates first, which [[VarkaColumnarRule]] then leaves to Spark. With
   * elimination on, `GeneratePredicate` keeps an AND of the condition's conjunct chain that is
   * itself a common subexpression as one conjunct, and evaluates every eliminated subexpression
   * inside it before that AND's first operand (SPARK-61197); the whole-stage filter splits every
   * conjunct and does not. In `s = 'x' AND make_date(2021, m, 1) < d AND IF(s = 'x' AND
   * make_date(2021, m, 1) < d, d0, d1) < d2 AND make_date(2021, m, 1) > d0` over non-nullable
   * columns, the first two conjuncts are both a prefix of the fallback's chain and the IF's
   * condition, so `make_date` runs before `s = 'x'` and raises on a row whose `s` is 'y'. The
   * analysis is the one `generateConjunctsWithSubexprCodes` makes, over the predicate
   * `VarkaFallbackPredicate` generates. It is asked under both settings of the legacy NULL-conjunct
   * conf, whose fold differs: the fallback reads the setting when the plan runs, as Spark's filter
   * does, and a plan can run again after the setting changes.
   */
  private[sql] def fallbackHoistsIntoAnAnd: Boolean = compiledBySpark &&
      fallbackEliminatesSubexpressions && Seq(false, true).exists(hoistsIntoAnAnd)

  private def hoistsIntoAnAnd(legacy: Boolean): Boolean = {
    val predicate = ExpressionCanonicalizer.execute(
      BindReferences.bindReference(fallbackConditionUnder(legacy), AttributeSeq(child.output)))
    val equivalence = new EquivalentExpressions
    equivalence.addExprTree(predicate)
    val common = equivalence.getCommonSubexpressions
    def isCommon(e: Expression): Boolean = common.exists(_.semanticEquals(e))
    def conjuncts(e: Expression): Seq[Expression] = e match {
      case And(left, right) if !isCommon(e) => conjuncts(left) ++ conjuncts(right)
      case other => Seq(other)
    }
    conjuncts(predicate).exists {
      case and: And => common.exists { sub =>
        !sub.semanticEquals(and) && !ExprUtils.canEvaluateUnconditionally(sub) &&
          and.children.exists(_.exists(_.semanticEquals(sub)))
      }
      case _ => false
    }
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

  // The question for a filter is "why didn't my predicate fuse?", answered per conjunct.
  // The condition renders as FilterExec renders its own - a plain line, because
  // ExplainUtils.generateFieldString does not accept a bare expression (formatted EXPLAIN of
  // a Varka filter node would throw on exactly that).
  override def verboseStringWithOperatorId(): String = {
    s"""
       |$formattedNodeName
       |${ExplainUtils.generateFieldString("Input", child.output)}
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
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.of(SQLConf.get))
    extends VarkaFilterExecBase
    with SafeForKWayMerge {

  override def supportsColumnar: Boolean = true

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
      fallbackEliminates = fallbackEliminatesSubexpressions)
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
    fallbackEliminates: Boolean = SQLConf.get.subexpressionEliminationEnabled)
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
    // subexpressions as the driver resolved (`fallbackEliminatesSubexpressions`). Lazy: a task
    // the kernel serves end to end never pays the Janino compile.
    private lazy val fallbackPredicate: BasePredicate = {
      val predicate = VarkaFallbackPredicate.create(BindReferences.bindReference(
        wholeCondition.getOrElse(condition), AttributeSeq(childOutput)), fallbackEliminates)
      predicate.initialize(partitionIdx)
      predicate
    }
    private lazy val identityProjection = UnsafeProjection.create(childOutput, childOutput)
    private val outputSchema: StructType = DataTypeUtils.fromAttributes(childOutput)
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
          val batch = kernels.filterCompact(input)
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
            converter.convert(identityProjection(row), writable)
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
    narrowing.map(VarkaProjectExec(_, filter, sessionEmit)).getOrElse(filter)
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
      fallbackEliminates = fallbackEliminatesSubexpressions)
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
    fallbackEliminates: Boolean = SQLConf.get.subexpressionEliminationEnabled)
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
      val predicate = VarkaFallbackPredicate.create(BindReferences.bindReference(
        wholeCondition.getOrElse(condition), AttributeSeq(childOutput)), fallbackEliminates)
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
