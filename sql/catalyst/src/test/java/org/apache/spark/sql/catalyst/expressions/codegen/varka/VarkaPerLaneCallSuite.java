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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * A per-lane {@code Math} call reads every lane from its source vector (VARKA-789). The emitted
 * unrolled sequence must not read lane {@code k} from the vector lane {@code k - 1}'s result was
 * just inserted into, or each call's argument waits on the previous call's result and the calls
 * of one vector run one after another. The check is on the bytecode of every method of the
 * emitted kernel: what stands just before each call to the library function. The bits are held
 * by the existing math suites, which run the same kernels.
 */
@VarkaSuite
public final class VarkaPerLaneCallSuite {

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  private static final ColumnRef Y = new ColumnRef(1, LaneType.DOUBLE);

  /** The instructions of each method of the class that has a call to {@code name}. */
  private static List<List<Instruction>> methodsCalling(byte[] bytes, String name) {
    var methods = new ArrayList<List<Instruction>>();
    for (var method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      var code = new ArrayList<Instruction>();
      for (CodeElement element : method.code().get()) {
        if (element instanceof Instruction i) {
          code.add(i);
        }
      }
      if (code.stream().anyMatch(i -> isCall(i, name))) {
        methods.add(code);
      }
    }
    return methods;
  }

  private static boolean isCall(Instruction i, String name) {
    return i instanceof InvokeInstruction call && call.opcode() == Opcode.INVOKESTATIC
        && call.owner().asInternalName().equals("java/lang/Math")
        && call.name().stringValue().equals(name);
  }

  private static boolean isLaneRead(Instruction i) {
    return i instanceof InvokeInstruction call && call.opcode() == Opcode.INVOKEVIRTUAL
        && call.name().stringValue().equals("lane");
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a one-operand per-lane call reads each lane from the untouched source vector")
  void unaryCallReadsEveryLaneFromTheSource() {
    for (int lanes : new int[] {2, 4, 8}) {
      byte[] bytes = VarkaEmitterFixtures.emit(List.of(new MathUnary(MathFn.TANH, X)), 1, 0,
          VarkaMatrixRuns.BASE.withStripCalls(false).withLanesOverride(lanes)).bytes();
      var methods = methodsCalling(bytes, "tanh");
      assertFalse(methods.isEmpty(), "no method calls tanh at " + lanes + " lanes");
      for (var code : methods) {
        int calls = 0;
        for (int i = 0; i < code.size(); i++) {
          if (!isCall(code.get(i), "tanh")) {
            continue;
          }
          calls++;
          // [dup2, pop, <index>, lane, tanh]: the source copied from under the result vector,
          // never the result vector itself (a dup, then the index, then lane).
          assertEquals(Opcode.DUP2, code.get(i - 4).opcode(), lanes + " lanes, call " + calls);
          assertEquals(Opcode.POP, code.get(i - 3).opcode(), lanes + " lanes, call " + calls);
          assertTrue(code.get(i - 2) instanceof ConstantInstruction, lanes + " lanes");
          assertTrue(isLaneRead(code.get(i - 1)), lanes + " lanes, call " + calls);
          // The result goes into the result vector: [call, <index>, dup_x2, pop, withLane].
          assertEquals("withLane", ((InvokeInstruction) code.get(i + 4)).name().stringValue(),
              lanes + " lanes, call " + calls);
        }
        assertEquals(0, calls % lanes, "one call per lane at " + lanes + " lanes");
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a two-operand per-lane call reads both operands of each lane from their own "
      + "untouched locals")
  void binaryCallReadsEveryLaneFromTheSources() {
    for (int lanes : new int[] {2, 4, 8}) {
      byte[] bytes = VarkaEmitterFixtures.emit(List.of(new MathBinary(MathFn.ATAN2, X, Y)), 2, 0,
          VarkaMatrixRuns.BASE.withStripCalls(false).withLanesOverride(lanes)).bytes();
      var methods = methodsCalling(bytes, "atan2");
      assertFalse(methods.isEmpty(), "no method calls atan2 at " + lanes + " lanes");
      for (var code : methods) {
        Set<Integer> xSlots = new HashSet<>();
        Set<Integer> ySlots = new HashSet<>();
        int calls = 0;
        for (int i = 0; i < code.size(); i++) {
          if (!isCall(code.get(i), "atan2")) {
            continue;
          }
          calls++;
          // [aload x, <index>, lane, aload y, <index>, lane, atan2]
          assertTrue(isLaneRead(code.get(i - 1)) && isLaneRead(code.get(i - 4)),
              lanes + " lanes, call " + calls);
          assertTrue(code.get(i - 3) instanceof LoadInstruction
              && code.get(i - 6) instanceof LoadInstruction, lanes + " lanes, call " + calls);
          int x = ((LoadInstruction) code.get(i - 6)).slot();
          int y = ((LoadInstruction) code.get(i - 3)).slot();
          assertTrue(x != y, "the two operands are two locals, " + x + " both, at call " + calls);
          xSlots.add(x);
          ySlots.add(y);
        }
        assertEquals(0, calls % lanes, "one call per lane at " + lanes + " lanes");
        // A call's operands are two locals, the same at every lane of the node.
        assertTrue(xSlots.size() <= calls / lanes && ySlots.size() <= calls / lanes,
            "the lanes of one node read one local each: " + xSlots + " " + ySlots);
      }
    }
  }
}
