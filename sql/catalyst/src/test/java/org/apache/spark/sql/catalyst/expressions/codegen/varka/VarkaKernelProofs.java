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

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Script;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Shape;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The kernels to prove from their bytecode (VARKA-684 part 4). The trees are
 * the ones the compiler builds for the expression in the comment, under the default configs. A
 * zone's kernel names the form of its steps, since the default is not one form.
 */
final class VarkaKernelProofs {

  private VarkaKernelProofs() {
  }

  /**
   * A kernel at one width: its trees, how many columns and literals they read, and the options it
   * is emitted under, but for the lanes, which are the shape's.
   */
  record Kernel(String name, Shape shape, int columns, int literals, List<VarkaVectorIR> outputs,
      VarkaEmitOptions options) {

    Kernel(String name, Shape shape, int columns, int literals, List<VarkaVectorIR> outputs) {
      this(name, shape, columns, literals, outputs, VarkaEmitOptions.DEFAULTS);
    }

    /** Where in the longs each zone node's arguments are, which are written for each batch. */
    List<Program> programs() {
      return VarkaBatchArgs.layout(outputs, literals, options);
    }

    /** The longs the kernel is given: a place for each literal, then the batch's arguments. */
    int longs() {
      return VarkaBatchArgs.argsLength(new long[literals], literals, programs()).length;
    }

    byte[] emit() {
      return VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaProved", outputs,
          columns, literals, null, null, options.withLanesOverride(shape.lanes()));
    }

    /** The file {@code dev/varka_prove.sh} proves the class {@code bytes} by. */
    String proof(byte[] bytes) {
      var script = new Script();
      VarkaKernelWalk.checks(bytes, this)
          .forEach(c -> script.check(c.what(), c.verdict(), c.asserted()));
      return script.toString();
    }
  }

  static final List<Kernel> KERNELS = Stream.concat(
      Stream.of(128, 256, 512).flatMap(bits -> Stream.of(
          add(bits, LaneType.LONG), add(bits, LaneType.INT),
          greater(bits, LaneType.LONG), greater(bits, LaneType.INT), dateAdd(bits))),
      Stream.of(128, 256, 512).flatMap(bits -> VarkaZoneKernels.FORMS.stream()
          .map(form -> toLocal(bits, form)))).toList();

  private static Kernel kernel(String name, int bits, LaneType lane, int columns, int literals,
      VarkaVectorIR output) {
    return new Kernel(name + "_" + bits, new Shape(lane.bits(), bits / lane.bits()), columns,
        literals, List.of(output));
  }

  /** {@code a + b}, which raises an error on overflow. */
  private static Kernel add(int bits, LaneType lane) {
    return kernel("add_" + lane.name().toLowerCase(Locale.ROOT), bits, lane, 2, 0,
        new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0, lane), new ColumnRef(1, lane)));
  }

  /** {@code if(a > b, a, b)}. */
  private static Kernel greater(int bits, LaneType lane) {
    var a = new ColumnRef(0, lane);
    var b = new ColumnRef(1, lane);
    return kernel("if_" + lane.name().toLowerCase(Locale.ROOT), bits, lane, 2, 0,
        new IfElse(new Compare(CompareOp.GT, a, b), a, b));
  }

  /** {@code date_add(d, 7)}: the 7 is an argument, and d is held to the dates Varka computes. */
  private static Kernel dateAdd(int bits) {
    return kernel("date_add", bits, LaneType.INT, 1, 1, new AddDays(
        new GuardedRange(new ColumnRef(0), VarkaChrono.CONTRACT_MIN_DAYS,
            VarkaChrono.CONTRACT_MAX_DAYS),
        new LiteralSlot(0)));
  }

  /**
   * {@code CAST(ts AS TIMESTAMP_NTZ)} in a zone, for batches of as many changes as {@code form} has
   * steps. A step is a blend under a mask, whatever the host's own default is.
   */
  private static Kernel toLocal(int bits, ZoneForm form) {
    LaneType lane = LaneType.LONG;
    return new Kernel("to_local_" + form.name().toLowerCase(Locale.ROOT) + "_" + bits,
        new Shape(lane.bits(), bits / lane.bits()), 1, 0,
        List.of(new ToLocal(new ColumnRef(0, lane), 0)),
        VarkaEmitOptions.DEFAULTS.withZoneForm(form).withZoneStep(ZoneStep.BLEND)
            .withZoneStepMask(true));
  }
}
