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

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;

import scala.jdk.javaapi.CollectionConverters;
import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.HoursOfTime;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeTime;
import org.apache.spark.sql.catalyst.expressions.MakeTimestamp;
import org.apache.spark.sql.catalyst.expressions.MakeTimestampNTZ;
import org.apache.spark.sql.catalyst.expressions.MicrosToTimestamp;
import org.apache.spark.sql.catalyst.expressions.MillisToTimestamp;
import org.apache.spark.sql.catalyst.expressions.Minute;
import org.apache.spark.sql.catalyst.expressions.MinutesOfTime;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.SecondWithFraction;
import org.apache.spark.sql.catalyst.expressions.SecondsOfTime;
import org.apache.spark.sql.catalyst.expressions.SecondsOfTimeWithFraction;
import org.apache.spark.sql.catalyst.expressions.SecondsToTimestamp;
import org.apache.spark.sql.catalyst.expressions.SubtractTimes;
import org.apache.spark.sql.catalyst.expressions.SubtractTimestamps;
import org.apache.spark.sql.catalyst.expressions.TimeAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.TimeDiff;
import org.apache.spark.sql.catalyst.expressions.TimeFromMicros;
import org.apache.spark.sql.catalyst.expressions.TimeFromMillis;
import org.apache.spark.sql.catalyst.expressions.TimeFromSeconds;
import org.apache.spark.sql.catalyst.expressions.TimeToMicros;
import org.apache.spark.sql.catalyst.expressions.TimeToMillis;
import org.apache.spark.sql.catalyst.expressions.TimeToSeconds;
import org.apache.spark.sql.catalyst.expressions.TimeTrunc;
import org.apache.spark.sql.catalyst.expressions.TimestampAdd;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.UnixMicros;
import org.apache.spark.sql.catalyst.expressions.UnixMillis;
import org.apache.spark.sql.catalyst.expressions.UnixSeconds;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaClockTurn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.FractionalType;
import org.apache.spark.sql.types.IntegralType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.unsafe.types.UTF8String;

/**
 * The long-lane and TIME family of the compiler: the {@code bigint}, {@code TIME(p)} and
 * day-time interval leaves, the precision and unit casts that are the identity on the lane, and
 * the TIME functions, which reach the compiler as the {@code StaticInvoke} their
 * {@code RuntimeReplaceable} rewrote into and are matched by the method they invoke through
 * {@link #TIME_TARGETS}; and the {@code TIMESTAMP_NTZ} arithmetic that is long arithmetic, the
 * difference of two NTZ values, an NTZ value plus or minus a day-time interval,
 * {@code timestampadd} up to a week and {@code time_bucket} by a day-time width; and the
 * conversions between a timestamp and a count since the epoch, which read no time zone. The six
 * fields of a {@code TIMESTAMP_NTZ} are {@code VarkaMakeTimestampCompiler}'s.
 *
 * <p>{@link #arm} is the family's one entry from the chain {@code VarkaExpressionCompiler}
 * dispatches through, in the form {@code VarkaIntervalCompiler} set: a {@code switch} that tests
 * and deconstructs a node and returns the lowering as a deferred call, or {@code null} for a node
 * the family does not claim, so that asking is side-effect free. {@code compileRoot} calls
 * {@link #compileTime} directly for the functions whose int result only an output can take.
 *
 * <p>The literal and input tables are the classifier's {@link VarkaSlotTable}s.
 */
final class VarkaTimeCompiler {

  /**
   * Every {@code TIME} is a count of nanoseconds of day, which is the bound its divisions
   * state.
   */
  private static final long DAY_OF_NANOS = DateTimeConstants.NANOS_PER_DAY;

  /**
   * The longest interval {@code timeAddInterval} lowers, in microseconds, either way: the literal's
   * range check and the column's runtime guard are this one bound, so the two paths admit the same
   * intervals.
   */
  private static final long ONE_DAY_MICROS = DateTimeConstants.MICROS_PER_DAY;

  /**
   * The units of a second a {@code TIME} and an NTZ's time of day count in: the field helpers
   * divide either.
   */
  private static final long SECOND_OF_NANOS = DateTimeConstants.NANOS_PER_SECOND;
  private static final long MICROS_PER_SECOND = DateTimeConstants.MICROS_PER_SECOND;

  /**
   * The nanoseconds in each unit {@code time_diff} and {@code time_trunc} accept, spelled as
   * {@code DateTimeUtils.getNanosPerTimeUnit} and {@code parseTimeTruncLevel} spell them - the
   * same five names, and nothing coarser than an hour, because a {@code TIME} has no day.
   */
  static final Map<String, Long> NANOS_PER_TIME_UNIT = Map.of(
      "MICROSECOND", DateTimeConstants.NANOS_PER_MICROS,
      "MILLISECOND", DateTimeConstants.NANOS_PER_MILLIS,
      "SECOND", DateTimeConstants.NANOS_PER_SECOND,
      "MINUTE", DateTimeConstants.NANOS_PER_SECOND * DateTimeConstants.SECONDS_PER_MINUTE,
      "HOUR", DateTimeConstants.NANOS_PER_SECOND * DateTimeConstants.SECONDS_PER_MINUTE
          * DateTimeConstants.MINUTES_PER_HOUR);

  /**
   * The microseconds in each {@code timestampadd} unit this family lowers, the units Spark's
   * {@code DateTimeUtils.timestampAdd} adds as a day-time amount, spelled as it matches them after
   * upper-casing. The month units are the calendar family's ({@code VarkaChronoCompiler}).
   */
  private static final Map<String, Long> MICROS_PER_TIMESTAMPADD_UNIT = Map.of(
      "MICROSECOND", 1L,
      "MILLISECOND", DateTimeConstants.MICROS_PER_MILLIS,
      "SECOND", DateTimeConstants.MICROS_PER_SECOND,
      "MINUTE", DateTimeConstants.MICROS_PER_MINUTE,
      "HOUR", DateTimeConstants.MICROS_PER_HOUR,
      "DAY", DateTimeConstants.MICROS_PER_DAY,
      "DAYOFYEAR", DateTimeConstants.MICROS_PER_DAY,
      "WEEK", DateTimeConstants.MICROS_PER_DAY * DateTimeConstants.DAYS_PER_WEEK);

  /**
   * The widest {@code time_bucket} width the windowed arm takes ({@link #bucketStart}): its window
   * of differences, {@code 2^52 - b} either side of the origin, is then at least {@code 2^51}
   * microseconds, about 71 years. A wider width that neither divides a day nor is whole days
   * declines.
   */
  static final long BUCKET_WINDOW_MAX_WIDTH = 1L << 51;

  /**
   * The least and the greatest seconds of {@code time_from_seconds} over a floating value that
   * Spark answers: {@code -5.0E-7} and {@code 86399.9999995}, a half microsecond below zero and
   * below the day's end, round out of the day, and the doubles beside them round into it.
   */
  static final double TIME_SECONDS_LO = Math.nextUp(-5.0E-7);
  static final double TIME_SECONDS_HI = Math.nextDown(86399.9999995);

  /** {@code 1.5 * 2^52}: a sum with it of magnitude below {@code 2^51} is rounded to a whole. */
  private static final double ROUND_SHIFT = 0x1.8p52;

  static final String NULL_BUCKET_REASON = "time_bucket's width or origin folds to null or raises";

  /**
   * One past {@code -floorDiv(Long.MIN_VALUE, D)}, the magnitude of the day of every long count
   * of microseconds: the floor division by a day leaves a quotient in
   * {@code [-106,751,992, 106,751,991]}.
   */
  private static final long DAY_QUOTIENT_MAGNITUDE =
      -Math.floorDiv(Long.MIN_VALUE, DateTimeConstants.MICROS_PER_DAY) + 1;

  /** The class a {@code TIME} function's replacement invokes, and the method it calls. */
  private record TimeTarget(Class<?> owner, String function) {
  }

  /**
   * Every {@code TIME} expression Spark has, keyed by the {@code StaticInvoke} it actually
   * arrives as.
   *
   * <p>None of them reaches this compiler under its own class name. All fifteen, and
   * {@code make_timestamp_ntz(date, time)} beside them, are {@code RuntimeReplaceable} and rewrite
   * themselves into a {@code StaticInvoke} on {@code DateTimeUtils} before physical planning,
   * so an arm matching {@code HoursOfTime} would never fire in a real query - the optimizer's
   * {@code ReplaceExpressions} has long since run.
   *
   * <p>The key is not written down. Each expression is constructed once here and asked for its
   * own {@code replacement}, and the owner and function name are read off that. Both sides
   * therefore move together: if upstream renames {@code getHoursOfTime}, this table renames with
   * it, where a hardcoded string would have stopped matching silently and left nothing behind but
   * a benchmark that got slower. {@code VARKA-102.md} 2.1 is the argument;
   * {@code VarkaExpressionCompilerSuite} is the check that the table still describes what Spark
   * produces for real SQL.
   *
   * <p>A replacement that stops being a {@code StaticInvoke} fails here, at class
   * initialisation, rather than disappearing from the table unnoticed.
   */
  private static final Map<TimeTarget, String> TIME_TARGETS = timeTargets();

  private VarkaTimeCompiler() {
  }

  /** Microseconds in one unit of a day-time interval's end field. */
  static long unitMicros(byte endField) {
    if (endField == DayTimeIntervalType.DAY()) {
      return DateTimeConstants.MICROS_PER_DAY;
    }
    if (endField == DayTimeIntervalType.HOUR()) {
      return DateTimeConstants.MICROS_PER_HOUR;
    }
    if (endField == DayTimeIntervalType.MINUTE()) {
      return DateTimeConstants.MICROS_PER_MINUTE;
    }
    if (endField == DayTimeIntervalType.SECOND()) {
      return DateTimeConstants.MICROS_PER_SECOND;
    }
    throw VarkaErrors.illegalArgument("not a day-time interval field: " + endField);
  }

