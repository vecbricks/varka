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

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import javax.annotation.Nullable;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.ConvertTimezone;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.FromUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeTimestamp;
import org.apache.spark.sql.catalyst.expressions.Minute;
import org.apache.spark.sql.catalyst.expressions.MonthsBetween;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.SecondWithFraction;
import org.apache.spark.sql.catalyst.expressions.SubtractTimestamps;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.TimestampAdd;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampAddYMInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampDiff;
import org.apache.spark.sql.catalyst.expressions.ToUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.TruncTimestamp;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaChronoCompiler.MonthGrid;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaOperandRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneData;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.catalyst.util.DateTimeUtils$;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampType;
import org.apache.spark.sql.types.YearMonthIntervalType;
import org.apache.spark.unsafe.types.UTF8String;

/**
 * The expressions that read a {@code TIMESTAMP} in the session time zone: {@code hour}, {@code
 * minute}, {@code second}, the casts to {@code DATE}, {@code TIME} and {@code TIMESTAMP_NTZ}, the
 * difference of two, as an interval, in any unit or by {@code months_between}, and the sum with an
 * interval of either kind or, by {@code timestampadd}, with a count of units, whose days and months
 * are the zone's. A {@code TIMESTAMP} is an instant, so each is the same expression over a {@code
 * TIMESTAMP_NTZ} that holds the zone's local time, which {@link #toLocal} makes. And the casts of a
 * {@code TIMESTAMP_NTZ} and of a {@code DATE} to {@code TIMESTAMP}, which go the other way ({@link
 * #toInstant}), as a sum of days or of months does at its end.
 *
 * <p>{@code from_utc_timestamp} and {@code to_utc_timestamp} are the same two conversions, in the
 * time zone they are given in place of the session's. Each answers with a {@code TIMESTAMP}: the
 * microseconds of a local time taken for those of an instant, or the other way. {@code
 * convert_timezone} is both, from one zone it is given to another ({@link #convertedTimezone}).
 * {@code date_trunc} is both in one zone, with the local time cut down between ({@link
 * #truncated}). {@code make_timestamp} is the way back alone, from the local time that a date and
 * a time make ({@link #madeOfDateAndTime}) or six fields ({@link #madeOfFields}). {@code
 * time_bucket} reads a zone only for a width of a day or more ({@link #zonedBucket}), or of months
 * ({@link #zonedMonthBucket}).
 */
final class VarkaZoneCompiler {

  static final String NO_ZONE_REASON =
      "a zone-aware expression with no time zone, which the analyzer sets";
  static final String NULL_INTERVAL_REASON =
      "a TIMESTAMP plus a null day-time interval, whose result is always null";
  static final String LEAST_INTERVAL_REASON =
      "a TIMESTAMP minus the least day-time interval, whose negation is no long, which Spark raises"
      + " for";
  static final String FIXED_DEFAULT_REASON =
      "a time zone whose offset changes, over a CASE, IF, greatest or least with a literal that no"
      + " batch can leave out: a batch's offsets would span from the literal to the column's"
      + " values, more changes than any kernel follows";
  static final String ZONE_COLUMN_REASON =
      "a time zone that is no literal, such as a column: a kernel reads one zone for all its rows";
  static final String NULL_ZONE_REASON = "a null time zone, whose result is always null";
  static final String UNIT_COLUMN_REASON =
      "a date_trunc unit that is no literal, such as a column: a kernel cuts all its rows to one"
      + " unit";
  static final String NO_UNIT_REASON =
      "a date_trunc unit that is null or names no unit, whose result is always null";
  static final String ROUND_OFF_REASON =
      "a months_between whose roundOff is no literal or is null: a kernel rounds every row or none";
  static final String TWO_LANE_MONTHS_REASON =
      "months_between, on an x86 host whose 64-bit species have two lanes or fewer: its rounding"
      + " compares and blends double lanes under a mask, which C2 does not lower there, and without"
      + " AVX512DQ it divides by a long constant twice for each timestamp, the form of time_bucket"
      + " that ran slower than the row path there (VARKA-790)";
  static final String TWO_LANE_CUT_REASON =
      "date_trunc to a unit under a day, on an x86 host whose 64-bit species have two lanes or"
      + " fewer and whose long-to-double conversions fall back (no AVX512DQ): the kernel divides by"
      + " a long constant twice, the form of time_bucket that ran slower than the row path there"
      + " (VARKA-790)";
  static final String TWO_LANE_DAY_CUT_REASON =
      "date_trunc to a day in a time zone of one offset, on an x86 host whose 64-bit species have"
      + " two lanes or fewer: each of its sums is checked by a long-lane mask, which C2 does not"
      + " lower there, and it ran slower than the row path there (VARKA-689)";
  static final String TWO_LANE_TIME_TRUNCATE_REASON =
      "a TIMESTAMP cast to a TIME below microsecond precision, on an x86 host whose 64-bit species"
      + " have two lanes or fewer: the kernel divides by a long constant to truncate, as the cast"
      + " of a TIMESTAMP_NTZ does, whose fused form ran slower than the row path there"
      + " (VARKA-709)";
  static final String FRACTION_REASON =
      "extract(SECOND FROM timestamp) returns a decimal, which fuses as a projection's output and"
      + " as a decimal operand";
  static final String PART_DAY_BUCKET_REASON =
      "time_bucket of a TIMESTAMP by a width past a day that is not whole days, in a time zone"
      + " whose offset changes: Spark adds the part of a day to the instant after the calendar"
      + " days, which no kernel does";
  static final String FAR_BUCKET_REASON =
      "time_bucket of a TIMESTAMP by days, in a time zone whose offset changes, by a width past"
      + " 2^60 microseconds or from an origin past 2^61: a bucket's start beside the row's might"
      + " be no long";
  static final String TWO_LANE_MAKE_REASON =
      "make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have"
      + " two lanes or fewer: the kernel guards the date's range on the long lane as"
      + " make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710)";
  static final String LANE_REASON = "a timestamp operand that is not on the long lane";

  /** A conversion through a time zone, as the record of two long lanes names it (VARKA-689). */
  enum TwoLaneForm {
    TO_LOCAL("a TIMESTAMP read in a time zone with changes"),
    EARLIER("a local time resolved to an instant by the earlier offset"),
    GAP_END("a local time resolved to an instant by the gap's end"),
    KEPT("a local time resolved to an instant by the offset it had"),
    FIXED("a conversion in a time zone of one offset");

    private final String what;

    TwoLaneForm(String what) {
      this.what = what;
    }
  }

  /**
   * The conversions an x86 host of two 64-bit lanes leaves to the row engine: the lines
   * {@code refused} of {@code sql/varka/plans/m9/results/VARKA-689-two-lanes.txt}, which
   * {@code VarkaZoneCompilerSuite} holds this set to.
   */
  static final Set<TwoLaneForm> TWO_LANE_REFUSED = Set.of(TwoLaneForm.GAP_END, TwoLaneForm.KEPT);

  /** Why a conversion of {@link #TWO_LANE_REFUSED} declines on such a host. */
  static String twoLaneReason(TwoLaneForm form) {
    return form.what + ", on an x86 host whose 64-bit species have two lanes or fewer: refused"
        + " there, since its kernel was not measured faster than the row engine (VARKA-689)";
  }

