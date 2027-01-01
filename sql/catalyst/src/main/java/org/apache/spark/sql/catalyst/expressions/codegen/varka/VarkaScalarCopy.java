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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.MEMORY_SEGMENT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.OF_ADDRESS;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.P_DST_DATA;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.P_SRC_DATA;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.SUPPORT;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.List;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NanosForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * The scalar body of a kernel that copies long columns, {@link NanosForm#SCALAR}: one loop an
 * output, a row at a time, over the whole batch. Its use is the cast of a nanosecond timestamp to
 * microseconds, which is a copy of the value's first word. The tree of a kernel has no SQL type, so
 * any other expression whose value is a long column as it is, {@code unix_micros(ts)} for one, is
 * the same kernel and has the same body.
 *
 * <p>The loop copies the rows that are null too: a null row's value is undefined, and its memory is
 * there. The driver writes the validity of such a kernel for the whole batch, so no body has any
 * left to write, and the epilogue has no rows.
 *
 * <p>The loop boxes no vector before C2 compiles it, so {@link VarkaKernelWarmup}, which tells a
 * compile by the boxes that stop, gives such a kernel a fixed number of calls.
 */
final class VarkaScalarCopy {

  private static final ClassDesc VALUE_LAYOUT = ClassDesc.of("java.lang.foreign.ValueLayout");
  private static final ClassDesc OF_LONG =
      ClassDesc.ofDescriptor("Ljava/lang/foreign/ValueLayout$OfLong;");
  private static final MethodTypeDesc SEGMENT_GET =
      MethodTypeDesc.of(ConstantDescs.CD_long, OF_LONG, ConstantDescs.CD_long);
  private static final MethodTypeDesc SEGMENT_SET = MethodTypeDesc.of(ConstantDescs.CD_void,
      OF_LONG, ConstantDescs.CD_long, ConstantDescs.CD_long);

  /** The baked long lanes, those of 512 bits, at which {@link NanosForm#AUTO} is scalar. */
  static final int AUTO_SCALAR_LANES = 8;

  private VarkaScalarCopy() {}

  /**
   * The form {@code options} take, {@link NanosForm#AUTO} resolved: scalar at 512 bits, the one
   * width where the plain loop of a benchmark over arrays was faster by more than the band of 1.3
   * ({@code VARKA-699.md} 5.19), and with vectors at any other and where no lane count is baked.
   */
  static NanosForm form(VarkaEmitOptions options) {
    NanosForm form = options.nanosForm();
    if (form != NanosForm.AUTO) {
      return form;
    }
    return Lane.emitLanes(options, Lane.LONG) == AUTO_SCALAR_LANES
        ? NanosForm.SCALAR : NanosForm.PARTS;
  }

  /**
   * Whether the bodies of this kernel, dense or masked, are the scalar ones: every output is a long
   * column as it is, and the driver writes the validity of each. Under an option that leaves the
   * validity to the loop the kernel keeps its vectors. The loop method and the epilogue both ask
   * here, so the rows that one leaves are never the other's.
   */
  static boolean takes(Analysis analysis, boolean dense, List<VarkaVectorIR> outputs) {
    if (form(analysis.options) != NanosForm.SCALAR) {
      return false;
    }
    for (int o = 0; o < outputs.size(); o++) {
      if (!(outputs.get(o) instanceof ColumnRef c) || c.laneType() != LaneType.LONG
          || VarkaBodyEmitter.keepsPerGroupWrite(analysis, dense, outputs, o)) {
        return false;
      }
    }
    return true;
  }

  /** The whole loop method: a loop for each output of {@code bodyOutputs}, and the status 0. */
  static void emitLoops(CodeBuilder cb, List<VarkaVectorIR> outputs, List<Integer> bodyOutputs,
      Analysis analysis) {
    int source = analysis.firstLocal();
    int target = source + 1;
    int row = source + 2;
    for (int o : bodyOutputs) {
      emitSegment(cb, P_SRC_DATA, ((ColumnRef) outputs.get(o)).ordinal(), source, analysis);
      emitSegment(cb, P_DST_DATA, o, target, analysis);
      Label top = cb.newLabel();
      Label end = cb.newLabel();
      cb.loadConstant(0);
      cb.istore(row);
      cb.labelBinding(top);
      cb.iload(row);
      cb.iload(analysis.lane.pLength);
      cb.if_icmpge(end);
      cb.aload(target);
      emitLayoutAndOffset(cb, row);
      cb.aload(source);
      emitLayoutAndOffset(cb, row);
      cb.invokeinterface(MEMORY_SEGMENT, "get", SEGMENT_GET);
      cb.invokeinterface(MEMORY_SEGMENT, "set", SEGMENT_SET);
      cb.iinc(row, 1);
      cb.goto_(top);
      cb.labelBinding(end);
    }
    emitEpilogue(cb);
  }

  /** The whole epilogue, which has no rows: the status 0. */
  static void emitEpilogue(CodeBuilder cb) {
    cb.loadConstant(0);
    cb.ireturn();
  }

  private static void emitLayoutAndOffset(CodeBuilder cb, int row) {
    cb.getstatic(VALUE_LAYOUT, "JAVA_LONG_UNALIGNED", OF_LONG);
    cb.iload(row);
    cb.i2l();
    cb.loadConstant(Lane.LONG.byteStride);
    cb.lmul();
  }

  /** {@code local} is the {@code index}th address of an array parameter, mapped over the batch. */
  private static void emitSegment(CodeBuilder cb, int arrayParam, int index, int local,
      Analysis analysis) {
    cb.aload(arrayParam);
    cb.loadConstant(index);
    cb.laload();
    cb.iload(analysis.lane.pLength);
    cb.i2l();
    cb.loadConstant(Lane.LONG.byteStride);
    cb.lmul();
    // The fault injector of a wrong mapping, as in every other body; zero by default.
    int misdescribed = analysis.options.misdescribeDataBytes();
    if (misdescribed != 0) {
      cb.loadConstant((long) misdescribed);
      cb.ladd();
    }
    cb.invokestatic(SUPPORT, "ofAddress", OF_ADDRESS);
    cb.astore(local);
  }
}
