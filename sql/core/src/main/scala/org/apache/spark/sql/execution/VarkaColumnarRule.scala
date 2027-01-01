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

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.spark.internal.Logging
import org.apache.spark.internal.LogKeys.{DESCRIPTION, REASON}
import org.apache.spark.sql.catalyst.expressions.{Alias, And, Attribute, AttributeSeq, BinaryArithmetic, BinaryComparison, BindReferences, BoundReference, CaseWhen, Coalesce, ConditionalExpression, DivModLike, EquivalentExpressions, Expression, ExpressionEquals, ExprUtils, If, In, InSet, Literal, NamedExpression, Or, PandasMod, Pmod, TryEval, UnaryExpression}
import org.apache.spark.sql.catalyst.expressions.aggregate.{AggregateExpression, Complete, Count, Partial}
import org.apache.spark.sql.catalyst.expressions.codegen.{CodegenContext, CodegenFallback, PartialVarkaProjection,
  VarkaExpressionCompiler, VarkaOutputSpec}
import org.apache.spark.sql.catalyst.rules.Rule
import org.apache.spark.sql.execution.adaptive.{QueryStageExec, TableCacheQueryStageExec}
import org.apache.spark.sql.execution.aggregate.BaseAggregateExec
import org.apache.spark.sql.execution.columnar.{ArrowCachedBatchSerializer, InMemoryTableScanExec}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.LongType
import org.apache.spark.sql.vectorized.ArrowColumnVector

/**
 * Varka plan-level fusion. When `spark.sql.codegen.varka.enabled` is set, a
 * Varka-eligible projection sitting above a columnar source runs the SIMD kernels over the Arrow
 * `DateDayVector` buffers (or an `IntVector` for a day-offset column) instead of
 * per-row codegen. A dual-mode source that currently feeds
 * rows is switched to its columnar output; projections that are not eligible are left untouched.
 * eligibility is partial: a projection is eligible when at least one entry
 * compiles to the vector IR, with bare columns forwarded zero-copy and the remaining entries
 * evaluated per row alongside the kernels (see `VarkaKernelEvaluator`).
 *
 * The same two-stage rewrite extends to filters, the engine's first plan-shape change:
 * an eligible predicate becomes a [[VarkaFilterExec]] (columnar out, compacting the selected
 * rows) or, fused with its to-row transition, a [[VarkaFilterColumnarToRowExec]] (which
 * consumes the selection bitmap at the row boundary, no compaction). Predicate eligibility is
 * per conjunct: the compilable conjuncts of the `AND` spine fuse into the mask kernel and the
 * rest stay in a row `FilterExec` above the Varka node - see [[rewriteFilter]].
 *
 * An ungrouped `count(*)` over a row filter node becomes a [[VarkaFilterCountExec]] when
 * `spark.sql.codegen.varka.fusedCount.enabled` is set: the node stands for the partial aggregate,
 * or under Spark's result projection for the one aggregate Spark merged the two into.
 *
 * The rewrite happens in two stages, on either side of the transition insertion that
 * [[ApplyColumnarRulesAndInsertTransitions]] does between them, because which of the two Varka
 * nodes belongs in the plan depends on what the consumer above the projection wants:
 *
 *  - before transitions, the projection becomes a [[VarkaProjectExec]], which is columnar in and
 *    columnar out. Spark then treats it like any other columnar node: a consumer that takes
 *    batches - a DSv2 write whose connector declares `supportsColumnarWrite` - gets the kernels'
 *    output batches directly, with no transition at all;
 *  - after transitions, a to-row transition that did get inserted above such a node is fused with
 *    it into a [[VarkaColumnarToRowExec]], which runs the same kernels and converts their output
 *    to rows in one node. That is the plan a row consumer got before this two-stage split existed,
 *    unchanged.
 *
 * A projection that fuses in part and whose residual entries outnumber and outweigh its fused
 * ones ([[VarkaPartialDecline]]) gets no Varka node under any consumer: the pre stage leaves it
 * to Spark, where the transition rule gives it rows as it would without Varka, and the post
 * stage leaves one it meets as it is.
 *
 * The post stage also still matches a plain projection over a to-row transition, for a projection
 * the pre stage did not see - another columnar rule may have introduced it, and post rules run in
 * reverse rule order, so this rule sees the plan before rules listed after it in that stage.
 */
object VarkaColumnarRule extends ColumnarRule with Logging {

