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
package org.apache.spark.sql.catalyst.expressions.codegen;

import java.util.Optional;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.Abs;
import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Divide;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.Signum;
import org.apache.spark.sql.catalyst.expressions.Sqrt;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.ToDegrees;
import org.apache.spark.sql.catalyst.expressions.ToRadians;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypeId;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.optimizer.NormalizeNaNAndZero;
import org.apache.spark.sql.types.DataType;

/**
 * The floating arithmetic family (VARKA-342): Spark's {@code +}, {@code -}, {@code *},
 * negation and {@code abs} over {@code DOUBLE} and {@code FLOAT}, and {@code /}, {@code sqrt},
 * {@code signum}, {@code degrees} and {@code radians} over {@code DOUBLE}, the only type Spark
 * gives the division and the math functions; another operand reaches them under a cast to
 * double, which the floating casts family lowers (VARKA-343). A {@code BIGINT} one is left to the
 * row engine at the default emit level and fuses where a session names a level (level 3 in one
 * instruction, below it by exact AVX2 forms) or asks for the host's on one with AVX512DQ or a
 * long species of 256 bits or more, as that family's switch says. {@code signum} also takes
 * either interval type and answers a double.
 *
 * <p>Every form has one answer, the IEEE operation {@code java.lang.Math} or Java's operator
 * computes, so each is a lanewise operation on the operand's own lane, with the operands in
 * Spark's order and no algebraic rewrite, and is exact by construction. The arithmetic is the
 * integral lanes' {@link IntArith} and {@link IntNeg} at a floating lane; the square root is a
 * {@link MathUnary}. Only the division has a mode, the zero divisor's disposal: null under
 * LEGACY and TRY ({@code try_divide} is LEGACY's division), the batch handed to the row engine
 * under ANSI, which raises {@code DIVIDE_BY_ZERO}; a non-zero literal divisor needs no test, as
 * in Spark, and a literal zero declines by name.
 *
 * <p>{@code %}, {@code mod}, {@code try_mod} and {@code pmod} over {@code DOUBLE} and
 * {@code FLOAT} (VARKA-346, part 346a) are a {@link FloatRemainder}, Java's {@code %},
 * {@code pmod} being Spark's {@code MathUtils.pmod} over two of them, with the division's zero
 * test and disposal around them, a {@code FLOAT} pair through its widened doubles.
 *
 * <p>The family also owns the canonicalisation ({@link CanonicalFloat}, VARKA-337 2.1), the
 * value of Spark's {@code NormalizeNaNAndZero}: {@code -0.0} to {@code 0.0} and every NaN to the
 * canonical NaN, wherever another family's lowering builds it too. Spark puts that expression
 * only in the keys a join, a window or an aggregate evaluates, so no projection or filter holds
 * it today; the arm is the one place a later key operator takes the node from.
 */
final class VarkaFloatingCompiler {

  private VarkaFloatingCompiler() {
  }