  /**
   * The units {@code timestampdiff} counts in that have one length, in microseconds, and which
   * Spark's {@code timestampDiffMap} knows. Its other units are the months'.
   */
  private static final Map<String, Long> MICROS_PER_TIMESTAMPDIFF_UNIT = Map.of(
      "MICROSECOND", 1L,
      "MILLISECOND", DateTimeConstants.MICROS_PER_MILLIS,
      "SECOND", DateTimeConstants.MICROS_PER_SECOND,
      "MINUTE", DateTimeConstants.MICROS_PER_MINUTE,
      "HOUR", DateTimeConstants.MICROS_PER_HOUR,
      "DAY", DateTimeConstants.MICROS_PER_DAY,
      "WEEK", DateTimeConstants.MICROS_PER_DAY * DateTimeConstants.DAYS_PER_WEEK);

  /** The units that Spark's {@code timestampAdd} adds as days on the calendar. */
  private static final Set<String> DAY_UNITS = Set.of("DAY", "DAYOFYEAR", "WEEK");

  /**
   * The widest bucket of days, and the farthest origin either side of 1970, that {@link
   * #bucketOfDays} takes, in microseconds: about 36,500 and 73,000 years. Inside them the range it
   * holds the timestamp to is never empty.
   */
  private static final long WIDEST_BUCKET = 1L << 60;
  private static final long FARTHEST_ORIGIN = 1L << 61;

  /** Test-only: the zone data in place of {@link VarkaChronoZone#PROVIDER}. */
  private static volatile VarkaZoneData.Provider provider = VarkaChronoZone.PROVIDER;

  private VarkaZoneCompiler() {
  }

  /** Test-only: looks zones up in {@code other}, or in the JVM's own rules again for null. */
  static void setProviderForTesting(@Nullable VarkaZoneData.Provider other) {
    provider = other == null ? VarkaChronoZone.PROVIDER : other;
  }

  /** The reason for an operand that holds the node {@code node}, which has no range rule. */
  static String unrangedReason(String node) {
    return "a time zone whose offset changes, over a computed timestamp: a kernel finds a batch's"
        + " offsets from the least and greatest value of the operand, and no range rule covers its"
        + " node " + node;
  }

  static String unresolvedReason(String id) {
    return "the time zone " + id + " does not resolve on this JVM";
  }

  static String unservedReason(String id) {
    return "the time zone " + id + ": its rules fail the zone data's check on this JVM, so no"
        + " kernel reads it";
  }

