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

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.InterleaveDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;

/**
 * A kernel output that {@link VarkaDecimalRemainderOps#column} writes whole, outside the
 * lane-group loop (VARKA-604): the remainder of input {@code x} by input {@code y}, two 128-bit
 * decimal columns, stored as a decimal output. Its IR is the one the compiler builds for any such
 * root, an {@link InterleaveDecimal} of the two words of one {@link PairRemainder} over the two
 * columns' {@link DecimalWord} leaves; what makes it this form is the option
 * {@link VarkaEmitOptions#decimalRemainderTwoLane} at two long lanes ({@link #applies}).
 *
 * <p>At two long lanes on x86 C2 lowers none of the masks, compares and rearranges the lane form
 * of the remainder needs ({@code VarkaPairRemainderLowering}), nor the two-vector rearranges of
 * the pair's load and store, so the in-loop form runs as the Vector API's Java fallback; the
 * helper's split F has none of them (VARKA-577.md 10.4). It writes a column, not a lane group, so
 * the emitter serves it only where every output of the kernel is of this form: the class is then
 * a {@code run} that calls the helper once an output ({@code VarkaLoopEmitter}). The kernel plan
 * refuses the form beside an output the loop writes ({@link #mixed}), so the compiler gives the
 * remainders a kernel of their own.
 *
 * @param x the dividend's input ordinal
 * @param y the divisor's input ordinal
 * @param kind {@code %} or {@code pmod}
 * @param mode what a zero divisor gives: null, a failed batch, or a valid 0
 */
record VarkaBatchRemainder(int x, int y, DivKind kind, Overflow mode) {

  /** Why the plan refuses a kernel that mixes this form with outputs the loop writes. */
  static final String MIXED_REASON = "a 128-bit decimal remainder written outside the loop "
      + "(decimalRemainderTwoLane) beside an output the loop writes: one kernel holds outputs of "
      + "one kind (VARKA-604)";

  /** Whether {@code options} give this form to the roots of its shape. */
  static boolean applies(VarkaEmitOptions options) {
    int lanes = options.lanesOverride() != 0 ? options.lanesOverride()
        : Lane.LONG.preferredLanes;
    return options.decimalRemainderTwoLane() && lanes == 2;
  }

  /** {@code root} as this form's shape, or null where it is not one. */
  static @Nullable VarkaBatchRemainder of(VarkaVectorIR root) {
    if (!(root instanceof InterleaveDecimal d)
        || !(d.lo() instanceof PairRemainder lo) || lo.word() != Word.LOW
        || !(d.hi() instanceof PairRemainder hi) || hi.word() != Word.HIGH
        || lo.kind() != hi.kind() || lo.mode() != hi.mode()) {
      return null;
    }
    int x = column(lo.xLo(), lo.xHi());
    int y = column(lo.yLo(), lo.yHi());
    if (x < 0 || y < 0 || x != column(hi.xLo(), hi.xHi()) || y != column(hi.yLo(), hi.yHi())) {
      return null;
    }
    return new VarkaBatchRemainder(x, y, lo.kind(), lo.mode());
  }

  /** The ordinal of the column whose two words {@code lo} and {@code hi} are, or -1. */
  private static int column(VarkaVectorIR lo, VarkaVectorIR hi) {
    return lo instanceof DecimalWord l && l.word() == Word.LOW
        && hi instanceof DecimalWord h && h.word() == Word.HIGH && l.ordinal() == h.ordinal()
        ? l.ordinal() : -1;
  }

  /**
   * Each output's form where {@link #applies} holds and every output is of it, and otherwise an
   * empty list.
   */
  static List<VarkaBatchRemainder> of(List<VarkaVectorIR> outputs, VarkaEmitOptions options) {
    if (!applies(options)) {
      return List.of();
    }
    var forms = new ArrayList<VarkaBatchRemainder>(outputs.size());
    for (VarkaVectorIR root : outputs) {
      VarkaBatchRemainder form = of(root);
      if (form == null) {
        return List.of();
      }
      forms.add(form);
    }
    return List.copyOf(forms);
  }

  /** Whether some of {@code outputs} are of this form and some are not. */
  static boolean mixed(List<VarkaVectorIR> outputs, VarkaEmitOptions options) {
    return applies(options) && outputs.stream().anyMatch(o -> of(o) != null)
        && outputs.stream().anyMatch(o -> of(o) == null);
  }
}
