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

import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The casts between an integral type and an interval that the interval and time families'
 * own arms do not hold (VARKA-332, `VARKA-332.md` 2.2 and 10.4): a {@code TINYINT},
 * {@code SMALLINT} or {@code BIGINT} to a year-month interval, any integral type to a day-time
 * interval, a year-month interval to {@code TINYINT}, {@code SMALLINT} or {@code BIGINT}, and a
 * day-time one to {@code TINYINT}, {@code SMALLINT} or {@code INT}; the families' arms lower an
 * {@code INT} to a year-month interval and back and a day-time one to {@code BIGINT}. A
 * year-month cast is reached from {@code VarkaIntervalCompiler}'s arm and a day-time one from
 * {@code VarkaTimeCompiler}'s, so each is under its family's switch.
 *
 * <p>Each is Spark's {@code IntervalUtils} helper as a composition of existing nodes:
 *
 * <ul>
 *   <li><b>to an interval</b>, the source times the end field's unit (12 months to a year, the
 *       microseconds of a day, hour, minute or second; a MONTH end keeps the count). Spark
 *       multiplies with {@code multiplyExact}, narrows a {@code BIGINT} to an int first for a
 *       year-month target, and raises {@code CAST_OVERFLOW} in every mode, so the operand is
 *       range-guarded to the values whose product fits and the multiply wraps. A source too
 *       narrow to overflow (a {@code TINYINT} or {@code SMALLINT}, and an {@code INT} to a
 *       sub-day unit) has no guard, and neither has a day-time multiply outside TRY whose
 *       operand's bounds prove the product fits;
 *   <li><b>to an integral type</b>, the interval's whole units, the truncating division by the
 *       end field's unit ({@code ConstDivide} by twelve for a YEAR end, the day-time division of
 *       {@code VarkaTimeCompiler.dayTimeToLong}), then for a narrower target a range guard of
 *       the target's range and the narrowing: Spark checks the quotient's range and raises in
 *       every mode. To {@code BIGINT} a year-month quotient is widened, which cannot fail.
 * </ul>
 *
 * <p>Every guard here is {@code FAIL} under LEGACY and ANSI, declining the batch so that the row
 * engine raises Spark's error on the row, and {@code NULL} under TRY, Spark's {@code try_cast}.
 * The one guard that is not this class's is the {@code 2^52} microsecond bound of a sub-day
 * division under a day-time source, which declines in every mode: past it the row engine
 * divides, and under TRY answers what Spark does, a value or a null.
 */
final class VarkaIntervalCastCompiler {

  private VarkaIntervalCastCompiler() {
  }

  /**
   * Whether this class holds {@code c}: an integral source and an interval target or the
   * reverse, but for the pairs the families' own arms lower - an {@code INT} to a year-month
   * interval, a year-month interval to {@code INT} and a day-time one to {@code BIGINT}.
   */
  static boolean claims(Cast c) {
    DataType from = c.child().dataType();
    DataType to = c.dataType();
    boolean own = (DataTypes.IntegerType.equals(from) && to instanceof YearMonthIntervalType)
        || (from instanceof YearMonthIntervalType && DataTypes.IntegerType.equals(to))
        || (from instanceof DayTimeIntervalType && DataTypes.LongType.equals(to));
    return !own
        && ((isIntegral(from) && isInterval(to)) || (isInterval(from) && isIntegral(to)));
  }

  /** {@code c} lowered; {@link #claims} holds for it. */
  static Optional<VarkaVectorIR> compile(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    int mark = literals.size();
    int longMark = sink.longMark();
    Overflow guard = VarkaNodeCompiler.overflowOf(c.evalMode()) == Overflow.NULL
        ? Overflow.NULL : Overflow.FAIL;
    Optional<VarkaVectorIR> built = isInterval(c.dataType())
        ? toInterval(c, guard, inputs, literals, sink)
        : toIntegral(c, guard, inputs, literals, sink);
    if (built.isEmpty()) {
      literals.truncate(mark);
      sink.truncateLong(longMark);
    }
    return built;
  }

