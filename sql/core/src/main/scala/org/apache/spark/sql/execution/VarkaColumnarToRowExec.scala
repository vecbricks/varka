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

import org.apache.spark.{PartitionEvaluator, PartitionEvaluatorFactory}
import org.apache.spark.internal.Logging
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{Attribute, AttributeReference, JoinedRow, NamedExpression, SortOrder, UnsafeProjection}
import org.apache.spark.sql.catalyst.expressions.codegen.{VarkaExpressionCompiler, VarkaOutputSpec}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaOutputSpec.{ForwardedOutput,
  FusedOutput, KernelOutput, ResidualOutput}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaEmitOptions, VarkaErrors}
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}
import org.apache.spark.sql.execution.varka.VarkaKernelRunner
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.DecimalType
import org.apache.spark.sql.vectorized.{ColumnarBatch, ColumnVector}
import org.apache.spark.util.Utils

/**
 * A Varka node wearing the [[ColumnarToRowTransition]] tag while carrying fused work inside it
 * (task-21 review, second pass): every consumer that strips the tag to reach a columnar plan -
 * the cache builder's `convertToColumnarPlanIfPossible` is the one in-tree - must convert such
 * a node to [[columnarSibling]], the columnar-out node running identical kernels, instead of
 * dropping the work. The serializer handles this trait, not a hardcoded node list, so the next
 * fused transition node is kept out of the task-6 cached-view bug by the compiler: extending
 * the trait forces the sibling.
 */
private[sql] trait VarkaFusedTransition extends ColumnarToRowTransition {

  /** The columnar-out node computing exactly what this fused transition computes. */
  def columnarSibling: SparkPlan
}

/**
 * The Varka columnar-to-row transition. It projects an Arrow-backed `ColumnarBatch`
 * with the Varka SIMD kernels instead of per-row codegen, and hands the result on as rows: it is
 * what [[VarkaColumnarRule]] leaves in the plan when the consumer above the projection wants
 * rows, by fusing the to-row transition that would otherwise sit above a [[VarkaProjectExec]].
 *
 * Per batch: when `spark.sql.codegen.varka.enabled` is set, every input column the fused
 * entries reference is an [[org.apache.spark.sql.vectorized.ArrowColumnVector]] over an Arrow
 * `DateDayVector` (or, for a day-offset column an `IntVector`), and the
 * projection is Varka-eligible (at least one entry compiles),
 * [[VarkaKernelEvaluator]] runs the fused kernel into freshly allocated Arrow
 * vectors. Where every entry is a kernel's column or a plain column of the input, in vectors of
 * fixed width, the rows are written a block at a time (see `blockWriter`). Any other projection
 * merges at the row instead - forwarded and residual entries are read
 * and evaluated during the same per-row pass that produces the output row, because
 * materialising them into vectors just to read them back measured slower than Janino (see
 * `mergeProjection` below). The kernel batch is released as
 * soon as its rows are written, so only one is held at a time.
 * Anything else - a non-Arrow batch, an empty batch, a kernel
 * failure - falls back to the standard per-row projection over the input batch, which is cheaper
 * here than materialising a batch just to read rows back out of it.
 *
 * The node is not `CodegenSupport`; whole-stage codegen splits at this boundary (correctness
 * first, codegen support is a follow-up).
 *
 * '''The transition tag carries a caveat.''' This node extends [[ColumnarToRowTransition]] so
 * the transition-insertion pass (and its AQE re-runs) treats it as the to-row boundary it is -
 * but unlike the stock transition it is NOT semantics-free: it carries the whole fused
 * projection. Machinery that strips a topmost transition to reach the columnar plan
 * underneath must convert this node to its columnar sibling ([[VarkaProjectExec]], identical
 * kernels) instead of dropping it - `ArrowCachedBatchSerializer.convertToColumnarPlanIfPossible`
 * does exactly that, because the default strip would silently discard the fused work
 * on the cache-population path.
 *
 * The engine module (`varka-engine`) is deliberately kept off the main compile classpath: only
 * its kernel descriptors (strings) and Arrow classes are referenced here. The engine jar is a
 * test-scoped dependency; at runtime it is deployed externally (`--jars`) and its absence only
 * degrades the kernel path to the per-row fallback.
 */