  /** The family's claim: a node whose own value is floating and whose form it lowers, or null. */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<LaneType> lane = floatingLane(e.dataType());
    if (lane.isEmpty()) {
      return null;
    }
    LaneType l = lane.get();
    return switch (e) {
      case Add a -> () -> binary(IntOp.ADD, Overflow.WRAP, a.left(), a.right(), l, inputs,
          literals, sink);
      case Subtract a -> () -> binary(IntOp.SUB, Overflow.WRAP, a.left(), a.right(), l, inputs,
          literals, sink);
      case Multiply a -> () -> binary(IntOp.MUL, Overflow.WRAP, a.left(), a.right(), l, inputs,
          literals, sink);
      case Divide d when l == LaneType.DOUBLE -> () -> divide(d, inputs, literals, sink);
      case Remainder r -> () -> remainder(r, r.left(), r.right(), false, l,
          EvalMode$.MODULE$.ANSI().equals(r.evalMode()), inputs, literals, sink);
      case Pmod p -> () -> remainder(p, p.left(), p.right(), true, l,
          EvalMode$.MODULE$.ANSI().equals(p.evalMode()), inputs, literals, sink);
      case NormalizeNaNAndZero z -> () -> operand(z.child(), l, inputs, literals, sink)
          .map(CanonicalFloat::of);
      case UnaryMinus n -> () -> operand(n.child(), l, inputs, literals, sink)
          .map(x -> negate(x, l, literals, sink));
      case Abs a -> () -> operand(a.child(), l, inputs, literals, sink)
          .map(x -> new IntNeg(Overflow.WRAP, x, true));
      case Sqrt q when l == LaneType.DOUBLE -> () -> operand(q.child(), l, inputs, literals, sink)
          .map(x -> new MathUnary(MathFn.SQRT, x));
      // `Math.toDegrees` and `Math.toRadians` are one multiply by a private constant, so the
      // constant is read from the JDK's own function at 1.0 rather than retyped: the product is
      // then the function's bits on every input, which a test pins against the JDK.
      case ToDegrees t when l == LaneType.DOUBLE -> () -> scale(t.child(), degreesPerRadian(sink),
          inputs, literals, sink);
      case ToRadians t when l == LaneType.DOUBLE -> () -> scale(t.child(), Math.toRadians(1.0),
          inputs, literals, sink);
      case Signum g when l == LaneType.DOUBLE && floatingLane(g.child().dataType()).isPresent()
          -> () -> signum(g, inputs, literals, sink);
      // Signum over an interval, its lane read once; any other operand type is not claimed.
      case Signum g when l == LaneType.DOUBLE -> intervalLane(g.child().dataType())
          .<VarkaFamilyArm>map(countLane -> () -> intervalSignum(g, countLane, inputs, literals,
              sink))
          .orElse(null);
      default -> null;
    };
  }

  /** The floating lane of {@code t}, or empty for any other type. */
  static Optional<LaneType> floatingLane(DataType t) {
    return VarkaTypes.lane(t).filter(LaneType::isFloating);
  }

  /**
   * The lane of an interval type, as {@link VarkaTypes#lane} reads it: {@code INT} for a
   * year-month interval's months, {@code LONG} for a day-time interval's microseconds; empty for
   * any other type.
   */
  static Optional<LaneType> intervalLane(DataType t) {
    return VarkaTypes.of(t)
        .filter(id -> id == VarkaTypeId.YM_INTERVAL || id == VarkaTypeId.DT_INTERVAL)
        .flatMap(id -> VarkaTypes.lane(t));
  }

  /**
   * An operand on {@code lane}: anything {@code compileNode} lowers to that lane. An operand
   * computed on another lane declines with its lane named, since the two kinds do not mix
   * without a conversion.
   */
  private static Optional<VarkaVectorIR> operand(
      Expression e, LaneType lane, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> x = VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
    if (x.isPresent() && x.get().laneType() != lane) {
      return sink.decline("a floating operand computed on the " + x.get().laneType() + " lane",
          e);
    }
    return x;
  }

  private static Optional<VarkaVectorIR> binary(
      IntOp op, Overflow mode, Expression left, Expression right, LaneType lane,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> x = operand(left, lane, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    Optional<VarkaVectorIR> y = operand(right, lane, inputs, literals, sink);
    if (y.isEmpty()) {
      return y;
    }
    return Optional.of(new IntArith(op, mode, x.get(), y.get()));
  }

  /**
   * {@code x / y}, Spark's {@code DivModLike} over doubles. A literal divisor is known at compile
   * time: zero, of either sign, declines by name, since every live lane would be null or raised;
   * any other value divides with no test, as Spark's own {@code isZero} check is dropped for it.
   * A computed divisor is tested lane by lane, the mode saying what a zero means.
   */
  private static Optional<VarkaVectorIR> divide(
      Divide d, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Overflow mode;
    if (d.right() instanceof Literal l && l.value() instanceof Double v) {
      if (v == 0.0) {
        return sink.decline("a division by a literal zero", d);
      }
      mode = Overflow.WRAP;
    } else {
      mode = EvalMode$.MODULE$.ANSI().equals(d.evalMode()) ? Overflow.FAIL : Overflow.NULL;
    }
    return binary(IntOp.DIV, mode, d.left(), d.right(), LaneType.DOUBLE, inputs, literals, sink);
  }

  /**
   * {@code x % y} or {@code pmod(x, y)} over doubles, Spark's {@code Remainder} and {@code Pmod}:
   * Java's {@code %}, and for {@code pmod} {@code MathUtils.pmod}'s {@code r = x % y;
   * r < 0 ? (r + y) % y : r}, whose {@code r + y} is the lane's own addition. Spark's
   * {@code DivModLike} tests the divisor first: a zero of either sign is null under LEGACY and
   * TRY and raises under ANSI. That test is the floating division's, whose own zero test nulls
   * the lane or declines the batch exactly where the divisor is zero, so the value there is the
   * division's and everywhere else the remainder's. A non-zero literal divisor drops the test, as
   * in Spark, and a literal zero declines by name. A {@code FLOAT} pair is the double form over
   * its widened operands, narrowed at the end, which is exact ({@code VARKA-346.md} 2.5). Both
   * lanes decline where C2 lowers no mask of the double lane (VARKA-689).
   */
  private static Optional<VarkaVectorIR> remainder(Expression e, Expression left,
      Expression right, boolean positive, LaneType lane, boolean ansi, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    boolean literalDivisor = false;
    if (right instanceof Literal l && (l.value() instanceof Double || l.value() instanceof Float)) {
      if (((Number) l.value()).doubleValue() == 0.0) {
        return sink.decline("a remainder by a literal zero", e);
      }
      literalDivisor = true;
    }
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON, e);
    }
    Optional<VarkaVectorIR> x = operand(left, lane, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    Optional<VarkaVectorIR> y = operand(right, lane, inputs, literals, sink);
    if (y.isEmpty()) {
      return y;
    }
    // A float pair is widened, exactly; its remainder is a float, so the narrowing is exact.
    boolean narrow = lane == LaneType.FLOAT;
    VarkaVectorIR a = narrow ? new ConvertLane(x.get(), LaneType.DOUBLE) : x.get();
    VarkaVectorIR b = narrow ? new ConvertLane(y.get(), LaneType.DOUBLE) : y.get();
    VarkaVectorIR r = new FloatRemainder(a, b);
    if (positive) {
      VarkaVectorIR zero = doubleSlot(0.0, sink);
      VarkaVectorIR sum = new IntArith(IntOp.ADD, Overflow.WRAP, r, b);
      // Spark's r + y over floats is the binary32 sum, the double sum of two floats narrowed:
      // binary64's 53 bits are at least 2 * 24 + 2, so the two roundings are one.
      if (narrow) {
        sum = new ConvertLane(new ConvertLane(sum, LaneType.FLOAT), LaneType.DOUBLE);
      }
      r = new IfElse(new Compare(CompareOp.LT, r, zero), new FloatRemainder(sum, b), r);
    }
    if (!literalDivisor) {
      Overflow mode = ansi ? Overflow.FAIL : Overflow.NULL;
      r = new IfElse(new Compare(CompareOp.EQ, b, doubleSlot(0.0, sink)),
          new IntArith(IntOp.DIV, mode, a, b), r);
    }
    return Optional.of(narrow ? new ConvertLane(r, LaneType.FLOAT) : r);
  }

  /**
   * {@code -x}: the sign bit flipped, so {@code 0.0} answers {@code -0.0}. Under the compile's
   * fault {@link FloatingFault#NEGATION_AS_SUBTRACTION}, {@code 0.0 - x} instead.
   */
  private static VarkaVectorIR negate(VarkaVectorIR x, LaneType lane, VarkaSlotTable literals,
      DeclineSink sink) {
    if (sink.floatingFault() != FloatingFault.NEGATION_AS_SUBTRACTION) {
      return new IntNeg(Overflow.WRAP, x);
    }
    VarkaVectorIR zero = lane == LaneType.DOUBLE ? doubleSlot(0.0, sink)
        : VarkaNodeCompiler.slot(Float.floatToRawIntBits(0.0f), LaneType.FLOAT, literals);
    return new IntArith(IntOp.SUB, Overflow.WRAP, zero, x);
  }

  /**
   * {@code Math.toDegrees(1.0)}, the factor {@code degrees} multiplies by; under the compile's
   * fault {@link FloatingFault#DEGREES_ROUNDED}, that constant rounded to nine digits.
   */
  private static double degreesPerRadian(DeclineSink sink) {
    return sink.floatingFault() == FloatingFault.DEGREES_ROUNDED ? 57.2957795
        : Math.toDegrees(1.0);
  }

  /** {@code x * k}, {@code k} a double constant. */
  private static Optional<VarkaVectorIR> scale(
      Expression child, double k, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    return operand(child, LaneType.DOUBLE, inputs, literals, sink)
        .map(x -> new IntArith(IntOp.MUL, Overflow.WRAP, x, doubleSlot(k, sink)));
  }

  /**
   * {@code signum(x)}: {@code -1.0} where {@code x < 0.0}, {@code 1.0} where {@code x > 0.0} and
   * {@code x} is not NaN, and {@code x} itself everywhere else - both zeros, which keep their
   * sign, and NaN, which keeps its payload, as {@code Math.signum} returns its operand for
   * them. The comparisons are the lane's, in Spark's order, where NaN is greater than every
   * number, so {@code x > 0.0} alone would answer {@code 1.0} for NaN, and {@code -0.0 < 0.0}
   * is false. The last arm is {@code x} so that a null operand, whose conditions are unknown
   * and take the else arm, answers null.
   *
   * <p>On a host whose 64-bit species have two lanes or fewer
   * ({@link DeclineSink#declinesTwoLaneChecks}) the form declines: its NaN tests, compares and
   * blends are all masks of the double lane, which C2 does not lower there, and it ran at 0.2
   * times the row path on the 128-bit EPYC run (VARKA-798). The decline is made before the
   * operand is compiled, so it leaves no slot behind.
   */
  private static Optional<VarkaVectorIR> signum(
      Signum g, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_SIGNUM_REASON, g);
    }
    return operand(g.child(), LaneType.DOUBLE, inputs, literals, sink).map(x -> {
      var zero = doubleSlot(0.0, sink);
      var positive = new And(new Compare(CompareOp.GT, x, zero), new Not(new Compare(CompareOp.EQ,
          x, VarkaNodeCompiler.nanSlot(LaneType.DOUBLE, literals, sink))));
      return new IfElse(new Compare(CompareOp.LT, x, zero), doubleSlot(-1.0, sink),
          new IfElse(positive, doubleSlot(1.0, sink), x));
    });
  }

  /**
   * {@code signum(m)} over an interval's month or microsecond count {@code m}: Spark's
   * {@code Math.signum} of the count as a double, so {@code -1.0}, {@code 0.0} or {@code 1.0},
   * a zero count answering {@code +0.0}. Built as {@code (double) ((m > 0) - (m < 0))}: each
   * comparison as its one or zero, a {@link CondValue} on the count's own lane, the difference
   * there, narrowed to the int lane from the long one, then {@code I2D}, which is exact and
   * intrinsic on every x86 host. A {@code CondValue} is null where its condition is unknown, so a
   * null count answers null; a choice among the three doubles would take its last arm there and
   * answer {@code 0.0}. No conversion from a long is needed, so the day-time form fuses on hosts
   * without AVX512DQ too.
   */
  private static Optional<VarkaVectorIR> intervalSignum(
      Signum g, LaneType lane, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> count = VarkaNodeCompiler.compileNode(g.child(), inputs, literals,
        sink);
    if (count.isPresent() && count.get().laneType() != lane) {
      return sink.decline("an interval count computed on the " + count.get().laneType()
          + " lane, not its type's " + lane + " lane", g.child());
    }
    return count.map(m -> {
      VarkaVectorIR zero = VarkaNodeCompiler.bitsSlot(0, lane, literals, sink);
      VarkaVectorIR sign = new IntArith(IntOp.SUB, Overflow.WRAP,
          new CondValue(new Compare(CompareOp.GT, m, zero), lane),
          new CondValue(new Compare(CompareOp.LT, m, zero), lane));
      return new ConvertLane(lane == LaneType.LONG ? new NarrowLane(sign, LaneType.INT) : sign,
          LaneType.DOUBLE);
    });
  }

  private static VarkaVectorIR doubleSlot(double v, DeclineSink sink) {
    return VarkaNodeCompiler.doubleSlot(v, sink);
  }
}