  /** {@code intToYearMonthInterval} and its kin: the source times the unit, guarded. */
  private static Optional<VarkaVectorIR> toInterval(
      Cast c, Overflow guard, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    LaneType source = laneOf(c.child().dataType());
    Optional<VarkaVectorIR> operand = operand(c, source, inputs, literals, sink);
    if (operand.isEmpty()) {
      return operand;
    }
    VarkaVectorIR x = operand.get();
    if (c.dataType() instanceof YearMonthIntervalType ym) {
      boolean years = ym.endField() == YearMonthIntervalType.YEAR();
      // Spark's `longToYearMonthInterval` checks the int range first and then the year product,
      // one condition together: |v| <= Int.MaxValue / 12 for a YEAR end.
      VarkaVectorIR count = source == LaneType.LONG
          ? new NarrowLane(new GuardedRange(x, years ? -VarkaIntervalCompiler.MAX_YEARS
              : Integer.MIN_VALUE, years ? VarkaIntervalCompiler.MAX_YEARS
              : Integer.MAX_VALUE, guard), LaneType.INT)
          : new WidenLane(x, LaneType.INT);
      return Optional.of(years
          ? new IntArith(IntOp.MUL, Overflow.WRAP, count, VarkaNodeCompiler.intSlot(12, literals))
          : count);
    }
    long unit = VarkaTimeCompiler.unitMicros(((DayTimeIntervalType) c.dataType()).endField());
    // `intToDayTimeInterval` checks only a DAY end, the other units times an int fitting a long;
    // `longToDayTimeInterval` checks every end. The bound is Long.MaxValue / unit either side,
    // since no unit divides 2^63.
    // An operand whose bounds prove the product fits keeps the bare multiply, as
    // `yearsToMonths` does.
    VarkaVectorIR factor = sink.longSlot(unit);
    // Under TRY the nulling guard is kept: a proof resting on a date column's contract would put
    // that column's guard in its place, which declines the batch rather than answering it.
    boolean checked = (source == LaneType.LONG
        || (source == LaneType.INT && unit == DateTimeConstants.MICROS_PER_DAY))
        && (guard == Overflow.NULL
            || !VarkaNodeCompiler.cannotOverflow(IntOp.MUL, widen(x), factor, literals, sink));
    VarkaVectorIR guarded = checked
        ? new GuardedRange(x, -(Long.MAX_VALUE / unit), Long.MAX_VALUE / unit, guard) : x;
    return Optional.of(new IntArith(IntOp.MUL, Overflow.WRAP, widen(guarded), factor));
  }

  /** {@code x} on the long lane: a narrower value widened, a long one as it is. */
  private static VarkaVectorIR widen(VarkaVectorIR x) {
    return x.laneType() == LaneType.LONG ? x : new WidenLane(x, LaneType.LONG);
  }

  /** {@code yearMonthIntervalToShort} and its kin: the whole units, range-checked. */
  private static Optional<VarkaVectorIR> toIntegral(
      Cast c, Overflow guard, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    LaneType target = laneOf(c.dataType());
    Optional<VarkaVectorIR> units;
    if (c.child().dataType() instanceof YearMonthIntervalType ym) {
      units = VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink)
          .flatMap(x -> onLane(x, LaneType.INT, c, sink))
          .map(x -> ym.endField() == YearMonthIntervalType.YEAR() ? new ConstDivide(x, 12) : x);
    } else {
      units = VarkaTimeCompiler.dayTimeToLong(c, (DayTimeIntervalType) c.child().dataType(),
          inputs, literals, sink, false);
    }
    return units.map(q -> {
      if (target == q.laneType()) {
        return q;
      }
      if (target.isWiderThan(q.laneType())) {
        return new WidenLane(q, target);
      }
      VarkaTypes.IntegralRange range = VarkaTypes.integralRange(target);
      return new NarrowLane(new GuardedRange(q, range.min(), range.max(), guard), target);
    });
  }

  /** {@code c}'s integral operand, on its type's lane. */
  private static Optional<VarkaVectorIR> operand(
      Cast c, LaneType lane, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // An int operand through the int leaf, which the chain's leaves do not hold.
    Optional<VarkaVectorIR> compiled = lane == LaneType.INT
        ? VarkaNodeCompiler.intOperand(c.child(), inputs, literals, sink)
        : VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
    return compiled.flatMap(x -> onLane(x, lane, c, sink));
  }

  private static Optional<VarkaVectorIR> onLane(
      VarkaVectorIR x, LaneType lane, Cast c, DeclineSink sink) {
    return x.laneType() == lane ? Optional.of(x)
        : sink.decline("a " + c.child().dataType().simpleString() + " operand on the "
            + x.laneType() + " lane, not the " + lane + " one", c);
  }

  private static boolean isIntegral(DataType t) {
    return DataTypes.ByteType.equals(t) || DataTypes.ShortType.equals(t)
        || DataTypes.IntegerType.equals(t) || DataTypes.LongType.equals(t);
  }

  private static boolean isInterval(DataType t) {
    return t instanceof YearMonthIntervalType || t instanceof DayTimeIntervalType;
  }

  private static LaneType laneOf(DataType t) {
    return VarkaTypes.lane(t).orElseThrow();
  }
}