  override def preColumnarTransitions: Rule[SparkPlan] = { plan =>
    if (SQLConf.get.varkaEnabled) {
      plan.transformUp {
        case project @ ProjectExec(projectList, child)
            if isVarkaEligible(projectList, child.output) =>
          if (!child.supportsColumnar) {
            leftToSpark("projection", child)
            project
          } else {
            // A residual-heavy partial projection is left to Spark under every consumer
            // (`VarkaPartialDecline`); the consumer is not known yet, so this decides for all.
            val session = VarkaSessionEmit.of(SQLConf.get)
            if (partialDecline(compilePartial(projectList, child.output, session), projectList,
                session).isDefined) {
              project
            } else {
              VarkaProjectExec(projectList, child)
            }
          }
        // A projection that only narrows a Varka filter's output. It fuses nothing, so the
        // arm above declines it, and the node that performs it decides where the plan's row
        // boundary sits: absorbed into the filter's to-row node it is a row node, and a
        // consumer that wanted batches gets none. This is the pair `columnarSibling` already
        // builds for the cache path, built here so the plain query path has it too.
        case ProjectExec(projectList, filter: VarkaFilterExec)
            if isForwardedNarrowing(projectList, filter.output) =>
          VarkaProjectExec(projectList, filter)
        case filter @ FilterExec(condition, child)
            if child.supportsColumnar && arrowFriendly(child) =>
          rewriteFilter(condition, child, VarkaFilterExec(_, _, _)).getOrElse(filter)
      }
    } else {
      plan
    }
  }

  override def postColumnarTransitions: Rule[SparkPlan] = { plan =>
    if (SQLConf.get.varkaEnabled) {
      plan.transformUp {
        // The pair the pre stage built for a narrowing projection, collapsed back into one
        // node where a transition was inserted above it anyway. A row consumer then gets the
        // plan it has always got - one node that reads the selection bitmap at the row
        // boundary without compacting first - so the pre-stage case above adds a columnar
        // route and changes no row-consumer plan. It runs before the general arm below,
        // which would otherwise leave the compacting filter in the tree.
        case ColumnarToRowExec(VarkaProjectExec(projectList, filter: VarkaFilterExec, _))
            if isForwardedNarrowing(projectList, filter.output) =>
          VarkaFilterColumnarToRowExec(filter.condition, filter.child, Some(projectList),
            filter.wholeCondition, filter.sessionEmit)
        // The pre stage asked `VarkaPartialDecline` before it built this node; `projectionToRows`
        // asks again, for a node built elsewhere, and gives a declined one Spark's projection
        // over its child's rows.
        case ColumnarToRowExec(varka: VarkaProjectExec) => projectionToRows(varka)
        case ColumnarToRowExec(varka: VarkaFilterExec) =>
          VarkaFilterColumnarToRowExec(varka.condition, varka.child,
            wholeCondition = varka.wholeCondition, sessionEmit = varka.sessionEmit)
        // The same decline guards this arm, which a declined projection reaches as
        // `ProjectExec(ColumnarToRowExec(child))` or over its columnar child: it stays the
        // projection.
        case project @ ProjectExec(projectList, child)
            if isVarkaEligible(projectList, child.output) =>
          val columnarChild = child match {
            case ColumnarToRowExec(inner) => inner
            case other => other
          }
          val session = VarkaSessionEmit.of(SQLConf.get)
          if (columnarChild.supportsColumnar && partialDecline(
              compilePartial(projectList, child.output, session), projectList, session).isEmpty) {
            VarkaColumnarToRowExec(projectList, columnarChild)
          } else {
            project
          }
        // a projection that only narrows a Varka filter's columns, absorbed into the
        // filter node rather than left above it. This runs after the arm above rather than
        // instead of it, so a projection with anything to fuse still becomes a Varka
        // projection node; what reaches here fuses nothing, because forwarding a column is
        // not fusing it. See `isForwardedNarrowing` for why the shape is worth a case at all.
        case ProjectExec(projectList, filter: VarkaFilterColumnarToRowExec)
            if filter.narrowing.isEmpty && isForwardedNarrowing(projectList, filter.output) =>
          filter.copy(narrowing = Some(projectList))
        case filter @ FilterExec(condition, child) =>
          // A filter the pre stage did not see, sitting over a to-row transition it should
          // absorb, never wrap (the columnar-transition wiring lesson). This also revisits
          // the residual filter the pre stage itself left above a Varka filter - harmlessly:
          // its child is by then the row-out Varka node, which is not columnar.
          val columnarChild = child match {
            case ColumnarToRowExec(inner) => inner
            case other => other
          }
          if (columnarChild.supportsColumnar && arrowFriendly(columnarChild)) {
            rewriteFilter(condition, columnarChild,
              VarkaFilterColumnarToRowExec(_, _, None, _))
              .getOrElse(filter)
          } else {
            filter
          }
        // An ungrouped count(*) straight over a fused filter: the partial aggregate would only
        // count the rows the filter converts for it, and the filter's kernel has the count
        // already, as its selection bitmap's set bits. See `VarkaFilterCountExec`.
        case agg: BaseAggregateExec
            if SQLConf.get.varkaFusedCountEnabled && isPartialCountStar(agg) =>
          countedFilter(agg.child) match {
            case Some(filter) =>
              VarkaFilterCountExec(filter.condition, agg.resultExpressions, filter.child,
                Partial, filter.wholeCondition, filter.sessionEmit)
            case None => agg
          }
        // The same count where Spark merged the two aggregates into one (its rule
        // CombineAdjacentAggregation, over a child of one partition): the node emits the
        // count as the aggregate's result attribute, and the aggregate's result expressions
        // stay Spark's, in a projection above it.
        case agg: BaseAggregateExec
            if SQLConf.get.varkaFusedCountEnabled && isCompleteCountStar(agg) =>
          countedFilter(agg.child) match {
            case Some(filter) =>
              ProjectExec(agg.resultExpressions,
                VarkaFilterCountExec(filter.condition, agg.aggregateAttributes, filter.child,
                  Complete, filter.wholeCondition, filter.sessionEmit))
            case None => agg
          }
      }
    } else {
      plan
    }
  }

