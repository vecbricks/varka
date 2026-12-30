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
    if (analysis.options.zoneForm().steps() == 0) {
      cb.lload(args[0]);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);
      return;
    }
    int[] tmp = s.zoneTmp.get(n);
    if (tmp == null) {
      throw VarkaErrors.illegalState("a zone node with steps and no vector local planned: " + n);
    }
    switch (analysis.options.zoneStep()) {
      case BLEND -> {
        cb.astore(tmp[0]);
        cb.aload(s.species(lane));
        cb.lload(args[0]);
        cb.invokestatic(lane.vector, "broadcast", lane.broadcast);       // [offset]
        for (int at = 1; at < args.length; at += 2) {
          cb.lload(args[at + 1]);
          emitReached(cb, lane, tmp[0], args[at]);                       // [offset, after, mask]
          cb.invokevirtual(lane.vector, "blend", lane.lanewiseVIMasked);
        }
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
   * {@code ToInstant}: the local time less the offset its rule gives it. No difference wraps on a
   * live row, for the reason that no sum of {@link #emitToLocal} does.
   */
  static void emitToInstant(CodeBuilder cb, ToInstant n, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    int[] args = argLocals(s, n);
    if (analysis.options.zoneForm().steps() > 0) {
      throw VarkaErrors.illegalState(VarkaKernelPlan.ZONE_LOCAL_STEPS_REASON);
    }
    emitValue(cb, n.local(), dense, analysis, s, computed);
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    cb.lload(args[0]);
    cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);
  }

  /**
   * {@code ToInstantKept}: as {@link #emitToInstant}, with the kept offset looked at where a batch
   * has a change.
   */
  static void emitToInstantKept(CodeBuilder cb, ToInstantKept n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    int[] args = argLocals(s, n);
    if (analysis.options.zoneForm().steps() > 0) {
      throw VarkaErrors.illegalState(VarkaKernelPlan.ZONE_LOCAL_STEPS_REASON);
    }
    emitValue(cb, n.local(), dense, analysis, s, computed);
    // Without a change no row looks at the kept offset. It is computed all the same, since the
    // body's plan counts this use of it, and a guard below it may decline the batch.
    emitValue(cb, n.kept(), dense, analysis, s, computed);
    cb.pop();
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    cb.lload(args[0]);
    cb.invokevirtual(lane.vector, "sub", lane.lanewiseVI);
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, wordOf(s, n), wordOf(s, n.local()), wordOf(s, n.kept()));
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
   * The vector operations of {@code node} under {@code options}, its operand's not counted. A
   * {@link ToLocal} has an add, two operations a step, and the broadcast of the first offset where
   * the steps blend.
   */
  static int laneCalls(Zoned node, VarkaEmitOptions options) {
    int steps = options.zoneForm().steps();
    return switch (node) {
      case ToLocal _ -> {
        boolean broadcast = steps > 0 && options.zoneStep() == ZoneStep.BLEND;
        yield 1 + 2 * steps + (broadcast ? 1 : 0);
      }
      // One offset for the batch, the one form these nodes have.
      case ToInstant _, ToInstantKept _ -> 1;
    };
  }
}