  /**
   * The family's claim. It asks for the class and the types alone, and not for the zone, so the
   * family's switch covers these expressions under every zone, UTC too.
   */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      case Hour h when VarkaTypes.isLtz(h.child().dataType()) ->
          () -> clockOperand(h, h.timeZoneId(), h.child(), inputs, literals, sink)
              .map(t -> VarkaTimeCompiler.hourOfLocal(t, sink));
      case Minute m when VarkaTypes.isLtz(m.child().dataType()) ->
          () -> minuteOperand(m, m.timeZoneId(), m.child(), inputs, literals, sink)
              .map(t -> VarkaTimeCompiler.minuteOfLocal(t, sink));
      case Second s when VarkaTypes.isLtz(s.child().dataType()) ->
          () -> minuteOperand(s, s.timeZoneId(), s.child(), inputs, literals, sink)
              .map(t -> VarkaTimeCompiler.secondOfLocal(t, sink));
      // The decimal compiler lowers it, as an output or a decimal operand, without passing here.
      case SecondWithFraction s when VarkaTypes.isLtz(s.child().dataType()) ->
          () -> sink.decline(FRACTION_REASON, s);
      case Cast c when DataTypes.DateType.equals(c.dataType())
          && VarkaTypes.isLtz(c.child().dataType()) ->
          // The same in every evaluation mode: no instant is without a local date.
          () -> local(c, c.timeZoneId(), c.child(), inputs, literals, sink)
              .map(t -> VarkaNodeCompiler.dateOfLocal(t, sink));
      // Spark raises in every mode where the local time is no long; that batch declines.
      case Cast c when VarkaTypes.isNtz(c.dataType())
          && VarkaTypes.isLtz(c.child().dataType()) ->
          () -> local(c, c.timeZoneId(), c.child(), inputs, literals, sink);
      // Every instant has a local time of day, so no mode raises: a batch that leaves the kernel
      // near an end of a long is answered by the row engine.
      case Cast c when c.dataType() instanceof TimeType to
          && VarkaTypes.isLtz(c.child().dataType()) ->
          () -> local(c, c.timeZoneId(), c.child(), inputs, literals, sink)
              .flatMap(t -> VarkaTimeCompiler.timeOfLocal(
                  c, to, t, TWO_LANE_TIME_TRUNCATE_REASON, sink));
      case Cast c when VarkaTypes.isLtz(c.dataType())
          && VarkaTypes.isNtz(c.child().dataType()) ->
          // The same in every mode too: a batch with a result that is no long declines, and the
          // row engine raises, or answers null for a try_cast.
          () -> VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink)
              .flatMap(t -> toInstant(c, c.timeZoneId(), t, Resolve.EARLIER, sink));
      case Cast c when VarkaTypes.isLtz(c.dataType())
          && DataTypes.DateType.equals(c.child().dataType()) ->
          () -> instantOfDate(c, inputs, literals, sink);
      case SubtractTimestamps s when VarkaTypes.isLtz(s.left().dataType())
          && VarkaTypes.isLtz(s.right().dataType()) ->
          () -> s.legacyInterval()
              ? sink.decline("legacy CalendarInterval subtraction of two timestamps", s)
              : localDifference(s, s.timeZoneId(), s.right(), s.left(), inputs, literals, sink);
      case TimestampDiff d -> () -> zonedDifference(d, inputs, literals, sink);
      case MonthsBetween m -> () -> monthsBetween(m, inputs, literals, sink);
      // Over a nanosecond timestamp VarkaNanosCompiler builds these two on its first word.
      case FromUTCTimestamp f when VarkaTypes.isLtz(f.left().dataType()) ->
          () -> literalZone(f, f.right(), sink).flatMap(zone ->
              local(f, Option.apply(zone), f.left(), inputs, literals, sink));
      case ToUTCTimestamp u when VarkaTypes.isLtz(u.left().dataType()) ->
          () -> literalZone(u, u.right(), sink).flatMap(zone ->
              VarkaNodeCompiler.compileNode(u.left(), inputs, literals, sink).flatMap(t ->
                  toInstant(u, Option.apply(zone), t, Resolve.EARLIER, sink)));
      case ConvertTimezone c when VarkaTypes.isNtz(c.sourceTs().dataType()) ->
          () -> convertedTimezone(c, inputs, literals, sink);
      // Over a nanosecond timestamp, built as the two above.
      case TruncTimestamp t when VarkaTypes.isLtz(t.timestamp().dataType()) ->
          () -> truncated(t, inputs, literals, sink);
      case TimeBucket b when VarkaTypes.isLtz(b.ts().dataType())
          && b.bucketSize().dataType() instanceof DayTimeIntervalType ->
          () -> zonedBucket(b, inputs, literals, sink);
      case TimeBucket b when VarkaTypes.isLtz(b.ts().dataType())
          && b.bucketSize().dataType() instanceof YearMonthIntervalType ->
          () -> zonedMonthBucket(b, inputs, literals, sink);
      case StaticInvoke si when isMakeTimestamp(si) ->
          () -> madeOfDateAndTime(si, si.arguments().apply(2), inputs, literals, sink);
      case MakeTimestamp m when VarkaTypes.isLtz(m.dataType()) ->
          () -> madeOfFields(m, inputs, literals, sink);
      case TimestampAddInterval a when a.start().dataType() instanceof TimestampType
          && a.interval().dataType() instanceof DayTimeIntervalType ->
          () -> zonedPlusInterval(a, inputs, literals, sink);
      // The operands are compiled in the order of the TIMESTAMP_NTZ forms: the timestamp and then
      // the interval here, and the count first for timestampadd.
      case TimestampAddYMInterval a when VarkaTypes.isLtz(a.timestamp().dataType()) ->
          () -> instant(a, a.timestamp(), inputs, literals, sink).flatMap(instant ->
              VarkaChronoCompiler.compileMonths(a.interval(), inputs, literals, sink)
                  .flatMap(months ->
                      movedByMonths(a, a.timeZoneId(), instant, months, literals, sink)));
      case TimestampAdd n when VarkaTypes.isLtz(n.timestamp().dataType()) ->
          () -> VarkaChronoCompiler.isMonthUnit(n.unit())
              ? zonedTimestampAddMonths(n, inputs, literals, sink)
              : zonedTimestampAdd(n, inputs, literals, sink);
      default -> null;
    };
  }

  /**
   * {@code ts + dt} over a {@code TIMESTAMP}, as Spark's {@code timestampAddDayTime} has it. The
   * interval's whole days, truncated toward zero, are calendar days in the session zone: they move
   * the local time ({@link #movedOnTheClock}). The rest of the interval, of the same sign, is added
   * to the instant that comes of it. A row with no whole day keeps its instant on the way, since
   * its local time is not moved and the offset it kept is its own.
   *
   * <p>In a zone of one offset for ever every day is 24 hours, so it is one sum on the instant, the
   * {@code TIMESTAMP_NTZ} one. The sums are checked, and are parts of Spark's own: a lane that
   * leaves a long declines its batch, and the row engine raises Spark's error. {@code ts - dt} is
   * a sum with {@code UnaryMinus(dt)}, the interval family's checked negation.
   */
  private static Optional<VarkaVectorIR> zonedPlusInterval(
      TimestampAddInterval a,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (a.interval() instanceof Literal
        || (a.interval() instanceof UnaryMinus n && n.child() instanceof Literal)) {
      return literalMicros(a, sink).flatMap(micros ->
          instant(a, a.start(), inputs, literals, sink).flatMap(instant ->
              plusLiteral(a, instant, micros, sink)));
    }
    if (hasOneOffset(a.timeZoneId())) {
      return VarkaTimeCompiler.plusInterval(a, inputs, literals, sink);
    }
    return instant(a, a.start(), inputs, literals, sink).flatMap(instant ->
        VarkaIntervalCompiler.dayTimeOperand(
            a.interval(), "the added interval", inputs, literals, sink).flatMap(dt -> {
              long day = DateTimeConstants.MICROS_PER_DAY;
              VarkaVectorIR days = new IntArith(IntOp.MUL, Overflow.WRAP,
                  VarkaNodeCompiler.wholeUnitsOf(dt, day, sink), sink.longSlot(day));
              return movedOnTheClock(a, a.timeZoneId(), instant, days, sink).map(back ->
                  new IntArith(IntOp.ADD, Overflow.FAIL, back,
                      new IntArith(IntOp.SUB, Overflow.WRAP, dt, days)));
            }));
  }

  /**
   * The microseconds that {@code a} adds, where its interval is a literal. {@code ts - dt} arrives
   * as a sum with {@code UnaryMinus(dt)}. The optimizer folds that over a literal, but not in every
   * place, so it is folded here too, under the interval family's switch, whose node it is. The
   * least interval has no negation: Spark raises, so the row engine is left to do it.
   */
  private static Optional<Long> literalMicros(TimestampAddInterval a, DeclineSink sink) {
    if (a.interval() instanceof Literal l && l.value() instanceof Long micros) {
      return Optional.of(micros);
    }
    if (a.interval() instanceof UnaryMinus n && n.child() instanceof Literal l
        && l.value() instanceof Long micros) {
      return VarkaNodeCompiler.<Long>inFamily(VarkaFamily.INTERVAL,
          () -> micros == Long.MIN_VALUE
              ? sink.decline(LEAST_INTERVAL_REASON, n) : Optional.of(-micros), n, sink);
    }
    return sink.decline(NULL_INTERVAL_REASON, a);
  }

  private static Optional<VarkaVectorIR> plusLiteral(
      TimestampAddInterval a, VarkaVectorIR instant, long micros, DeclineSink sink) {
    long rest = micros % DateTimeConstants.MICROS_PER_DAY;
    long days = micros - rest;
    if (days == 0 || hasOneOffset(a.timeZoneId())) {
      return Optional.of(plusChecked(instant, micros, sink));
    }
    return movedOnTheClock(a, a.timeZoneId(), instant, sink.longSlot(days), sink)
        .map(back -> rest == 0 ? back : plusChecked(back, rest, sink));
  }

  /**
   * {@code timestampadd} over a {@code TIMESTAMP} by a unit up to a week, as Spark's {@code
   * timestampAdd} has it: the {@code TIMESTAMP_NTZ} sum on the instant for a unit under a day,
   * which reads no zone, and in a zone of one offset for ever. A count of days or weeks moves the
   * local time in any other ({@link #movedOnTheClock}), under the same guard on the count.
   */
  private static Optional<VarkaVectorIR> zonedTimestampAdd(
      TimestampAdd n,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!DAY_UNITS.contains(n.unit().toUpperCase(Locale.ROOT)) || hasOneOffset(n.timeZoneId())) {
      return VarkaTimeCompiler.timestampAdd(n, inputs, literals, sink);
    }
    return VarkaTimeCompiler.timestampAddAmount(n, inputs, literals, sink).flatMap(days ->
        instant(n, n.timestamp(), inputs, literals, sink).flatMap(instant ->
            movedOnTheClock(n, n.timeZoneId(), instant, days, sink)));
  }

  /**
   * {@code instant} moved by {@code days}, whole days in microseconds, on the clock of the time
   * zone: the sum is of the local time, checked, and becomes an instant again by the offset it had
   * where the clocks repeated it.
   */
  private static Optional<VarkaVectorIR> movedOnTheClock(Expression whole,
      Option<String> timeZoneId, VarkaVectorIR instant, VarkaVectorIR days, DeclineSink sink) {
    return toLocal(whole, timeZoneId, instant, sink).flatMap(local ->
        toInstantKept(whole, timeZoneId, new IntArith(IntOp.ADD, Overflow.FAIL, local, days),
            new IntArith(IntOp.SUB, Overflow.WRAP, local, instant), sink));
  }

  /** {@code timestampadd} over a {@code TIMESTAMP} by months, quarters or years. */
  private static Optional<VarkaVectorIR> zonedTimestampAddMonths(
      TimestampAdd n,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return VarkaChronoCompiler.timestampAddMonthsCount(n, inputs, literals, sink)
        .flatMap(months -> instant(n, n.timestamp(), inputs, literals, sink).flatMap(instant ->
            movedByMonths(n, n.timeZoneId(), instant, months, literals, sink)));
  }

  /**
   * {@code instant} moved by {@code months} on the calendar of the time zone, as Spark's {@code
   * timestampAddMonths} has it: the date of the local time moves, held to the end of the month it
   * lands in, the time of day stays, and the local time becomes an instant again by the offset it
   * had where the clocks repeated it. In a zone of one offset for ever the instant moves by as many
   * days as the date. A day outside the calendar's range and a count outside {@code AddMonths}'
   * decline their batch, which the row engine answers.
   */
  private static Optional<VarkaVectorIR> movedByMonths(Expression whole,
      Option<String> timeZoneId, VarkaVectorIR instant, VarkaVectorIR months,
      VarkaSlotTable literals, DeclineSink sink) {
    return toLocal(whole, timeZoneId, instant, sink).flatMap(local -> hasOneOffset(timeZoneId)
        ? VarkaChronoCompiler.monthShift(whole, instant, local, months, literals, sink)
        : VarkaChronoCompiler.localPlusMonths(whole, local, months, literals, sink)
            .flatMap(moved -> toInstantKept(whole, timeZoneId, moved,
                new IntArith(IntOp.SUB, Overflow.WRAP, local, instant), sink)));
  }

  /** The value of {@code operand}, a {@code TIMESTAMP}. */
  private static Optional<VarkaVectorIR> instant(Expression whole, Expression operand,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.compileNode(operand, inputs, literals, sink).flatMap(instant ->
        instant.laneType() != LaneType.LONG
            ? sink.decline(LANE_REASON, whole) : Optional.of(instant));
  }

  /** Whether {@code id} names a time zone, by Spark's reading of it. */
  static boolean resolves(String id) {
    try {
      return DateTimeUtils.getZoneId(id) != null;
    } catch (DateTimeException e) {
      return false;
    }
  }

  /** Whether {@code timeZoneId} is a zone whose offset never changes. */
  static boolean hasOneOffset(Option<String> timeZoneId) {
    try {
      return timeZoneId.isDefined()
          && DateTimeUtils.getZoneId(timeZoneId.get()).normalized() instanceof ZoneOffset;
    } catch (DateTimeException e) {
      return false;
    }
  }

  private static VarkaVectorIR plusChecked(VarkaVectorIR value, long micros, DeclineSink sink) {
    return new IntArith(IntOp.ADD, Overflow.FAIL, value, sink.longSlot(micros));
  }

  /**
   * {@code end - start} over two {@code TIMESTAMP}s, in microseconds: the difference of their local
   * times in the session time zone, as Spark's {@code subtractTimestamps} has it, so that a day in
   * which the clocks move is one day. In a zone of one offset for ever the offset cancels, and it
   * is the difference of the instants. The subtraction is checked: a batch whose difference is no
   * long declines, and the row engine raises Spark's error.
   */
  private static Optional<VarkaVectorIR> localDifference(
      Expression whole,
      Option<String> timeZoneId,
      Expression start,
      Expression end,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return differenceOperand(whole, timeZoneId, end, inputs, literals, sink).flatMap(to ->
        differenceOperand(whole, timeZoneId, start, inputs, literals, sink).map(from ->
            new IntArith(IntOp.SUB, Overflow.FAIL, to, from)));
  }

  /** What {@link #localDifference} subtracts for {@code operand}: an instant or its local time. */
  private static Optional<VarkaVectorIR> differenceOperand(
      Expression whole,
      Option<String> timeZoneId,
      Expression operand,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!hasOneOffset(timeZoneId)) {
      return local(whole, timeZoneId, operand, inputs, literals, sink);
    }
    return instant(whole, operand, inputs, literals, sink);
  }

  /**
   * {@code timestampdiff}: by months or longer {@link #monthsDifference}, and by a unit up to a
   * week the whole units in {@link #localDifference}, truncated toward zero, as Spark counts them
   * between the two local times. A difference past a long declines the batch for every unit. Spark
   * raises there for {@code MICROSECOND} alone, and the row engine answers the others.
   *
   * <p>A day and a week divide any long exactly ({@link VarkaNodeCompiler#wholeUnitsOf}). A shorter
   * unit does not, so the whole days are taken out first: with {@code q} days and the rest {@code
   * r}, the answer is {@code q} times the units of a day plus the units in {@code r}. Both have the
   * sign of the difference, so truncating {@code r}'s quotient truncates the sum. No step but the
   * subtraction can leave a long.
   */
  private static Optional<VarkaVectorIR> zonedDifference(
      TimestampDiff d,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (VarkaChronoCompiler.isMonthUnit(d.unit())) {
      return monthsDifference(d, inputs, literals, sink);
    }
    // Before an operand is compiled, so that a refused unit leaves no zone and no literal.
    Long unit = MICROS_PER_TIMESTAMPDIFF_UNIT.get(d.unit().toUpperCase(Locale.ROOT));
    if (unit == null) {
      return sink.decline("timestampdiff by " + d.unit() + ", not a unit of a microsecond "
          + "timestamp", d);
    }
    return localDifference(
        d, d.timeZoneId(), d.startTimestamp(), d.endTimestamp(), inputs, literals, sink)
        .map(micros -> wholeUnits(micros, unit, sink));
  }

  /**
   * {@code months_between(ts1, ts2, roundOff)}, as Spark's {@code monthsBetween} has it: the months
   * between the two local dates, and a fraction of 31 days for the days and the seconds past them
   * ({@link VarkaChronoCompiler#fractionalMonths}). The seconds are those since the instant at
   * which the local day began, not the clock's: an hour that the clocks repeated counts twice.
   */
  private static Optional<VarkaVectorIR> monthsBetween(
      MonthsBetween m, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // Before the operands are compiled, so that a refused form leaves no zone and no literal.
    if (!(m.roundOff() instanceof Literal l && l.value() instanceof Boolean roundOff)) {
      return sink.decline(ROUND_OFF_REASON, m);
    }
    if (sink.declinesTwoLaneChecks()
        && (roundOff || VarkaTimeCompiler.conversionsFallBack(sink))) {
      return sink.decline(TWO_LANE_MONTHS_REASON, m);
    }
    return dayAndSeconds(m, m.date1(), inputs, literals, sink).flatMap(later ->
        dayAndSeconds(m, m.date2(), inputs, literals, sink).flatMap(earlier ->
            VarkaChronoCompiler.fractionalMonths(m, later, earlier, roundOff, literals, sink)));
  }

  /**
   * The local date of {@code operand} and the whole seconds since it began. No local day of any
   * zone begins three days before an instant of it: a day is 24 hours on the clock, and no two
   * offsets differ by more than 36.
   */
  private static Optional<VarkaChronoCompiler.DayAndSeconds> dayAndSeconds(MonthsBetween m,
      Expression operand, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Option<String> zone = m.timeZoneId();
    return instant(m, operand, inputs, literals, sink).flatMap(instant ->
        toLocal(m, zone, instant, sink).flatMap(local -> {
          Optional<VarkaVectorIR> since = hasOneOffset(zone)
              ? Optional.of(VarkaNodeCompiler.microsOfDay(local, sink))
              : toInstant(m, zone, cutTo(DateTimeConstants.MICROS_PER_DAY, local, sink),
                  Resolve.GAP_END, sink)
                  .map(began -> new IntArith(IntOp.SUB, Overflow.WRAP, instant, began));
          return since.map(micros -> new VarkaChronoCompiler.DayAndSeconds(
              VarkaNodeCompiler.dateOfLocal(local, sink),
              new NarrowLane(new ConstDivide(micros, DateTimeConstants.MICROS_PER_SECOND,
                  3 * DateTimeConstants.MICROS_PER_DAY))));
        }));
  }

  /**
   * {@code timestampdiff} by months, quarters or years, between the two local times ({@link
   * VarkaChronoCompiler#monthsBetween}). In a zone of one offset for ever the difference is of the
   * instants, and the start's date alone reads the offset.
   */
  private static Optional<VarkaVectorIR> monthsDifference(
      TimestampDiff d,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Option<String> zone = d.timeZoneId();
    return differenceOperand(d, zone, d.endTimestamp(), inputs, literals, sink).flatMap(to ->
        differenceOperand(d, zone, d.startTimestamp(), inputs, literals, sink).flatMap(from ->
            (hasOneOffset(zone) ? toLocal(d, zone, from, sink) : Optional.of(from))
                .flatMap(start -> VarkaChronoCompiler.monthsBetween(d, d.unit(), start,
                    new IntArith(IntOp.SUB, Overflow.FAIL, to, from), literals, sink))));
  }

  private static VarkaVectorIR wholeUnits(VarkaVectorIR micros, long unit, DeclineSink sink) {
    if (unit == 1) {
      return micros;
    }
    long day = DateTimeConstants.MICROS_PER_DAY;
    if (unit >= day) {
      return VarkaNodeCompiler.wholeUnitsOf(micros, unit, sink);
    }
    VarkaVectorIR days = VarkaNodeCompiler.wholeUnitsOf(micros, day, sink);
    VarkaVectorIR rest = new IntArith(IntOp.SUB, Overflow.WRAP, micros,
        new IntArith(IntOp.MUL, Overflow.WRAP, days, sink.longSlot(day)));
    return new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.MUL, Overflow.WRAP, days, sink.longSlot(day / unit)),
        new ConstDivide(rest, unit, day));
  }

  /**
   * {@code CAST(d AS TIMESTAMP)}: the instant at which the day begins in the session time zone,
   * Spark's {@code daysToMicros(d, zone)} in every mode. That is the instant of the day's midnight,
   * and for a midnight that the clocks skipped the instant at which the gap ends. The midnight is
   * {@code CAST(d AS TIMESTAMP_NTZ)}, with its guard: a day whose midnight is no long declines its
   * batch, and the row engine raises, or nulls under {@code try_cast}.
   */
  private static Optional<VarkaVectorIR> instantOfDate(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink).flatMap(d ->
        d.laneType() != LaneType.INT
            ? sink.decline("a date operand that is not on the int lane", c)
            : toInstant(c, c.timeZoneId(),
                VarkaNodeCompiler.midnightOf(VarkaNodeCompiler.ntzMidnightDay(d), sink),
                Resolve.GAP_END, sink));
  }

  /**
   * {@code convert_timezone(source, target, ntz)}: the instant at which a clock in the source zone
   * shows {@code ntz}, as the cast of a {@code TIMESTAMP_NTZ} to {@code TIMESTAMP} finds it, and
   * what a clock in the target zone shows then. Between equal zones it is both steps too: a time
   * that the clocks skipped comes back later by the length of the gap. The form with no source
   * zone arrives with the session's as a literal, which the optimizer puts in.
   *
   * <p>Spark's instant between the two steps may lie past the ends of a long, since only its
   * answer has to be one. A kernel's may not, so it declines the batch of such a row.
   */
  private static Optional<VarkaVectorIR> convertedTimezone(
      ConvertTimezone c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return literalZone(c, c.sourceTz(), sink).flatMap(source ->
        literalZone(c, c.targetTz(), sink).flatMap(target ->
            VarkaNodeCompiler.compileNode(c.sourceTs(), inputs, literals, sink)
                .flatMap(t -> toInstant(c, Option.apply(source), t, Resolve.EARLIER, sink))
                .flatMap(instant -> toLocal(c, Option.apply(target), instant, sink))));
  }

  /**
   * {@code time_bucket(width, ts, origin)} by a day-time width. Under a day the buckets are counted
   * from the origin's instant and no time zone is read, so it is the {@code TIMESTAMP_NTZ} form
   * over the instant. From a day up Spark steps the origin by calendar days in the zone. Where the
   * zone has one offset for ever that is the same, and else {@link #bucketOfDays}.
   */
  private static Optional<VarkaVectorIR> zonedBucket(
      TimeBucket b, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Long> ofDays = VarkaTimeCompiler.foldedQuantity(b.bucketSize())
        .filter(width -> width >= DateTimeConstants.MICROS_PER_DAY);
    if (ofDays.isEmpty() || hasOneOffset(b.timeZoneId())) {
      return VarkaTimeCompiler.timeBucket(b, inputs, literals, sink);
    }
    // Before the operand is compiled, so that a refused width leaves no zone and no literal.
    long width = ofDays.get();
    if (width % DateTimeConstants.MICROS_PER_DAY != 0) {
      return sink.decline(PART_DAY_BUCKET_REASON, b);
    }
    Optional<Long> origin = VarkaTimeCompiler.foldedQuantity(b.originTs());
    if (origin.isEmpty()) {
      return sink.decline(VarkaTimeCompiler.NULL_BUCKET_REASON, b);
    }
    long at = origin.get();
    if (width > WIDEST_BUCKET || at < -FARTHEST_ORIGIN || at > FARTHEST_ORIGIN) {
      return sink.decline(FAR_BUCKET_REASON, b);
    }
    return localOrigin(b, at, sink)
        .flatMap(first -> bucketOfDays(b, width, at, first, inputs, literals, sink));
  }

  /** The local time of {@code origin}, the literal origin of {@code b}, by Spark's own rules. */
  private static Optional<Long> localOrigin(TimeBucket b, long origin, DeclineSink sink) {
    if (b.timeZoneId().isEmpty()) {
      return sink.decline(NO_ZONE_REASON, b);
    }
    String id = b.timeZoneId().get();
    try {
      return Optional.of(DateTimeUtils.fromUTCTime(origin, id));
    } catch (DateTimeException e) {
      return sink.decline(unresolvedReason(id), b);
    }
  }

  /**
   * The start of the bucket of {@code width}, whole days, that a timestamp falls in, where the
   * offset of the zone changes. Spark's bucket {@code k} starts {@code k * width} after the
   * origin's local time {@code first}, on the clock, and that local time becomes an instant by the
   * offset the origin has where it can ({@link #toInstantKept}). Spark steps from an estimate of
   * {@code k} to the last bucket that starts at or before the timestamp.
   *
   * <p>Here {@code k} is found on the clock too, by a floor division of the timestamp's local time,
   * and that is Spark's bucket or the one beside it. A start and the timestamp stand in another
   * order as instants than on the clock only where their two offsets differ by more than they are
   * apart, and that is never more than a bucket. For two days or more it is so in any zone, since
   * no two offsets differ by more than 36 hours. For one day it is so in the JDK's data, where two
   * offsets that hold within five days of each other differ by 24 at most. So the last of three
   * starts that is not past the timestamp is the answer.
   *
   * <p>The timestamp, and its distance from the origin, are held so far from the ends of a long
   * that neither a step here nor one of Spark's search leaves a long. The row engine takes any
   * other batch, and answers or raises.
   */
  private static Optional<VarkaVectorIR> bucketOfDays(TimeBucket b, long width, long origin,
      long first, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // Three buckets and the offsets of two instants are the farthest a step goes.
    long room = 4 * width + 2 * DateTimeConstants.MICROS_PER_DAY;
    return instant(b, b.ts(), inputs, literals, sink).flatMap(ts -> {
      var held = new GuardedRange(ts, Long.MIN_VALUE + room + Math.max(first, 0),
          Long.MAX_VALUE - room + Math.min(first, 0));
      return toLocal(b, b.timeZoneId(), held, sink).flatMap(local -> {
        var days = new IntArith(IntOp.MUL, Overflow.WRAP,
            VarkaNodeCompiler.floorDivLong(plusWrapping(local, -first, sink), width, sink),
            sink.longSlot(width));
        var kept = sink.longSlot(first - origin);
        return bucketStart(b, days, first + width, kept, sink).flatMap(next ->
            bucketStart(b, days, first, kept, sink).flatMap(start ->
                bucketStart(b, days, first - width, kept, sink).map(previous ->
                    new IfElse(new Compare(CompareOp.LE, next, held), next,
                        new IfElse(new Compare(CompareOp.LE, start, held), start, previous)))));
      });
    });
  }

  /**
   * {@code time_bucket(width, ts, origin)} by a year-month width, as Spark's {@code
   * timeBucketYMInterval} has it. Bucket {@code k} starts at the origin moved by {@code k} widths
   * on the calendar of the zone, its day held to the end of the month it lands in, and that local
   * time becomes an instant by the offset the origin has where it can ({@link #toInstantKept}).
   * Spark takes {@code k} from the months between the two local dates, floored, and steps back once
   * where that bucket starts past the timestamp. So does the kernel, from the origin both times,
   * and it compares the instants, whose order a change of offset can turn from the clock's.
   *
   * <p>Where the zone has one offset for ever it is the {@code TIMESTAMP_NTZ} form over the local
   * time. A batch goes to the row engine as it does there: for a date outside the calendar's range
   * and for a bucket more than about 2048 years from the origin.
   */
  private static Optional<VarkaVectorIR> zonedMonthBucket(
      TimeBucket b, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // Before the operand is compiled, so that a refused width leaves no zone and no literal.
    Optional<Long> origin = VarkaTimeCompiler.foldedQuantity(b.originTs());
    if (origin.isEmpty()) {
      return sink.decline(VarkaChronoCompiler.NULL_MONTH_BUCKET_REASON, b);
    }
    long at = origin.get();
    if (at < -FARTHEST_ORIGIN || at > FARTHEST_ORIGIN) {
      return sink.decline(VarkaChronoCompiler.FAR_MONTH_ORIGIN_REASON, b);
    }
    return localOrigin(b, at, sink).flatMap(first ->
        VarkaChronoCompiler.monthGrid(b, first, sink).flatMap(grid -> hasOneOffset(b.timeZoneId())
            ? monthsUnderOneOffset(b, grid, inputs, literals, sink)
            : monthsWithinChanges(b, grid, first - at, inputs, literals, sink)));
  }

  private static Optional<VarkaVectorIR> monthsUnderOneOffset(TimeBucket b, MonthGrid grid,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (grid.dividesTwiceAtTwoLanes(sink)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_TIME_BUCKET_REASON, b);
    }
    return local(b, b.timeZoneId(), b.ts(), inputs, literals, sink)
        .flatMap(local -> VarkaChronoCompiler.monthBucketStart(b, local, grid, literals, sink))
        .flatMap(start -> toInstant(b, b.timeZoneId(), start, Resolve.EARLIER, sink));
  }

  /** {@code offset} is the origin's, in microseconds. */
  private static Optional<VarkaVectorIR> monthsWithinChanges(TimeBucket b, MonthGrid grid,
      long offset, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return instant(b, b.ts(), inputs, literals, sink).flatMap(ts ->
        toLocal(b, b.timeZoneId(), ts, sink)
            .flatMap(local -> VarkaChronoCompiler.monthStarts(b, local, grid, literals, sink))
            .flatMap(starts -> {
              var kept = sink.longSlot(offset);
              return toInstantKept(b, b.timeZoneId(), starts.candidate(), kept, sink).flatMap(
                  start -> toInstantKept(b, b.timeZoneId(), starts.previous(), kept, sink).map(
                      previous -> new IfElse(
                          new Compare(CompareOp.LE, start, ts), start, previous)));
            }));
  }

  /** The instant of the local time {@code days + from}, by the offset {@code kept} where it can. */
  private static Optional<VarkaVectorIR> bucketStart(TimeBucket b, VarkaVectorIR days, long from,
      VarkaVectorIR kept, DeclineSink sink) {
    return toInstantKept(b, b.timeZoneId(), plusWrapping(days, from, sink), kept, sink);
  }

  /** {@code value + micros}, which the caller knows to be a long. */
  private static VarkaVectorIR plusWrapping(VarkaVectorIR value, long micros, DeclineSink sink) {
    return micros == 0 ? value
        : new IntArith(IntOp.ADD, Overflow.WRAP, value, sink.longSlot(micros));
  }

  /**
   * Whether {@code si} is Spark's {@code makeTimestamp(date, time, zone)}. {@code make_timestamp},
   * {@code make_timestamp_ltz} and their {@code try_} forms arrive as it when they are given a date
   * and a time, the date alone standing for its midnight. So does a {@code TIME} cast to {@code
   * TIMESTAMP}, with the query's current date as a literal. No zone given is the session's, a
   * literal.
   */
  private static boolean isMakeTimestamp(StaticInvoke si) {
    return si.staticObject() == DateTimeUtils$.class && "makeTimestamp".equals(si.functionName())
        && si.arguments().length() == 3 && VarkaTypes.isLtz(si.dataType());
  }

  /**
   * {@code makeTimestamp(date, time, zoneId)}, or a call of the same first two arguments whose zone
   * comes later: the local time {@code make_timestamp_ntz} makes of the two, and the instant at
   * which a clock in the zone shows it, the earlier one of a repeated time. A skipped time moves
   * later by the length of the gap, a skipped midnight too, where the cast of the {@code DATE}
   * gives the end of the gap. Spark raises in every form, the {@code try_} ones too, where the
   * answer is no long; the batch of such a row declines.
   */
  static Optional<VarkaVectorIR> madeOfDateAndTime(StaticInvoke si, Expression zoneId,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    var args = CollectionConverters.asJava(si.arguments());
    return literalZone(si, zoneId, sink).flatMap(zone ->
        VarkaTimeCompiler.makeTimestampNtz(si, "make_timestamp", args.get(0), args.get(1),
            TWO_LANE_MAKE_REASON, inputs, literals, sink)
            .flatMap(local -> toInstant(si, Option.apply(zone), local, Resolve.EARLIER, sink)));
  }

  /**
   * {@code make_timestamp} of six fields where its type is {@code TIMESTAMP}: the local time {@link
   * VarkaMakeTimestampCompiler#localMicros} makes of them, and its instant by the rule of {@link
   * #madeOfDateAndTime}. Spark rolls 60 seconds into the next minute on the clock before it reads
   * the zone, and the local time here is past that step too.
   */
  private static Optional<VarkaVectorIR> madeOfFields(MakeTimestamp m, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Option<String> session = m.timeZoneId();
    Optional<Option<String>> zone = m.timezone().isEmpty() ? Optional.of(session)
        : literalZone(m, m.timezone().get(), sink).map(Option::apply);
    return zone.flatMap(id ->
        VarkaMakeTimestampCompiler.localMicros(m, inputs, literals, sink)
            .flatMap(local -> toInstant(m, id, local, Resolve.EARLIER, sink)));
  }

  /**
   * The id that {@code zone}, the time zone argument of {@code whole}, holds. Whether the id names
   * a zone is left to the conversion that reads it, which declines one that does not; the row
   * engine then raises Spark's error.
   */
  static Optional<String> literalZone(
      Expression whole, Expression zone, DeclineSink sink) {
    if (!(zone instanceof Literal l)) {
      return sink.decline(ZONE_COLUMN_REASON, whole);
    }
    return l.value() == null
        ? sink.decline(NULL_ZONE_REASON, whole) : Optional.of(l.value().toString());
  }

  /**
   * {@code date_trunc(unit, ts)} for a literal unit, as Spark's {@code truncTimestamp} has it. The
   * offset of a zone is whole seconds, so a cut to a second or finer is of the instant itself. A
   * coarser one is of the local time, which then becomes an instant again:
   *
   * <ul>
   *   <li>to a minute, an hour or a day by the offset the row's own instant has, where the cut
   *   time is repeated;</li>
   *   <li>above a day by that rule too, but a midnight that the clocks skipped becomes the end of
   *   the gap. So the midnight is first resolved by {@code GAP_END} and shown on the clock again,
   *   which changes it only where it was skipped.</li>
   * </ul>
   *
   * <p>In a zone of one offset for ever no local time is skipped or repeated, and one way back
   * serves every unit. Each cut is checked or its day is held to a range, so a batch in which a
   * step leaves a long goes to the row engine, which answers or raises as Spark does.
   */
  private static Optional<VarkaVectorIR> truncated(
      TruncTimestamp t, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // Before the operand is compiled, so that a refused unit leaves no zone and no literal.
    if (!(t.format() instanceof Literal unit)) {
      return sink.decline(UNIT_COLUMN_REASON, t);
    }
    int level = DateTimeUtils.parseTruncLevel((UTF8String) unit.value());
    if (level == DateTimeUtils$.MODULE$.TRUNC_INVALID()) {
      return sink.decline(NO_UNIT_REASON, t);
    }
    if (level > DateTimeUtils$.MODULE$.TRUNC_TO_MICROSECOND()
        && level < DateTimeUtils$.MODULE$.TRUNC_TO_DAY()
        && sink.declinesTwoLaneChecks() && VarkaTimeCompiler.conversionsFallBack(sink)) {
      return sink.decline(TWO_LANE_CUT_REASON, t);
    }
    // In a zone with changes the way back to an instant declines by its own reason. The first word
    // of a nanosecond timestamp keeps its kernel, timed ahead of the row path in UTC.
    if (level == DateTimeUtils$.MODULE$.TRUNC_TO_DAY() && sink.declinesTwoLaneChecks()
        && hasOneOffset(t.timeZoneId())
        && CollectionConverters.asJava(t.timestamp().children()).stream()
            .noneMatch(c -> VarkaTypes.isNanos(c.dataType()))) {
      return sink.decline(TWO_LANE_DAY_CUT_REASON, t);
    }
    return VarkaNodeCompiler.compileNode(t.timestamp(), inputs, literals, sink).flatMap(instant ->
        instant.laneType() != LaneType.LONG
            ? sink.decline(LANE_REASON, t) : truncated(t, instant, level, literals, sink));
  }

  private static Optional<VarkaVectorIR> truncated(TruncTimestamp t, VarkaVectorIR instant,
      int level, VarkaSlotTable literals, DeclineSink sink) {
    var units = DateTimeUtils$.MODULE$;
    if (level == units.TRUNC_TO_MICROSECOND()) {
      return Optional.of(instant);
    }
    if (level == units.TRUNC_TO_MILLISECOND()) {
      return Optional.of(cutTo(DateTimeConstants.MICROS_PER_MILLIS, instant, sink));
    }
    if (level == units.TRUNC_TO_SECOND()) {
      return Optional.of(cutTo(DateTimeConstants.MICROS_PER_SECOND, instant, sink));
    }
    Option<String> zone = t.timeZoneId();
    return toLocal(t, zone, instant, sink).flatMap(local -> {
      VarkaVectorIR kept = new IntArith(IntOp.SUB, Overflow.WRAP, local, instant);
      if (level <= units.TRUNC_TO_DAY()) {
        long unit = level == units.TRUNC_TO_MINUTE() ? DateTimeConstants.MICROS_PER_MINUTE
            : level == units.TRUNC_TO_HOUR() ? DateTimeConstants.MICROS_PER_HOUR
            : DateTimeConstants.MICROS_PER_DAY;
        return toInstantKept(t, zone, cutTo(unit, local, sink), kept, sink);
      }
      // The calendar's days are held to a range whose midnights are all longs. A week's are not.
      Optional<VarkaVectorIR> midnight =
          VarkaChronoCompiler.firstDayOfLocal(t, local, level, literals, sink).map(day ->
              VarkaNodeCompiler.midnightOf(level == units.TRUNC_TO_WEEK()
                  ? VarkaNodeCompiler.ntzMidnightDay(day) : new WidenLane(day), sink));
      return hasOneOffset(zone)
          ? midnight.flatMap(m -> toInstant(t, zone, m, Resolve.EARLIER, sink))
          : midnight.flatMap(m -> toInstant(t, zone, m, Resolve.GAP_END, sink))
              .flatMap(began -> toLocal(t, zone, began, sink))
              .flatMap(shown -> toInstantKept(t, zone, shown, kept, sink));
    });
  }

  /**
   * {@code micros} less what is past its last whole {@code unit}, a day or a unit that divides a
   * day. A shorter unit's odd part is too small for an exact division of every long ({@link
   * VarkaNodeCompiler#floorDivLong}), so it divides the time of day. The difference alone can leave
   * a long, and is checked.
   */
  private static VarkaVectorIR cutTo(long unit, VarkaVectorIR micros, DeclineSink sink) {
    VarkaVectorIR rest = VarkaNodeCompiler.microsOfDay(micros, sink);
    if (unit < DateTimeConstants.MICROS_PER_DAY) {
      rest = new IntArith(IntOp.SUB, Overflow.WRAP, rest,
          new IntArith(IntOp.MUL, Overflow.WRAP,
              new ConstDivide(rest, unit, DateTimeConstants.MICROS_PER_DAY),
              sink.longSlot(unit)));
    }
    return new IntArith(IntOp.SUB, Overflow.FAIL, micros, rest);
  }

  /** The local time of {@code operand}, a {@code TIMESTAMP}, in {@code whole}'s time zone. */
  private static Optional<VarkaVectorIR> local(
      Expression whole,
      Option<String> timeZoneId,
      Expression operand,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return VarkaNodeCompiler.compileNode(operand, inputs, literals, sink)
        .flatMap(instant -> toLocal(whole, timeZoneId, instant, sink));
  }

  /**
   * {@link #clockOperand} for {@code whole}, a {@code minute} or a {@code second}, which a host of
   * two long lanes without AVX512DQ may leave to the row engine: in every time zone where the
   * division keeps its mask, and else, with {@link VarkaEmitOptions#clockTurns} off, in one of a
   * single offset other than zero, whose guard is a mask.
   */
  private static Optional<VarkaVectorIR> minuteOperand(
      Expression whole,
      Option<String> timeZoneId,
      Expression operand,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (VarkaTimeCompiler.declinesMinute(sink)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_MINUTE_REASON, whole);
    }
    if (sink.declinesTwoLaneChecks() && VarkaTimeCompiler.conversionsFallBack(sink)
        && !sink.options().clockTurns() && fixedOffset(timeZoneId) != 0) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FIXED_ZONE_MINUTE_REASON, whole);
    }
    return clockOperand(whole, timeZoneId, operand, inputs, literals, sink);
  }

  /**
   * What {@code whole}, a field of the clock, is the field of: {@link #local}, or under a fixed
   * offset other than zero a count that differs from it by whole days alone, which the field does
   * not read. Spark answers the field of every instant, so here no batch declines.
   *
   * <p>With the offset {@code o} brought into {@code [-day, 0)}, the count is {@code x + o} for an
   * instant {@code x} from 1970 on and {@code x + o + day} for one before, so neither wraps
   * ({@code zone_fold.smt2}), and no mask guards it. The offset is a literal, so every offset has
   * one kernel class. With {@link VarkaEmitOptions#clockTurns} off it is {@link #local} too.
   */
  private static Optional<VarkaVectorIR> clockOperand(
      Expression whole,
      Option<String> timeZoneId,
      Expression operand,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    long offset = fixedOffset(timeZoneId);
    if (offset == 0 || !sink.options().clockTurns()) {
      return local(whole, timeZoneId, operand, inputs, literals, sink);
    }
    long day = DateTimeConstants.MICROS_PER_DAY;
    return VarkaNodeCompiler.compileNode(operand, inputs, literals, sink).flatMap(x -> {
      if (x.laneType() != LaneType.LONG) {
        return toLocal(whole, timeZoneId, x, sink);
      }
      var before = new BitOp(BitOpKind.SHR, x, sink.longSlot(Long.SIZE - 1));
      var down = new IntArith(IntOp.ADD, Overflow.WRAP,
          new BitOp(BitOpKind.AND, before, sink.longSlot(day)),
          sink.longSlot(Math.floorMod(offset, day) - day));
      return Optional.of(new IntArith(IntOp.ADD, Overflow.WRAP, x, down));
    });
  }

  /**
   * The offset in microseconds that {@link #toLocal} adds in the time zone: 0 under UTC, and where
   * the offset changes or there is no such zone.
   */
  private static long fixedOffset(Option<String> timeZoneId) {
    if (timeZoneId.isEmpty()) {
      return 0;
    }
    try {
      return DateTimeUtils.getZoneId(timeZoneId.get()).normalized() instanceof ZoneOffset offset
          ? offset.getTotalSeconds() * VarkaChronoZoneChanges.MICROS : 0;
    } catch (DateTimeException e) {
      return 0;
    }
  }

  /**
   * The local time of {@code instant} in the time zone {@code timeZoneId}, both in microseconds, or
   * empty where no kernel can compute it, with the reason noted against {@code whole}.
   *
   * <ul>
   *   <li>Where the zone has one offset for ever, no node reads a zone. Under UTC the local time is
   *   the instant. Under another offset it is their sum, the offset a literal, for the instants
   *   that are at least 18 hours from the ends of a long: a batch with any other declines, since
   *   the sum might not be a long. The bounds are those of the greatest offset, so that every
   *   offset has one kernel class.</li>
   *   <li>Where the offset changes, the local time is a {@link ToLocal} node, which names the zone
   *   by its index in the kernel's list. The offsets of a batch come from the range of the
   *   node's operand, so a node with no range rule in it declines.</li>
   * </ul>
   *
   * <p>The rules are those of the JVM that compiles. A task compiles its own kernels, so a kernel
   * follows the rules that the row path of the same executor follows.
   */
  static Optional<VarkaVectorIR> toLocal(
      Expression whole, Option<String> timeZoneId, VarkaVectorIR instant, DeclineSink sink) {
    return converted(whole, timeZoneId, instant, 1, zone -> new ToLocal(instant, zone),
        TwoLaneForm.TO_LOCAL, sink);
  }

  /**
   * {@code extract(SECOND FROM ts)}: {@link VarkaTimeCompiler#microsOfLocalMinute} of the local
   * time.
   */
  static Optional<VarkaVectorIR> fractionalSecond(SecondWithFraction s, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (VarkaTimeCompiler.declinesFraction(sink)) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FRACTION_REASON, s);
    }
    return local(s, s.timeZoneId(), s.child(), inputs, literals, sink)
        .map(t -> VarkaTimeCompiler.microsOfLocalMinute(t, sink));
  }

  /**
   * The instant of {@code local}, a local time in the time zone {@code timeZoneId}, both in
   * microseconds: {@link #toLocal} the other way, with the same answers for each kind of zone. A
   * fixed offset is taken away, and a zone whose offset changes gives a {@link ToInstant} node.
   * {@code rule} is for the local times that a change skips or repeats, so it matters in such a
   * zone alone. Each rule is a form of its own on an x86 host of two long lanes
   * ({@link #TWO_LANE_REFUSED}).
   */
  static Optional<VarkaVectorIR> toInstant(Expression whole, Option<String> timeZoneId,
      VarkaVectorIR local, Resolve rule, DeclineSink sink) {
    return converted(whole, timeZoneId, local, -1, zone -> new ToInstant(local, zone, rule),
        switch (rule) {
          case EARLIER -> TwoLaneForm.EARLIER;
          case GAP_END -> TwoLaneForm.GAP_END;
        }, sink);
  }

  /**
   * {@link #toInstant} for a local time made from an instant that had the offset {@code kept}, in
   * microseconds: of the two instants of a repeated local time it is the one with that offset.
   * Under one offset for ever nothing is repeated, and {@code kept} is not read.
   */
  static Optional<VarkaVectorIR> toInstantKept(Expression whole, Option<String> timeZoneId,
      VarkaVectorIR local, VarkaVectorIR kept, DeclineSink sink) {
    return converted(whole, timeZoneId, local, -1, zone -> new ToInstantKept(local, kept, zone),
        TwoLaneForm.KEPT, sink);
  }

  /**
   * {@code operand} moved by the offset of the time zone: a sum with {@code sign} times a fixed
   * offset, or {@code node} of the zone's index. A host of two long lanes may refuse the node as
   * {@code form}, and the sum as {@link TwoLaneForm#FIXED}.
   */
  private static Optional<VarkaVectorIR> converted(Expression whole, Option<String> timeZoneId,
      VarkaVectorIR operand, int sign, IntFunction<Zoned> node, TwoLaneForm form,
      DeclineSink sink) {
    if (operand.laneType() != LaneType.LONG) {
      return sink.decline(LANE_REASON, whole);
    }
    if (timeZoneId.isEmpty()) {
      return sink.decline(NO_ZONE_REASON, whole);
    }
    ZoneId zone;
    try {
      // A region whose offset never changes becomes that offset.
      zone = DateTimeUtils.getZoneId(timeZoneId.get()).normalized();
    } catch (DateTimeException e) {
      return sink.decline(unresolvedReason(timeZoneId.get()), whole);
    }
    if (zone instanceof ZoneOffset offset) {
      long micros = (long) sign * offset.getTotalSeconds() * VarkaChronoZoneChanges.MICROS;
      return micros != 0 && twoLaneRefuses(TwoLaneForm.FIXED, sink)
          ? sink.decline(twoLaneReason(TwoLaneForm.FIXED), whole)
          : Optional.of(plusMicros(operand, micros, sink));
    }
    if (twoLaneRefuses(form, sink)) {
      return sink.decline(twoLaneReason(form), whole);
    }
    String unranged = VarkaOperandRange.unsupported(operand);
    if (unranged != null) {
      return sink.decline(unrangedReason(unranged), whole);
    }
    if (VarkaOperandRange.holdsFixedDefault(operand)) {
      return sink.decline(FIXED_DEFAULT_REASON, whole);
    }
    if (provider.of(zone.getId()) == null) {
      return sink.decline(unservedReason(zone.getId()), whole);
    }
    return Optional.of(node.apply(sink.zone(zone.getId())));
  }

  private static boolean twoLaneRefuses(TwoLaneForm form, DeclineSink sink) {
    return sink.declinesTwoLaneChecks() && TWO_LANE_REFUSED.contains(form);
  }

  private static VarkaVectorIR plusMicros(VarkaVectorIR operand, long micros, DeclineSink sink) {
    if (micros == 0) {
      return operand;
    }
    var inside = new GuardedRange(operand, Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS,
        Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS);
    return new IntArith(IntOp.ADD, Overflow.WRAP, inside, sink.longSlot(micros));
  }
}