  /**
   * Logs why a projection Varka would fuse is left to Spark because its input gives no batches:
   * at INFO when [[notColumnarReason]] names a cause a user can act on, and at DEBUG otherwise,
   * since most inputs are not columnar and that is the ordinary case. A filter is not logged:
   * whether it would fuse is known only by compiling it, which a log line does not justify.
   */
  private def leftToSpark(what: String, child: SparkPlan): Unit = notColumnarReason(child) match {
    case Some(reason) =>
      logInfo(log"Varka left a ${MDC(DESCRIPTION, what)} to Spark: ${MDC(REASON, reason)}")
    case None => logDebug(s"Varka left a $what to Spark: its input ${child.nodeName} does not " +
      "produce columnar batches")
  }

  /**
   * Why a cache scan gives a Varka node no batches, when the cause is one a user can act on, or
   * `None` for any other input. Under adaptive execution the scan is inside its query stage. The
   * causes are the vectorized cache reader switched off; a serializer that is not Varka's Arrow
   * serializer, whose batches are the only ones the kernels read; and, under that serializer, more
   * columns read than `spark.sql.codegen.maxFields`, which it counts over the columns the scan
   * reads (`InMemoryTableScanExec.fieldCountedSchema`).
   */
  private[execution] def notColumnarReason(child: SparkPlan): Option[String] = child match {
    case stage: TableCacheQueryStageExec => notColumnarReason(stage.plan)
    case scan: InMemoryTableScanExec if !scan.supportsColumnar =>
      val conf = scan.conf
      val serializer = scan.relation.cacheBuilder.serializer
      val arrow = serializer.isInstanceOf[ArrowCachedBatchSerializer]
      val causes = Seq(
        Option.when(!conf.cacheVectorizedReaderEnabled)(
          s"${SQLConf.CACHE_VECTORIZED_READER_ENABLED.key} is off"),
        Option.when(!arrow)(
          s"its serializer is ${serializer.getClass.getSimpleName}, not " +
            classOf[ArrowCachedBatchSerializer].getSimpleName),
        Option.when(arrow && WholeStageCodegenExec.isTooManyFields(conf, scan.fieldCountedSchema))(
          s"it reads more than ${conf.wholeStageMaxNumFields} columns " +
            s"(${SQLConf.WHOLESTAGE_MAX_NUM_FIELDS.key})")).flatten
      Option.when(causes.nonEmpty)(s"the cache scan produces rows: ${causes.mkString("; ")}")
    case _ => None
  }

