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
import java.util.List;
import java.util.Optional;
import java.util.function.DoubleFunction;
import java.util.function.LongFunction;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.Abs;
import org.apache.spark.sql.catalyst.expressions.AbsOrNull;
import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.BinaryArithmetic;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.DivideDTInterval;
import org.apache.spark.sql.catalyst.expressions.DivideYMInterval;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalDays;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalHours;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalMinutes;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalMonths;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalSeconds;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalYears;
import org.apache.spark.sql.catalyst.expressions.IntegralDivide;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeDTInterval;
import org.apache.spark.sql.catalyst.expressions.MakeYMInterval;
import org.apache.spark.sql.catalyst.expressions.MultiplyDTInterval;
import org.apache.spark.sql.catalyst.expressions.MultiplyYMInterval;
import org.apache.spark.sql.catalyst.expressions.NegateOrNull;
import org.apache.spark.sql.catalyst.expressions.NullOnErrorBinaryExpression;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.IntervalFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.IntegralType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The interval family of the compiler: the year-month interval's column and literal leaves, the
 * casts between an interval and an int and between two interval units, and the year-month
 * algebra - add, subtract, negate, {@code abs}, {@code make_ym_interval}, the extracts and the
 * multiply - which are the int32 arithmetic nodes with an interval-typed output and every one of
 * them checked, since Spark computes them with the exact methods in every evaluation mode. The
 * day-time half is the same algebra on the long lane: add, subtract, negate, {@code abs}, the
 * multiply by an integral literal, {@code extract(DAY)} and {@code make_dt_interval}, a count of
 * microseconds under the same exact methods (VARKA-103 2.1-2.3, 2.6).
 *
 * <p>{@link #arm} is the family's one entry from the chain {@code VarkaExpressionCompiler}
 * dispatches through: a {@code switch} whose cases test and deconstruct a node and return the
 * lowering as a deferred call, or {@code null} for a node the family does not claim. Testing has
 * no side effects, so the chain can ask a family whether it claims a node - which
 * {@code VarkaFamilyChainSuite} does for every family - before anything is compiled, and every
 * guard is written once. The shared operand helpers and the recursion are
 * {@code VarkaNodeCompiler}'s.
 *
 * <p>The literal and input tables are the classifier's {@link VarkaSlotTable}s.
 *
 * <p>The class is public for {@link #dayTimeProductBounds} and {@link #yearMonthProductBounds},
 * which the proof renderer and the end-to-end suite read from other packages so that they state
 * the compiler's own bounds.
 */
public final class VarkaIntervalCompiler {


  /** {@code INTERVAL YEAR}, which the YEAR casts compare against. */
  private static final YearMonthIntervalType YEAR_INTERVAL = new YearMonthIntervalType(
      YearMonthIntervalType.YEAR(), YearMonthIntervalType.YEAR());

  private VarkaIntervalCompiler() {
  }

  /**
   * The arm that claims {@code e}, or {@code null}: the interval arms of {@code compileNode},
   * the year-month ones and the day-time ones, in their original order.
   */
  static VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      // A year-month interval column, on the same lane. Its value is a count of months in every
      // unit, so nothing about the lowering changes; what makes widening the leaf safe rather
      // than "do not open it wider" is that Spark's own typing decides where the value may
      // appear. An interval only type-checks into DateAddYMInterval, the ordered comparisons and
      // IN, the same-typed Least/Greatest/Coalesce/If/CaseWhen, and Cast - never into date_add's
      // offset, datediff, a calendar extraction or AddMonths' date operand, all of which are typed
      // DateType or IntegerType. So an interval in a date position is a type error the analyzer
      // rejected before the compiler ran, and the leaf cannot put one there.
      case BoundReference br when br.dataType() instanceof YearMonthIntervalType ->
          () -> Optional.of(VarkaNodeCompiler.columnRef(br, inputs, LaneType.INT));
      // The interval literal, beside the date literal and for the same reason: the value is
      // already the int the lane holds, so `ym > INTERVAL '6' MONTH` and
      // `coalesce(ym, INTERVAL '0' MONTH)` become a slot rather than a decline.
      case Literal l when l.value() instanceof Integer
          && l.dataType() instanceof YearMonthIntervalType ->
          () -> Optional.of(VarkaNodeCompiler.intSlot((Integer) l.value(), literals));
      // The interval relabels, on `unix_date`'s pattern: a cast that returns its operand
      // unchanged is the child alone, with no node emitted. `intToYearMonthInterval` returns `v`
      // for a MONTH end field and `yearMonthIntervalToInt` returns `v` for a MONTH-ended
      // interval, so both directions of the MONTH unit are the identity on the lane; only the
      // Spark type on the outside differs, and that rides on `outputTypes`. The YEAR unit is
      // neither direction's identity - it multiplies or divides by twelve. Its outbound half is
      // the arm below; its inbound half, `CAST(ym AS INT)` over a YEAR-ended interval, is the
      // division by twelve two arms further down.
      case Cast c when endsIn(c, YearMonthIntervalType.MONTH())
          && c.child().dataType().equals(DataTypes.IntegerType) ->
          () -> VarkaNodeCompiler.compileIntOperand(
              c.child(), "the month count", inputs, literals, sink);
      // The unit relabel between two year-month intervals, which is not a cast a user writes but
      // the one type coercion inserts whenever two units meet - `ymm + ymy` widens both operands
      // to YEAR TO MONTH before the add. `Cast.castToYearMonthInterval` computes
      // `periodToMonths(monthsToPeriod(v), endField)`, which splits the count into whole years
      // and a remainder and puts it back together: exactly `v` again for a MONTH end field, at
      // every int including `Int.MinValue`, since the reassembly's `multiplyExact` is over
      // `v / 12`. So this direction emits nothing and only `outputTypes` moves. The YEAR-ended
      // direction drops the remainder, which is a division by twelve, and has its own arm below.
      case Cast c when endsIn(c, YearMonthIntervalType.MONTH())
          && c.child().dataType() instanceof YearMonthIntervalType ->
          () -> VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
      // `CAST(i AS INTERVAL YEAR)` in a value position, which is `12 * i` with an interval
      // output. `IntervalUtils.intToYearMonthInterval` computes it with `Math.multiplyExact`
      // whatever the session's ANSI mode, so the multiply is checked: a bound on the operand
      // removes the check, and otherwise a range guard on the count stands in for it
      // (`yearsToMonths`). The calendar family lowers the same cast the same way in
      // `add_months`' month-count position, through `yearsToMonths`.
      case Cast c when c.dataType().equals(YEAR_INTERVAL)
          && c.child().dataType().equals(DataTypes.IntegerType) ->
          () -> yearsToMonths(c, inputs, literals, sink);
      // The truncating half of the pair above: narrowing a year-month interval to a YEAR-ended
      // unit keeps only the whole years. `Cast.castToYearMonthInterval` computes
      // `periodToMonths(monthsToPeriod(v), YEAR)`, which is `months - months % 12`, i.e.
      // `(v / 12) * 12` over Java's truncating `/`. The product cannot overflow, since
      // `|(v / 12) * 12| <= |v|`, so the multiply wraps and nothing bounds the operand. Type
      // coercion never produces this cast (it widens the end field); it comes from a cast the
      // user wrote. A cast to the operand's own type is the identity in Spark, whatever the
      // stored count, so it is the child alone and must not truncate.
      case Cast c when endsIn(c, YearMonthIntervalType.YEAR())
          && c.child().dataType() instanceof YearMonthIntervalType ->
          () -> {
            int mark = literals.size();
            return rolledBack(
                intervalOperand(c.child(), "the narrowed interval", inputs, literals, sink)
                    .map(x -> c.child().dataType().equals(c.dataType())
                        ? x
                        : (VarkaVectorIR) new IntArith(IntOp.MUL, Overflow.WRAP,
                            new ConstDivide(x, 12), twelve(literals))),
                literals, mark);
          };
      // `CAST(ymy AS INT)`, the inbound half of the YEAR unit: `yearMonthIntervalToInt` is
      // `v / 12` for a YEAR end field, the same node `extract(YEAR FROM ym)` builds. A YEAR end
      // field is a YEAR-only interval; `YEAR TO MONTH` ends in MONTH, whose count is the int
      // unchanged, the arm after this one.
      case Cast c when c.dataType().equals(DataTypes.IntegerType)
          && c.child().dataType() instanceof YearMonthIntervalType ym
          && ym.endField() == YearMonthIntervalType.YEAR() ->
          () -> {
            int mark = literals.size();
            return rolledBack(
                intervalOperand(c.child(), "the cast interval", inputs, literals, sink)
                    .map(x -> (VarkaVectorIR) new ConstDivide(x, 12)),
                literals, mark);
          };
      case Cast c when c.dataType().equals(DataTypes.IntegerType)
          && c.child().dataType() instanceof YearMonthIntervalType ym
          && ym.endField() == YearMonthIntervalType.MONTH() ->
          () -> VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
      // The other casts between a year-month interval and an integral type: a TINYINT, SMALLINT
      // or BIGINT to one, and one to TINYINT, SMALLINT or BIGINT (VARKA-332).
      case Cast c when VarkaIntervalCastCompiler.claims(c)
          && (c.dataType() instanceof YearMonthIntervalType
              || c.child().dataType() instanceof YearMonthIntervalType) ->
          () -> VarkaIntervalCastCompiler.compile(c, inputs, literals, sink);
      // Group A: the year-month interval algebra, on the int32 arithmetic nodes with an
      // interval-typed output. The int arms keep their `IntegerType` gate and these are siblings
      // rather than a widening of it, because int arithmetic is an int-typed concept and a
      // widened gate is how an interval reaches a position that reads it as a day count. Every
      // one of them is checked in every evaluation mode - Spark computes them with `addExact`,
      // `subtractExact`, `negateExact` and `multiplyExact` - so the mode is `FAIL`, or `NULL` in
      // the `try_` form of an add, a subtract, a product or a quotient (`ownError`), and the
      // bound is the only thing that takes the check off, but for a product by an integral literal,
      // which a range guard ahead of a wrapping multiply checks (`yearMonthTimesLiteral`).
      case Add a when a.dataType() instanceof YearMonthIntervalType ->
          () -> intervalArith(IntOp.ADD, a.left(), a.right(), a, inputs, literals, sink);
      case Subtract s when s.dataType() instanceof YearMonthIntervalType ->
          () -> intervalArith(IntOp.SUB, s.left(), s.right(), s, inputs, literals, sink);
      case UnaryMinus n when n.dataType() instanceof YearMonthIntervalType ->
          () -> negate(n.child(), inputs, literals, sink);
      case Abs n when n.dataType() instanceof YearMonthIntervalType ->
          () -> absolute(n.child(), inputs, literals, sink);
      // `try_abs` and `try_negative` over an interval (VARKA-779): `AbsOrNull` and `NegateOrNull`,
      // NULL on the one count whose negation overflows rather than the checked form's raise.
      case AbsOrNull n when n.dataType() instanceof YearMonthIntervalType ->
          () -> VarkaNodeCompiler.tryNegation(n, intervalOperand(
              n.child(), "the absolute interval", inputs, literals, sink), true, literals, sink);
      case NegateOrNull n when n.dataType() instanceof YearMonthIntervalType ->
          () -> VarkaNodeCompiler.tryNegation(n, intervalOperand(
              n.child(), "the negated interval", inputs, literals, sink), false, literals, sink);
      case AbsOrNull n when n.dataType() instanceof DayTimeIntervalType ->
          () -> VarkaNodeCompiler.tryNegation(n, dayTimeOperand(
              n.child(), "the absolute interval", inputs, literals, sink), true, literals, sink);
      case NegateOrNull n when n.dataType() instanceof DayTimeIntervalType ->
          () -> VarkaNodeCompiler.tryNegation(n, dayTimeOperand(
              n.child(), "the negated interval", inputs, literals, sink), false, literals, sink);
      // The day-time interval algebra, the year-month arms' twins on the long lane, a count of
      // microseconds (VARKA-103 2.1). Spark computes `dt + dt`, `dt - dt` and `-dt` with
      // `IntervalMathUtils.addExact`, `subtractExact` and `negateExact` in every evaluation
      // mode, so the mode is `FAIL`, or `NULL` in `try_add` and `try_subtract`
      // (`try_negative` is `NegateOrNull`, above). `abs(dt)` is `LongExactNumeric.abs`,
      // which raises at `Long.MIN_VALUE` whatever `failOnError` says: the checked negation
      // under the blend fires exactly there. A declined batch is re-evaluated by the row
      // engine, which raises each form's own error class.
      // The add, subtract, abs and product below are the forms measured slower than the row
      // path on the two-lane host (VARKA-612), so there a checked one declines (twoLaneMeasured),
      // and with the product the quotient that is one, `dt / 0.5`. A quotient whose fraction's
      // denominator is not a power of two declines in dayTimeDivide itself (VARKA-710).
      case Add a when a.dataType() instanceof DayTimeIntervalType -> () -> twoLaneMeasured(() ->
          dayTimeArith(IntOp.ADD, a.left(), a.right(), a, inputs, literals, sink), IntOp.ADD, a,
          literals, sink);
      case Subtract s when s.dataType() instanceof DayTimeIntervalType ->
          () -> twoLaneMeasured(() ->
              dayTimeArith(IntOp.SUB, s.left(), s.right(), s, inputs, literals, sink), IntOp.SUB,
              s, literals, sink);
      case UnaryMinus n when n.dataType() instanceof DayTimeIntervalType ->
          () -> dayTimeOperand(n.child(), "the negated interval", inputs, literals, sink)
              .map(x -> (VarkaVectorIR) new IntNeg(Overflow.FAIL, x));
      case Abs n when n.dataType() instanceof DayTimeIntervalType -> () -> twoLaneMeasured(() ->
          dayTimeOperand(n.child(), "the absolute interval", inputs, literals, sink)
              .map(x -> (VarkaVectorIR) new IfElse(
                  new Compare(CompareOp.LT, x, sink.longSlot(0L)),
                  new IntNeg(Overflow.FAIL, x), x)), null, n, literals, sink);
      case MultiplyDTInterval m ->
          () -> twoLaneMeasured(() -> dayTimeMultiply(m, inputs, literals, sink), IntOp.MUL, m,
              literals, sink);
      case DivideDTInterval m ->
          () -> twoLaneMeasured(() -> dayTimeDivide(m, inputs, literals, sink), IntOp.MUL, m,
              literals, sink);
      // `div` of two intervals of one kind, a BIGINT (VARKA-103 2.5).
      case IntegralDivide d when d.left().dataType() instanceof DayTimeIntervalType ->
          () -> dayTimeQuotient(d, inputs, literals, sink);
      case IntegralDivide d when d.left().dataType() instanceof YearMonthIntervalType ->
          () -> monthsQuotient(d, inputs, literals, sink);
      // `extract(DAY FROM dt)` is `IntervalUtils.getDays`, `(int) (micros / MICROS_PER_DAY)`,
      // which `truncDivLong` is over every long; the quotient's magnitude is at most 106,751,991,
      // so the narrowing is exact (VARKA-103 2.3). `date_add`'s own offset arm reads it first.
      case ExtractANSIIntervalDays x ->
          () -> dayTimeOperand(x.child(), "the interval", inputs, literals, sink)
              .map(micros -> (VarkaVectorIR) new NarrowLane(days(micros, sink)));
      case MakeYMInterval m -> () -> makeInterval(m, inputs, literals, sink);
      case MakeDTInterval m -> () -> makeDayTime(m, inputs, literals, sink);
      // `IntervalUtils.getYears(months)` is `months / 12` - Java's `/`, truncating toward zero -
      // over a stored month count that nothing bounds. The calendar's magic multiply is exact
      // over 0..49,151 only, about one forty-thousandth of the type, so this is a plain
      // `ConstDivide`, whose multiply-high form (widen, multiply, shift) is exact for every int32
      // at 12 (`int_mulhi_divide.smt2`) and truncates already, so it needs neither a range
      // guard nor a correction step. `sql/varka/plans/verify_ym_division.py` sweeps it over all
      // 2^32 month counts.
      case ExtractANSIIntervalYears x ->
          () -> intervalOperand(x.child(), "the interval", inputs, literals, sink)
              .map(child -> (VarkaVectorIR) new ConstDivide(child, 12));
      // `(months % 12).toByte`: Java's remainder, which keeps the dividend's sign, is the count
      // less its truncating quotient by 12 times 12, inside [-11, 11], so the narrowing to the
      // byte lane is exact. The same `ConstDivide` as the years above, exact at every int32.
      case ExtractANSIIntervalMonths x ->
          () -> intervalOperand(x.child(), "the interval", inputs, literals, sink)
              .map(months -> (VarkaVectorIR) new NarrowLane(new IntArith(IntOp.SUB,
                  Overflow.WRAP, months, new IntArith(IntOp.MUL, Overflow.WRAP,
                      new ConstDivide(months, 12), twelve(literals))), LaneType.BYTE));
      // `getHours` and `getMinutes`: `((micros % DAY) / HOUR).toByte` and
      // `((micros % HOUR) / MINUTE).toByte`, Java's truncating division and remainder, which
      // keep the dividend's sign. Both divide a remainder of the day, so every dividend is under
      // a day's microseconds in magnitude (VARKA-778 3.2).
      case ExtractANSIIntervalHours x ->
          () -> dayTimeOperand(x.child(), "the interval", inputs, literals, sink)
              .map(micros -> (VarkaVectorIR) new NarrowLane(new ConstDivide(
                  dayRemainder(micros, sink), MICROS_PER_HOUR, MICROS_PER_DAY), LaneType.BYTE));
      case ExtractANSIIntervalMinutes x ->
          () -> dayTimeOperand(x.child(), "the interval", inputs, literals, sink)
              .map(micros -> (VarkaVectorIR) new NarrowLane(new ConstDivide(
                  hourRemainder(dayRemainder(micros, sink), sink), MICROS_PER_MINUTE,
                  MICROS_PER_HOUR), LaneType.BYTE));
      // `extract(SECOND FROM dt)` is a DECIMAL(8, 6): it lowers as a projection's output and as a
      // decimal operand, through `VarkaDecimalCompiler.value` and `secondsOf`, which never pass
      // through this chain. The family claims it so that its switch and the claim record agree;
      // met anywhere else, as the operand of a non-decimal operator, it declines by name.
      case ExtractANSIIntervalSeconds x -> () -> sink.decline("extract(SECOND FROM interval) "
          + "returns a decimal, which fuses as a projection's output and as a decimal operand; "
          + "its cast to a floating type is row 366", x);
      case MultiplyYMInterval m -> () -> multiply(m, inputs, literals, sink);
      case DivideYMInterval m -> () -> divide(m, inputs, literals, sink);
      default -> null;
    };
  }

  /**
   * The unscaled value of {@code extract(SECOND FROM dt)}, a {@code DECIMAL(8, 6)}: Java's
   * {@code micros % MICROS_PER_MINUTE}, which keeps the dividend's sign and lies strictly
   * inside a minute, so within the precision.
   */
  static Optional<VarkaVectorIR> secondsOf(
      Expression child, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return dayTimeOperand(child, "the interval", inputs, literals, sink).map(micros -> {
      // A minute divides a day, so the remainder of the day's remainder is the whole one.
      VarkaVectorIR r = dayRemainder(micros, sink);
      return new IntArith(IntOp.SUB, Overflow.WRAP, r, new IntArith(IntOp.MUL, Overflow.WRAP,
          new ConstDivide(r, MICROS_PER_MINUTE, MICROS_PER_DAY),
          sink.longSlot(MICROS_PER_MINUTE)));
    });
  }

  /**
   * The greatest scale at which {@link #decimalDivisorLimit} is a day or more. Public for the
   * proof renderer.
   */
  public static final int MOST_DIVISOR_SCALE = 8;

  private static final long MICROS_PER_DAY = DateTimeConstants.MICROS_PER_DAY;
  private static final long MICROS_PER_HOUR = DateTimeConstants.MICROS_PER_HOUR;
  private static final long MICROS_PER_MINUTE = DateTimeConstants.MICROS_PER_MINUTE;

  /**
   * Java's {@code micros % MICROS_PER_DAY} over every long: the count less its truncating
   * quotient by a day times a day. The product is at most the count in magnitude, so it does
   * not wrap, and the result is under a day in magnitude with the count's sign.
   */
  private static VarkaVectorIR dayRemainder(VarkaVectorIR micros, DeclineSink sink) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, micros, new IntArith(IntOp.MUL, Overflow.WRAP,
        VarkaNodeCompiler.truncDivLong(micros, MICROS_PER_DAY, sink),
        sink.longSlot(MICROS_PER_DAY)));
  }

  /**
   * {@code r % MICROS_PER_HOUR} for a remainder of the day {@code r}: the same subtraction, the
   * quotient a {@code ConstDivide} over the day's bound. {@code (m % DAY) % HOUR == m % HOUR},
   * since an hour divides a day, and both keep the sign.
   */
  private static VarkaVectorIR hourRemainder(VarkaVectorIR r, DeclineSink sink) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, r, new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(r, MICROS_PER_HOUR, MICROS_PER_DAY), sink.longSlot(MICROS_PER_HOUR)));
  }

  /**
   * An operand of the year-month interval algebra: a value whose lane is a count of months. The
   * interval column and the interval literal are {@code compileNode}'s own leaves, and nested
   * interval arithmetic is the arms above, so this is a type gate over the same walk - the
   * interval counterpart of {@code intOperand}, and separate for the same reason the arms are
   * separate rather than the int arms' type gate being widened.
   */
  static Optional<VarkaVectorIR> intervalOperand(
      Expression e,
      String position,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(e.dataType() instanceof YearMonthIntervalType)) {
      return sink.decline(position + " of type " + e.dataType().simpleString()
          + " is not a year-month interval", e);
    }
    return VarkaNodeCompiler.compileNode(
        e, inputs, literals, sink);
  }

  /**
   * The slot holding {@code 12}, the months in a year - {@code make_ym_interval} and the YEAR
   * casts.
   */
  static LiteralSlot twelve(VarkaSlotTable literals) {
    return VarkaNodeCompiler.intSlot(12, literals);
  }

  /**
   * The largest count of years whose months fit an int: {@code Int.MaxValue / 12}. Spark's
   * {@code intToYearMonthInterval} multiplies with {@code Math.multiplyExact}, so a year count
   * outside {@code [-MAX_YEARS, MAX_YEARS]} raises {@code CAST_OVERFLOW}; the bounds are
   * symmetric because 12 does not divide {@code 2^31} (`VARKA-332.md` 0.5). It is public so
   * that {@code casts.smt2}'s renderer, in another package, reads the bound the kernel uses.
   */
  public static final long MAX_YEARS = Integer.MAX_VALUE / 12;

  /**
   * {@code 12 * i} for {@code CAST(i AS INTERVAL YEAR)}: this family's arm, and the calendar
   * family's in {@code add_months}' month-count position. Spark checks the multiply in every
   * evaluation mode, LEGACY included, so there are two cases:
   *
   * <ul>
   *   <li>an operand whose bounds prove the product fits (`year(d)`) is the wrapping multiply
   *       alone;
   *   <li>any other operand is guarded by {@code [-MAX_YEARS, MAX_YEARS]}, and inside it the
   *       wrapping multiply is exact. Under LEGACY and ANSI the guard {@code FAIL}s, declining
   *       the batch so the row engine raises Spark's error on the row; under TRY it {@code NULL}s
   *       the lane, Spark's {@code try_cast}.
   * </ul>
   */
  static Optional<VarkaVectorIR> yearsToMonths(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    int mark = literals.size();
    Optional<VarkaVectorIR> built = VarkaNodeCompiler.intOperand(c.child(), inputs, literals, sink);
    if (built.isPresent()) {
      VarkaVectorIR x = built.get();
      LiteralSlot twelve = twelve(literals);
      if (!VarkaNodeCompiler.cannotOverflow(IntOp.MUL, x, twelve, literals, sink)) {
        Overflow mode = VarkaNodeCompiler.overflowOf(c.evalMode()) == Overflow.NULL
            ? Overflow.NULL : Overflow.FAIL;
        x = new GuardedRange(x, -MAX_YEARS, MAX_YEARS, mode);
      }
      built = Optional.of(new IntArith(IntOp.MUL, Overflow.WRAP, x, twelve));
    }
    return rolledBack(built, literals, mark);
  }

  /**
   * {@code IntervalMathUtils.negateExact}, which throws on {@code Int.MinValue} alone, so any
   * bound at all rules it out - {@code IntNeg}'s reasoning over an interval operand.
   */
  private static Optional<VarkaVectorIR> negate(
      Expression child,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return intervalOperand(child, "the negated interval", inputs, literals, sink)
        .map(x -> (VarkaVectorIR) new IntNeg(negationMode(x, literals, sink), x));
  }

  /**
   * There is no abs op in the IR, and none is needed: {@code abs(x)} is the blend
   * {@code if (x < 0) -x else x}, which is the int negate node under {@code IfElse}. The only
   * input that overflows a negation is {@code Int.MinValue}, and it is negative, so it takes the
   * {@code IntNeg} arm - the check fires exactly where {@code IntegerExactNumeric} throws. That
   * puts a checked node under a {@code CASE} arm, and that is deliberate: the guard is qualified
   * by the arm, so only the lanes that actually negate can condemn the batch.
   */
  private static Optional<VarkaVectorIR> absolute(
      Expression child,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return intervalOperand(child, "the absolute interval", inputs, literals, sink).map(x -> {
      LiteralSlot zero = VarkaNodeCompiler.intSlot(0, literals);
      return (VarkaVectorIR) new IfElse(new Compare(CompareOp.LT, x, zero),
          new IntNeg(negationMode(x, literals, sink), x), x);
    });
  }

  /**
   * Whether negating {@code x} needs its check: unless its magnitude is known to be at most
   * {@code Int.MaxValue}, the one value whose negation overflows may be there. This family's
   * negate and {@code abs}, and the calendar family's negated month count.
   */
  static Overflow negationMode(VarkaVectorIR x, VarkaSlotTable literals, DeclineSink sink) {
    boolean bounded = VarkaNodeCompiler.boundedByIntMax(x, literals, sink);
    return bounded ? Overflow.WRAP : Overflow.FAIL;
  }

  /**
   * {@code toIntExact(addExact(months, multiplyExact(years, 12)))} - two of the int32 arithmetic
   * nodes composed, both checked in every evaluation mode. Over bounded operands the bound removes
   * both checks, so {@code make_ym_interval(year(d), month(d))} fuses with none. Other years are
   * guarded by {@code [-MAX_YEARS, MAX_YEARS]}, inside which the wrapping multiply is exact, as in
   * {@link #yearsToMonths}. Spark checks the product before it adds the months, so the guard is
   * exact too: a sum that the months would bring back into an int raises there as well. A literal
   * year past the bound declines, since every row raises.
   */
  private static Optional<VarkaVectorIR> makeInterval(
      MakeYMInterval m,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    int mark = literals.size();
    Optional<VarkaVectorIR> years =
        VarkaNodeCompiler.intOperand(m.years(), inputs, literals, sink);
    if (years.isEmpty()) {
      return rolledBack(years, literals, mark);
    }
    Optional<VarkaVectorIR> months =
        VarkaNodeCompiler.intOperand(m.months(), inputs, literals, sink);
    if (months.isEmpty()) {
      return rolledBack(months, literals, mark);
    }
    VarkaVectorIR y = years.get();
    LiteralSlot twelve = twelve(literals);
    if (!(y instanceof LiteralSlot)
        && !VarkaNodeCompiler.cannotOverflow(IntOp.MUL, y, twelve, literals, sink)) {
      y = new GuardedRange(y, -MAX_YEARS, MAX_YEARS, Overflow.FAIL);
    }
    // The guard's range rules the product's overflow out, so the multiply wraps.
    Optional<VarkaVectorIR> scaled = VarkaNodeCompiler.arithOver(
        IntOp.MUL, Overflow.FAIL, y, twelve, m, literals, mark, sink);
    if (scaled.isEmpty()) {
      return rolledBack(scaled, literals, mark);
    }
    return rolledBack(VarkaNodeCompiler.arithOver(
        IntOp.ADD, Overflow.FAIL, months.get(), scaled.get(), m, literals, mark, sink),
        literals, mark);
  }

  /**
   * A term of {@code make_dt_interval}'s sum, or the sum of its first terms: microseconds on the
   * long lane, {@code null} for a literal zero, and the largest magnitude they can have.
   */
  private record Micros(@Nullable VarkaVectorIR value, long most) { }

  /**
   * {@code IntervalUtils.makeDayTimeInterval}: the seconds, a {@code DECIMAL(18, 6)} whose
   * unscaled value is microseconds, plus the days, the hours and the minutes in microseconds,
   * with {@code multiplyExact} and {@code addExact} in that order and in every mode. The days are
   * guarded to the ints whose product fits, and the hours' and minutes' products fit for every
   * int, so the products wrap. Each sum is checked in Spark's order, since one that leaves the
   * long raises there even where the next term would bring it back: days 106751991, hours -1 and
   * 14454.775808 seconds. A sum whose terms cannot leave the long takes no check, and a literal
   * zero, which is what an argument left out is, adds nothing. The guard and the checks read only
   * their own operands' validity, so a row past the long that is null for another argument
   * declines the batch too, and the row path answers its null.
   */
  private static Optional<VarkaVectorIR> makeDayTime(MakeDTInterval m, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<Micros> days = micros(m.days(), MICROS_PER_DAY, inputs, literals, sink);
    Optional<Micros> hours = days.flatMap(
        d -> micros(m.hours(), MICROS_PER_HOUR, inputs, literals, sink));
    Optional<Micros> mins = hours.flatMap(
        h -> micros(m.mins(), MICROS_PER_MINUTE, inputs, literals, sink));
    Optional<Micros> secs = mins.flatMap(n -> seconds(m.secs(), inputs, literals, sink));
    if (secs.isEmpty()) {
      return rolledBack(Optional.empty(), literals, mark, sink, longMark);
    }
    Micros sum = secs.get();
    List<Micros> terms = sink.intervalFault() == IntervalFault.DAYS_ADDED_LAST
        ? List.of(hours.get(), mins.get(), days.get())
        : List.of(days.get(), hours.get(), mins.get());
    boolean checked = false;
    for (Micros term : terms) {
      if (sum.value() == null || term.value() == null) {
        sum = sum.value() == null ? term : sum;
        continue;
      }
      boolean bounded = sum.most() <= Long.MAX_VALUE - term.most();
      boolean fits = bounded || VarkaNodeCompiler.cannotOverflow(
          IntOp.ADD, sum.value(), term.value(), literals, sink);
      checked |= !fits;
      sum = new Micros(
          new IntArith(IntOp.ADD, fits ? Overflow.WRAP : Overflow.FAIL, sum.value(), term.value()),
          bounded ? sum.most() + term.most() : Long.MAX_VALUE);
    }
    if (checked && sink.declinesTwoLaneChecks()) {
      // The checked sums are dt + dt2's, which ran slower than the row path there (VARKA-612).
      return rolledBack(sink.decline(VarkaKernelPlan.TWO_LANE_CHECK_REASON, m), literals, mark,
          sink, longMark);
    }
    return Optional.of(sum.value() == null ? sink.longSlot(0L) : sum.value());
  }

  /** An int count of {@code unit} microseconds as a term of {@link #makeDayTime}'s sum. */
  private static Optional<Micros> micros(Expression count, long unit, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    long limit = Long.MAX_VALUE / unit;
    if (count instanceof Literal l && l.value() instanceof Integer n) {
      if (n < -limit || n > limit) {
        return sink.decline("make_dt_interval of " + n + " days, past the long on every row",
            count);
      }
      return Optional.of(new Micros(n == 0 ? null : sink.longSlot(n * unit), Math.abs(n * unit)));
    }
    return VarkaNodeCompiler.intOperand(count, inputs, literals, sink).map(x -> {
      VarkaVectorIR factor = sink.longSlot(unit);
      boolean guarded = limit < Integer.MAX_VALUE && !VarkaNodeCompiler.cannotOverflow(
          IntOp.MUL, VarkaIntervalCastCompiler.widen(x), factor, literals, sink);
      VarkaVectorIR inside =
          guarded ? new GuardedRange(x, -limit, limit, Overflow.FAIL) : x;
      return new Micros(new IntArith(IntOp.MUL, Overflow.WRAP,
          VarkaIntervalCastCompiler.widen(inside), factor), Math.min(limit, 1L << 31) * unit);
    });
  }

  /** The seconds of {@code make_dt_interval}: a {@code DECIMAL(18, 6)}'s unscaled value. */
  private static Optional<Micros> seconds(Expression secs, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (!(secs.dataType() instanceof DecimalType type) || type.scale() != 6) {
      return sink.decline("seconds of type " + secs.dataType().simpleString()
          + ", not a decimal of scale 6", secs);
    }
    if (secs instanceof Literal l && l.value() instanceof Decimal d && d.isZero()) {
      return Optional.of(new Micros(null, 0));
    }
    return decimalOperand(secs, inputs, literals, sink)
        .map(s -> new Micros(s, 999_999_999_999_999_999L));
  }

  /**
   * {@code Math.multiplyExact(months, num)} for the int-family arms. Both operands have to be
   * bounded before the check comes off, and a stored interval column never is, so an int column
   * multiplier declines; an integral literal of any width is {@link #yearMonthTimesLiteral}. A
   * {@code BIGINT} column and the {@code Decimal} arm are not int32 lanes and decline by type
   * rather than reaching {@code intOperand}, which would report them as "not an int column or
   * literal" and hide which of the two is wrong. A {@code FLOAT} or {@code DOUBLE} factor is
   * {@link #floatingProduct}'s.
   */
  private static Optional<VarkaVectorIR> multiply(
      MultiplyYMInterval m,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (VarkaFloatingCompiler.floatingLane(m.num().dataType()).isPresent()) {
      return floatingProduct(m.interval(), m.num(), LaneType.INT, m, inputs, literals, sink);
    }
    if (m.num() instanceof Literal l && l.dataType() instanceof IntegralType) {
      return yearMonthTimesLiteral(m, l, inputs, literals, sink);
    }
    if (!m.num().dataType().equals(DataTypes.IntegerType)) {
      return sink.decline("interval multiplier of type " + m.num().dataType().simpleString()
          + " is not an int32 lane", m);
    }
    int mark = literals.size();
    Optional<VarkaVectorIR> x =
        intervalOperand(m.interval(), "the multiplied interval", inputs, literals, sink);
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark);
    }
    Optional<VarkaVectorIR> k = VarkaNodeCompiler.intOperand(m.num(), inputs, literals, sink);
    if (k.isEmpty()) {
      return rolledBack(k, literals, mark);
    }
    return rolledBack(VarkaNodeCompiler.arithOver(
        IntOp.MUL, Overflow.FAIL, x.get(), k.get(), m, literals, mark, sink), literals, mark);
  }

  /**
   * {@code ym * k} for an integral literal {@code k} (VARKA-103 2.2): Spark's
   * {@code multiplyExact(months, k)}, or {@code toIntExact} of the long product for a
   * {@code BIGINT} {@code k}, raising exactly where the true product leaves the int. Unless the
   * bounds prove it fits, the count is guarded to {@link #yearMonthProductBounds}; the wrapping
   * multiply by {@code (int) k} is then exact, agreeing with the true product modulo {@code 2^32}.
   * Under {@code try_multiply} the guard nulls the lane instead of declining the batch
   * ({@link #ownError}), which is Spark's NULL on overflow.
   */
  private static Optional<VarkaVectorIR> yearMonthTimesLiteral(
      MultiplyYMInterval m,
      Literal l,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(l.value() instanceof Number n)) {
      return sink.decline("interval multiplier is a NULL literal", m);
    }
    long k = n.longValue();
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        intervalOperand(m.interval(), "the multiplied interval", inputs, literals, sink);
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark, sink, longMark);
    }
    VarkaVectorIR months = x.get();
    if (months.laneType() != LaneType.INT) {
      literals.truncate(mark);
      sink.truncateLong(longMark);
      return sink.decline("the multiplied interval computed on the " + months.laneType()
          + " lane, not the int", m);
    }
    if (k == 1) {
      return x;
    }
    LiteralSlot factor = VarkaNodeCompiler.intSlot((int) k, literals);
    if (k != 0 && (k != (int) k
        || !VarkaNodeCompiler.cannotOverflow(IntOp.MUL, months, factor, literals, sink))) {
      long[] bounds = yearMonthProductBounds(k);
      months = new GuardedRange(months, bounds[0], bounds[1], ownError(m));
    }
    return Optional.of(new IntArith(IntOp.MUL, Overflow.WRAP, months, factor));
  }

  /**
   * {@code IntMath.divide(months, num, RoundingMode.HALF_UP)} for a literal {@code num} of the
   * int family. Spark raises before dividing, in every mode, on {@code num == 0}, which the
   * compiler refuses, and on {@code months == Int.MinValue && num == -1}: {@code -1} is
   * {@link #negatedQuotient}. A {@code FLOAT} or {@code DOUBLE} divisor, column or literal, is
   * {@link #floatingQuotient}'s. A column, a decimal divisor, and a {@code Long} literal (which
   * takes {@code LongMath.divide}), decline.
   *
   * <p>HALF_UP stays on the int lane for {@code |d| >= 2}, with no widening and no guard. With
   * {@code q = m / d} truncated and {@code r = m - q * d} (so {@code |r| < |d|}, and {@code r}
   * has the sign of {@code m} or is zero), the quotient moves one step away from zero iff
   * {@code 2 * |r| >= |d|}, i.e. iff {@code |r| >= ceil(|d| / 2)}, in the direction
   * {@code sign(m) * sign(d)}. The multiply wraps and is still exact, since the true remainder
   * fits an int; negating {@code r} cannot overflow, since {@code |r| < 2^31}; and
   * {@code q + 1} cannot overflow, since {@code |q| <= 2^30}. The rule is swept over every int
   * dividend in {@code VarkaEmitterYmDivideSuite} and {@code verify_ym_division.py}.
   */
  private static Optional<VarkaVectorIR> divide(
      DivideYMInterval m,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (VarkaFloatingCompiler.floatingLane(m.num().dataType()).isPresent()) {
      return floatingQuotient(m.interval(), m.num(), LaneType.INT, m, inputs, literals, sink);
    }
    DataType type = m.num().dataType();
    if (type.equals(DataTypes.LongType)) {
      return sink.decline("interval divisor of type bigint takes LongMath.divide, which the "
          + "int lane does not lower", m);
    }
    if (!type.equals(DataTypes.IntegerType) && !type.equals(DataTypes.ShortType)
        && !type.equals(DataTypes.ByteType)) {
      return sink.decline("interval divisor of type " + type.simpleString()
          + " is not an integral literal", m);
    }
    if (!(m.num() instanceof Literal l)) {
      return sink.decline("interval divisor is not a literal", m);
    }
    if (!(l.value() instanceof Number n)) {
      return sink.decline("interval divisor is a NULL literal", m);
    }
    int d = n.intValue();
    if (d == 0) {
      return sink.decline("interval divided by a literal zero "
          + (m.nullOnError() ? "is NULL on every row" : "raises"), m);
    }
    int mark = literals.size();
    Optional<VarkaVectorIR> x =
        intervalOperand(m.interval(), "the divided interval", inputs, literals, sink);
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark);
    }
    VarkaVectorIR months = x.get();
    if (d == 1) {
      return x;
    }
    if (d == -1) {
      return rolledBack(negatedQuotient(m, months, literals, sink), literals, mark);
    }
    int away = d > 0 ? 1 : -1;
    int half = (int) ((Math.abs((long) d) + 1) / 2);
    LiteralSlot zero = VarkaNodeCompiler.intSlot(0, literals);
    VarkaVectorIR q = new ConstDivide(months, d);
    VarkaVectorIR r = new IntArith(IntOp.SUB, Overflow.WRAP, months,
        new IntArith(IntOp.MUL, Overflow.WRAP, q, VarkaNodeCompiler.intSlot(d, literals)));
    Compare negative = new Compare(CompareOp.LT, months, zero);
    VarkaVectorIR magnitude = new IfElse(negative, new IntNeg(Overflow.WRAP, r), r);
    VarkaVectorIR step = new IfElse(negative, VarkaNodeCompiler.intSlot(-away, literals),
        VarkaNodeCompiler.intSlot(away, literals));
    VarkaVectorIR bump = new IfElse(
        new Compare(CompareOp.GE, magnitude, VarkaNodeCompiler.intSlot(half, literals)),
        step, zero);
    return Optional.of(new IntArith(IntOp.ADD, Overflow.WRAP, q, bump));
  }

  /**
   * An interval over -1, on the int or the long lane: its negation, checked, since
   * {@code IntervalMathUtils.divide} raises at the least count alone, in every mode. A batch that
   * holds one declines, and the row engine raises with the query's context (SPARK-61352). The
   * {@code try_} form nulls that lane.
   */
  private static Optional<VarkaVectorIR> negatedQuotient(
      Expression whole, VarkaVectorIR x, VarkaSlotTable literals, DeclineSink sink) {
    if (ownError(whole) == Overflow.NULL) {
      return VarkaNodeCompiler.tryNegation(whole, Optional.of(x), false, literals, sink);
    }
    return Optional.of(new IntNeg(
        x.laneType() == LaneType.INT ? negationMode(x, literals, sink) : Overflow.FAIL, x));
  }

  /**
   * The guard of the HALF_UP interval lowering, by which an interval times or over a floating
   * factor rounds the double product or quotient {@code p} to the interval's int or long
   * (`VARKA-342.md` 2.4): the inclusive bounds of the doubles whose HALF_UP lands in the int,
   * {@code (-2^31 - 0.5, 2^31 - 0.5)} exclusive, and in the long, {@code [-2^63, 2^63)}. The
   * lowering is {@link #scaledHalfUp}; {@code VarkaProofFiles} renders {@code fp_half_up.smt2}
   * from these values, which is why they and this class are public.
   */
  public static final double HALF_UP_INT_LO = Math.nextUp(-0x1p31 - 0.5);
  public static final double HALF_UP_INT_HI = Math.nextDown(0x1p31 - 0.5);
  public static final double HALF_UP_LONG_LO = -0x1p63;
  public static final double HALF_UP_LONG_HI = Math.nextDown(0x1p63);

  /**
   * {@code ym * x} or {@code dt * x} for a {@code FLOAT} or {@code DOUBLE} factor {@code x}:
   * Spark's {@code DoubleMath.roundToInt(months * (double) x, HALF_UP)} or {@code roundToLong} of
   * the microseconds' product in every mode, a bare {@code ArithmeticException} where the
   * product is NaN, infinite or rounds past the type. The lowering is {@link #scaledHalfUp}; a
   * lane it declines is a batch the row engine raises on. {@code lane} is the count's,
   * {@code INT} for months and {@code LONG} for microseconds. The day-time form converts to and
   * from the long lane, so the kernel plan declines it at the unknown emit level.
   */
  private static Optional<VarkaVectorIR> floatingProduct(
      Expression interval,
      Expression factor,
      LaneType lane,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return floatingScaled(IntOp.MUL, interval, factor, lane, whole, inputs, literals, sink);
  }

  /**
   * {@code ym / x} or {@code dt / x} for a {@code FLOAT} or {@code DOUBLE} divisor {@code x}:
   * Spark's {@code DoubleMath.roundToInt(months / (double) x, HALF_UP)} or {@code roundToLong} of
   * the microseconds' quotient in every mode, after raising
   * {@code INTERVAL_DIVIDED_BY_ZERO} on a zero divisor of either sign, which the {@code DIV}'s
   * {@code FAIL} mode declines, so that the row engine raises it with the query's context. A
   * NaN, an infinity or a quotient rounding past the type raises Guava's bare error, which the
   * guard declines. {@code lane} is the count's, {@code INT} for months and {@code LONG} for
   * microseconds; the day-time form converts to and from the long lane, so the kernel plan
   * declines it at the unknown emit level, as it does the product.
   */
  private static Optional<VarkaVectorIR> floatingQuotient(
      Expression interval,
      Expression factor,
      LaneType lane,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return floatingScaled(IntOp.DIV, interval, factor, lane, whole, inputs, literals, sink);
  }

  private static Optional<VarkaVectorIR> floatingScaled(
      IntOp op,
      Expression interval,
      Expression factor,
      LaneType lane,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // The guard on the double product and the rounding's two compares are double-lane masks,
    // which C2 does not lower at two 64-bit lanes on x86: ym * x read 0.69 and 0.58 times the row
    // path there (VARKA-798). Only that form is declined, over a column factor, the one timed: a
    // quotient divides, which may hide the masks as the ANSI x / y's division does, and no 128-bit
    // run times ym / x, a float factor or a literal.
    // dt / x is declined at emit level 3 only (VARKA-798b): there a default session at two lanes
    // fuses it, and it read 0.4 times the row path on the EPYC 9V45 at 128 bits. dt * x shares
    // its lowering and read 0.6 and 0.4 times there (VARKA-798c), so it is declined the same way.
    // At the unknown level the kernel plan already refuses their long conversions, and level 2 at
    // two lanes is an explicit setting (VARKA-798.md 8.1). The decline is made before either
    // operand is compiled, so it leaves no slot behind.
    if (lane == LaneType.INT && op == IntOp.MUL
        && DataTypes.DoubleType.equals(factor.dataType()) && !(factor instanceof Literal)
        && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON, whole);
    }
    if (lane == LaneType.LONG && DataTypes.DoubleType.equals(factor.dataType())
        && !(factor instanceof Literal) && sink.declinesTwoLaneChecks()
        && sink.options().useAVX() == VarkaEmitOptions.AVX512_LEVEL) {
      return sink.decline(op == IntOp.DIV
          ? VarkaKernelPlan.TWO_LANE_DAY_TIME_QUOTIENT_REASON
          : VarkaKernelPlan.TWO_LANE_DAY_TIME_PRODUCT_REASON, whole);
    }
    boolean product = op == IntOp.MUL;
    String operand = product ? "the multiplied interval" : "the divided interval";
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> count = lane == LaneType.INT
        ? intervalOperand(interval, operand, inputs, literals, sink)
        : dayTimeOperand(interval, operand, inputs, literals, sink);
    if (count.isPresent() && count.get().laneType() != lane) {
      count = sink.decline("an interval count computed on the " + count.get().laneType()
          + " lane, not the " + lane, whole);
    }
    if (count.isEmpty()) {
      return rolledBack(count, literals, mark, sink, longMark);
    }
    Optional<VarkaVectorIR> x = VarkaNodeCompiler.compileNode(factor, inputs, literals, sink);
    if (x.isPresent() && !x.get().laneType().isFloating()) {
      x = sink.decline("an interval " + (product ? "factor" : "divisor") + " computed on the "
          + x.get().laneType() + " lane", factor);
    }
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark, sink, longMark);
    }
    return Optional.of(scaledHalfUp(op, count.get(), x.get(),
        v -> VarkaNodeCompiler.doubleSlot(v, sink),
        v -> VarkaNodeCompiler.bitsSlot(v, lane, literals, sink), ownError(whole)));
  }

  /**
   * Spark's HALF_UP of an interval count {@code m} times ({@code MUL}) or over ({@code DIV}) a
   * floating factor {@code x}, `VARKA-342.md` 2.4: Guava's {@code roundToInt} or
   * {@code roundToLong} of {@code (double) m * (double) x} or {@code (double) m / (double) x},
   * where a NaN, an infinity or a value rounding past the count's type raises. The count is
   * converted to a double exactly for a month count and rounded to nearest for a microsecond one,
   * as Java's {@code (double)} is; a {@code FLOAT} factor is widened exactly. Then
   *
   * <pre>
   *   p = m * x  or  m / x       a DIV in FAIL: a live zero divisor declines, in every mode
   *   g = guard(p)               FAIL outside {@link #HALF_UP_INT_LO} to {@link #HALF_UP_INT_HI}
   *                              (or the long's pair), NaN and the infinities among them
   *   t = (int or long) g        the truncation, exact inside the guard
   *   f = g - (double) t         the fractional part, exact
   *   r = t + (f >= 0.5 ? 1 : f <= -0.5 ? -1 : 0)
   * </pre>
   *
   * <p>The tie moves away from zero, as Guava's {@code x + copySign(0.5, x)} does, and
   * {@code fp_half_up.smt2} proves {@code r} equal to Guava's answer at every double inside each
   * guard. The two tests of {@code f} are IEEE compares, since {@code f} is never NaN on a lane
   * the guard admits, crossed to the count's lane so that the step is added there: a choice's
   * condition and values share one lane. {@code r} cannot overflow: it is Guava's answer, which
   * the guard keeps in the type. {@code doubleLit} and {@code countLit} make the literals, a
   * double and a value of the count's lane, which is {@code INT} or {@code LONG}.
   */
  public static VarkaVectorIR scaledHalfUp(IntOp op, VarkaVectorIR m, VarkaVectorIR x,
      DoubleFunction<VarkaVectorIR> doubleLit, LongFunction<VarkaVectorIR> countLit) {
    return scaledHalfUp(op, m, x, doubleLit, countLit, Overflow.FAIL);
  }

  /**
   * {@link #scaledHalfUp(IntOp, VarkaVectorIR, VarkaVectorIR, DoubleFunction, LongFunction)}
   * with {@code own} what a lane does where Spark raises: {@code FAIL} declines the batch, and
   * {@code NULL}, the {@code try_} form, nulls it. The zero divisor's test and the guard take
   * it, and both are exact (VARKA-665.md 2).
   */
  private static VarkaVectorIR scaledHalfUp(IntOp op, VarkaVectorIR m, VarkaVectorIR x,
      DoubleFunction<VarkaVectorIR> doubleLit, LongFunction<VarkaVectorIR> countLit,
      Overflow own) {
    LaneType lane = m.laneType();
    if (lane != LaneType.INT && lane != LaneType.LONG) {
      throw VarkaErrors.illegalArgument("an interval count is on the int or the long lane, not "
          + lane);
    }
    if (op != IntOp.MUL && op != IntOp.DIV) {
      throw VarkaErrors.illegalArgument("an interval is scaled by MUL or DIV, not " + op);
    }
    VarkaVectorIR factor = switch (x.laneType()) {
      case DOUBLE -> x;
      case FLOAT -> new ConvertLane(x, LaneType.DOUBLE);
      case BYTE, SHORT, INT, LONG -> throw VarkaErrors.illegalArgument(
          "an interval's floating factor is on a floating lane, not " + x.laneType());
    };
    boolean months = lane == LaneType.INT;
    VarkaVectorIR p = new IntArith(op, op == IntOp.DIV ? own : Overflow.WRAP,
        new ConvertLane(m, LaneType.DOUBLE), factor);
    VarkaVectorIR g = GuardedRange.floating(p, months ? HALF_UP_INT_LO : HALF_UP_LONG_LO,
        months ? HALF_UP_INT_HI : HALF_UP_LONG_HI, own);
    VarkaVectorIR t = new ConvertLane(g, lane);
    VarkaVectorIR f = new IntArith(IntOp.SUB, Overflow.WRAP, g,
        new ConvertLane(t, LaneType.DOUBLE));
    var up = new CrossLane(new Compare(CompareOp.IEEE_LE, doubleLit.apply(0.5), f), lane);
    var down = new CrossLane(new Compare(CompareOp.IEEE_LE, f, doubleLit.apply(-0.5)), lane);
    VarkaVectorIR step = new IfElse(up, countLit.apply(1),
        new IfElse(down, countLit.apply(-1), countLit.apply(0)));
    return new IntArith(IntOp.ADD, Overflow.WRAP, t, step);
  }

  /**
   * What a lane does where {@code e}'s own operation raises: {@code NULL} in its {@code try_}
   * form, else {@code FAIL}, since Spark raises an interval's error in every other mode. The TRY
   * form of {@code Add} and {@code Subtract} carries it as the evaluation mode, the products and
   * quotients as {@code nullOnError}. It is the mode of the node's own check alone: an operand
   * compiles with its own, so an error of an argument declines the batch to the row engine,
   * which raises it (VARKA-665.md 3.1).
   */
  private static Overflow ownError(Expression e) {
    boolean nulls = (e instanceof NullOnErrorBinaryExpression n && n.nullOnError())
        || (e instanceof BinaryArithmetic a && EvalMode$.MODULE$.TRY().equals(a.evalMode()));
    return nulls ? Overflow.NULL : Overflow.FAIL;
  }

  /**
   * The shared body of the binary interval arms. Spark computes {@code ym + ym} and
   * {@code ym - ym} with {@code IntervalMathUtils.addExact}/{@code subtractExact}, which throw in
   * every evaluation mode but TRY, where the sum is NULL ({@link #ownError}). So the declared
   * mode is read off that alone, never LEGACY's wrap, and {@code arithOver}'s bound is the only
   * thing that takes the check off.
   */
  private static Optional<VarkaVectorIR> intervalArith(
      IntOp op,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    int mark = literals.size();
    Optional<VarkaVectorIR> x =
        intervalOperand(l, "the left interval operand", inputs, literals, sink);
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark);
    }
    Optional<VarkaVectorIR> y =
        intervalOperand(r, "the right interval operand", inputs, literals, sink);
    if (y.isEmpty()) {
      return rolledBack(y, literals, mark);
    }
    return rolledBack(VarkaNodeCompiler.arithOver(
        op, ownError(whole), x.get(), y.get(), whole, literals, mark, sink), literals, mark);
  }

  /**
   * An operand of the day-time interval algebra: a value whose lane is a count of microseconds,
   * the long lane. The column, the literal and the unit relabel are the time family's leaves, and
   * nested interval arithmetic is the arms above, so this is a type gate over the same walk, as
   * {@link #intervalOperand} is for the year-month half.
   */
  static Optional<VarkaVectorIR> dayTimeOperand(
      Expression e,
      String position,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(e.dataType() instanceof DayTimeIntervalType)) {
      return sink.decline(position + " of type " + e.dataType().simpleString()
          + " is not a day-time interval", e);
    }
    Optional<VarkaVectorIR> compiled = VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
    if (compiled.isPresent() && compiled.get().laneType() != LaneType.LONG) {
      return sink.decline(position + " computed on the "
          + compiled.get().laneType() + " lane, not the long", e);
    }
    return compiled;
  }

  /**
   * {@code dt + dt2} and {@code dt - dt2}: {@code IntervalMathUtils.addExact} and
   * {@code subtractExact}, which raise in every evaluation mode but TRY, so the declared mode is
   * {@link #ownError}'s and {@code arithOver}'s bound is the only thing that takes the check off.
   * Two units meet through type coercion's cast to the wider type, which the time family compiles
   * to the child for a SECOND end field or the operand's own type, and to a truncation for any
   * other end, since a stored count need not be a whole number of its own unit
   * ({@code CAST(1.0001 AS INTERVAL HOUR)} is not).
   */
  private static Optional<VarkaVectorIR> dayTimeArith(
      IntOp op,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        dayTimeOperand(l, "the left interval operand", inputs, literals, sink);
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark, sink, longMark);
    }
    Optional<VarkaVectorIR> y =
        dayTimeOperand(r, "the right interval operand", inputs, literals, sink);
    if (y.isEmpty()) {
      return rolledBack(y, literals, mark, sink, longMark);
    }
    return rolledBack(VarkaNodeCompiler.arithOver(
        op, ownError(whole), x.get(), y.get(), whole, literals, mark, sink), literals, mark,
        sink, longMark);
  }

  /**
   * Whether the node a measured day-time form builds over its operands carries a check on the long
   * lane: the add's or subtract's own mode, the checked negation under {@code abs}'s blend, or the
   * range guard of a product's operand. {@code (-dt) * 1}, which builds no node of its own, has
   * none, so its operand's check is left to the negation's (unmeasured) family.
   */
  private static boolean ownLongCheck(VarkaVectorIR root, @Nullable IntOp op) {
    if (op == null) {
      return root instanceof IfElse e && e.thenNode() instanceof IntNeg n
          && n.mode() != Overflow.WRAP;
    }
    // The form's own node is an IntArith of its operation: a product with a factor of 0 or 1 is
    // its operand itself, whose check is that operand's family's.
    if (!(root instanceof IntArith a) || a.op() != op || a.laneType() != LaneType.LONG) {
      return false;
    }
    return a.mode() != Overflow.WRAP || (op == IntOp.MUL && a.left() instanceof GuardedRange g
        && g.child().laneType() == LaneType.LONG);
  }



  /**
   * {@code built}, or empty with {@link VarkaKernelPlan#TWO_LANE_CHECK_REASON} where its tree
   * still holds a check on the long lane and the session refuses those on the two-lane host
   * ({@link DeclineSink#declinesTwoLaneChecks}). Only the day-time forms the 128-bit baseline
   * measured slower than the row path ask it, {@code dt + dt2 - dt}, {@code abs(dt)} and
   * {@code dt * 3} (VARKA-612), with {@code dt / 0.5}, whose kernel is {@code dt * 2}'s: the
   * other long-lane checks, the TIME and TIMESTAMP_NTZ ones
   * among them, keep fusing until a measurement says otherwise. Only the form's own check counts
   * ({@link #ownLongCheck}), not one in its operands, which is that operand's family's to decline:
   * an add or subtract whose check the range lattice took off wraps and stays fused; {@code abs}
   * and the product build theirs whatever the range. A decimal factor's product, {@code dt * 1.5},
   * and the divide, {@code dt / 1.5}, keep their operand's range guard under the half-up divide,
   * which is not the product's own node: the product, unmeasured, fuses at both widths. A
   * quotient whose fraction's denominator is not a power of two, {@code dt / 1.5} among them,
   * declines in {@link #dayTimeDivide} itself (VARKA-710).
   */
  private static Optional<VarkaVectorIR> twoLaneMeasured(Supplier<Optional<VarkaVectorIR>> form,
      @Nullable IntOp op, Expression whole, VarkaSlotTable literals, DeclineSink sink) {
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> built = form.get();
    if (built.isPresent() && sink.declinesTwoLaneChecks() && ownLongCheck(built.get(), op)) {
      // A declined form leaves no literal slot behind, as a declined BIGINT operation does.
      literals.truncate(mark);
      sink.truncateLong(longMark);
      return sink.decline(VarkaKernelPlan.TWO_LANE_CHECK_REASON, whole);
    }
    return built;
  }

  /**
   * {@code dt * k} and {@code k * dt} for a literal {@code k} (or a floating {@code k}, below),
   * both of which the analyzer builds as {@code MultiplyDTInterval(dt, k)} (VARKA-103 2.2, 2.4).
   * An integral {@code k} is Spark's {@code Math.multiplyExact(micros, k)} in every mode,
   * raising a bare {@code ArithmeticException} on overflow: the product overflows exactly where
   * the operand leaves {@link #dayTimeProductBounds}, so the operand is range-guarded and the
   * multiply wraps, a lane outside the guard declining the batch so that the row engine raises.
   * {@code k = 1} is the operand, and {@code k = 0} a wrapping multiply that cannot overflow and
   * keeps the operand's nulls. A decimal {@code k} is {@link #dayTimeByRatio} over its value as
   * a fraction.
   * A column factor needs the checked long multiply of row 104 and declines. A {@code FLOAT} or
   * {@code DOUBLE} factor is {@link #floatingProduct}'s.
   */
  private static Optional<VarkaVectorIR> dayTimeMultiply(
      MultiplyDTInterval m,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    DataType type = m.num().dataType();
    if (VarkaFloatingCompiler.floatingLane(type).isPresent()) {
      return floatingProduct(m.interval(), m.num(), LaneType.LONG, m, inputs, literals, sink);
    }
    if (!(type instanceof IntegralType) && !(type instanceof DecimalType)) {
      return sink.decline("day-time interval factor of type " + type.simpleString()
          + " is not an integral or decimal literal", m);
    }
    if (!(m.num() instanceof Literal l)) {
      return sink.decline(type instanceof DecimalType
          ? "day-time interval factor is a decimal column: only a decimal literal fuses"
          : "day-time interval factor is not a literal: a column factor needs "
              + "the checked long multiply of row 104", m);
    }
    if (l.value() == null) {
      return sink.decline("day-time interval factor is a NULL literal", m);
    }
    if (l.value() instanceof Decimal d) {
      // Spark's Decimal product: the exact x * c, since a long times an unscaled value within a
      // long has at most 38 digits, inside MathContext(39, DOWN), then setScale(0, HALF_UP)
      // and longValueExact, a bare ArithmeticException past the long.
      BigInteger[] c = decimalFraction(d.toJavaBigDecimal(), m, sink);
      return c == null ? Optional.empty() : dayTimeByRatio(m.interval(), c[0], c[1], m, inputs,
          literals, sink);
    }
    long k = ((Number) l.value()).longValue();
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        dayTimeOperand(m.interval(), "the multiplied interval", inputs, literals, sink);
    if (x.isEmpty() || k == 1) {
      return rolledBack(x, literals, mark, sink, longMark);
    }
    return Optional.of(dayTimeTimes(x.get(), k, ownError(m), sink));
  }

  /**
   * {@code x * k} for a literal {@code k}, guarded to the longs whose product fits unless
   * {@code k} is zero, the multiply wrapping under the guard. {@code own} is the guard's mode:
   * its bounds are {@code multiplyExact}'s domain exactly, so {@code NULL} nulls the lanes Spark
   * nulls and no other.
   */
  private static VarkaVectorIR dayTimeTimes(
      VarkaVectorIR x, long k, Overflow own, DeclineSink sink) {
    VarkaVectorIR operand = x;
    if (k != 0) {
      long[] bounds = dayTimeProductBounds(k);
      operand = new GuardedRange(operand, bounds[0], bounds[1], own);
    }
    return new IntArith(IntOp.MUL, Overflow.WRAP, operand, sink.longSlot(k));
  }

  /**
   * {@code dt / k}, {@code DivideDTInterval}, over an integral or decimal literal {@code k}, and
   * over an integral or decimal column by {@link #dayTimeByColumn} and
   * {@link #dayTimeByDecimalColumn}. Its every evaluation is
   * {@code IntervalMathUtils.divide} (VARKA-103 2.4). A {@code FLOAT} or {@code DOUBLE} divisor,
   * column or literal, is {@link #floatingQuotient}'s. An integral {@code k} is
   * {@code LongMath.divide(micros, k, HALF_UP)}: {@code k = 0} raises on every row and declines
   * here, {@code k = 1} is the operand, a divisor of a day is
   * {@link VarkaNodeCompiler#halfUpDivLong}, exact over every long, and any other divisor is
   * {@link #halfUpGuarded}'s. On a host whose 64-bit species have two lanes or fewer
   * ({@link DeclineSink#declinesTwoLaneChecks}) a divisor of a day, integral or
   * decimal, whose fraction {@code 1 / k} in lowest terms has a denominator that is not a power of
   * two declines with {@link VarkaKernelPlan#TWO_LANE_DAY_TIME_DIVIDE_REASON}: {@code dt / 24},
   * {@code dt / 24.0} and {@code dt / 1.5} decline, {@code dt / 2} and {@code dt / 2.0} fuse
   * (VARKA-710). A decimal {@code k} is {@link #dayTimeByRatio} over {@code 1 / k}.
   *
   * <p>The quotient by a literal leaves the long only for {@code k = -1}, which is
   * {@link #negatedQuotient}, and for a decimal under one in magnitude, whose guard declines the
   * batch. A column divisor and a floating one, a literal included, can raise too (zero, a NaN, a
   * quotient past the long). A declined batch falls back as {@link #floatingQuotient} says, and
   * the session tests hold the raise's query context to the row engine's.
   */
  private static Optional<VarkaVectorIR> dayTimeDivide(
      DivideDTInterval m,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    DataType type = m.num().dataType();
    if (VarkaFloatingCompiler.floatingLane(type).isPresent()) {
      return floatingQuotient(m.interval(), m.num(), LaneType.LONG, m, inputs, literals, sink);
    }
    if (!(type instanceof IntegralType) && !(type instanceof DecimalType)) {
      return sink.decline("day-time interval divisor of type " + type.simpleString()
          + " is not an integral or decimal literal", m);
    }
    if (!(m.num() instanceof Literal l)) {
      return type instanceof DecimalType decimal
          ? dayTimeByDecimalColumn(m, decimal, inputs, literals, sink)
          : dayTimeByColumn(m, inputs, literals, sink);
    }
    if (l.value() == null) {
      return sink.decline("day-time interval divisor is a NULL literal", m);
    }
    BigInteger num;
    BigInteger den;
    if (l.value() instanceof Decimal d) {
      BigInteger[] c = decimalFraction(d.toJavaBigDecimal(), m, sink);
      if (c == null) {
        return Optional.empty();
      }
      // 1 / (u / 10^s) = 10^s / u, the denominator kept positive.
      num = c[1].multiply(BigInteger.valueOf(c[0].signum()));
      den = c[0].abs();
    } else {
      BigInteger k = BigInteger.valueOf(((Number) l.value()).longValue());
      num = k.signum() < 0 ? BigInteger.ONE.negate() : BigInteger.ONE;
      den = k.abs();
    }
    if (den.signum() == 0) {
      return sink.decline("day-time interval divided by a literal zero "
          + (m.nullOnError() ? "is NULL on every row" : "raises"), m);
    }
    if (num.negate().equals(den)) {
      int mark = literals.size();
      int longMark = sink.longMark();
      return rolledBack(dayTimeOperand(m.interval(), "the divided interval", inputs, literals,
          sink).flatMap(x -> negatedQuotient(m, x, literals, sink)), literals, mark, sink,
          longMark);
    }
    // A divisor whose fraction 1 / k, in lowest terms, has a denominator that is not a power
    // of two makes halfUpDivLong divide by a long constant twice, by a day's odd part and by
    // that denominator, and dt / 24 ran slower than the row path at two 64-bit lanes
    // (VARKA-710), where dt * 1.5, which divides once, did not. The rule reads the fraction,
    // not the literal's spelling: dt / 24.0 and dt / 1.5 (2 / 3) decline with dt / 24, and
    // dt / 2 and dt / 2.0 stay fused. Only the quotient is declined: a decimal product whose
    // fraction divides twice, dt * 0.2, is unmeasured and keeps fusing (VARKA-710.md 3.4).
    if (sink.declinesTwoLaneChecks()) {
      long[] fraction = dayTimeFraction(num, den);
      if (fraction != null && Long.bitCount(fraction[1]) > 1) {
        return sink.decline(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON, m);
      }
    }
    return dayTimeByRatio(m.interval(), num, den, m, inputs, literals, sink);
  }

  /**
   * {@code HALF_UP(x * num / den)} over the day-time operand {@code interval}, with {@code den}
   * positive, the fraction taken to its lowest terms first: Spark's answer for a decimal factor
   * {@code u / 10^s} and a divisor {@code u / 10^s} alike, since {@code Decimal}'s product is
   * exact and its quotient, cut {@code DOWN} at 39 fractional digits, rounds {@code HALF_UP} to
   * the same integer as the exact one (VARKA-103 2.4).
   *
   * <ul>
   *   <li>{@code den = 1} is the product by {@code num}, its guard exact as an integral factor's;
   *   <li>a {@code den} that does not divide a day is {@link #halfUpGuarded}'s;
   *   <li>otherwise the operand is guarded to the longs whose product
   *       by {@code |num|} fits, then multiplied wrapping, then divided by {@code den} with
   *       {@link VarkaNodeCompiler#halfUpDivLong}, the sign of {@code num} taken by dividing by
   *       {@code -den}. The guard is not Spark's raise: it declines lanes whose product leaves
   *       the long though the quotient would not, which the row engine answers; where it admits
   *       a lane every step is exact.
   * </ul>
   */
  private static Optional<VarkaVectorIR> dayTimeByRatio(
      Expression interval,
      BigInteger num,
      BigInteger den,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    long[] fraction = dayTimeFraction(num, den);
    if (fraction == null) {
      return halfUpGuarded(interval, num, den, whole, inputs, literals, sink);
    }
    long n = fraction[0];
    long d = fraction[1];
    Overflow own = ownError(whole);
    // With both a numerator past one and a denominator, the guard is on the product before the
    // division, which Spark does not raise on: in the try_ form it would null lanes Spark
    // answers, so the form declines.
    if (own == Overflow.NULL && d != 1 && Math.abs(n) != 1) {
      return sink.decline("day-time interval scaled by " + n + "/" + d + " in try_ form: its "
          + "range guard is wider than Spark's error, and would null rows Spark answers", whole);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        dayTimeOperand(interval, "the scaled interval", inputs, literals, sink);
    if (x.isEmpty() || (n == 1 && d == 1)) {
      return rolledBack(x, literals, mark, sink, longMark);
    }
    if (d == 1) {
      return Optional.of(dayTimeTimes(x.get(), n, own, sink));
    }
    long magnitude = Math.abs(n);
    VarkaVectorIR scaled =
        magnitude == 1 ? x.get() : dayTimeTimes(x.get(), magnitude, own, sink);
    return Optional.of(VarkaNodeCompiler.halfUpDivLong(scaled, n < 0 ? -d : d, sink));
  }

  /**
   * {@code HALF_UP(x * n / d)} for the {@code n / d} that {@code num / den} is in lowest terms,
   * {@code d} no divisor of a day: {@code dt / 7}, {@code dt / 1.3}. With {@code h = d >> 1} the
   * answer is {@code x * n}, moved {@code h} away from zero, over {@code d} truncated: a half is
   * rounded away from zero on both sides, and an odd {@code d} has none. One
   * {@link ConstDivide} computes it, exact below {@link ConstDivide#EXACT_DIVIDEND_BOUND}, so the
   * interval is guarded to the magnitudes that keep the moved product under that. The guard is
   * not Spark's error, so in the {@code try_} forms too it declines the batch, and the row engine
   * answers it. A fraction that would leave less than a day of intervals to the kernel declines:
   * a query's intervals would seldom fit. {@code dt_quotient.smt2} proves the form.
   *
   * <p>On the two-lane host the guard's mask runs in Java, as a {@code BIGINT} dividend's does,
   * and the form declines there with that reason.
   */
  private static Optional<VarkaVectorIR> halfUpGuarded(
      Expression interval,
      BigInteger num,
      BigInteger den,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    BigInteger g = num.gcd(den);
    BigInteger d = den.divide(g);
    BigInteger n = num.divide(g).abs();
    long most = halfUpLimit(n, d);
    if (most < DateTimeConstants.MICROS_PER_DAY) {
      return sink.decline("day-time interval scaled by " + num.divide(g) + "/" + d
          + ": the division is exact for intervals of less than a day alone", whole);
    }
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BIGINT_DIVIDE_REASON, whole);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        dayTimeOperand(interval, "the scaled interval", inputs, literals, sink);
    if (x.isEmpty()) {
      return rolledBack(x, literals, mark, sink, longMark);
    }
    long divisor = d.longValue();
    VarkaVectorIR guarded = new GuardedRange(x.get(), -most, most, Overflow.FAIL);
    VarkaVectorIR scaled = n.equals(BigInteger.ONE) ? guarded
        : longOp(IntOp.MUL, guarded, sink.longSlot(n.longValue()));
    // h where the interval is not negative and -h where it is.
    VarkaVectorIR sign = signOf(guarded, sink);
    VarkaVectorIR half = longOp(IntOp.SUB,
        new BitOp(BitOpKind.XOR, sign, sink.longSlot(divisor >> 1)), sign);
    return Optional.of(new ConstDivide(longOp(IntOp.ADD, scaled, half),
        num.signum() < 0 ? -divisor : divisor, ConstDivide.EXACT_DIVIDEND_BOUND));
  }

  /**
   * The greatest magnitude {@link #halfUpGuarded} admits for the positive {@code n / d} in lowest
   * terms, under one where the form has none. Public for the proof renderer and the end-to-end
   * suite, which state the compiler's own bound.
   */
  public static long halfUpLimit(BigInteger n, BigInteger d) {
    BigInteger bound = BigInteger.valueOf(ConstDivide.EXACT_DIVIDEND_BOUND - 1);
    return d.compareTo(bound) > 0 ? 0 : bound.subtract(d.shiftRight(1)).divide(n).longValue();
  }

  /**
   * {@code dt / i} for an integral {@code i} that is no literal, Guava's
   * {@code LongMath.divide(x, i, HALF_UP)}: the truncated quotient {@code q}, one further from
   * zero where the remainder {@code r = x - q * i} is at least half of {@code i} in magnitude. As
   * in Guava that is {@code |r| - (|i| - |r|) >= 0} in wrapping arithmetic, which holds at
   * {@code i = Long.MIN_VALUE} too, and never at {@code r = 0} ({@code dt_quotient.smt2}).
   *
   * <p>Spark raises on a zero divisor and on {@code Long.MIN_VALUE / -1} in every mode, and
   * {@code FAIL} declines a batch with either. {@code try_divide} is null there: {@code NULL}
   * nulls the zero divisor's lane, and a batch with a live {@code Long.MIN_VALUE} declines. The
   * two-lane host and an emit level without the long conversions decline it as they do a
   * {@code BIGINT} by a column.
   */
  private static Optional<VarkaVectorIR> dayTimeByColumn(
      DivideDTInterval m,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BIGINT_COLUMN_DIVIDE_REASON, m);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Overflow own = ownError(m);
    Optional<VarkaVectorIR> built =
        dayTimeOperand(m.interval(), "the divided interval", inputs, literals, sink)
            .flatMap(x -> integralOperand(m.num(), inputs, literals, sink)
                .map(y -> halfUpQuotient(own == Overflow.FAIL ? x
                        : new GuardedRange(x, Long.MIN_VALUE + 1, Long.MAX_VALUE, Overflow.FAIL),
                    VarkaIntervalCastCompiler.widen(y), own, sink)));
    return rolledBack(built, literals, mark, sink, longMark);
  }

  /**
   * {@code dt / c} for a decimal {@code c} of scale {@code s} that is no literal and whose
   * unscaled value {@code u} a long holds: {@link #halfUpQuotient} of {@code dt * 10^s} by
   * {@code u}. Spark cuts the quotient {@code DOWN} at 39 fractional digits before it rounds
   * {@code HALF_UP}; a half has one digit, so the cut never crosses it and the answer is the exact
   * quotient's.
   *
   * <p>The interval is guarded to the magnitudes whose product a long holds. The guard is not
   * Spark's error, so in the {@code try_} form too it declines the batch, and the row engine
   * answers it. Inside it no quotient leaves the long, since {@code |u| >= 1}, so a zero divisor
   * is the one error a kernel meets: {@code FAIL} declines its batch and {@code try_divide} nulls
   * its lane. A scale of 9 or more would leave less than a day of intervals to the kernel and
   * declines, as {@link #halfUpGuarded}'s fractions do.
   */
  private static Optional<VarkaVectorIR> dayTimeByDecimalColumn(
      DivideDTInterval m,
      DecimalType type,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (type.scale() > MOST_DIVISOR_SCALE) {
      return sink.decline("day-time interval divisor of type " + type.simpleString()
          + ": the division is exact for intervals of less than a day alone", m);
    }
    if (m.interval() instanceof Literal l && l.value() instanceof Long x && type.scale() >= 0) {
      long most = decimalDivisorLimit(type.scale());
      if (x < -most || x > most) {
        return sink.decline("a day-time interval literal divided by a " + type.simpleString()
            + ": times ten to the scale it is no long", m);
      }
    }
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BIGINT_COLUMN_DIVIDE_REASON, m);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> built =
        dayTimeOperand(m.interval(), "the divided interval", inputs, literals, sink)
            .flatMap(x -> decimalOperand(m.num(), inputs, literals, sink)
                .map(y -> {
                  long most = decimalDivisorLimit(type.scale());
                  VarkaVectorIR guarded = new GuardedRange(x, -most, most, Overflow.FAIL);
                  VarkaVectorIR scaled = type.scale() == 0 ? guarded
                      : longOp(IntOp.MUL, guarded, sink.longSlot(powerOfTen(type.scale())));
                  return halfUpQuotient(scaled, y, ownError(m), sink);
                }));
    return rolledBack(built, literals, mark, sink, longMark);
  }

  /**
   * The greatest magnitude of an interval that {@link #dayTimeByDecimalColumn} admits for a
   * divisor of the scale. Public for the proof renderer and the end-to-end
   * suite, which state the compiler's own bound.
   */
  public static long decimalDivisorLimit(int scale) {
    return Long.MAX_VALUE / powerOfTen(scale);
  }

  private static long powerOfTen(int exponent) {
    return BigInteger.TEN.pow(exponent).longValueExact();
  }

  /**
   * The unscaled long of a decimal operand. The call is entered and left as a decimal cast's
   * operand is, so that no choice's condition outlives it.
   */
  private static Optional<VarkaVectorIR> decimalOperand(Expression e, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    sink.enterDecimal();
    try {
      return VarkaDecimalCompiler.value(e, inputs, literals, sink)
          .map(VarkaDecimalCompiler.Scaled::unscaled);
    } finally {
      sink.exitDecimal();
    }
  }

  /** An integral operand on its type's lane, an int one through the int leaf. */
  private static Optional<VarkaVectorIR> integralOperand(Expression e, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    return DataTypes.IntegerType.equals(e.dataType())
        ? VarkaNodeCompiler.intOperand(e, inputs, literals, sink)
        : VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
  }

  /** {@code HALF_UP(x / y)} at the long lane, as {@link #dayTimeByColumn} says. */
  private static VarkaVectorIR halfUpQuotient(
      VarkaVectorIR x, VarkaVectorIR y, Overflow zero, DeclineSink sink) {
    VarkaVectorIR q = new IntDivide(DivKind.QUOT, zero, x, y);
    VarkaVectorIR r = magnitude(longOp(IntOp.SUB, x, longOp(IntOp.MUL, q, y)), sink);
    VarkaVectorIR m = magnitude(y, sink);
    VarkaVectorIR half = sink.intervalFault() == IntervalFault.HALF_BY_WRAPPING_SUM
        ? new BitOp(BitOpKind.SHR, longOp(IntOp.ADD, m, sink.longSlot(1L)), sink.longSlot(1L))
        : longOp(IntOp.SUB, m, r);
    VarkaVectorIR past = longOp(IntOp.SUB, r, half);
    // All ones where past is not negative; and 1 or -1, the quotient's sign.
    VarkaVectorIR up = signOf(new BitOp(BitOpKind.XOR, past, sink.longSlot(-1L)), sink);
    VarkaVectorIR one = new BitOp(BitOpKind.OR,
        signOf(new BitOp(BitOpKind.XOR, x, y), sink), sink.longSlot(1L));
    return longOp(IntOp.ADD, q, new BitOp(BitOpKind.AND, up, one));
  }

  /** -1 where the long {@code x} is negative and 0 elsewhere. */
  private static VarkaVectorIR signOf(VarkaVectorIR x, DeclineSink sink) {
    return new BitOp(BitOpKind.SHR, x, sink.longSlot(Long.SIZE - 1));
  }

  /** {@code Math.abs(x)} of a long, {@code Long.MIN_VALUE} its own. */
  private static VarkaVectorIR magnitude(VarkaVectorIR x, DeclineSink sink) {
    VarkaVectorIR sign = signOf(x, sink);
    return longOp(IntOp.SUB, new BitOp(BitOpKind.XOR, x, sign), sign);
  }

  private static VarkaVectorIR longOp(IntOp op, VarkaVectorIR x, VarkaVectorIR y) {
    return new IntArith(op, Overflow.WRAP, x, y);
  }

  /**
   * {@code dt div dt2}: Java's {@code /} of the two microsecond counts, a {@code BIGINT}, a zero
   * divisor raising under ANSI and null otherwise, and {@code Long.MIN_VALUE div -1} wrapping in
   * every mode, since Spark checks that pair for {@code BIGINT} operands alone. By a non-zero
   * literal it is the {@code BIGINT} division's form for that constant, and otherwise its
   * {@link IntDivide}, whose {@code FAIL} mode also declines a batch with that pair, so that the
   * row engine answers it.
   */
  private static Optional<VarkaVectorIR> dayTimeQuotient(
      IntegralDivide d,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Long divisor = VarkaNodeCompiler.foldedLong(d.right()).orElse(null);
    if (divisor != null && divisor == 0) {
      return sink.decline("an integral division by a literal zero", d);
    }
    if (divisor == null && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BIGINT_COLUMN_DIVIDE_REASON, d);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        dayTimeOperand(d.left(), "the divided interval", inputs, literals, sink);
    Optional<VarkaVectorIR> built = divisor != null
        ? x.flatMap(a -> VarkaNodeCompiler.dividendUnderBound(a, divisor, d, literals, sink))
            .map(a -> VarkaNodeCompiler.longConstQuotient(a, divisor, false, literals, sink))
        : x.flatMap(a ->
            dayTimeOperand(d.right(), "the dividing interval", inputs, literals, sink)
                .map(b -> new IntDivide(DivKind.QUOT,
                    VarkaNodeCompiler.zeroDivisorMode(d.failOnError()), a, b)));
    return rolledBack(built, literals, mark, sink, longMark);
  }

  /**
   * {@code ym div ym2}: Java's {@code /} of the two month counts, widened to the {@code BIGINT}
   * result, a zero divisor raising under ANSI and null otherwise. {@code Int.MinValue div -1}
   * wraps at the int before it is widened, where {@code BIGINT} operands give 2^31: the int lane's
   * quotient saturates one below it, so that pair adds one, wrapping.
   */
  private static Optional<VarkaVectorIR> monthsQuotient(
      IntegralDivide d,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Integer divisor = d.right() instanceof Literal l && l.value() instanceof Integer v ? v : null;
    if (divisor != null && divisor == 0) {
      return sink.decline("an integral division by a literal zero", d);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x =
        intervalOperand(d.left(), "the divided interval", inputs, literals, sink);
    Optional<VarkaVectorIR> built = divisor != null
        ? x.map(a -> divisor == -1 ? new WidenLane(new IntNeg(Overflow.WRAP, a))
            : VarkaNodeCompiler.constQuotient(a, divisor, literals))
        : x.flatMap(a ->
            intervalOperand(d.right(), "the dividing interval", inputs, literals, sink)
                .map(b -> {
                  VarkaVectorIR q = new IntDivide(DivKind.QUOT,
                      VarkaNodeCompiler.zeroDivisorMode(d.failOnError()), a, b);
                  Cond wraps = new And(
                      new Compare(CompareOp.EQ, a,
                          VarkaNodeCompiler.intSlot(Integer.MIN_VALUE, literals)),
                      new Compare(CompareOp.EQ, b, VarkaNodeCompiler.intSlot(-1, literals)));
                  return new WidenLane(new IntArith(IntOp.ADD, Overflow.WRAP, q,
                      new CondValue(wraps, LaneType.INT)));
                }));
    return rolledBack(built, literals, mark, sink, longMark);
  }

  /**
   * {@code num / den}, {@code den} positive, in lowest terms as {@code {n, d}} when {@link
   * #dayTimeByRatio} lowers it - {@code d} is 1 or divides a day, and both fit a long - or
   * {@code null}. Public for the proof renderer, which states the compiler's own fractions.
   */
  public static long[] dayTimeFraction(BigInteger num, BigInteger den) {
    BigInteger g = num.gcd(den);
    BigInteger n = num.divide(g);
    BigInteger d = den.divide(g);
    if (n.bitLength() >= Long.SIZE || d.bitLength() >= Long.SIZE
        || (d.longValue() != 1 && !VarkaNodeCompiler.dividesDay(d.longValue()))) {
      return null;
    }
    return new long[] {n.longValue(), d.longValue()};
  }

  /**
   * The cast of a {@code DECIMAL(p, s)} to an interval, {@code HALF_UP(v * a / b)} of the unscaled
   * {@code v} ({@code VarkaDecimalCastCompiler.toInterval}): {@code a / b} the unit over
   * {@code 10^s} less the zeros they share, so {@code b} is a power of ten; {@code [least,
   * greatest]} the values of the type whose interval fits the int, for months, or the long; and
   * {@code guarded} whether some value of the type is outside. Public for the proof renderer.
   */
  public record UnitRatio(long a, long b, long least, long greatest, boolean guarded) {

    public static UnitRatio of(long unit, boolean months, int precision, int scale) {
      long a = unit;
      int k = scale;
      while (k > 0 && a % 10 == 0) {
        a /= 10;
        k--;
      }
      long b = Decimal.POW_10()[k];
      long digits = Decimal.POW_10()[precision] - 1;
      BigInteger last = BigInteger.valueOf(months ? Integer.MAX_VALUE : Long.MAX_VALUE);
      long greatest = lastWithin(last, a, b).min(BigInteger.valueOf(digits)).longValue();
      long least = -lastWithin(last.add(BigInteger.ONE), a, b)
          .min(BigInteger.valueOf(digits)).longValue();
      return new UnitRatio(a, b, least, greatest, greatest < digits);
    }

    /** The greatest {@code v} with {@code HALF_UP(v * a / b) <= last}: 2va < b(2 last + 1). */
    private static BigInteger lastWithin(BigInteger last, long a, long b) {
      return last.shiftLeft(1).add(BigInteger.ONE).multiply(BigInteger.valueOf(b))
          .subtract(BigInteger.ONE).divide(BigInteger.valueOf(a).shiftLeft(1));
    }

    /** Whether every admitted product, moved by half of {@code b}, is below 2^52. */
    public boolean oneDivision() {
      return BigInteger.valueOf(least).negate().multiply(BigInteger.valueOf(a))
          .add(BigInteger.valueOf(b >> 1))
          .compareTo(BigInteger.valueOf(ConstDivide.EXACT_DIVIDEND_BOUND)) < 0;
    }

    /** Whether a form computes the cast. */
    public boolean fuses() {
      return b == 1 || oneDivision() || VarkaNodeCompiler.dividesDay(b);
    }
  }

  /**
   * A decimal literal's value as {@code {u, 10^s}}, its unscaled value over a power of ten, or
   * {@code null} after declining one past the long's arithmetic: after its trailing zeros are
   * dropped, an unscaled value past the long or a scale past 18.
   */
  private static BigInteger[] decimalFraction(BigDecimal literal, Expression whole,
      DeclineSink sink) {
    // Trailing zeros first, so that 2.000 and a scale past 18 of a short value still fit.
    BigDecimal c = literal.stripTrailingZeros();
    if (c.scale() < 0) {
      c = c.setScale(0);
    }
    BigInteger u = c.unscaledValue();
    if (u.bitLength() >= Long.SIZE || c.scale() > 18) {
      sink.decline("day-time interval scaled by a decimal literal " + c.toPlainString()
          + " whose unscaled value or scale is past the long", whole);
      return null;
    }
    return new BigInteger[] {u, BigInteger.TEN.pow(c.scale())};
  }

  /**
   * The longs {@code x} for which {@code Math.multiplyExact(x, k)} does not raise, as
   * {@code [lo, hi]}: {@code [ceil(MIN / k), floor(MAX / k)]} for {@code k > 0} and
   * {@code [ceil(MAX / k), floor(MIN / k)]} for {@code k < 0}, computed exactly and clamped to
   * the long. The bounds are not symmetric: at {@code k = 2} the least admitted value is
   * {@code MIN / 2}, whose product is {@code MIN}, one past {@code -(MAX / 2)}.
   * {@code dt_arith.smt2} proves them per factor in use. {@code k} must not be zero.
   */
  public static long[] dayTimeProductBounds(long k) {
    return productBounds(k, Long.MIN_VALUE, Long.MAX_VALUE);
  }

  /**
   * {@link #dayTimeProductBounds} for the month count: the ints {@code x} whose true product by
   * {@code k} is an int, which is where {@code ym * k} does not raise, as {@code [lo, hi]}
   * clamped to the int.
   */
  public static long[] yearMonthProductBounds(long k) {
    return productBounds(k, Integer.MIN_VALUE, Integer.MAX_VALUE);
  }

  private static long[] productBounds(long k, long least, long greatest) {
    if (k == 0) {
      throw VarkaErrors.illegalArgument("a zero factor never overflows");
    }
    BigInteger min = BigInteger.valueOf(least);
    BigInteger max = BigInteger.valueOf(greatest);
    BigInteger f = BigInteger.valueOf(k);
    BigInteger low = k > 0 ? min : max;
    BigInteger high = k > 0 ? max : min;
    BigInteger lo = ceilDiv(low, f);
    BigInteger hi = floorDiv(high, f);
    return new long[] {lo.max(min).longValueExact(), hi.min(max).longValueExact()};
  }

  private static BigInteger floorDiv(BigInteger a, BigInteger b) {
    BigInteger[] qr = a.divideAndRemainder(b);
    return qr[1].signum() != 0 && qr[1].signum() != b.signum()
        ? qr[0].subtract(BigInteger.ONE) : qr[0];
  }

  private static BigInteger ceilDiv(BigInteger a, BigInteger b) {
    return floorDiv(a.negate(), b).negate();
  }

  /**
   * Java's {@code micros / MICROS_PER_DAY}, exact over every long; under the compile's fault
   * {@link IntervalFault#DAY_BY_MAGNITUDE}, the fault's form.
   */
  private static VarkaVectorIR days(VarkaVectorIR micros, DeclineSink sink) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    if (sink.intervalFault() == IntervalFault.DAY_BY_MAGNITUDE) {
      VarkaVectorIR sign = new BitOp(BitOpKind.SHR, micros, sink.longSlot(63));
      VarkaVectorIR magnitude = new IntArith(IntOp.SUB, Overflow.WRAP,
          new BitOp(BitOpKind.XOR, micros, sign), sign);
      VarkaVectorIR q = VarkaNodeCompiler.floorDivLong(magnitude, day, sink);
      return new IntArith(IntOp.SUB, Overflow.WRAP, new BitOp(BitOpKind.XOR, q, sign), sign);
    }
    return VarkaNodeCompiler.truncDivLong(micros, day, sink);
  }

  /** Whether {@code c} casts to a year-month interval whose end field is {@code endField}. */
  private static boolean endsIn(Cast c, byte endField) {
    return c.dataType() instanceof YearMonthIntervalType ym && ym.endField() == endField;
  }

  /**
   * {@code built}, after dropping the literals a failed lowering appended past {@code mark} and
   * the long lane's slots past {@code longMark}: a declining arm leaves both tables as it found
   * them, an operand's long literal and its node's own slot beside it.
   */
  private static Optional<VarkaVectorIR> rolledBack(
      Optional<VarkaVectorIR> built, VarkaSlotTable literals, int mark, DeclineSink sink,
      int longMark) {
    if (built.isEmpty()) {
      literals.truncate(mark);
      sink.truncateLong(longMark);
    }
    return built;
  }

  /**
   * {@code built}, after dropping the literals a failed lowering appended past {@code mark}: a
   * declining arm leaves the table as it found it.
   */
  private static Optional<VarkaVectorIR> rolledBack(
      Optional<VarkaVectorIR> built, VarkaSlotTable literals, int mark) {
    if (built.isEmpty()) {
      literals.truncate(mark);
    }
    return built;
  }
}
