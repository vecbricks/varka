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
package org.apache.spark.sql.execution;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

import javax.annotation.Nullable;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.complex.StructVector;

import org.apache.spark.internal.SparkLogger;
import org.apache.spark.internal.SparkLoggerFactory;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection$;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaPredicate;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.SelectionVectorOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrorContext;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFallbackEvent;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemorySanitizer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemoryViolation;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSegments;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSelectionBitmap;
import org.apache.spark.sql.catalyst.types.DataTypeUtils$;
import org.apache.spark.sql.execution.varka.VarkaBatchLedger;
import org.apache.spark.sql.execution.varka.VarkaInputVectors;
import org.apache.spark.sql.execution.varka.VarkaKernelFailure;
import org.apache.spark.sql.execution.varka.VarkaKernelRunner;
import org.apache.spark.sql.execution.vectorized.OffHeapColumnVector;
import org.apache.spark.sql.execution.vectorized.OnHeapColumnVector;
import org.apache.spark.sql.execution.vectorized.WritableColumnVector;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * The kernel half of the Varka filter, for one partition: it runs the mask kernel - a fused loop
 * whose output roots are the predicate's condition, usually one root and several when the
 * predicate was split - over an Arrow-backed batch and hands back the selection bitmap, leaving
 * what to do with it (compact a fresh batch, or skip rows at the row boundary) to the exec node.
 * Shares every task-lifetime mechanism with the projection evaluator through
 * {@link VarkaEvaluatorBase}.
 *
 * <p>The condition must be fully fused: the columnar rule splits a mixed predicate and keeps the
 * residual conjuncts in a row {@code FilterExec} above, so a condition with residual conjuncts
 * reaching this evaluator would mean silently dropping them - the compile is therefore accepted
 * only when every conjunct fused, and anything else makes every batch take the caller's row
 * fallback.
 */
public class VarkaFilterEvaluator extends VarkaEvaluatorBase {

  private static final SparkLogger LOG = SparkLoggerFactory.getLogger(VarkaFilterEvaluator.class);

  private final Expression condition;
  private final boolean offHeapColumnVectorEnabled;

  private boolean compiledResolved;
  private CompiledVarkaPredicate compiled;
  private int[][] clauses;

  // The selection buffer, one whole-word bitmap per kernel output, reused across batches and
  // grown on demand; released by the task-completion listener before the allocator closes. The
  // kernel writes the leading (len + 7) / 8 bytes of each bitmap itself, so a stale tail from a
  // longer earlier batch is never read - the bitmap readers stop at len bits. Two facts keep that
  // true which stopped the driver from zeroing the validity of an output its bitmap pass serves: a
  // filter's roots are conditions, which the pass never serves, so this buffer is still zeroed by
  // the driver; and every pass arm writes exactly (len + 7) / 8 bytes anyway.
  private ArrowBuf maskBuf;

  // The generic-column compaction machinery, rebuilt only when the set of generic positions
  // changes (in practice once per partition: which columns take the fixed-width Arrow copy is a
  // property of the child's batch layout, not of the row values). Building an UnsafeProjection
  // per batch would put a Janino compile on the per-batch path.
  private int[] genericPositions;
  private StructType genericSchema;
  private UnsafeProjection genericProjection;
  private RowToColumnConverter genericConverter;

  public VarkaFilterEvaluator(
      Expression condition,
      Seq<Attribute> childOutput,
      boolean offHeapColumnVectorEnabled,
      String operatorName,
      Option<String> classDumpDirectory,
      VarkaExecMetrics metrics,
      VarkaSessionEmit sessionEmit,
      boolean warmupEnabled,
      boolean readsArrowCache) {
    super(childOutput, operatorName, classDumpDirectory, metrics, sessionEmit, warmupEnabled,
        readsArrowCache);
    this.condition = condition;
    this.offHeapColumnVectorEnabled = offHeapColumnVectorEnabled;
  }