  /**
   * Whether a Varka node over `child` reads Spark's Arrow cache. Vanilla Spark reads that cache
   * as rows, a small decimal long-backed, so a node over it reads its input's rows through
   * `VarkaRowView` (VARKA-365); over any other columnar child it reads the batch's own rows, as
   * vanilla's `ColumnarToRowExec` does.
   *
   * The walk from `child` down passes exactly these nodes, and answers false at any other:
   *
   *  - a query stage (`QueryStageExec`), to the plan it wraps: under adaptive execution the scan
   *    sits in a `TableCacheQueryStageExec`, and every other stage wraps an exchange, whose
   *    batches are not the cache's;
   *  - `VarkaProjectExec` and `VarkaFilterExec`, to their child: the two columnar Varka nodes,
   *    whose batches forward the input's vectors, so a cached column reaches the node above
   *    unchanged. The other Varka nodes produce rows and so never sit under a columnar one.
   *
   * It is true at an `InMemoryTableScanExec` under [[ArrowCachedBatchSerializer]]. A columnar
   * node of another kind between a Varka node and the scan - one Spark does not plant there, a
   * plugin's, say - gives false, and the node then reads that batch's own rows; the read path
   * suite checks every plan it runs for such a node (`VARKA-365.md` 13.6).
   */
  private[execution] def readsArrowCache(child: SparkPlan): Boolean = child match {
    case stage: QueryStageExec => readsArrowCache(stage.plan)
    case scan: InMemoryTableScanExec =>
      scan.relation.cacheBuilder.serializer.isInstanceOf[ArrowCachedBatchSerializer]
    case varka: VarkaProjectExec => readsArrowCache(varka.child)
    case varka: VarkaFilterExec => readsArrowCache(varka.child)
    case _ => false
  }

  // The compiler is the single eligibility oracle: a projection is fused exactly when
  // at least one entry compiles to the vector IR - nested chains, shared subtrees and
  // predication included - with bare columns forwarded and the rest evaluated per row.
  // A projection whose kernel would compute apart two expressions Spark's subexpression
  // elimination gives one value is left to Spark ([[VarkaSharedOrderDecline]]).
  private def isVarkaEligible(
      projectList: Seq[NamedExpression], childOutput: Seq[Attribute]): Boolean =
    compilePartial(projectList, childOutput, VarkaSessionEmit.of(SQLConf.get)).exists {
      partial =>
        val fused = partial.specs.asScala.map {
          case _: VarkaOutputSpec.FusedOutput | _: VarkaOutputSpec.KernelOutput => true
          case _ => false
        }
        val reason = VarkaSharedOrderDecline.reason(projectList.map(e => e: Expression).asJava,
          fused.map(b => b: java.lang.Boolean).asJava, SQLConf.get.subexpressionEliminationEnabled)
        reason.ifPresent(why => logDebug(s"Varka leaves the projection " +
          s"${projectList.map(_.sql).mkString(", ")} to Spark: it $why"))
        reason.isEmpty
    }

  private def compilePartial(
      projectList: Seq[NamedExpression],
      childOutput: Seq[Attribute],
      session: VarkaSessionEmit): Option[PartialVarkaProjection] =
    VarkaExpressionCompiler.compilePartial(projectList, childOutput,
      VarkaColumnarToRowExec.emitOptions(session), session.admission).toScala

  /**
   * A Varka projection under a row consumer, one the pre stage did not build: Spark's projection
   * when the rule declines it, else its row node. A declined projection's own child may be a
   * Varka projection, which the transition rule never wrapped, so [[declinedChild]] asks again
   * there.
   */
  private def projectionToRows(varka: VarkaProjectExec): SparkPlan =
    partialDecline(varka.classification.toScala, varka.projectList, varka.sessionEmit) match {
      case Some(_) => ProjectExec(varka.projectList, declinedChild(varka.child))
      case None => VarkaColumnarToRowExec(varka.projectList, varka.child, varka.sessionEmit)
    }

  /**
   * The rows a declined projection reads from `child`, its Varka node's columnar child, as the
   * transition rule would have given them to a row projection: a source that also produces rows
   * gives them itself, as it does for the session without Varka (an Arrow-cached scan, read as
   * rows); a Varka filter becomes its to-row node, which reads the selection bitmap without
   * compacting, as the arm for a filter under a transition builds it; any other columnar child
   * gets a to-row transition. `transformUp` does not revisit what an arm returns, so the filter's
   * node is built here rather than left to that arm.
   */
  private def declinedChild(child: SparkPlan): SparkPlan = child match {
    // A nested Varka projection is under a row consumer too, so it is asked the same question.
    case inner: VarkaProjectExec => projectionToRows(inner)
    case filter: VarkaFilterExec =>
      VarkaFilterColumnarToRowExec(filter.condition, filter.child,
        wholeCondition = filter.wholeCondition, sessionEmit = filter.sessionEmit)
    case rows if rows.supportsRowBased => rows
    case batches => ColumnarToRowExec(batches)
  }

  /**
   * Why a projection, classified as `partial`, is left whole to Spark under every consumer, or
   * None when it keeps its kernel ([[VarkaPartialDecline]]). The reason is logged at DEBUG, as a
   * filter left to Spark is: the plan holds no Varka node to show it in `EXPLAIN`.
   */
  private def partialDecline(
      partial: Option[PartialVarkaProjection],
      projectList: Seq[NamedExpression],
      session: VarkaSessionEmit): Option[String] = {
    val reason = partial.flatMap { p =>
      VarkaPartialDecline.reason(p, projectList.asJava,
        VarkaColumnarToRowExec.emitOptions(session)).toScala
    }
    reason.foreach(why => logDebug(s"Varka leaves the projection " +
      s"${projectList.map(_.sql).mkString(", ")} to Spark: it $why"))
    reason
  }

