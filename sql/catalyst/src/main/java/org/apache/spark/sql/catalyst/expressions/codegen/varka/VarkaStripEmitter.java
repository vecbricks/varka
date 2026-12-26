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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.BYTE_ORDER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.DOUBLE_FN;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.DOUBLE_FN2;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.MEMORY_SEGMENT;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * The leaves of the scalar strip (VARKA-784.md 3.1): where a strip call's planes are in the
 * scratch, the vector stores and loads that move its operands and result between a vector and a
 * plane, and the scalar loop that calls the function over a chunk's rows. The loop around them,
 * the stages of a chunk, is {@code VarkaBodyEmitter.emitStripLoop}. A chunk's planes are
 * eight bytes a row, together in one block of the body's scratch segment
 * ({@link #emitChunkLayout}), and the strip's region follows the materialized prefixes'
 * ({@link Analysis#stripBasePlane}).
 */
final class VarkaStripEmitter {

  private static final ClassDesc VALUE_LAYOUT = ClassDesc.of("java.lang.foreign.ValueLayout");
  private static final ClassDesc OF_DOUBLE =
      ClassDesc.ofDescriptor("Ljava/lang/foreign/ValueLayout$OfDouble;");
  private static final MethodTypeDesc SEGMENT_GET =
      MethodTypeDesc.of(ConstantDescs.CD_double, OF_DOUBLE, ConstantDescs.CD_long);
  private static final MethodTypeDesc SEGMENT_SET = MethodTypeDesc.of(ConstantDescs.CD_void,
      OF_DOUBLE, ConstantDescs.CD_long, ConstantDescs.CD_double);

  private VarkaStripEmitter() {}

  /** {@code [] -> [r]}: the result vector of {@code call}, loaded from its first plane. */
  static void emitResultLoad(CodeBuilder cb, Analysis.StripCall call, Analysis analysis,
      Slots s) {
    Lane lane = Lane.DOUBLE;
    cb.aload(s.species(lane));
    cb.aload(s.scratchSeg);
    emitVectorOffset(cb, call.plane(), s);
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    cb.invokestatic(lane.vector, "fromMemorySegment", lane.fromMemorySegmentDense);
  }

  /** {@code [v] -> []}: the operand vector {@code v} stored to {@code plane} of the strip. */
  static void emitOperandStore(CodeBuilder cb, int plane, Analysis analysis, Slots s) {
    Lane lane = Lane.DOUBLE;
    cb.aload(s.scratchSeg);
    emitVectorOffset(cb, plane, s);
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    cb.invokevirtual(lane.vector, "intoMemorySegment", lane.intoMemorySegmentDense);
  }

  /**
   * At the start of a chunk, once {@code stripEnd} is set: where the chunk's planes are. The
   * chunk's rows {@code [start, end)} are one block of {@code planes * (end - start) * 8} bytes
   * at {@code start * planes * 8} bytes into the strip's region, its planes {@code (end - start)
   * * 8} bytes apart, so the planes a chunk touches are contiguous: at most one chunk's
   * {@code STRIP_L1_BYTES}, whatever the batch's length, and, as the stride is the chunk's and no
   * longer the batch's, a plane's rows do not share a cache set with the next plane's across a
   * long batch. The blocks of all the chunks fill the region, {@code planes * dataBytes}, as the
   * planes did, so {@code scratchBytesPerRow} is as it was. Two longs: {@code stripPlane}, the
   * stride between planes, and {@code stripOrigin}, which a row's byte offset ({@code row * 8})
   * is added to, so that plane 0 of row {@code start} is at the block's start.
   */
  static void emitChunkLayout(CodeBuilder cb, Analysis analysis, Slots s) {
    int planes = Math.max(1, analysis.stripPlanes());
    cb.iload(s.stripEnd);
    cb.iload(s.stripStart);
    cb.isub();
    cb.i2l();
    cb.loadConstant(analysis.lane.byteStride);
    cb.lmul();
    cb.lstore(s.stripPlane);
    cb.loadConstant((long) analysis.stripBasePlane());
    cb.lload(s.dataBytes);
    cb.lmul();
    cb.iload(s.stripStart);
    cb.i2l();
    cb.loadConstant((long) (planes - 1) * analysis.lane.byteStride);
    cb.lmul();
    cb.ladd();
    cb.lstore(s.stripOrigin);
  }

  /** {@code byteOffset + origin + plane * stripPlane}: the lane group's place in the plane. */
  private static void emitVectorOffset(CodeBuilder cb, int plane, Slots s) {
    cb.lload(s.byteOffset);
    cb.lload(s.stripOrigin);
    cb.ladd();
    cb.lload(s.stripPlane);
    cb.loadConstant((long) plane);
    cb.lmul();
    cb.ladd();
  }

  /** {@code row * stride + origin + plane * stripPlane}: the row's place in the plane. */
  private static void emitRowOffset(CodeBuilder cb, int plane, Analysis analysis, Slots s) {
    cb.iload(s.stripRow);
    cb.i2l();
    cb.loadConstant(analysis.lane.byteStride);
    cb.lmul();
    cb.lload(s.stripOrigin);
    cb.ladd();
    cb.lload(s.stripPlane);
    cb.loadConstant((long) plane);
    cb.lmul();
    cb.ladd();
  }

  private static void emitRowRead(CodeBuilder cb, int plane, Analysis analysis, Slots s) {
    cb.aload(s.scratchSeg);
    cb.getstatic(VALUE_LAYOUT, "JAVA_DOUBLE_UNALIGNED", OF_DOUBLE);
    emitRowOffset(cb, plane, analysis, s);
    cb.invokeinterface(MEMORY_SEGMENT, "get", SEGMENT_GET);
  }

  /**
   * The scalar loop of one call over the rows {@code [stripStart, stripEnd)} of a chunk: each
   * row's operand read from its plane, {@code fn} called on it (on both operands of a
   * two-operand call), and the result written over the first plane. A plain {@code int} loop of
   * calls with no vector live across it. The function is {@link #owner}'s, so under the planted
   * fault it is the other class's, as the per-lane form's is.
   */
  static void emitScalarLoop(CodeBuilder cb, Analysis.StripCall call, Analysis analysis,
      Slots s) {
    MathFn fn = call.node() instanceof MathUnary u ? u.fn() : ((MathBinary) call.node()).fn();
    ClassDesc owner = ClassDesc.ofInternalName(owner(analysis, fn));
    Label top = cb.newLabel();
    Label end = cb.newLabel();
    cb.iload(s.stripStart);
    cb.istore(s.stripRow);
    cb.labelBinding(top);
    cb.iload(s.stripRow);
    cb.iload(s.stripEnd);
    cb.if_icmpge(end);
    cb.aload(s.scratchSeg);
    cb.getstatic(VALUE_LAYOUT, "JAVA_DOUBLE_UNALIGNED", OF_DOUBLE);
    emitRowOffset(cb, call.plane(), analysis, s);
    emitRowRead(cb, call.plane(), analysis, s);
    if (call.binary()) {
      emitRowRead(cb, call.plane() + 1, analysis, s);
      cb.invokestatic(owner, fn.method(), DOUBLE_FN2);
    } else {
      cb.invokestatic(owner, fn.method(), DOUBLE_FN);
    }
    cb.invokeinterface(MEMORY_SEGMENT, "set", SEGMENT_SET);
    cb.iinc(s.stripRow, 1);
    cb.goto_(top);
    cb.labelBinding(end);
  }

  /** The class whose static method {@code fn} calls: the other one under the planted fault. */
  static String owner(Analysis analysis, MathFn fn) {
    return analysis.options.floatingFault() == VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS
        ? VarkaVectorWalk.otherClass(fn.owner()) : fn.owner();
  }
}
