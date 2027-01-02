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
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;

/**
 * The floating casts family (VARKA-343): Spark's casts to {@code FLOAT} and {@code DOUBLE} from
 * {@code TINYINT}, {@code SMALLINT}, {@code INT} and {@code BOOLEAN}, and between {@code FLOAT}
 * and {@code DOUBLE}. A 32-bit value beside a 64-bit one fills the low half of its species, so
 * one kernel holds lanes of two counts (`VARKA-343.md` 2.2).
 *
 * <p>Spark computes each with Java's primitive cast, {@code (float) c} or {@code (double) c}, and
 * a boolean as {@code 1.0} or {@code 0.0}, in every mode: a conversion to a floating type never
 * raises, so TRY's answer is LEGACY's and ANSI's ({@code Cast.castToFloatCode},
 * {@code castToDoubleCode}). So each is one {@link ConvertLane}, exact by construction: the vector
 * conversion is the JLS's on every lane. A narrow source is the {@code INT} value its load widens
 * to, and a boolean is the {@code INT} one or zero its condition gives as a {@link CondValue},
 * narrowed from the long lane where its condition compares longs, then converted, which is exact.
 *
 * <p>From a floating type to an integral one ({@link #toIntegral}), Spark's LEGACY answer is
 * Java's cast, JLS 5.1.3: NaN to 0, saturation at the int or long range, and a {@code TINYINT}
 * or {@code SMALLINT} as the int conversion wrapped. ANSI raises {@code CAST_OVERFLOW} unless
 * {@code Math.floor(v) <= MAX && Math.ceil(v) >= MIN} in double arithmetic, NaN failing both
 * ({@code FloatExactNumeric}, {@code DoubleExactNumeric}, {@code CastUtils.floatToByteExact}
 * and its kin), and TRY answers null where ANSI raises. So each is the same conversion over a
 * {@link GuardedRange} of the source's values that pass that test
 * ({@link VarkaTypes#castBounds}), failing under ANSI and nulling under TRY (`VARKA-343.md` 2.4).
 *
 * <p>Between a {@code TIMESTAMP} and a floating type (row 669) the value is seconds and the count
 * microseconds, so each cast is its conversion beside one double division or product by a million
 * ({@link #fromInstant}, {@link #toInstant}), the operations {@code Cast} does in that order.
 *
 * <p>The {@code DATE} pairs (always null under LEGACY, the floating lane's typed null), the
 * conversions from {@code BIGINT}, and every other source decline by
 * {@link VarkaNodeCompiler}'s {@code floatingDecline}, which admits exactly the pairs
 * {@link #admits} names and a decimal's cast to a floating type, which the decimal family claims.
 */
final class VarkaFloatingCastCompiler {

  private VarkaFloatingCastCompiler() {
  }