  /**
   * Whether `projectList` only forwards and narrows `childOutput`: every entry is a column of
   * the child, or a rename of one, and nothing is computed.
   *
   * This is the plan-time signal, and the shape it selects is narrower than its name
   * suggests. Spark's own column pruning has already run: for a one-column predicate the
   * pruned child output is that column, the projection above it is redundant, and the
   * optimizer removed it long before this rule saw the plan. What survives to here is a
   * predicate that reads more columns than its consumer wants - `SELECT d FROM t WHERE
   * d < d2` and nothing else - which is why absorbing it moves only the shapes that were
   * losing and leaves every shape that already fused byte for byte as it was.
   *
   * `false` for an entry that computes anything, because such an entry belongs to the
   * eligibility test above: it may fuse, and a fused entry wants a projection node with a
   * kernel, not a wider `UnsafeProjection` in the filter.
   */
  private def isForwardedNarrowing(
      projectList: Seq[NamedExpression], childOutput: Seq[Attribute]): Boolean = {
    val childIds = childOutput.map(_.exprId).toSet
    projectList.nonEmpty && projectList.forall {
      case a: Attribute => childIds.contains(a.exprId)
      case Alias(a: Attribute, _) => childIds.contains(a.exprId)
      case _ => false
    }
  }

  /**
   * Whether `agg` is the partial phase of one ungrouped `count(*)` and nothing else: no grouping,
   * no `DISTINCT`, no `FILTER` clause, no second aggregate, not streaming. The literal under
   * `Count` is what the analyzer makes of `*`, and of `count(1)`; a `count(NULL)` counts nothing
   * and a `count(col)` skips the column's nulls, so neither is the number of rows.
   */
  private def isPartialCountStar(agg: BaseAggregateExec): Boolean =
    !agg.isStreaming && agg.groupingExpressions.isEmpty &&
      agg.requiredChildDistributionExpressions.isEmpty &&
      agg.initialInputBufferOffset == 0 &&
      (agg.aggregateExpressions match {
        case Seq(AggregateExpression(
            Count(Seq(Literal(value, _))), Partial, false, None, _)) =>
          value != null && agg.resultExpressions.size == 1 &&
            agg.resultExpressions.head.dataType == LongType
        case _ => false
      })

  /**
   * Whether `agg` is one ungrouped `count(*)` computed whole, the node Spark's
   * `CombineAdjacentAggregation` makes of a partial and a final aggregate with no exchange
   * between them, and nothing else. It required every row in one partition, which is what
   * makes one count row the answer; its result expressions read the count alone, so they
   * can run in a projection over it.
   */
  private def isCompleteCountStar(agg: BaseAggregateExec): Boolean =
    !agg.isStreaming && agg.groupingExpressions.isEmpty &&
      agg.requiredChildDistributionExpressions.exists(_.isEmpty) &&
      agg.initialInputBufferOffset == 0 &&
      (agg.aggregateExpressions match {
        case Seq(AggregateExpression(
            Count(Seq(Literal(value, _))), Complete, false, None, _)) =>
          value != null && (agg.aggregateAttributes match {
            case Seq(count) =>
              count.dataType == LongType && agg.resultExpressions.forall(
                _.references.forall(_.exprId == count.exprId))
            case _ => false
          })
        case _ => false
      })

  /**
   * The row filter node whose selected rows `child` hands an aggregate unchanged: the node
   * itself, or the node under the empty projection Spark plans between a filter and an
   * aggregate that reads no column. A projection with entries may compute, and may raise, so it
   * is not looked through.
   */
  private def countedFilter(child: SparkPlan): Option[VarkaFilterColumnarToRowExec] =
    child match {
      case filter: VarkaFilterColumnarToRowExec => Some(filter)
      case ProjectExec(Seq(), filter: VarkaFilterColumnarToRowExec) => Some(filter)
      case _ => None
    }