case class VarkaColumnarToRowExec(
    projectList: Seq[NamedExpression],
    child: SparkPlan,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.of(SQLConf.get))
    extends VarkaFusedTransition
    with SafeForKWayMerge
    with PartitioningPreservingUnaryExecNode
    with OrderPreservingUnaryExecNode {

  override def output: Seq[Attribute] = projectList.map(_.toAttribute)

  // The session's emit settings are a constructor field so that Spark's copies keep them: bound
  // when the rule built the node, used by the planning-time classification and by the tasks
  // alike, and never re-read from the conf as it stands when the plan runs. Not shown in the
  // plan string, where they would be noise.
  override protected def stringArgs: Iterator[Any] =
    super.stringArgs.filterNot(_.isInstanceOf[VarkaSessionEmit])

  override def columnarSibling: SparkPlan = VarkaProjectExec(projectList, child, sessionEmit)

  // This node is a projection: it renames and drops columns, so it cannot report the child's
  // partitioning and ordering verbatim the way `ColumnarToRowExec` does. The two alias-aware
  // traits above map them through the projection's alias mapping and drop whatever is no longer
  // in `output`, which is what the `ProjectExec` fused away here would have done.
  override protected def outputExpressions: Seq[NamedExpression] = projectList

  override protected def orderingExpressions: Seq[SortOrder] = child.outputOrdering

  override protected def withNewChildInternal(newChild: SparkPlan): VarkaColumnarToRowExec = {
    copy(child = newChild)
  }

  override lazy val metrics: Map[String, SQLMetric] =
    VarkaExecMetrics.projectionMetrics(sparkContext, false).asScala.toMap

  // One driver-side compilation serves EXPLAIN, the residual-entry count below, the Spark
  // differential's overflow pin (`VarkaSparkDifferential.pinnedOptions`) and the baseline
  // benchmarks' fusion check (`VarkaSqlBenchmarkBase.fusion`), which is why it is visible to
  // `sql`, rather than the same pure compile once per consumer (VARKA-21's review).
  @transient private[sql] lazy val classification =
    VarkaExpressionCompiler.compilePartial(projectList, child.output,
      VarkaColumnarToRowExec.emitOptions(sessionEmit), sessionEmit.admission)

  // verbose EXPLAIN answers "why didn't my projection fuse?" - every entry's
  // classification, and for a residual entry the reason the compiler declined it.
  override def verboseStringWithOperatorId(): String = {
    s"""
       |$formattedNodeName
       |${ExplainUtils.generateFieldString("Output", projectList)}
       |${ExplainUtils.generateFieldString("Input", child.output)}
       |${ExplainUtils.generateFieldString("Varka",
            VarkaFusionReport.lines(classification, projectList, child.output))}
       |""".stripMargin
  }

  override def doExecute(): RDD[InternalRow] = {
    // the residual-entry count is a static plan property - added once, driver-side,
    // so the UI total does not multiply by task count. The per-entry reasons are in EXPLAIN.
    // Posted explicitly (task-21 review): the SQL listener aggregates task-end updates and
    // posted driver updates only, so without the post the UI would always read 0 while the
    // driver-local accumulator - the one tests read - carried the count.
    val residualMetric = longMetric("numResidualEntries")
    residualMetric += classification.toScala.map(_.declines.size.toLong).getOrElse(0L)
    SQLMetrics.postDriverMetricUpdates(sparkContext,
      sparkContext.getLocalProperty(SQLExecution.EXECUTION_ID_KEY), Seq(residualMetric))
    val varkaMetrics = VarkaExecMetrics.fromNode(metrics.getOrElse(_, null))
    val evaluatorFactory = new VarkaColumnarToRowEvaluatorFactory(
      projectList,
      child.output,
      conf.offHeapColumnVectorEnabled,
      conf.varkaClassDumpDirectory,
      longMetric("numOutputRows"),
      longMetric("numInputBatches"),
      varkaMetrics,
      sessionEmit = sessionEmit,
      warmupEnabled = conf.varkaWarmupEnabled,
      readsArrowCache = VarkaColumnarRule.readsArrowCache(child),
      sessionTimeZone = conf.sessionLocalTimeZone)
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

private[sql] object VarkaColumnarToRowExec {

  // Test-only hook that makes the kernel invocation fail (simulating a linkage failure), forcing
  // the per-batch fallback. Static, not thread-local: Spark runs tasks on separate threads, so a
  // thread-local set by the test thread would never be visible to the task. Suites that use it
  // must reset it in a finally block. Read by [[VarkaKernelEvaluator]], so it covers both nodes.
  @volatile private var failKernelForTesting = false

  private[sql] def setFailKernelForTesting(fail: Boolean): Unit = {
    failKernelForTesting = fail
  }

  private[sql] def isFailKernelForTesting: Boolean = failKernelForTesting

  // Test-only hook that makes every kernel invocation decline its batch, as a kernel
  // whose lowering met an out-of-range value does. The shipped calendar lowering is the
  // narrowed one, so a real out-of-range date reaches this path too and the differential
  // drives it that way; the hook exists to reach it without depending on any one expression's
  // range, and to make a whole-query fallback cheap to assert. Same discipline as the hook
  // above - static, because Spark runs tasks on other threads, and reset in a finally block.
  // The boolean form declines with the forced status; the status form plants the refusal
  // reasons a test names (the bits on `VarkaFusedKernel` and `VarkaKernelRunner`), so a suite
  // can assert a reason's metric, or a folded set's "not reported", on a query the row engine
  // answers. 0 is no decline.
  @volatile private var declineStatus = 0

  private[sql] def setDeclineKernelForTesting(decline: Boolean): Unit = {
    declineStatus = if (decline) VarkaKernelRunner.STATUS_FORCED else 0
  }

  private[sql] def setDeclineStatusForTesting(status: Int): Unit = {
    declineStatus = status
  }

  private[sql] def declineStatusForTesting: Int = declineStatus

  // Test-only hook that fails the kernel-class lookup, simulating an emission failure, so every
  // batch takes the fallback path with `numEmissionFailures` counted once. Same discipline as
  // the one above - static because Spark runs tasks on other threads, reset in a finally block.
  //
  // It exists because the emitter has no static test hooks for a suite to set and the shape
  // cache to refuse: emit options ride the key, so an emission under any of them succeeds -
  // correctly - and a fault has to be injected at the seam that actually produces an emission
  // failure, which is where the evaluator resolves the
  // class. Injecting here rather than through a new SQLConf entry keeps this out of the
  // production configuration surface, and puts it beside the fault injector this file already
  // owns. Read by [[VarkaKernelEvaluator]], so it covers every Varka exec node.
  @volatile private var failEmissionForTesting = false

  private[sql] def setFailEmissionForTesting(fail: Boolean): Unit = {
    failEmissionForTesting = fail
  }

  private[sql] def isFailEmissionForTesting: Boolean = failEmissionForTesting

  // Whether a test has declared that a failure fallback may happen (VARKA-275). Under test, a
  // kernel failure, a failure of the per-row machinery beside the kernel, or an emission failure
  // that nobody declared fails the task with the failure as its cause, rather than being caught
  // and answered by the row path: the fallback's answers are right, so a test that only checks
  // answers would pass over a broken kernel, which is the reason Spark's own suites turn the
  // codegen fallback off. A test declares one by setting either failure hook above, which can
  // only be set to cause one, or this switch, for a failure it causes another way - a planted
  // emitter bug, say. Designed outcomes are never failures and need no declaration: a declined
  // batch, a batch that is not Arrow, a warm-up batch, and the emitter declining a shape over its
  // budget. Same discipline as the hooks: static, because Spark runs tasks on other threads, and
  // reset in a finally block. Outside tests the fallback is always taken.
  @volatile private var failureFallbackExpectedForTesting = false

  private[sql] def setFailureFallbackExpectedForTesting(expected: Boolean): Unit = {
    failureFallbackExpectedForTesting = expected
  }

  /** Whether a failure fallback here has to fail its task instead: under test, undeclared. */
  private[sql] def failureFallbackForbidden: Boolean =
    Utils.isTesting && !failureFallbackExpectedForTesting && !failKernelForTesting &&
      !failEmissionForTesting

  // Test-only hook that emits every kernel with these options instead of the defaults, so an
  // end-to-end suite can drive a reference variant - the guard-off bytes, whose only
  // observable difference is a metric - through the real evaluator. The options ride the shape
  // key, so a variant is cached under its own identity and nothing has to be flushed
  // when the hook is reset. Same discipline as the three above: static because Spark runs
  // tasks on other threads, and reset in a finally block. It reaches every option; the few a
  // session may set are SQLConf entries laid over it (VarkaSessionEmit), so the two compose. One
  // is laid over it unset too: on an x86 host of two long lanes zoneStepMask is false, and a
  // suite that wants the masked steps of a session there sets the configuration (VARKA-689).
  @volatile private var emitOptionsForTesting: VarkaEmitOptions = VarkaEmitOptions.DEFAULTS

  private[sql] def setEmitOptionsForTesting(options: VarkaEmitOptions): Unit = {
    emitOptionsForTesting = options
  }

  private[sql] def currentEmitOptions: VarkaEmitOptions = emitOptionsForTesting

  /**
   * The emit options a kernel is emitted with, given the session's emit settings
   * ([[VarkaSessionEmit]]): the test hook's options, with the session's laid over them. The one
   * place they are derived, because they are asked twice for every kernel - by the compiler,
   * which admits entries by whether the emitter serves them in bytes, and by the evaluator,
   * which emits them - and the two must agree, or the plan and the task could classify one
   * projection differently.
   */
  private[sql] def emitOptions(session: VarkaSessionEmit): VarkaEmitOptions =
    session.apply(currentEmitOptions)
}

private[sql] class VarkaColumnarToRowEvaluatorFactory(
    projectList: Seq[NamedExpression],
    childOutput: Seq[Attribute],
    offHeapColumnVectorEnabled: Boolean,
    classDumpDirectory: Option[String],
    numOutputRows: SQLMetric,
    numInputBatches: SQLMetric,
    varkaMetrics: VarkaExecMetrics,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.DEFAULTS,
    warmupEnabled: Boolean = false,
    readsArrowCache: Boolean = false,
    sessionTimeZone: String = "UTC",
    blockBytes: Int = VarkaBlockRowWriter.BLOCK_BYTES)
    extends PartitionEvaluatorFactory[ColumnarBatch, InternalRow] with Logging {

  override def createEvaluator(): PartitionEvaluator[ColumnarBatch, InternalRow] = {
    new VarkaColumnarToRowEvaluator
  }

  private class VarkaColumnarToRowEvaluator
      extends PartitionEvaluator[ColumnarBatch, InternalRow] {

    // The two projections that turn batch rows into rows: the standard per-row (Janino)
    // projection, used as the fallback over the input columns it references, read once per row
    // (`VarkaInputRows`), and the copy projection that converts the result batch to rows,
    // mirroring `ColumnarToRowEvaluatorFactory`.
    //
    // Both hand back their own `UnsafeRow`, rewritten on every call, and the rows are emitted as
    // they come - uncopied, exactly as `ColumnarToRowExec` emits them. A `.copy()` per row would
    // add an allocation plus a memcpy to the hot path for a guarantee this operator's consumers
    // do not get from the standard path either. The projected row holds its own bytes rather
    // than a view of the batch, so it also outlives the release of the kernel result batch it
    // came from.
    // All three projections are lazy: a task compiles only the ones its
    // batches actually take - `toRow` and `mergeProjection` on the kernel path where the block
    // writer cannot serve, `fallbackProjection` on the fallback path.
    private lazy val inputRows = new VarkaInputRows(projectList, childOutput)
    private lazy val fallbackProjection = UnsafeProjection.create(projectList, inputRows.attributes)
    private lazy val toRow = {
      val outputAttrs = projectList.map(_.toAttribute)
      UnsafeProjection.create(outputAttrs, outputAttrs)
    }

    private val kernels = new VarkaKernelEvaluator(
      projectList, childOutput, offHeapColumnVectorEnabled, "ProjectToRow",
      classDumpDirectory, varkaMetrics, sessionEmit, warmupEnabled, readsArrowCache,
      sessionTimeZone)

    // Writes the rows in place of `toRow` and `mergeProjection`, and hands them out uncopied too;
    // null where a type has no loop there, an entry is evaluated at the row, or a plain decimal
    // does not come from Spark's Arrow cache. Such a decimal's value can be out of its type's
    // range, on which Spark raises when it reads the row, and the writer copies bytes unchecked.
    private lazy val blockWriter: VarkaBlockRowWriter = {
      val merged = outputSpecs.zip(projectList).exists {
        case (_: ResidualOutput, _) => true
        case (_: ForwardedOutput, entry) =>
          !readsArrowCache && entry.dataType.isInstanceOf[DecimalType]
        case _ => false
      }
      if (merged) null else VarkaBlockRowWriter.of(projectList.map(_.dataType).toArray, blockBytes)
    }

    // Where each entry's values are; empty if no kernel was compiled, and then none has run.
    private lazy val outputSpecs: Array[VarkaOutputSpec] =
      kernels.partialPlan.toScala.toSeq.flatMap(_.specs.asScala).toArray

    // For the block writer, where each entry's column is: column `c` of the kernels' batch, or
    // column `-1 - c` of the input where that is negative. And the columns of the batch in hand.
    private lazy val blockSources: Array[Int] = {
      val partial = kernels.partialPlan.get
      outputSpecs.map {
        case plain: ForwardedOutput => -1 - plain.childOrdinal
        case computed => partial.columnIndex(computed).getAsInt
      }
    }
    private lazy val blockColumns = new Array[ColumnVector](blockSources.length)

    /**
     * Sets `blockColumns` for a batch; false where its rows are not the block writer's. A plain
     * column is asked about batch by batch, since the check that admits a batch to the kernels
     * looks only at the columns they read.
     */
    private def setBlockColumns(input: ColumnarBatch, fused: ColumnarBatch): Boolean = {
      var served = blockWriter != null
      var f = 0
      while (served && f < blockSources.length) {
        val source = blockSources(f)
        if (source >= 0) {
          blockColumns(f) = fused.column(source)
        } else {
          blockColumns(f) = input.column(-1 - source)
          served = blockWriter.reads(f, blockColumns(f), input.numRows())
        }
        f += 1
      }
      served
    }

    // Merge-at-row (see 2.3): for a projection with forwarded or residual entries the
    // kernels produce only the fused columns, and this projection - over the input row joined
    // with the fused-output row - reads fused values, copies forwarded ones and evaluates
    // residual expressions in the same per-row pass that produces the output row anyway.
    // The alternative (assembling a full output batch and reading it back) materialises the
    // residual columns into vectors for nothing; the head-to-head in `VARKA-12.md` 5
    // measured it at 0.5x-0.7x Janino end to end, which this shape recovers.
    // A projection with no residual entry comes this way only where the block writer does not
    // serve it, or not the batch in hand. None when every entry fuses in one kernel, each
    // at its own position: the fused batch is then the output, column for column.
    private lazy val mergeProjection: Option[UnsafeProjection] =
      kernels.partialPlan.toScala.flatMap { partial =>
        // Every entry the one kernel's, each at its own position: the fused batch is the output,
        // with at most a column past it. A nanosecond timestamp takes two of the kernel's columns,
        // so the entries after one are not at theirs. Several kernels lay their columns end to
        // end, kernel by kernel, which is not the projection's order, so without the block writer
        // they merge.
        val specs = partial.specs.asScala.toSeq
        if (specs.zipWithIndex.forall {
            case (f: FusedOutput, position) => f.fusedIndex == position
            case _ => false
          }) {
          None
        } else {
          val fusedAttrs = partial.kernels.asScala.flatMap(_.outputTypes.asScala).zipWithIndex.map {
            case (dataType, i) => AttributeReference(s"_varkaFused$i", dataType)()
          }
          val merged = specs.zip(projectList).map {
            case (spec @ (_: FusedOutput | _: KernelOutput), _) =>
              fusedAttrs(partial.columnIndex(spec).getAsInt)
            case (f: ForwardedOutput, _) => childOutput(f.childOrdinal)
            case (_: ResidualOutput, named) => named
            // scalac cannot check a match over a Java sealed interface for exhaustiveness, so a
            // new spec type is refused here by name rather than met as a MatchError.
            case (other, _) => throw VarkaErrors.illegalState(s"unknown output spec $other")
          }
          Some(UnsafeProjection.create(merged, childOutput ++ fusedAttrs))
        }
    }

    override def eval(
        partitionIndex: Int,
        inputs: Iterator[ColumnarBatch]*): Iterator[InternalRow] = {
      assert(inputs.length == 1)
      new Rows(inputs.head)
    }

    /**
     * The rows of the partition: one iterator over all its batches, since a chain of iterators
     * costs a row more than the kernel does (`VARKA-680-ROWS.md` 2.1).
     *
     * A row is valid until the next call of `next()`, as the standard transition's rows are. A
     * consumer may ask `hasNext` while it still reads the last row, so `hasNext` can pull and
     * compute the next batch but never writes a row: only `next()` does. A kernel batch is
     * released when its last row is written; the kernel evaluator's task-completion listener
     * closes it if the task stops reading early. A thread can outlive the task and read on. What
     * reads by address, the kernels in `serveBatch` and the block writer, is waited for by the
     * end of the task, before the scan frees the plain columns the writer reads too. After it the
     * rest of a kernel batch is an error, and a new batch takes the row path, no safer than
     * Spark's.
     */
    private final class Rows(inputs: Iterator[ColumnarBatch]) extends Iterator[InternalRow] {
      // The batch in hand: its rows, how many of them are written, the kernel's batch (null on the
      // fallback path), and what makes its next row, or null where `writer` does.
      private var total = 0
      private var written = 0
      private var fusedBatch: ColumnarBatch = _
      private var nextRow: () => InternalRow = _
      private var writer: VarkaBlockRowWriter = _

      // The block in hand: how many rows it holds, and how many of them are handed out.
      private var filled = 0
      private var handedOut = 0

      override def hasNext: Boolean = handedOut < filled || written < total || advance()

      override def next(): InternalRow = {
        if (!hasNext) {
          throw new NoSuchElementException("next on an exhausted row iterator")
        }
        if (handedOut == filled && nextRow == null) {
          val open = kernels.whileOpen { () =>
            filled = writer.fill(written, total)
            handedOut = 0
            wrote(filled)
          }
          if (!open) {
            throw VarkaErrors.illegalState("a kernel's rows are read after their task")
          }
        }
        if (handedOut < filled) {
          handedOut += 1
          writer.row(handedOut - 1)
        } else {
          val row = nextRow()
          wrote(1)
          row
        }
      }

      private def wrote(rows: Int): Unit = {
        written += rows
        if (written == total && fusedBatch != null) {
          kernels.release(fusedBatch)
          fusedBatch = null
        }
      }

      /** Takes the next input batch that has a row; whether there is one. */
      private def advance(): Boolean = {
        while (written == total && inputs.hasNext) {
          val input = inputs.next()
          numInputBatches += 1
          numOutputRows += input.numRows()
          // The evaluator's serveBatch runs the shared per-batch dispatch and cause accounting
          // (task-21 review, both passes) and routes every degradation to the fallback.
          kernels.serveBatch[Unit](input,
            () => {
              runKernels(input)
              VarkaExecMetrics.inc(varkaMetrics.varkaBatches)
            },
            () => fallback(input))
          written = 0
          total = input.numRows()
        }
        written < total
      }

      private def fallback(input: ColumnarBatch): Unit = {
        val rows = kernels.inputRows(input)
        nextRow = () => fallbackProjection(inputRows(rows.next()))
      }

      private def runKernels(input: ColumnarBatch): Unit = {
        val batch = kernels.projectFused(input)
        // The batch is registered, and everything below can still throw: `mergeProjection` and
        // `toRow` are lazy vals whose initialisers are Janino compiles. Unreleased, the batch would
        // stay until the task ended, and so would each later one, since a lazy val that throws runs
        // its initialiser again. `serveBatch` counts the failure and takes the row path.
        try {
          nextRow = if (setBlockColumns(input, batch)) {
            writer = blockWriter
            writer.begin(blockColumns, input.numRows())
            null
          } else {
            mergeProjection match {
              case Some(merge) =>
                val inputRows = kernels.inputRows(input)
                val fusedRows = batch.rowIterator()
                val joined = new JoinedRow
                () => merge(joined(inputRows.next(), fusedRows.next()))
              case None =>
                val copy = toRow
                val fusedRows = batch.rowIterator()
                () => copy(fusedRows.next())
            }
          }
        } catch {
          case e: Throwable =>
            kernels.release(batch)
            throw e
        }
        fusedBatch = batch
      }
    }
  }
}