  /**
   * The defaults a suite or diagnostic builds with: no class dump, no metrics, no warm-up, and
   * the input's rows read as they are.
   */
  public VarkaFilterEvaluator(
      Expression condition, Seq<Attribute> childOutput, boolean offHeapColumnVectorEnabled,
      String operatorName) {
    this(condition, childOutput, offHeapColumnVectorEnabled, operatorName, Option.empty(),
        VarkaExecMetrics.NONE, VarkaSessionEmit.DEFAULTS, false, false);
  }

  private CompiledVarkaPredicate predicate() {
    if (!compiledResolved) {
      Optional<CompiledVarkaPredicate> all =
          VarkaExpressionCompiler.compilePredicate(condition, childAttributes(), emitOptions(),
              admission());
      if (all.isPresent() && all.get().residualConjuncts().isEmpty()) {
        compiled = all.get();
        List<List<Integer>> byClause = compiled.clauses();
        clauses = new int[byClause.size()][];
        for (int c = 0; c < clauses.length; c++) {
          List<Integer> outputs = byClause.get(c);
          clauses[c] = new int[outputs.size()];
          for (int k = 0; k < clauses[c].length; k++) {
            clauses[c][k] = outputs.get(k);
          }
        }
        // The account for a filter, once per task at debug level.
        if (LOG.isDebugEnabled()) {
          LOG.debug("Varka " + evaluatorOperator() + " fusion: "
              + String.join("; ", CollectionConverters.asJava(
                  VarkaFusionReport.predicateLines(condition, childAttributes(), emitOptions(),
                      admission()))));
        }
      }
      compiledResolved = true;
    }
    return compiled;
  }

  @Override
  protected Optional<CompiledVarkaProjection> fusedPlan() {
    return Optional.ofNullable(predicate()).map(CompiledVarkaPredicate::fused);
  }

  @Override
  protected Iterator<String> identityEntries() {
    return List.of(condition.toString()).iterator();
  }

  @Override
  protected void onTaskCleanup() {
    // Clear the field before closing, as the scratch release does: a throw from close() must not
    // leave a released buffer referenced for a later maskBuffer to size itself against.
    ArrowBuf buf = maskBuf;
    maskBuf = null;
    if (buf != null) {
      buf.close();
    }
  }

  private ArrowBuf maskBuffer(long needed) {
    if (maskBuf == null || maskBuf.capacity() < needed) {
      // Allocate before closing: a transient allocation failure then costs nothing at all, and
      // the evaluator keeps the buffer it had.
      // Room for the sanitizer's canary past the bitmaps, when it is on.
      long room = VarkaMemorySanitizer.ENABLED ? VarkaMemorySanitizer.CANARY_BYTES : 0;
      ArrowBuf fresh = taskAllocator().buffer(needed + room);
      ArrowBuf old = maskBuf;
      maskBuf = fresh;
      if (old != null) {
        old.close();
      }
    }
    return maskBuf;
  }