  /**
   * Whether the child can actually feed the mask kernel Arrow batches, as far as the plan can
   * say (task-21 review, second pass): `supportsColumnar` alone is satisfied by Parquet/ORC
   * vectorized scans whose OnHeap/OffHeap batches fail `canRun` on every batch - rewriting a
   * filter there pays per-row fallback at WHERE-clause frequency and splits whole-stage
   * codegen for nothing, strictly slower than the FilterExec it would replace. `vectorTypes` is
   * the plan-time signal: a child declaring only Arrow vectors (or a Varka node, whose fused
   * columns are Arrow) qualifies; a child declaring non-Arrow vectors does not; a child
   * declaring nothing keeps the optimistic task-6 default and the per-batch guard decides at
   * run time. The projection rewrites keep the optimistic proxy on purpose: their fallback is
   * the same per-row projection the stock plan runs, where a filter's columnar fallback
   * re-materialises every column.
   */
  private def arrowFriendly(child: SparkPlan): Boolean = child match {
    case _: VarkaProjectExec | _: VarkaFilterExec => true
    case _ => child.vectorTypes.forall(_.forall { t =>
      t == classOf[ArrowColumnVector].getName || t == classOf[VarkaOwnedArrowColumnVector].getName
    })
  }

  /**
   * The filter rewrite under the task-21 conjunct split, or None when no conjunct fuses: the
   * Varka node (built by `mkVarka`) carries exactly the fused conjuncts, and the residual
   * conjuncts - the ones the compiler declined, reasons in the debug log and the Varka node's
   * EXPLAIN - stay in a row [[FilterExec]] above it, which sees only the rows the mask kernel
   * let through. Both folds keep query order.
   *
   * None too where the split, or the kernel alone, would not raise the errors of Spark's filter,
   * which shares other common subexpressions ([[raisesAlike]], VARKA-541), and where the
   * kernel would compute apart two floating expressions Spark's filter gives one value
   * ([[VarkaSharedOrderDecline]], VARKA-341).
   */
  private def rewriteFilter(
      condition: Expression,
      child: SparkPlan,
      mkVarka: (Expression, SparkPlan, Option[Expression]) => VarkaFilterExecBase)
      : Option[SparkPlan] = {
    val session = VarkaSessionEmit.of(SQLConf.get)
    val compiled = VarkaExpressionCompiler.compilePredicate(condition, child.output,
      VarkaColumnarToRowExec.emitOptions(session), session.admission)
    compiled.toScala.flatMap { predicate =>
      val fused = predicate.fusedConjuncts.asScala.toSeq
      val residuals = predicate.residualConjuncts.asScala.toSeq
      val residual = residuals.reduceLeftOption(And(_, _))
      val fusedFold = fused.reduceLeft(And(_, _))
      // A batch the kernel cannot serve is refiltered with the filter's own condition, in
      // Spark's order (see VarkaFilterExecBase), wherever the fused conjuncts' left fold is not
      // that condition: with residual conjuncts split off, or where the condition's AND tree is
      // not its own left fold. Spark's uncompiled predicate keeps an AND of the tree that is a
      // common subexpression as one conjunct, which the fold does not have (VARKA-608). The test
      // is structural: `semanticEquals` would equate every AND tree with its fold, since
      // `And.canonicalized` gathers and sorts the whole spine.
      val whole = if (residual.isDefined || fusedFold != condition) Some(condition) else None
      val varka = mkVarka(fusedFold, child, whole)
      // Whether Spark's filter eliminates common subexpressions here. The node asks it of a
      // `FilterExec` of `whole.getOrElse(fusedFold)`, which is `condition` either way: `whole` is
      // None only where the fold is structurally `condition`.
      val sparkEliminates = varka.fallbackEliminatesSubexpressions
      val above = residual.map(r =>
        FilterExec(if (varka.compiledBySpark) r else asSeveralConjuncts(r), varka))
      val movesError = !raisesAlike(FilterExec(condition, child), above, varka)
      val sharesOrder = VarkaSharedOrderDecline.reason((fused ++ residuals).asJava,
        (fused.map(_ => true) ++ residuals.map(_ => false)).map(b => b: java.lang.Boolean).asJava,
        sparkEliminates).toScala
      if (movesError || sharesOrder.isDefined) {
        logDebug(s"Varka leaves the filter $condition to Spark: " + (if (movesError) {
          "it would evaluate a shared subexpression that can raise an error on other rows, or in " +
            "another order, than Spark's filter does"
        } else {
          s"it ${sharesOrder.get}"
        }))
        None
      } else {
        Some(above.getOrElse(varka))
      }
    }
  }

