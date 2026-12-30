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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The lowerings of the time zone nodes. Their offsets are batch arguments, which the body loads
 * into long locals beside its literals ({@code VarkaBodyEmitter.emitBatchArgs}) and which stay
 * scalars here: a broadcast vector kept across the loop would hold a register.
 */
final class VarkaZoneLowering {

  /**
   * The widest batch, its greatest instant less its least, whose steps can do without a mask: the
   * sign word {@code (at - 1 - x) >> 63} and the delta are {@code x >= at ? delta : 0} exactly
   * where {@code at - 1 - x} is a long, and it is one while the batch's span is. The offset's bound
   * on each instant does not give that. {@code zone_step.smt2} proves it. The steps here compare,
   * which holds for every long, so only a lowering with no mask has to decline a wider batch.
   */
  static final long STEP_NO_MASK_MAX_SPAN = Long.MAX_VALUE;

  private VarkaZoneLowering() {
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

  /** The vector locals of {@code node}, whose form has steps. */
  private static int[] vectorLocals(Slots s, Zoned node) {
    int[] tmp = s.zoneTmp.get(node);
    if (tmp == null) {
      throw VarkaErrors.illegalState("a zone node with steps and no vector local planned: " + node);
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
   * running sum is taken here, once a call of the body. Everything else is read as it is.
   */
  static void emitPrepared(CodeBuilder cb, Zoned node, int k, int[] locals,
      VarkaEmitOptions options) {
    int width = VarkaBatchArgs.stepWidth(node);
    boolean difference = k > 0 && k % width == 0;
    if (difference && options.zoneStep() == ZoneStep.BLEND) {
      cb.lload(locals[k - width]);
      cb.ladd();
    }
  }

  /**
   * The vector operations of {@code node} under {@code options}, its operands' not counted. With
   * one offset that is an add or a subtraction. An offset that is followed through the steps is a
   * broadcast and two operations a step ({@link #emitOffset}).
   */
  static int laneCalls(Zoned node, VarkaEmitOptions options) {
    int steps = VarkaZoneLadder.emitted(options).steps();
    if (steps == 0) {
      return 1;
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
