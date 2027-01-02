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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Optional;

import javax.annotation.Nullable;

import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.BRound;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Ceil;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Factorial;
import org.apache.spark.sql.catalyst.expressions.Floor;
import org.apache.spark.sql.catalyst.expressions.Rint;
import org.apache.spark.sql.catalyst.expressions.Round;
import org.apache.spark.sql.catalyst.expressions.RoundBase;
import org.apache.spark.sql.catalyst.expressions.Truncate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes.IntegralRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.RoundMode;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleMode;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleOut;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

/**
 * The rounding family (VARKA-344): {@code rint} over a {@code DOUBLE}; {@code floor},
 * {@code ceil} and {@code ceiling} over the integral operands whose answer is the operand itself;
 * and {@code round}, {@code bround} and {@code truncate} over the integral types and, at a
 * scale from 0 to 22, over a {@code DOUBLE} (VARKA-346).
 *
 * <p>{@code rint} is a {@link RoundToIntegral}, one answer in every mode. {@code floor} and
 * {@code ceil} of a {@code BIGINT} are the operand, Spark's own identity. An {@code INT} operand
 * reaches them as {@code FLOOR(CAST(i AS DOUBLE))}, the first member of their input types the
 * int casts to; an int converts to a double exactly, is its own floor and ceiling, and lies
 * inside the long range that {@code MathUtils.doubleToLong} checks under ANSI, so Spark's answer
 * in both modes is the int widened to the long. That widening is built directly, from the cast's
 * int operand, so the cast itself is never compiled. A {@code DOUBLE} operand needs the
 * double-to-long conversion (row 344b), a {@code SMALLINT} or {@code TINYINT} one the narrow load
 * in a {@code BIGINT} kernel and a {@code FLOAT} one the cast to a double (both row 344c), and a
 * {@code DECIMAL} one the decimal floor and ceiling (row 351); each declines naming that row. A
 * cast from any other type, such as a {@code STRING}, declines naming no row, since no rounding
 * row plans it.
 *
 * <p>{@code round}, {@code bround} and {@code truncate} over {@code TINYINT}, {@code SMALLINT},
 * {@code INT} and {@code BIGINT} at a constant scale are Spark's {@code HALF_UP},
 * {@code HALF_EVEN} and {@code DOWN} of {@code BigDecimal.setScale}. A scale {@code >= 0} is the
 * identity in every mode. A scale {@code -k} over the int lane - an {@code INT}, or a narrow
 * operand widened to it and the answer narrowed back - rounds to a multiple of {@code d = 10^k}
 * by the signed remainder of {@link ConstDivide}'s truncating quotient (see
 * {@link #remainderForm}); the answer wraps, the low bits of the exact rounded integer, which is
 * what Spark's {@code intValue()} (or {@code shortValue()}, {@code byteValue()}) gives under
 * LEGACY. Under ANSI Spark raises where the rounded value leaves the type; the rounding is
 * monotone in the operand, so those operands are two tails, found at compile time by bisection
 * over {@code BigDecimal}'s own answer ({@link #window}), and a {@link GuardedRange} declines a
 * batch holding one, so the row engine raises. A {@code BIGINT} at a negative scale rounds at
 * the long lane: its {@code 10^k} is past what a long holds at {@code k = 19}, and
 * {@link ConstDivide}'s exactness needs a dividend under {@code 2^52}, so the rounding works on
 * the magnitude with a pre-shift, dividing {@code |x| >>> k} by {@code 5^k} (see
 * {@link #roundLong} and {@link #preShiftForm}). {@code int_round.smt2} proves the int lane's
 * steps and windows, and {@code long_round.smt2} and {@code round_divide.smt2} the pre-shift.
 *
 * <p>Public for {@code VarkaProofFiles}, which renders {@code int_round.smt2},
 * {@code long_round.smt2} and {@code round_divide.smt2} from {@link #window},
 * {@link #preShiftLimit}, {@link #preShiftGuard}, {@link #preShiftBound} and
 * {@link #HALF_AT_19}; the family is reached through {@link #arm} alone.
 */
public final class VarkaRoundingCompiler {

  /**
   * The deepest negative scale admitted. Every integral value rounds to 0 long before it, while
   * {@code BigDecimal.setScale} raises at scales near {@code Integer.MIN_VALUE}, an error the
   * kernel would not reproduce.
   */
  static final int MAX_NEGATIVE_SCALE = 100;