  /**
   * The residual condition of a filter Spark does not compile, whose predicate is then
   * `GeneratePredicate`'s. Over an AND, as Spark's whole condition is, that evaluates a common
   * subexpression just before the first conjunct that always evaluates it, and over any other
   * condition it evaluates all of them first. So a single residual conjunct that repeats a
   * subexpression is ANDed with TRUE: `s = 'x' OR make_date(2021, m, 1) > d OR
   * make_date(2021, m, 1) < d0` must not evaluate `make_date` on a row whose `s` is 'x'.
   */
  private def asSeveralConjuncts(residual: Expression): Expression = {
    val equivalence = new EquivalentExpressions
    equivalence.addExprTree(residual)
    if (residual.isInstanceOf[And] || equivalence.getCommonSubexpressions.isEmpty) {
      residual
    } else {
      And(residual, Literal.TrueLiteral)
    }
  }

  /**
   * Whether the Varka node, with the `residual` `FilterExec` above it where conjuncts are left,
   * raises the errors of `whole`, Spark's filter of the whole condition, and no other, as far as
   * that depends on where each evaluates a common subexpression. A filter evaluates one that it
   * eliminates just before the first conjunct that always evaluates it (SPARK-60774), as its first
   * use writes it, and every later use reads that value. The kernel shares nothing that is written
   * differently, and the two filters need not eliminate the same ones: a compiled filter
   * eliminates any only where one is not cheap (`FilterExec.eliminatesSubexpressions`), and a
   * fused conjunct can hold the other use. So for each subexpression that may raise and that
   * either filter eliminates:
   *
   *  - Every residual use has to be written alike. Of `a + b + c > 0 AND s < CAST(a + c + b AS
   *    STRING)` Spark's filter computes the first sum alone, and answers where only `a + c`
   *    overflows; the residual filter holds the second sum, and would raise there. So has an AND
   *    that Spark's filter keeps as one conjunct, whose operands the split evaluates one by one.
   *  - Where Spark's filter evaluates it for a fused conjunct, the kernel has to compute it, as
   *    written, on every row ([[computedOnEveryRow]]). It then declines the batch of a row on which
   *    the subexpression raises, and the fallback answers as Spark does.
   *  - Where Spark's filter evaluates it for a residual conjunct, the residual filter has to do so
   *    too, or that conjunct has to evaluate it before an operand that can be NULL. In `year(d) >
   *    2000 AND year(d) < 2030 AND c + arr[5] > 0 AND arr[5] < 10` under ANSI, the non-cheap
   *    `year(d)` opens Spark's branch, which reads `arr[5]` before the sum and raises on a
   *    two-element `arr`; the `year` conjuncts fuse, and the residual filter, sharing only the
   *    cheap `arr[5]`, skips it where `c` is NULL.
   *  - Where the residual filter alone eliminates it, the first conjunct that always evaluates it
   *    has to evaluate it before an operand that can be NULL. Otherwise Spark's filter may skip it
   *    on a row that the residual filter raises on, also a row that the fallback let through.
   */
  private def raisesAlike(
      whole: FilterExec,
      residual: Option[FilterExec],
      varka: VarkaFilterExecBase): Boolean = {
    val (conjuncts, ofWhole) = sharedSubexpressions(whole, varka)
    val (residuals, ofResidual) =
      residual.map(sharedSubexpressions(_, varka)).getOrElse((Nil, Nil))
    // `canEvaluateUnconditionally` knows a column as an attribute, not as a bound reference.
    val raising = (ofWhole ++ ofResidual).filterNot { sub =>
      ExprUtils.canEvaluateUnconditionally(
        sub.transform { case b: BoundReference => whole.output(b.ordinal) })
    }
    raising.isEmpty || {
      val context = new CodegenContext
      def firstOf(conjuncts: Seq[Expression], sub: Expression): Option[Expression] =
        conjuncts.lift(context.firstReferencingExpression(conjuncts, ExpressionEquals(sub)))
      def eliminatedIn(subs: Seq[Expression], sub: Expression): Boolean =
        subs.exists(ExpressionEquals(_) == ExpressionEquals(sub))
      def writtenUnlike(e: Expression, sub: Expression): Boolean =
        e.exists(use => use != sub && ExpressionEquals(use) == ExpressionEquals(sub))
      def evaluatesFirst(conjunct: Expression, sub: Expression): Boolean =
        !writtenUnlike(conjunct, sub) && evaluatedFirst(conjunct, ExpressionEquals(sub))
      // The operands of an AND that a filter keeps as one conjunct are evaluated in their order,
      // and some of them can be fused and others not, so they are looked at one by one.
      def operands(e: Expression): Seq[Expression] = e match {
        case And(left, right) => operands(left) ++ operands(right)
        case _ => Seq(e)
      }
      val (all, unfused) = (conjuncts.flatMap(operands), residuals.flatMap(operands))
      val fused = all.filterNot(unfused.contains)
      // Whether `sub` is such an AND, whose first use is the conjunct itself: sharing it changes
      // nothing in where its operands are evaluated.
      def sharedInPlace(conjuncts: Seq[Expression], subs: Seq[Expression], sub: Expression) =
        !eliminatedIn(subs, sub) ||
          firstOf(conjuncts, sub).exists(c => ExpressionEquals(c) == ExpressionEquals(sub))
      raising.forall { sub =>
        val alike = if (sub.isInstanceOf[And] && residual.isDefined) {
          conjuncts ++ residuals
        } else {
          residuals
        }
        !alike.exists(writtenUnlike(_, sub)) && (
          (sub.isInstanceOf[And] && sharedInPlace(conjuncts, ofWhole, sub) &&
            sharedInPlace(residuals, ofResidual, sub)) ||
          (firstOf(all, sub) match {
            case Some(conjunct) if !eliminatedIn(ofWhole, sub) => evaluatesFirst(conjunct, sub)
            case Some(conjunct) if unfused.contains(conjunct) =>
              ofResidual.contains(sub) || evaluatesFirst(conjunct, sub)
            case None if residuals.nonEmpty => false
            case _ => fused.exists(computedOnEveryRow(_, sub))
          }))
      }
    }
  }

