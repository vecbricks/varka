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
    int[] args = s.batchArgLocal.get(n);
    if (args == null) {
      throw VarkaErrors.illegalState("a zone node with no batch arguments planned: " + n);
    }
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

  /** Pushes the mask of the lanes whose instant, in local {@code x}, has reached {@code at}. */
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
    switch (node) {
      case ToLocal _ -> {
        boolean difference = k > 0 && k % 2 == 0;
        if (difference && options.zoneStep() == ZoneStep.BLEND) {
          cb.lload(locals[k - 2]);
          cb.ladd();
        }
      }
    }
  }

  /**
   * The vector operations of one {@link ToLocal} under {@code options}, its operand's not
   * counted: an add, two a step, and the broadcast of the first offset where the steps blend.
   */
  static int laneCalls(VarkaEmitOptions options) {
    int steps = options.zoneForm().steps();
    boolean broadcast = steps > 0 && options.zoneStep() == ZoneStep.BLEND;
    return 1 + 2 * steps + (broadcast ? 1 : 0);
  }
}