  /**
   * Half of {@code 10^19}, {@code 5 * 10^18}: at scale -19 the truncating quotient is 0 for
   * every long, and {@code round} and {@code bround} step away from zero from this magnitude on,
   * where the rounded value leaves the long range.
   */
  public static final long HALF_AT_19 = 5_000_000_000_000_000_000L;

  private VarkaRoundingCompiler() {
  }

  /** The family's claim, or null. */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      case Rint r -> () -> sink.declinesTwoLaneChecks()
          ? sink.decline(VarkaKernelPlan.TWO_LANE_ROUND_REASON, r)
          : operand(r.child(), LaneType.DOUBLE, inputs, literals, sink)
              .map(x -> new RoundToIntegral(RoundMode.RINT, x));
      case Floor f -> () -> floorOrCeil(f, f.child(), RoundMode.FLOOR, f.failOnError(), inputs,
          literals, sink);
      case Ceil c -> () -> floorOrCeil(c, c.child(), RoundMode.CEIL, c.failOnError(), inputs,
          literals, sink);
      case Factorial f -> () -> factorial(f, inputs, literals, sink);
      case Round r -> () -> integral(r, RoundingMode.HALF_UP, r.ansiEnabled(), inputs, literals,
          sink);
      case BRound r -> () -> integral(r, RoundingMode.HALF_EVEN, r.ansiEnabled(), inputs,
          literals, sink);
      case Truncate t -> () -> integral(t, RoundingMode.DOWN, t.ansiEnabled(), inputs, literals,
          sink);
      default -> null;
    };
  }

  private static Optional<VarkaVectorIR> floorOrCeil(
      Expression whole, Expression child, RoundMode mode, boolean ansi, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    DataType t = child.dataType();
    if (DataTypes.LongType.equals(t)) {
      return operand(child, LaneType.LONG, inputs, literals, sink);
    }
    // Before the casts below, so that a FLOAT operand, which the analyzer widens to the double
    // lane, takes the same two-lane decline as a DOUBLE (VARKA-796).
    if (sink.declinesTwoLaneChecks() && floatingOperand(child)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FLOOR_CEIL_REASON, whole);
    }
    if (child instanceof Cast c && DataTypes.DoubleType.equals(t)) {
      DataType from = c.child().dataType();
      if (DataTypes.IntegerType.equals(from)) {
        return operand(c.child(), LaneType.INT, inputs, literals, sink)
            .map(x -> (VarkaVectorIR) new WidenLane(x, LaneType.LONG));
      }
      if (DataTypes.ShortType.equals(from) || DataTypes.ByteType.equals(from)) {
        return sink.decline("floor or ceil over a cast from " + from.simpleString()
            + " to double, which needs the narrow load in a BIGINT kernel (row 344c)", whole);
      }
      if (DataTypes.FloatType.equals(from)) {
        return sink.decline("floor or ceil over a cast from float to double, which needs the"
            + " cast to a double (row 344c)", whole);
      }
      if (!DataTypes.DoubleType.equals(from)) {
        return sink.decline("floor or ceil over a cast from " + from.simpleString()
            + " to double, which no rounding form serves", whole);
      }
    }
    if (DataTypes.DoubleType.equals(t)) {
      return operand(child, LaneType.DOUBLE, inputs, literals, sink)
          .map(x -> roundDouble(x, mode, ansi, literals, sink));
    }
    if (t instanceof DecimalType) {
      return sink.decline("floor or ceil over a decimal (row 351)", whole);
    }
    return sink.decline("floor or ceil over " + t.simpleString(), whole);
  }

  /**
   * Whether {@code child} is a floating value that reaches the double lane: a {@code DOUBLE}
   * that is no cast, a {@code FLOAT}, or the analyzer's cast of a {@code FLOAT} to {@code DOUBLE}.
   * A cast of any other type is not, so a cast of an integral type or a decimal keeps its own
   * outcome: {@code floor(i)} widens its {@code INT} to the long lane and measured 4.4 to 7.2
   * times the row path at 128 bits (VARKA-796).
   */
  private static boolean floatingOperand(Expression child) {
    DataType t = child.dataType();
    if (child instanceof Cast c && DataTypes.DoubleType.equals(t)) {
      return DataTypes.FloatType.equals(c.child().dataType());
    }
    return DataTypes.DoubleType.equals(t) || DataTypes.FloatType.equals(t);
  }

  /**
   * {@code floor} or {@code ceil} of a {@code DOUBLE}, the answer a {@code BIGINT}: the
   * {@link RoundToIntegral} at the long result. Under ANSI Spark's {@code MathUtils.doubleToLong}
   * raises where the rounded value is not NaN and leaves the long, so a {@link GuardedRange}
   * declines a batch holding one, over {@code nanvl(x, 0.0)}: a NaN lane becomes 0, which Spark
   * passes to {@code (long)} as 0, while the range's own floating compare would condemn it
   * ({@code VARKA-344.md} 2.4). The window is {@code [-2^63, 2^63 - 1024]}, the doubles that
   * convert; on the AVX2 MAGIC arm the emission narrows it to {@code |x| < 2^51} itself.
   */
  private static VarkaVectorIR roundDouble(VarkaVectorIR x, RoundMode mode, boolean ansi,
      VarkaSlotTable literals, DeclineSink sink) {
    VarkaVectorIR operand = x;
    if (ansi) {
      operand = GuardedRange.floating(nanToZero(x, literals, sink), -0x1.0p63,
          Math.nextDown(0x1.0p63), Overflow.FAIL);
    }
    return new RoundToIntegral(mode, operand, LaneType.LONG);
  }

  /** {@code nanvl(x, 0.0)}: the operand's NaN lanes as {@code 0.0}, and the operand elsewhere. */
  private static VarkaVectorIR nanToZero(VarkaVectorIR x, VarkaSlotTable literals,
      DeclineSink sink) {
    Cond isNaN = new Compare(CompareOp.EQ, x,
        VarkaNodeCompiler.nanSlot(LaneType.DOUBLE, literals, sink));
    return new IfElse(new And(new IsNotNull(isNaN), isNaN),
        VarkaNodeCompiler.doubleSlot(0.0, sink), x);
  }

  /**
   * {@code factorial(i)}: Spark's table of 21 longs, null outside {@code [0, 20]}. The guard
   * clears the validity of a live lane outside the bounds ({@code NULL}, 343b's disposal), the
   * operand widened to the long lane, and the table is a balanced tree of {@code IfElse} over
   * {@code i < mid} with the leaves the factorials, five levels rather than twenty
   * ({@code VARKA-344.md} 2.6). Each of the tree's nodes is a long-lane mask, so it declines where
   * C2 lowers none (VARKA-689).
   */
  private static Optional<VarkaVectorIR> factorial(Factorial f, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FACTORIAL_REASON, f);
    }
    return operand(f.child(), LaneType.INT, inputs, literals, sink).map(i -> {
      VarkaVectorIR guarded = new GuardedRange(i, 0, 20, Overflow.NULL);
      VarkaVectorIR key = new WidenLane(guarded, LaneType.LONG);
      // The tree's IfElse takes its ELSE arm where its condition is not known true, so an
      // out-of-range lane would answer a leaf. One multiply by a CondValue that is 1 on every
      // live lane and 0 with the guard's cleared validity on the rest carries that validity
      // through: a null or out-of-range operand stays null, as Spark's answer outside is.
      Cond live = new Compare(CompareOp.GE, key, key);
      return new IntArith(IntOp.MUL, Overflow.WRAP, factorialTree(key, 0, 20, sink),
          new CondValue(live, LaneType.LONG));
    });
  }

  /** The factorials of {@code [0, 20]}: {@code 20!} is the last that fits a long. */
  private static final long[] FACTORIALS = {
      1L, 1L, 2L, 6L, 24L, 120L, 720L, 5040L, 40320L, 362880L, 3628800L, 39916800L,
      479001600L, 6227020800L, 87178291200L, 1307674368000L, 20922789888000L,
      355687428096000L, 6402373705728000L, 121645100408832000L, 2432902008176640000L};

  /**
   * The table of {@link #FACTORIALS} as a balanced tree over the keys {@code [lo, hi]}: the
   * {@code i < mid} comparison at each node, so the depth is five for the 21 entries.
   */
  private static VarkaVectorIR factorialTree(VarkaVectorIR i, int lo, int hi, DeclineSink sink) {
    if (lo == hi) {
      return sink.longSlot(FACTORIALS[lo]);
    }
    int mid = (lo + hi + 1) >>> 1;
    return new IfElse(new Compare(CompareOp.LT, i, sink.longSlot(mid)),
        factorialTree(i, lo, mid - 1, sink), factorialTree(i, mid, hi, sink));
  }

  /** An operand compiled to {@code lane}, or empty with the lane named. */
  private static Optional<VarkaVectorIR> operand(
      Expression e, LaneType lane, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    // An int column or literal is no family's node, so compileNode leaves it to the int
    // operand rule, which reads it as the int leaf.
    Optional<VarkaVectorIR> x = lane == LaneType.INT
        ? VarkaNodeCompiler.intOperand(e, inputs, literals, sink)
        : VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
    if (x.isPresent() && x.get().laneType() != lane) {
      return sink.decline("a rounding operand computed on the " + x.get().laneType()
          + " lane, not the " + lane + " one", e);
    }
    return x;
  }

  /**
   * The constant scale of {@code whole}, or empty with the reason noted where it is no constant, is
   * null or fails to evaluate, which leaves the row engine to raise. A checked exception out of
   * Scala code fails it too.
   */
  private static Optional<Integer> foldedScale(RoundBase whole, DeclineSink sink) {
    Expression scale = whole.right();
    if (!scale.foldable()) {
      return sink.decline("a scale that is not a constant", whole);
    }
    try {
      return scale.eval(null) instanceof Integer v
          ? Optional.of(v) : sink.decline("a null scale", whole);
    } catch (Throwable t) {
      if (!NonFatal.apply(t)) {
        throw t;
      }
      return sink.decline("a scale whose evaluation fails", whole);
    }
  }

  private static Optional<VarkaVectorIR> integral(
      RoundBase whole, RoundingMode mode, boolean ansi, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Expression child = whole.left();
    // The four integral types by name, not by lane: a DECIMAL of precision 18 or less is read on
    // the long lane as its unscaled value, and the integer rounding of that value would ignore
    // the scale and the result's type, at a non-negative scale as much as a negative one. A
    // DOUBLE operand is the shortest decimal's rounding (VARKA-346), and a FLOAT one waits for
    // its narrowing.
    DataType t = child.dataType();
    if (DataTypes.DoubleType.equals(t)) {
      return toScale(whole, mode, inputs, literals, sink);
    }
    if (DataTypes.FloatType.equals(t)) {
      return sink.decline("round, bround or truncate over a float, whose answer narrows by "
          + "rounding to odd through row 342's FMA node (row 346)", whole);
    }
    LaneType lane = DataTypes.ByteType.equals(t) ? LaneType.BYTE
        : DataTypes.ShortType.equals(t) ? LaneType.SHORT
        : DataTypes.IntegerType.equals(t) ? LaneType.INT
        : DataTypes.LongType.equals(t) ? LaneType.LONG : null;
    if (lane == null) {
      return sink.decline("round, bround or truncate over " + t.simpleString()
          + (t instanceof DecimalType ? " (rows 351, 363)" : ""), whole);
    }
    Optional<Integer> folded = foldedScale(whole, sink);
    if (folded.isEmpty()) {
      return Optional.empty();
    }
    int scale = folded.get();
    if (scale >= 0) {
      return operand(child, lane, inputs, literals, sink);
    }
    if (scale < -MAX_NEGATIVE_SCALE) {
      return sink.decline("a scale below -" + MAX_NEGATIVE_SCALE, whole);
    }
    if (lane == LaneType.LONG) {
      if (sink.declinesTwoLaneChecks() && losesAtTwoLanes(-scale, mode)) {
        return sink.decline(VarkaKernelPlan.TWO_LANE_ROUND_REASON, whole);
      }
      return operand(child, lane, inputs, literals, sink)
          .map(x -> roundLong(x, -scale, mode, ansi, sink));
    }
    return operand(child, lane, inputs, literals, sink)
        .map(x -> roundInt(x, lane, -scale, mode, ansi, literals));
  }

  /**
   * Whether the rounding of a {@code BIGINT} at scale {@code -k} lost to the row path at two long
   * lanes by more than its division, which needs no mask there now (VARKA-689): a half step beside
   * the guard of the division's input, up to {@code k = 11}, and the two compares of
   * {@code k = 19}. {@code k = 12} and {@code DOWN}, which has no half step, did not
   * clearly lose without it.
   */
  private static boolean losesAtTwoLanes(int k, RoundingMode mode) {
    return mode != RoundingMode.DOWN && (k <= 11 || k == 19);
  }

  /**
   * {@code round}, {@code bround} or {@code truncate} of a {@code DOUBLE} at a constant scale from
   * 0 to 22, a {@link RoundToScale}: Spark rounds the double's shortest decimal, which the node
   * computes in lanes below its scale's band and declines inside it. A negative scale and one
   * above 22, where {@code 10^s} is not an exact double, decline by name, and so does one above 0
   * where C2 lowers no mask of the double lane; scale 0 was timed ahead there (VARKA-689).
   */
  private static Optional<VarkaVectorIR> toScale(RoundBase whole, RoundingMode mode,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Integer> folded = foldedScale(whole, sink);
    if (folded.isEmpty()) {
      return Optional.empty();
    }
    int scale = folded.get();
    if (scale < 0) {
      return sink.decline("round, bround or truncate over a double at a negative scale", whole);
    }
    if (scale > RoundToScale.MAX_SCALE) {
      return sink.decline("round, bround or truncate over a double at a scale above "
          + RoundToScale.MAX_SCALE + ", where 10^s is not an exact double", whole);
    }
    if (scale > 0 && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_ROUND_REASON, whole);
    }
    ScaleMode m = switch (mode) {
      case HALF_UP -> ScaleMode.HALF_UP;
      case HALF_EVEN -> ScaleMode.HALF_EVEN;
      case DOWN -> ScaleMode.DOWN;
      default -> throw VarkaErrors.illegalArgument("no rounding to a scale in mode " + mode);
    };
    return operand(whole.left(), LaneType.DOUBLE, inputs, literals, sink)
        .map(x -> new RoundToScale(m, scale, x, ScaleOut.DOUBLE));
  }

  /**
   * The rounding at scale {@code -k} at the int lane, a narrow operand widened to it and the
   * answer narrowed back, which is the wrap {@code byteValue()} and {@code shortValue()} give.
   */
  private static VarkaVectorIR roundInt(VarkaVectorIR read, LaneType lane, int k,
      RoundingMode mode, boolean ansi, VarkaSlotTable literals) {
    VarkaVectorIR x = lane == LaneType.INT ? read : new WidenLane(read, LaneType.INT);
    VarkaVectorIR guarded = null;
    if (ansi) {
      Optional<IntegralRange> w = window(lane, k, mode);
      if (w.isPresent()) {
        guarded = new GuardedRange(x, w.get().min(), w.get().max(), Overflow.FAIL);
      }
    }
    VarkaVectorIR out;
    if (k > digits(lane)) {
      // 10^k is more than twice every magnitude of the type, so every value rounds to 0, which
      // keeps the operand's validity as a multiply by zero.
      out = new IntArith(IntOp.MUL, Overflow.WRAP, x,
          VarkaNodeCompiler.slot(0, LaneType.INT, literals));
    } else {
      out = remainderForm(x, guarded, BigInteger.TEN.pow(k).intValueExact(), mode, literals);
    }
    return lane == LaneType.INT ? out : new NarrowLane(out, lane);
  }

  /**
   * The rounding at the long lane. {@code 10^k} is a long up to {@code k = 18}, and the
   * conversion route of {@link ConstDivide} is exact only for a dividend under
   * {@link ConstDivide#EXACT_DIVIDEND_BOUND}, so the rounding is {@link #preShiftForm}'s, over
   * the magnitude, whose dividend is {@code |x| >>> k}: the operand is guarded to
   * {@link #preShiftGuard}, {@code |x| < 2^(52 + k)} up to {@code k = 10} and every long but
   * {@code Long.MIN_VALUE} at {@code k = 11}, and a batch with a lane past it declines; from
   * {@code k = 12} every long is inside. ANSI's tails narrow the guard where they reach into it.
   * At {@code k = 19} the quotient is 0 for every long, so the remainder is the operand and needs
   * no division, and from {@code k = 20} every long rounds to 0.
   */
  private static VarkaVectorIR roundLong(VarkaVectorIR x, int k, RoundingMode mode,
      boolean ansi, DeclineSink sink) {
    Optional<IntegralRange> w = ansi ? window(LaneType.LONG, k, mode) : Optional.empty();
    if (k <= 18) {
      long[] ends = preShiftGuard(k);
      long lo = ends[0];
      long hi = ends[1];
      if (w.isPresent()) {
        lo = Math.max(lo, w.get().min());
        hi = Math.min(hi, w.get().max());
      }
      VarkaVectorIR g = lo == Long.MIN_VALUE && hi == Long.MAX_VALUE ? x
          : new GuardedRange(x, lo, hi, Overflow.FAIL);
      return preShiftForm(g, k, lo, hi, mode, sink);
    }
    VarkaVectorIR g = w.isEmpty() ? x
        : new GuardedRange(x, w.get().min(), w.get().max(), Overflow.FAIL);
    if (k >= 20) {
      return new IntArith(IntOp.MUL, Overflow.WRAP, g, sink.longSlot(0L));
    }
    // k = 19: q0 = 0 and r = x; the half is 5 * 10^18 and 10^19 wraps to its low 64 bits.
    long h = HALF_AT_19;
    long dWrapped = BigInteger.TEN.pow(19).longValue();
    if (mode == RoundingMode.DOWN) {
      return new IntArith(IntOp.MUL, Overflow.WRAP, g, sink.longSlot(0L));
    }
    boolean halfUp = mode == RoundingMode.HALF_UP;
    Cond up = new Compare(halfUp ? CompareOp.GE : CompareOp.GT, g, sink.longSlot(h));
    Cond down = new Compare(halfUp ? CompareOp.LE : CompareOp.LT, g, sink.longSlot(-h));
    // CondValue, not IfElse over literals: a null operand leaves both conditions unknown, and
    // the answer must stay null rather than take a literal arm.
    VarkaVectorIR q = new IntArith(IntOp.SUB, Overflow.WRAP, new CondValue(up, LaneType.LONG),
        new CondValue(down, LaneType.LONG));
    return new IntArith(IntOp.MUL, Overflow.WRAP, q, sink.longSlot(dWrapped));
  }

  /**
   * The largest magnitude, inclusive, that the pre-shift at scale {@code -k} admits below
   * {@code k = 12}: {@code 2^(52 + k) - 1} up to {@code k = 10}, and {@code Long.MAX_VALUE} at
   * {@code k = 11}, where every long but {@code Long.MIN_VALUE} is admitted. From {@code k = 12}
   * every long is admitted; {@link #preShiftGuard} reads that {@code Long.MAX_VALUE} to widen the
   * lower end to {@code Long.MIN_VALUE} as well. At {@code k = 11} the magnitude of
   * {@code Long.MIN_VALUE} is {@code 2^63}, and {@code 2^63 >>> 11} is {@code 2^52}, the
   * division's bound itself.
   */
  public static long preShiftLimit(int k) {
    if (k < 1 || k > 18) {
      throw VarkaErrors.illegalArgument("the pre-shift serves scales -1 to -18, not -" + k);
    }
    return k >= 11 ? Long.MAX_VALUE : (1L << (52 + k)) - 1;
  }

  /**
   * The pre-shift's own guard at scale {@code -k}, as {@code [lo, hi]} with both ends inclusive:
   * {@code [-limit, limit]} of {@link #preShiftLimit} below {@code k = 12}, and every long from
   * it.
   */
  public static long[] preShiftGuard(int k) {
    long limit = preShiftLimit(k);
    return new long[] {k >= 12 ? Long.MIN_VALUE : -limit, limit};
  }

  /**
   * The rounding of {@code x} inside {@code [lo, hi]} at scale {@code -k}, over its magnitude:
   * {@code s = x >> 63} is 0 or -1, {@code a = (x ^ s) - s} is {@code |x|} (read unsigned, so
   * {@code Long.MIN_VALUE} gives {@code 2^63}), {@code a >>> k} is {@code floor(|x| / 2^k)}, and
   * its quotient {@code Q} by {@code 5^k} is {@code floor(|x| / 10^k)}, since nested floor
   * divisions by positive integers compose. The remainder {@code R = a - Q * 10^k} is not
   * negative, so {@code Q} steps up by one past the half - at it too for {@code HALF_UP}
   * ({@code R >= h}), at it only for an odd {@code Q} for {@code HALF_EVEN}
   * ({@code R + (Q & 1) > h}, one compare where the tie test would be three nodes), never for
   * {@code DOWN} - and the magnitude {@code M} times {@code 10^k} gets its sign back as a
   * multiply by {@code s | 1}, which is 1 or -1, every step wrapping: the rounding is symmetric
   * in the sign, and its low 64 bits are {@code longValue()}'s. The form keeps the chain
   * shallow: it is 14 deep for {@code HALF_EVEN}, two below the emitter's
   * {@code MAX_CHAIN_DEPTH} of 16. The dividend {@code a >>> k} is under the bound stated to the
   * division, derived from the guard's ends; {@code long_round.smt2} proves each step.
   */
  private static VarkaVectorIR preShiftForm(VarkaVectorIR x, int k, long lo, long hi,
      RoundingMode mode, DeclineSink sink) {
    long bound = preShiftBound(k, lo, hi);
    long d = BigInteger.TEN.pow(k).longValueExact();
    VarkaVectorIR s = new BitOp(BitOpKind.SHR, x, sink.longSlot(63L));
    VarkaVectorIR a = new IntArith(IntOp.SUB, Overflow.WRAP,
        new BitOp(BitOpKind.XOR, x, s), s);
    VarkaVectorIR t = new BitOp(BitOpKind.USHR, a, sink.longSlot(k));
    long five = BigInteger.valueOf(5).pow(k).longValueExact();
    VarkaVectorIR q = new ConstDivide(t, five, bound);
    VarkaVectorIR dSlot = sink.longSlot(d);
    VarkaVectorIR qd = new IntArith(IntOp.MUL, Overflow.WRAP, q, dSlot);
    VarkaVectorIR m;
    if (mode == RoundingMode.DOWN) {
      m = qd;
    } else {
      VarkaVectorIR r = new IntArith(IntOp.SUB, Overflow.WRAP, a, qd);
      VarkaVectorIR half = sink.longSlot(d / 2);
      Cond up = mode == RoundingMode.HALF_UP
          ? new Compare(CompareOp.GE, r, half)
          : new Compare(CompareOp.GT, new IntArith(IntOp.ADD, Overflow.WRAP, r,
              new BitOp(BitOpKind.AND, q, sink.longSlot(1L))), half);
      // CondValue, not IfElse: see roundLong.
      m = new IntArith(IntOp.MUL, Overflow.WRAP,
          new IntArith(IntOp.ADD, Overflow.WRAP, q, new CondValue(up, LaneType.LONG)), dSlot);
    }
    VarkaVectorIR sign = new BitOp(BitOpKind.OR, s, sink.longSlot(1L));
    return new IntArith(IntOp.MUL, Overflow.WRAP, m, sign);
  }

  /**
   * The exclusive bound on the pre-shift's dividend {@code |x| >>> k} over {@code x} in
   * {@code [lo, hi]}, which is what the division is told: the larger end's magnitude, read
   * unsigned, shifted, plus one. It refuses a range whose dividend passes
   * {@link ConstDivide#EXACT_DIVIDEND_BOUND}.
   */
  public static long preShiftBound(int k, long lo, long hi) {
    long magLo = lo == Long.MIN_VALUE ? Long.MIN_VALUE : -Math.min(lo, 0L);
    long magHi = Math.max(hi, 0L);
    long mag = Long.compareUnsigned(magLo, magHi) >= 0 ? magLo : magHi;
    long bound = (mag >>> k) + 1;
    if (bound > ConstDivide.EXACT_DIVIDEND_BOUND) {
      throw VarkaErrors.illegalState("the pre-shift at scale -" + k + " over [" + lo + ", " + hi
          + "] gives a dividend past the division's bound");
    }
    return bound;
  }

  /**
   * {@code q * d} with {@code q} the truncating quotient {@code q0 = x / d} stepped away from
   * zero by the remainder {@code r = x - q0 * d}, which has {@code x}'s sign and {@code |r| < d}:
   * up where {@code r} passes the half {@code h = d / 2} and down where it passes {@code -h} - at
   * it too for {@code HALF_UP}, at it only for an odd {@code q0} for {@code HALF_EVEN}, never for
   * {@code DOWN}. Half away from zero and half to even are symmetric in the sign, which is why the
   * remainder's sign picks the direction. Every value is on the int lane and wraps.
   */
  private static VarkaVectorIR remainderForm(VarkaVectorIR x, @Nullable VarkaVectorIR guarded,
      int d, RoundingMode mode, VarkaSlotTable literals) {
    VarkaVectorIR q0 = new ConstDivide(x, d);
    VarkaVectorIR dSlot = VarkaNodeCompiler.slot(d, LaneType.INT, literals);
    VarkaVectorIR q0d = new IntArith(IntOp.MUL, Overflow.WRAP, q0, dSlot);
    if (mode == RoundingMode.DOWN) {
      return q0d;
    }
    VarkaVectorIR r = new IntArith(IntOp.SUB, Overflow.WRAP, x, q0d);
    int h = d / 2;
    VarkaVectorIR half = VarkaNodeCompiler.slot(h, LaneType.INT, literals);
    VarkaVectorIR negHalf = VarkaNodeCompiler.slot(-h, LaneType.INT, literals);
    Compare up;
    Compare down;
    if (mode == RoundingMode.HALF_UP) {
      up = new Compare(CompareOp.GE, r, half);
      down = new Compare(CompareOp.LE, r, negHalf);
    } else {
      // The tie test folded into one compare per side: r and h are integers and q0 & 1 is 0 or
      // 1 (1 for a negative odd q0 too, in two's complement), so r + (q0 & 1) > h is r > h, or
      // r == h with q0 odd, and r - (q0 & 1) < -h its mirror. |r| < d <= 10^9, so neither
      // wraps. The chain is a node shallower than an Or of an And, which leaves room above a
      // narrow operand under ANSI within the emitter's depth for a CASE over a comparison.
      VarkaVectorIR odd = new BitOp(BitOpKind.AND, q0,
          VarkaNodeCompiler.slot(1, LaneType.INT, literals));
      up = new Compare(CompareOp.GT, new IntArith(IntOp.ADD, Overflow.WRAP, r, odd), half);
      down = new Compare(CompareOp.LT, new IntArith(IntOp.SUB, Overflow.WRAP, r, odd), negHalf);
    }
    // (q0 + [up] - [down]) * d, which wraps to q0 * d + [up] * d - [down] * d, so the steps are
    // d or 0 added to and taken from the q0 * d already built for r, one multiply fewer. The
    // ANSI guard is read on the value path alone, as guarded - r = q0 * d: a guard reached from
    // an IfElse's condition is never qualified by an enclosing CASE arm. Where the operand is
    // null the conditions are unknown and the steps 0, and q0 * d carries the null.
    VarkaVectorIR zero = VarkaNodeCompiler.slot(0, LaneType.INT, literals);
    VarkaVectorIR base = guarded == null ? q0d : new IntArith(IntOp.SUB, Overflow.WRAP, guarded, r);
    return new IntArith(IntOp.SUB, Overflow.WRAP,
        new IntArith(IntOp.ADD, Overflow.WRAP, base, new IfElse(up, dSlot, zero)),
        new IfElse(down, dSlot, zero));
  }

  /**
   * The largest {@code k} at which some value of an int-lane type rounds to a nonzero multiple of
   * {@code 10^k}: the long lane's 19, where {@code 10^19} is not a long; past it every value
   * rounds to 0.
   */
  public static int digits(LaneType lane) {
    return switch (lane) {
      case BYTE -> 2;
      case SHORT -> 4;
      case INT -> 9;
      case LONG -> 19;
      case FLOAT, DOUBLE -> throw VarkaErrors.illegalArgument("not an integral lane: " + lane);
    };
  }

  /**
   * The operands of {@code lane}'s type whose rounding at scale {@code -k} fits the type, or
   * empty when every operand does. Bisected over {@code BigDecimal}'s exact rounding, which is
   * monotone in the operand, so the bounds are Spark's own.
   */
  public static Optional<IntegralRange> window(LaneType lane, int k, RoundingMode mode) {
    IntegralRange type = VarkaTypes.integralRange(lane);
    long lo = type.min();
    long hi = type.max();
    if (!fits(hi, k, mode, type)) {
      long a = 0;
      long b = hi;
      while (a < b) {
        // The difference read unsigned: over a long's range it passes 2^63.
        long m = a + ((b - a + 1) >>> 1);
        if (fits(m, k, mode, type)) {
          a = m;
        } else {
          b = m - 1;
        }
      }
      hi = a;
    }
    if (!fits(lo, k, mode, type)) {
      long a = lo;
      long b = 0;
      while (a < b) {
        long m = a + ((b - a) >>> 1);
        if (fits(m, k, mode, type)) {
          b = m;
        } else {
          a = m + 1;
        }
      }
      lo = a;
    }
    return lo == type.min() && hi == type.max() ? Optional.empty()
        : Optional.of(new IntegralRange(lo, hi));
  }

  private static boolean fits(long v, int k, RoundingMode mode, IntegralRange type) {
    BigInteger r = BigDecimal.valueOf(v).setScale(-k, mode).toBigInteger();
    return r.compareTo(BigInteger.valueOf(type.min())) >= 0
        && r.compareTo(BigInteger.valueOf(type.max())) <= 0;
  }
}
