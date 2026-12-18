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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import java.util.function.IntToDoubleFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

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
   * here; {@link #unbakedLanesDecline} holds that the planner declines it instead. The shapes with
   * a condition hold guards qualified by their arms, so {@code guardUnderArm} is pinned on;
   * {@link #guardUnderArmOff} holds the other form.
   */
  private static VarkaEmitOptions options(int lanes, boolean strip) {
    return VarkaMatrixRuns.BASE.toBuilder().validityByWidth(true).guardUnderArm(true)
        .lanesOverride(lanes).stripCalls(strip).build();
  }

  /** {@link #options(int, boolean)} with the guard-under-arm option pinned. */
  private static VarkaEmitOptions options(int lanes, boolean strip, boolean guardUnderArm) {
    return options(lanes, strip).withGuardUnderArm(guardUnderArm);
  }

  /** The reference answer of {@code node} at one row: the scalar {@code Math} method itself. */
  private static double reference(VarkaVectorIR node, double x, double y) {
    return switch (node) {
      case ColumnRef c -> c.ordinal() == 0 ? x : y;
      case MathUnary u -> call(u.fn(), reference(u.child(), x, y), 0.0);
      case MathBinary b -> call(b.fn(), reference(b.left(), x, y), reference(b.right(), x, y));
      case IfElse e -> holds(e.cond(), x, y) ? reference(e.thenNode(), x, y)
          : reference(e.elseNode(), x, y);
      case IntArith a -> reference(a.left(), x, y) / reference(a.right(), x, y);
      default -> throw new IllegalStateException("not a call shape: " + node);
    };
  }

  private static boolean holds(VarkaVectorIR cond, double x, double y) {
    if (cond instanceof Compare c) {
      double l = reference(c.left(), x, y);
      double r = reference(c.right(), x, y);
      return switch (c.op()) {
        case GT -> l > r;
        case LT -> l < r;
        default -> throw new IllegalStateException("not in the suite's shapes: " + c.op());
      };
    }
    throw new IllegalStateException("not a condition shape: " + cond);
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
    return runRaw(kernel, shape, length, isNull, valid, StripInputs.DEFAULT, 0);
  }

  /** The two columns' values at row {@code i}. */
  private record StripInputs(IntToDoubleFunction x, IntToDoubleFunction y) {
    static final StripInputs DEFAULT = new StripInputs(
        VarkaStripCallsSuite::inputX, VarkaStripCallsSuite::inputY);
  }

  /** {@link #run} answering {@code status}, which it asserts the kernel's to be. */
  private static long[][] runRaw(VarkaFusedKernel kernel, Shape shape, int length,
      IntPredicate isNull, boolean[][] valid, StripInputs in, int status) {
    try (Arena arena = Arena.ofConfined()) {
      Col[] cols = new Col[shape.columns()];
      for (int c = 0; c < cols.length; c++) {
        int column = c;
        cols[c] = VarkaEmitterFixtures.makeLongInput(arena, length,
            i -> isNull.test(i + column),
            i -> Double.doubleToRawLongBits(column == 0 ? in.x().applyAsDouble(i)
                : in.y().applyAsDouble(i)), false);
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
      int got = kernel.run(src, srcValidity, nullCounts, dst, dstValidity, new int[0],
          new long[0], length, VarkaEmitterTestSupport.scratch(kernel, length));
      assertEquals(status, got, shape.name() + ": the kernel's status for the batch");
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

  private static final VarkaVectorIR COS_Y = new MathUnary(MathFn.COS, Y);
  private static final VarkaVectorIR COS_X = new MathUnary(MathFn.COS, X);
  private static final Compare X_GT_Y = new Compare(CompareOp.GT, X, Y);
  private static final VarkaVectorIR X_OVER_Y = new IntArith(IntOp.DIV, Overflow.FAIL, X, Y);

  /**
   * Shapes with a condition (VARKA-784b): {@code planes} is the strip's scratch, 0 where the plan
   * declines the kernel, as {@link #conditionAtItsCallsLevelDeclines} holds.
   */
  private static final List<Shape> COND_SHAPES = List.of(
      new Shape("if (x > y) sin(x) else cos(y)",
          List.of(new IfElse(X_GT_Y, SIN_X, COS_Y)), 2, 2),
      new Shape("sin(if (x > y) x else y)",
          List.of(new MathUnary(MathFn.SIN, new IfElse(X_GT_Y, X, Y))), 2, 1),
      new Shape("if (sin(x) > cos(y)) x else y",
          List.of(new IfElse(new Compare(CompareOp.GT, SIN_X, COS_Y), X, Y)), 2, 2),
      new Shape("atan2(if (x > y) sin(x) else y, cos(x)), a blend between two levels",
          List.of(new MathBinary(MathFn.ATAN2, new IfElse(X_GT_Y, SIN_X, Y), COS_X)), 2, 4),
      new Shape("if (x > y) atan2(sin(x), y) else sin(cos(y)), a call under each arm",
          List.of(new IfElse(X_GT_Y, new MathBinary(MathFn.ATAN2, SIN_X, Y),
              new MathUnary(MathFn.SIN, COS_Y))), 2, 5),
      new Shape("if (x > y) sin(x) else cos(y) and sin(x)",
          List.of(new IfElse(X_GT_Y, SIN_X, COS_Y), SIN_X), 2, 2),
      new Shape("sin(if (x > y) x / y else x), a guard under an arm",
          List.of(new MathUnary(MathFn.SIN, new IfElse(X_GT_Y, X_OVER_Y, X))), 2, 1),
      new Shape("if (sin(x) > y) sin(cos(x) / y) else x, a condition below the call's level",
          List.of(new IfElse(new Compare(CompareOp.GT, SIN_X, Y),
              new MathUnary(MathFn.SIN, new IntArith(IntOp.DIV, Overflow.FAIL, COS_X, Y)), X)),
          2, 3),
      new Shape("sin(x) > cos(y), a filter root",
          List.of(new Compare(CompareOp.GT, SIN_X, COS_Y)), 2, 2),
      new Shape("sin(if (x > y) x else x / y), a guard under the else arm",
          List.of(new MathUnary(MathFn.SIN, new IfElse(X_GT_Y, X, X_OVER_Y))), 2, 1),
      new Shape("if (x > y) sin(x / y) else cos(x / y), one guard under both arms, two chains",
          List.of(new IfElse(X_GT_Y, new MathUnary(MathFn.SIN, X_OVER_Y),
              new MathUnary(MathFn.COS, X_OVER_Y))), 2, 2),
      new Shape("if (sin(x) > y) cos(x / y) else x, a condition at the call's level",
          List.of(new IfElse(new Compare(CompareOp.GT, SIN_X, Y),
              new MathUnary(MathFn.COS, X_OVER_Y), X)), 2, 0));

  /**
   * The strip's planes {@code shape} is planned with under the matrix's configuration. The shape
   * whose guard an arm condition qualifies by a call of the guarded call's level declines the
   * strip only while {@code guardUnderArm} qualifies guards by their arms; with it off no arm
   * condition is emitted at a stage, so the strip is taken, its two planes (a call of the
   * condition and the call under the arm).
   */
  private static int plannedPlanes(Shape shape) {
    boolean atLevel = shape == COND_SHAPES.get(COND_SHAPES.size() - 1);
    return atLevel && !VarkaMatrixRuns.BASE.guardUnderArm() ? 2 : shape.planes();
  }

  @Test
  @DisplayName("a kernel with a condition answers the lane form's bits and validity and Math's, "
      + "at every width, across chunk boundaries, with and without nulls")
  void conditionsAnswerLikeTheLaneForm() {
    for (int lanes : new int[] {2, 4, 8}) {
      for (Shape shape : COND_SHAPES) {
        var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
            shape.columns(), 0, options(lanes, true)));
        var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
            shape.columns(), 0, options(lanes, false)));
        try {
          assertEquals(8 * plannedPlanes(shape), strip.kernel().scratchBytesPerRow(),
              shape.name());
          for (int length : LENGTHS) {
            for (IntPredicate isNull : PATTERNS) {
              int outs = shape.roots().size();
              boolean[][] validA = new boolean[outs][length];
              boolean[][] validB = new boolean[outs][length];
              // x / y is checked: a zero y raises, where the arm takes the division
              StripInputs in = new StripInputs(VarkaStripCallsSuite::inputX, i -> inputY(i)
                  + (inputY(i) == 0.0 ? 0.5 : 0.0));
              long[][] a = runRaw(strip.kernel(), shape, length, isNull, validA, in, 0);
              long[][] b = runRaw(plain.kernel(), shape, length, isNull, validB, in, 0);
              for (int o = 0; o < outs; o++) {
                for (int i = 0; i < length; i++) {
                  String where = shape.name() + ", " + lanes + " lanes, length " + length
                      + ", row " + i + ", output " + o;
                  assertEquals(validB[o][i], validA[o][i], where + ": validity");
                  // A filter root writes its selection to the validity bitmap and no data.
                  if (validB[o][i] && !(shape.roots().get(o) instanceof Cond)) {
                    assertEquals(b[o][i], a[o][i], where + ": bits against the lane form");
                    if (!isNull.test(i) && !isNull.test(i + 1)) {
                      assertEquals(Double.doubleToRawLongBits(reference(shape.roots().get(o),
                          in.x().applyAsDouble(i), in.y().applyAsDouble(i))), a[o][i],
                          where + ": bits against Math");
                    }
                  }
                }
              }
            }
          }
        } finally {
          strip.loader().release();
          plain.loader().release();
        }
      }
    }
  }

  private static final Cond SIN_X_LT_Y = new Compare(CompareOp.LT, SIN_X, Y);

  /**
   * Shapes with a null test over a call's condition (VARKA-784c): {@code isNull(sin(x) < y)}
   * and {@code isNotNull} as a filter root, and a long {@code IfElse} whose condition is one
   * crossed from the double lane. A dense body answers a null test over a condition constant and
   * does not emit the condition, so a call only that condition holds declines the strip
   * ({@code planes} 0, {@code Analysis.callsReachedDense}); one an output also holds keeps it.
   */
  private static final List<Shape> NULL_TEST_SHAPES = List.of(
      new Shape("isNull(sin(x) < y), a filter root",
          List.of(new IsNull(SIN_X_LT_Y)), 2, 0),
      new Shape("isNotNull(sin(x) < y), a filter root",
          List.of(new IsNotNull(SIN_X_LT_Y)), 2, 0),
      new Shape("if (isNull(sin(x) < y)) a else b, the condition crossed to the long lane",
          List.of(new IfElse(new CrossLane(new IsNull(SIN_X_LT_Y), LaneType.LONG),
              new ColumnRef(2, LaneType.LONG), new ColumnRef(3, LaneType.LONG))), 4, 0),
      // The call is also an output, so the dense body emits it and the strip is kept.
      new Shape("sin(x) and isNull(sin(x) < y), the call reached by an output",
          List.of(SIN_X, new IsNull(SIN_X_LT_Y)), 2, 1));

  @Test
  @DisplayName("a call under isNull or isNotNull of a condition answers the lane form's "
      + "validity and bits, whichever way the plan goes")
  void callsUnderNullTestsAnswerLikeTheLaneForm() {
    // Without whole-node sharing the grouping splits the outputs, and each group plans only the
    // strip calls its own dense body emits (VARKA-784c): both settings are held here.
    for (boolean share : new boolean[] {true, false}) {
      for (int lanes : new int[] {2, 4, 8}) {
        for (Shape shape : NULL_TEST_SHAPES) {
          var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
              shape.columns(), 0, options(lanes, true).withShareWholeNodes(share)));
          var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
              shape.columns(), 0, options(lanes, false)));
          try {
            assertEquals(8 * shape.planes(), strip.kernel().scratchBytesPerRow(), shape.name());
            for (int length : new int[] {1, 9, 513, 1100}) {
              for (IntPredicate isNull : PATTERNS) {
                int outs = shape.roots().size();
                boolean[][] validA = new boolean[outs][length];
                boolean[][] validB = new boolean[outs][length];
                long[][] a = runRaw(strip.kernel(), shape, length, isNull, validA,
                    StripInputs.DEFAULT, 0);
                long[][] b = runRaw(plain.kernel(), shape, length, isNull, validB,
                    StripInputs.DEFAULT, 0);
                for (int o = 0; o < outs; o++) {
                  for (int i = 0; i < length; i++) {
                    String where = shape.name() + ", " + lanes + " lanes, length " + length
                        + ", row " + i + ", output " + o;
                    assertEquals(validB[o][i], validA[o][i], where + ": validity");
                    if (validB[o][i] && !(shape.roots().get(o) instanceof Cond)) {
                      assertEquals(b[o][i], a[o][i], where + ": bits against the lane form");
                    }
                  }
                }
              }
            }
          } finally {
            strip.loader().release();
            plain.loader().release();
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a guard under an arm condemns the batch only where the arm is taken, as in the "
      + "lane form, with the strip's stages")
  void guardUnderAnArmKeepsItsArm() {
    int length = 1100;
    // y is zero on every 50th row. The shapes divide in the then arm (index 6), the else arm
    // (index 9) or both (index 10, whose guard has two chains and condemns wherever y is zero).
    for (int index : new int[] {6, 9, 10}) {
      Shape shape = COND_SHAPES.get(index);
      for (boolean xPositive : new boolean[] {false, true}) {
        // x > y holds on the zero rows exactly when x is positive: the then arm is taken there.
        boolean armTaken = index == 10 || (index == 6) == xPositive;
        StripInputs in = new StripInputs(i -> xPositive ? 1.0 + i % 7 : -1.0 - i % 7,
            i -> i % 50 == 17 ? 0.0 : 0.25 * (i % 5) - 0.5);
        // Without `guardUnderArm` the division's guard is not qualified by its arm, in the lane
        // form and the strip alike: a zero y condemns the batch whichever arm a row takes.
        boolean condemned = armTaken || !VarkaMatrixRuns.BASE.guardUnderArm();
        int status = condemned ? VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO : 0;
        for (int lanes : new int[] {2, 4, 8}) {
          var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(), 2, 0,
              options(lanes, true)));
          var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(), 2, 0,
              options(lanes, false)));
          try {
            String where = shape.name() + ", " + lanes + " lanes, x positive " + xPositive;
            assertTrue(strip.kernel().scratchBytesPerRow() > 0, where + ": the strip is taken");
            long[][] a = runRaw(strip.kernel(), shape, length, i -> false,
                new boolean[1][length], in, status);
            long[][] b = runRaw(plain.kernel(), shape, length, i -> false,
                new boolean[1][length], in, status);
            if (!condemned) {
              assertArrayEquals(b[0], a[0], where + ": bits against the lane form");
            }
          } finally {
            strip.loader().release();
            plain.loader().release();
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the dense loop of a kernel with a condition holds one library call a call node, "
      + "the blend, and no lane extraction; the masked loop keeps the per-lane form")
  void conditionLoopHasNoLaneTraffic() {
    for (int lanes : new int[] {2, 4, 8}) {
      Shape shape = COND_SHAPES.get(4);
      byte[] strip = VarkaEmitterFixtures.emit(shape.roots(), 2, 0, options(lanes, true)).bytes();
      String where = shape.name() + " at " + lanes + " lanes";
      var dense = invokes(strip, "loopDense");
      assertEquals(0, count(dense, "lane") + count(dense, "withLane"), where + ": lane traffic");
      assertEquals(4, dense.stream().filter(i -> i.owner().asInternalName()
          .equals("java/lang/Math") && !i.name().stringValue().equals("min")).count(),
          where + ": one library call a node");
      assertTrue(count(dense, "blend") > 0, where + ": the blend is kept");
      var masked = invokes(strip, "loopMasked");
      assertEquals(4L * lanes, masked.stream().filter(i -> i.owner().asInternalName()
          .equals("java/lang/Math") && !i.name().stringValue().equals("min")).count(),
          where + ": the masked loop keeps one call a lane");
    }
  }

  @Test
  @DisplayName("a guard whose arm condition holds a call of the stage's level keeps the per-lane "
      + "form: the condition's plane is not filled when the stage runs")
  void conditionAtItsCallsLevelDeclines() {
    Shape shape = COND_SHAPES.get(COND_SHAPES.size() - 1);
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(shape.roots(), 2, 0, options(4, true)));
    try {
      assertEquals(8 * plannedPlanes(shape), loaded.kernel().scratchBytesPerRow());
    } finally {
      loaded.loader().release();
    }
  }

  /**
   * A null test over a call's condition: the shapes whose dense body skips what is under it (part
   * 784f). Where the call is reached only there, part 784c's plan takes no strip
   * ({@code Analysis.callsReachedDense}), so those shapes plan no plane; the last one also returns
   * {@code sin(x)}, so its call is reached and keeps its plane.
   */
  private static final Compare SIN_X_LT_Y_DENSE = new Compare(CompareOp.LT, SIN_X, Y);

  private static final List<Shape> DENSE_NULL_TEST_SHAPES = List.of(
      new Shape("isNull(sin(x) < y), a filter root", List.of(new IsNull(SIN_X_LT_Y_DENSE)), 2, 0),
      new Shape("isNotNull(sin(x) < y), a filter root",
          List.of(new IsNotNull(SIN_X_LT_Y_DENSE)), 2, 0),
      new Shape("if (isNull(sin(x) < y)) x else y",
          List.of(new IfElse(new IsNull(SIN_X_LT_Y_DENSE), X, Y)), 2, 0),
      new Shape("if (isNotNull(sin(x) < y)) x else y, and sin(x)",
          List.of(new IfElse(new IsNotNull(SIN_X_LT_Y_DENSE), X, Y), SIN_X), 2, 1));

  @Test
  @DisplayName("a null test over a condition holding a call emits under stripCalls and answers the "
      + "lane form's bits and validity: the dense body, which answers it constant, has no stage "
      + "for the call")
  void nullTestOverCallCondition() {
    for (int lanes : new int[] {2, 4, 8}) {
      for (Shape shape : DENSE_NULL_TEST_SHAPES) {
        var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
            shape.columns(), 0, options(lanes, true)));
        var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
            shape.columns(), 0, options(lanes, false)));
        try {
          assertEquals(8 * shape.planes(), strip.kernel().scratchBytesPerRow(), shape.name());
          for (int length : new int[] {1, 100, 1025, 4100}) {
            for (IntPredicate isNull : PATTERNS) {
              int outs = shape.roots().size();
              boolean[][] validA = new boolean[outs][length];
              boolean[][] validB = new boolean[outs][length];
              long[][] a = runRaw(strip.kernel(), shape, length, isNull, validA,
                  StripInputs.DEFAULT, 0);
              long[][] b = runRaw(plain.kernel(), shape, length, isNull, validB,
                  StripInputs.DEFAULT, 0);
              for (int o = 0; o < outs; o++) {
                boolean filter = shape.roots().get(o) instanceof Cond;
                for (int i = 0; i < length; i++) {
                  String where = shape.name() + ", " + lanes + " lanes, length " + length
                      + ", row " + i + ", output " + o;
                  assertEquals(validB[o][i], validA[o][i], where + ": validity");
                  if (validB[o][i] && !filter) {
                    assertEquals(b[o][i], a[o][i], where + ": bits against the lane form");
                  }
                }
              }
            }
          }
        } finally {
          strip.loader().release();
          plain.loader().release();
        }
      }
    }
  }

  @Test
  @DisplayName("with guardUnderArm off a guard under an arm condemns wherever it fails, and a "
      + "guard's arm condition holding a call of its level no longer declines the strip")
  void guardUnderArmOff() {
    int length = 1100;
    // y is zero on every 50th row, whichever arm those rows take.
    StripInputs zeros = new StripInputs(i -> 1.0 + i % 7, i -> i % 50 == 17 ? 0.0 : 0.5);
    for (int index : new int[] {6, 9, 10}) {
      Shape shape = COND_SHAPES.get(index);
      for (int lanes : new int[] {2, 4, 8}) {
        var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(), 2, 0,
            options(lanes, true, false)));
        var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(), 2, 0,
            options(lanes, false, false)));
        try {
          String where = shape.name() + ", " + lanes + " lanes";
          assertTrue(strip.kernel().scratchBytesPerRow() > 0, where + ": the strip is taken");
          runRaw(strip.kernel(), shape, length, i -> false, new boolean[1][length], zeros,
              VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO);
          runRaw(plain.kernel(), shape, length, i -> false, new boolean[1][length], zeros,
              VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO);
        } finally {
          strip.loader().release();
          plain.loader().release();
        }
      }
    }
    // Every shape, y never zero: the strip answers the lane form's bits and validity.
    StripInputs nonZero = new StripInputs(VarkaStripCallsSuite::inputX, i -> inputY(i)
        + (inputY(i) == 0.0 ? 0.5 : 0.0));
    for (Shape shape : COND_SHAPES) {
      var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
          shape.columns(), 0, options(4, true, false)));
      var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
          shape.columns(), 0, options(4, false, false)));
      try {
        int outs = shape.roots().size();
        boolean[][] validA = new boolean[outs][length];
        boolean[][] validB = new boolean[outs][length];
        long[][] a = runRaw(strip.kernel(), shape, length, i -> i % 5 == 3, validA, nonZero, 0);
        long[][] b = runRaw(plain.kernel(), shape, length, i -> i % 5 == 3, validB, nonZero, 0);
        for (int o = 0; o < outs; o++) {
          assertArrayEquals(validB[o], validA[o], shape.name() + ": validity");
          if (!(shape.roots().get(o) instanceof Cond)) {
            for (int i = 0; i < length; i++) {
              if (validB[o][i]) {
                assertEquals(b[o][i], a[o][i], shape.name() + ", row " + i + ": bits");
              }
            }
          }
        }
      } finally {
        strip.loader().release();
        plain.loader().release();
      }
    }
    // The last shape holds a call in the arm condition of a guard, at the guard's own level.
    Shape level = COND_SHAPES.get(COND_SHAPES.size() - 1);
    for (int lanes : new int[] {2, 4, 8}) {
      var strip = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(level.roots(), 2, 0,
          options(lanes, true, false)));
      var plain = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(level.roots(), 2, 0,
          options(lanes, false, false)));
      try {
        assertEquals(16, strip.kernel().scratchBytesPerRow(), level.name());
        StripInputs in = new StripInputs(VarkaStripCallsSuite::inputX, i -> inputY(i)
            + (inputY(i) == 0.0 ? 0.5 : 0.0));
        boolean[][] validA = new boolean[1][length];
        boolean[][] validB = new boolean[1][length];
        long[][] a = runRaw(strip.kernel(), level, length, i -> false, validA, in, 0);
        long[][] b = runRaw(plain.kernel(), level, length, i -> false, validB, in, 0);
        assertArrayEquals(b[0], a[0], level.name() + ": bits against the lane form");
        assertArrayEquals(validB[0], validA[0], level.name() + ": validity against the lane form");
      } finally {
        strip.loader().release();
        plain.loader().release();
      }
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

  @Test
  @DisplayName("a chunk's planes are one block of scratch, the planes the chunk's own length "
      + "apart, and the region is the size the kernel asks for")
  void chunkPlanesAreContiguous() {
    // atan2(x, y): two planes, 1024 rows a chunk. 1500 rows are one whole chunk and a partial
    // one of 476 rows, whose block starts at 1024 * 2 * 8 bytes and whose planes are 476 * 8
    // bytes apart; the plane stride is a chunk's, not the batch's (1500 * 8).
    Shape shape = SHAPES.get(1);
    int length = 1500;
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(shape.roots(),
        shape.columns(), 0, options(4, true)));
    try (Arena arena = Arena.ofConfined()) {
      Col x = VarkaEmitterFixtures.makeLongInput(arena, length, i -> false,
          i -> Double.doubleToRawLongBits(inputX(i)), false);
      Col y = VarkaEmitterFixtures.makeLongInput(arena, length, i -> false,
          i -> Double.doubleToRawLongBits(inputY(i)), false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
      long size = (long) loaded.kernel().scratchBytesPerRow() * length;
      assertEquals(16L * length, size, "two planes of eight bytes a row");
      var scratch = arena.allocate(size, 64);
      int got = loaded.kernel().run(
          new long[] {x.data().address(), y.data().address()},
          new long[] {x.validityAddress(length), y.validityAddress(length)},
          new int[] {x.nullCount(), y.nullCount()},
          new long[] {out.data().address()}, new long[] {out.validity().address()},
          new int[0], new long[0], length, scratch.address());
      assertEquals(0, got);
      long stride = 476L * 8;
      for (int k : new int[] {0, 1, 100, 475}) {
        int row = 1024 + k;
        assertEquals(out.data().get(ValueLayout.JAVA_LONG, row * 8L),
            scratch.get(ValueLayout.JAVA_LONG, 1024L * 2 * 8 + k * 8L),
            "the result of row " + row + " is in the block's first plane");
        assertEquals(Double.doubleToRawLongBits(inputY(row)),
            scratch.get(ValueLayout.JAVA_LONG, 1024L * 2 * 8 + stride + k * 8L),
            "the right operand of row " + row + " is a chunk's length past it");
      }
      assertEquals(out.data().get(ValueLayout.JAVA_LONG, 8L * 7),
          scratch.get(ValueLayout.JAVA_LONG, 8L * 7), "the first chunk starts the region");
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("a stripped kernel's priced ops hold the re-walks of its stages: a node under "
      + "two walks weighs once for each")
  void budgetPricesTheStageRewalks() {
    // x / y is under cos (stage 1) and under atan2 (stage 3), so it is emitted twice.
    VarkaVectorIR root = new MathBinary(MathFn.ATAN2,
        new MathUnary(MathFn.SIN, new MathUnary(MathFn.COS, X_OVER_Y)), X_OVER_Y);
    int rewalk = VarkaEmitBudget.weightOf(X_OVER_Y);
    assertTrue(rewalk > 0);
    int plain = VarkaLoopEmitter.runsForTest(List.of(root), options(4, false)).get(0).get(0).ops();
    int strip = VarkaLoopEmitter.runsForTest(List.of(root), options(4, true)).get(0).get(0).ops();
    assertEquals(plain + rewalk, strip);
    // Nothing is walked twice here, so nothing is added.
    VarkaVectorIR chain = new MathUnary(MathFn.SIN, new MathUnary(MathFn.COS, X));
    assertEquals(
        VarkaLoopEmitter.runsForTest(List.of(chain), options(4, false)).get(0).get(0).ops(),
        VarkaLoopEmitter.runsForTest(List.of(chain), options(4, true)).get(0).get(0).ops());
  }
}
