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
import java.lang.classfile.Instruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathUnary;

/**
 * {@code stripCalls} (VARKA-784): a dense loop body runs its per-lane library calls as a scalar
 * strip, chunk by chunk, and answers what the per-lane form and the scalar {@code Math} method
 * answer, bit for bit. Held here: the answers of one-operand, two-operand, nested and shared
 * calls at two, four and eight lanes, at lengths on both sides of every chunk size the shapes
 * have (512 to 2048 rows) and with a remainder, with and without nulls (the masked body, which
 * keeps the per-lane form); the dense loop's bytes, which hold one library call a call node and no
 * lane extraction under the option and the unrolled calls without it; the scratch the kernel asks
 * for; and the planted fault's class, which the strip's scalar loop must call as well.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaStripCallsSuite {

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);
  private static final ColumnRef Y = new ColumnRef(1, LaneType.DOUBLE);

  /** Chunks are 2048 rows for one plane, 1024 for two and 512 for three or four. */
  private static final int[] LENGTHS =
      {1, 3, 8, 9, 63, 100, 511, 512, 513, 1023, 1025, 2047, 2049, 4100};

  private static final List<IntPredicate> PATTERNS = List.of(i -> false, i -> i % 5 == 3);

  private static final VarkaVectorIR SIN_X = new MathUnary(MathFn.SIN, X);

  /** A kernel shape: its outputs, how many columns it reads, and its strip planes. */
  private record Shape(String name, List<VarkaVectorIR> roots, int columns, int planes) {}

  private static final List<Shape> SHAPES = List.of(
      new Shape("tanh(x)", List.of(new MathUnary(MathFn.TANH, X)), 1, 1),
      new Shape("atan2(x, y)", List.of(new MathBinary(MathFn.ATAN2, X, Y)), 2, 2),
      new Shape("sin(cos(x))",
          List.of(new MathUnary(MathFn.SIN, new MathUnary(MathFn.COS, X))), 1, 2),
      new Shape("atan2(sin(x), cos(y))", List.of(new MathBinary(MathFn.ATAN2, SIN_X,
          new MathUnary(MathFn.COS, Y))), 2, 4),
      new Shape("sin(x) and cos(sin(x))",
          List.of(SIN_X, new MathUnary(MathFn.COS, SIN_X)), 1, 2));

  /**
   * The matrix's configuration with a baked lane count put back: the strip is planned over the
   * baked lanes of the drive lane, so the arm with {@code validityByWidth} off is not run as such
   * here; {@link #unbakedLanesDecline} holds that the planner declines it instead.
   */
  private static VarkaEmitOptions options(int lanes, boolean strip) {
    return VarkaMatrixRuns.BASE.toBuilder().validityByWidth(true).lanesOverride(lanes)
        .stripCalls(strip).build();
  }

  /** The reference answer of {@code node} at one row: the scalar {@code Math} method itself. */
  private static double reference(VarkaVectorIR node, double x, double y) {
    return switch (node) {
      case ColumnRef c -> c.ordinal() == 0 ? x : y;
      case MathUnary u -> call(u.fn(), reference(u.child(), x, y), 0.0);
      case MathBinary b -> call(b.fn(), reference(b.left(), x, y), reference(b.right(), x, y));
      default -> throw new IllegalStateException("not a call shape: " + node);
    };
  }

  private static double call(MathFn fn, double a, double b) {
    return switch (fn) {
      case SIN -> Math.sin(a);
      case COS -> Math.cos(a);
      case TANH -> Math.tanh(a);
      case ATAN2 -> Math.atan2(a, b);
      default -> throw new IllegalStateException("not in the suite's shapes: " + fn);
    };
  }

  private static double inputX(int i) {
    return (i % 17 - 8) * 0.3141592653589793 + i * 1e-3;
  }

  private static double inputY(int i) {
    return (i % 13 - 6) * 0.7 - i * 1e-4;
  }

  /** Runs {@code shape} at {@code length} rows and returns every output's bits and validity. */
  private static long[][] run(VarkaFusedKernel kernel, Shape shape, int length,
      IntPredicate isNull, boolean[][] valid) {
    try (Arena arena = Arena.ofConfined()) {
      Col[] cols = new Col[shape.columns()];
      for (int c = 0; c < cols.length; c++) {
        int column = c;
        cols[c] = VarkaEmitterFixtures.makeLongInput(arena, length,
            i -> isNull.test(i + column),
            i -> Double.doubleToRawLongBits(column == 0 ? inputX(i) : inputY(i)), false);
      }
      int outs = shape.roots().size();
      Output[] outputs = new Output[outs];
      long[] dst = new long[outs];
      long[] dstValidity = new long[outs];
      for (int o = 0; o < outs; o++) {
        outputs[o] = VarkaEmitterFixtures.makeLongOutput(arena, length);
        dst[o] = outputs[o].data().address();
        dstValidity[o] = outputs[o].validity().address();
      }
      long[] src = new long[cols.length];
      long[] srcValidity = new long[cols.length];
      int[] nullCounts = new int[cols.length];
      for (int c = 0; c < cols.length; c++) {
        src[c] = cols[c].data().address();
        srcValidity[c] = cols[c].validityAddress(length);
        nullCounts[c] = cols[c].nullCount();
      }
      int status = kernel.run(src, srcValidity, nullCounts, dst, dstValidity, new int[0],
          new long[0], length, VarkaEmitterTestSupport.scratch(kernel, length));
      assertEquals(0, status, shape.name() + ": the kernel declined a batch");
      long[][] bits = new long[outs][length];
      for (int o = 0; o < outs; o++) {
        for (int i = 0; i < length; i++) {
          bits[o][i] = outputs[o].data().get(ValueLayout.JAVA_LONG, i * 8L);
          valid[o][i] = (outputs[o].validity().get(ValueLayout.JAVA_BYTE, i / 8L)
              >> (i % 8) & 1) != 0;
        }
      }
      return bits;
    }
  }

  @Test
  @DisplayName("every answer under stripCalls is Math's, at every width, across chunk "
      + "boundaries, with and without nulls")
  void answersAreTheScalarMethods() {
    for (int lanes : new int[] {2, 4, 8}) {
      for (Shape shape : SHAPES) {
        var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
            shape.columns(), 0, options(lanes, true)));
        try {
          for (int length : LENGTHS) {
            for (IntPredicate isNull : PATTERNS) {
              boolean[][] valid = new boolean[shape.roots().size()][length];
              long[][] bits = run(loaded.kernel(), shape, length, isNull, valid);
              for (int o = 0; o < bits.length; o++) {
                for (int i = 0; i < length; i++) {
                  String where = shape.name() + ", " + lanes + " lanes, length " + length
                      + ", row " + i;
                  boolean expectValid = !isNull.test(i) && (shape.columns() < 2
                      || !isNull.test(i + 1));
                  assertEquals(expectValid, valid[o][i], where + ": validity");
                  if (expectValid) {
                    assertEquals(
                        Double.doubleToRawLongBits(reference(shape.roots().get(o), inputX(i),
                            inputY(i))),
                        bits[o][i], where + ": bits of output " + o);
                  }
                }
              }
            }
          }
        } finally {
          loaded.loader().release();
        }
      }
    }
  }

  /** The invocations of every method of {@code bytes} whose name starts with {@code prefix}. */
  private static List<InvokeInstruction> invokes(byte[] bytes, String prefix) {
    var found = new ArrayList<InvokeInstruction>();
    for (var method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty() || !method.methodName().stringValue().startsWith(prefix)) {
        continue;
      }
      for (var element : method.code().get()) {
        if (element instanceof Instruction i && i instanceof InvokeInstruction call) {
          found.add(call);
        }
      }
    }
    return found;
  }

  private static long count(List<InvokeInstruction> invokes, String name) {
    return invokes.stream().filter(i -> i.name().stringValue().equals(name)).count();
  }

  @Test
  @DisplayName("under stripCalls the dense loop holds one library call a call node and no "
      + "lane extraction, and the masked loop keeps the per-lane form")
  void denseLoopHasNoLaneTraffic() {
    for (int lanes : new int[] {2, 4, 8}) {
      Shape shape = SHAPES.get(3);
      byte[] strip = VarkaEmitterFixtures.emit(shape.roots(), 2, 0, options(lanes, true)).bytes();
      byte[] plain = VarkaEmitterFixtures.emit(shape.roots(), 2, 0, options(lanes, false)).bytes();
      String where = shape.name() + " at " + lanes + " lanes";
      var dense = invokes(strip, "loopDense");
      assertEquals(0, count(dense, "lane") + count(dense, "withLane"), where + ": lane traffic");
      assertEquals(3, dense.stream().filter(i -> i.owner().asInternalName()
          .equals("java/lang/Math") && !i.name().stringValue().equals("min")).count(),
          where + ": one library call a node");
      assertTrue(count(dense, "intoMemorySegment") >= 4, where + ": operand stores");
      var masked = invokes(strip, "loopMasked");
      assertEquals(3L * lanes, masked.stream().filter(i -> i.owner().asInternalName()
          .equals("java/lang/Math") && !i.name().stringValue().equals("min")).count(),
          where + ": the masked loop keeps one call a lane");
      var unstripped = invokes(plain, "loopDense");
      assertTrue(count(unstripped, "withLane") > 0, where + ": the lane form without the option");
    }
  }

  @Test
  @DisplayName("the planted fault's other class is the one the strip's scalar loop calls")
  void plantedFaultReachesTheStrip() {
    Shape shape = SHAPES.get(0);
    var planted = options(4, true).withFloatingFault(FloatingFault.MATH_OTHER_CLASS);
    var dense = invokes(VarkaEmitterFixtures.emit(shape.roots(), 1, 0, planted).bytes(),
        "loopDense");
    assertTrue(dense.stream().anyMatch(i -> i.name().stringValue().equals("tanh")
        && i.owner().asInternalName().equals("java/lang/StrictMath")), "tanh on StrictMath");
    assertFalse(dense.stream().anyMatch(i -> i.name().stringValue().equals("tanh")
        && i.owner().asInternalName().equals("java/lang/Math")), "no tanh on Math");
  }

  @Test
  @DisplayName("a call kernel with no baked lane count is declined, with stripCalls on")
  void unbakedLanesDecline() {
    var unbaked = VarkaMatrixRuns.BASE.toBuilder().validityByWidth(false).stripCalls(true).build();
    for (Shape shape : SHAPES) {
      String why = VarkaKernelPlan.refusalOf(shape.roots(), unbaked)
          .orElseThrow(() -> new AssertionError(shape.name() + " was not declined"));
      assertTrue(why.contains(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL), why);
    }
  }

  @Test
  @DisplayName("a kernel with a condition keeps the per-lane form, whatever the option")
  void conditionsKeepTheLaneForm() {
    var root = new VarkaVectorIR.IfElse(
        new VarkaVectorIR.Compare(VarkaVectorIR.CompareOp.GT, X, Y), SIN_X, Y);
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(root), 2, 0, options(4, true)));
    try {
      assertEquals(0, loaded.kernel().scratchBytesPerRow());
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("a kernel with strip calls asks for eight bytes a row for each plane and none "
      + "without the option")
  void scratchIsThePlanes() {
    for (Shape shape : SHAPES) {
      var on = VarkaEmitterFixtures.load(
          VarkaEmitterFixtures.emit(shape.roots(), shape.columns(), 0, options(4, true)));
      var off = VarkaEmitterFixtures.load(
          VarkaEmitterFixtures.emit(shape.roots(), shape.columns(), 0, options(4, false)));
      try {
        assertEquals(8 * shape.planes(), on.kernel().scratchBytesPerRow(), shape.name());
        assertEquals(0, off.kernel().scratchBytesPerRow(), shape.name());
      } finally {
        on.loader().release();
        off.loader().release();
      }
    }
  }
}