  /** The family's claim: a cast {@link #admits} names, or null. */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(e instanceof Cast c) || !admits(c)) {
      return null;
    }
    if (VarkaTypes.isLtz(c.dataType())) {
      return () -> toInstant(c, inputs, literals, sink);
    }
    if (VarkaTypes.isLtz(c.child().dataType())) {
      return () -> fromInstant(c, inputs, literals, sink);
    }
    if (integralTarget(c.dataType()).isPresent()) {
      return () -> toIntegral(c, inputs, literals, sink);
    }
    LaneType target = DataTypes.DoubleType.equals(c.dataType()) ? LaneType.DOUBLE : LaneType.FLOAT;
    return () -> convert(c, target, inputs, literals, sink);
  }

  /**
   * Whether {@code c} is one of this family's pairs: an integral or boolean source to a floating
   * target, one floating type to the other, a floating source to an integral target, or a floating
   * type and a {@code TIMESTAMP} either way. A {@code BIGINT} or {@code TIMESTAMP} on either side
   * is admitted here and refused by the kernel plan at the unknown emit level, which may be an
   * AVX2 host's, where {@code convertShape} of a long is the Vector API's Java loop; the level is
   * an emit option the compiler's arms do not read ({@code VarkaKernelPlan}). The
   * identities never reach here, as the optimizer removes them, and are its child where one does.
   */
  static boolean admits(Cast c) {
    DataType to = c.dataType();
    DataType from = c.child().dataType();
    if (integralTarget(to).isPresent()) {
      return DataTypes.FloatType.equals(from) || DataTypes.DoubleType.equals(from);
    }
    if (VarkaTypes.isLtz(to)) {
      return DataTypes.FloatType.equals(from) || DataTypes.DoubleType.equals(from);
    }
    if (!DataTypes.FloatType.equals(to) && !DataTypes.DoubleType.equals(to)) {
      return false;
    }
    return VarkaTypes.isLtz(from)
        || DataTypes.ByteType.equals(from) || DataTypes.ShortType.equals(from)
        || DataTypes.IntegerType.equals(from) || DataTypes.LongType.equals(from)
        || DataTypes.BooleanType.equals(from)
        || DataTypes.FloatType.equals(from) || DataTypes.DoubleType.equals(from);
  }

  /** The lane of an integral cast target, {@code TINYINT} to {@code BIGINT}, or empty. */
  private static Optional<LaneType> integralTarget(DataType to) {
    if (DataTypes.ByteType.equals(to)) {
      return Optional.of(LaneType.BYTE);
    }
    if (DataTypes.ShortType.equals(to)) {
      return Optional.of(LaneType.SHORT);
    }
    if (DataTypes.IntegerType.equals(to)) {
      return Optional.of(LaneType.INT);
    }
    return DataTypes.LongType.equals(to) ? Optional.of(LaneType.LONG) : Optional.empty();
  }

  /**
   * A {@code FLOAT} or {@code DOUBLE} value cast to an integral type: {@code ConvertLane} to the
   * int lane, or the long lane for {@code BIGINT}, which is Java's cast; a narrow target is the
   * int answer wrapped by a {@link NarrowLane}, which is JLS 5.1.3's {@code (byte) (int) v}. Under
   * ANSI and TRY the conversion reads a {@link GuardedRange} of {@link VarkaTypes#castBounds}, in
   * the mode {@code FAIL} or {@code NULL}: inside the bounds Spark's answer is the LEGACY one.
   * A {@code DOUBLE} source's guard is two compares and mask logic on the double lane, which C2
   * does not lower at two 64-bit lanes on x86, so on a host the session counts as two-lane
   * ({@link DeclineSink#declinesTwoLaneChecks}) the ANSI cast declines before its operand is
   * compiled: to {@code INT} it read 0.97 and 0.66 times the row path there (VARKA-798). So does
   * the ANSI cast of a {@code FLOAT} to {@code BIGINT} (VARKA-689). To a narrower type a
   * {@code FLOAT} has four lanes at the same width and keeps fusing; so do the LEGACY cast, which
   * has no guard, and the {@code try_cast}, for whose null Spark throws and catches an error.
   */
  private static Optional<VarkaVectorIR> toIntegral(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    LaneType target = integralTarget(c.dataType()).orElseThrow();
    LaneType source = DataTypes.FloatType.equals(c.child().dataType())
        ? LaneType.FLOAT : LaneType.DOUBLE;
    Overflow mode = VarkaNodeCompiler.overflowOf(c.evalMode());
    if (mode == Overflow.FAIL && (source == LaneType.DOUBLE || target == LaneType.LONG)
        && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON, c);
    }
    Optional<VarkaVectorIR> x = VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    VarkaVectorIR value = x.get();
    if (value.laneType() != source) {
      return sink.decline("a " + c.child().dataType().simpleString() + " operand on the "
          + value.laneType() + " lane", c);
    }
    if (mode != Overflow.WRAP) {
      double[] b = VarkaTypes.castBounds(source, target);
      value = GuardedRange.floating(value, b[0], b[1], mode);
    }
    VarkaVectorIR converted =
        new ConvertLane(value, target == LaneType.LONG ? LaneType.LONG : LaneType.INT);
    return Optional.of(target.isNarrow() ? new NarrowLane(converted, target) : converted);
  }

  /**
   * A {@code TIMESTAMP} cast to {@code DOUBLE} or {@code FLOAT}: Spark's {@code
   * timestampToDouble}, {@code t / 1000000.0}, in every mode: the count rounded to a double, then
   * the quotient rounded, and for {@code FLOAT} that quotient narrowed. Each step is a node with
   * Java's rounding, so the answer is Java's bit for bit; a conversion straight to {@code FLOAT}
   * would round once where Spark rounds three times.
   */
  private static Optional<VarkaVectorIR> fromInstant(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink).map(t -> {
      VarkaVectorIR seconds = new IntArith(IntOp.DIV, Overflow.WRAP,
          new ConvertLane(t, LaneType.DOUBLE), micros(sink));
      return DataTypes.DoubleType.equals(c.dataType())
          ? seconds : new ConvertLane(seconds, LaneType.FLOAT);
    });
  }

  /**
   * A {@code DOUBLE} or {@code FLOAT} cast to a {@code TIMESTAMP}: the seconds times a million in
   * double, a {@code FLOAT} widened first, exactly, then Java's cast to a long, which drops the
   * fraction of a microsecond toward zero. Under LEGACY, Spark's {@code doubleToTimestamp}, NaN
   * and the infinities are null and a finite product past a long saturates, so the guard is on
   * the operand. Under ANSI, {@code doubleToTimestampAnsi}, those three raise and so does a
   * product past a long, which are together the values whose product fails {@link
   * VarkaTypes#castBounds}, so one guard on the product fails the batch, and nulls the row under
   * TRY. Every mode has a double-lane guard, so at two long lanes the cast declines.
   */
  private static Optional<VarkaVectorIR> toInstant(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FLOATING_INSTANT_REASON, c);
    }
    Overflow mode = VarkaNodeCompiler.overflowOf(c.evalMode());
    return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink)
        .map(x -> microsOfSeconds(x, mode, sink));
  }

  /**
   * The microseconds of {@code x} seconds, a {@code DOUBLE} or {@code FLOAT} value, as {@link
   * #toInstant} says: under {@code WRAP}, LEGACY's cast and {@code timestamp_seconds} in every
   * mode, a value that is not finite is null and a product past a long saturates; under any other
   * mode one guard on the product fails the batch or nulls the row.
   */
  static VarkaVectorIR microsOfSeconds(VarkaVectorIR x, Overflow mode, DeclineSink sink) {
    VarkaVectorIR seconds = x.laneType() == LaneType.DOUBLE
        ? x : new ConvertLane(x, LaneType.DOUBLE);
    if (mode == Overflow.WRAP) {
      seconds = GuardedRange.floating(seconds, -Double.MAX_VALUE, Double.MAX_VALUE, Overflow.NULL);
    }
    VarkaVectorIR product = new IntArith(IntOp.MUL, Overflow.WRAP, seconds, micros(sink));
    if (mode != Overflow.WRAP) {
      double[] b = VarkaTypes.castBounds(LaneType.DOUBLE, LaneType.LONG);
      product = GuardedRange.floating(product, b[0], b[1], mode);
    }
    return new ConvertLane(product, LaneType.LONG);
  }

  /** The microseconds of a second as a double literal. */
  private static VarkaVectorIR micros(DeclineSink sink) {
    return VarkaNodeCompiler.doubleSlot(DateTimeConstants.MICROS_PER_SECOND, sink);
  }

  private static Optional<VarkaVectorIR> convert(
      Cast c, LaneType target, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    Expression child = c.child();
    if (DataTypes.BooleanType.equals(child.dataType())) {
      return booleanValue(c, inputs, literals, sink).flatMap(x -> converted(x, target));
    }
    if (sink.declinesTwoLaneChecks() && child instanceof Cast n
        && DataTypes.IntegerType.equals(n.dataType())
        && DataTypes.LongType.equals(n.child().dataType())
        && VarkaNodeCompiler.overflowOf(n.evalMode()) == Overflow.FAIL) {
      // The guard of the narrowing is a long-lane mask, and the pair was timed slower (VARKA-689).
      return sink.decline(VarkaKernelPlan.TWO_LANE_CHECK_REASON, c);
    }
    // An int is read through the int operand rule, the one place a bare INT column or literal
    // becomes its leaf; every other source is a node compileNode lowers.
    Optional<VarkaVectorIR> x = DataTypes.IntegerType.equals(child.dataType())
        ? VarkaNodeCompiler.intOperand(child, inputs, literals, sink)
        : VarkaNodeCompiler.compileNode(child, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    VarkaVectorIR value = x.get();
    if (value.laneType().isNarrow()) {
      // A TINYINT or SMALLINT value: the int its load widens it to, exact, then the conversion.
      value = new WidenLane(value, LaneType.INT);
    }
    return converted(value, target);
  }

  /**
   * {@code value} as {@code target}: itself where it is already there (an identity cast that
   * reached the compiler), or one {@link ConvertLane}.
   */
  private static Optional<VarkaVectorIR> converted(VarkaVectorIR value, LaneType target) {
    if (value.laneType() == target) {
      return Optional.of(value);
    }
    return Optional.of(new ConvertLane(value, target));
  }

  /**
   * A boolean as the int one or zero of its condition, Spark's {@code b ? 1 : 0} with a null
   * where the condition is unknown: a {@link CondValue} at the condition's lane, the int lane
   * for a narrow condition, and on the long lane narrowed to the int one, exactly. So every
   * boolean converts through {@code I2F} or {@code I2D}, which are intrinsic on every x86 host,
   * and never through {@code L2F} or {@code L2D}, which the kernel plan refuses where
   * the level is unknown. A condition on a
   * floating lane has no integral value here and declines: its conversion would cross the kinds
   * twice. So does one on the long lane where C2 lowers no mask of it (VARKA-689).
   */
  private static Optional<VarkaVectorIR> booleanValue(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Cond> cond = VarkaConditionCompiler.compileCond(c.child(), inputs, literals, sink);
    if (cond.isEmpty()) {
      return Optional.empty();
    }
    Cond k = VarkaConditionCompiler.onIntLane(cond.get());
    if (k.laneType().isFloating()) {
      return sink.decline("a condition on the " + k.laneType() + " lane as a floating value", c);
    }
    if (k.laneType() == LaneType.LONG && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON, c);
    }
    CondValue value = new CondValue(k, k.laneType());
    return Optional.of(
        k.laneType() == LaneType.LONG ? new NarrowLane(value, LaneType.INT) : value);
  }
}
