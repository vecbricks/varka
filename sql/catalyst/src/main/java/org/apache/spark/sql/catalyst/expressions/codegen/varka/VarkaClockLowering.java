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

import java.lang.classfile.CodeBuilder;

/**
 * The lowering of {@link VarkaDivisionNodes.ClockField}: {@link VarkaClockTurn}'s arithmetic, whose
 * class comment has the steps.
 */
final class VarkaClockLowering {

  private VarkaClockLowering() {
  }

  /** {@code [x] -> [field of x]} at the long lane, in {@link #laneCalls} calls and no local. */
  static void emit(CodeBuilder cb, VarkaClockTurn turn) {
    if (turn.anyLong()) {
      withLong(cb, "add", Long.MIN_VALUE);                                // [u]
      cb.dup();
      shiftRight(cb, turn.high);
      timesHalf(cb, turn.whole);                                          // [u, whole turns]
      cb.swap();
      shiftRight(cb, turn.shift);
      cb.swap();
      cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVV);         // [v - ahead]
    } else {
      shiftRight(cb, turn.shift);                                         // [v]
    }
    withLong(cb, "add", VarkaDivisionLowering.TWO_52_BITS + turn.ahead);
    cb.invokevirtual(VECTOR, "reinterpretAsDoubles", REINTERPRET_D);      // [(double) (2^52 + v)]
    cb.loadConstant(turn.scale);
    cb.invokevirtual(DOUBLE_VECTOR, "mul", LANEWISE_VD);
    cb.loadConstant(turn.back);
    cb.invokevirtual(DOUBLE_VECTOR, "add", LANEWISE_VD);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);        // [f]
    withLong(cb, "and", (1L << turn.bits) - 1);
    timesHalf(cb, turn.parts);
    shiftRight(cb, turn.bits);                                            // [field]
  }

  /** The lane calls of {@link #emit}. */
  static int laneCalls(VarkaClockTurn turn) {
    return turn.anyLong() ? 17 : 11;
  }

  /**
   * {@code [x] -> [x * c]} for an {@code x} and a {@code c} under {@code 2^32}. C2 emits one
   * {@code vpmuludq} where it sees that both factors are halves: it sees it of a long shifted right
   * by 32 or more, or masked to 32 bits, and not of a broadcast constant. So the constant is
   * broadcast in the high half and shifted down, once, before the loop.
   */
  private static void timesHalf(CodeBuilder cb, long c) {
    cb.dup();
    withLong(cb, "broadcast", c << 32);
    shiftRight(cb, 32);
    cb.invokevirtual(LONG_VECTOR, "mul", Lane.LONG.lanewiseVV);
  }

  /** {@code [x] -> [x.op(c)]}, for a method of a long vector that takes a {@code long}. */
  private static void withLong(CodeBuilder cb, String op, long c) {
    cb.loadConstant(c);
    cb.invokevirtual(LONG_VECTOR, op, Lane.LONG.lanewiseVI);
  }

  private static void shiftRight(CodeBuilder cb, int by) {
    cb.getstatic(VECTOR_OPERATORS, "LSHR", VO_BINARY);
    cb.loadConstant((long) by);
    cb.invokevirtual(LONG_VECTOR, "lanewise", LONG_LANEWISE_BINARY);
  }
}
