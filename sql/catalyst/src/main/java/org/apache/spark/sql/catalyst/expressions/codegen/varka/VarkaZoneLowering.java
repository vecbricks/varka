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
 * the exception: no local holds any of it, and {@link #emitToLocalTable} gathers from the array.
 */
final class VarkaZoneLowering {

  /**
   * The widest range of instants, greatest less least in microseconds, over which a step with no
   * mask ({@link #emitToLocalNoMask}) is exact by {@code zone_step.smt2}: about 292,000 years. A
   * wider batch with a change in it is declined ({@link VarkaBatchArgs#dataOf}).
   */
  static final long STEP_NO_MASK_MAX_SPAN = Long.MAX_VALUE;

  private VarkaZoneLowering() {
  }

  /**
   * Whether the steps of {@code node} are written with no mask under {@code options}. Only
   * {@link ToLocal} has that form: the steps of the other zone nodes are masked under either value
   * of {@link VarkaEmitOptions#zoneStepMask}.
   */
  private static boolean noMask(Zoned node, VarkaEmitOptions options) {
    return switch (node) {
      case ToLocal _ -> !options.zoneStepMask();
      case ToInstant _, ToInstantKept _ -> false;
    };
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
    if (noMask(n, analysis.options)) {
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
   * The steps of {@link #emitToLocal} for a host with no instruction for a mask. The instant
   * {@code x} is on the stack. A step adds its difference under the sign word of
   * {@code at - (x + 1)}, which is -1 where {@code x} has reached {@code at} and 0 elsewhere, as
   * long as that difference is a long: {@link #STEP_NO_MASK_MAX_SPAN}. {@code -(x + 1)} is
   * {@code ~x}, kept in local {@code notX}. A step to spare adds 0 whatever its sign word is.
   */
  private static void emitToLocalNoMask(CodeBuilder cb, Lane lane, int notX, int[] args) {
    cb.dup();
    cb.getstatic(VECTOR_OPERATORS, "NOT", VO_UNARY);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseUnary());
    cb.astore(notX);
    cb.lload(args[0]);
    cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);               // [local]
    for (int at = 1; at < args.length; at += 2) {
      cb.aload(notX);
      cb.lload(args[at]);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);
      cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
      lane.pushScalar(cb, Long.SIZE - 1);
      cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
      cb.lload(args[at + 1]);                                            // [local, sign, delta]
      cb.invokevirtual(lane.vector, "and", lane.lanewiseVI);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
    }
  }

  /**
   * {@code ToLocal} by its zone's table ({@link VarkaZoneTable}), which starts at the first index
   * of the node's program. Each lane reads the two longs of its instant's bucket by two gathers
   * and takes the offset before or after the bucket's change. The
   * clamp keeps the index of any long inside the table, so a lane that is not live reads some
   * bucket and nothing past them. It follows the cast to an int, as AVX2 has a minimum of ints and
   * none of longs; {@code zone_bucket.smt2} has the proof that the cast loses nothing. Over a plain
   * column the indices are there already ({@link #readsIndexMap}); else they are worked out here,
   * one lane group's at a time, and stored in the body's spill.
   */
  private static void emitToLocalTable(CodeBuilder cb, ToLocal n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    int instant = vectorLocals(s, n)[0];
    VarkaBatchArgs.Program program = analysis.programOf.get(n);
    if (program == null) {
      throw VarkaErrors.illegalState("a zone node with no batch arguments planned: " + n);
    }
    emitValue(cb, n.instant(), dense, analysis, s, computed);
    line(cb, analysis, n);
    if (readsIndexMap(n, analysis.options)) {
      cb.astore(instant);
    } else {
      cb.dup();
      cb.astore(instant);
      emitIndices(cb, analysis, s);
    }
    emitGather(cb, n, program.first() + 1, analysis, s);                 // [offsets]
    cb.dup();
    emitShift(cb, "LSHR", Integer.SIZE);
    cb.swap();                                                           // [before, offsets]
    cb.aload(instant);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    emitGather(cb, n, program.first(), analysis, s);
    cb.invokevirtual(LONG_VECTOR, "compare", Lane.LONG.compareVV);       // [before, offsets, mask]
    cb.invokevirtual(LONG_VECTOR, "blend", Lane.LONG.blend);
    // The chosen half goes to the top, and back down as far as its unit leaves it.
    emitShift(cb, "LSHL", Integer.SIZE);
    emitShift(cb, "ASHR", Integer.SIZE - VarkaZoneTable.UNIT_SHIFT);
    cb.aload(instant);
    cb.invokevirtual(LONG_VECTOR, "add", Lane.LONG.lanewiseVV);
  }

  /**
   * Whether {@code node}'s gathers take their indices from the batch's index map
   * ({@link VarkaZoneIndexMap}): under a table, where its operand is a column.
   */
  static boolean readsIndexMap(Zoned node, VarkaEmitOptions options) {
    return VarkaZoneLadder.emitted(options) == ZoneForm.TABLE
        && options.zoneIndex() == ZoneIndex.MAP && VarkaBatchArgs.operandColumn(node) >= 0;
  }

  /** {@code [instants] -> []}: stores where each lane's bucket starts in a table to the spill. */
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
  private static void emitGather(CodeBuilder cb, ToLocal n, int offset, Analysis analysis,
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
    Lane lane = analysis.laneOf(n);
    if (VarkaZoneLadder.emitted(analysis.options).steps() == 0) {
      cb.lload(args[0]);
      cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);
      return;
    }
    int local = vectorLocals(s, n)[0];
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
   * {@code ToInstantKept}: as {@code EARLIER} of {@link #emitToInstant}, but a lane that has
   * reached an overlap and whose kept offset is the one after it takes that one. Past the overlap
   * the two offsets are equal, and a gap is reached only at its end, where they are equal too.
   */
  static void emitToInstantKept(CodeBuilder cb, ToInstantKept n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    int[] args = argLocals(s, n);
    Lane lane = analysis.laneOf(n);
    emitValue(cb, n.local(), dense, analysis, s, computed);
    if (VarkaZoneLadder.emitted(analysis.options).steps() == 0) {
      // Without a change no row looks at the kept offset. It is computed all the same, since the
      // body's plan counts this use of it, and a guard below it may decline the batch.
      emitValue(cb, n.kept(), dense, analysis, s, computed);
      cb.pop();
      line(cb, analysis, n);
      cb.lload(args[0]);
      cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);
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
    cb.aload(s.species(lane));
    cb.lload(args[0]);
    cb.invokestatic(lane.vector, "broadcast", lane.broadcast);           // [offset]
    for (int at = 1; at < args.length; at += width) {
      cb.lload(args[at + width - 1]);
      emitReached(cb, lane, x, args[at + threshold]);                    // [offset, change, mask]
      cb.invokevirtual(lane.vector, step, lane.lanewiseVIMasked);
    }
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
   * running sum is taken here, once a call of the body. Everything else is read as it is, the
   * differences of a step with no mask included.
   */
  static void emitPrepared(CodeBuilder cb, Zoned node, int k, int[] locals,
      VarkaEmitOptions options) {
    int width = VarkaBatchArgs.stepWidth(node);
    boolean difference = k > 0 && k % width == 0;
    if (difference && options.zoneStep() == ZoneStep.BLEND && !noMask(node, options)) {
      cb.lload(locals[k - width]);
      cb.ladd();
    }
  }

  /**
   * The vector operations of {@code node} under {@code options}, its operands' not counted. With
   * one offset that is an add or a subtraction. An offset that is followed through the steps is a
   * broadcast and two operations a step ({@link #emitOffset}). A table's count is that of
   * {@link #emitToLocalTable}, whatever the zone.
   */
  static int laneCalls(Zoned node, VarkaEmitOptions options) {
    ZoneForm form = VarkaZoneLadder.emitted(options);
    if (form == ZoneForm.TABLE) {
      return switch (node) {
        // An index map's six are the driver's.
        case ToLocal _ -> readsIndexMap(node, options) ? 8 : 14;
        case ToInstant _, ToInstantKept _ ->
            throw VarkaErrors.illegalState(VarkaKernelPlan.ZONE_LOCAL_TABLE_REASON);
      };
    }
    int steps = form.steps();
    if (steps == 0) {
      return 1;
    }
    if (noMask(node, options)) {
      // The complement and the first offset, then a step's add, shift, AND and add.
      return 2 + 4 * steps;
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