  /**
   * {@code micros - micros % unit}, Java's remainder, over every long: the day-time interval cast
   * to a DAY, HOUR or MINUTE end ({@code SparkIntervalUtils.durationToMicros}), which no value
   * and no mode can fail. With {@code q} the whole days and {@code r = micros - q * D} the rest,
   * under a day in magnitude and of the count's sign, it is {@code q * D}, and for a unit that
   * divides a day {@code q * D + (r / unit) * unit}. Each product and the sum are at most the
   * count in magnitude, so nothing wraps ({@code long_divide.smt2}).
   */
  private static VarkaVectorIR truncatedTo(VarkaVectorIR micros, long unit, DeclineSink sink) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    VarkaVectorIR days = new IntArith(IntOp.MUL, Overflow.WRAP,
        VarkaNodeCompiler.wholeUnitsOf(micros, day, sink), sink.longSlot(day));
    if (unit == day) {
      return days;
    }
    VarkaVectorIR rest = new IntArith(IntOp.SUB, Overflow.WRAP, micros, days);
    return new IntArith(IntOp.ADD, Overflow.WRAP, days, new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(rest, unit, day), sink.longSlot(unit)));
  }

  /**
   * {@code CAST(dt AS BIGINT)}; see the arm in {@link #arm}. {@code quotientIsResult} is false
   * when a narrower target's cast reads this quotient and range-checks it
   * ({@code VarkaIntervalCastCompiler.toIntegral}): {@link VarkaTwoLaneForms} names the narrower
   * targets that decline at two long lanes, and only the BIGINT target declines here.
   */
  static Optional<VarkaVectorIR> dayTimeToLong(
      Cast c,
      DayTimeIntervalType from,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink,
      boolean quotientIsResult) {
    long unit = unitMicros(from.endField());
    return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink).flatMap(x -> {
      if (x.laneType() != LaneType.LONG) {
        return sink.decline("a day-time interval operand that is not on the long lane", c);
      }
      if (unit == DateTimeConstants.MICROS_PER_DAY) {
        return Optional.of(VarkaNodeCompiler.truncDivLong(x, unit, sink));
      }
      // A sub-day end field guards its dividend to 2^52 microseconds before the constant
      // division, and that guard's mask on the 64-bit lane runs the Vector API's Java fallback
      // at two lanes: the form ran slower than the row path there, 0.60x and 0.50x, while the
      // same division at four lanes reads 5.30x and 6.10x (VARKA-729). The DAY end keeps only the
      // exact division, whose lowering measured a win there (VARKA-709).
      if (quotientIsResult && sink.declinesTwoLaneChecks()) {
        return sink.decline(VarkaKernelPlan.TWO_LANE_DAY_TIME_CAST_REASON, c);
      }
      long bound = ConstDivide.EXACT_DIVIDEND_BOUND;
      return Optional.of((VarkaVectorIR) new ConstDivide(
          new GuardedRange(x, -(bound - 1), bound - 1), unit, bound));
    });
  }

  /**
   * The arm that claims {@code e}, or {@code null}: the long-lane and TIME arms of
   * {@code compileNode}, in their original order - the leaves and casts, and the
   * {@code StaticInvoke} of a TIME function.
   */
  static VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      // The long lane's column leaf: a `bigint`, a `TIME(p)`, a day-time interval, a
      // `TIMESTAMP_NTZ` and a `TIMESTAMP` are one eight-byte lane, holding the value, nanoseconds
      // of day, microseconds, and microseconds since the epoch for the two timestamps (VARKA-29,
      // VARKA-338, VARKA-656). As with the interval leaf, Spark's own typing decides where such a
      // value may appear - never in a date or an int position - so the leaf cannot put one there,
      // and the IR's constructors refuse a tree that mixes it with the int lane anyway.
      // A decimal column is never a long column, whatever lane the registry gives it
      // (VARKA-347): its sixteen-byte slots are read by its own leaf, with the check Spark's
      // reader makes. Under a comparison or a null test and as a decimal output, a decimal
      // value - the column, a rescale, a negation, abs, a choice or a pick over it (VARKA-348),
      // a sum, a difference or a product (VARKA-349) - is built by VarkaDecimalCompiler, so a
      // decimal column reaching here declines, ahead of the long column's arm below, which would
      // read the slots as eight-byte longs: with the registry's reason where it has one (a
      // precision or scale off the lane), and otherwise as the operand of a cast to an integral
      // or a floating type, rows 350 and 366. Above 18 digits the value is two words
      // (VARKA-359), whose operators beyond the comparisons and null tests are later rows'.
      case BoundReference br when br.dataType() instanceof DecimalType d ->
          () -> sink.decline(VarkaTypes.declineReason(d).orElse("a " + d.simpleString()
              + " column as a value: "
              + (d.precision() > VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION
                  ? "its comparisons, null tests, negation, abs and choices fuse, as a "
                      + "decimal output too; its +, - and * are rows 360 to 363"
                  : "its comparisons, null tests, the values they read and a decimal output "
                      + "of them fuse, +, - and * among them")
              + ", its casts to other types rows 350 and 366"), br);
      case BoundReference br
          when VarkaTypes.lane(br.dataType()).orElse(null) == LaneType.LONG ->
          () -> Optional.of(VarkaNodeCompiler.columnRef(br, inputs, LaneType.LONG));
      // The long lane's literals, beside the int ones: the value is already the long the lane
      // holds, so `l > 5000000000`, `t < TIME'12:00'` and `dt > INTERVAL '1' DAY` take a slot.
      case Literal l when l.value() instanceof Long
          && VarkaTypes.lane(l.dataType()).orElse(null) == LaneType.LONG ->
          () -> Optional.of(sink.longSlot((Long) l.value()));
      // TIME's precision cast. A `TIME(p)` value is stored truncated to `p` digits and
      // `Cast.castToTime` truncates again to the target precision, so a cast to an equal or wider
      // precision - the one type coercion inserts when two precisions meet in a comparison -
      // returns its operand unchanged and compiles to the child, as the year-month MONTH relabel
      // does in the interval family. A lower precision drops digits, and no mode can fail.
      case Cast c when c.dataType() instanceof TimeType to
          && c.child().dataType() instanceof TimeType from
          && to.precision() >= from.precision() ->
          () -> VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
      // Rounding down to more digits and then to fewer is rounding down to the fewer, whatever
      // the first cast reads, so a cast of a cast is one cast. Over a timestamp that saves a
      // division, and `timeOfLocal` makes its refusal at two long lanes.
      case Cast c when c.dataType() instanceof TimeType to
          && c.child() instanceof Cast inner && inner.dataType() instanceof TimeType ->
          () -> VarkaNodeCompiler.compileNode(
              new Cast(inner.child(), to, inner.timeZoneId(), inner.evalMode()),
              inputs, literals, sink);
      // One division, as `time_to_millis` has, so no refusal at two long lanes.
      case Cast c when c.dataType() instanceof TimeType to
          && c.child().dataType() instanceof TimeType ->
          () -> longOperand(c.child(), inputs, literals, sink)
              .map(t -> truncateTime(t, to, sink));
      // The day-time interval's unit relabel, the twin of the year-month MONTH arm: type
      // coercion casts `INTERVAL '0' SECOND` to the column's DAY TO SECOND before comparing, and
      // `castToDayTimeInterval` keeps the microseconds whole for a SECOND end field
      // (`SparkIntervalUtils.durationToMicros`), so the cast is the child, as a cast to the
      // operand's own type is, whatever its end field.
      case Cast c when c.dataType() instanceof DayTimeIntervalType to
          && c.child().dataType() instanceof DayTimeIntervalType from
          && (to.endField() == DayTimeIntervalType.SECOND() || to.equals(from)) ->
          () -> VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
      // Any other DAY, HOUR or MINUTE end truncates to that unit, from a finer end field and from
      // a coarser one alike, since a stored count need not be whole units of its own type.
      case Cast c when c.dataType() instanceof DayTimeIntervalType to
          && c.child().dataType() instanceof DayTimeIntervalType ->
          () -> to.endField() != DayTimeIntervalType.DAY() && sink.declinesTwoLaneChecks()
              ? sink.decline(VarkaKernelPlan.TWO_LANE_DAY_TIME_TRUNCATE_REASON, c)
              : VarkaIntervalCompiler.dayTimeOperand(
                  c.child(), "the cast interval", inputs, literals, sink)
                  .map(x -> truncatedTo(x, unitMicros(to.endField()), sink));
      // `CAST(dt AS BIGINT)`: the day-time interval's whole units, `v / unit` for the end field's
      // unit over Java's truncating `/` (`IntervalUtils.dayTimeIntervalToLong`). It cannot fail in
      // any mode, so LEGACY, ANSI and TRY are one kernel. A DAY end is the exact division over
      // every long (`truncDivLong`); a coarser unit has no exact full-range form, so its dividend
      // is guarded to |v| < 2^52 microseconds (about 142 years) and a batch holding a longer
      // interval goes to the row engine, which divides it (`VARKA-332.md` 2.4). That guard on
      // the long lane runs the Vector API's Java fallback at two lanes, where the cast was
      // measured slower than the row path, so the sub-day forms decline there (VARKA-729).
      case Cast c when c.dataType().equals(DataTypes.LongType)
          && c.child().dataType() instanceof DayTimeIntervalType from ->
          () -> dayTimeToLong(c, from, inputs, literals, sink, true);
      // The other casts between a day-time interval and an integral type: any of them to one,
      // and one to TINYINT, SMALLINT or INT, the quotient above range-checked (VARKA-332).
      case Cast c when VarkaIntervalCastCompiler.claims(c)
          && (c.dataType() instanceof DayTimeIntervalType
              || c.child().dataType() instanceof DayTimeIntervalType) ->
          () -> VarkaIntervalCastCompiler.compile(c, inputs, literals, sink);
      // A TIME expression, which arrives as the StaticInvoke its RuntimeReplaceable rewrote
      // itself into (see `TIME_TARGETS`). The lowered ones are matched by the method they
      // invoke; the rest decline by name through the same table.
      case StaticInvoke si when isTimeTarget(si) ->
          () -> compileTime(si, inputs, literals, sink);
      // TIMESTAMP_NTZ arithmetic (VARKA-339). Spark reads an NTZ value at UTC, where a day is
      // always 86,400 seconds, so `ntz - ntz` is `subtractExact` of the two counts and
      // `ntz + dt` is `addExact`, in every evaluation mode: the checked long add and subtract
      // compute them, and a batch with a lane that overflows goes to the row engine, which
      // raises Spark's error on the row. The legacy CalendarInterval difference is a type no
      // kernel carries. A zoned TIMESTAMP computes these in the session time zone, so these arms
      // ask for NTZ operands, and VarkaZoneCompiler has the zoned forms.
      case SubtractTimestamps s when VarkaTypes.isNtz(s.left().dataType())
          && VarkaTypes.isNtz(s.right().dataType()) ->
          () -> s.legacyInterval()
              ? sink.decline("legacy CalendarInterval subtraction of two timestamps", s)
              : ntzDifference(s, inputs, literals, sink);
      case TimestampAddInterval a when VarkaTypes.isNtz(a.start().dataType())
          && a.interval().dataType() instanceof DayTimeIntervalType ->
          () -> plusInterval(a, inputs, literals, sink);
      // `timestampadd` up to a week over an NTZ value: the quantity times the unit, added. The
      // month units are the calendar family's arm; every other unit, NANOSECOND and an unknown
      // one among them, is this arm's.
      case TimestampAdd n when VarkaTypes.isNtz(n.timestamp().dataType())
          && !VarkaChronoCompiler.isMonthUnit(n.unit()) ->
          () -> timestampAdd(n, inputs, literals, sink);
      // `time_bucket` over an NTZ value by a day-time width: the start of the bucket its count
      // falls in, by long arithmetic at UTC, the raise points Spark's checked. A year-month width
      // is the calendar family's arm.
      case TimeBucket tb when VarkaTypes.isNtz(tb.ts().dataType())
          && tb.bucketSize().dataType() instanceof DayTimeIntervalType ->
          () -> timeBucket(tb, inputs, literals, sink);
      // The time of day of a TIMESTAMP_NTZ (VARKA-340): the count read at UTC, so the fields are
      // the TIME lowerings over the microsecond of the day. The analyzer fills in the session
      // zone these expressions carry, and an NTZ value does not read it.
      case Hour h when VarkaTypes.isNtz(h.child().dataType()) ->
          () -> longOperand(h.child(), inputs, literals, sink).map(t -> hourOfLocal(t, sink));
      case Minute m when VarkaTypes.isNtz(m.child().dataType()) ->
          () -> declinesMinute(sink) ? sink.decline(VarkaKernelPlan.TWO_LANE_MINUTE_REASON, m)
              : longOperand(m.child(), inputs, literals, sink).map(t -> minuteOfLocal(t, sink));
      case Second s when VarkaTypes.isNtz(s.child().dataType()) ->
          () -> declinesMinute(sink) ? sink.decline(VarkaKernelPlan.TWO_LANE_MINUTE_REASON, s)
              : longOperand(s.child(), inputs, literals, sink).map(t -> secondOfLocal(t, sink));
      // The decimal compiler lowers it, as an output or a decimal operand, without passing here.
      case SecondWithFraction s when VarkaTypes.isNtz(s.child().dataType()) ->
          () -> sink.decline(VarkaZoneCompiler.FRACTION_REASON, s);
      case Cast c when c.dataType() instanceof TimeType to
          && VarkaTypes.isNtz(c.child().dataType()) ->
          () -> ntzToTime(c, to, inputs, literals, sink);
      // The six fields of a TIMESTAMP_NTZ. Those of a TIMESTAMP need a zone.
      case MakeTimestamp m when VarkaTypes.isNtz(m.dataType()) ->
          () -> VarkaMakeTimestampCompiler.ntz(m, inputs, literals, sink);
      // CAST(ts AS TINYINT | SMALLINT | INT | BIGINT): the whole seconds since the epoch, which
      // no time zone moves.
      case Cast c when VarkaTypes.isLtz(c.child().dataType())
          && c.dataType() instanceof IntegralType ->
          () -> instantToIntegral(c, inputs, literals, sink);
      // CAST(<integral> AS TIMESTAMP): the seconds since the epoch in microseconds.
      case Cast c when VarkaTypes.isLtz(c.dataType())
          && c.child().dataType() instanceof IntegralType ->
          () -> integralToInstant(c, inputs, literals, sink);
      // CAST(time AS TIMESTAMP_NTZ) takes its date from CURRENT_DATE. The optimizer's
      // ComputeCurrentTime rewrites it to `make_timestamp_ntz(<the query's date>, time)` before
      // a plan reaches Varka, which the StaticInvoke arm above lowers; a cast left unrewritten
      // reads the clock on every evaluation, which no kernel does (VARKA-340).
      case Cast c when c.child().dataType() instanceof TimeType
          && VarkaTypes.isNtz(c.dataType()) ->
          () -> sink.decline("CAST(time AS TIMESTAMP_NTZ) not rewritten by ComputeCurrentTime "
              + "reads the current date on every evaluation", c);
      // CAST(time AS TINYINT | SMALLINT | INT | BIGINT): the whole seconds of the day.
      case Cast c when c.child().dataType() instanceof TimeType
          && c.dataType() instanceof IntegralType ->
          () -> timeToIntegral(c, inputs, literals, sink);
      // The conversions with the epoch. A timestamp is its microseconds since the epoch in every
      // zone, so none of these reads one, and the two micros forms are their operand. The unix_
      // functions take a TIMESTAMP_NTZ too, whose count they convert as they do a TIMESTAMP's.
      // A DECIMAL count reaches no arm and declines by VarkaZonedDeclines' text.
      case SecondsToTimestamp s when s.child().dataType() instanceof IntegralType ->
          () -> instantOfUnits(s, s.child(), MICROS_PER_SECOND, inputs, literals, sink);
      case SecondsToTimestamp s when s.child().dataType() instanceof FractionalType
          && !(s.child().dataType() instanceof DecimalType) ->
          () -> instantOfFloatingSeconds(s, inputs, literals, sink);
      case MillisToTimestamp m -> () -> instantOfUnits(
          m, m.child(), DateTimeConstants.MICROS_PER_MILLIS, inputs, literals, sink);
      case MicrosToTimestamp m -> () -> longCount(m.child(), inputs, literals, sink);
      case UnixSeconds u when countsMicros(u.child().dataType()) ->
          () -> unitsOfInstant(u, u.child(), MICROS_PER_SECOND, inputs, literals, sink);
      case UnixMillis u when countsMicros(u.child().dataType()) -> () -> unitsOfInstant(
          u, u.child(), DateTimeConstants.MICROS_PER_MILLIS, inputs, literals, sink);
      case UnixMicros u when countsMicros(u.child().dataType()) ->
          () -> longOperand(u.child(), inputs, literals, sink);
      default -> null;
    };
  }

  /**
   * The hour of the day of a count of the day in units of which {@code perSecond} make a second,
   * under {@code day}: one division. A {@code TIME} counts nanoseconds, an NTZ's time of day
   * microseconds.
   */
  private static VarkaVectorIR hourOf(VarkaVectorIR ofDay, long perSecond, long day) {
    return new NarrowLane(new ConstDivide(ofDay, perSecond * DateTimeConstants.SECONDS_PER_HOUR,
        day));
  }

  /** The minute of the hour: a division and the remainder of a further one by sixty. */
  private static VarkaVectorIR minuteOf(
      VarkaVectorIR ofDay, long perSecond, long day, DeclineSink sink) {
    return new NarrowLane(remainderOfSixty(
        new ConstDivide(ofDay, perSecond * DateTimeConstants.SECONDS_PER_MINUTE, day), sink));
  }

  /** The second of the minute, built as the minute is. */
  private static VarkaVectorIR secondOf(
      VarkaVectorIR ofDay, long perSecond, long day, DeclineSink sink) {
    return new NarrowLane(remainderOfSixty(new ConstDivide(ofDay, perSecond, day), sink));
  }

  /**
   * The field {@code turn} names of {@code count}, an int: a fraction of a turn, or what
   * {@code divisions} builds where {@link VarkaEmitOptions#clockTurns} is off.
   */
  private static VarkaVectorIR clockField(VarkaClockTurn turn, VarkaVectorIR count,
      DeclineSink sink, Supplier<VarkaVectorIR> divisions) {
    return sink.options().clockTurns()
        ? new NarrowLane(new ClockField(count, turn)) : divisions.get();
  }

  /**
   * The hour of {@code local}, a local time in microseconds: a {@code TIMESTAMP_NTZ}'s count, or a
   * {@code TIMESTAMP} in the session time zone ({@link VarkaZoneCompiler#toLocal}).
   */
  static VarkaVectorIR hourOfLocal(VarkaVectorIR local, DeclineSink sink) {
    return clockField(VarkaClockTurn.HOUR, local, sink, () ->
        hourOf(VarkaNodeCompiler.microsOfDay(local, sink), MICROS_PER_SECOND, ONE_DAY_MICROS));
  }

  /** The minute of the hour of {@code local}, as {@link #hourOfLocal}. */
  static VarkaVectorIR minuteOfLocal(VarkaVectorIR local, DeclineSink sink) {
    return clockField(VarkaClockTurn.MINUTE, local, sink, () -> minuteOf(
        VarkaNodeCompiler.microsOfDay(local, sink), MICROS_PER_SECOND, ONE_DAY_MICROS, sink));
  }

  /** The second of the minute of {@code local}, as {@link #hourOfLocal}. */
  static VarkaVectorIR secondOfLocal(VarkaVectorIR local, DeclineSink sink) {
    return clockField(VarkaClockTurn.SECOND, local, sink, () -> secondOf(
        VarkaNodeCompiler.microsOfDay(local, sink), MICROS_PER_SECOND, ONE_DAY_MICROS, sink));
  }

  /**
   * The microseconds of the minute of {@code local}, a count of microseconds on a local clock: 0
   * to 59,999,999, the unscaled value of the {@code DECIMAL(8, 6)} that Spark's
   * {@code extract(SECOND)} of a timestamp is. A minute divides a day, so it is the remainder of
   * the time of day.
   */
  static VarkaVectorIR microsOfLocalMinute(VarkaVectorIR local, DeclineSink sink) {
    long minute = DateTimeConstants.MICROS_PER_MINUTE;
    VarkaVectorIR ofDay = VarkaNodeCompiler.microsOfDay(local, sink);
    return new IntArith(IntOp.SUB, Overflow.WRAP, ofDay, new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(ofDay, minute, ONE_DAY_MICROS), sink.longSlot(minute)));
  }

  /** {@code extract(SECOND FROM ntz)}: the count is on a local clock already. */
  static Optional<VarkaVectorIR> fractionalSecond(SecondWithFraction s, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (declinesFraction(sink)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FRACTION_REASON, s);
    }
    return longOperand(s.child(), inputs, literals, sink).map(t -> microsOfLocalMinute(t, sink));
  }

  /**
   * {@code CAST(time AS <integral>)}: Spark's {@code timeToLong}, the floor division of the
   * nanoseconds of the day by the nanoseconds of a second ({@code Cast.castToByte} and its kin).
   * The count is non-negative, so the truncating division is the floor, and its quotient is the
   * node {@code second(t)} divides by sixty where {@link VarkaEmitOptions#clockTurns} is off, and
   * then the two share it. The quotient is under 86,400:
   * a {@code BIGINT} and an {@code INT} hold every one, and the {@code INT} is a bare narrowing.
   * A {@code SMALLINT} (past 09:06:07) and a {@code TINYINT} (past 00:02:07) do not, so there
   * the quotient is range-guarded first. Spark raises {@code CAST_OVERFLOW} under ANSI and
   * answers null under {@code LEGACY} and {@code TRY}, unlike a narrowing of an integral value,
   * which keeps the low bits under {@code LEGACY}: the guard fails under ANSI and nulls
   * otherwise.
   */
  private static Optional<VarkaVectorIR> timeToIntegral(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    LaneType target = VarkaTypes.lane(c.dataType()).orElseThrow();
    return longOperand(c.child(), inputs, literals, sink).map(t -> {
      VarkaVectorIR seconds = new ConstDivide(t, DateTimeConstants.NANOS_PER_SECOND, DAY_OF_NANOS);
      if (target == LaneType.LONG) {
        return seconds;
      }
      VarkaTypes.IntegralRange range = VarkaTypes.integralRange(target);
      if (range.max() >= DateTimeConstants.SECONDS_PER_DAY - 1) {
        return new NarrowLane(seconds, target);
      }
      Overflow mode = VarkaNodeCompiler.overflowOf(c.evalMode()) == Overflow.FAIL
          ? Overflow.FAIL : Overflow.NULL;
      return new NarrowLane(new GuardedRange(seconds, range.min(), range.max(), mode), target);
    });
  }

  /**
   * {@code CAST(ts AS <integral>)}: Spark's {@code timestampToLong}, the floor division of the
   * instant's microseconds by a million ({@code Cast.castToLong} and its kin), so an instant
   * before the epoch rounds down. A {@code BIGINT} holds every quotient and cannot fail. A
   * narrower target takes the quotient under a guard of its range: past it Spark raises {@code
   * CAST_OVERFLOW} under ANSI and answers null under {@code LEGACY} and {@code TRY}, unlike a
   * narrowing of an integral value, which keeps the low bits under {@code LEGACY}. At two long
   * lanes the guarded casts decline, and the {@code BIGINT} one does without AVX512DQ.
   */
  private static Optional<VarkaVectorIR> instantToIntegral(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    LaneType target = VarkaTypes.lane(c.dataType()).orElseThrow();
    if (sink.declinesTwoLaneChecks() && (target != LaneType.LONG || conversionsFallBack(sink))) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_INSTANT_CAST_REASON, c);
    }
    return longOperand(c.child(), inputs, literals, sink).map(t -> {
      VarkaVectorIR seconds = VarkaNodeCompiler.floorDivUnit(t, MICROS_PER_SECOND, sink);
      if (target == LaneType.LONG) {
        return seconds;
      }
      VarkaTypes.IntegralRange range = VarkaTypes.integralRange(target);
      Overflow mode = VarkaNodeCompiler.overflowOf(c.evalMode()) == Overflow.FAIL
          ? Overflow.FAIL : Overflow.NULL;
      return new NarrowLane(new GuardedRange(seconds, range.min(), range.max(), mode), target);
    });
  }

  /**
   * {@code CAST(<integral> AS TIMESTAMP)}: Spark's {@code longToTimestamp}, {@code
   * TimeUnit.SECONDS.toMicros}, a product with a million that saturates at the ends of a long and
   * so fails in no mode. An {@code INT}'s product is below 2^51 and a narrower type's smaller, so
   * each is one multiply. A {@code BIGINT} past {@code Long.MAX_VALUE / 10^6} on either side takes
   * that end of the long, by two selects: a guard would send the whole batch to the row engine
   * for a value Spark answers. The selects are long-lane masks, so the {@code BIGINT} cast
   * declines at two long lanes.
   */
  private static Optional<VarkaVectorIR> integralToInstant(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    LaneType source = VarkaTypes.lane(c.child().dataType()).orElseThrow();
    if (source == LaneType.LONG && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_SECONDS_CAST_REASON, c);
    }
    return VarkaDecimalCastCompiler.integralOperand(c, source, inputs, literals, sink).map(s -> {
      VarkaVectorIR micros = new IntArith(IntOp.MUL, Overflow.WRAP, s,
          sink.longSlot(DateTimeConstants.MICROS_PER_SECOND));
      if (source != LaneType.LONG) {
        return micros;
      }
      long most = Long.MAX_VALUE / DateTimeConstants.MICROS_PER_SECOND;
      return new IfElse(new Compare(CompareOp.GT, s, sink.longSlot(most)),
          sink.longSlot(Long.MAX_VALUE),
          new IfElse(new Compare(CompareOp.LT, s, sink.longSlot(-most)),
              sink.longSlot(Long.MIN_VALUE), micros));
    });
  }

  /**
   * {@code CAST(ntz AS TIME(p))}: Spark's {@code truncateTimeToPrecision} of the nanosecond of
   * the day, which floors a non-negative count to a multiple of {@code 10^(9 - p)}. A microsecond
   * count has no digit past the sixth, so from precision 6 up it is the nanosecond itself; below,
   * the quotient and the product by the same power of ten. It cannot fail in any mode. The
   * quotient's division by a long constant ran slower than the row path at two long lanes, so a
   * truncating precision declines there (VARKA-709).
   */
  private static Optional<VarkaVectorIR> ntzToTime(
      Cast c,
      TimeType to,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return longOperand(c.child(), inputs, literals, sink)
        .flatMap(t -> timeOfLocal(
            c, to, t, VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON, sink));
  }

  /**
   * The {@code TIME(p)} that {@code whole} makes of {@code local}, a count of microseconds on a
   * local clock, as {@link #ntzToTime} has it. {@code twoLaneReason} is the caller's text for a
   * truncating precision at two long lanes.
   */
  static Optional<VarkaVectorIR> timeOfLocal(Expression whole, TimeType to, VarkaVectorIR local,
      String twoLaneReason, DeclineSink sink) {
    // The nanosecond of the day, under 2^47, so under the bound every TIME divisor is proven for.
    VarkaVectorIR n = new IntArith(IntOp.MUL, Overflow.WRAP,
        VarkaNodeCompiler.microsOfDay(local, sink),
        sink.longSlot(DateTimeConstants.NANOS_PER_MICROS));
    if (to.precision() >= TimeType.MICROS_PRECISION()) {
      return Optional.of(n);
    }
    // The truncation adds a second division by a long constant, which at two long lanes lowers
    // to the conversion form and ran slower than the row path there (VARKA-709). The untruncated
    // forms keep only the day's floor division, which measured a win there, and stay fused.
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(twoLaneReason, whole);
    }
    return Optional.of(truncateTime(n, to, sink));
  }

  /**
   * {@code time}, nanoseconds of a day, rounded down to the precision of {@code to}: Spark's
   * {@code truncateTimeToPrecision}, the quotient by a power of ten times that power. The count is
   * not negative, so truncating is rounding down, and the product is at most the count.
   */
  private static VarkaVectorIR truncateTime(VarkaVectorIR time, TimeType to, DeclineSink sink) {
    long unit = Decimal.POW_10()[TimeType.NANOS_PRECISION() - to.precision()];
    return new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(time, unit, DAY_OF_NANOS), sink.longSlot(unit));
  }

  /**
   * {@code end - start} over two NTZ values: Spark's {@code subtractTimestamps} at UTC, which is
   * {@code ChronoUnit.MICROS.between} of the two wall clocks and equals
   * {@code Math.subtractExact(end, start)}, raising exactly where it does
   * ({@code VARKA-339.md} 0, item 1). The result is a day-time interval in microseconds.
   */
  private static Optional<VarkaVectorIR> ntzDifference(
      SubtractTimestamps s,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> end = longOperand(s.left(), inputs, literals, sink);
    if (end.isEmpty()) {
      return end;
    }
    return longOperand(s.right(), inputs, literals, sink)
        .map(start -> new IntArith(IntOp.SUB, Overflow.FAIL, end.get(), start));
  }

  /**
   * {@code t + dt} over an NTZ value and a day-time interval: Spark's {@code timestampAddDayTime}
   * at UTC, which is {@code Math.addExact(t, dt)} ({@code VARKA-339.md} 0, item 1).
   *
   * <p>{@code t - dt} reaches here as {@code t + UnaryMinus(dt)}, and the negation is absorbed
   * into a checked subtraction, as {@code date_sub} absorbs its own into {@code SubDays}. Spark
   * negates an ANSI interval with {@code negateExact} in every mode, so the one interval it
   * cannot negate, {@code Long.MIN_VALUE}, raises: the guard keeps the interval inside
   * {@code negateExact}'s domain, and inside it {@code t - dt} overflows exactly where
   * {@code t + (-dt)} does. A literal interval arrives already negated, a literal the plain sum
   * takes: the optimizer's {@code ConstantFolding} folds {@code UnaryMinus} over a literal. It
   * raises at planning on the one literal it cannot negate, except in a conditional branch, where
   * it leaves the negation for this guard to send each batch the branch reads to the row engine.
   *
   * <p>A {@code TIMESTAMP} in a time zone of one offset takes this sum too.
   */
  static Optional<VarkaVectorIR> plusInterval(
      TimestampAddInterval a,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> t = longOperand(a.start(), inputs, literals, sink);
    if (t.isEmpty()) {
      return t;
    }
    if (a.interval() instanceof UnaryMinus n) {
      // The negation is the interval family's node, absorbed into the checked subtraction
      // rather than compiled, so it asks that family's switch, as the calendar's negated
      // month count does (VARKA-318).
      return VarkaNodeCompiler.inFamily(VarkaFamily.INTERVAL,
          () -> longOperand(n.child(), inputs, literals, sink)
              .map(dt -> (VarkaVectorIR) new IntArith(IntOp.SUB, Overflow.FAIL, t.get(),
                  new GuardedRange(dt, Long.MIN_VALUE + 1, Long.MAX_VALUE))),
          n, sink);
    }
    return longOperand(a.interval(), inputs, literals, sink)
        .map(dt -> new IntArith(IntOp.ADD, Overflow.FAIL, t.get(), dt));
  }

  /**
   * {@code timestampadd(unit, q, t)} over an NTZ value for a unit up to a week
   * ({@code VARKA-339.md} 2.2): Spark's {@code DateTimeUtils.timestampAdd} at UTC, which adds
   * {@code q} times the unit's {@code f} microseconds and raises {@code DATETIME_OVERFLOW} where
   * the product or the sum leaves a long, in every mode. So it is {@code t + q * f}, the sum
   * checked and the product exact under a guard on {@code q} of {@code +-floor(Long.MAX_VALUE /
   * f)}. For MILLISECOND to HOUR the guard is {@code multiplyExact}'s domain exactly (no
   * {@code f} is a power of two, so the domain is symmetric). For DAY and WEEK it is the product's:
   * Spark also narrows {@code q} to an int, and for WEEK multiplies by seven in int, but every
   * {@code q} those raise on is past the guard, whose batch goes to the row engine, which answers
   * or raises. An int quantity, widened, is inside every bound from an hour down, so it takes no
   * guard; a literal one folds to its product, or declines when it is past the bound. MICROSECOND
   * forms no product, so its quantity is the amount itself, any long, a literal as a column.
   *
   * <p>A {@code TIMESTAMP} takes this sum too, by a unit under a day and in a time zone of one
   * offset.
   */
  static Optional<VarkaVectorIR> timestampAdd(
      TimestampAdd n,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return timestampAddAmount(n, inputs, literals, sink).flatMap(amount ->
        VarkaNodeCompiler.longOperand(n.timestamp(), inputs, literals, sink)
            .map(t -> new IntArith(IntOp.ADD, Overflow.FAIL, t, amount)));
  }

  /** The microseconds that {@link #timestampAdd} adds, {@code q * f}, under its guard. */
  static Optional<VarkaVectorIR> timestampAddAmount(
      TimestampAdd n,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Long f = MICROS_PER_TIMESTAMPADD_UNIT.get(n.unit().toUpperCase(Locale.ROOT));
    if (f == null) {
      return sink.decline("timestampadd by " + n.unit() + ", not a unit of a microsecond "
          + "timestamp", n);
    }
    long bound = Long.MAX_VALUE / f;
    if (n.quantity().foldable()) {
      Optional<Long> folded = foldedQuantity(n.quantity());
      if (folded.isEmpty()) {
        return sink.decline("timestampadd's quantity folds to null or raises", n);
      }
      long q = folded.get();
      return f != 1 && (q < -bound || q > bound)
          ? sink.decline("timestampadd's literal quantity is past the range whose product by "
              + "the unit is a long", n)
          : Optional.of(sink.longSlot(q * f));
    }
    boolean widenedInt = n.quantity() instanceof Cast c
        && DataTypes.IntegerType.equals(c.child().dataType());
    return VarkaNodeCompiler.longOperand(n.quantity(), inputs, literals, sink).map(q -> {
      if (f == 1) {
        return q;
      }
      VarkaVectorIR guarded = widenedInt && bound >= -(long) Integer.MIN_VALUE ? q
          : new GuardedRange(q, -bound, bound);
      return new IntArith(IntOp.MUL, Overflow.WRAP, guarded, sink.longSlot(f));
    });
  }

  /**
   * A foldable long operand's value - a {@code timestampadd} quantity, a {@code time_bucket} width
   * or origin - or empty where it is null or its evaluation raises; the row engine then answers
   * null on every row or raises on every row it reaches, and the caller declines. Scala code may
   * raise a checked exception without declaring it, and that declines too.
   */
  static Optional<Long> foldedQuantity(Expression q) {
    try {
      return q.eval(null) instanceof Long v ? Optional.of(v) : Optional.empty();
    } catch (Throwable t) {
      if (!NonFatal.apply(t)) {
        throw t;
      }
      return Optional.empty();
    }
  }

  /**
   * {@code time_bucket(b, t, o)} by a day-time width ({@code VARKA-339.md} 2.5) over an NTZ value,
   * or over a {@code TIMESTAMP} where no day of the width depends on a time zone, as
   * {@code VarkaZoneCompiler} finds:
   * Spark's {@code timeBucketDTInterval} at UTC, the start {@code o + floorDiv(t - o, b) * b} of
   * the bucket {@code t} falls in. The width and the origin are foldable, as the analyzer requires;
   * a null one declines, as does a width the windowed arm of {@link #bucketStart} cannot take.
   */
  static Optional<VarkaVectorIR> timeBucket(
      TimeBucket tb,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Long> width = foldedQuantity(tb.bucketSize());
    Optional<Long> origin = foldedQuantity(tb.originTs());
    if (width.isEmpty() || origin.isEmpty()) {
      return sink.decline(NULL_BUCKET_REASON, tb);
    }
    long b = width.get();
    if (b <= 0) {
      return sink.decline("time_bucket by a width that is not positive", tb);
    }
    long day = DateTimeConstants.MICROS_PER_DAY;
    if (day % b != 0 && b % day != 0 && b > BUCKET_WINDOW_MAX_WIDTH) {
      return sink.decline("time_bucket by a width past 2^51 microseconds that neither divides "
          + "a day nor is whole days", tb);
    }
    if (sink.declinesTwoLaneChecks() && conversionsFallBack(sink)
        && dividesByLongConstantTwice(b)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_TIME_BUCKET_REASON, tb);
    }
    long o = origin.get();
    return VarkaNodeCompiler.longOperand(tb.ts(), inputs, literals, sink)
        .map(t -> bucketStart(t, b, o, sink));
  }

  /**
   * Whether the session's level says the long-to-double conversions a constant division lowers to
   * are not instructions: below AVX512DQ, or a level no session resolved. A host with AVX512DQ
   * resolves to level 3 at two lanes ({@code VarkaSessionEmit.resolve}), and the kernel measured
   * 1.6x ahead of the row path there, so only a host without it declines. The unknown level
   * counts, since the session resolves a fallback host at a 128-bit species to it, and that is
   * the EPYC 7763 of the measurement.
   */
  static boolean conversionsFallBack(DeclineSink sink) {
    return sink.options().convertsFallBack() || sink.options().levelUnknown();
  }

  /**
   * Whether {@code minute} and {@code second} of a timestamp decline in every time zone on this
   * host, by {@link VarkaKernelPlan#TWO_LANE_MINUTE_REASON}.
   */
  static boolean declinesMinute(DeclineSink sink) {
    return sink.declinesTwoLaneChecks() && conversionsFallBack(sink)
        && !sink.options().clockTurns() && !sink.options().halfFirstAtTwoLanes();
  }

  /**
   * Whether {@code extract(SECOND)} of a timestamp of any precision declines on this host, by
   * {@link VarkaKernelPlan#TWO_LANE_FRACTION_REASON}.
   */
  static boolean declinesFraction(DeclineSink sink) {
    return sink.declinesTwoLaneChecks() && conversionsFallBack(sink);
  }

  /**
   * Whether {@link #bucketStart} divides by a long constant twice for the width {@code b}: a
   * width that divides a day and is under it, whose remainder is the time of day (a division by
   * the day) less a division of that by {@code b}, and a width of {@code n > 1} whole days, whose
   * count of days is divided by the day and then by {@code n}. A day itself divides once and a
   * microsecond not at all; the windowed widths divide once, behind a range guard. Two such
   * divisions are the pattern VARKA-709 and VARKA-710 decline at two long lanes, and 15 minutes
   * measured 0.60x of the row path there (VARKA-790), where the conversions fall back.
   */
  private static boolean dividesByLongConstantTwice(long b) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    return (b > 1 && b < day && day % b == 0) || (b > day && b % day == 0);
  }

  /**
   * The start of the bucket of width {@code b} from origin {@code o} that the count {@code t}
   * falls in, raising where Spark's {@code timeBucketFromTimestampDTInterval} raises. Spark
   * computes {@code diff = subtractExact(t, o)},
   * {@code k = floorDiv(diff, b)}, then {@code kb = multiplyExact(k, b)} and
   * {@code addExact(o, kb)}; for {@code b} of a day or more it also evaluates the next bucket's
   * start, {@code o + multiplyExact(k + 1, b)}, so it raises where that leaves the long. Here
   * every arm computes the remainder {@code r = floorMod(diff, b)}, and {@code kb} is
   * {@code diff - r}, whose checked subtraction overflows exactly where
   * {@code multiplyExact(k, b)} does, since it is the same product, and the start {@code o + kb}
   * is checked. The next bucket's start leaves the long exactly where {@code k} passes the
   * greatest index whose next start is a long, which is where {@code t} reaches that index's next
   * start, a constant of {@code o} and {@code b}: a guard on {@code t} ({@link #bucketGuard}).
   * The arms differ in {@code r}:
   *
   * <ul>
   *   <li>{@code b} divides a day: {@code r1 = floorMod(diff, D)}, the time of day
   *       ({@code microsOfDay}), then {@code r1 - (r1 / b) * b}, a truncating division of a
   *       value in {@code [0, D)}. Exact over every long, since {@code floorMod(x, b) =
   *       floorMod(floorMod(x, D), b)} where {@code b} divides {@code D}.</li>
   *   <li>{@code b} is {@code n} whole days: {@code k = floorDiv(floorDiv(diff, D), n)} by the
   *       day's division and one bounded division, and {@code r = diff - k * b} in wrapping
   *       arithmetic, which is exact, the true remainder being a long in {@code [0, b)}.</li>
   *   <li>any other width: {@code t} guarded to {@code +-(2^52 - b)} of the origin, one bounded
   *       floor division of the difference by {@code b}, and {@code r = diff - k * b}. A batch
   *       with a count past the window, about 142 years less a width either side of the origin,
   *       goes to the row engine.</li>
   * </ul>
   */
  private static VarkaVectorIR bucketStart(VarkaVectorIR t, long b, long o, DeclineSink sink) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    boolean windowed = day % b != 0 && b % day != 0;
    CountRange guard = bucketGuard(b, o, windowed);
    VarkaVectorIR held = guard.lo() == Long.MIN_VALUE && guard.hi() == Long.MAX_VALUE ? t
        : new GuardedRange(t, guard.lo(), guard.hi());
    VarkaVectorIR diff = o == 0 ? held
        : new IntArith(IntOp.SUB, Overflow.FAIL, held, sink.longSlot(o));
    VarkaVectorIR kb;
    if (b == 1) {
      kb = diff;
    } else {
      VarkaVectorIR r;
      if (b < day && day % b == 0) {
        VarkaVectorIR r1 = VarkaNodeCompiler.microsOfDay(diff, sink);
        r = new IntArith(IntOp.SUB, Overflow.WRAP, r1, new IntArith(IntOp.MUL, Overflow.WRAP,
            new ConstDivide(r1, b, day), sink.longSlot(b)));
      } else if (b == day) {
        r = VarkaNodeCompiler.microsOfDay(diff, sink);
      } else {
        VarkaVectorIR k;
        if (windowed) {
          k = floorDivBounded(diff, b, ConstDivide.EXACT_DIVIDEND_BOUND, sink);
        } else {
          long n = b / day;
          k = floorDivBounded(VarkaNodeCompiler.floorDivLong(diff, day, sink), n,
              DAY_QUOTIENT_MAGNITUDE + n - 1, sink);
        }
        r = new IntArith(IntOp.SUB, Overflow.WRAP, diff,
            new IntArith(IntOp.MUL, Overflow.WRAP, k, sink.longSlot(b)));
      }
      kb = new IntArith(IntOp.SUB, Overflow.FAIL, diff, r);
    }
    return o == 0 ? kb : new IntArith(IntOp.ADD, Overflow.FAIL, sink.longSlot(o), kb);
  }

  /**
   * The counts a bucket's guard admits: for a windowed width those within
   * {@code 2^52 - b} of the origin, and for a width of a day or more those below the first
   * bucket whose next start leaves the long. That bucket's index is one past
   * {@code kmax = min(floorDiv(Long.MAX_VALUE - b, b), floorDiv(Long.MAX_VALUE - b - o, b))},
   * the greatest {@code k} with both {@code (k + 1) * b} and {@code o + (k + 1) * b} a long, so
   * the counts that reach it are those from {@code o + (kmax + 1) * b} up. The whole long range
   * where neither applies. The range is never empty: {@code kmax} is at least -1, since
   * {@code Long.MAX_VALUE - b - o >= -b}, so {@code hi >= o - 1}, and {@code lo} is below the
   * origin unless the origin is the least long, whose {@code kmax} is at least 0.
   */
  private static CountRange bucketGuard(long b, long o, boolean windowed) {
    var lo = BigInteger.valueOf(Long.MIN_VALUE);
    var hi = BigInteger.valueOf(Long.MAX_VALUE);
    var width = BigInteger.valueOf(b);
    var origin = BigInteger.valueOf(o);
    if (windowed) {
      var window = BigInteger.valueOf(ConstDivide.EXACT_DIVIDEND_BOUND - b);
      lo = lo.max(origin.subtract(window));
      hi = hi.min(origin.add(window));
    }
    if (b >= DateTimeConstants.MICROS_PER_DAY) {
      var top = BigInteger.valueOf(Long.MAX_VALUE - b);
      BigInteger kmax = floorDiv(top, width).min(floorDiv(top.subtract(origin), width));
      hi = hi.min(origin.add(kmax.add(BigInteger.ONE).multiply(width)).subtract(BigInteger.ONE));
    }
    return new CountRange(lo.longValueExact(), hi.longValueExact());
  }

  /** The counts {@code [lo, hi]} a {@code time_bucket} guard admits, never empty. */
  private record CountRange(long lo, long hi) {
    CountRange {
      if (lo > hi) {
        throw VarkaErrors.illegalArgument("an empty time_bucket guard [" + lo + ", " + hi + "]");
      }
    }
  }

  private static BigInteger floorDiv(BigInteger x, BigInteger y) {
    BigInteger[] qr = x.divideAndRemainder(y);
    return qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0];
  }

  /**
   * {@code Math.floorDiv(x, divisor)} for a positive divisor and a dividend whose magnitude is
   * under {@code bound - divisor + 1}: a negative {@code x} is moved down by
   * {@code divisor - 1}, so that the truncating {@code ConstDivide} floors, and the moved
   * magnitude stays under {@code bound}, which the caller proved and states to the division.
   */
  private static VarkaVectorIR floorDivBounded(
      VarkaVectorIR x, long divisor, long bound, DeclineSink sink) {
    VarkaVectorIR down = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, sink.longSlot(63)),
        sink.longSlot(1 - divisor));
    return new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, x, down), divisor, bound);
  }

  /** Whether {@code si} is the replacement of one of Spark's TIME expressions. */
  static boolean isTimeTarget(StaticInvoke si) {
    return TIME_TARGETS.containsKey(new TimeTarget(si.staticObject(), si.functionName()));
  }

  /** The number of TIME expressions the table holds, one key each. */
  static int timeTargetCount() {
    return TIME_TARGETS.size();
  }

  private static Map<TimeTarget, String> timeTargets() {
    Literal t = Literal.create(0L, new TimeType(TimeType.MICROS_PRECISION()));
    Literal i = Literal.create(0, DataTypes.IntegerType);
    Literal d = Literal.create(Decimal.apply(0), new DecimalType(16, 6));
    Literal dt = Literal.create(0L, DayTimeIntervalType.apply());
    Literal u = Literal.create(UTF8String.fromString("HOUR"), DataTypes.StringType);
    Literal l = Literal.create(0L, DataTypes.LongType);
    Map<Expression, String> expressions = new java.util.LinkedHashMap<>();
    expressions.put(new HoursOfTime(t), "hour(t)");
    expressions.put(new MinutesOfTime(t), "minute(t)");
    expressions.put(new SecondsOfTime(t), "second(t)");
    expressions.put(new SecondsOfTimeWithFraction(t), "second(t) with its fraction");
    expressions.put(new MakeTime(i, i, d), "make_time");
    expressions.put(new TimeTrunc(u, t), "time_trunc");
    expressions.put(new SubtractTimes(t, t), "t1 - t2");
    expressions.put(new TimeDiff(u, t, t), "timediff");
    expressions.put(new TimeAddInterval(t, dt, false), "t + interval");
    // Group E (VARKA-158): the conversions, and the one of them that returns a decimal.
    expressions.put(new TimeToSeconds(t), "time_to_seconds");
    expressions.put(new TimeToMillis(t), "time_to_millis");
    expressions.put(new TimeToMicros(t), "time_to_micros");
    expressions.put(new TimeFromSeconds(l), "time_from_seconds");
    expressions.put(new TimeFromMillis(l), "time_from_millis");
    expressions.put(new TimeFromMicros(l), "time_from_micros");
    // A date and a time of day to a TIMESTAMP_NTZ, which a cast of a TIME to TIMESTAMP_NTZ
    // also becomes (VARKA-340).
    expressions.put(new MakeTimestampNTZ(Literal.create(0, DataTypes.DateType), t, false),
        "make_timestamp_ntz");
    Map<TimeTarget, String> targets = new HashMap<>();
    for (Map.Entry<Expression, String> entry : expressions.entrySet()) {
      String label = entry.getValue();
      Expression replacement = ((RuntimeReplaceable) entry.getKey()).replacement();
      if (replacement instanceof StaticInvoke si) {
        targets.put(new TimeTarget(si.staticObject(), si.functionName()), label);
      } else {
        throw VarkaErrors.illegalState(
            label + " no longer replaces into a StaticInvoke but into "
                + replacement.getClass().getSimpleName()
                + "; VarkaTimeCompiler.TIME_TARGETS must be "
                + "rewritten rather than quietly stop matching");
      }
    }
    return Map.copyOf(targets);
  }

  /**
   * The reason a {@code TIME} expression declines, naming the expression rather than reporting it
   * as unsupported.
   *
   * <p>VARKA-102 lowers these one group at a time, and the difference between "not lowered yet"
   * and "unsupported" is what tells a reader which. The same distinction VARKA-89 drew for
   * {@code extract(MONTH FROM ym)}, where a bare decline would have suggested the division was
   * still missing when the output type was the blocker.
   */
  private static String timeNotLoweredYet(String label) {
    return label + " is a TIME expression Varka does not lower yet (VARKA-102)";
  }

  /**
   * The reason the two decimal-valued {@code TIME} expressions decline where a non-decimal
   * operator reads them: as an output root and as a decimal operand they are
   * {@code VarkaDecimalCompiler.value}'s ({@link #decimalProducer}), and the casts of a decimal
   * to another type are rows 350 and 366.
   */
  private static String decimalOperandNotYet(String label) {
    return label + " returns a decimal, which fuses as a projection's output and as a decimal "
        + "operand; its casts to other types are rows 350 and 366";
  }

  /** The two {@code TIME} functions whose value is a decimal (`VARKA-157.md` 2.3). */
  private static final Set<String> DECIMAL_PRODUCERS =
      Set.of("timeToSeconds", "getSecondsOfTimeWithFraction");

  /** Whether {@code si} is one of the two decimal-valued {@code TIME} functions. */
  static boolean isDecimalProducer(StaticInvoke si) {
    return DECIMAL_PRODUCERS.contains(si.functionName())
        && TIME_TARGETS.containsKey(new TimeTarget(si.staticObject(), si.functionName()));
  }

  /**
   * The unscaled value of a decimal-valued {@code TIME} function, at an output root or as a
   * decimal operand, or empty with the reason noted (`VARKA-157.md` 2.3). Both are non-negative
   * and within their precision for every time of day, so neither needs a guard, and every divisor
   * is proven in {@code long_divide.smt2}.
   *
   * <ul>
   *   <li>{@code time_to_seconds(t)}, a {@code DECIMAL(14, 6)}: {@code (n + 500) / 1000}, Spark's
   *     exact quotient by {@code 10^9} rounded half up to six digits; the dividend is under
   *     {@code NANOS_PER_DAY + 500}.
   *   <li>{@code extract(SECOND FROM t)} over {@code TIME(p)}, a {@code DECIMAL(2 + p, p)}:
   *     {@code s * 10^p + g}, with {@code s} the second of the minute, {@code r = n - q * 10^9}
   *     sharing {@code s}'s {@code q = n / 10^9}, and {@code g = r / 10^(9 - p)}; at
   *     {@code p = 0} it is {@code s} and at {@code p = 9} it is {@code s * 10^9 + r}. Spark
   *     computes {@code s + g / 10^p} as a {@code Double} and rounds it back to {@code p} digits;
   *     that the two agree on every {@code (s, g)} is {@code VarkaTimeFractionSuite}'s sweep.
   * </ul>
   */
  static Optional<VarkaDecimalCompiler.Scaled> decimalProducer(StaticInvoke si,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    List<Expression> args = CollectionConverters.asJava(si.arguments());
    DecimalType type = (DecimalType) si.dataType();
    Optional<VarkaVectorIR> t = longOperand(args.get(0), inputs, literals, sink);
    if (t.isEmpty()) {
      return Optional.empty();
    }
    VarkaVectorIR n = t.get();
    if (si.functionName().equals("timeToSeconds")) {
      long half = DateTimeConstants.NANOS_PER_MICROS / 2;
      return Optional.of(new VarkaDecimalCompiler.Scaled(new ConstDivide(
          new IntArith(IntOp.ADD, Overflow.WRAP, n, sink.longSlot(half)),
          DateTimeConstants.NANOS_PER_MICROS, DAY_OF_NANOS + half), type));
    }
    if (args.size() != 2 || !(args.get(1) instanceof Literal l)
        || !(l.value() instanceof Integer p) || p < 0 || p > 9 || type.scale() != p) {
      return sink.decline(timeNotLoweredYet(TIME_TARGETS.get(
          new TimeTarget(si.staticObject(), si.functionName()))), si);
    }
    long second = DateTimeConstants.NANOS_PER_SECOND;
    ConstDivide q = new ConstDivide(n, second, DAY_OF_NANOS);
    VarkaVectorIR s = remainderOfSixty(q, sink);
    if (p == 0) {
      return Optional.of(new VarkaDecimalCompiler.Scaled(s, type));
    }
    VarkaVectorIR r = new IntArith(IntOp.SUB, Overflow.WRAP, n,
        new IntArith(IntOp.MUL, Overflow.WRAP, q, sink.longSlot(second)));
    VarkaVectorIR g = p == 9 ? r : new ConstDivide(r, Decimal.POW_10()[9 - p], second);
    return Optional.of(new VarkaDecimalCompiler.Scaled(new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.MUL, Overflow.WRAP, s, sink.longSlot(Decimal.POW_10()[p])), g),
        type));
  }

  /** The lowering of a TIME function's replacement. */
  static Optional<VarkaVectorIR> compileTime(
      StaticInvoke si,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // A node outside the table fails here, as the Scala `timeTargets(key)` did, rather than
    // reaching a decline text as "null".
    String label = Objects.requireNonNull(
        TIME_TARGETS.get(new TimeTarget(si.staticObject(), si.functionName())),
        () -> si.staticObject().getName() + "." + si.functionName() + " is not a TIME target");
    List<Expression> args = CollectionConverters.asJava(si.arguments());
    switch (si.functionName()) {
      case "subtractTimes" -> {
        if (args.size() == 2) {
          Optional<VarkaVectorIR> end = longOperand(args.get(0), inputs, literals, sink);
          if (end.isEmpty()) {
            return end;
          }
          Optional<VarkaVectorIR> start = longOperand(args.get(1), inputs, literals, sink);
          if (start.isEmpty()) {
            return start;
          }
          return Optional.of(new ConstDivide(
              new IntArith(IntOp.SUB, Overflow.WRAP, end.get(), start.get()),
              DateTimeConstants.NANOS_PER_MICROS, DAY_OF_NANOS));
        }
      }
      case "timeDiff" -> {
        if (args.size() == 3) {
          OptionalLong nanos = literalUnit(
              args.get(0), NANOS_PER_TIME_UNIT, "unit", label, si, sink);
          if (nanos.isEmpty()) {
            return Optional.empty();
          }
          Optional<VarkaVectorIR> end = longOperand(args.get(2), inputs, literals, sink);
          if (end.isEmpty()) {
            return end;
          }
          Optional<VarkaVectorIR> start = longOperand(args.get(1), inputs, literals, sink);
          if (start.isEmpty()) {
            return start;
          }
          return Optional.of(new ConstDivide(
              new IntArith(IntOp.SUB, Overflow.WRAP, end.get(), start.get()),
              nanos.getAsLong(), DAY_OF_NANOS));
        }
      }
      case "timeTrunc" -> {
        if (args.size() == 2) {
          OptionalLong unit = literalUnit(
              args.get(0), NANOS_PER_TIME_UNIT, "level", label, si, sink);
          if (unit.isEmpty()) {
            return Optional.empty();
          }
          Optional<VarkaVectorIR> t = longOperand(args.get(1), inputs, literals, sink);
          if (t.isEmpty()) {
            return t;
          }
          return Optional.of(new IntArith(IntOp.MUL, Overflow.WRAP,
              new ConstDivide(t.get(), unit.getAsLong(), DAY_OF_NANOS),
              sink.longSlot(unit.getAsLong())));
        }
      }
      // The three field extracts (group C): hour is one division of the nanoseconds of day,
      // minute and second a division and the remainder of a further division by sixty, each
      // built the way `DateTimeUtils` computes it through `LocalTime` and delivered as an int by
      // a narrowing - at an output root the value stays in the long lane and narrows at the
      // store (`VARKA-102.md` 8.3), and under another node it narrows where it is (VARKA-28).
      // Under `clockTurns` the minute and the second are one ClockField each instead.
      // Every dividend is nanoseconds of day or a quotient of it, under the type's bound and so
      // under `ConstDivide.EXACT_DIVIDEND_BOUND` structurally, and every result is under 86400,
      // so nothing overflows and nothing is guarded.
      case "getHoursOfTime" -> {
        if (args.size() == 1) {
          return longOperand(args.get(0), inputs, literals, sink)
              .map(v -> hourOf(v, SECOND_OF_NANOS, DAY_OF_NANOS));
        }
      }
      case "getMinutesOfTime" -> {
        if (args.size() == 1) {
          return longOperand(args.get(0), inputs, literals, sink)
              .map(v -> clockField(VarkaClockTurn.MINUTE_OF_TIME, v, sink,
                  () -> minuteOf(v, SECOND_OF_NANOS, DAY_OF_NANOS, sink)));
        }
      }
      case "getSecondsOfTime" -> {
        if (args.size() == 1) {
          return longOperand(args.get(0), inputs, literals, sink)
              .map(v -> clockField(VarkaClockTurn.SECOND_OF_TIME, v, sink,
                  () -> secondOf(v, SECOND_OF_NANOS, DAY_OF_NANOS, sink)));
        }
      }
      // timeAddInterval(t, p, dt, endField, target): addExact(t, multiplyExact(dt, 1000)),
      // thrown out of if the sum leaves [0, NANOS_PER_DAY), then truncated to `target` digits.
      // Two guards make the lane's wrapping arithmetic exact and the throw a decline. The
      // interval is held to one day either way first: any |dt| beyond that puts every t's sum
      // outside the day, so Spark throws on every such row and the row engine may as well
      // raise it; inside it, dt * 1000 and the sum both stay under 2^48 and cannot overflow.
      // The sum is then held to the day, which is the throw itself. The precision truncation
      // is the identity and is not emitted - see `timeAddIntervalTruncates`, which proves it.
      case "timeAddInterval" -> {
        if (args.size() == 5
            && args.get(1) instanceof Literal precision
            && precision.dataType().equals(DataTypes.IntegerType)
            && args.get(3) instanceof Literal endField
            && endField.dataType().equals(DataTypes.ByteType)
            && args.get(4) instanceof Literal targetLiteral
            && targetLiteral.value() instanceof Integer target
            && targetLiteral.dataType().equals(DataTypes.IntegerType)) {
          return timeAddInterval(
              si, label, args.get(0), args.get(2), target, inputs, literals, sink);
        }
      }
      // Group E (VARKA-158): the conversions. `timeToMillis` and `timeToMicros` are floor
      // divisions of a non-negative count, so a truncating constant division; the three
      // `timeFrom*` are `multiplyExact` under the conversion's own range check, which throws
      // unless the result is inside the day - so the count is guarded to the day's worth of its
      // unit, where the product cannot overflow and the result is a TIME, and a count outside
      // declines the batch to the row engine, which raises Spark's error. A count that is not on
      // the long lane - a decimal - declines where its leaf does; a floating count of seconds has
      // a kernel of its own.
      case "timeToMillis" -> {
        if (args.size() == 1) {
          return timeToUnit(
              args.get(0), DateTimeConstants.NANOS_PER_MILLIS, inputs, literals, sink);
        }
      }
      case "timeToMicros" -> {
        if (args.size() == 1) {
          return timeToUnit(
              args.get(0), DateTimeConstants.NANOS_PER_MICROS, inputs, literals, sink);
        }
      }
      case "timeFromSeconds" -> {
        if (args.size() == 1) {
          if (VarkaFloatingCompiler.floatingLane(args.get(0).dataType()).isPresent()) {
            return timeFromFloatingSeconds(args.get(0), inputs, literals, sink);
          }
          return timeFromUnits(
              args.get(0), DateTimeConstants.NANOS_PER_SECOND, inputs, literals, sink);
        }
      }
      case "timeFromMillis" -> {
        if (args.size() == 1) {
          return timeFromUnits(
              args.get(0), DateTimeConstants.NANOS_PER_MILLIS, inputs, literals, sink);
        }
      }
      case "timeFromMicros" -> {
        if (args.size() == 1) {
          return timeFromUnits(
              args.get(0), DateTimeConstants.NANOS_PER_MICROS, inputs, literals, sink);
        }
      }
      case "makeTimestampNTZ" -> {
        if (args.size() == 2) {
          return makeTimestampNtz(si, label, args.get(0), args.get(1),
              VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON, inputs, literals, sink);
        }
      }
      case "getSecondsOfTimeWithFraction", "timeToSeconds" ->
          { return sink.decline(decimalOperandNotYet(label), si); }
      default -> { }
    }
    // A function of the table whose arguments are not the shape its arm takes, or one with no
    // arm yet: declined by name, never reported as unsupported.
    return sink.decline(timeNotLoweredYet(label), si);
  }

  /**
   * {@code timeAddInterval}'s lowering, after its argument shape matched. A literal interval's
   * guard is decided here rather than per lane: one outside a day crosses midnight for every
   * time, which is the row engine's error to raise for every row, and one inside it is already
   * nanoseconds the kernel can add. A column takes the guard and the multiply. The time is
   * compiled first, so the inputs keep the expression's argument order, as every other lowering's
   * do.
   */
  private static Optional<VarkaVectorIR> timeAddInterval(
      StaticInvoke si,
      String label,
      Expression time,
      Expression interval,
      int target,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (timeAddIntervalTruncates(time.dataType(), interval.dataType(), target)) {
      // Not reachable for any type Spark admits today; a decline rather than a wrong
      // answer if that ever changes.
      return sink.decline(label + ": the precision truncation is not the identity for these types",
          si);
    }
    Optional<VarkaVectorIR> t = longOperand(time, inputs, literals, sink);
    if (t.isEmpty()) {
      return t;
    }
    Optional<VarkaVectorIR> nanos;
    if (interval instanceof Literal literal && literal.value() instanceof Long micros
        && literal.dataType() instanceof DayTimeIntervalType) {
      // A range and not `Math.abs(micros) > day`: the absolute value of Long.MIN_VALUE is
      // negative, so that guard let the one interval whose multiply by 1000 wraps to zero
      // through to a kernel that then added nothing, where Spark's multiplyExact throws.
      if (micros < -ONE_DAY_MICROS || micros > ONE_DAY_MICROS) {
        nanos = sink.decline(label + ": the interval is longer than a day, so every time crosses "
            + "midnight and the row engine raises the error", si);
      } else {
        nanos = Optional.of(sink.longSlot(micros * DateTimeConstants.NANOS_PER_MICROS));
      }
    } else {
      Optional<VarkaVectorIR> dt = longOperand(interval, inputs, literals, sink);
      if (dt.isEmpty()) {
        nanos = dt;
      } else {
        var guarded = new GuardedRange(dt.get(), -ONE_DAY_MICROS, ONE_DAY_MICROS);
        nanos = Optional.of(new IntArith(IntOp.MUL, Overflow.WRAP, guarded,
            sink.longSlot(DateTimeConstants.NANOS_PER_MICROS)));
      }
    }
    if (nanos.isEmpty()) {
      return nanos;
    }
    return Optional.of(new GuardedRange(
        new IntArith(IntOp.ADD, Overflow.WRAP, t.get(), nanos.get()), 0L,
        DateTimeConstants.NANOS_PER_DAY - 1));
  }

  /**
   * {@code make_timestamp_ntz(date, time)}: Spark's {@code makeTimestampNTZ}, which is
   * {@code instantToMicros} of the date at the time of day read at UTC. That is
   * {@code day * 86.4e9 + nanos / 1000} exactly, the nanoseconds truncated, raising an
   * {@code ArithmeticException} in every mode where the sum leaves the long ({@code VARKA-340.md}
   * 0, item 4). The product is exact for a day whose midnight is a long, and the checked add
   * raises where Spark does, on the last such day after 04:00:54.775807; on the first, the add of
   * a non-negative count cannot leave the long. The day before it, whose evening is a long, is
   * declined whole.
   *
   * <p>A date column is guarded to those days, and a batch holding a live day outside goes to the
   * row engine. A date literal, the one a rewritten cast carries, is checked here instead: it is
   * a slot, so its value is not part of the kernel's shape, and one kernel serves every date.
   *
   * <p>{@code make_timestamp} of a date and a time takes the same local time and makes it an
   * instant ({@code VarkaZoneCompiler}). {@code twoLaneReason} is the caller's text for a date that
   * is not a literal on a host of two 64-bit lanes.
   */
  static Optional<VarkaVectorIR> makeTimestampNtz(
      StaticInvoke si,
      String label,
      Expression date,
      Expression time,
      String twoLaneReason,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (date instanceof Literal l && l.value() instanceof Integer day
        && !VarkaNodeCompiler.hasNtzMidnight(day)) {
      return sink.decline(label + ": the date's midnight is not a long count of microseconds, so "
          + "the row engine answers it, raising where Spark does", si);
    }
    // A date that is not a literal is range-guarded on the long lane, and that form ran slower
    // than the row path at two 64-bit lanes (VARKA-710). A date literal, the form a rewritten
    // CAST(time AS TIMESTAMP_NTZ) carries, has no guard; VarkaTwoLaneForms names that form.
    if (!(date instanceof Literal) && sink.declinesTwoLaneChecks()) {
      return sink.decline(twoLaneReason, si);
    }
    Optional<VarkaVectorIR> d = VarkaNodeCompiler.compileNode(date, inputs, literals, sink);
    if (d.isEmpty()) {
      return d;
    }
    if (d.get().laneType() != LaneType.INT) {
      return sink.decline("a date operand that is not on the int lane", si);
    }
    VarkaVectorIR day = date instanceof Literal
        ? new WidenLane(d.get()) : VarkaNodeCompiler.ntzMidnightDay(d.get());
    VarkaVectorIR midnight = VarkaNodeCompiler.midnightOf(day, sink);
    return longOperand(time, inputs, literals, sink).map(n -> new IntArith(IntOp.ADD,
        Overflow.FAIL, midnight,
        new ConstDivide(n, DateTimeConstants.NANOS_PER_MICROS, DAY_OF_NANOS)));
  }

  /**
   * The nanoseconds of {@code time}, nanoseconds of a day, past its microsecond, 0 to 999. The
   * quotient is the one {@link #makeTimestampNtz} takes, so a kernel that makes both divides once.
   */
  static VarkaVectorIR nanosWithinMicro(VarkaVectorIR time, DeclineSink sink) {
    long unit = DateTimeConstants.NANOS_PER_MICROS;
    return new IntArith(IntOp.SUB, Overflow.WRAP, time, new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(time, unit, DAY_OF_NANOS), sink.longSlot(unit)));
  }

  /**
   * The operand on the long lane: a TIME or interval column, a literal, or a value computed from
   * them, such as a TIME rounded down by a cast. An operand that does not compile declined
   * already, and one on another lane is dropped here without a note of its own.
   */
  private static Optional<VarkaVectorIR> longOperand(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> compiled = VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
    if (compiled.isPresent() && compiled.get().laneType() != LaneType.LONG) {
      return Optional.empty();
    }
    return compiled;
  }

  /** The nanoseconds of the unit a literal names, or empty after noting why it cannot. */
  private static OptionalLong literalUnit(
      Expression e,
      Map<String, Long> table,
      String what,
      String label,
      StaticInvoke si,
      DeclineSink sink) {
    if (e instanceof Literal literal && literal.value() instanceof UTF8String u) {
      Long found = table.get(u.toString().toUpperCase(Locale.ROOT));
      if (found == null) {
        sink.note(label + ": unknown " + what + " '" + u + "'", si);
        return OptionalLong.empty();
      }
      return OptionalLong.of(found);
    }
    sink.note(label + ": the " + what + " is not a literal, and the divisor is part of the "
        + "kernel's shape", e);
    return OptionalLong.empty();
  }

  /** {@code time_to_millis} and {@code time_to_micros}: a truncating division of the TIME. */
  private static Optional<VarkaVectorIR> timeToUnit(
      Expression time,
      long nanosPerUnit,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> t = longOperand(time, inputs, literals, sink);
    if (t.isEmpty()) {
      return t;
    }
    return Optional.of(new ConstDivide(t.get(), nanosPerUnit, DAY_OF_NANOS));
  }

  /**
   * {@code count * nanosPerUnit} as a TIME: the count guarded to
   * {@code [0, (NANOS_PER_DAY - 1) / unit]}, inside which the wrapping multiply is exact and the
   * result is inside the day, so the guard is the conversion's own range check and its decline is
   * the row engine's error.
   */
  private static Optional<VarkaVectorIR> timeFromUnits(
      Expression count,
      long nanosPerUnit,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> n = longCount(count, inputs, literals, sink);
    if (n.isEmpty()) {
      return n;
    }
    var guarded = new GuardedRange(
        n.get(), 0L, (DateTimeConstants.NANOS_PER_DAY - 1) / nanosPerUnit);
    return Optional.of(new IntArith(
        IntOp.MUL, Overflow.WRAP, guarded, sink.longSlot(nanosPerUnit)));
  }

  /**
   * An integral count on the long lane. A byte, short or int one is widened first: a sign
   * extension, so what follows sees the value Spark's functions of a {@code long} receive.
   */
  private static Optional<VarkaVectorIR> longCount(
      Expression count,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(count.dataType() instanceof IntegralType)
        || count.dataType().equals(DataTypes.LongType)) {
      return longOperand(count, inputs, literals, sink);
    }
    Optional<VarkaVectorIR> n =
        count instanceof BoundReference br && br.dataType().equals(DataTypes.IntegerType)
            ? Optional.of(VarkaNodeCompiler.columnRef(br, inputs, LaneType.INT))
            : VarkaNodeCompiler.compileNode(count, inputs, literals, sink);
    return n.map(c -> c.laneType() == LaneType.LONG ? c : new WidenLane(c, LaneType.LONG));
  }

  /** Whether {@code t} is a timestamp the long lane holds as microseconds since the epoch. */
  private static boolean countsMicros(DataType t) {
    return VarkaTypes.isLtz(t) || VarkaTypes.isNtz(t);
  }

  /**
   * {@code timestamp_seconds} and {@code timestamp_millis} of an integral count: Spark's {@code
   * multiplyExact(count, unit)}, which raises past a long in every mode. A {@code BIGINT} count
   * is guarded to {@code +-(Long.MAX_VALUE / unit)}, the counts whose product is a long: neither
   * end of the long is a multiple of a thousand, so the two bounds have one magnitude. A batch
   * with a count outside goes to the row engine, which raises. A narrower count cannot leave a
   * long and has no guard. The guard is a long-lane mask, so at two long lanes it declines.
   */
  private static Optional<VarkaVectorIR> instantOfUnits(
      Expression e,
      Expression count,
      long microsPerUnit,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    boolean guarded = count.dataType().equals(DataTypes.LongType);
    if (guarded && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_EPOCH_COUNT_REASON, e);
    }
    long bound = Long.MAX_VALUE / microsPerUnit;
    return longCount(count, inputs, literals, sink)
        .map(n -> new IntArith(IntOp.MUL, Overflow.WRAP,
            guarded ? new GuardedRange(n, -bound, bound) : n, sink.longSlot(microsPerUnit)));
  }

  /**
   * {@code timestamp_seconds} of a {@code DOUBLE} or {@code FLOAT}: null for NaN and the
   * infinities, else Java's {@code (long) (seconds * 1e6)}, a {@code FLOAT} widened first,
   * exactly. The cast drops the fraction of a microsecond toward zero and saturates, so no mode
   * raises, and the one guard nulls: the LEGACY cast's kernel ({@code
   * VarkaFloatingCastCompiler.microsOfSeconds}). The guard is a double-lane mask, so at two long
   * lanes it declines.
   */
  private static Optional<VarkaVectorIR> instantOfFloatingSeconds(
      SecondsToTimestamp s,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_EPOCH_COUNT_REASON, s);
    }
    return VarkaNodeCompiler.compileNode(s.child(), inputs, literals, sink)
        .map(x -> VarkaFloatingCastCompiler.microsOfSeconds(x, Overflow.WRAP, sink));
  }

  /**
   * {@code unix_seconds} and {@code unix_millis}: Spark's {@code Math.floorDiv} of the
   * microseconds, so an instant before the epoch rounds down. No instant can fail. At two long
   * lanes it declines where the division's conversions are not instructions.
   */
  private static Optional<VarkaVectorIR> unitsOfInstant(
      Expression e,
      Expression instant,
      long microsPerUnit,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (sink.declinesTwoLaneChecks() && conversionsFallBack(sink)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_EPOCH_UNIT_REASON, e);
    }
    return longOperand(instant, inputs, literals, sink)
        .map(t -> VarkaNodeCompiler.floorDivUnit(t, microsPerUnit, sink));
  }

  /**
   * {@code time_from_seconds} over a {@code FLOAT} or {@code DOUBLE} value {@code x}
   * ({@code VARKA-911.md} 3). Spark takes the shortest decimal {@code D} that reads back as
   * {@code x}, a {@code FLOAT} widened first, rounds {@code D} half up to a microsecond, and
   * raises where that leaves the day, and on NaN and the infinities, in every mode. So its count
   * of microseconds is {@code m + 1} for {@code D >= T} and {@code m} below, where {@code T = (m +
   * 0.5) / 10^6} is the half above the candidate {@code m}.
   *
   * <p>The kernel compares {@code x} with {@code t}, the double nearest to {@code T}, which is the
   * same test. Rounding to a double keeps order, so {@code x < t} gives {@code D < T} and
   * {@code x > t} gives {@code D > T}; and {@code T} has at most 12 digits, where a double holds
   * 15, so where {@code x} is {@code t} its shortest decimal is {@code T} itself. {@code m + 0.5}
   * and {@code 10^6} are exact, so one IEEE division gives {@code t}. No value near a half needs
   * the row engine.
   *
   * <pre>
   *   g = guard(x)                         {@link #TIME_SECONDS_LO} to {@link #TIME_SECONDS_HI}
   *   m = ((g * 1e6 - 0.5) + S) - S        a whole number; S is {@link #ROUND_SHIFT}
   *   t = (m + 0.5) / 1e6
   *   nanos = (long) (m * 1000 + (g >= t ? 1000 : 0))       below 2^47, so exact
   * </pre>
   *
   * <p>{@code m} need only satisfy {@code m - 0.5 <= D * 10^6 < m + 1.5}, and it does with room:
   * the roundings on the way to it are below {@code 2^-15} together
   * ({@code time_from_seconds.smt2}). The guard holds exactly the values Spark answers, among
   * them the negative ones that round to zero, so a batch goes to the row engine only where Spark
   * raises.
   *
   * <p>On a host the session counts as two-lane ({@link DeclineSink#declinesTwoLaneChecks}) it
   * declines: the guard and the compare are double-lane masks, which C2 does not lower at two
   * 64-bit lanes (VARKA-796). A {@code FLOAT} argument declines too, since it is widened to the
   * double lane before the same guard, as {@code signum}'s is.
   */
  private static Optional<VarkaVectorIR> timeFromFloatingSeconds(
      Expression seconds,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_TIME_FROM_SECONDS_REASON, seconds);
    }
    Optional<VarkaVectorIR> x = VarkaNodeCompiler.compileNode(seconds, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    VarkaVectorIR s = x.get();
    if (s.laneType() == LaneType.FLOAT) {
      s = new ConvertLane(s, LaneType.DOUBLE);
    } else if (s.laneType() != LaneType.DOUBLE) {
      return sink.decline("a " + seconds.dataType().simpleString() + " operand on the "
          + s.laneType() + " lane", seconds);
    }
    VarkaVectorIR million =
        VarkaNodeCompiler.doubleSlot((double) DateTimeConstants.MICROS_PER_SECOND, sink);
    VarkaVectorIR half = VarkaNodeCompiler.doubleSlot(0.5, sink);
    VarkaVectorIR shift = VarkaNodeCompiler.doubleSlot(ROUND_SHIFT, sink);
    VarkaVectorIR g = GuardedRange.floating(s, TIME_SECONDS_LO, TIME_SECONDS_HI, Overflow.FAIL);
    VarkaVectorIR low = onDoubles(IntOp.SUB, onDoubles(IntOp.MUL, g, million), half);
    VarkaVectorIR m = onDoubles(IntOp.SUB, onDoubles(IntOp.ADD, low, shift), shift);
    VarkaVectorIR t = onDoubles(IntOp.DIV, onDoubles(IntOp.ADD, m, half), million);
    // The product with 1000 is taken beside the compare rather than after it, which keeps the
    // tree, eleven operations deep over a DOUBLE and twelve over a FLOAT, a level further from
    // the cap on a chain.
    VarkaVectorIR micro =
        VarkaNodeCompiler.doubleSlot((double) DateTimeConstants.NANOS_PER_MICROS, sink);
    VarkaVectorIR step = new IfElse(new Compare(CompareOp.IEEE_LE, t, g), micro,
        VarkaNodeCompiler.doubleSlot(0.0, sink));
    VarkaVectorIR nanos = onDoubles(IntOp.ADD, onDoubles(IntOp.MUL, m, micro), step);
    return Optional.of(new ConvertLane(nanos, LaneType.LONG));
  }

  /** The IEEE operation {@code op} of two values of the double lane. */
  private static VarkaVectorIR onDoubles(IntOp op, VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(op, Overflow.WRAP, left, right);
  }

  /**
   * Whether {@code truncateTimeToPrecision(sum, target)} inside {@code timeAddInterval} can change
   * the sum, which decides whether the lowering must emit it. It cannot, for every input type
   * Spark admits, and this is the argument the kernel rests on rather than a re-derivation per
   * call: the time is a multiple of 10^(9 - p) by its type, and the interval in nanoseconds is a
   * multiple of 10^3 - or of a whole minute when its end field is coarser than SECOND. The
   * target is max(p, 6) in the first case and p in the second, and in both the sum is a
   * multiple of 10^(9 - target), which is exactly what the truncation removes nothing from.
   * Kept as a function so the claim is checked against the types at compile time and a
   * future TimeType or interval that breaks the argument refuses to lower rather than lowering
   * wrongly.
   */
  static boolean timeAddIntervalTruncates(DataType time, DataType interval, int target) {
    int p = ((TimeType) time).precision();
    byte endField = ((DayTimeIntervalType) interval).endField();
    int sumGranularity = endField < DayTimeIntervalType.SECOND()
        // Whole minutes at least: 6e10 nanoseconds, which every 10^(9 - p) divides.
        ? Math.min(9 - p, 10)
        // Microseconds: 10^3 nanoseconds.
        : Math.min(9 - p, 3);
    // The truncation is the identity iff the sum's granularity is at least the target's.
    return sumGranularity < 9 - target;
  }

  /**
   * {@code x % 60} for a non-negative long-lane {@code x}, as {@code x - (x / 60) * 60}: the IR
   * has no remainder node, and the subtraction cannot go wrong for a count that is a quotient of
   * the day.
   */
  private static VarkaVectorIR remainderOfSixty(ConstDivide x, DeclineSink sink) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, x,
        new IntArith(IntOp.MUL, Overflow.WRAP,
            new ConstDivide(x, DateTimeConstants.SECONDS_PER_MINUTE, x.quotientBound()),
            sink.longSlot(DateTimeConstants.SECONDS_PER_MINUTE)));
  }
}
