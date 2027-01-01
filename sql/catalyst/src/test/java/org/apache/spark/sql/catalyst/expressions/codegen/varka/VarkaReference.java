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

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.IntBinaryOperator;
import java.util.function.LongBinaryOperator;

import org.apache.spark.sql.catalyst.expressions.XXH64;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.LastDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Quarter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDateDynamic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.WeekOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolCompare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolNullSafeEq;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondIf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DateDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeek;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeekIso;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.GuardedDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.ThursdayOf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.WeekDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.CanonicalBits;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.HashStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.optimizer.NormalizeFloatingNumbers$;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.catalyst.util.DateTimeUtils$;
import org.apache.spark.sql.catalyst.util.MathUtils;
import org.apache.spark.sql.catalyst.util.SQLOrderingUtil;
import org.apache.spark.unsafe.hash.Murmur3_x86_32;

/**
 * The reference evaluator (VARKA-11): an independent implementation of the IR's semantics -
 * three-valued conditions, blend, null-skipping greatest/least, floorMod - that the emitted loops
 * are checked against row for row. Every calendar oracle is the definition ({@code java.time},
 * {@code DateTimeUtils}) rather than {@code VarkaChrono}, the model the lowerings were derived
 * from, so the emitted bytes are held to the definition and not to themselves.
 * {@code VarkaSparkOracle} in turn holds this class to Spark's own interpreted {@code eval}.
 *
 * <p>A row is a column's values and its null flags: {@code row[c]} is column {@code c}'s value
 * where {@code isNull[c]} is false, and is not read where it is true. An empty answer is a null.
 *
 * <p>Each entry point is one exhaustive {@code switch} over the sealed IR with no {@code default},
 * so a node added to the IR does not compile until it is placed here: answered, or refused with
 * the reason it has no meaning on that lane (VARKA-310). Operands are evaluated left to right and
 * a null operand ends the evaluation, so an operand that would throw is never reached past a null
 * before it.
 *
 * <p>A floating lane's rows and literals are its values' raw bits: a {@code FLOAT}'s in the int
 * row, a {@code DOUBLE}'s in the long one (VARKA-341). Its comparisons, {@code <=>},
 * {@code greatest} and {@code least} order the values by Spark's own
 * {@code SQLOrderingUtil.compareFloats} and {@code compareDoubles} - NaN equal to NaN and above
 * every other value, {@code -0.0} equal to {@code 0.0} - and every other node moves the bits, so
 * a NaN's payload and a zero's sign reach the answer as they are and are compared bit for bit.
 */
public final class VarkaReference {

  private VarkaReference() {
  }

  /** The largest unscaled value of a {@code DECIMAL(18, s)}, which a decimal output may hold. */
  static final long MAX_DECIMAL_UNSCALED =
      org.apache.spark.sql.types.Decimal.POW_10()[
          org.apache.spark.sql.types.Decimal.MAX_LONG_DIGITS()] - 1L;

  /** Kleene's three truth values; only {@link #TRUE} selects a THEN branch. */
  public enum Truth {
    TRUE, FALSE, UNKNOWN;

    public boolean isTrue() {
      return this == TRUE;
    }