  /**
   * Runs the mask kernel over the input batch and returns its selection. Callers must have asked
   * {@link #canRun} first, must treat a throw as "this batch could not be served", and must finish
   * reading the bitmap before the next call - the buffer is task state, not batch state, which is
   * safe under the nodes' one-batch-at-a-time iteration and allocates nothing per batch.
   */
  public VarkaSelection filterMask(ColumnarBatch input) {
    int len = input.numRows();
    VarkaKernelRunner runner = batchRunner(input);
    CompiledVarkaPredicate predicate = predicate();
    // The memory sanitizer's window: the bitmaps' buffer is registered below, and the mapping of
    // it after the kernel runs is checked against its real capacity.
    VarkaMemorySanitizer.begin();
    try {
      runner.fill(input, len);
      // One bitmap per output, whole words each, output 0's first. A mask output's data slot is
      // unused by contract (the emitted body never touches it); its validity slot receives its
      // selection bitmap.
      int outputs = predicate.fused().outputs().size();
      long stride = ((len + 63) / 64) * 8L;
      ArrowBuf buf = maskBuffer(stride * outputs);
      if (VarkaMemorySanitizer.ENABLED) {
        VarkaMemorySanitizer.guard("selection bitmaps", 0, buf, stride * outputs);
      }
      for (int o = 0; o < outputs; o++) {
        runner.dstData[o] = 0L;
        runner.dstWidth[o] = 0;
        runner.dstValidity[o] = buf.memoryAddress() + o * stride;
      }
      runner.invoke(len);
      MemorySegment base = VarkaSegments.map(buf.memoryAddress(), stride * outputs);
      if (outputs > 1) {
        // A split predicate (see CompiledVarkaPredicate.clauses): each clause's partial roots OR
        // into its first bitmap, and the clauses AND into output 0's, which the first clause
        // starts with.
        for (int[] clause : clauses) {
          for (int k = 1; k < clause.length; k++) {
            VarkaSelectionBitmap.orInto(
                base.asSlice(clause[0] * stride, stride), base.asSlice(clause[k] * stride, stride),
                len);
          }
        }
        for (int c = 1; c < clauses.length; c++) {
          VarkaSelectionBitmap.andInto(
              base.asSlice(0, stride), base.asSlice(clauses[c][0] * stride, stride), len);
        }
      }
      // Output 0's whole-word bitmap: countSet reads it a word at a time, the last word included.
      MemorySegment mask = base.asSlice(0, stride);
      return new VarkaSelection(mask, VarkaSelectionBitmap.countSet(mask, len));
    } catch (VarkaKernelFailure e) {
      // As the projection's runKernel does (VARKA-315): the file, then the failure unchanged.
      reproduceKernelFailure(VarkaFallbackEvent.KERNEL_FAILURE, e.getCause(), runner, input, len,
          true);
      throw e;
    } catch (VarkaMemoryViolation e) {
      reproduceKernelFailure(VarkaErrorContext.MEMORY_VIOLATION, e, runner, input, len, true);
      throw e;
    } finally {
      VarkaMemorySanitizer.end();
    }
  }

  private void genericMachinery(int[] positions) {
    if (!Arrays.equals(positions, genericPositions)) {
      genericPositions = positions;
      var attrs = new ArrayList<Attribute>();
      for (int position : positions) {
        attrs.add(childAttributes().apply(position));
      }
      Seq<Attribute> attributes = CollectionConverters.asScala(attrs).toSeq();
      genericSchema = DataTypeUtils$.MODULE$.fromAttributes(attributes);
      genericProjection = UnsafeProjection$.MODULE$.create(
          expressions(attributes), childAttributes());
      genericConverter = VarkaRowToColumn.apply(genericSchema);
    }
  }

  // Safe: Scala's Seq is covariant and immutable, so a Seq of a subtype already is a
  // Seq<Expression>; only Java's view of its type parameter needs the cast.
  @SuppressWarnings("unchecked")
  private static Seq<Expression> expressions(Seq<? extends Expression> items) {
    return (Seq<Expression>) (Seq<?>) items;
  }

