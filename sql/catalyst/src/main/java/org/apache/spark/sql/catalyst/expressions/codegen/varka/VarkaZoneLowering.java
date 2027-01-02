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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.*;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorWalk.*;

import java.lang.classfile.CodeBuilder;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The lowerings of the time zone nodes. Their offsets are batch arguments, which the body loads
 * into long locals beside its literals ({@code VarkaBodyEmitter.emitBatchArgs}) and which stay
 * scalars here: a broadcast vector kept across the loop would hold a register. A zone's table is
 * the exception: no local holds any of it, and {@link #emitBucket} and {@link #emitGather} read it
 * from the array.
 */
final class VarkaZoneLowering {

  /**
   * The widest range of instants, greatest less least in microseconds, over which a step with no
   * mask ({@link #emitSign}) is exact: about 292,000 years. Its sign word is the compare exactly
   * where {@code at - 1 - x} is a long, and it is one while the batch's span is. The offset's bound
   * on each instant does not give that. {@code zone_step.smt2} proves it. A wider batch with a
   * change in it is declined ({@link VarkaBatchArgs#dataOf}), and so is one of local times wider
   * than {@link VarkaBatchArgs#LOCAL_MAX_SPAN}, a window of which may start before the batch does.
   */
  static final long STEP_NO_MASK_MAX_SPAN = Long.MAX_VALUE;

  private VarkaZoneLowering() {
  }

  /** What a group pays for a local time it loads: one vector operation. */
  static final int LOAD_WEIGHT = 1;

  /**
   * Whether a local time that several loop methods read is kept in the scratch ({@link
   * Analysis#storedLocals}): under the option, with a zone's table, where the methods are split by
   * the byte budget, as for a calendar prefix. Steps are as cheap to take again.
   */
  static boolean storesLocals(VarkaEmitOptions options) {
    return options.materializeZoneLocal() && options.methodByteBudget() > 0
        && VarkaZoneLadder.emitted(options) == ZoneForm.TABLE;
  }

  /** Whether the steps of a zone node are written with no mask ({@link #emitSign}). */
  private static boolean noMask(VarkaEmitOptions options) {
    return !options.zoneStepMask();
  }

  /**
   * {@code ToLocal}: the instant plus the offset that holds at it, which is the batch's first
   * offset changed by each step whose instant the lane has reached. The steps compare the
   * instant, never the local time. No add wraps on a live row, as the caller declines a batch
   * within an offset of either end of a long, so no live row reaches a step to spare either
   * ({@link VarkaBatchArgs#NEVER}).
   */
  static void emitToLocal(CodeBuilder cb, ToLocal n, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    if (VarkaZoneLadder.emitted(analysis.options) == ZoneForm.TABLE) {
      emitToLocalTable(cb, n, dense, analysis, s, computed);
      return;
    }
    int[] args = argLocals(s, n);
    emitValue(cb, n.instant(), dense, analysis, s, computed);
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    if (VarkaZoneLadder.emitted(analysis.options).steps() == 0) {
      cb.lload(args[0]);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);
      return;
    }
    int[] tmp = vectorLocals(s, n);
    if (noMask(analysis.options)) {
      emitToLocalNoMask(cb, lane, tmp[0], args);
      return;
    }
    switch (analysis.options.zoneStep()) {
      case BLEND -> {
        cb.astore(tmp[0]);
        emitOffset(cb, n, lane, tmp[0], 0, args, analysis, s);
        cb.aload(tmp[0]);
        cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
      }
      case MASKED_ADD -> {
        cb.dup();
        cb.astore(tmp[0]);
        cb.lload(args[0]);
        cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);           // [local]
        for (int at = 1; at < args.length; at += 2) {
          cb.lload(args[at + 1]);
          emitReached(cb, lane, tmp[0], args[at]);                       // [local, delta, mask]
          cb.invokevirtual(lane.vector, "add", lane.lanewiseVIMasked);
        }
      }
    }
  }

  /**
   * The steps of {@link #emitToLocal} for a host with no instruction for a mask, the instant on
   * the stack: each adds its difference under the sign word of {@link #emitSign}.
   */
  private static void emitToLocalNoMask(CodeBuilder cb, Lane lane, int notX, int[] args) {
    emitComplement(cb, lane, notX);
    cb.lload(args[0]);
    cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);               // [local]
    for (int at = 1; at < args.length; at += 2) {
      emitSign(cb, lane, notX, args[at]);
      emitUnderSign(cb, lane, args[at + 1]);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
    }
  }

  /** {@code [x] -> [x]}: keeps {@code ~x} in local {@code notX}, for {@link #emitSign}. */
  private static void emitComplement(CodeBuilder cb, Lane lane, int notX) {
    cb.dup();
    cb.getstatic(VECTOR_OPERATORS, "NOT", VO_UNARY);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseUnary());
    cb.astore(notX);
  }

  /**
   * Pushes the sign word of {@code at - (x + 1)}, which is -1 where {@code x} has reached
   * {@code at} and 0 elsewhere, as long as that difference is a long:
   * {@link #STEP_NO_MASK_MAX_SPAN}. {@code -(x + 1)} is {@code ~x}, in local {@code notX}. The
   * threshold of a step to spare gives either word, so what is taken under it must be 0.
   */
  private static void emitSign(CodeBuilder cb, Lane lane, int notX, int at) {
    cb.aload(notX);
    cb.lload(at);
    cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);
    emitSignWord(cb, lane);
  }

  /** {@code [v] -> [v >> 63]}: -1 in a negative lane and 0 in any other. */
  private static void emitSignWord(CodeBuilder cb, Lane lane) {
    cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
    lane.pushScalar(cb, Long.SIZE - 1);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
  }

  /** {@code [sign] -> [value]}: the long in local {@code value} where the sign word is -1. */
  private static void emitUnderSign(CodeBuilder cb, Lane lane, int value) {
    cb.lload(value);
    cb.invokevirtual(lane.vector, "and", lane.lanewiseVI);
  }

  /**
   * {@code ToLocal} by its zone's table ({@link VarkaZoneTable}): each lane takes the offset before
   * or after its bucket's change. One of {@link Analysis#storedLocals} is stored where the first
   * group has computed it, and loaded in every later group, which then visits the operand for its
   * validity word alone ({@link Slots#visitsLoadedDate}).
   */
  private static void emitToLocalTable(CodeBuilder cb, ToLocal n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    Analysis.StoredLocal stored = analysis.storedLocals.get(n);
    if (Slots.loadsLocal(analysis, s.group, n)) {
      if (Slots.visitsLoadedDate(dense, s, n.instant())) {
        emitValue(cb, n.instant(), dense, analysis, s, computed);
        cb.pop();
      }
      line(cb, analysis, n);
      emitLocalLoad(cb, analysis.planeOf(stored), analysis, s);
      analysis.reach(VarkaEmitMechanism.LOCAL_LOADED);
      return;
    }
    int instant = vectorLocals(s, n)[0];
    emitValue(cb, n.instant(), dense, analysis, s, computed);
    line(cb, analysis, n);
    int table = emitBucket(cb, n, instant, analysis, s);
    emitBucketOffset(cb, n, table, instant, analysis, s);
    cb.aload(instant);
    cb.invokevirtual(LONG_VECTOR, "add", Lane.LONG.lanewiseVV);
    if (stored != null && s.storedLocals.add(n)) {
      emitLocalStore(cb, analysis.planeOf(stored), analysis, s);
      analysis.reach(VarkaEmitMechanism.LOCAL_STORED);
    }
  }

  /**
   * {@code [local] -> [local]}: stores the lane group's local times to {@code plane} of the
   * scratch, in the epilogue only its rows, as a partial group's other lanes lie past the plane.
   */
  private static void emitLocalStore(CodeBuilder cb, int plane, Analysis analysis, Slots s) {
    cb.dup();
    cb.aload(s.scratchSeg);
    VarkaChronoLowering.emitScratchOffset(cb, s, plane);
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    if (s.epilogue) {
      cb.aload(s.epilogueMask());
      emitMaskToLane(cb, Lane.LONG, analysis);
      cb.invokevirtual(LONG_VECTOR, "intoMemorySegment", Lane.LONG.intoMemorySegmentMasked);
    } else {
      cb.invokevirtual(LONG_VECTOR, "intoMemorySegment", Lane.LONG.intoMemorySegmentDense);
    }
  }

  /** {@code [] -> [local]}: loads what {@link #emitLocalStore} stored for these rows. */
  private static void emitLocalLoad(CodeBuilder cb, int plane, Analysis analysis, Slots s) {
    cb.aload(s.species(Lane.LONG));
    cb.aload(s.scratchSeg);
    VarkaChronoLowering.emitScratchOffset(cb, s, plane);
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    if (s.epilogue) {
      cb.aload(s.epilogueMask());
      emitMaskToLane(cb, Lane.LONG, analysis);
      cb.invokestatic(LONG_VECTOR, "fromMemorySegment", Lane.LONG.fromMemorySegmentMasked);
    } else {
      cb.invokestatic(LONG_VECTOR, "fromMemorySegment", Lane.LONG.fromMemorySegmentDense);
    }
  }

  /**
   * {@code [value] -> []}: keeps the value of {@code n}'s operand in local {@code x}, and sees to
   * the index of each lane's bucket for {@link #emitGather}. Over a plain column the indices are
   * there already ({@link #readsIndexMap}); else they are worked out here, one lane group's at a
   * time, and stored in the body's spill. Returns where the table of {@code n}'s zone starts, the
   * first index of the node's program.
   */
  private static int emitBucket(CodeBuilder cb, Zoned n, int x, Analysis analysis, Slots s) {
    VarkaBatchArgs.Program program = analysis.programOf.get(n);
    if (program == null) {
      throw VarkaErrors.illegalState("a zone node with no batch arguments planned: " + n);
    }
    if (readsIndexMap(n, analysis.options)) {
      cb.astore(x);
    } else {
      cb.dup();
      cb.astore(x);
      emitIndices(cb, analysis, s);
    }
    return program.first();
  }

  /**
   * Whether {@code node}'s gathers take their indices from the batch's index map
   * ({@link VarkaZoneIndexMap}): under a table, where its operand is a column.
   */
  static boolean readsIndexMap(Zoned node, VarkaEmitOptions options) {
    return VarkaZoneLadder.emitted(options) == ZoneForm.TABLE
        && options.zoneIndex() == ZoneIndex.MAP && VarkaBatchArgs.operandColumn(node) >= 0;
  }

  /**
   * {@code [values] -> []}: stores where each lane's bucket starts in a table to the spill.
   *
   * <p>The clamp keeps the index of any long inside the table, so a lane that is not live reads
   * some bucket and nothing past them. It follows the cast to an int, as AVX2 has a minimum of ints
   * and none of longs; {@code zone_bucket.smt2} has the proof that the cast loses nothing.
   */
  private static void emitIndices(CodeBuilder cb, Analysis analysis, Slots s) {
    cb.loadConstant(VarkaZoneTable.ORIGIN);
    cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVI);
    emitShift(cb, "LSHR", VarkaZoneTable.SHIFT);
    emitShapeConversion(cb, Lane.LONG, Lane.INT, analysis);              // [bucket as ints]
    cb.loadConstant(VarkaZoneTable.BUCKETS - 1);
    cb.invokevirtual(INT_VECTOR, "min", Lane.INT.lanewiseVI);
    cb.getstatic(VECTOR_OPERATORS, "LSHL", VO_BINARY);
    cb.loadConstant(1);
    cb.invokevirtual(INT_VECTOR, "lanewise", Lane.INT.integral().lanewiseBinaryI());
    cb.aload(s.lookupSpill);
    cb.loadConstant(0);
    cb.invokevirtual(INT_VECTOR, "intoArray", INT_INTO_ARRAY);
  }

  /**
   * Pushes the offset after the change of each lane's bucket where the value in local {@code x} has
   * reached the bucket's first long, and the offset before it elsewhere, by two gathers.
   */
  private static void emitBucketOffset(CodeBuilder cb, Zoned n, int table, int x,
      Analysis analysis, Slots s) {
    emitGather(cb, n, table + 1, analysis, s);                           // [offsets]
    cb.dup();
    emitShift(cb, "LSHR", Integer.SIZE);
    cb.swap();                                                           // [before, offsets]
    cb.aload(x);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    emitGather(cb, n, table, analysis, s);
    cb.invokevirtual(LONG_VECTOR, "compare", Lane.LONG.compareVV);       // [before, offsets, mask]
    cb.invokevirtual(LONG_VECTOR, "blend", Lane.LONG.blend);
    // The chosen half goes to the top, and back down as far as its unit leaves it.
    emitShift(cb, "LSHL", Integer.SIZE);
    emitShift(cb, "ASHR", Integer.SIZE - VarkaZoneTable.UNIT_SHIFT);
  }

  /**
   * Gathers what each lane's bucket of a table of local times holds into locals: the offsets before
   * and after its change in microseconds, and the end of the change's window.
   */
  private static void emitWindow(CodeBuilder cb, Zoned n, int table, int before, int after,
      int end, Analysis analysis, Slots s) {
    emitGather(cb, n, table + 1, analysis, s);
    cb.dup();
    emitShift(cb, "ASHR", Integer.SIZE);
    emitShift(cb, "LSHL", VarkaZoneTable.UNIT_SHIFT);
    cb.astore(before);
    emitShift(cb, "LSHL", Integer.SIZE);
    emitShift(cb, "ASHR", Integer.SIZE - VarkaZoneTable.UNIT_SHIFT);
    cb.astore(after);
    emitGather(cb, n, table, analysis, s);
    cb.astore(end);
  }

  /** Pushes {@code end - max(greater - lesser, 0)}, all three in locals. */
  private static void emitWindowStart(CodeBuilder cb, int end, int greater, int lesser) {
    cb.aload(end);
    cb.aload(greater);
    cb.aload(lesser);
    cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);
    cb.loadConstant(0L);
    cb.invokevirtual(LONG_VECTOR, "max", Lane.LONG.lanewiseVI);
    cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);
  }

  /**
   * {@code [local] -> [instant]}: {@code ToInstant} by its zone's table of local times, each lane
   * as {@link VarkaZoneTable#toInstant} has it.
   */
  private static void emitToInstantTable(CodeBuilder cb, ToInstant n, Analysis analysis, Slots s) {
    int[] tmp = vectorLocals(s, n);
    int local = tmp[0];
    int table = emitBucket(cb, n, local, analysis, s);
    switch (n.rule()) {
      case EARLIER -> {
        cb.aload(local);
        emitBucketOffset(cb, n, table, local, analysis, s);
        cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);
      }
      case GAP_END -> {
        int before = tmp[1];
        int after = tmp[2];
        int end = tmp[3];
        emitWindow(cb, n, table, before, after, end, analysis, s);
        // Before the window's end, a time in a gap is cut to the gap's start.
        cb.aload(local);
        emitWindowStart(cb, end, after, before);
        cb.invokevirtual(LONG_VECTOR, "min", Lane.LONG.lanewiseVV);
        cb.aload(before);
        cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);
        cb.aload(local);
        cb.aload(after);
        cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);
        emitReachedLane(cb, local, end);                                 // [until, from, mask]
        cb.invokevirtual(LONG_VECTOR, "blend", Lane.LONG.blend);
      }
    }
  }

  /**
   * {@code [local, kept] -> [instant]}: {@code ToInstantKept} by its zone's table of local times,
   * each lane as {@link VarkaZoneTable#toInstantKept} has it.
   */
  private static void emitToInstantKeptTable(CodeBuilder cb, ToInstantKept n, Analysis analysis,
      Slots s) {
    int[] tmp = vectorLocals(s, n);
    int local = tmp[0];
    int kept = tmp[1];
    int before = tmp[2];
    int after = tmp[3];
    int end = tmp[4];
    cb.astore(kept);
    int table = emitBucket(cb, n, local, analysis, s);
    emitWindow(cb, n, table, before, after, end, analysis, s);
    cb.aload(local);
    cb.aload(before);
    cb.aload(after);
    cb.aload(local);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    // An overlap counts from its start where the offset after it is the one to keep.
    cb.aload(end);
    emitWindowStart(cb, end, before, after);
    cb.aload(kept);
    cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
    cb.aload(after);
    cb.invokevirtual(LONG_VECTOR, "compare", Lane.LONG.compareVV);
    cb.invokevirtual(LONG_VECTOR, "blend", Lane.LONG.blend);    // [local, before, after, GE, from]
    cb.invokevirtual(LONG_VECTOR, "compare", Lane.LONG.compareVV);
    cb.invokevirtual(LONG_VECTOR, "blend", Lane.LONG.blend);             // [local, offset]
    cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);
  }

  /** As {@link #emitReached}, for a threshold of each lane's own in the vector local {@code at}. */
  private static void emitReachedLane(CodeBuilder cb, int x, int at) {
    cb.aload(x);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    cb.aload(at);
    cb.invokevirtual(LONG_VECTOR, "compare", Lane.LONG.compareVV);
  }

  /** {@code [longs] -> [longs]}: every lane shifted by {@code bits}. */
  private static void emitShift(CodeBuilder cb, String shift, int bits) {
    cb.getstatic(VECTOR_OPERATORS, shift, VO_BINARY);
    cb.loadConstant((long) bits);
    cb.invokevirtual(LONG_VECTOR, "lanewise", Lane.LONG.integral().lanewiseBinaryI());
  }

  /**
   * Pushes the batch argument at {@code offset} plus each lane's index, from the row's place on in
   * {@code n}'s index map or from the start of the spill.
   */
  private static void emitGather(CodeBuilder cb, Zoned n, int offset, Analysis analysis,
      Slots s) {
    emitConstantSpecies(cb, Lane.LONG, analysis);
    cb.aload(analysis.lane.pLongArgs);
    cb.loadConstant(offset);
    if (readsIndexMap(n, analysis.options)) {
      Integer start = s.indexMapStart.get(VarkaBatchArgs.operandColumn(n));
      if (start == null) {
        throw VarkaErrors.illegalState("a zone node with no index map planned: " + n);
      }
      cb.aload(P_SCALAR_ARGS);
      cb.iload(start);
      cb.iload(s.iVar);
      cb.iadd();
    } else {
      cb.aload(s.lookupSpill);
      cb.loadConstant(0);
    }
    cb.invokestatic(LONG_VECTOR, "fromArray", LONG_GATHER);
  }

  /**
   * {@code ToInstant}: the local time less an offset. Each change has a window of local times,
   * those it skips or repeats. {@code EARLIER} takes the offset after the last window a lane is
   * past. {@code GAP_END} takes the offset after the last gap a lane has reached, and moves a time
   * inside it to its end, which that offset makes the instant of the change; past a gap, the later
   * of the gap's end and the local time is the local time. No difference wraps on a live row, for
   * the reason that no sum of {@link #emitToLocal} does.
   */
  static void emitToInstant(CodeBuilder cb, ToInstant n, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    int[] args = argLocals(s, n);
    emitValue(cb, n.local(), dense, analysis, s, computed);
    line(cb, analysis, n);
    if (VarkaZoneLadder.emitted(analysis.options) == ZoneForm.TABLE) {
      emitToInstantTable(cb, n, analysis, s);
      return;
    }
    Lane lane = analysis.laneOf(n);
    if (VarkaZoneLadder.emitted(analysis.options).steps() == 0) {
      cb.lload(args[0]);
      cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);
      return;
    }
    int[] tmp = vectorLocals(s, n);
    if (noMask(analysis.options)) {
      emitToInstantNoMask(cb, n, lane, tmp, args, s);
      return;
    }
    int local = tmp[0];
    cb.dup();
    cb.astore(local);
    int width = VarkaBatchArgs.stepWidth(n);
    switch (n.rule()) {
      case EARLIER -> emitOffset(cb, n, lane, local, 0, args, analysis, s);
      case GAP_END -> {
        for (int at = 1; at < args.length; at += width) {
          cb.lload(args[at]);
          emitReached(cb, lane, local, args[at + 1]);                    // [end, hi, mask]
          cb.invokevirtual(lane.vector, "blend", lane.lanewiseVIMasked);
        }
        cb.aload(local);
        cb.invokevirtual(lane.vector, "max", lane.lanewiseVV);
        emitOffset(cb, n, lane, local, 1, args, analysis, s);
      }
    }
    cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);
  }

  /**
   * The steps of {@link #emitToInstant} with no mask, the local time on the stack. {@code EARLIER}
   * takes each difference from the local time itself. {@code GAP_END} follows an offset and the end
   * of the last gap reached, and both change under the one sign word of a step. The end starts at
   * the least long and takes the differences between one end and the next, which
   * {@link #emitPrepared} has made.
   */
  private static void emitToInstantNoMask(CodeBuilder cb, ToInstant n, Lane lane, int[] tmp,
      int[] args, Slots s) {
    int notLocal = tmp[0];
    emitComplement(cb, lane, notLocal);
    int width = VarkaBatchArgs.stepWidth(n);
    switch (n.rule()) {
      case EARLIER -> {
        cb.lload(args[0]);
        cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);           // [instant]
        for (int at = 1; at < args.length; at += width) {
          emitSign(cb, lane, notLocal, args[at]);
          emitUnderSign(cb, lane, args[at + width - 1]);
          cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);
        }
      }
      case GAP_END -> {
        int offset = tmp[1];
        int end = tmp[2];
        emitFirstOffset(cb, lane, args, s);
        cb.astore(offset);
        cb.aload(s.species(lane));
        cb.loadConstant(Long.MIN_VALUE);
        cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
        cb.astore(end);
        for (int at = 1; at < args.length; at += width) {
          emitSign(cb, lane, notLocal, args[at + 1]);
          cb.dup();
          emitUnderSign(cb, lane, args[at]);
          cb.aload(end);
          cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
          cb.astore(end);
          emitUnderSign(cb, lane, args[at + width - 1]);
          cb.aload(offset);
          cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
          cb.astore(offset);
        }
        cb.aload(end);
        cb.invokevirtual(lane.vector, "max", lane.lanewiseVV);
        cb.aload(offset);
        cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);
      }
    }
  }

  /**
   * {@code ToInstantKept}: as {@code EARLIER} of {@link #emitToInstant}, but a lane that has
   * reached an overlap and whose kept offset is the one after it takes that one. Past the overlap
   * the two offsets are equal, and a gap is reached only at its end, where they are equal too.
   */
  static void emitToInstantKept(CodeBuilder cb, ToInstantKept n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    int[] args = argLocals(s, n);
    Lane lane = analysis.laneOf(n);
    emitValue(cb, n.local(), dense, analysis, s, computed);
    if (VarkaZoneLadder.emitted(analysis.options) == ZoneForm.TABLE) {
      emitValue(cb, n.kept(), dense, analysis, s, computed);
      line(cb, analysis, n);
      emitToInstantKeptTable(cb, n, analysis, s);
    } else if (VarkaZoneLadder.emitted(analysis.options).steps() == 0) {
      // Without a change no row looks at the kept offset. It is computed all the same, since the
      // body's plan counts this use of it, and a guard below it may decline the batch.
      emitValue(cb, n.kept(), dense, analysis, s, computed);
      cb.pop();
      line(cb, analysis, n);
      cb.lload(args[0]);
      cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);
    } else if (noMask(analysis.options)) {
      int[] tmp = vectorLocals(s, n);
      emitComplement(cb, lane, tmp[0]);
      emitValue(cb, n.kept(), dense, analysis, s, computed);
      line(cb, analysis, n);
      cb.astore(tmp[1]);
      emitOffsetNoMask(cb, n, lane, tmp[0], 0, args, s);
      emitOffsetNoMask(cb, n, lane, tmp[0], 1, args, s);                 // [local, past, reached]
      emitKeptChoice(cb, lane, tmp[1], tmp[2]);
      cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);
    } else {
      int[] tmp = vectorLocals(s, n);
      cb.astore(tmp[0]);
      emitValue(cb, n.kept(), dense, analysis, s, computed);
      line(cb, analysis, n);
      cb.astore(tmp[1]);
      cb.aload(tmp[0]);
      emitOffset(cb, n, lane, tmp[0], 0, args, analysis, s);
      emitOffset(cb, n, lane, tmp[0], 1, args, analysis, s);             // [local, past, reached]
      cb.dup();
      cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
      cb.aload(tmp[1]);
      cb.invokevirtual(lane.vector, "compare", lane.compareVV);
      cb.invokevirtual(lane.vector, "blend", lane.blend);
      cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);
    }
    // In every form, since a reader of this node loads the word whichever it is.
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, wordOf(s, n), wordOf(s, n.local()), wordOf(s, n.kept()));
    }
  }

  /**
   * Pushes the offset that holds at the value in local {@code x}: the batch's first one, changed by
   * each step whose threshold the lane has reached, which is argument {@code threshold} of the
   * step.
   */
  private static void emitOffset(CodeBuilder cb, Zoned n, Lane lane, int x, int threshold,
      int[] args, Analysis analysis, Slots s) {
    int width = VarkaBatchArgs.stepWidth(n);
    String step = analysis.options.zoneStep() == ZoneStep.BLEND ? "blend" : "add";
    emitFirstOffset(cb, lane, args, s);                                  // [offset]
    for (int at = 1; at < args.length; at += width) {
      cb.lload(args[at + width - 1]);
      emitReached(cb, lane, x, args[at + threshold]);                    // [offset, change, mask]
      cb.invokevirtual(lane.vector, step, lane.lanewiseVIMasked);
    }
  }

  /** As {@link #emitOffset}, with no mask, for the value whose complement is {@code notX}. */
  private static void emitOffsetNoMask(CodeBuilder cb, Zoned n, Lane lane, int notX,
      int threshold, int[] args, Slots s) {
    int width = VarkaBatchArgs.stepWidth(n);
    emitFirstOffset(cb, lane, args, s);
    for (int at = 1; at < args.length; at += width) {
      emitSign(cb, lane, notX, args[at + threshold]);
      emitUnderSign(cb, lane, args[at + width - 1]);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
    }
  }

  /**
   * {@code [past, reached] -> [offset]}: {@code reached} where it is the offset in local
   * {@code kept}, and {@code past} elsewhere. With {@code a} the exclusive or of the two compared,
   * {@code a} or {@code -a} is negative exactly where {@code a} is not 0, whatever long the kept
   * offset is. Local {@code later} is scratch.
   */
  private static void emitKeptChoice(CodeBuilder cb, Lane lane, int kept, int later) {
    cb.dup();
    cb.astore(later);
    cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);
    cb.aload(later);
    cb.getstatic(VECTOR_OPERATORS, "XOR", VO_ASSOCIATIVE);
    cb.aload(kept);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
    cb.dup();
    cb.getstatic(VECTOR_OPERATORS, "NEG", VO_UNARY);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseUnary());
    cb.invokevirtual(lane.vector, "or", lane.lanewiseVV);
    emitSignWord(cb, lane);                                              // [past - later, differs]
    cb.invokevirtual(lane.vector, "and", lane.lanewiseVV);
    cb.aload(later);
    cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
  }

  /** Pushes the batch's first offset in every lane. */
  private static void emitFirstOffset(CodeBuilder cb, Lane lane, int[] args, Slots s) {
    cb.aload(s.species(lane));
    cb.lload(args[0]);
    cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
  }

  /** Where the validity word of {@code node} is. */
  private static int wordOf(Slots s, VarkaVectorIR node) {
    Integer word = s.wordRef.get(node);
    if (word == null) {
      throw VarkaErrors.illegalState("a node with no validity word planned: " + node);
    }
    return word;
  }

  /** The long locals of {@code node}'s batch arguments. */
  private static int[] argLocals(Slots s, Zoned node) {
    int[] args = s.batchArgLocal.get(node);
    if (args == null) {
      throw VarkaErrors.illegalState("a zone node with no batch arguments planned: " + node);
    }
    return args;
  }

  /** The vector locals of {@code node}, whose form has steps or a table. */
  private static int[] vectorLocals(Slots s, Zoned node) {
    int[] tmp = s.zoneTmp.get(node);
    if (tmp == null) {
      throw VarkaErrors.illegalState("a zone node with no vector local planned: " + node);
    }
    return tmp;
  }

  /** Pushes the mask of the lanes whose value, in local {@code x}, has reached {@code at}. */
  private static void emitReached(CodeBuilder cb, Lane lane, int x, int at) {
    cb.aload(x);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    cb.lload(at);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
  }

  /**
   * Turns argument {@code k} of {@code node}'s program, on the stack, into what the lowering
   * reads from {@code locals[k]}, the arguments before it being in their locals already. A blend
   * needs the offset after a change, and the program holds the difference the change makes, so a
   * running sum is taken here, once a call of the body. A step with no mask takes the differences
   * as they are, and those between the ends of the windows where the lowering follows an end, which
   * are made when the last argument is in. Everything else is read as it is.
   */
  static void emitPrepared(CodeBuilder cb, Zoned node, int k, int[] locals,
      VarkaEmitOptions options) {
    int width = VarkaBatchArgs.stepWidth(node);
    boolean difference = k > 0 && k % width == 0;
    if (noMask(options)) {
      if (k > 0 && k == locals.length - 1 && node instanceof ToInstant n
          && n.rule() == VarkaZoneNodes.Resolve.GAP_END) {
        emitEndDifferences(cb, width, locals);
      }
    } else if (difference && options.zoneStep() == ZoneStep.BLEND) {
      cb.lload(locals[k - width]);
      cb.ladd();
    }
  }

  /**
   * Turns the first argument of each step, the end of its window, into the end less the one before
   * it, and the first into itself less the least long; both wrap, and so does the sum that undoes
   * them. It goes from the last step to the first, so that each reads an end not yet replaced. A
   * step to spare gets 0, as a lane may well take what stands under its sign word
   * ({@link #emitSign}). A sign word chooses that 0 and not a branch: C2 would compile a branch by
   * the counts of changes the warm-up saw, and leave the kernel at the first batch with another.
   */
  private static void emitEndDifferences(CodeBuilder cb, int width, int[] locals) {
    for (int at = locals.length - width; at > 0; at -= width) {
      cb.lload(locals[at]);
      cb.loadConstant(VarkaBatchArgs.NEVER);
      cb.lxor();                                                         // [0 for a spare step]
      cb.dup2();
      cb.lneg();
      cb.lor();
      cb.loadConstant(Long.SIZE - 1);
      cb.lshr();                                                         // [0, or -1 for a change]
      cb.lload(locals[at]);
      if (at == 1) {
        cb.loadConstant(Long.MIN_VALUE);
      } else {
        cb.lload(locals[at - width]);
      }
      cb.lsub();
      cb.land();
      cb.lstore(locals[at]);
    }
  }

  /**
   * How many vector locals {@code node} takes under {@code options}: its operand, which it compares
   * with every step or with its bucket's change; the kept offset of a node that has one; and, for a
   * node that reads both ends of a window in a table, the two offsets and the window's end. Steps
   * with no mask keep the operand's complement in its place. Beside it a gap's end keeps the offset
   * and the end, and a kept offset the later of the two it chooses between.
   */
  static int vectorLocalCount(Zoned node, VarkaEmitOptions options) {
    ZoneForm form = VarkaZoneLadder.emitted(options);
    if (form == ZoneForm.TABLE) {
      return switch (node) {
        case ToLocal _ -> 1;
        case ToInstant n -> switch (n.rule()) {
          case EARLIER -> 1;
          case GAP_END -> 4;
        };
        case ToInstantKept _ -> 5;
      };
    }
    if (form.steps() == 0) {
      return 0;
    }
    return switch (node) {
      case ToLocal _ -> 1;
      case ToInstant n -> switch (n.rule()) {
        case EARLIER -> 1;
        case GAP_END -> noMask(options) ? 3 : 1;
      };
      case ToInstantKept _ -> noMask(options) ? 3 : 2;
    };
  }

  /**
   * The vector operations of {@code node} under {@code options}, its operands' not counted. With
   * one offset that is an add or a subtraction. An offset that is followed through the steps is a
   * broadcast and two operations a step ({@link #emitOffset}). A table's count is the same for
   * every zone: six for the bucket's index, and then those of the node's own read.
   */
  static int laneCalls(Zoned node, VarkaEmitOptions options) {
    ZoneForm form = VarkaZoneLadder.emitted(options);
    if (form == ZoneForm.TABLE) {
      // An index map's six are the driver's.
      int indices = readsIndexMap(node, options) ? 0 : 6;
      return switch (node) {
        case ToLocal _ -> indices + 8;
        case ToInstant n -> switch (n.rule()) {
          case EARLIER -> indices + 8;
          case GAP_END -> indices + 14;
        };
        case ToInstantKept _ -> indices + 14;
      };
    }
    int steps = form.steps();
    if (steps == 0) {
      return 1;
    }
    if (noMask(options)) {
      return switch (node) {
        // The complement and the first offset, then a step's add, shift, AND and add.
        case ToLocal _ -> 2 + 4 * steps;
        case ToInstant n -> switch (n.rule()) {
          case EARLIER -> 2 + 4 * steps;
          // The complement and two broadcasts, a step's add, shift and two ANDs and adds, and then
          // the maximum and the subtraction.
          case GAP_END -> 3 + 6 * steps + 2;
        };
        // The complement, two offsets, the choice between them, and the subtraction.
        case ToInstantKept _ -> 1 + 2 * (1 + 4 * steps) + 7 + 1;
      };
    }
    int offset = 1 + 2 * steps;
    return switch (node) {
      // The masked add changes the local time itself, and there is no offset to broadcast.
      case ToLocal _ -> options.zoneStep() == ZoneStep.BLEND ? offset + 1 : 1 + 2 * steps;
      case ToInstant n -> switch (n.rule()) {
        case EARLIER -> offset + 1;
        // The gap's end takes two operations a step and a maximum.
        case GAP_END -> 2 * steps + 1 + offset + 1;
      };
      // Two offsets, the choice between them, and the subtraction.
      case ToInstantKept _ -> 2 * offset + 2 + 1;
    };
  }
}
