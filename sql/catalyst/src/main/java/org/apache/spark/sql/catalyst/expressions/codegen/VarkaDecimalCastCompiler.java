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
import java.util.function.Supplier;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecimalCompiler.Scaled;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleMode;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleOut;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The casts between a decimal of precision 18 or less and the integral types, and from such a
 * decimal to another such decimal, {@code BOOLEAN}, {@code DOUBLE} and {@code FLOAT}
 * (VARKA-350), the {@link
 * org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily#DECIMAL_CAST} family. Each
 * reads the unscaled long of {@link Scaled} in integer arithmetic, or in one floating conversion
 * and division for the two floating targets, with Spark's answer in every mode as the row engine
 * reads a decimal of precision 18 or less, long-backed (`VARKA-365.md` 11):
 *
 * <ul>
 *   <li><b>to an integral type</b>: {@code t = trunc(u / 10^s)} ({@link #truncated}), Spark's
 *       {@code Decimal.toLong} in every mode, which at precision 18 or less cannot leave a long.
 *       {@code BIGINT} is {@code t}. The three narrow targets are {@code NarrowLane(t)} under
 *       LEGACY, the low bits of the long as Spark's {@code toInt} keeps them, and under ANSI and
 *       TRY {@code NarrowLane(GuardedRange(t, MIN, MAX))}, the exact rule of
 *       {@code roundToNumeric} over a long-backed value, the guard declining the batch under
 *       ANSI, where Spark raises {@code CAST_OVERFLOW}, and nulling the lane under TRY;
 *   <li><b>to {@code BOOLEAN}</b>: {@code NOT(u = 0)} as a condition, which cannot fail;
 *   <li><b>to a decimal</b> of scale {@code S} and precision {@code P}, from {@code (p, s)}: a
 *       rescale up by {@code k = S - s} digits is a multiply by {@code 10^k} behind a guard of
 *       {@code |u| <= 10^(P - k) - 1}, the precision check moved before the multiply
 *       (guard-the-inputs: {@code |u * 10^k| <= 10^P - 1} exactly when the guard holds, so the
 *       multiply never sees a value whose product could wrap); a rescale down by {@code k}
 *       digits is {@code HALF_UP} rounding ({@link #roundedHalfUp}) followed by the check
 *       {@code |q| <= 10^P - 1}, which reads a quotient below {@code 10^18} and so no value that
 *       could have wrapped; a precision change alone is the check;
 *   <li><b>to {@code DOUBLE} or {@code FLOAT}</b> ({@link #toFloating}): at scale 0 one
 *       {@code ConvertLane} of the unscaled long, which rounds the exact integer once; at a scale
 *       of 1 or more one division of two exact doubles, {@code (double) u / 10^s}, where
 *       {@code p <= 15} for {@code DOUBLE} ({@code 10^15 < 2^53}) and {@code p <= 7} for
 *       {@code FLOAT} ({@code 10^7 < 2^24}, the quotient narrowed once; binary64 holds twice
 *       binary32's digits and two more, so the narrowing is innocuous), each answering
 *       {@code BigDecimal.doubleValue} or {@code floatValue}. No mode changes an answer;
 *   <li><b>from an integral type</b> into {@code (P, S)}: the value on the long lane, behind
 *       {@code |v| <= 10^(P - S) - 1}, times {@code 10^S};
 *   <li><b>from an interval</b> (VARKA-672, VARKA-103): its whole units, the count over the end
 *       field's unit toward zero ({@link #unitsOperand}), and then as an integral value; a
 *       day-time interval with a {@code SECOND} end keeps its microseconds, as a
 *       {@code TIMESTAMP} does ({@link #holdsMicros});
 *   <li><b>to an interval</b> (VARKA-103): the units of the end field in months or microseconds,
 *       {@code HALF_UP} ({@link #toInterval});
 *   <li><b>from {@code BOOLEAN}</b>: the condition as 1 or 0 on the long lane times {@code 10^S},
 *       where the 1 overflows only into {@code DECIMAL(P, P)}, which is behind a guard of 0;
 *   <li><b>from {@code DOUBLE} and {@code FLOAT}</b> (VARKA-346, part 346c): a
 *       {@link RoundToScale} with the unscaled output, {@code HALF_UP} of the double's shortest
 *       decimal at {@code S}, Spark's {@code changePrecision(Decimal(d))}, a float widened
 *       first as Spark's {@code (double) c} is; the operand behind a nulling guard of
 *       {@code |d| <= Double.MAX_VALUE}, which answers NaN and the infinities null in every
 *       mode, as Spark does, and the unscaled value behind the guard of {@code |v| <= 10^P - 1},
 *       which catches the node's {@code 10^P} for every {@code |d| >= 10^(P - S)}: a null under
 *       LEGACY and TRY and a declined batch under ANSI, where Spark raises;
 *   <li><b>to {@code TIMESTAMP}</b> ({@link #toInstant}, row 669): the seconds in microseconds,
 *       truncated, for up to 34 digits;
 *   <li><b>from {@code TIMESTAMP}</b> ({@link #intoDecimal}, row 669): the microseconds are the
 *       unscaled value at scale 6, so it is a decimal's rescale.
 * </ul>
 *
 * <p>A guard into a decimal fails under ANSI, where Spark raises
 * {@code NUMERIC_VALUE_OUT_OF_RANGE}, so the row engine raises it, and nulls the lane under
 * LEGACY and TRY, where Spark answers null. The guard of an interval fails under LEGACY
 * too, since Spark raises there in every mode but TRY. Each guard is left out where the types
 * prove it can never fire: a narrow target whose range holds {@code 10^(p - s) - 1}, a rescale up
 * with {@code p + k <= P} (coercion's widening rescale, which stays
 * {@code VarkaDecimalCompiler}'s and so outside this family's switch), a rescale down with
 * {@code p - k < P}, an integral or interval source whose digits are at most {@code P - S}, and a
 * boolean into {@code P > S}.
 *
 * <p>The casts from a decimal to the floating types are rows 350b, 350c and 366's and decline in
 * {@code VarkaNodeCompiler.floatingDecline}; a floating value into a wider decimal than 18
 * digits is row 364's, and a decimal wider than 18 digits is rows 359 and 364's.
 */
final class VarkaDecimalCastCompiler {

  /** The widest precision on the long lane, 18. */
  private static final int MAX_PRECISION = 18;

  /** The widest precision whose every unscaled value is an exact double: 10^15 < 2^53. */
  static final int EXACT_DOUBLE_PRECISION = 15;

  /** The widest precision whose every unscaled value is an exact float: 10^7 < 2^24. */
  static final int EXACT_FLOAT_PRECISION = 7;

  /**
   * The exclusive bound on a long-lane constant division's dividend magnitude, {@code 2^52}
   * ({@link ConstDivide#EXACT_DIVIDEND_BOUND}).
   */
  private static final long DIVIDEND_BOUND = ConstDivide.EXACT_DIVIDEND_BOUND;

  /** Why {@link #toInstant} leaves a type of 16 to 18 digits and a scale past 6 alone. */
  static final String INSTANT_WINDOW_REASON = "a cast to TIMESTAMP of a decimal of 16 to 18 "
      + "digits whose scale is a little past 6: its division is exact only for seconds before "
      + "July 1998, or an earlier date at a greater scale, so later ones would run on the row "
      + "engine batch by batch (VARKA-669)";

  /** The most digits of which Spark's two paths give one product with a million ({@link
   *  #toInstant}). */
  private static final int EXACT_PRODUCT_DIGITS = 34;

  /** Why {@link #toInstant} leaves a type of 35 digits or more alone. */
  static final String INSTANT_DIGITS_REASON = "a cast to TIMESTAMP of a decimal of 35 digits or "
      + "more: Spark's interpreter rounds the product with a million to 34 digits and its "
      + "generated code does not, so the two answer differently";

  static final String FLOATING_EXACT_REASON = "a decimal cast to DOUBLE past 15 digits or "
      + "to FLOAT past 7, at a scale of 1 or more: the unscaled value is not exact in the "
      + "target, so one division rounds twice; the exact arm is row 366 of m9/PLAN.md";

  private VarkaDecimalCastCompiler() {
  }

  // ---------------------------------------------------------------------------------------
  // The family's claims
  // ---------------------------------------------------------------------------------------

  /**
   * The value arm: a decimal cast to an integral type, or {@code null}. A cast into a decimal
   * is claimed too, so that the family's switch holds it wherever it sits, but its value is
   * compiled by the decimal compiler, under a comparison, an {@code IN}, a choice or as an
   * output ({@code VarkaDecimalCompiler.output}), which never reaches this arm; coercion's
   * widening rescale, which this family does not hold, is not claimed. The cast of a {@code
   * TIMESTAMP} that {@link #instantIntoWide} admits is claimed for the same reason, its pair being
   * {@code VarkaDecimalCompiler.instantPair}'s.
   */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(e instanceof Cast c)) {
      return null;
    }
    if (c.child().dataType() instanceof DecimalType from) {
      Optional<LaneType> target = integralLane(c.dataType());
      if (target.isPresent()) {
        return () -> toIntegral(c, from, target.get(), inputs, literals, sink);
      }
      if (DataTypes.DoubleType.equals(c.dataType()) || DataTypes.FloatType.equals(c.dataType())) {
        LaneType lane = DataTypes.DoubleType.equals(c.dataType())
            ? LaneType.DOUBLE : LaneType.FLOAT;
        return () -> toFloating(c, from, lane, inputs, literals, sink);
      }
      if (VarkaTypes.isLtz(c.dataType())) {
        return () -> toInstant(c, from, inputs, literals, sink);
      }
      if (isInterval(c.dataType())) {
        return () -> toInterval(c, from, inputs, literals, sink);
      }
    }
    if (claimsIntoDecimal(c) || instantIntoWide(c)) {
      return () -> sink.decline("a decimal cast's value as an output: the decimal store writes "
          + "it once row 348b admits decimal values (VARKA-157)", c);
    }
    return null;
  }

  /** The condition arm: a decimal cast to {@code BOOLEAN}, or {@code null}. */
  static @Nullable Supplier<Optional<Cond>> condArm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (e instanceof Cast c && c.child().dataType() instanceof DecimalType
        && DataTypes.BooleanType.equals(c.dataType())) {
      return () -> test(c, inputs, literals, sink);
    }
    return null;
  }

  /**
   * Whether {@code c}, a cast into a decimal, is this family's: from a decimal when it rounds or
   * can overflow ({@code VarkaDecimalCompiler.keepsDigits} fails), and from an integral or
   * floating type, an interval, {@code BOOLEAN} or a {@code TIMESTAMP}.
   */
  static boolean claimsIntoDecimal(Cast c) {
    if (!(c.dataType() instanceof DecimalType to)) {
      return false;
    }
    DataType from = c.child().dataType();
    if (from instanceof DecimalType f) {
      return !VarkaDecimalCompiler.keepsDigits(f, to);
    }
    // A pair, past 18 digits, is claimed where it is built: the family's switch holds the cast of
    // an interval at every width.
    if (holdsUnits(from)) {
      return to.precision() <= MAX_PRECISION || integralIntoWide(c);
    }
    // A target wider than 18 digits is the wide rows', whose reason value() names.
    return to.precision() <= MAX_PRECISION
        && (integralLane(from).isPresent() || DataTypes.BooleanType.equals(from)
            || isFloating(from) || holdsMicros(from));
  }

  /** Whether {@code type} is an interval of either kind. */
  private static boolean isInterval(DataType type) {
    return type instanceof YearMonthIntervalType || type instanceof DayTimeIntervalType;
  }

  /**
   * Whether Spark casts {@code type} to a decimal as microseconds at scale 6: a
   * {@code TIMESTAMP}, or a day-time interval with a {@code SECOND} end.
   */
  private static boolean holdsMicros(DataType type) {
    return VarkaTypes.isLtz(type) || (type instanceof DayTimeIntervalType dt
        && dt.endField() == DayTimeIntervalType.SECOND());
  }

  /** Whether {@code type} is an interval Spark casts to a decimal as its end field's units. */
  static boolean holdsUnits(DataType type) {
    return isInterval(type) && !holdsMicros(type);
  }

  /** Whether {@code type} is {@code DOUBLE} or {@code FLOAT}. */
  static boolean isFloating(DataType type) {
    return DataTypes.DoubleType.equals(type) || DataTypes.FloatType.equals(type);
  }

  /** The precision {@code DecimalType.forType} gives an integral type. */
  private static int integralDigits(LaneType lane) {
    return switch (lane) {
      case BYTE -> 3;
      case SHORT -> 5;
      case INT -> 10;
      case LONG -> 20;
      case FLOAT, DOUBLE -> throw VarkaErrors.illegalArgument("no integral type on " + lane);
    };
  }

  /** The lane of {@code TINYINT}, {@code SMALLINT}, {@code INT} or {@code BIGINT}. */
  static Optional<LaneType> integralLane(DataType type) {
    if (DataTypes.ByteType.equals(type) || DataTypes.ShortType.equals(type)
        || DataTypes.IntegerType.equals(type) || DataTypes.LongType.equals(type)) {
      return VarkaTypes.lane(type);
    }
    return Optional.empty();
  }

  // ---------------------------------------------------------------------------------------
  // From a decimal
  // ---------------------------------------------------------------------------------------

  /** {@code c}'s decimal operand, compiled from outside the decimal compiler. */
  private static Optional<Scaled> operand(Cast c, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    sink.enterDecimal();
    try {
      return VarkaDecimalCompiler.value(c.child(), inputs, literals, sink);
    } finally {
      sink.exitDecimal();
    }
  }

  /**
   * {@code CAST(x AS target)} for a decimal {@code x} of {@code from}: the truncated quotient,
   * narrowed for a narrow target, under ANSI and TRY behind the target's range.
   */
  private static Optional<VarkaVectorIR> toIntegral(Cast c, DecimalType from, LaneType target,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (from.precision() > MAX_PRECISION) {
      return sink.decline("a cast of a decimal wider than " + MAX_PRECISION + " digits to an "
          + "integral type is row 364's", c);
    }
    Overflow mode = VarkaNodeCompiler.overflowOf(c.evalMode());
    return operand(c, inputs, literals, sink).map(x -> {
      VarkaVectorIR t = truncated(x.unscaled(), x.type().precision(), x.type().scale(), sink);
      if (target == LaneType.LONG) {
        return t;
      }
      VarkaTypes.IntegralRange range = VarkaTypes.integralRange(target);
      VarkaVectorIR guarded = mode == Overflow.WRAP || fits(x.type(), target)
          ? t : new GuardedRange(t, range.min(), range.max(), mode);
      return new NarrowLane(guarded, target);
    });
  }

  /**
   * {@code CAST(x AS DOUBLE)} or {@code AS FLOAT} for a decimal {@code x} of {@code from}: the
   * unscaled long converted, and at a scale of 1 or more divided by {@code 10^s} as a double,
   * narrowed once for {@code FLOAT}. Both operands are exact doubles, so the one division is the
   * one rounding of {@code BigDecimal.doubleValue}.
   */
  private static Optional<VarkaVectorIR> toFloating(Cast c, DecimalType from, LaneType target,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (from.precision() > MAX_PRECISION) {
      return sink.decline("a cast of a decimal wider than " + MAX_PRECISION + " digits to a "
          + "floating type is row 364's", c);
    }
    int exact = target == LaneType.DOUBLE ? EXACT_DOUBLE_PRECISION : EXACT_FLOAT_PRECISION;
    if (from.scale() > 0 && from.precision() > exact) {
      return sink.decline(FLOATING_EXACT_REASON, c);
    }
    return operand(c, inputs, literals, sink).map(x -> {
      if (x.type().scale() == 0) {
        return new ConvertLane(x.unscaled(), target);
      }
      VarkaVectorIR q = new IntArith(IntOp.DIV, Overflow.WRAP,
          new ConvertLane(x.unscaled(), LaneType.DOUBLE),
          VarkaNodeCompiler.doubleSlot((double) Decimal.POW_10()[x.type().scale()], sink));
      return target == LaneType.DOUBLE ? q : new ConvertLane(q, LaneType.FLOAT);
    });
  }

  /**
   * {@code CAST(x AS TIMESTAMP)} for a decimal {@code x} of {@code from}: Spark's {@code
   * decimalToTimestamp}, {@code (x * 1000000).longValue}, in every mode: the product truncated to
   * a microsecond, and its low 64 bits where it is past a long. With six digits of scale or fewer
   * that is one multiply, whose wrapping is those low bits; past six the truncated quotient, which
   * fits. A type whose quotient takes {@link #magnitudeQuotient}'s guard declines: its window ends
   * on 17 July 1998 at scale 7 and earlier at a greater one, so a batch of later seconds would
   * leave the kernel, and take the projection's other entries with it.
   *
   * <p>Past 18 digits the same is said of the two words, whose division has no window: the low word
   * is all that a multiply that wraps reads, and the low word of the quotient is all that is kept.
   * From 35 digits the product itself has two values in Spark. Its interpreter multiplies in
   * {@code scala.math.BigDecimal}, which rounds to 34 digits, and its generated code in {@code
   * java.math.BigDecimal}, which is exact: 0.99999999999999999999999999999999999 of 35 nines is a
   * whole second in the one and a microsecond less in the other. Up to 34 the product's digits past
   * them are six zeros, and both are exact.
   */
  private static Optional<VarkaVectorIR> toInstant(Cast c, DecimalType from,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    int dropped = from.scale() - INSTANT.scale();
    if (from.precision() > EXACT_PRODUCT_DIGITS) {
      return sink.decline(INSTANT_DIGITS_REASON, c);
    }
    if (from.precision() > MAX_PRECISION) {
      sink.enterDecimal();
      try {
        return VarkaDecimalCompiler.lowWord(c.child(), dropped, inputs, literals, sink);
      } finally {
        sink.exitDecimal();
      }
    }
    if (dropped > 0 && quotientIsGuarded(Decimal.POW_10()[from.precision()] - 1L, dropped)) {
      return sink.decline(INSTANT_WINDOW_REASON, c);
    }
    return operand(c, inputs, literals, sink).map(x -> {
      int k = x.type().scale() - INSTANT.scale();
      return k > 0 ? truncated(x.unscaled(), x.type().precision(), k, sink)
          : timesPowerOfTen(x.unscaled(), -k, sink);
    });
  }

  /**
   * {@code CAST(x AS INTERVAL ...)} for a decimal {@code x} of {@code from}, Spark's
   * {@code decimalToDayTimeInterval} and {@code decimalToYearMonthInterval}: {@code x} times the
   * end field's unit in microseconds or months, {@code HALF_UP} to a whole one, raising past the
   * long or the int in every mode but TRY. With {@code v} the unscaled value and {@code a / b}
   * the unit over {@code 10^s}, less the zeros they share, it is {@code HALF_UP(v * a / b)}
   * ({@link VarkaIntervalCompiler.UnitRatio}). Where the type can leave the target {@code v} is
   * guarded to the values Spark does not raise on, exactly, so that under TRY the guard nulls the
   * lane and no other bound stands. Then
   *
   * <ul>
   *   <li>{@code b = 1} is the product;
   *   <li>a product that with half of {@code b} stays below 2^52 takes that half with its sign
   *       and one {@link ConstDivide};
   *   <li>{@code b} up to 10^8, a divisor of a day, is
   *       {@link VarkaNodeCompiler#halfUpRatioLong}, exact over every long;
   *   <li>any other declines: a scale past 8 for a year-month target, and past 14 to 16 by the
   *       end field for a day-time one, with more digits than the second form takes.
   * </ul>
   */
  private static Optional<VarkaVectorIR> toInterval(Cast c, DecimalType from,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (from.precision() > MAX_PRECISION) {
      return sink.decline("a cast of a decimal wider than " + MAX_PRECISION + " digits to an "
          + "interval, whose product takes more than a pair (VARKA-103)", c);
    }
    if (from.scale() < 0) {
      return sink.decline("a decimal of negative scale is declined everywhere", c);
    }
    boolean months = c.dataType() instanceof YearMonthIntervalType;
    long unit = c.dataType() instanceof YearMonthIntervalType ym ? (endsInYear(ym) ? 12 : 1)
        : VarkaTimeCompiler.unitMicros(((DayTimeIntervalType) c.dataType()).endField());
    var ratio = VarkaIntervalCompiler.UnitRatio.of(unit, months, from.precision(), from.scale());
    long b = ratio.b();
    if (!ratio.fuses()) {
      return sink.decline("a cast of a " + from.simpleString() + " to an interval: its division "
          + "by " + b + " is exact neither below 2^52 nor by the day (VARKA-103)", c);
    }
    // Spark raises whatever the mode, and only try_cast answers null.
    Overflow past = VarkaNodeCompiler.overflowOf(c.evalMode()) == Overflow.NULL
        ? Overflow.NULL : Overflow.FAIL;
    return operand(c, inputs, literals, sink).map(x -> {
      VarkaVectorIR v = ratio.guarded()
          ? new GuardedRange(x.unscaled(), ratio.least(), ratio.greatest(), past) : x.unscaled();
      VarkaVectorIR units;
      if (b == 1) {
        units = times(v, ratio.a(), sink);
      } else if (ratio.oneDivision()) {
        // b >> 1 where v is not negative and its negation where it is.
        VarkaVectorIR sign = new BitOp(BitOpKind.SHR, v, sink.longSlot(Long.SIZE - 1));
        VarkaVectorIR half = new IntArith(IntOp.SUB, Overflow.WRAP,
            new BitOp(BitOpKind.XOR, sign, sink.longSlot(b >> 1)), sign);
        units = new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP,
            times(v, ratio.a(), sink), half), b, DIVIDEND_BOUND);
      } else {
        units = VarkaNodeCompiler.halfUpRatioLong(v, ratio.a(), b, sink);
      }
      return months ? new NarrowLane(units, LaneType.INT) : units;
    });
  }

  /** {@code v * factor}, wrapping; the caller has bounded the product. */
  private static VarkaVectorIR times(VarkaVectorIR v, long factor, DeclineSink sink) {
    return factor == 1 ? v : new IntArith(IntOp.MUL, Overflow.WRAP, v, sink.longSlot(factor));
  }

  /** Whether every truncated value of {@code from} fits the integral {@code target}'s range. */
  static boolean fits(DecimalType from, LaneType target) {
    return Decimal.POW_10()[from.precision() - from.scale()] - 1L
        <= VarkaTypes.integralRange(target).max();
  }

  /** {@code NOT(u = 0)}, Spark's {@code !isZero}. */
  private static Optional<Cond> test(Cast c, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    if (c.child().dataType() instanceof DecimalType from && from.precision() > MAX_PRECISION) {
      return sink.decline("a cast of a decimal wider than " + MAX_PRECISION + " digits to "
          + "BOOLEAN is row 364's", c);
    }
    return operand(c, inputs, literals, sink).map(x ->
        new Not(new Compare(CompareOp.EQ, x.unscaled(), sink.longSlot(0L))));
  }

  // ---------------------------------------------------------------------------------------
  // Into a decimal
  // ---------------------------------------------------------------------------------------

  /**
   * The value of {@code c}, a cast into {@code to} that {@link #claimsIntoDecimal} holds, or
   * empty with the reason noted. The decimal compiler calls it under the family's switch.
   */
  static Optional<Scaled> intoDecimal(Cast c, DecimalType to, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    DataType from = c.child().dataType();
    // A source that is not a decimal reads no decimal column, so the readers' two-lane test
    // is made here: an integral or floating source's guard and a boolean's select are
    // long-lane masks too (VARKA-597).
    if (!(from instanceof DecimalType)
        && VarkaDecimalCompiler.declinesAtTwoLanes(c, sink)) {
      return Optional.empty();
    }
    // LEGACY's null on overflow is TRY's: both are changePrecision with nullOnOverflow.
    Overflow mode = VarkaDecimalCompiler.decimalOverflow(c.evalMode());
    if (from instanceof DecimalType) {
      return VarkaDecimalCompiler.value(c.child(), inputs, literals, sink)
          .map(x -> rescaled(x, to, mode, sink));
    }
    if (DataTypes.BooleanType.equals(from)) {
      return VarkaIntegralCastCompiler.select(c.child(), LaneType.LONG, c, inputs, literals,
          sink).map(one -> sourceCanOverflow(from, to)
              // Only DECIMAL(P, P) has no integral digit for the 1; its 0 needs no multiply.
              ? new Scaled(new GuardedRange(one, 0, 0, mode), to)
              : new Scaled(timesPowerOfTen(one, to.scale(), sink), to));
    }
    if (isFloating(from)) {
      return floatingOperand(c, inputs, literals, sink).map(x -> new Scaled(guardDigits(
          new RoundToScale(ScaleMode.HALF_UP, to.scale(), finiteOperand(x), ScaleOut.UNSCALED,
              to.precision()),
          to.precision(), mode), to));
    }
    // Spark's castToDecimal of an interval has nullOnOverflow off, so LEGACY raises as ANSI does.
    Overflow past = isInterval(from)
        && VarkaNodeCompiler.overflowOf(c.evalMode()) != Overflow.NULL ? Overflow.FAIL : mode;
    if (holdsMicros(from)) {
      return integralOperand(c, LaneType.LONG, inputs, literals, sink)
          .map(t -> to.scale() == INSTANT.scale()
              ? new Scaled(guardDigits(t, to.precision(), past), to)
              : rescaled(new Scaled(t, INSTANT), to, past, sink));
    }
    return unitsOperand(c, inputs, literals, sink).map(v -> {
      VarkaVectorIR guarded = sourceCanOverflow(from, to)
          ? guardDigits(v, to.precision() - to.scale(), past) : v;
      return new Scaled(timesPowerOfTen(guarded, to.scale(), sink), to);
    });
  }

  /**
   * {@code c}'s operand as an integer on the long lane: a year-month interval's
   * {@link #monthCount}, a day-time one's whole units of a {@code DAY}, {@code HOUR} or
   * {@code MINUTE} end ({@code VarkaTimeCompiler.dayTimeToLong}, whose guard of 2^52 microseconds
   * under the last two declines a batch in every mode), or an {@link #integralOperand}.
   */
  static Optional<VarkaVectorIR> unitsOperand(Cast c, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    DataType from = c.child().dataType();
    if (from instanceof DayTimeIntervalType dt) {
      return VarkaTimeCompiler.dayTimeToLong(c, dt, inputs, literals, sink, false);
    }
    return from instanceof YearMonthIntervalType ym
        ? monthCount(c, ym, inputs, literals, sink)
        : integralOperand(c, integralLane(from).orElseThrow(), inputs, literals, sink);
  }

  /**
   * The whole units of the year-month interval {@code c} casts, Spark's
   * {@code yearMonthIntervalToInt}, on the long lane: the months, or for a {@code YEAR} end the
   * months divided by 12, truncating toward zero as Java does.
   */
  private static Optional<VarkaVectorIR> monthCount(Cast c, YearMonthIntervalType from,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return VarkaIntervalCompiler.intervalOperand(
        c.child(), "the cast interval", inputs, literals, sink).map(x -> new WidenLane(
            endsInYear(from) ? new ConstDivide(x, 12) : x, LaneType.LONG));
  }

  private static boolean endsInYear(YearMonthIntervalType type) {
    return type.endField() == YearMonthIntervalType.YEAR();
  }

  /**
   * The most digits of the whole units of an interval {@link #holdsUnits} accepts: 10 of a
   * year-month one's months, an int, and 9 of its years, at most 178,956,970; and a day-time
   * one's 9 of days, at most 106,751,991, 10 of hours and 12 of minutes.
   */
  private static int unitDigits(DataType type) {
    if (type instanceof YearMonthIntervalType ym) {
      return endsInYear(ym) ? 9 : 10;
    }
    byte end = ((DayTimeIntervalType) type).endField();
    return end == DayTimeIntervalType.DAY() ? 9 : end == DayTimeIntervalType.HOUR() ? 10 : 12;
  }

  /**
   * The type the microseconds of a {@link #holdsMicros} source are rescaled from: Spark's is
   * {@code DECIMAL(19, 6)}, whose 19th digit no long-lane decimal has. {@link #rescaled} is still
   * right for every long: a rescale up guards the operand to 17 digits or fewer, and a rescale
   * down by the 1 to 6 digits here divides behind {@link #magnitudeQuotient}'s guard, which fails
   * the batch at any magnitude past its window and so at every one past 18 digits. A target of
   * scale 6 alone would take the 18 digits on trust, and is guarded by itself.
   */
  static final DecimalType INSTANT = DataTypes.createDecimalType(MAX_PRECISION, 6);

  /** An integral operand on the long lane: the long itself, or the value sign-extended. */
  static Optional<VarkaVectorIR> integralOperand(Cast c, LaneType lane,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> compiled = lane == LaneType.INT
        ? VarkaNodeCompiler.intOperand(c.child(), inputs, literals, sink)
        : VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
    return compiled.flatMap(x -> {
      if (x.laneType() != lane) {
        return sink.decline("a " + c.child().dataType().simpleString() + " operand on "
            + "the " + x.laneType() + " lane, not the " + lane + " one", c);
      }
      return Optional.of(lane == LaneType.LONG ? x : new WidenLane(x, LaneType.LONG));
    });
  }

  /**
   * The floating operand of {@code c} on the double lane: a {@code DOUBLE} as it is, a
   * {@code FLOAT} widened, which is exact and is Spark's {@code (double) c}.
   */
  private static Optional<VarkaVectorIR> floatingOperand(Cast c, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink).flatMap(x -> {
      LaneType want = DataTypes.DoubleType.equals(c.child().dataType())
          ? LaneType.DOUBLE : LaneType.FLOAT;
      if (x.laneType() != want) {
        return sink.decline("a " + c.child().dataType().simpleString() + " operand on the "
            + x.laneType() + " lane, not the " + want + " one", c);
      }
      return Optional.of(want == LaneType.DOUBLE ? x : new ConvertLane(x, LaneType.DOUBLE));
    });
  }

  /**
   * {@code x} with NaN and the infinities nulled in every mode: an IEEE compare against
   * {@code -Double.MAX_VALUE} or {@code Double.MAX_VALUE} is false for them, so the guard clears
   * their lanes and the rounding and its digit guard never see them. Spark answers them null in
   * every mode - its {@code Cast}'s fractional-to-decimal arm catches the
   * {@code NumberFormatException} of {@code BigDecimal.valueOf} - so under ANSI they must not
   * reach the digit guard, which would decline the whole batch and lose the fusion on values
   * Spark answers.
   */
  private static VarkaVectorIR finiteOperand(VarkaVectorIR x) {
    return GuardedRange.floating(x, -Double.MAX_VALUE, Double.MAX_VALUE, Overflow.NULL);
  }

  /**
   * {@code x} at {@code to}'s scale and precision: the rescale up behind its input guard, or the
   * rounding down then the precision check, or the precision check alone.
   */
  private static Scaled rescaled(Scaled x, DecimalType to, Overflow mode, DeclineSink sink) {
    int p = x.type().precision();
    int k = to.scale() - x.type().scale();
    VarkaVectorIR u = x.unscaled();
    boolean guarded = canOverflow(x.type(), to);
    if (k > 0) {
      // Guard-the-inputs: |u| <= 10^(P - k) - 1 exactly when |u * 10^k| <= 10^P - 1.
      VarkaVectorIR in = guarded ? guardDigits(u, to.precision() - k, mode) : u;
      return new Scaled(timesPowerOfTen(in, k, sink), to);
    }
    if (k < 0) {
      // |q| <= 10^(p + k), which fits P digits when p + k < P.
      VarkaVectorIR q = roundedHalfUp(u, p, -k, sink);
      return new Scaled(guarded ? guardDigits(q, to.precision(), mode) : q, to);
    }
    return new Scaled(guarded ? guardDigits(u, to.precision(), mode) : u, to);
  }

  /** {@code v} behind {@code |v| <= 10^digits - 1}, in {@code mode}. */
  private static VarkaVectorIR guardDigits(VarkaVectorIR v, int digits, Overflow mode) {
    long bound = Decimal.POW_10()[digits] - 1L;
    return new GuardedRange(v, -bound, bound, mode);
  }

  /** {@code v * 10^k}, the identity at {@code k = 0}; the caller has bounded the product. */
  private static VarkaVectorIR timesPowerOfTen(VarkaVectorIR v, int k, DeclineSink sink) {
    if (k == 0) {
      return v;
    }
    return new IntArith(IntOp.MUL, Overflow.WRAP, v, sink.longSlot(Decimal.POW_10()[k]));
  }

  /**
   * Whether {@code c}, a cast into a decimal, has no guard: coercion's widening rescale, or a cast
   * that {@link #claimsIntoDecimal} holds whose source's widest value fits the target, so that it
   * can neither null nor fail and is valid where its operand is.
   */
  static boolean unguardedIntoDecimal(Cast c) {
    if (!(c.dataType() instanceof DecimalType to)) {
      return false;
    }
    DataType from = c.child().dataType();
    if (from instanceof DecimalType f) {
      return VarkaDecimalCompiler.keepsDigits(f, to) || !canOverflow(f, to);
    }
    return claimsIntoDecimal(c) && !sourceCanOverflow(from, to);
  }

  /**
   * Whether {@code c} is a cast of a {@code TINYINT}, {@code SMALLINT}, {@code INT},
   * {@code BIGINT} or interval's whole units into a decimal wider than 18 digits whose integral
   * digits hold every value of the source (3, 5, 10 and 19 of them, and an interval's
   * {@link #unitDigits}): the cast keeps every digit in every eval mode, so
   * no check of Spark's can fail, it cannot null a valid row, and its pair is the source widened
   * to a long and rescaled ({@code VarkaDecimalCompiler.integralPair}).
   */
  static boolean integralIntoWide(Cast c) {
    if (!(c.dataType() instanceof DecimalType to) || to.precision() <= MAX_PRECISION) {
      return false;
    }
    if (holdsUnits(c.child().dataType())) {
      return to.precision() - to.scale() >= unitDigits(c.child().dataType());
    }
    return integralLane(c.child().dataType()).map(lane ->
        to.precision() - to.scale() >= valueDigits(lane)).orElse(false);
  }

  /**
   * Whether {@code c} is a cast into a decimal wider than 18 digits whose pair is
   * {@code VarkaDecimalCompiler.instantPair}'s: any of a {@code TIMESTAMP}, and one of a day-time
   * interval ending in {@code SECOND} into a type that keeps every digit of the microseconds, a
   * scale of 6 or more and {@link #holdsEveryInstant}. An interval's other casts decline: that
   * pair's guard nulls a lane under LEGACY, where Spark raises on an interval.
   */
  static boolean instantIntoWide(Cast c) {
    DataType from = c.child().dataType();
    return c.dataType() instanceof DecimalType to && to.precision() > MAX_PRECISION
        && (VarkaTypes.isLtz(from) || (holdsMicros(from) && to.scale() >= INSTANT.scale()
            && holdsEveryInstant(to)));
  }

  /**
   * Whether {@code to} has the 13 integral digits that {@code Long.MIN_VALUE} microseconds have, so
   * that no cast of a {@link #holdsMicros} source to it overflows in any mode.
   */
  static boolean holdsEveryInstant(DecimalType to) {
    return to.precision() - to.scale() >= INSTANT_INTEGRAL_DIGITS;
  }

  /** The integral digits of the greatest count of microseconds: 19 less the scale of 6. */
  private static final int INSTANT_INTEGRAL_DIGITS = 13;

  /**
   * The most digits a value of the integral {@code lane} has, {@code Long.MIN_VALUE}'s 19. Unlike
   * {@link #integralDigits}, which gives {@code BIGINT} the 20 of {@code DecimalType.forType},
   * this is the true count, for a target the value must fit.
   */
  static int valueDigits(LaneType lane) {
    return switch (lane) {
      case BYTE -> 3;
      case SHORT -> 5;
      case INT -> 10;
      case LONG -> 19;
      case FLOAT, DOUBLE -> throw VarkaErrors.illegalArgument("no integral type on " + lane);
    };
  }

  /**
   * The validity of an unguarded cast into a decimal from an integral, an interval or a
   * {@code TIMESTAMP} column: the column's own. A computed or boolean operand's null test is
   * left to the row engine.
   */
  static Optional<Cond> operandValid(Cast c, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    if (c.child().dataType() instanceof YearMonthIntervalType
        && c.child() instanceof BoundReference) {
      // The months under their widening, and not divided: a null test reads a column alone.
      return VarkaIntervalCompiler.intervalOperand(c.child(), "the cast interval", inputs,
          literals, sink).map(x -> new IsNotNull(new WidenLane(x, LaneType.LONG)));
    }
    DataType from = c.child().dataType();
    // A day-time interval's microseconds, not divided, as the months are not.
    Optional<LaneType> lane = VarkaTypes.isLtz(from) || from instanceof DayTimeIntervalType
        ? Optional.of(LaneType.LONG) : integralLane(from);
    if (lane.isEmpty() || !(c.child() instanceof BoundReference)) {
      return sink.decline("the validity of a cast into a decimal from a computed or boolean "
          + "operand (VARKA-350)", c);
    }
    // The operand is on the long lane already, a narrower column under its widening, which
    // is the form VarkaConditionCompiler.onLongLane gives a column's null test.
    return integralOperand(c, lane.get(), inputs, literals, sink).map(IsNotNull::new);
  }

  /**
   * Whether a cast from an integral type, an interval, {@code BOOLEAN}, a {@code TIMESTAMP},
   * {@code DOUBLE} or {@code FLOAT} into {@code to}, of 18 digits or fewer, can overflow. A
   * floating value always can, being NaN, infinite or past any precision. A source in
   * microseconds ({@link #holdsMicros}) cannot where the target keeps its 13 integral digits,
   * which leaves a scale of 5 or less.
   */
  static boolean sourceCanOverflow(DataType from, DecimalType to) {
    // A floating value can be NaN, infinite or past any precision.
    if (isFloating(from)) {
      return true;
    }
    if (DataTypes.BooleanType.equals(from)) {
      return to.precision() == to.scale();
    }
    if (holdsUnits(from)) {
      return unitDigits(from) > to.precision() - to.scale();
    }
    if (holdsMicros(from)) {
      return !holdsEveryInstant(to);
    }
    return integralDigits(integralLane(from).orElseThrow()) > to.precision() - to.scale();
  }

  /**
   * Whether a cast from {@code from} into {@code to} can overflow, so that it is built behind a
   * guard: a rescale up whose integral digits shrink, a rescale down that leaves no more integral
   * digits than the source had (its rounding can carry into one more), or a precision cut at one
   * scale.
   */
  static boolean canOverflow(DecimalType from, DecimalType to) {
    int p = from.precision();
    int k = to.scale() - from.scale();
    if (k > 0) {
      return p + k > to.precision();
    }
    return k < 0 ? p + k >= to.precision() : p > to.precision();
  }

  // ---------------------------------------------------------------------------------------
  // The two divisions by a power of ten
  // ---------------------------------------------------------------------------------------

  /**
   * {@code trunc(u / 10^k)} for {@code |u| <= 10^p - 1}, Java's {@code /}. Below {@code 2^52}
   * that is one {@link ConstDivide}, whose truncation is Java's. Above it, the magnitude is
   * divided by {@code 2^k} first, a logical shift, and then by {@code 5^k}, since
   * {@code floor(floor(m / 2^k) / 5^k) = floor(m / 10^k)} for {@code m >= 0}, and the sign is
   * put back; the shift is logical over the magnitude because an arithmetic shift of a negative
   * {@code u} floors ({@code -19} at {@code k = 1} would answer -2, not -1).
   */
  static VarkaVectorIR truncated(VarkaVectorIR u, int p, int k, DeclineSink sink) {
    if (k == 0) {
      return u;
    }
    long most = Decimal.POW_10()[p] - 1L;
    if (most < DIVIDEND_BOUND) {
      return new ConstDivide(u, Decimal.POW_10()[k], most + 1);
    }
    VarkaVectorIR q = magnitudeQuotient(new IntNeg(Overflow.WRAP, u, true), most, k, sink);
    return withSign(u, q, sink);
  }

  /**
   * {@code u / 10^k} rounded half away from zero, Spark's {@code ROUND_HALF_UP} on the dropped
   * digits ({@code Decimal.changePrecision}), for {@code |u| <= 10^p - 1} and {@code k >= 1}:
   * the half {@code h = 10^k / 2} added to the magnitude, then truncated. Below {@code 2^52} the
   * half is added with the value's sign (DuckDB's signed half) and one {@link ConstDivide}
   * truncates; above it the magnitude takes {@link #truncated}'s shift and the sign is put back.
   * {@code |u| + h} is below {@code 10^18 + 10^18 / 2 < 2^61}, so no addition wraps.
   */
  static VarkaVectorIR roundedHalfUp(VarkaVectorIR u, int p, int k, DeclineSink sink) {
    long half = Decimal.POW_10()[k] / 2;
    long most = Decimal.POW_10()[p] - 1L + half;
    if (most < DIVIDEND_BOUND) {
      Cond negative = new Compare(CompareOp.LT, u, sink.longSlot(0L));
      VarkaVectorIR halved = new IfElse(negative,
          new IntArith(IntOp.SUB, Overflow.WRAP, u, sink.longSlot(half)),
          new IntArith(IntOp.ADD, Overflow.WRAP, u, sink.longSlot(half)));
      return new ConstDivide(halved, Decimal.POW_10()[k], most + 1);
    }
    VarkaVectorIR m = new IntArith(IntOp.ADD, Overflow.WRAP, new IntNeg(Overflow.WRAP, u, true),
        sink.longSlot(half));
    return withSign(u, magnitudeQuotient(m, most, k, sink), sink);
  }

  /**
   * {@code floor(u / 10^k)}, or {@code ceil(u / 10^k)} where {@code ceiling}, for
   * {@code |u| <= 10^p - 1} and {@code 1 <= k <= p}. The ceiling is the floor of
   * {@code u + 10^k - 1}. An arithmetic shift floors the division by {@code 2^k}; the
   * {@link ConstDivide} by {@code 5^k} truncates, so a negative dividend first takes
   * {@code 1 - 5^k}, which makes that the floor too. Where the dividend can reach {@code 2^52} -
   * {@link #magnitudeQuotient}'s twelve {@code (p, k)} - the shifted value is first guarded to
   * what keeps it below, failing the batch past it. {@code decimal_bound.smt2} proves it.
   */
  static VarkaVectorIR flooredQuotient(VarkaVectorIR u, int p, int k, boolean ceiling,
      DeclineSink sink) {
    long five = fivePow(k);
    long lift = ceiling ? Decimal.POW_10()[k] - 1L : 0L;
    VarkaVectorIR x = ceiling ? new IntArith(IntOp.ADD, Overflow.WRAP, u, sink.longSlot(lift))
        : u;
    long bound = ((Decimal.POW_10()[p] - 1L + lift) >> k) + five + 1;
    if (bound > DIVIDEND_BOUND) {
      x = new GuardedRange(x, (five - DIVIDEND_BOUND) << k, (DIVIDEND_BOUND << k) - 1,
          Overflow.FAIL);
      bound = DIVIDEND_BOUND;
    }
    VarkaVectorIR y = new BitOp(BitOpKind.SHR, x, sink.longSlot(k));
    VarkaVectorIR down = new BitOp(BitOpKind.AND,
        new BitOp(BitOpKind.SHR, y, sink.longSlot(Long.SIZE - 1)), sink.longSlot(1L - five));
    return new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, y, down), five, bound);
  }

  /**
   * {@code floor(m / 10^k)} for {@code 0 <= m <= most}: {@code (m >>> k) / 5^k}. Where
   * {@code most >> k} still reaches {@code 2^52} - the twelve {@code (p, k)} of `VARKA-350.md`
   * item 0.15, precision 16 to 18 at the small {@code k} - the magnitude is first guarded below
   * {@code 2^(52 + k)}, failing the batch past it, which the row engine then computes.
   */
  private static VarkaVectorIR magnitudeQuotient(VarkaVectorIR m, long most, int k,
      DeclineSink sink) {
    long shiftedMost = most >>> k;
    VarkaVectorIR guarded = m;
    long bound = shiftedMost + 1;
    if (quotientIsGuarded(most, k)) {
      guarded = new GuardedRange(m, 0, (DIVIDEND_BOUND << k) - 1, Overflow.FAIL);
      bound = DIVIDEND_BOUND;
    }
    VarkaVectorIR shifted = new BitOp(BitOpKind.USHR, guarded, sink.longSlot(k));
    return new ConstDivide(shifted, fivePow(k), bound);
  }

  /** Whether {@link #magnitudeQuotient} guards a magnitude up to {@code most} over {@code 10^k}. */
  private static boolean quotientIsGuarded(long most, int k) {
    return most >>> k >= DIVIDEND_BOUND;
  }

  /** {@code q} with {@code u}'s sign: {@code -q} where {@code u < 0}. */
  private static VarkaVectorIR withSign(VarkaVectorIR u, VarkaVectorIR q, DeclineSink sink) {
    return new IfElse(new Compare(CompareOp.LT, u, sink.longSlot(0L)),
        new IntNeg(Overflow.WRAP, q), q);
  }

  /** {@code 5^k}, exact for {@code k <= 18}. */
  private static long fivePow(int k) {
    long r = 1;
    for (int i = 0; i < k; i++) {
      r *= 5;
    }
    return r;
  }
}