  /**
   * Runs the mask kernel and compacts the selected rows into a fresh output batch - the columnar
   * filter's whole batch path, and the v1 selected-batch contract: the batch that leaves the
   * <em>compacting</em> path is an ordinary dense batch, so every consumer's invariants hold
   * unchanged - {@code canRun}'s valueCount-equals-numRows check included, which is what lets a
   * Varka projection stack right on top. The {@code count == len} forwarding path below makes a
   * narrower promise: the child's columns pass through exactly as they arrived, normalized only as
   * much as the child normalized them - {@code canRun} vets the plan-referenced columns per batch,
   * so an unreferenced column could in principle arrive non-Arrow or short and leave the same way.
   * Sound today because a stacked Varka node runs its own per-batch {@code canRun} and falls back
   * on what it cannot serve; it just means the forwarding path relies on the downstream gate
   * rather than on this method's output shape.
   *
   * <p>Columns whose input is a fixed-width Arrow vector with exactly the batch's rows compact by a
   * typed copy into a fresh Arrow vector of the same type (keeping them kernel-servable upstream
   * of the next Varka node), by {@link SelectionVectorOps} where it has the width. So does the
   * struct of a nanosecond timestamp, into a struct of the same field. Every other column goes
   * through one per-row pass with the standard row-to-column converter, the same machinery as the
   * projection residuals.
   *
   * <p>Two selectivity extremes skip that work entirely. At {@code count == len} nothing has to be
   * shortened, and a vector that does not have to be shortened does not have to be copied, so the
   * child's columns are forwarded: a compacting filter owns every output column only where the
   * compaction is real. At {@code count == 0} the per-row scans are
   * skipped - they are O(len) either way today, which is why the 0%-selected rung is the weakest of
   * the committed ladder.
   */
  public ColumnarBatch filterCompact(ColumnarBatch input) {
    VarkaSelection selection = filterMask(input);
    int len = input.numRows();
    int count = selection.count();
    int width = childAttributes().size();
    if (count == len) {
      // Every row survives: forward the child's columns rather than copy them. The ownership
      // contract carries this by itself - trackOwned is told the batch owns nothing, so release()
      // leaves each vector to the input batch it came from, exactly as the projection node's
      // forwarding does. Sound under the one-batch-at-a-time discipline both filter nodes run:
      // the output batch is released before the next input is requested.
      var forwarded = new ColumnVector[width];
      for (int j = 0; j < width; j++) {
        forwarded[j] = input.column(j);
      }
      var batch = new ColumnarBatch(forwarded);
      batch.setNumRows(count);
      trackOwned(batch, VarkaBatchLedger.NO_VECTORS);
      return batch;
    }
    var owned = new ArrayList<ColumnVector>();
    try {
      var columns = new ColumnVector[width];
      var generic = new int[width];
      int genericCount = 0;
      for (int j = 0; j < width; j++) {
        if (input.column(j) instanceof ArrowColumnVector acv
            && acv.getValueVector() instanceof BaseFixedWidthVector src
            && src.getValueCount() == len) {
          // getTransferPair conjures an empty vector of the source's own type, so these two copies
          // serve every fixed-width Arrow type. It takes the source's field, whose metadata can be
          // part of the type: a UUID may be a 16-byte binary that only a tag tells from any other.
          var dst = (BaseFixedWidthVector) src.getTransferPair(src.getField(), taskAllocator())
              .getTo();
          columns[j] = copiesWidth(src)
              ? compactWidth(dst, src, selection, len, count, owned)
              : compactByRow(dst, src, selection, len, count, owned);
        } else if (input.column(j) instanceof ArrowColumnVector acv
            && VarkaInputVectors.isNanosStruct(acv.getValueVector(), len)) {
          columns[j] = compactNanos(
              (StructVector) acv.getValueVector(), selection, len, count, owned);
        } else {
          generic[genericCount++] = j;
        }
      }
      if (genericCount > 0) {
        compactGeneric(input, columns, Arrays.copyOf(generic, genericCount), selection, count,
            owned);
      }
      var batch = new ColumnarBatch(columns);
      batch.setNumRows(count);
      trackOwned(batch, owned.toArray(new ColumnVector[0]));
      return batch;
    } catch (Throwable e) {
      closeAllQuietly(owned, "a Varka output vector after a failed projection");
      throw e;
    }
  }

  /** The columns with no typed copy, through one per-row pass over the selected rows. */
  private void compactGeneric(ColumnarBatch input, ColumnVector[] columns, int[] positions,
      VarkaSelection selection, int count, List<ColumnVector> owned) {
    genericMachinery(positions);
    int rows = Math.max(count, 1);
    WritableColumnVector[] vectors = offHeapColumnVectorEnabled
        ? OffHeapColumnVector.allocateColumns(rows, genericSchema)
        : OnHeapColumnVector.allocateColumns(rows, genericSchema);
    owned.addAll(Arrays.asList(vectors));
    if (count > 0) {
      Iterator<InternalRow> source = inputRows(input);
      int i = 0;
      while (source.hasNext()) {
        InternalRow row = source.next();
        if (VarkaSelectionBitmap.isSet(selection.mask(), i)) {
          genericConverter.convert(genericProjection.apply(row), vectors);
        }
        i++;
      }
    }
    for (int k = 0; k < positions.length; k++) {
      columns[positions[k]] = vectors[k];
    }
  }