  /**
   * Whether the kernel of a fused conjunct `e` computes `sub`, as it is written, on every row, and
   * so declines the batch of a row on which it raises. A kernel computes every operand, whatever
   * the others are, and only the arms of a choice are checked on the rows that take them alone
   * (`VarkaEmitOptions.guardUnderArm`): an arm counts where every other one holds `sub` too.
   */
  private def computedOnEveryRow(e: Expression, sub: Expression): Boolean = e == sub || (e match {
    case c: ConditionalExpression =>
      c.alwaysEvaluatedInputs.exists(computedOnEveryRow(_, sub)) ||
        c.branchGroups.exists(g => g.nonEmpty && g.forall(computedOnEveryRow(_, sub)))
    case _ => e.children.exists(computedOnEveryRow(_, sub))
  })

  /**
   * The conjuncts of `filter`, in order and bound to its output, and the common subexpressions it
   * eliminates from them. Where Spark compiles the filter they are `FilterExec`'s, without the
   * null tests that it evaluates apart and shares nothing with. Otherwise they are those of
   * `CodegenContext.generateConjunctsWithSubexprCodes`, which looks at the whole AND tree, null
   * tests included, and keeps an AND that is itself common as one conjunct; a condition that is no
   * AND has all of its common subexpressions evaluated first.
   */
  private def sharedSubexpressions(
      filter: FilterExec,
      varka: VarkaFilterExecBase): (Seq[Expression], Seq[Expression]) = {
    if (varka.compiledBySpark) {
      (filter.boundOtherPreds,
        if (filter.eliminatesSubexpressions) filter.commonSubexpressions else Nil)
    } else {
      val predicate = BindReferences.bindReference(filter.condition, AttributeSeq(filter.output))
      val equivalence = new EquivalentExpressions
      if (varka.fallbackEliminatesSubexpressions) {
        equivalence.addExprTree(predicate)
      }
      val common = equivalence.getCommonSubexpressions
      val commonEquals = common.map(ExpressionEquals(_)).toSet
      def split(e: Expression): Seq[Expression] = e match {
        case And(left, right) if !commonEquals.contains(ExpressionEquals(e)) =>
          split(left) ++ split(right)
        case _ => Seq(e)
      }
      val conjuncts = split(predicate)
      (conjuncts, if (predicate.isInstanceOf[And]) {
        new CodegenContext().conjunctSubexpressionsToEliminate(conjuncts, common)
      } else {
        common
      })
    }
  }

  /**
   * Whether evaluating `e` evaluates `sub` before any operand whose NULL could skip it. Only the
   * expressions listed are looked into, by the operand each evaluates first; any other answers
   * false, which costs a filter its kernel and never an answer. A division or a remainder
   * evaluates its divisor first, and the dividend only where the divisor is not NULL.
   */
  private def evaluatedFirst(e: Expression, sub: ExpressionEquals): Boolean =
    ExpressionEquals(e) == sub || (e match {
      case _: CodegenFallback | _: TryEval => false
      case _: DivModLike | _: Pmod | _: PandasMod => evaluatedFirst(e.children(1), sub)
      case in: In => in.list.nonEmpty && evaluatedFirst(in.value, sub)
      case in: InSet => in.hset.nonEmpty && evaluatedFirst(in.child, sub)
      case _: UnaryExpression | _: BinaryArithmetic | _: BinaryComparison | _: And | _: Or |
          _: Coalesce | _: If | _: CaseWhen => evaluatedFirst(e.children.head, sub)
      case _ => false
    })
}