    static Truth of(boolean b) {
      return b ? TRUE : FALSE;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The int lane.
  // ---------------------------------------------------------------------------------------------

  /** The value of an int-lane {@code node} on a row, empty for a null. */
  public static OptionalInt value(VarkaVectorIR node, int[] row, boolean[] isNull, int[] lits) {
    return switch (node) {
      case ColumnRef c -> isNull[c.ordinal()] ? OptionalInt.empty()
          : OptionalInt.of(row[c.ordinal()]);
      case DecimalColumn c ->
          throw new IllegalArgumentException("a decimal column is on the long lane: " + c);
      case VarkaLeafNodes.DecimalWord c ->
          throw new IllegalArgumentException("a decimal word is on the long lane: " + c);
      case VarkaLeafNodes.DecimalPair c ->
          throw new IllegalArgumentException("a decimal pair is no operand: " + c);
      case LiteralSlot l -> OptionalInt.of(lits[l.index()]);
      case VarkaLeafNodes.WordConst w ->
          throw new IllegalArgumentException("a word constant is on the long lane: " + w);
      case VarkaDecimalNodes.WideMul m ->
          throw new IllegalArgumentException("a wide product is on the long lane: " + m);
      case ScaleDown d ->
          throw new IllegalArgumentException("a scale-down is on the long lane: " + d);
      case VarkaDecimalNodes.PairMul m ->
          throw new IllegalArgumentException("a pair product is on the long lane: " + m);
      case AddDays(var days, var offset, _) ->
          both(days, offset, row, isNull, lits, (d, o) -> d + o);
      case SubDays(var days, var offset, _) ->
          both(days, offset, row, isNull, lits, (d, o) -> d - o);
      // VARKA-93's range check is a status report, not a value change: the reference has no
      // notion of a declined batch, and a lane the guard would report is one the kernel does not
      // answer at all, so the differential never compares against it. The value passes through.
      case GuardedDay g -> value(g.days(), row, isNull, lits);
      // A failing range guard changes no value; a lane outside it declines the batch, which the
      // suites assert on the status rather than on a value this evaluator could spell. A nulling
      // one is Spark's TRY: a value outside its bounds is a null.
      case GuardedRange g -> {
        var c = value(g.child(), row, isNull, lits);
        yield c.isPresent() && nulls(g, c.getAsInt()) ? OptionalInt.empty() : c;
      }
      // A conversion reads rows of the other lane: a narrowing to the int lane alone is a
      // long-lane shape, answered by `longValue`, and any tree that holds one by `mixedValue`.
      case NarrowLane n when !n.target().isNarrow() -> throw new IllegalArgumentException(
          "a narrowing is evaluated through longValue or mixedValue: " + n);
      // A narrow-typed value computed on the int lane and narrowed once at its store
      // (VARKA-329): the reference narrows it the way the store does, a truncation to the
      // output lane, so a wrapped answer still has to agree row by row.
      case NarrowLane n -> map(n.child(), row, isNull, lits, v -> narrow(n.target(), v));
      case WidenDecimal n ->
          throw new IllegalArgumentException("a decimal output is on the long lane: " + n);
      case VarkaDecimalNodes.InterleaveDecimal n ->
          throw new IllegalArgumentException("a decimal pair output is on the long lane: " + n);
      // Widening a narrow child into the int lane changes no value: the column's stored byte or
      // short sign-extends to the drawn int, which is the row this evaluator reads (VARKA-329).
      // A widening into the long lane is still the mixed evaluator's.
      // So does one into the short lane, `CAST(y AS SMALLINT)` (VARKA-332).
      case WidenLane n when n.target() != LaneType.LONG -> value(n.child(), row, isNull, lits);
      case WidenLane n -> throw new IllegalArgumentException(
          "a widening is evaluated through mixedValue: " + n);
      // A conversion between the two 32-bit lanes keeps the row at its width: an int's float bits,
      // as a narrow column widened and converted beside a float column stores them.
      case ConvertLane n when n.target().bits() == Integer.SIZE
          && n.child().laneType().bits() == Integer.SIZE ->
          map(n.child(), row, isNull, lits,
              v -> (int) convert(n.child().laneType(), n.target(), v));
      case ConvertLane n -> throw new IllegalArgumentException(
          "a conversion is evaluated through mixedValue: " + n);
      // A float's bits are its int row, so the view at the other 32-bit lane is the row itself.
      case ReinterpretLane n when n.target().bits() == Integer.SIZE ->
          value(n.child(), row, isNull, lits);
      case ToLocal n -> throw new IllegalArgumentException("ToLocal is on the long lane: " + n);
      case ToInstant n -> throw new IllegalArgumentException(
          "ToInstant is on the long lane: " + n);
      case ToInstantKept n -> throw new IllegalArgumentException(
          "ToInstantKept is on the long lane: " + n);
      case ReinterpretLane n -> throw new IllegalArgumentException(
          "a 64-bit view is evaluated through longValue: " + n);
      case DateDiff(var end, var start, _) -> both(end, start, row, isNull, lits, (e, s) -> e - s);
      case DayOfWeek n -> map(n.days(), row, isNull, lits, v -> (Math.floorMod(v, 7) + 4) % 7 + 1);
      case WeekDay n -> map(n.days(), row, isNull, lits, v -> (Math.floorMod(v, 7) + 3) % 7);
      // The definition: Spark's own weekday plus one, not the emitter's offset arithmetic.
      case DayOfWeekIso n -> map(n.days(), row, isNull, lits, v -> DateTimeUtils.getWeekDay(v) + 1);
      // For a weekday, k = dayOfWeek - 1 in [-1, 5], Spark's own getNextDateForDayOfWeek, which
      // computes in long and raises past the DATE range; the kernel computes in int32, so it
      // agrees only on the days the compiler admits. Spark has no answer for another k, which
      // only a generated tree holds: that one is the lanes' own wrapping formula.
      case NextDay(var days, var offset, _) -> both(days, offset, row, isNull, lits,
          (d, k) -> k >= -1 && k <= 5 ? DateTimeUtils.getNextDateForDayOfWeek(d, k + 1)
              : d + 1 + Math.floorMod(k - d, 7));
      // The Thursday of the day's ISO (Monday-based) week, by java.time's own adjuster - not
      // d + 3 - weekday0, which is what the emitter computes.
      case ThursdayOf n -> map(n.days(), row, isNull, lits, v -> (int) LocalDate.ofEpochDay(v)
          .with(java.time.DayOfWeek.THURSDAY).toEpochDay());
      case Chrono n -> chrono(n, row, isNull, lits);
      // The oracle is DateTimeUtils.dateAddMonths - the definition AddMonthsBase's nullSafeEval
      // calls - not VarkaChrono.daysFromCivil, which is the model this node's own arithmetic was
      // derived from and checked against; using it here would test the lowering against itself.
      case AddMonths(var days, var months, _) ->
          both(days, months, row, isNull, lits, DateTimeUtils::dateAddMonths);
      case MakeDate m -> makeDate(m, row, isNull, lits);
      case IntArith n when n.laneType() == LaneType.FLOAT -> floatArith(n, row, isNull, lits);
      case IntArith n -> intArith(n, row, isNull, lits);
      case IntDivide n -> intDivide(n, row, isNull, lits);
      case ClockField n ->
          throw new IllegalArgumentException("a field of the clock is on the long lane: " + n);
      case PairRemainder n ->
          throw new IllegalArgumentException("a pair remainder is on the long lane: " + n);
      // Java's float negation and Math.abs, which flip and clear the sign bit, NaN included.
      case IntNeg n when n.laneType() == LaneType.FLOAT -> map(n.child(), row, isNull, lits,
          v -> Float.floatToRawIntBits(n.abs() ? Math.abs(Float.intBitsToFloat(v))
              : -Float.intBitsToFloat(v)));
      case MathUnary n -> map(n.child(), row, isNull, lits,
          v -> Float.floatToRawIntBits(mathFloat(n.fn(), Float.intBitsToFloat(v))));
      case Fma n -> floatFma(n, row, isNull, lits);
      case MathBinary n -> throw VarkaErrors.illegalArgument(
          n.fn() + " takes DOUBLE operands only, which are no int-lane value");
      case MathFinish n -> throw VarkaErrors.illegalArgument(
          "a finish of " + n.fn() + " takes DOUBLE operands only, which are no int-lane value");
      case RoundToIntegral n -> throw VarkaErrors.illegalArgument(
          "a rounding takes a double child, which is no int-lane value: " + n);
      case TableLookup n -> throw VarkaErrors.illegalArgument(
          "a table lookup answers a double, which is no int-lane value: " + n);
      case FloatRemainder n -> throw VarkaErrors.illegalArgument(
          "a floating remainder answers a double, which is no int-lane value: " + n);
      case RoundToScale n -> throw VarkaErrors.illegalArgument(
          "a rounding to a scale answers a double, which is no int-lane value: " + n);
      // Spark's own normaliser, NormalizeNaNAndZero's, so the reference is not the lowering.
      case CanonicalFloat n -> map(n.child(), row, isNull, lits,
          v -> Float.floatToRawIntBits((Float) NormalizeFloatingNumbers$.MODULE$
              .FLOAT_NORMALIZER().apply(Float.intBitsToFloat(v))));
      case IntNeg n -> {
        var c = value(n.child(), row, isNull, lits);
        if (c.isEmpty()) {
          yield c;
        }
        // The exact negation or magnitude in a long: the lane's most negative value negates one
        // past its maximum, which WRAP reduces back to itself and FAIL reports (VARKA-330).
        long exact = n.abs() ? Math.abs((long) c.getAsInt()) : -(long) c.getAsInt();
        LaneType lane = n.laneType();
        yield switch (n.mode()) {
          case WRAP -> OptionalInt.of((int) reduce(lane, exact));
          case FAIL, NULL -> exact < laneMin(lane) || exact > laneMax(lane)
              ? OptionalInt.empty() : OptionalInt.of((int) exact);
        };
      }
      // Java's own `/`, which is the definition the node claims to compute: the oracle divides
      // rather than reproducing the emitter's conversion, so the two agree only if the lowering
      // is right. The divisor is declared at the wider lane and narrowed here, which the node's
      // own constructor makes safe: an int-lane division whose divisor does not fit in an int is
      // refused where it is built.
      case ConstDivide n -> map(n.child(), row, isNull, lits, v -> v / (int) n.divisor());
      // The definition, a true division: the kernel's single multiply must agree with it over
      // the bound, and a dividend outside the bound is one the suites never hand the kernel.
      case BoundedDivide n -> map(n.child(), row, isNull, lits, v -> v / n.divisor());
      // Java's own operators, which are what Spark's bitwise and shift expressions evaluate:
      // the shifts mask their count to five bits here, as `x << n` does.
      case BitOp n -> both(n.left(), n.right(), row, isNull, lits, (a, b) -> switch (n.op()) {
        case AND -> a & b;
        case OR -> a | b;
        case XOR -> a ^ b;
        case SHL -> a << b;
        case SHR -> a >> b;
        case USHR -> a >>> b;
      });
      // BitwiseCount's definition: the popcount of the value widened to a long.
      case BitCount n -> map(n.child(), row, isNull, lits, v -> Long.bitCount((long) v));
      // Spark's own hash steps and floatToIntBits, so the reference is not the lowering.
      case CanonicalBits n -> map(n.child(), row, isNull, lits,
          v -> Float.floatToIntBits(Float.intBitsToFloat(v)));
      case HashStep n -> murmur3(n, row, isNull, lits);
      // At the FLOAT lane by Spark's ordering, the first of two equal operands kept: the bits of
      // `greatest(-0.0, 0.0)` are -0.0's, and of two NaNs the first's.
      case Greatest(var left, var right, _) when node.laneType() == LaneType.FLOAT ->
          pick(value(left, row, isNull, lits), value(right, row, isNull, lits),
              (a, b) -> compareFloatBits(b, a) > 0 ? b : a);
      case Least(var left, var right, _) when node.laneType() == LaneType.FLOAT ->
          pick(value(left, row, isNull, lits), value(right, row, isNull, lits),
              (a, b) -> compareFloatBits(b, a) < 0 ? b : a);
      case Greatest(var left, var right, _) ->
          pick(value(left, row, isNull, lits), value(right, row, isNull, lits), Math::max);
      case Least(var left, var right, _) ->
          pick(value(left, row, isNull, lits), value(right, row, isNull, lits), Math::min);
      case IfElse(var c, var thenNode, var elseNode, _) -> cond(c, row, isNull, lits).isTrue()
          ? value(thenNode, row, isNull, lits) : value(elseNode, row, isNull, lits);
      // CAST(c AS INT): null where the condition is unknown, unlike IF(c, 1, 0).
      case CondValue n -> switch (cond(n.cond(), row, isNull, lits)) {
        case TRUE -> OptionalInt.of(1);
        case FALSE -> OptionalInt.of(0);
        case UNKNOWN -> OptionalInt.empty();
      };
      // SQL's NULL of the lane's type: null on every row.
      case VarkaLeafNodes.NullValue n -> OptionalInt.empty();
      // Two bitmaps, not a lane value: a test answers it by cond(), its data bit the known-true
      // and its validity bit the known.
      case BoolOutput n -> throw new IllegalArgumentException(
          "boolean output " + n + " evaluated as a value; answer its condition");
      case Cond c -> throw new IllegalArgumentException("condition " + c + " evaluated as a value");
    };
  }

  /**
   * The calendar nodes. The oracle is java.time, which is what DateTimeUtils.getYear and its
   * siblings call - not VarkaChrono, so the emitted bytes are checked against the definition
   * rather than against the model they were derived from.
   */
  private static OptionalInt chrono(Chrono node, int[] row, boolean[] isNull, int[] lits) {
    return switch (node) {
      case Year n -> map(n.days(), row, isNull, lits, v -> LocalDate.ofEpochDay(v).getYear());
      case Month n ->
          map(n.days(), row, isNull, lits, v -> LocalDate.ofEpochDay(v).getMonthValue());
      case DayOfMonth n ->
          map(n.days(), row, isNull, lits, v -> LocalDate.ofEpochDay(v).getDayOfMonth());
      // IsoFields.QUARTER_OF_YEAR, which is what DateTimeUtils.getQuarter calls - not
      // (month + 2) / 3, which is what the emitter computes. An oracle that restates the
      // implementation is not an oracle.
      case Quarter n -> map(n.days(), row, isNull, lits,
          v -> LocalDate.ofEpochDay(v).get(IsoFields.QUARTER_OF_YEAR));
      case DayOfYear n ->
          map(n.days(), row, isNull, lits, v -> LocalDate.ofEpochDay(v).getDayOfYear());
      // The definition, not the linear-form-plus-leap-flag the lowering computes.
      case LastDay n -> map(n.days(), row, isNull, lits, DateTimeUtils::getLastDayOfMonth);
      // DateTimeUtils.truncDate, which is what Spark's TruncDate evaluates - through LocalDate,
      // not through either of the emitter's two forms.
      case TruncDate n -> {
        int level = switch (n.level()) {
          case YEAR -> DateTimeUtils$.MODULE$.TRUNC_TO_YEAR();
          case MONTH -> DateTimeUtils$.MODULE$.TRUNC_TO_MONTH();
          case QUARTER -> DateTimeUtils$.MODULE$.TRUNC_TO_QUARTER();
        };
        yield map(n.days(), row, isNull, lits, v -> DateTimeUtils.truncDate(v, level));
      }
      // The same definition over the level lane (VARKA-61). The leaf hands the kernel no code
      // outside the four date levels - anything else is a null lane - so a live lane with one is
      // not a shape the kernel is ever asked, and truncDate's throw on it is the right answer.
      case TruncDateDynamic(var days, var level, _) ->
          both(days, level, row, isNull, lits, DateTimeUtils::truncDate);
      // The definition (what DateTimeUtils.getWeekOfYear calls), over whatever the child is; it
      // agrees with the emitter's (doy - 1) / 7 + 1 exactly because the child is a Thursday,
      // which the analysis enforces.
      case WeekOfYear n -> map(n.days(), row, isNull, lits,
          v -> LocalDate.ofEpochDay(v).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
    };
  }

  /**
   * The definition: LocalDate.of, null where the calendar rejects the triple - never the length
   * rule the emitter computes. The year limit is the kernel's business, not the oracle's: a year
   * outside it is a declined batch, which the status assertion catches.
   */
  private static OptionalInt makeDate(MakeDate m, int[] row, boolean[] isNull, int[] lits) {
    var y = value(m.year(), row, isNull, lits);
    if (y.isEmpty()) {
      return y;
    }
    var mo = value(m.month(), row, isNull, lits);
    if (mo.isEmpty()) {
      return mo;
    }
    var d = value(m.day(), row, isNull, lits);
    if (d.isEmpty()) {
      return d;
    }
    try {
      return OptionalInt.of(
          (int) LocalDate.of(y.getAsInt(), mo.getAsInt(), d.getAsInt()).toEpochDay());
    } catch (DateTimeException e) {
      return OptionalInt.empty();
    }
  }

  /** The field {@code turn} names of {@code count}, as {@code java.time} reads it. */
  static int clockField(VarkaClockTurn turn, long count) {
    LocalTime t = turn.anyLong()
        ? LocalTime.MIDNIGHT.plus(Math.floorMod(count, DateTimeConstants.MICROS_PER_DAY),
            ChronoUnit.MICROS)
        : LocalTime.ofNanoOfDay(count);
    return switch (turn) {
      case HOUR -> t.getHour();
      case MINUTE, MINUTE_OF_TIME -> t.getMinute();
      case SECOND, SECOND_OF_TIME -> t.getSecond();
    };
  }

  /**
   * An {@link IntDivide} by Java's own {@code /} and {@code %} and Spark's
   * {@code MathUtils.pmod}, the definitions the row engine evaluates, not the double route the
   * emitter takes. A zero divisor is null in every mode: under {@code FAIL} the kernel declines
   * the batch instead, which the suites check apart, and {@code WRAP} is a non-zero literal's.
   */
  private static OptionalInt intDivide(IntDivide n, int[] row, boolean[] isNull, int[] lits) {
    var l = value(n.dividend(), row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = value(n.divisor(), row, isNull, lits);
    if (r.isEmpty() || r.getAsInt() == 0) {
      return OptionalInt.empty();
    }
    int a = l.getAsInt();
    int b = r.getAsInt();
    return OptionalInt.of(switch (n.kind()) {
      // D2I's saturation at the one quotient past the int range (DivKind).
      case QUOT -> a == Integer.MIN_VALUE && b == -1 ? Integer.MAX_VALUE : a / b;
      case REM -> a % b;
      case PMOD -> MathUtils.pmod(a, b);
    });
  }

  /** {@link #intDivide} at the long lane, where {@code Long.MIN_VALUE / -1} wraps as Java's. */
  private static OptionalLong longDivide(IntDivide n, long[] row, boolean[] isNull, long[] lits) {
    if (n.laneType() != LaneType.LONG) {
      throw VarkaErrors.illegalArgument("an int-lane division read at the long lane: " + n);
    }
    var l = longValue(n.dividend(), row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = longValue(n.divisor(), row, isNull, lits);
    if (r.isEmpty() || r.getAsLong() == 0) {
      return OptionalLong.empty();
    }
    long a = l.getAsLong();
    long b = r.getAsLong();
    return OptionalLong.of(switch (n.kind()) {
      case QUOT -> a / b;
      case REM -> a % b;
      case PMOD -> MathUtils.pmod(a, b);
    });
  }

  /**
   * VARKA-63. The oracle is Java's own arithmetic, not the emitter's sign test: Math.addExact and
   * friends define overflow, and catching their throw is what says a lane overflowed. WRAP is the
   * wrapping operator, which is what Spark's LEGACY mode and the JVM both do. FAIL declines the
   * batch rather than returning a value, so a row that overflows has no expected value at all; the
   * suite asserts the status, and reaching this arm with an overflowing row means the kernel did
   * not decline when it had to.
   *
   * <p>The arithmetic is done in a {@code long}, which holds the exact result of every operand
   * pair on every lane below the long one, and the result is then taken at the node's own lane
   * (VARKA-330): reduction mod 2^w under WRAP, the lane's range under FAIL and NULL. A narrow
   * operand pair cannot overflow an int, so this is Spark's own {@code ByteExactNumeric} rule -
   * the sum in an int, against the byte's range - restated where the lanes share one evaluator.
   */
  private static OptionalInt intArith(IntArith n, int[] row, boolean[] isNull, int[] lits) {
    var l = value(n.left(), row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = value(n.right(), row, isNull, lits);
    if (r.isEmpty()) {
      return r;
    }
    int a = l.getAsInt();
    int b = r.getAsInt();
    LaneType lane = n.laneType();
    long exact = switch (n.op()) {
      case ADD -> (long) a + b;
      case SUB -> (long) a - b;
      case MUL -> (long) a * b;
      case DIV -> throw new IllegalArgumentException("an integral lane has no division: " + n);
    };
    if (n.mode() == Overflow.WRAP) {
      return OptionalInt.of((int) reduce(lane, exact));
    }
    return exact < laneMin(lane) || exact > laneMax(lane) ? OptionalInt.empty()
        : OptionalInt.of((int) exact);
  }

  /**
   * Whether {@code g} nulls a lane holding {@code v}: a {@code NULL} guard, and outside. At a
   * floating lane {@code v} is the lane's bits and the bounds its values, compared by IEEE, so a
   * NaN is outside.
   */
  private static boolean nulls(GuardedRange g, long v) {
    return g.mode() == Overflow.NULL && outside(g, v);
  }

  /** Whether {@code v}, a row of {@code g}'s child's lane, is outside {@code g}'s bounds. */
  static boolean outside(GuardedRange g, long v) {
    return switch (g.laneType()) {
      case FLOAT -> {
        float f = Float.intBitsToFloat((int) v);
        yield !(f >= g.loValue() && f <= g.hiValue());
      }
      case DOUBLE -> {
        double d = Double.longBitsToDouble(v);
        yield !(d >= g.loValue() && d <= g.hiValue());
      }
      case BYTE, SHORT, INT, LONG -> v < g.lo() || v > g.hi();
    };
  }

  private static long laneMin(LaneType lane) {
    return switch (lane) {
      case BYTE -> Byte.MIN_VALUE;
      case SHORT -> Short.MIN_VALUE;
      case INT -> Integer.MIN_VALUE;
      case LONG -> throw new IllegalArgumentException("a long-lane arithmetic node");
      case FLOAT, DOUBLE -> throw new IllegalArgumentException(
          "integer arithmetic at a floating lane (" + lane + ")");
    };
  }

  private static long laneMax(LaneType lane) {
    return switch (lane) {
      case BYTE -> Byte.MAX_VALUE;
      case SHORT -> Short.MAX_VALUE;
      case INT -> Integer.MAX_VALUE;
      case LONG -> throw new IllegalArgumentException("a long-lane arithmetic node");
      case FLOAT, DOUBLE -> throw new IllegalArgumentException(
          "integer arithmetic at a floating lane (" + lane + ")");
    };
  }

  /** {@code exact} reduced mod 2^w of {@code lane}: the wrapping store a narrow lane makes. */
  private static long reduce(LaneType lane, long exact) {
    return switch (lane) {
      case BYTE -> (byte) exact;
      case SHORT -> (short) exact;
      case INT -> (int) exact;
      case LONG -> exact;
      case FLOAT, DOUBLE -> throw new IllegalArgumentException(
          "integer arithmetic at a floating lane (" + lane + ")");
    };
  }

  private static Truth constant(CondConst n) {
    return switch (n.value()) {
      case TRUE -> Truth.TRUE;
      case FALSE -> Truth.FALSE;
      case NULL -> Truth.UNKNOWN;
    };
  }

  /**
   * A comparison of two booleans, {@code false < true}, unknown where either side is: the
   * definition, by ordinal, and not the emitted word formulas.
   */
  private static Truth boolCompare(CompareOp op, Truth l, Truth r) {
    if (l == Truth.UNKNOWN || r == Truth.UNKNOWN) {
      return Truth.UNKNOWN;
    }
    return Truth.of(compare(op, l.isTrue() ? 1 : 0, r.isTrue() ? 1 : 0));
  }

  /** Kleene three-valued logic over the int lane. */
  public static Truth cond(Cond cond, int[] row, boolean[] isNull, int[] lits) {
    return switch (cond) {
      case Compare(var op, var left, var right, _) -> {
        var l = value(left, row, isNull, lits);
        if (l.isEmpty()) {
          yield Truth.UNKNOWN;
        }
        var r = value(right, row, isNull, lits);
        if (r.isEmpty()) {
          yield Truth.UNKNOWN;
        }
        yield Truth.of(left.laneType() != LaneType.FLOAT ? compare(op, l.getAsInt(), r.getAsInt())
            : op.isIeee() ? ieee(op, Float.intBitsToFloat(l.getAsInt()),
                Float.intBitsToFloat(r.getAsInt()))
            : ordered(op, compareFloatBits(l.getAsInt(), r.getAsInt())));
      }
      // Written from the meaning of `<=>`, not from the emitted formula: two nulls are equal, a
      // null and a value are not, two values are equal when they are. Never unknown.
      case NullSafeEqual(var left, var right, _) -> {
        var l = value(left, row, isNull, lits);
        var r = value(right, row, isNull, lits);
        yield Truth.of(l.isEmpty() || r.isEmpty()
            ? l.isEmpty() && r.isEmpty()
            : left.laneType() == LaneType.FLOAT
                ? compareFloatBits(l.getAsInt(), r.getAsInt()) == 0
                : l.getAsInt() == r.getAsInt());
      }
      // A boolean column: the data bit is meaningful only where the slot is valid, so an arbitrary
      // bit under a null stays out of the answer by construction here, as in the kernel.
      case BoolColumn n -> isNull[n.ordinal()] ? Truth.UNKNOWN : Truth.of(row[n.ordinal()] != 0);
      case CondConst n -> constant(n);
      case BoolCompare(var op, var left, var right, _) -> boolCompare(op,
          cond(left, row, isNull, lits), cond(right, row, isNull, lits));
      // Written from the meaning of `<=>`: equal when both unknown or both the same value.
      case BoolNullSafeEq(var left, var right, _) ->
          Truth.of(cond(left, row, isNull, lits) == cond(right, row, isNull, lits));
      case CondIf(var c, var t, var e, _) ->
          cond(c, row, isNull, lits).isTrue() ? cond(t, row, isNull, lits)
              : cond(e, row, isNull, lits);
      case And(var left, var right, _) ->
          and(cond(left, row, isNull, lits), cond(right, row, isNull, lits));
      case Or(var left, var right, _) ->
          or(cond(left, row, isNull, lits), cond(right, row, isNull, lits));
      case Not n -> not(cond(n.child(), row, isNull, lits));
      // The child's answer at another lane of the same width; across the widths, mixedCond.
      case CrossLane n -> cond(n.child(), row, isNull, lits);
      // Written from the node's meaning, not from its emission: some range contains the value.
      case InRanges(var child, var bounds, _) -> {
        var v = value(child, row, isNull, lits);
        yield v.isEmpty() ? Truth.UNKNOWN : Truth.of(inRanges(v.getAsInt(), bounds));
      }
      // The first total condition (VARKA-20): IS NOT NULL never returns unknown - a null operand
      // is a definite false, not a missing answer.
      case IsNotNull n -> n.child() instanceof Cond c
          ? Truth.of(cond(c, row, isNull, lits) != Truth.UNKNOWN)
          : Truth.of(value(n.child(), row, isNull, lits).isPresent());
      // Its complement over a condition: true exactly where the condition is unknown. A value
      // child's null test is the same statement over its validity.
      case IsNull n -> n.child() instanceof Cond c
          ? Truth.of(cond(c, row, isNull, lits) == Truth.UNKNOWN)
          : Truth.of(value(n.child(), row, isNull, lits).isEmpty());
    };
  }

  // ---------------------------------------------------------------------------------------------
  // The long lane.
  // ---------------------------------------------------------------------------------------------

  /**
   * The lookup's entry at {@code index}, null where the index is null; an index outside the table,
   * which a dead lane of a FAIL guard may hold and no live lane does, answers null too.
   */
  private static OptionalLong lookupBits(TableLookup t, OptionalLong index) {
    if (index.isEmpty() || index.getAsLong() < 0 || index.getAsLong() >= t.table().size()) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(t.table().get((int) index.getAsLong()));
  }

  /**
   * The reference at the long lane, for the subset VARKA-85 ships there: the two leaves, the
   * arithmetic and its three overflow modes, the negate, the hull ops and the conditional.
   *
   * <p>A second method rather than a widening of {@link #value} because the two answer different
   * questions: a {@code DateDiff} or a {@code Year} has no meaning over 64-bit lanes and must not
   * silently produce one, so every calendar node is refused here. Java's long arithmetic wraps
   * exactly as the lanes do, which makes this exact at {@code Long.MIN_VALUE}.
   */
  public static OptionalLong longValue(VarkaVectorIR node, long[] row, boolean[] isNull,
      long[] lits) {
    return switch (node) {
      case ColumnRef c -> isNull[c.ordinal()] ? OptionalLong.empty()
          : OptionalLong.of(row[c.ordinal()]);
      // The unscaled value, the slot's low word. Whether the slot holds a value of the type at
      // all reads its high word, which a row of lane values does not carry; the slot table of
      // VarkaDecimalLoadSuite checks that against Spark's column reader.
      case DecimalColumn c -> isNull[c.ordinal()] ? OptionalLong.empty()
          : OptionalLong.of(row[c.ordinal()]);
      // A row of lane values carries one long a column, which the harness lays out as a slot of
      // that long and its sign (VarkaKernelChecks), so its words are the long and its sign;
      // VarkaDecimalWordSuite checks the slots past 64 bits against Spark's column reader.
      case VarkaLeafNodes.DecimalWord c -> isNull[c.ordinal()] ? OptionalLong.empty()
          : OptionalLong.of(c.word() == VarkaVectorIR.Word.LOW ? row[c.ordinal()]
              : row[c.ordinal()] >> 63);
      case VarkaLeafNodes.DecimalPair c ->
          throw new IllegalArgumentException("a decimal pair is no operand: " + c);
      case LiteralSlot l -> OptionalLong.of(lits[l.index()]);
      case VarkaLeafNodes.WordConst w -> OptionalLong.of(w.value());
      // The quotient's word from BigInteger division, not the table: the magnitude words read
      // unsigned, n / 10^k rounded half up as floor((n + 10^k / 2) / 10^k), or down. Null where
      // any word is.
      case ScaleDown d -> {
        BigInteger n = BigInteger.ZERO;
        for (int i = 0; i < d.magnitude().size(); i++) {
          var v = longValue(d.magnitude().get(i), row, isNull, lits);
          if (v.isEmpty()) {
            yield v;
          }
          n = n.or(new BigInteger(Long.toUnsignedString(v.getAsLong())).shiftLeft(64 * i));
        }
        BigInteger ten = BigInteger.TEN.pow(d.k());
        BigInteger q = (d.round() == ScaleRound.HALF_UP ? n.add(ten.shiftRight(1)) : n)
            .divide(ten);
        yield OptionalLong.of(q.shiftRight(64 * d.word()).longValue());
      }
      // The words of the two pairs' BigInteger product: form N's modulo 2^128, form C's the
      // exact 256-bit product, the low word unsigned. An unsigned pair is read as a magnitude,
      // both words unsigned. Null where any of the four operand words is (11.3 decision 11).
      case VarkaDecimalNodes.PairMul m -> {
        long[] w = new long[4];
        VarkaVectorIR[] in = {m.xLo(), m.xHi(), m.yLo(), m.yHi()};
        for (int i = 0; i < 4; i++) {
          var v = longValue(in[i], row, isNull, lits);
          if (v.isEmpty()) {
            yield v;
          }
          w[i] = v.getAsLong();
        }
        boolean unsigned = m.sign() == VarkaDecimalNodes.PairMul.Sign.UNSIGNED;
        BigInteger x = unsigned ? unsignedValue(w[0], w[1])
            : new DecimalWords(w[0], w[1]).value();
        BigInteger y;
        if (m.rightLong()) {
          y = unsigned ? new BigInteger(Long.toUnsignedString(w[2])) : BigInteger.valueOf(w[2]);
        } else {
          y = unsigned ? unsignedValue(w[2], w[3]) : new DecimalWords(w[2], w[3]).value();
        }
        yield OptionalLong.of(x.multiply(y).shiftRight(64 * m.word()).longValue());
      }
      // The exact product's word, as Math.multiplyHigh and the wrapping multiply give them.
      case VarkaDecimalNodes.WideMul m -> {
        var l = longValue(m.left(), row, isNull, lits);
        if (l.isEmpty()) {
          yield l;
        }
        var r = longValue(m.right(), row, isNull, lits);
        if (r.isEmpty()) {
          yield r;
        }
        long a = l.getAsLong();
        long b = r.getAsLong();
        // The one-limb flag is the caller's promise, which the lowering trusts: a row that
        // breaks it is refused here rather than answered exactly, so a wrong flag is a failure.
        if (m.rightOneLimb() && (b >>> 32) != 0) {
          throw new IllegalStateException("a one-limb wide product's right operand " + b
              + " is outside [0, 2^32): " + m);
        }
        yield OptionalLong.of(m.word() == VarkaVectorIR.Word.LOW ? a * b
            : Math.multiplyHigh(a, b));
      }
      case IntArith n when n.laneType() == LaneType.DOUBLE -> doubleArith(n, row, isNull, lits);
      case IntArith n -> longArith(n, row, isNull, lits);
      // Java's double negation and Math.abs, which flip and clear the sign bit, NaN included.
      case IntNeg n when n.laneType() == LaneType.DOUBLE -> {
        var c = longValue(n.child(), row, isNull, lits);
        if (c.isEmpty()) {
          yield c;
        }
        double v = Double.longBitsToDouble(c.getAsLong());
        yield OptionalLong.of(Double.doubleToRawLongBits(n.abs() ? Math.abs(v) : -v));
      }
      case MathUnary n -> {
        var c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c : OptionalLong.of(Double.doubleToRawLongBits(
            mathDouble(n.fn(), Double.longBitsToDouble(c.getAsLong()))));
      }
      case Fma n -> doubleFma(n, row, isNull, lits);
      case IntDivide n -> longDivide(n, row, isNull, lits);
      // Spark's Remainder and Pmod over the two pairs' values, one BigInteger remainder and the
      // (r + n) % n of arithmetic.scala's pmod. A null operand word or a zero divisor is null: a
      // FAIL divisor of zero declines the batch, which the guard specs say.
      case PairRemainder n -> {
        long[] w = new long[4];
        VarkaVectorIR[] in = VarkaVectorIR.childrenOf(n);
        for (int i = 0; i < 4; i++) {
          var v = longValue(in[i], row, isNull, lits);
          if (v.isEmpty()) {
            yield v;
          }
          w[i] = v.getAsLong();
        }
        BigInteger y = new DecimalWords(w[2], w[3]).value();
        if (y.signum() == 0) {
          yield OptionalLong.empty();
        }
        BigInteger r = new DecimalWords(w[0], w[1]).value().remainder(y);
        if (n.kind() == VarkaVectorIR.DivKind.PMOD && r.signum() < 0) {
          r = r.add(y).remainder(y);
        }
        DecimalWords answer = DecimalWords.of(r);
        yield OptionalLong.of(n.word() == VarkaVectorIR.Word.LOW ? answer.lo() : answer.hi());
      }
      case FloatRemainder n -> doubleRemainder(n, row, isNull, lits);
      case TableLookup n -> {
        // The entry's bits at the index, null where the index is (or a dead lane's, outside
        // the table, which a FAIL guard lets through unread).
        yield lookupBits(n, longValue(n.index(), row, isNull, lits));
      }
      case MathBinary n -> {
        var l = longValue(n.left(), row, isNull, lits);
        if (l.isEmpty()) {
          yield l;
        }
        var r = longValue(n.right(), row, isNull, lits);
        yield r.isEmpty() ? r : OptionalLong.of(Double.doubleToRawLongBits(mathDouble2(n.fn(),
            Double.longBitsToDouble(l.getAsLong()), Double.longBitsToDouble(r.getAsLong()))));
      }
      // A null vector lane is null; where the condition holds, the call's answer, else the
      // vector's own lane (VarkaMathNodes.MathFinish).
      case MathFinish n -> {
        var v = longValue(n.vector(), row, isNull, lits);
        if (v.isEmpty() || !longCond(n.rare(), row, isNull, lits).isTrue()) {
          yield v;
        }
        yield longValue(n.fn().binary() ? new MathBinary(n.fn(), n.left(), n.right())
            : new MathUnary(n.fn(), n.left()), row, isNull, lits);
      }
      // StrictMath's rint, never the lowering's construction, so the reference stays independent
      // of the code it checks, and the canonical NaN for a NaN, as Spark's MathUtils.rint.
      case RoundToIntegral n when n.result() == LaneType.LONG -> {
        var c = longValue(n.child(), row, isNull, lits);
        if (c.isEmpty()) {
          yield c;
        }
        double v = Double.longBitsToDouble(c.getAsLong());
        // Spark's floor and ceil to BIGINT: the integral double, then Java's (long), which is 0
        // for a NaN and saturates the infinities. The ANSI guard over the operand is a separate
        // node, so a lane the row engine raises on is a batch the kernel declines, not a value.
        yield OptionalLong.of((long) (n.mode() == VarkaVectorIR.RoundMode.FLOOR
            ? StrictMath.floor(v) : StrictMath.ceil(v)));
      }
      case RoundToIntegral n -> {
        var c = longValue(n.child(), row, isNull, lits);
        if (c.isEmpty()) {
          yield c;
        }
        double v = Double.longBitsToDouble(c.getAsLong());
        yield OptionalLong.of(Double.doubleToRawLongBits(
            Double.isNaN(v) ? Double.NaN : StrictMath.rint(v)));
      }
      // Spark's own calls (RoundBase's generated code): the shortest decimal by
      // BigDecimal.valueOf, setScale in the mode, doubleValue; NaN and the infinities as they
      // are. A lane in the node's band is one whose batch the kernel declines, answered here as
      // the row engine answers it.
      case RoundToScale n -> {
        var c = longValue(n.child(), row, isNull, lits);
        if (c.isEmpty()) {
          yield c;
        }
        double v = Double.longBitsToDouble(c.getAsLong());
        if (n.out() == VarkaVectorIR.ScaleOut.UNSCALED) {
          // Spark's cast: changePrecision of decimal(v), HALF_UP at the scale; a lane past the
          // target's integral digits, NaN and the infinities take the node's 10^p, which the
          // guard over it nulls or raises on.
          long over = VarkaScaleRoundingLowering.longPower(n.precision());
          if (!(Math.abs(v) < VarkaScaleRoundingLowering.overflowBound(n.scale(),
              n.precision()))) {
            yield OptionalLong.of(over);
          }
          yield OptionalLong.of(java.math.BigDecimal.valueOf(v)
              .setScale(n.scale(), java.math.RoundingMode.HALF_UP).unscaledValue().longValue());
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) {
          yield c;
        }
        java.math.RoundingMode mode = switch (n.mode()) {
          case HALF_UP -> java.math.RoundingMode.HALF_UP;
          case HALF_EVEN -> java.math.RoundingMode.HALF_EVEN;
          case DOWN -> java.math.RoundingMode.DOWN;
        };
        yield OptionalLong.of(Double.doubleToRawLongBits(java.math.BigDecimal.valueOf(v)
            .setScale(n.scale(), mode).doubleValue()));
      }
      case CanonicalBits n -> {
        OptionalLong c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c : OptionalLong.of(
            Double.doubleToLongBits(Double.longBitsToDouble(c.getAsLong())));
      }
      // Spark skips a null child: a null word answers the seed.
      case HashStep n -> {
        OptionalLong h = longValue(n.seed(), row, isNull, lits);
        if (h.isEmpty()) {
          yield h;
        }
        OptionalLong w = longValue(n.word(), row, isNull, lits);
        yield w.isEmpty() ? h : OptionalLong.of(switch (n.mix()) {
          case XXH64_INT -> XXH64.hashInt((int) w.getAsLong(), h.getAsLong());
          case XXH64_LONG -> XXH64.hashLong(w.getAsLong(), h.getAsLong());
          case MURMUR3_INT, MURMUR3_LOW, MURMUR3_HIGH -> throw new IllegalArgumentException(
              "a Murmur3 step is an int-lane node: " + n);
        });
      }
      case CanonicalFloat n -> {
        var c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c : OptionalLong.of(Double.doubleToRawLongBits(
            (Double) NormalizeFloatingNumbers$.MODULE$.DOUBLE_NORMALIZER()
                .apply(Double.longBitsToDouble(c.getAsLong()))));
      }
      case IntNeg n -> {
        var c = longValue(n.child(), row, isNull, lits);
        if (c.isEmpty()) {
          yield c;
        }
        long v = c.getAsLong();
        // A long-lane abs, a decimal's or a bigint's: Math.abs, which wraps at the lane's
        // minimum as the negation does, and is checked there as the negation is.
        long r = n.abs() ? Math.abs(v) : -v;
        yield switch (n.mode()) {
          case WRAP -> OptionalLong.of(r);
          // The lane's own most negative value, whose negation is itself.
          case FAIL, NULL -> v == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(r);
        };
      }
      case ConstDivide n -> {
        var c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c : OptionalLong.of(c.getAsLong() / n.divisor());
      }
      case GuardedRange g -> {
        var c = longValue(g.child(), row, isNull, lits);
        yield c.isPresent() && nulls(g, c.getAsLong()) ? OptionalLong.empty() : c;
      }
      // The narrowing is the kernel's store, not a value change: the reference answers the child
      // in full, so a value that does not fit an int shows as a difference from the store rather
      // than being truncated on both sides, which checks the bound the IR series narrows on. The
      // conformance path alone truncates it, after this, to hold a LEGACY CAST(x AS INT) to
      // Spark's answer (VarkaKernelChecks.runLoadedLong with Spark's answers).
      case NarrowLane n -> longValue(n.child(), row, isNull, lits);
      // The decimal store writes the child's value unchanged, as its slot's low word, and its
      // sign extension: a value of at most eighteen digits, which every producer guarantees by
      // its range (VARKA-157 2.1) and this evaluator asserts.
      case WidenDecimal n -> {
        var c = longValue(n.child(), row, isNull, lits);
        if (c.isPresent()
            && (c.getAsLong() < -MAX_DECIMAL_UNSCALED || c.getAsLong() > MAX_DECIMAL_UNSCALED)) {
          throw new IllegalArgumentException("a decimal output past eighteen digits: "
              + c.getAsLong() + " from " + VarkaVectorIR.canonical(n));
        }
        yield c;
      }
      // A pair's output is two words, no one long; the suites that store one read its slots
      // against Spark's own answer (VarkaDecimalPairSuite).
      case VarkaDecimalNodes.InterleaveDecimal n -> throw new IllegalArgumentException(
          "a decimal pair output has no one long value: " + VarkaVectorIR.canonical(n));
      case WidenLane n -> throw new IllegalArgumentException(
          "a widening reads int rows, and is evaluated through mixedValue: " + n);
      // A conversion between the two 64-bit lanes keeps the row at its width, as `value` reads
      // the int lane's 32-bit pair: a long's value as a double's bits, or the reverse.
      case ConvertLane n when n.target().bits() == Long.SIZE
          && n.child().laneType().bits() == Long.SIZE -> {
        var c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c
            : OptionalLong.of(convert(n.child().laneType(), n.target(), c.getAsLong()));
      }
      case ConvertLane n -> throw new IllegalArgumentException(
          "a conversion is evaluated through mixedValue: " + n);
      // A double's bits are its long row, so the view at the other 64-bit lane is the row itself.
      case ReinterpretLane n when n.target().bits() == Long.SIZE ->
          longValue(n.child(), row, isNull, lits);
      case ToLocal n -> throw new IllegalArgumentException(
          "ToLocal is answered by mixedValue with the zone ids: " + n);
      case ToInstant n -> throw new IllegalArgumentException(
          "ToInstant is answered by mixedValue with the zone ids: " + n);
      case ToInstantKept n -> throw new IllegalArgumentException(
          "ToInstantKept is answered by mixedValue with the zone ids: " + n);
      case ReinterpretLane n -> throw new IllegalArgumentException(
          "a 32-bit view is evaluated through value: " + n);
      // At the DOUBLE lane by Spark's ordering, the first of two equal operands kept.
      case Greatest(var left, var right, _) when node.laneType() == LaneType.DOUBLE ->
          pick(longValue(left, row, isNull, lits), longValue(right, row, isNull, lits),
              (a, b) -> compareDoubleBits(b, a) > 0 ? b : a);
      case Least(var left, var right, _) when node.laneType() == LaneType.DOUBLE ->
          pick(longValue(left, row, isNull, lits), longValue(right, row, isNull, lits),
              (a, b) -> compareDoubleBits(b, a) < 0 ? b : a);
      case Greatest(var left, var right, _) ->
          pick(longValue(left, row, isNull, lits), longValue(right, row, isNull, lits), Math::max);
      case Least(var left, var right, _) ->
          pick(longValue(left, row, isNull, lits), longValue(right, row, isNull, lits), Math::min);
      // Unknown takes the else branch, as at the int lane and as CASE WHEN does.
      case IfElse(var c, var thenNode, var elseNode, _) -> longCond(c, row, isNull, lits).isTrue()
          ? longValue(thenNode, row, isNull, lits) : longValue(elseNode, row, isNull, lits);
      case CondValue n -> switch (longCond(n.cond(), row, isNull, lits)) {
        case TRUE -> OptionalLong.of(1);
        case FALSE -> OptionalLong.of(0);
        case UNKNOWN -> OptionalLong.empty();
      };
      case VarkaLeafNodes.NullValue n -> OptionalLong.empty();
      case BoolOutput n -> throw new IllegalArgumentException(
          "boolean output " + n + " evaluated as a value; answer its condition");
      case BoundedDivide n -> throw new IllegalArgumentException(
          "a bounded division is an int-lane node: " + n);
      // The definition, by java.time: the field of the local time the count gives at UTC.
      case ClockField n -> {
        var c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c : OptionalLong.of(clockField(n.turn(), c.getAsLong()));
      }
      // Java's long operators: the shifts mask their count to six bits.
      case BitOp n -> {
        var l = longValue(n.left(), row, isNull, lits);
        if (l.isEmpty()) {
          yield l;
        }
        var r = longValue(n.right(), row, isNull, lits);
        if (r.isEmpty()) {
          yield r;
        }
        long a = l.getAsLong();
        long b = r.getAsLong();
        yield OptionalLong.of(switch (n.op()) {
          case AND -> a & b;
          case OR -> a | b;
          case XOR -> a ^ b;
          case SHL -> a << b;
          case SHR -> a >> b;
          case USHR -> a >>> b;
        });
      }
      case BitCount n -> {
        var c = longValue(n.child(), row, isNull, lits);
        yield c.isEmpty() ? c : OptionalLong.of(Long.bitCount(c.getAsLong()));
      }
      case AddDays n -> noLongReference(n);
      case SubDays n -> noLongReference(n);
      case DateDiff n -> noLongReference(n);
      case DayOfWeek n -> noLongReference(n);
      case WeekDay n -> noLongReference(n);
      case DayOfWeekIso n -> noLongReference(n);
      case NextDay n -> noLongReference(n);
      case ThursdayOf n -> noLongReference(n);
      case Chrono n -> noLongReference(n);
      case AddMonths n -> noLongReference(n);
      case MakeDate n -> noLongReference(n);
      case GuardedDay n -> noLongReference(n);
      case Cond c -> noLongReference(c);
    };
  }

  private static OptionalLong noLongReference(VarkaVectorIR node) {
    throw new IllegalArgumentException("no long-lane reference for "
        + node.getClass().getSimpleName() + "; VARKA-85 ships the lane-generic subset only");
  }

  /** As {@link #intArith} at the long lane, which has no checked multiply. */
  private static OptionalLong longArith(IntArith n, long[] row, boolean[] isNull, long[] lits) {
    var l = longValue(n.left(), row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = longValue(n.right(), row, isNull, lits);
    if (r.isEmpty()) {
      return r;
    }
    long a = l.getAsLong();
    long b = r.getAsLong();
    if (n.mode() == Overflow.WRAP) {
      return OptionalLong.of(switch (n.op()) {
        case ADD -> a + b;
        case SUB -> a - b;
        case MUL -> a * b;
        case DIV -> throw new IllegalArgumentException("an integral lane has no division: " + n);
      });
    }
    try {
      return OptionalLong.of(switch (n.op()) {
        case ADD -> Math.addExact(a, b);
        case SUB -> Math.subtractExact(a, b);
        // No checked multiply exists at the long lane: it would need 128 bits, which is
        // VARKA-104's. The int lane's checked multiply, a narrow one's or an int one's, is
        // evaluated by intArith.
        case MUL -> throw new IllegalArgumentException(
            "a checked multiply has no long-lane overflow test: " + n);
        case DIV -> throw new IllegalArgumentException("an integral lane has no division: " + n);
      });
    } catch (ArithmeticException e) {
      return OptionalLong.empty();
    }
  }

  /**
   * A floating {@code IntArith} at the {@code FLOAT} lane, by {@link #floatingArith} on the
   * operands widened to double and its result rounded back to float. That is bit for bit Java's
   * float operator, which is Spark's: a double carries more than twice a float's 24 bits plus
   * two, so rounding the double result again to float gives the correctly rounded float result
   * for each of the four operators (Figueroa's double-rounding bound), and widening and
   * narrowing keep a NaN's payload.
   */
  private static OptionalInt floatArith(IntArith n, int[] row, boolean[] isNull, int[] lits) {
    var l = value(n.left(), row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = value(n.right(), row, isNull, lits);
    if (r.isEmpty()) {
      return r;
    }
    return floatArithmetic(n, Float.intBitsToFloat(l.getAsInt()),
        Float.intBitsToFloat(r.getAsInt()));
  }

  /**
   * {@link #floatingArith} at the {@code FLOAT} lane, in float arithmetic as Spark's {@code eval}
   * does it. The result is the same as through doubles but for a NaN's payload: widening a
   * signalling NaN to a double quiets it before the operation, so the host's own rule for two NaN
   * operands, which Spark's float operation follows and x86 and Arm differ in (VARKA-576), would
   * never be seen.
   */
  private static OptionalInt floatArithmetic(IntArith n, float a, float b) {
    if (n.op() == IntOp.DIV && n.mode() != Overflow.WRAP && b == 0.0f) {
      return OptionalInt.empty();
    }
    return OptionalInt.of(Float.floatToRawIntBits(switch (n.op()) {
      case ADD -> a + b;
      case SUB -> a - b;
      case MUL -> a * b;
      case DIV -> a / b;
    }));
  }

  /**
   * An {@code Fma} at the {@code FLOAT} lane: {@code Math.fma}'s float form, one rounding to a
   * float, never the double form narrowed. Null where any operand is.
   */
  private static OptionalInt floatFma(Fma n, int[] row, boolean[] isNull, int[] lits) {
    var a = value(n.a(), row, isNull, lits);
    var b = value(n.b(), row, isNull, lits);
    var c = value(n.c(), row, isNull, lits);
    if (a.isEmpty() || b.isEmpty() || c.isEmpty()) {
      return OptionalInt.empty();
    }
    return OptionalInt.of(Float.floatToRawIntBits(Math.fma(Float.intBitsToFloat(a.getAsInt()),
        Float.intBitsToFloat(b.getAsInt()), Float.intBitsToFloat(c.getAsInt()))));
  }

  /**
   * A {@code FloatRemainder}: Java's {@code %} over doubles, as Spark's {@code Remainder}
   * computes it. A lane in the node's band is one whose batch the kernel declines, answered here
   * as the row engine answers it. Null where either operand is.
   */
  private static OptionalLong doubleRemainder(FloatRemainder n, long[] row, boolean[] isNull,
      long[] lits) {
    var a = longValue(n.dividend(), row, isNull, lits);
    var b = longValue(n.divisor(), row, isNull, lits);
    if (a.isEmpty() || b.isEmpty()) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(Double.doubleToRawLongBits(Double.longBitsToDouble(a.getAsLong())
        % Double.longBitsToDouble(b.getAsLong())));
  }

  /** An {@code Fma} at the {@code DOUBLE} lane: {@code Math.fma}. Null where any operand is. */
  private static OptionalLong doubleFma(Fma n, long[] row, boolean[] isNull, long[] lits) {
    var a = longValue(n.a(), row, isNull, lits);
    var b = longValue(n.b(), row, isNull, lits);
    var c = longValue(n.c(), row, isNull, lits);
    if (a.isEmpty() || b.isEmpty() || c.isEmpty()) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(Double.doubleToRawLongBits(Math.fma(
        Double.longBitsToDouble(a.getAsLong()), Double.longBitsToDouble(b.getAsLong()),
        Double.longBitsToDouble(c.getAsLong()))));
  }

  /** A floating {@code IntArith} at the {@code DOUBLE} lane, by {@link #floatingArith}. */
  private static OptionalLong doubleArith(IntArith n, long[] row, boolean[] isNull, long[] lits) {
    var l = longValue(n.left(), row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = longValue(n.right(), row, isNull, lits);
    if (r.isEmpty()) {
      return r;
    }
    var v = floatingArith(n, Double.longBitsToDouble(l.getAsLong()),
        Double.longBitsToDouble(r.getAsLong()));
    return v.isEmpty()
        ? OptionalLong.empty()
        : OptionalLong.of(Double.doubleToRawLongBits(v.getAsDouble()));
  }

  /**
   * Both floating lanes' {@code IntArith} over two non-null operands: Java's double operators,
   * which are Spark's. A division's zero divisor, {@code b == 0.0} at both zeros and never at
   * NaN, is a null under {@code NULL} and {@code FAIL} alike, as an integral overflow is here: a
   * {@code FAIL} lane is one whose batch the kernel declines, which no value of this evaluator
   * spells. Under {@code WRAP} the division has no test.
   */
  private static OptionalDouble floatingArith(IntArith n, double a, double b) {
    if (n.op() == IntOp.DIV && n.mode() != Overflow.WRAP && b == 0.0) {
      return OptionalDouble.empty();
    }
    return OptionalDouble.of(switch (n.op()) {
      case ADD -> a + b;
      case SUB -> a - b;
      case MUL -> a * b;
      case DIV -> a / b;
    });
  }

  /**
   * {@code fn} as Spark's generated code computes it: {@code java.lang.Math}'s method, which for
   * {@code asin}, {@code acos} and {@code atan} is {@code StrictMath}'s on JDK 25, and
   * {@code StrictMath}'s for the exponentials and logarithms, which Spark's code calls. Called by
   * name here, never by the class a lowering names, so a lowering calling the wrong class is
   * caught.
   */
  private static double mathDouble(MathFn fn, double v) {
    return switch (fn) {
      case SQRT -> Math.sqrt(v);
      case SIN -> Math.sin(v);
      case COS -> Math.cos(v);
      case TAN -> Math.tan(v);
      case ASIN -> Math.asin(v);
      case ACOS -> Math.acos(v);
      case ATAN -> Math.atan(v);
      case EXP -> StrictMath.exp(v);
      case EXPM1 -> StrictMath.expm1(v);
      case LOG -> StrictMath.log(v);
      case LOG10 -> StrictMath.log10(v);
      case LOG1P -> StrictMath.log1p(v);
      case CBRT -> Math.cbrt(v);
      case SINH -> Math.sinh(v);
      case COSH -> Math.cosh(v);
      case TANH -> Math.tanh(v);
      case POW, ATAN2 -> throw VarkaErrors.illegalArgument(fn + " takes two operands");
    };
  }

  /**
   * A two-operand {@code fn} as Spark's generated code computes it: {@code StrictMath.pow},
   * {@code Math.atan2}.
   * Called by name, as {@link #mathDouble} is.
   */
  private static double mathDouble2(MathFn fn, double x, double y) {
    return switch (fn) {
      case POW -> StrictMath.pow(x, y);
      case ATAN2 -> Math.atan2(x, y);
      case SQRT, SIN, COS, TAN, ASIN, ACOS, ATAN, EXP, EXPM1, LOG, LOG10, LOG1P, CBRT, SINH, COSH,
           TANH -> throw VarkaErrors.illegalArgument(fn + " takes one operand");
    };
  }

  /** {@link #mathDouble} at {@code FLOAT}: the double result rounded once, exact for sqrt. */
  private static float mathFloat(MathFn fn, float v) {
    return switch (fn) {
      case SQRT -> (float) Math.sqrt(v);
      case SIN, COS, TAN, ASIN, ACOS, ATAN, EXP, EXPM1, LOG, LOG10, LOG1P, CBRT, SINH, COSH,
           TANH, POW, ATAN2 ->
          throw VarkaErrors.illegalArgument(fn + " takes a DOUBLE operand only");
    };
  }

  /** {@link #cond}'s counterpart over long lanes, for the conditions the same subset ships. */
  public static Truth longCond(Cond cond, long[] row, boolean[] isNull, long[] lits) {
    return switch (cond) {
      case Compare(var op, var left, var right, _) -> {
        var l = longValue(left, row, isNull, lits);
        if (l.isEmpty()) {
          yield Truth.UNKNOWN;
        }
        var r = longValue(right, row, isNull, lits);
        if (r.isEmpty()) {
          yield Truth.UNKNOWN;
        }
        yield Truth.of(left.laneType() != LaneType.DOUBLE
            ? compare(op, l.getAsLong(), r.getAsLong())
            : op.isIeee() ? ieee(op, Double.longBitsToDouble(l.getAsLong()),
                Double.longBitsToDouble(r.getAsLong()))
            : ordered(op, compareDoubleBits(l.getAsLong(), r.getAsLong())));
      }
      case NullSafeEqual(var left, var right, _) -> {
        var l = longValue(left, row, isNull, lits);
        var r = longValue(right, row, isNull, lits);
        yield Truth.of(l.isEmpty() || r.isEmpty()
            ? l.isEmpty() && r.isEmpty()
            : left.laneType() == LaneType.DOUBLE
                ? compareDoubleBits(l.getAsLong(), r.getAsLong()) == 0
                : l.getAsLong() == r.getAsLong());
      }
      case BoolColumn n -> isNull[n.ordinal()] ? Truth.UNKNOWN : Truth.of(row[n.ordinal()] != 0);
      case CondConst n -> constant(n);
      case BoolCompare(var op, var left, var right, _) -> boolCompare(op,
          longCond(left, row, isNull, lits), longCond(right, row, isNull, lits));
      case BoolNullSafeEq(var left, var right, _) ->
          Truth.of(longCond(left, row, isNull, lits) == longCond(right, row, isNull, lits));
      case CondIf(var c, var t, var e, _) ->
          longCond(c, row, isNull, lits).isTrue() ? longCond(t, row, isNull, lits)
              : longCond(e, row, isNull, lits);
      case And(var left, var right, _) ->
          and(longCond(left, row, isNull, lits), longCond(right, row, isNull, lits));
      case Or(var left, var right, _) ->
          or(longCond(left, row, isNull, lits), longCond(right, row, isNull, lits));
      case Not n -> not(longCond(n.child(), row, isNull, lits));
      case CrossLane n -> longCond(n.child(), row, isNull, lits);
      case IsNotNull n -> n.child() instanceof Cond c
          ? Truth.of(longCond(c, row, isNull, lits) != Truth.UNKNOWN)
          : Truth.of(longValue(n.child(), row, isNull, lits).isPresent());
      case IsNull n -> n.child() instanceof Cond c
          ? Truth.of(longCond(c, row, isNull, lits) == Truth.UNKNOWN)
          : Truth.of(longValue(n.child(), row, isNull, lits).isEmpty());
      case InRanges n -> throw new IllegalArgumentException(
          "a range set is on the int lane only: " + n);
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Both lanes (VARKA-28).
  // ---------------------------------------------------------------------------------------------

  /**
   * The value of {@code node} over a row of both lanes, sign-extended where the node is on the int
   * lane or is a {@code FLOAT}, whose bits are; empty for a null. {@code row[c]} is column
   * {@code c}'s value, an int column's widened, and {@code intLits} and {@code longLits} are the
   * two literal tables, each lane's slots indexing its own.
   *
   * <p>Written from the conversions' meaning, on top of the two single-lane evaluators rather
   * than beside them: each conversion is answered first - a widening is its int child's value,
   * a narrowing its long child's low 32 bits, Spark's {@code CAST(bigint AS int)} under
   * {@code LEGACY} - and stands in the tree as a column of its own lane holding that answer, so
   * that every other node is answered by {@link #value} or {@link #longValue} exactly as in a
   * single-lane tree. A narrowing that the ANSI cast guards is a declined batch wherever the value
   * does not fit, which the suites assert on the status, as for every guard.
   */
  public static OptionalLong mixedValue(VarkaVectorIR node, long[] row, boolean[] isNull,
      int[] intLits, long[] longLits) {
    return mixedValue(node, row, isNull, intLits, longLits, null);
  }

  /**
   * {@link #mixedValue} for a row one of whose columns is a 128-bit decimal: {@code row[o]}
   * holds column {@code o}'s low word and {@code highs[o]} its high word, which no long holds
   * (VARKA-719). {@code highs} is null where the row holds no such column.
   */
  public static OptionalLong mixedValue(VarkaVectorIR node, long[] row, boolean[] isNull,
      int[] intLits, long[] longLits, long[] highs) {
    return mixedValue(node, row, isNull, intLits, longLits, highs, List.of());
  }

  /**
   * {@link #mixedValue} for a tree that holds time zone nodes: {@code zones} is the kernel's zone
   * list, each id at the index its nodes name.
   */
  public static OptionalLong mixedValue(VarkaVectorIR node, long[] row, boolean[] isNull,
      int[] intLits, long[] longLits, long[] highs, List<String> zones) {
    var rows = new MixedRow(row, isNull, highs, zones);
    VarkaVectorIR flat = rows.flatten(node, intLits, longLits);
    // A FLOAT node is on the int row too, its bits there; `longValue` has no FLOAT arithmetic.
    if (flat.laneType() == LaneType.INT || flat.laneType().isNarrow()
        || flat.laneType() == LaneType.FLOAT) {
      OptionalInt v = value(flat, rows.ints(), rows.nulls(), intLits);
      return v.isPresent() ? OptionalLong.of(v.getAsInt()) : OptionalLong.empty();
    }
    return longValue(flat, rows.longs(), rows.nulls(), longLits);
  }

  /** {@link #mixedValue}'s counterpart for a condition. */
  public static Truth mixedCond(Cond cond, long[] row, boolean[] isNull, int[] intLits,
      long[] longLits) {
    return mixedCond(cond, row, isNull, intLits, longLits, null);
  }

  /**
   * {@link #mixedCond} for a row one of whose columns is a 128-bit decimal, whose high word
   * {@code highs[o]} holds beside the low word in {@code row[o]} (VARKA-719).
   */
  public static Truth mixedCond(Cond cond, long[] row, boolean[] isNull, int[] intLits,
      long[] longLits, long[] highs) {
    return mixedCond(cond, row, isNull, intLits, longLits, highs, List.of());
  }

  /** {@link #mixedCond} for a tree that holds time zone nodes, over the zone ids {@code zones}. */
  public static Truth mixedCond(Cond cond, long[] row, boolean[] isNull, int[] intLits,
      long[] longLits, long[] highs, List<String> zones) {
    var rows = new MixedRow(row, isNull, highs, zones);
    Cond flat = (Cond) rows.flatten(cond, intLits, longLits);
    return flat.laneType().bits() == Integer.SIZE || flat.laneType().isNarrow()
        ? cond(flat, rows.ints(), rows.nulls(), intLits)
        : longCond(flat, rows.longs(), rows.nulls(), longLits);
  }

  /**
   * One row of a tree of both lanes, with a column appended per conversion answered: the
   * conversion's value, null where it is, at the conversion's own lane.
   */
  private static final class MixedRow {
    private final List<Long> values = new ArrayList<>();
    private final List<Boolean> nulls = new ArrayList<>();
    /**
     * Each node's flattened form, by identity: a tree shares its subtrees, and without this a
     * conversion under a shared node is answered again at every path to it, which for a math
     * port's nested bit views is exponential in their depth.
     */
    private final Map<VarkaVectorIR, VarkaVectorIR> flattened = new IdentityHashMap<>();
    /**
     * The row's column count: the low words come first, so a 128-bit decimal's high word
     * stands at {@code columns + ordinal} in the appended table.
     */
    private final int columns;
    /** The high words of the row's 128-bit decimals, or null where it holds none. */
    private final long[] highs;
    /** The zone ids a time zone node's index reads. */
    private final List<String> zones;

    MixedRow(long[] row, boolean[] isNull, long[] highs, List<String> zones) {
      this.columns = row.length;
      this.highs = highs;
      this.zones = zones;
      if (highs != null && highs.length != row.length) {
        throw new IllegalArgumentException(highs.length + " high words for " + row.length
            + " columns");
      }
      for (int c = 0; c < row.length; c++) {
        values.add(row[c]);
        nulls.add(isNull[c]);
      }
      if (highs != null) {
        for (int c = 0; c < highs.length; c++) {
          values.add(highs[c]);
          nulls.add(isNull[c]);
        }
      }
    }

    /** {@code node} with every conversion replaced by a column holding its answer. */
    VarkaVectorIR flatten(VarkaVectorIR node, int[] intLits, long[] longLits) {
      VarkaVectorIR known = flattened.get(node);
      if (known == null) {
        known = flattenOnce(node, intLits, longLits);
        flattened.put(node, known);
      }
      return known;
    }

    private VarkaVectorIR flattenOnce(VarkaVectorIR node, int[] intLits, long[] longLits) {
      // A 128-bit decimal's low word is the column's long; its high word, which no long holds,
      // stands here as a column of its own in the appended high-word table (VARKA-719).
      if (node instanceof DecimalWord w && w.word() == Word.HIGH && highs != null) {
        return new ColumnRef(columns + w.ordinal(), LaneType.LONG);
      }
      if (node instanceof WidenLane w) {
        // Exact: the child's value, which `mixedValue` already sign-extends, at the target's lane
        // (the int lane for a narrow column under a null test, the long lane for an int).
        return column(mixedOf(w.child(), intLits, longLits), w.target());
      }
      // A narrowing keeps the low bits of the target's width, sign-extended: Spark's LEGACY
      // CAST(bigint AS INT) and, at a narrow target, CAST(bigint AS TINYINT) (VARKA-332).
      if (node instanceof NarrowLane n) {
        OptionalLong v = mixedOf(n.child(), intLits, longLits);
        return column(v.isPresent()
            ? OptionalLong.of(narrow(n.target().isNarrow() ? n.target() : LaneType.INT,
                (int) v.getAsLong()))
            : v, n.target().isNarrow() ? n.target() : LaneType.INT);
      }
      // A lookup is its entry at the index's answer, standing as a column. Rebuilt over the
      // flattened index it would not be a lookup at all: the node admits only an index whose
      // narrowing it can see (a narrowed AND, a FAIL guard), and the flattening above has
      // already replaced that narrowing with a column.
      if (node instanceof TableLookup t) {
        return column(lookupBits(t, mixedOf(t.index(), intLits, longLits)), t.laneType());
      }
      // A crossing is its child's answer, read at the child's own lane and standing in the tree
      // as a constant of the crossing's lane, as a conversion stands as a column.
      if (node instanceof CrossLane x) {
        Cond child = (Cond) flatten(x.child(), intLits, longLits);
        Truth t = child.laneType().bits() == Integer.SIZE
            ? cond(child, ints(), nulls(), intLits)
            : longCond(child, longs(), nulls(), longLits);
        return new CondConst(switch (t) {
          case TRUE -> VarkaVectorIR.Truth.TRUE;
          case FALSE -> VarkaVectorIR.Truth.FALSE;
          case UNKNOWN -> VarkaVectorIR.Truth.NULL;
        }, x.lane());
      }
      // A view keeps the row's bits: a double's or a long's as they are, a float's or an int's
      // sign-extended, so the child's answer is the view's at its own lane.
      if (node instanceof ReinterpretLane r) {
        return column(mixedOf(r.child(), intLits, longLits), r.target());
      }
      // An instant's local time is the instant plus its zone's offset at it, by the JDK's rules.
      if (node instanceof ToLocal t) {
        OptionalLong v = mixedOf(t.instant(), intLits, longLits);
        return column(v.isPresent()
            ? OptionalLong.of(toLocal(v.getAsLong(), zones.get(t.zone()))) : v, LaneType.LONG);
      }
      if (node instanceof ToInstant t) {
        OptionalLong v = mixedOf(t.local(), intLits, longLits);
        return column(v.isPresent()
            ? OptionalLong.of(toInstant(v.getAsLong(), zones.get(t.zone()), t.rule())) : v,
            LaneType.LONG);
      }
      if (node instanceof ToInstantKept t) {
        OptionalLong local = mixedOf(t.local(), intLits, longLits);
        OptionalLong kept = mixedOf(t.kept(), intLits, longLits);
        return column(local.isPresent() && kept.isPresent()
            ? OptionalLong.of(
                toInstantKept(local.getAsLong(), kept.getAsLong(), zones.get(t.zone())))
            : OptionalLong.empty(), LaneType.LONG);
      }
      if (node instanceof ConvertLane c) {
        OptionalLong v = mixedOf(c.child(), intLits, longLits);
        return column(v.isPresent()
            ? OptionalLong.of(convert(c.child().laneType(), c.target(), v.getAsLong())) : v,
            c.target());
      }
      VarkaVectorIR[] children = VarkaVectorIR.childrenOf(node);
      if (children.length == 0) {
        return node;
      }
      VarkaVectorIR[] flat = new VarkaVectorIR[children.length];
      for (int k = 0; k < children.length; k++) {
        flat[k] = flatten(children[k], intLits, longLits);
      }
      return VarkaVectorIR.withChildren(node, flat);
    }

    private static long toLocal(long micros, String zone) {
      Instant at = Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
          Math.floorMod(micros, 1_000_000L) * 1000L);
      var offset = DateTimeUtils.getZoneId(zone).getRules().getOffset(at);
      return micros + offset.getTotalSeconds() * 1_000_000L;
    }

    /** The instant of a local time, by the JDK's rules for a gap and an overlap. */
    private static long toInstant(long local, String zone, Resolve rule) {
      ZoneId id = DateTimeUtils.getZoneId(zone);
      LocalDateTime time = DateTimeUtils.microsToLocalDateTime(local);
      ZoneOffsetTransition change = id.getRules().getTransition(time);
      boolean toEnd = rule == Resolve.GAP_END && change != null && change.isGap();
      return DateTimeUtils.instantToMicros(
          toEnd ? change.getInstant() : time.atZone(id).toInstant());
    }

    /** The same with the offset a value had, none for one that is no offset of java.time's. */
    private static long toInstantKept(long local, long kept, String zone) {
      boolean offset = kept % 1_000_000L == 0
          && kept >= -VarkaBatchArgs.MAX_OFFSET_MICROS && kept <= VarkaBatchArgs.MAX_OFFSET_MICROS;
      return DateTimeUtils.instantToMicros(ZonedDateTime.ofLocal(
          DateTimeUtils.microsToLocalDateTime(local), DateTimeUtils.getZoneId(zone),
          offset ? ZoneOffset.ofTotalSeconds((int) (kept / 1_000_000L)) : null).toInstant());
    }

    private OptionalLong mixedOf(VarkaVectorIR child, int[] intLits, long[] longLits) {
      VarkaVectorIR flat = flatten(child, intLits, longLits);
      if (flat.laneType() == LaneType.INT || flat.laneType().isNarrow()
          || flat.laneType() == LaneType.FLOAT) {
        OptionalInt v = value(flat, ints(), nulls(), intLits);
        return v.isPresent() ? OptionalLong.of(v.getAsInt()) : OptionalLong.empty();
      }
      return longValue(flat, longs(), nulls(), longLits);
    }

    private VarkaVectorIR column(OptionalLong v, LaneType lane) {
      values.add(v.orElse(0L));
      nulls.add(v.isEmpty());
      return new ColumnRef(values.size() - 1, lane);
    }

    long[] longs() {
      long[] out = new long[values.size()];
      for (int c = 0; c < out.length; c++) {
        out[c] = values.get(c);
      }
      return out;
    }

    int[] ints() {
      int[] out = new int[values.size()];
      for (int c = 0; c < out.length; c++) {
        out[c] = (int) (long) values.get(c);
      }
      return out;
    }

    boolean[] nulls() {
      boolean[] out = new boolean[nulls.size()];
      for (int c = 0; c < out.length; c++) {
        out[c] = nulls.get(c);
      }
      return out;
    }
  }

  /**
   * Java's primitive cast of a value of lane {@code from} to lane {@code to}, over the bits a row
   * of both lanes holds: an int sign-extended, a long, a float's bits sign-extended, a double's
   * bits; the answer in the same form. The definition of {@link ConvertLane}, JLS 5.1.2 and
   * 5.1.3, written as the casts themselves rather than as any lowering of them.
   */
  static long convert(LaneType from, LaneType to, long bits) {
    return switch (from) {
      case INT -> fromNumber(to, (int) bits);
      case LONG -> fromNumber(to, bits);
      case FLOAT -> fromFloat(to, Float.intBitsToFloat((int) bits));
      case DOUBLE -> fromDouble(to, Double.longBitsToDouble(bits));
      case BYTE, SHORT -> throw new IllegalArgumentException("a narrow conversion source: " + from);
    };
  }

  private static long fromNumber(LaneType to, long v) {
    return switch (to) {
      case FLOAT -> Float.floatToRawIntBits((float) v);
      case DOUBLE -> Double.doubleToRawLongBits((double) v);
      case INT, LONG, BYTE, SHORT ->
          throw new IllegalArgumentException("an integral pair is not a conversion: " + to);
    };
  }

  private static long fromFloat(LaneType to, float v) {
    return switch (to) {
      case INT -> (int) v;
      case LONG -> (long) v;
      case DOUBLE -> Double.doubleToRawLongBits((double) v);
      case FLOAT, BYTE, SHORT -> throw new IllegalArgumentException("float to " + to);
    };
  }

  private static long fromDouble(LaneType to, double v) {
    return switch (to) {
      case INT -> (int) v;
      case LONG -> (long) v;
      case FLOAT -> Float.floatToRawIntBits((float) v);
      case DOUBLE, BYTE, SHORT -> throw new IllegalArgumentException("double to " + to);
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Shared rules.
  // ---------------------------------------------------------------------------------------------

  private interface IntFn {
    int apply(int v);
  }

  /** {@code f} of the child's value, null where the child is. */
  private static OptionalInt map(VarkaVectorIR child, int[] row, boolean[] isNull, int[] lits,
      IntFn f) {
    var v = value(child, row, isNull, lits);
    return v.isEmpty() ? v : OptionalInt.of(f.apply(v.getAsInt()));
  }

  /** {@code v} as a store to {@code target} keeps it, sign-extended: its truncation (VARKA-329). */
  static int narrow(VarkaVectorIR.LaneType target, int v) {
    return switch (target) {
      case BYTE -> (byte) v;
      case SHORT -> (short) v;
      case INT, LONG, FLOAT, DOUBLE -> v;
    };
  }

  /**
   * An int-lane hash step by Spark's {@code Murmur3_x86_32}: {@code hashInt}, or {@code hashLong}
   * for a high half over its low half, the pair the compiler builds for a 64-bit word, a null
   * word answering the seed as Spark skips a null child. A half alone has no Spark primitive to
   * answer it, nor a pair whose halves differ in validity, so the reference refuses them.
   */
  private static OptionalInt murmur3(HashStep n, int[] row, boolean[] isNull, int[] lits) {
    return switch (n.mix()) {
      case MURMUR3_INT -> {
        OptionalInt h = value(n.seed(), row, isNull, lits);
        OptionalInt w = value(n.word(), row, isNull, lits);
        yield h.isEmpty() || w.isEmpty() ? h
            : OptionalInt.of(Murmur3_x86_32.hashInt(w.getAsInt(), h.getAsInt()));
      }
      case MURMUR3_HIGH -> {
        if (!(n.seed() instanceof HashStep low) || low.mix() != HashMix.MURMUR3_LOW) {
          throw new IllegalArgumentException(
              "a Murmur3 high half over no low half: " + VarkaVectorIR.canonical(n));
        }
        OptionalInt h = value(low.seed(), row, isNull, lits);
        OptionalInt lo = value(low.word(), row, isNull, lits);
        OptionalInt hi = value(n.word(), row, isNull, lits);
        if (lo.isPresent() != hi.isPresent()) {
          throw new IllegalArgumentException("the halves of one word differ in validity: "
              + VarkaVectorIR.canonical(n));
        }
        yield h.isEmpty() || lo.isEmpty() ? h
            : OptionalInt.of(Murmur3_x86_32.hashLong(((long) hi.getAsInt() << 32)
                | (lo.getAsInt() & 0xFFFFFFFFL), h.getAsInt()));
      }
      case MURMUR3_LOW -> throw new IllegalArgumentException(
          "a Murmur3 low half outside hashLong's pair: " + VarkaVectorIR.canonical(n));
      case XXH64_INT, XXH64_LONG -> throw new IllegalArgumentException(
          "an XXH64 step is a long-lane node: " + n);
    };
  }

  /** {@code f} of two operands, left first; null where either is, the right not evaluated past
   *  a null left. */
  private static OptionalInt both(VarkaVectorIR left, VarkaVectorIR right, int[] row,
      boolean[] isNull, int[] lits, IntBinaryOperator f) {
    var l = value(left, row, isNull, lits);
    if (l.isEmpty()) {
      return l;
    }
    var r = value(right, row, isNull, lits);
    return r.isEmpty() ? r : OptionalInt.of(f.applyAsInt(l.getAsInt(), r.getAsInt()));
  }

  /** {@code greatest}/{@code least}: a null operand is skipped, both null is null. */
  private static OptionalInt pick(OptionalInt a, OptionalInt b, IntBinaryOperator op) {
    if (a.isPresent() && b.isPresent()) {
      return OptionalInt.of(op.applyAsInt(a.getAsInt(), b.getAsInt()));
    }
    return a.isPresent() ? a : b;
  }

  private static OptionalLong pick(OptionalLong a, OptionalLong b, LongBinaryOperator op) {
    if (a.isPresent() && b.isPresent()) {
      return OptionalLong.of(op.applyAsLong(a.getAsLong(), b.getAsLong()));
    }
    return a.isPresent() ? a : b;
  }

  /** The 128-bit value two words hold read unsigned: {@code hi * 2^64 + lo}, both unsigned. */
  private static BigInteger unsignedValue(long lo, long hi) {
    return new BigInteger(Long.toUnsignedString(hi)).shiftLeft(64)
        .add(new BigInteger(Long.toUnsignedString(lo)));
  }

  /**
   * {@code l op r} over two lane values sign-extended to a long. An unsigned member orders them
   * by {@code Long.compareUnsigned}, which is the unsigned order of the lane's own width too:
   * sign extension keeps the unsigned order of two values of one width.
   */
  private static boolean compare(CompareOp op, long l, long r) {
    return switch (op) {
      case LT -> l < r;
      case LE -> l <= r;
      case GT -> l > r;
      case GE -> l >= r;
      case EQ -> l == r;
      case ULT -> Long.compareUnsigned(l, r) < 0;
      case ULE -> Long.compareUnsigned(l, r) <= 0;
      case UGT -> Long.compareUnsigned(l, r) > 0;
      case UGE -> Long.compareUnsigned(l, r) >= 0;
      case IEEE_EQ, IEEE_LT, IEEE_LE -> throw new IllegalArgumentException("an integral lane "
          + "has no IEEE comparison: " + op);
    };
  }

  /**
   * The bare IEEE compare {@code l op r}, Java's operator: false wherever an operand is NaN, and
   * {@code -0.0 == 0.0}. A float widens to a double exactly, so one form serves both lanes.
   */
  private static boolean ieee(CompareOp op, double l, double r) {
    return switch (op) {
      case IEEE_EQ -> l == r;
      case IEEE_LT -> l < r;
      case IEEE_LE -> l <= r;
      case LT, LE, GT, GE, EQ, ULT, ULE, UGT, UGE -> throw new IllegalArgumentException(
          "not an IEEE comparison: " + op);
    };
  }

  /** {@code op} over the sign of an ordering's answer, {@code c}. */
  private static boolean ordered(CompareOp op, int c) {
    return switch (op) {
      case LT -> c < 0;
      case LE -> c <= 0;
      case GT -> c > 0;
      case GE -> c >= 0;
      case EQ -> c == 0;
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE -> throw new IllegalArgumentException(
          "an ordering's answer has no unsigned or IEEE form: " + op);
    };
  }

  /** Spark's order of two FLOAT values given by their bits: the definition, quoted. */
  private static int compareFloatBits(int a, int b) {
    return SQLOrderingUtil.compareFloats(Float.intBitsToFloat(a), Float.intBitsToFloat(b));
  }

  /** Spark's order of two DOUBLE values given by their bits. */
  private static int compareDoubleBits(long a, long b) {
    return SQLOrderingUtil.compareDoubles(Double.longBitsToDouble(a), Double.longBitsToDouble(b));
  }

  private static boolean inRanges(int v, List<Integer> bounds) {
    // The node's constructor keeps the bounds in sorted, disjoint pairs.
    for (int i = 0; i < bounds.size(); i += 2) {
      if (bounds.get(i) <= v && v <= bounds.get(i + 1)) {
        return true;
      }
    }
    return false;
  }

  private static Truth and(Truth l, Truth r) {
    if (l == Truth.FALSE || r == Truth.FALSE) {
      return Truth.FALSE;
    }
    return l == Truth.TRUE && r == Truth.TRUE ? Truth.TRUE : Truth.UNKNOWN;
  }

  private static Truth or(Truth l, Truth r) {
    if (l == Truth.TRUE || r == Truth.TRUE) {
      return Truth.TRUE;
    }
    return l == Truth.FALSE && r == Truth.FALSE ? Truth.FALSE : Truth.UNKNOWN;
  }

  private static Truth not(Truth t) {
    return switch (t) {
      case TRUE -> Truth.FALSE;
      case FALSE -> Truth.TRUE;
      case UNKNOWN -> Truth.UNKNOWN;
    };
  }
}