  /**
   * Whether {@link #compactWidth} copies the vector's values. Arrow gives a bitmap the width 0, so
   * that one is asked for by its class.
   */
  private static boolean copiesWidth(BaseFixedWidthVector src) {
    int width = src.getTypeWidth();
    return width == SelectionVectorOps.BIT_WIDTH
        ? src instanceof BitVector
        : width == 4 || width == 8 || SelectionVectorOps.copiesFixed(width);
  }

  /** The rows past {@code count} a copy of values of {@code width} bytes may store to. */
  private static int slack(int width) {
    return switch (width) {
      case 4 -> SelectionVectorOps.intLanes();
      case 8 -> SelectionVectorOps.longLanes();
      default -> 0;
    };
  }

  /**
   * The compaction of fixed-width Arrow vectors of 4 bytes a value ({@code compactInts}), of 8
   * ({@code compactLongs}), and of one bit, 1, 2 or 16 bytes ({@code compactFixed}); every other
   * width keeps the copy of a row at a time below. It is a width check rather than a type check on
   * purpose: the copy moves bits, so it serves any Arrow type of the right width.
   *
   * <p>For the first two the destination is allocated with one whole lane group of slack past
   * {@code count} so that {@link SelectionVectorOps} can store unmasked - a masked store costs
   * 2.3x-2.9x and this would otherwise pay one per lane group - and {@code setValueCount(count)}
   * afterwards is what makes the slack invisible to every consumer.
   */
  private ColumnVector compactWidth(BaseFixedWidthVector dst, BaseFixedWidthVector src,
      VarkaSelection selection, int len, int count, List<ColumnVector> owned) {
    int width = src.getTypeWidth();
    try {
      dst.allocateNew(Math.max(count + slack(width), 1));
    } catch (Throwable e) {
      closeQuietly(dst, "a Varka compaction vector after a failed allocation");
      throw e;
    }
    var wrapped = new VarkaOwnedArrowColumnVector(dst);
    owned.add(wrapped);
    if (count > 0) {
      copyValues(width, src.getDataBuffer(),
          src.getNullCount() > 0 ? src.getValidityBuffer() : null,
          dst.getDataBuffer(), dst.getValidityBuffer(), selection, len, count);
    }
    dst.setValueCount(count);
    return wrapped;
  }

  /**
   * The selected rows of {@code srcData}, values of {@code width} bytes, to the front of
   * {@code dstData}, and their validity to {@code dstValidity}. The source's validity is null
   * where no row is null.
   */
  private static void copyValues(int width, ArrowBuf srcData, @Nullable ArrowBuf srcValidity,
      ArrowBuf dstData, ArrowBuf dstValidity, VarkaSelection selection, int len, int count) {
    boolean hasNulls = srcValidity != null;
    // The memory sanitizer's window for the compaction, over its own four buffers.
    VarkaMemorySanitizer.begin();
    try {
      if (VarkaMemorySanitizer.ENABLED) {
        VarkaMemorySanitizer.register("compaction source data", 0, srcData);
        if (hasNulls) {
          VarkaMemorySanitizer.register("compaction source validity", 0, srcValidity);
        }
        VarkaMemorySanitizer.register("compaction output data", 0, dstData);
        VarkaMemorySanitizer.register("compaction output validity", 0, dstValidity);
      }
      long validity = hasNulls ? srcValidity.memoryAddress() : 0L;
      switch (width) {
        case 4 -> SelectionVectorOps.compactInts(srcData.memoryAddress(), validity, hasNulls,
            selection.mask(), len, count, dstData.memoryAddress(), dstData.capacity(),
            dstValidity.memoryAddress(), dstValidity.capacity());
        case 8 -> SelectionVectorOps.compactLongs(srcData.memoryAddress(), validity, hasNulls,
            selection.mask(), len, count, dstData.memoryAddress(), dstData.capacity(),
            dstValidity.memoryAddress(), dstValidity.capacity());
        default -> SelectionVectorOps.compactFixed(width, srcData.memoryAddress(), validity,
            hasNulls, selection.mask(), len, count, dstData.memoryAddress(), dstData.capacity(),
            dstValidity.memoryAddress(), dstValidity.capacity());
      }
    } finally {
      VarkaMemorySanitizer.end();
    }
  }

  /**
   * Allocates {@code dst} for {@code count} rows, copies the selected rows from {@code src}, and
   * wraps it; the vector joins {@code owned} as soon as it can leak.
   */
  private ColumnVector compactByRow(BaseFixedWidthVector dst, BaseFixedWidthVector src,
      VarkaSelection selection, int len, int count, List<ColumnVector> owned) {
    try {
      dst.allocateNew(Math.max(count, 1));
    } catch (Throwable e) {
      closeQuietly(dst, "a Varka compaction vector after a failed allocation");
      throw e;
    }
    var wrapped = new VarkaOwnedArrowColumnVector(dst);
    owned.add(wrapped);
    // Nothing selected means nothing to scan for: the bitmap walk below is O(len) whatever it
    // finds, and at 0% selectivity that walk was the whole cost of the column.
    if (count > 0) {
      int pos = 0;
      for (int i = 0; i < len; i++) {
        if (VarkaSelectionBitmap.isSet(selection.mask(), i)) {
          dst.copyFromSafe(i, pos, src);
          pos++;
        }
      }
    }
    dst.setValueCount(count);
    return wrapped;
  }

  /**
   * {@link #compactWidth} for the struct of a nanosecond timestamp. The microseconds are copied as
   * a bigint column is, under the struct's own bitmap, and the nanoseconds a kept row at a time;
   * the bitmap that the first copy makes is the struct's and both inner vectors'. The source's
   * inner bitmaps are not read, since they may call a row valid that the struct says is null. The
   * new vector is made of the source's field, whose tag is what the next Varka node and Spark's
   * reader know the type by.
   */
  private ColumnVector compactNanos(StructVector src, VarkaSelection selection, int len, int count,
      List<ColumnVector> owned) {
    var dst = (StructVector) src.getField().createVector(taskAllocator());
    try {
      dst.setInitialCapacity(count + SelectionVectorOps.longLanes());
      dst.allocateNew();
    } catch (Throwable e) {
      closeQuietly(dst, "a Varka compaction vector after a failed allocation");
      throw e;
    }
    var wrapped = new VarkaOwnedArrowColumnVector(dst);
    owned.add(wrapped);
    if (count > 0) {
      var dstMicros = (BigIntVector) dst.getChildByOrdinal(0);
      ArrowBuf validity = dst.getValidityBuffer();
      copyValues(8, src.getChildByOrdinal(0).getDataBuffer(),
          src.getNullCount() > 0 ? src.getValidityBuffer() : null, dstMicros.getDataBuffer(),
          validity, selection, len, count);
      var dstNanos = (SmallIntVector) dst.getChildByOrdinal(1);
      ArrowBuf from = src.getChildByOrdinal(1).getDataBuffer();
      ArrowBuf to = dstNanos.getDataBuffer();
      long pos = 0;
      for (int first = 0; first < len; first += Long.SIZE) {
        long kept = VarkaSelectionBitmap.word(selection.mask(), first, len);
        for (; kept != 0; kept &= kept - 1) {
          long row = (long) first + Long.numberOfTrailingZeros(kept);
          to.setShort(pos++ * SmallIntVector.TYPE_WIDTH,
              from.getShort(row * SmallIntVector.TYPE_WIDTH));
        }
      }
      long bytes = (count + 7) / 8L;
      dstMicros.getValidityBuffer().setBytes(0, validity, 0, bytes);
      dstNanos.getValidityBuffer().setBytes(0, validity, 0, bytes);
    }
    dst.setValueCount(count);
    return wrapped;
  }
}
