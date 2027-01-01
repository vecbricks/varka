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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.annotation.Nullable;

import scala.Option;
import scala.Tuple2;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.CaseWhen;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.ConvertTimezone;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.FromUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NanosToTimestamp;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.SecondWithFractionNanos;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.TimestampAdd;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampAddYMInterval;
import org.apache.spark.sql.catalyst.expressions.ToUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.TruncTimestamp;
import org.apache.spark.sql.catalyst.expressions.UnixMicros;
import org.apache.spark.sql.catalyst.expressions.UnixMillis;
import org.apache.spark.sql.catalyst.expressions.UnixSeconds;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.NanosWords;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Truth;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.catalyst.util.DateTimeUtils$;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.IntegralType;
import org.apache.spark.sql.types.StringType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The compiler of the nanosecond timestamps, {@code TIMESTAMP_NTZ(p)} and {@code TIMESTAMP_LTZ(p)}
 * with {@code p} from 7 to 9. Spark's value is a pair, {@code TimestampNanosVal}: the microseconds
 * since the epoch, floored, and the nanoseconds within that microsecond, 0 to 999. The cache keeps
 * the two in vectors of their own inside a struct vector, and a kernel reads each as an input
 * ({@link VarkaDerivedKind#NANOS_MICROS}, {@link VarkaDerivedKind#NANOS_WITHIN_MICRO}).
 *
 * <p>Both words are computed on the long lane, and both are valid on the same rows. Much of what
 * Spark does with the types reads the first word alone, since that word is the value floored to a
 * microsecond: the null tests, the casts to the microsecond types, to {@code DATE} and to a
 * {@code TIME} of up to 6 digits, and the counts of seconds, milliseconds and microseconds since
 * the epoch. The analyzer puts the cast to the microsecond type or to {@code DATE} under the clock
 * and the calendar fields, so {@code hour(nt)} and {@code year(nt)} are the microsecond type's own
 * kernels over the first word.
 *
 * <p>An entry of a projection that makes a value of the types has two roots, one for each word
 * ({@link #output}), which the evaluator points at the two vectors of one struct. The first is the
 * answer of the microsecond type's own form. The second comes from the operand's, or is 0, and is
 * null on the same rows.
 *
 * <p>The comparisons are the predicate family's, which asks this class for the condition over the
 * words ({@link #comparison}, {@link #nullSafeEqual}, {@link #equalsConstant}).
 *
 * <p>A choice picks both words of a row from one operand, by one condition ({@link #choice},
 * {@link #pick}). vechrono's {@code chooseParts} is that form for the lesser of two values.
 */
final class VarkaNanosCompiler {

  /** The refusal of an instant's cast to a TIME that truncates, which is a TIMESTAMP_NTZ's too. */
  static final String TWO_LANE_INSTANT_TIME_REASON = "a TIMESTAMP_LTZ cast to a TIME below"
      + " microsecond precision, on an x86 host whose 64-bit species have two lanes or fewer: the"
      + " kernel divides by a long constant to truncate, the form that ran slower than the row path"
      + " there for a TIMESTAMP_NTZ (VARKA-709)";

  /** The refusal of a guarded count of nanoseconds, for the reason a count of seconds has. */
  static final String TWO_LANE_NANOS_COUNT_REASON = "timestampadd of a BIGINT count of"
      + " nanoseconds, on an x86 host whose 64-bit species have two lanes or fewer: its range guard"
      + " is a mask of a 64-bit lane, which C2 does not lower there (VARKA-667)";

  /** The refusal of the division by 1000 that {@code unix_millis} has too. */
  static final String TWO_LANE_NANOS_SPLIT_REASON = "timestamp_nanos, on an x86 host whose 64-bit"
      + " species have two lanes or fewer and whose long-to-double conversions fall back (no"
      + " AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667)";

  /**
   * The refusal of a bucket whose own start has a second word. Its operand would take one step more
   * where the value's second word is the lesser, in a tree with a {@code SHORT} lane, which may be
   * 16 nodes deep: the bucket alone takes 13.
   */
  static final String BETWEEN_MICROS_ORIGIN_REASON = "time_bucket of a nanosecond timestamp from an"
      + " origin that is null, raises or lies between two microseconds";

  private static final Option<String> UTC = Option.apply("UTC");

  private static final long NANOS_PER_MICRO = DateTimeConstants.NANOS_PER_MICROS;

  private VarkaNanosCompiler() {
  }

  /** A value's two words on the long lane. */
  record Parts(VarkaVectorIR micros, VarkaVectorIR nanos) {}

  /**
   * The family's claim: what reads a nanosecond timestamp and makes a value of another type. A
   * comparison and a null test are conditions, and a form that makes a nanosecond timestamp is
   * reached through {@link #parts}. {@code extract(SECOND)} is claimed to decline outside the
   * decimal compiler, which alone lowers it ({@link #secondsWithNanos}).
   */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      case SecondWithFractionNanos s ->
          () -> sink.decline(VarkaZoneCompiler.FRACTION_REASON, s);
      case Cast c when VarkaTypes.isNanos(c.child().dataType()) ->
          castArm(c, inputs, literals, sink);
      // The counts since the epoch, each the floor of the value to its unit. The first word is the
      // floor to a microsecond, and a floor of it to a coarser unit is the floor of the value.
      case UnixSeconds u when VarkaTypes.isNanos(u.child().dataType()) ->
          () -> VarkaNodeCompiler.compileNode(
              new UnixSeconds(firstWord(u.child())), inputs, literals, sink);
      case UnixMillis u when VarkaTypes.isNanos(u.child().dataType()) ->
          () -> VarkaNodeCompiler.compileNode(
              new UnixMillis(firstWord(u.child())), inputs, literals, sink);
      case UnixMicros u when VarkaTypes.isNanos(u.child().dataType()) ->
          () -> VarkaNodeCompiler.compileNode(
              new UnixMicros(firstWord(u.child())), inputs, literals, sink);
      default -> null;
    };
  }

  /**
   * The claim of a cast of a nanosecond timestamp: to the microsecond type of either kind, to
   * {@code DATE} or to {@code TIME}. Only a {@code TIME} of 7 to 9 digits reads the second word.
   */
  private static @Nullable VarkaFamilyArm castArm(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    DataType micros = microsType(c.child().dataType());
    if (c.dataType().equals(micros)) {
      return () -> micros(c.child(), inputs, literals, sink);
    }
    if (c.dataType().equals(DataTypes.DateType)) {
      // The date of the first word, by the microsecond type's own cast and under its switch. For
      // an instant it is the date in the session time zone, which that cast reads.
      return () -> VarkaNodeCompiler.compileNode(
          new Cast(firstWord(c.child()), DataTypes.DateType, c.timeZoneId(), c.evalMode()),
          inputs, literals, sink);
    }
    if (VarkaTypes.isLtz(c.dataType())) {
      // A local time to an instant: the microsecond type's own cast.
      return () -> VarkaNodeCompiler.compileNode(
          new Cast(firstWord(c.child()), c.dataType(), c.timeZoneId(), c.evalMode()),
          inputs, literals, sink);
    }
    if (VarkaTypes.isNtz(c.dataType())) {
      return () -> local(c, inputs, literals, sink);
    }
    if (c.dataType() instanceof TimeType to) {
      return () -> time(c, to, inputs, literals, sink);
    }
    return null;
  }

  /**
   * The first word of {@code c}'s operand on a local clock: a {@code TIMESTAMP_NTZ}'s as it is, and
   * a {@code TIMESTAMP_LTZ}'s in the session time zone, by the zone family's step and under its
   * switch.
   */
  private static Optional<VarkaVectorIR> local(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> micros = micros(c.child(), inputs, literals, sink);
    return c.child().dataType() instanceof TimestampNTZNanosType
        ? micros : micros.flatMap(m -> onLocalClock(c, m, sink));
  }

  /** {@code instant}, the operand of {@code c}, as the local time in the session time zone. */
  private static Optional<VarkaVectorIR> onLocalClock(
      Cast c, VarkaVectorIR instant, DeclineSink sink) {
    // Under UTC the step is no node, and inFamily takes the cast for a relabel no switch declines.
    if (sink.off(VarkaFamily.ZONE)) {
      return sink.decline(VarkaFamily.ZONE.offReason(), c);
    }
    return VarkaNodeCompiler.inFamily(VarkaFamily.ZONE,
        () -> VarkaZoneCompiler.toLocal(c, c.timeZoneId(), instant, sink), c, sink);
  }

  /**
   * {@code CAST(ts AS TIME(p))}: Spark's nanosecond of the local day, floored to {@code p} digits.
   * Up to 6 digits the nanoseconds within a microsecond are cut off whole, so it is the cast of
   * the first word. Past 6 the second word, floored to {@code p} digits, is added to it.
   */
  private static Optional<VarkaVectorIR> time(
      Cast c, TimeType to, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    String reason = c.child().dataType() instanceof TimestampNTZNanosType
        ? VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON : TWO_LANE_INSTANT_TIME_REASON;
    Optional<VarkaVectorIR> ofDay = local(c, inputs, literals, sink).flatMap(t ->
        VarkaNodeCompiler.inFamily(VarkaFamily.TIME,
            () -> VarkaTimeCompiler.timeOfLocal(c, to, t, reason, sink), c, sink));
    if (to.precision() <= TimeType.MICROS_PRECISION()) {
      return ofDay;
    }
    int digits = precision(c.child().dataType());
    return ofDay.flatMap(t ->
        word(c.child(), VarkaDerivedKind.NANOS_WITHIN_MICRO, inputs, literals, sink)
            .map(n -> new IntArith(IntOp.ADD, Overflow.WRAP, t,
                floored(n, digits, to.precision(), sink))));
  }

  /**
   * {@code n}, the nanoseconds within a microsecond of a value of {@code from} digits, floored to
   * {@code to} digits, each from 7 to 9. A value of fewer digits is on the coarser step already.
   *
   * <p>The quotients by 100 and by 10 are a product and a shift, exact for each {@code n} from 0
   * to 999 (`VARKA-674.md` 2): no lane compare, no mask and no conversion, on any host.
   */
  static VarkaVectorIR floored(VarkaVectorIR n, int from, int to, DeclineSink sink) {
    if (from <= to) {
      return n;
    }
    long unit = to == 7 ? 100 : 10;
    VarkaVectorIR scaled = new IntArith(
        IntOp.MUL, Overflow.WRAP, n, sink.longSlot(to == 7 ? 41 : 205));
    VarkaVectorIR quotient = new BitOp(BitOpKind.SHR, scaled, sink.longSlot(to == 7 ? 12 : 11));
    return new IntArith(IntOp.MUL, Overflow.WRAP, quotient, sink.longSlot(unit));
  }

  /**
   * {@code nanos} as a value of the microsecond type of its kind, which is its first word. An
   * expression that reads the first word alone is compiled as itself over this cast, by the family
   * of the microsecond type and with that family's checks. The cast reads no zone and never fails.
   */
  private static Expression firstWord(Expression nanos) {
    return new Cast(nanos, microsType(nanos.dataType()), Option.empty(), EvalMode.LEGACY());
  }

  /**
   * {@link #firstWord} as a {@code TIMESTAMP}: that of a {@code TIMESTAMP_NTZ} is the instant at
   * which a clock in UTC shows it, the same number. For a function that has no form over
   * {@code TIMESTAMP_NTZ}, where Spark converts between UTC and a zone it is given.
   */
  private static Expression asInstant(Expression nanos) {
    return nanos.dataType() instanceof TimestampLTZNanosType ? firstWord(nanos)
        : new Cast(nanos, DataTypes.TimestampType, UTC, EvalMode.LEGACY());
  }

  /**
   * The two roots of the projection entry {@code e}, in the order {@link CompiledVarkaProjection}
   * wants them: the first word, and the second at the width the struct stores it in.
   */
  static Optional<List<VarkaVectorIR>> output(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return parts(e, inputs, literals, sink)
        .map(p -> List.of(p.micros(), new NarrowLane(p.nanos(), LaneType.SHORT)));
  }

  /**
   * Both words of {@code e}, a nanosecond timestamp. A form that needs the first alone asks
   * {@link #micros}, which reads no second input.
   */
  static Optional<Parts> parts(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // The sink keeps the condition of a choice until the call is left, so the second word reads
    // the one that the first compiled, at any depth.
    sink.enterDecimal();
    try {
      return bothWords(e, inputs, literals, sink);
    } finally {
      sink.exitDecimal();
    }
  }

  private static Optional<Parts> bothWords(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    // Each of these makes both words of one reading of its operands.
    if (!sink.off(VarkaFamily.NANOS)) {
      if (e instanceof Greatest || e instanceof Least) {
        return pick(e, inputs, literals, sink);
      }
      if (e instanceof TimestampAdd a && addsNanos(a)) {
        return plusNanos(a, inputs, literals, sink);
      }
      if (e instanceof NanosToTimestamp t && t.child().dataType() instanceof IntegralType) {
        return ofNanos(t, inputs, literals, sink);
      }
    }
    return micros(e, inputs, literals, sink).flatMap(m ->
        word(e, VarkaDerivedKind.NANOS_WITHIN_MICRO, inputs, literals, sink)
            .map(n -> new Parts(m, n)));
  }

  /**
   * The words Spark hashes of {@code e}, in its order: the first as a long, then the second as an
   * int. A column's second word is loaded at the int width, as a {@code SMALLINT} child's is, so
   * the hash of a value and that of its two words as columns are one kernel.
   */
  static Optional<List<VarkaVectorIR>> hashWords(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return parts(e, inputs, literals, sink).map(p -> List.of(p.micros(),
        p.nanos() instanceof WidenLane w && w.child() instanceof ColumnRef column
            ? new WidenLane(column, LaneType.INT) : new NarrowLane(p.nanos(), LaneType.INT)));
  }

  /** The first word of {@code e}, a nanosecond timestamp: its value floored to a microsecond. */
  static Optional<VarkaVectorIR> micros(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return word(e, VarkaDerivedKind.NANOS_MICROS, inputs, literals, sink);
  }

  /**
   * {@code extract(SECOND FROM ts)}, the unscaled value of its {@code DECIMAL(11, 9)}: the
   * microseconds of the local minute times a thousand, and the second word, so 0 to
   * 59,999,999,999. An offset is whole seconds, so the zone moves the first word alone. As the
   * microsecond type's, it is the zone family's for an instant and the time family's otherwise, and
   * it declines where that does, since it is stored as a decimal too.
   */
  static Optional<VarkaVectorIR> secondsWithNanos(SecondWithFractionNanos s,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    boolean instant = microsType(s.child().dataType()).equals(DataTypes.TimestampType);
    return VarkaNodeCompiler.inFamily(instant ? VarkaFamily.ZONE : VarkaFamily.TIME,
        () -> {
          // Both kinds. To fuse one again when a run finds it ahead, except it here by `instant`.
          if (VarkaTimeCompiler.declinesFraction(sink)) {
            return sink.decline(VarkaKernelPlan.TWO_LANE_FRACTION_REASON, s);
          }
          return parts(s.child(), inputs, literals, sink).flatMap(p -> {
            Optional<VarkaVectorIR> local = instant
                ? VarkaZoneCompiler.toLocal(s, s.timeZoneId(), p.micros(), sink)
                : Optional.of(p.micros());
            return local.map(t -> new IntArith(IntOp.ADD, Overflow.WRAP,
                new IntArith(IntOp.MUL, Overflow.WRAP,
                    VarkaTimeCompiler.microsOfLocalMinute(t, sink),
                    sink.longSlot(DateTimeConstants.NANOS_PER_MICROS)), p.nanos()));
          });
        }, s, sink);
  }

  /** {@code left op right}, two nanosecond timestamps of one kind ({@link NanosWords#compare}). */
  static Optional<Cond> comparison(CompareOp op, Expression left, Expression right,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return parts(left, inputs, literals, sink).flatMap(x ->
        parts(right, inputs, literals, sink).map(y ->
            NanosWords.compare(op, x.micros(), x.nanos(), y.micros(), y.nanos())));
  }

  /** {@code left <=> right}, as {@link #comparison}. */
  static Optional<Cond> nullSafeEqual(Expression left, Expression right,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return parts(left, inputs, literals, sink).flatMap(x ->
        parts(right, inputs, literals, sink).map(y ->
            NanosWords.nullSafeEqual(x.micros(), x.nanos(), y.micros(), y.nanos())));
  }

  /** {@code x = v}, one element of an {@code IN}. */
  static Cond equalsConstant(Parts x, TimestampNanosVal v, DeclineSink sink) {
    return NanosWords.compare(CompareOp.EQ, x.micros(), x.nanos(), sink.longSlot(v.epochMicros),
        sink.longSlot(v.nanosWithinMicro));
  }

  /** The word {@code kind} of {@code e} on the long lane. */
  private static Optional<VarkaVectorIR> word(Expression e, VarkaDerivedKind kind,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.off(VarkaFamily.NANOS)) {
      return sink.decline(VarkaFamily.NANOS.offReason(), e);
    }
    boolean first = kind == VarkaDerivedKind.NANOS_MICROS;
    return switch (e) {
      case BoundReference br -> {
        sink.used(VarkaFamily.NANOS);
        VarkaVectorIR column = VarkaNodeCompiler.derivedRef(br, kind, inputs);
        yield Optional.of(first ? column : new WidenLane(column, LaneType.LONG));
      }
      case Literal l when l.value() == null -> Optional.of(new NullValue(LaneType.LONG));
      case Literal l when l.value() instanceof TimestampNanosVal v -> {
        sink.used(VarkaFamily.NANOS);
        yield Optional.of(sink.longSlot(first ? v.epochMicros : v.nanosWithinMicro));
      }
      case Cast c when makes(c) -> {
        sink.used(VarkaFamily.NANOS);
        yield first ? microsOfCast(c, inputs, literals, sink)
            : nanosOfCast(c, inputs, literals, sink);
      }
      case StaticInvoke si when isMadeOfTime(si) -> {
        sink.used(VarkaFamily.NANOS);
        yield first ? microsOfTime(si, inputs, literals, sink)
            : nanosOfTime(si, inputs, literals, sink);
      }
      case TimestampAddInterval _, TimestampAddYMInterval _, TimestampAdd _, TruncTimestamp _,
          FromUTCTimestamp _, ToUTCTimestamp _, ConvertTimezone _, TimeBucket _
          when twin(e) != null -> {
        sink.used(VarkaFamily.NANOS);
        Twin twin = Objects.requireNonNull(twin(e));
        yield first ? VarkaNodeCompiler.compileNode(twin.micros(), inputs, literals, sink)
            : nanosOfTwin(twin, inputs, literals, sink);
      }
      case TimestampAdd a when addsNanos(a) ->
          plusNanos(a, inputs, literals, sink).map(p -> first ? p.micros() : p.nanos());
      case NanosToTimestamp t when t.child().dataType() instanceof IntegralType ->
          ofNanos(t, inputs, literals, sink).map(p -> first ? p.micros() : p.nanos());
      case Coalesce c when c.children().nonEmpty() ->
          VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> coalesce(
              CollectionConverters.asJava(c.children()), 0, kind, inputs, literals, sink), c, sink);
      case If i -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> choice(
          List.of(i.predicate()), List.of(i.trueValue(), i.falseValue()), 0, kind, inputs,
          literals, sink), i, sink);
      case CaseWhen c -> {
        var predicates = new ArrayList<Expression>();
        var values = new ArrayList<Expression>();
        for (Tuple2<Expression, Expression> branch : CollectionConverters.asJava(c.branches())) {
          predicates.add(branch._1());
          values.add(branch._2());
        }
        values.add(c.elseValue().isDefined()
            ? c.elseValue().get() : Literal.create(null, c.dataType()));
        yield VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION,
            () -> choice(predicates, values, 0, kind, inputs, literals, sink), c, sink);
      }
      case Greatest _, Least _ -> first ? pickMicros(e, inputs, literals, sink)
          : pick(e, inputs, literals, sink).map(Parts::nanos);
      case RuntimeReplaceable r -> word(r.replacement(), kind, inputs, literals, sink);
      default -> sink.decline(notBuilt(e), e);
    };
  }

  /**
   * The word {@code kind} of the first child from {@code from} on that is not null. Both words
   * pick by one condition, the null test of the child's first word. As for every other type, each
   * child before the last is a bare column, whose validity a kernel has before it computes.
   */
  private static Optional<VarkaVectorIR> coalesce(List<Expression> children, int from,
      VarkaDerivedKind kind, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Expression head = children.get(from);
    if (from == children.size() - 1) {
      return word(head, kind, inputs, literals, sink);
    }
    Optional<VarkaVectorIR> tested = micros(head, inputs, literals, sink);
    if (tested.isEmpty()) {
      return tested;
    }
    if (!(tested.get() instanceof ColumnRef column)) {
      return sink.decline("coalesce operand before the last is not a bare column", head);
    }
    return word(head, kind, inputs, literals, sink).flatMap(value ->
        coalesce(children, from + 1, kind, inputs, literals, sink).map(rest ->
            new IfElse(new IsNotNull(column), value, rest)));
  }

  /**
   * The word {@code kind} of {@code IF} and {@code CASE WHEN} from branch {@code from} on: the
   * value of the first branch whose predicate is true, a null predicate passing to the next one.
   * The last of {@code values}, one more than the predicates, is the ELSE.
   */
  private static Optional<VarkaVectorIR> choice(List<Expression> predicates,
      List<Expression> values, int from, VarkaDerivedKind kind, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (from == predicates.size()) {
      return word(values.get(from), kind, inputs, literals, sink);
    }
    return condition(predicates.get(from), inputs, literals, sink).flatMap(chosen ->
        word(values.get(from), kind, inputs, literals, sink).flatMap(value ->
            choice(predicates, values, from + 1, kind, inputs, literals, sink).map(rest ->
                new IfElse(chosen, value, rest))));
  }

  /**
   * The condition of a choice, compiled once in a call of {@link #parts}. The probe of a decimal's
   * null test ({@code VarkaDecimalCompiler.nullTested}) keeps no condition, so it compiles none,
   * which would double at every level, and a constant stands in.
   */
  private static Optional<Cond> condition(Expression predicate, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (sink.decimalProbe()) {
      return Optional.of(new CondConst(Truth.TRUE, LaneType.LONG));
    }
    Cond known = sink.decimalCondition(predicate);
    if (known != null) {
      return Optional.of(known);
    }
    VarkaDecimalCompiler.CONDITIONS_COMPILED.get()[0]++;
    Optional<Cond> compiled =
        VarkaConditionCompiler.longChoiceCond(predicate, inputs, literals, sink);
    compiled.ifPresent(cond -> sink.decimalCondition(predicate, cond));
    return compiled;
  }

  /**
   * The first word of {@code greatest} or {@code least}, which is that of the operands' first
   * words: the order of two values never goes against that of their first words.
   */
  private static Optional<VarkaVectorIR> pickMicros(
      Expression pick, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC, () -> {
      VarkaVectorIR picked = null;
      for (Expression operand : CollectionConverters.asJava(pick.children())) {
        Optional<VarkaVectorIR> next = micros(operand, inputs, literals, sink);
        if (next.isEmpty()) {
          return next;
        }
        if (picked == null) {
          picked = next.get();
        } else {
          picked = pick instanceof Greatest ? new VarkaChoiceNodes.Greatest(picked, next.get())
              : new VarkaChoiceNodes.Least(picked, next.get());
        }
      }
      return Optional.ofNullable(picked);
    }, pick, sink);
  }

  /** An operand of a pick, and whether it can be null. */
  private record Operand(Parts words, boolean nullable) {}

  /**
   * Both words of {@code greatest} or {@code least}. The operands are picked from in pairs and not
   * one after another: each pick is five nodes deep, and a tree with a {@code SHORT} lane may be 16
   * ({@code VarkaEmitBudget.chainDepthCap}), so four operands fuse where a chain takes three.
   */
  private static Optional<Parts> pick(
      Expression pick, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC, () -> {
      List<Operand> level = new ArrayList<>();
      for (Expression operand : CollectionConverters.asJava(pick.children())) {
        Optional<Parts> words = parts(operand, inputs, literals, sink);
        if (words.isEmpty()) {
          return words;
        }
        level.add(new Operand(words.get(), operand.nullable()));
      }
      CompareOp keep = pick instanceof Greatest ? CompareOp.GE : CompareOp.LE;
      while (level.size() > 1) {
        List<Operand> next = new ArrayList<>();
        for (int i = 0; i < level.size(); i += 2) {
          next.add(i + 1 < level.size()
              ? picked(keep, level.get(i), level.get(i + 1)) : level.get(i));
        }
        level = next;
      }
      return Optional.of(level.getFirst().words());
    }, pick, sink);
  }

  /**
   * {@code x} where {@code x keep y} or {@code y} is null, else {@code y}, each word by that one
   * condition. Where {@code x} alone is null the comparison is unknown, which takes {@code y}, and
   * where both are the answer is {@code x}'s null, as Spark skips nulls.
   */
  private static Operand picked(CompareOp keep, Operand x, Operand y) {
    Parts a = x.words();
    Parts b = y.words();
    Cond first = NanosWords.compare(keep, a.micros(), a.nanos(), b.micros(), b.nanos());
    if (y.nullable()) {
      first = new Or(first, isNull(b.micros()));
    }
    return new Operand(new Parts(new IfElse(first, a.micros(), b.micros()),
        new IfElse(first, a.nanos(), b.nanos())), x.nullable() && y.nullable());
  }

  /**
   * Whether {@code value} is null. A kernel tests a column's validity or a condition's, so of
   * another value it asks whether a comparison with itself is known.
   */
  private static Cond isNull(VarkaVectorIR value) {
    return new IsNull(value instanceof ColumnRef ? value : new Compare(CompareOp.EQ, value, value));
  }

  /**
   * Whether {@code c}, a cast to a nanosecond timestamp, is of a value that a kernel reads: a
   * {@code DATE} or a timestamp of either kind and any precision. The optimizer rewrites the cast
   * of a {@code TIME} to a call ({@link #isMadeOfTime}), and a {@code STRING} is none of Varka's.
   */
  private static boolean makes(Cast c) {
    DataType from = c.child().dataType();
    return VarkaTypes.isNanos(from) || VarkaTypes.isNtz(from) || VarkaTypes.isLtz(from)
        || from.equals(DataTypes.DateType);
  }

  /**
   * The first word of {@code c}, a cast that makes a nanosecond timestamp: the value of the same
   * cast to the microsecond type of the kind, whose arms compile it.
   */
  private static Optional<VarkaVectorIR> microsOfCast(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    DataType from = c.child().dataType();
    DataType to = microsType(c.dataType());
    if (from.equals(to)) {
      return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
    }
    if (VarkaTypes.isLtz(from)) {
      // TIMESTAMP to a local time, with a refusal noted against the cast that the query has.
      return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink)
          .flatMap(instant -> onLocalClock(c, instant, sink));
    }
    return VarkaNodeCompiler.compileNode(
        new Cast(c.child(), to, c.timeZoneId(), c.evalMode()), inputs, literals, sink);
  }

  /**
   * The second word of {@code c}: the operand's, floored to the digits of the type, or 0 where the
   * operand counts microseconds or days. A time zone's offset is whole seconds and moves none of
   * it.
   */
  private static Optional<VarkaVectorIR> nanosOfCast(
      Cast c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    DataType from = c.child().dataType();
    if (!VarkaTypes.isNanos(from)) {
      return microsOfCast(c, inputs, literals, sink).map(m -> zeroWhereValid(m, sink));
    }
    return word(c.child(), VarkaDerivedKind.NANOS_WITHIN_MICRO, inputs, literals, sink)
        .map(n -> floored(n, precision(from), precision(c.dataType()), sink));
  }

  /**
   * An expression over {@code operand}, a nanosecond timestamp, that moves it by whole microseconds
   * or, where {@code cuts}, cuts it to them. Its first word is {@code micros}, the same expression
   * over the operand's first word. Its second is the operand's, or 0 for a cut. {@code by} is the
   * interval or the count that is added, null where there is none.
   */
  private record Twin(
      Expression micros, Expression operand, @Nullable Expression by, boolean cuts) {}

  /** The {@link Twin} of {@code e}, or null where it has none. */
  private static @Nullable Twin twin(Expression e) {
    return switch (e) {
      case TimestampAddInterval a -> new Twin(new TimestampAddInterval(firstWord(a.start()),
          a.interval(), a.timeZoneId(), a.nullOnError()), a.start(), a.interval(), false);
      case TimestampAddYMInterval a -> new Twin(new TimestampAddYMInterval(firstWord(a.timestamp()),
          a.interval(), a.timeZoneId(), a.nullOnError()), a.timestamp(), a.interval(), false);
      // A count of nanoseconds carries from one word to the other.
      case TimestampAdd a when !addsNanos(a) ->
          new Twin(new TimestampAdd(a.unit(), a.quantity(), firstWord(a.timestamp()),
              a.timeZoneId()), a.timestamp(), a.quantity(), false);
      // The fields of a local time are cut as those of an instant in UTC. The unit is a literal.
      case TruncTimestamp t -> new Twin(new TruncTimestamp(t.format(), asInstant(t.timestamp()),
          t.timestamp().dataType() instanceof TimestampNTZNanosType ? UTC : t.timeZoneId()),
          t.timestamp(), null, true);
      // The three take a time zone that is a literal alone, so no other operand is null.
      case FromUTCTimestamp f ->
          new Twin(new FromUTCTimestamp(asInstant(f.left()), f.right()), f.left(), null, false);
      case ToUTCTimestamp u ->
          new Twin(new ToUTCTimestamp(asInstant(u.left()), u.right()), u.left(), null, false);
      case ConvertTimezone c -> new Twin(new ConvertTimezone(c.sourceTz(), c.targetTz(),
          firstWord(c.sourceTs())), c.sourceTs(), null, false);
      case TimeBucket b -> bucketTwin(b);
      default -> null;
    };
  }

  /**
   * The {@link Twin} of {@code b}, or null where its origin is null or lies between two
   * microseconds. A bucket starts a whole number of microseconds from the origin, so its second
   * word is the origin's. Where that is 0, no value lies before the start of its first word's
   * bucket, and the bucket is that of the first word.
   */
  private static @Nullable Twin bucketTwin(TimeBucket b) {
    try {
      return b.originTs().eval(null) instanceof TimestampNanosVal at && at.nanosWithinMicro == 0
          ? new Twin(new TimeBucket(b.bucketSize(), firstWord(b.ts()),
              new Literal(at.epochMicros, microsType(b.ts().dataType())), b.timeZoneId()),
              b.ts(), null, true)
          : null;
    } catch (RuntimeException raised) {
      return null;
    }
  }

  /**
   * The second word of {@code twin}: an offset, an interval and a unit of a microsecond or more
   * move none of it. It is null where the first word is, by the operands and not by that word: a
   * tree with a {@code SHORT} lane may be half as deep as the first word's
   * ({@code VarkaEmitBudget.chainDepthCap}), so it is not built on it.
   */
  private static Optional<VarkaVectorIR> nanosOfTwin(
      Twin twin, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (twin.cuts()) {
      return micros(twin.operand(), inputs, literals, sink).map(m -> zeroWhereValid(m, sink));
    }
    Optional<VarkaVectorIR> nanos =
        word(twin.operand(), VarkaDerivedKind.NANOS_WITHIN_MICRO, inputs, literals, sink);
    if (twin.by() == null || isKnown(twin.by())) {
      return nanos;
    }
    Optional<VarkaVectorIR> by = VarkaNodeCompiler.compileNode(twin.by(), inputs, literals, sink);
    // A bitwise node is null where either side is.
    return nanos.flatMap(n -> by.map(q -> new BitOp(BitOpKind.OR, n, zeroWhereValid(
        q.laneType() == LaneType.INT ? new WidenLane(q, LaneType.LONG) : q, sink))));
  }

  /**
   * Both words of {@code timestampadd(NANOSECOND, q, ts)}, floored to the digits of {@code ts}.
   * The count is split by floor into {@code d} microseconds and {@code r} nanoseconds, 0 to 999.
   * The sum of {@code r} and the second word is under 1998, so its carry is one microsecond or
   * none. The carry is taken as a sign, with no lane compare. Spark raises where the sum of the
   * microseconds leaves a long, so that one sum is checked.
   */
  private static Optional<Parts> plusNanos(
      TimestampAdd a, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    sink.used(VarkaFamily.NANOS);
    // Each word reads both of the operand's, so a chain of these sums would double with each.
    if (a.timestamp().exists(e -> e instanceof TimestampAdd b && addsNanos(b))) {
      return sink.decline("timestampadd of nanoseconds over another", a);
    }
    int digits = precision(a.dataType());
    return splitCount(a, inputs, literals, sink).flatMap(count ->
        parts(a.timestamp(), inputs, literals, sink).map(value -> {
          VarkaVectorIR sum = plus(value.nanos(), count.nanos());
          // -1 where the sum is 1000 or more, 0 elsewhere.
          VarkaVectorIR carry = new BitOp(BitOpKind.SHR,
              new IntArith(IntOp.SUB, Overflow.WRAP, sink.longSlot(999), sum), sink.longSlot(63));
          VarkaVectorIR micros = new IntArith(IntOp.ADD, Overflow.FAIL, value.micros(),
              new IntArith(IntOp.SUB, Overflow.WRAP, count.micros(), carry));
          VarkaVectorIR nanos =
              plus(sum, new BitOp(BitOpKind.AND, carry, sink.longSlot(-NANOS_PER_MICRO)));
          return new Parts(micros, floored(nanos, 9, digits, sink));
        }));
  }

  private static boolean addsNanos(TimestampAdd a) {
    return a.unit().equalsIgnoreCase("NANOSECOND");
  }

  /**
   * The count of {@code a} as whole microseconds and the nanoseconds above them, both by floor. A
   * column's is lifted by a whole number of microseconds to be no less than 0, where a truncating
   * division floors. One division serves both, and its dividend is under 2^52, where it is exact:
   * a batch with a count past 26 days goes to the row engine, and a count narrower than a BIGINT
   * needs no guard. {@code nanos_count.smt2} proves the split and the carry of
   * {@link #plusNanos}.
   */
  private static Optional<Parts> splitCount(
      TimestampAdd a, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Expression count = a.quantity();
    if (count.foldable()) {
      Optional<Long> folded = VarkaTimeCompiler.foldedQuantity(count);
      return folded.isEmpty()
          ? sink.decline("timestampadd's quantity folds to null or raises", a)
          : folded.map(q -> new Parts(sink.longSlot(Math.floorDiv(q, NANOS_PER_MICRO)),
              sink.longSlot(Math.floorMod(q, NANOS_PER_MICRO))));
    }
    boolean narrow = count instanceof Cast c && c.child().dataType() instanceof IntegralType
        && !c.child().dataType().equals(DataTypes.LongType);
    if (!narrow && sink.declinesTwoLaneChecks()) {
      return sink.decline(TWO_LANE_NANOS_COUNT_REASON, a);
    }
    long lift = ConstDivide.EXACT_DIVIDEND_BOUND / 2 / NANOS_PER_MICRO;
    long most = lift * NANOS_PER_MICRO;
    return VarkaNodeCompiler.longOperand(count, inputs, literals, sink).map(q -> {
      VarkaVectorIR lifted = plus(narrow ? q : new GuardedRange(q, -most, most - 1),
          sink.longSlot(most));
      VarkaVectorIR quotient =
          new ConstDivide(lifted, NANOS_PER_MICRO, ConstDivide.EXACT_DIVIDEND_BOUND);
      return new Parts(
          new IntArith(IntOp.SUB, Overflow.WRAP, quotient, sink.longSlot(lift)),
          remainder(lifted, quotient, sink));
    });
  }

  /**
   * Both words of {@code timestamp_nanos(n)} for an integral {@code n}: its floor division by 1000
   * and the remainder. Any long has both.
   */
  private static Optional<Parts> ofNanos(
      NanosToTimestamp t, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    sink.used(VarkaFamily.NANOS);
    if (sink.declinesTwoLaneChecks() && VarkaTimeCompiler.conversionsFallBack(sink)) {
      return sink.decline(TWO_LANE_NANOS_SPLIT_REASON, t);
    }
    Expression count = t.child().dataType().equals(DataTypes.LongType) ? t.child()
        : new Cast(t.child(), DataTypes.LongType, Option.empty(), EvalMode.LEGACY());
    return VarkaNodeCompiler.longOperand(count, inputs, literals, sink).map(n -> {
      VarkaVectorIR micros = VarkaNodeCompiler.floorDivUnit(n, NANOS_PER_MICRO, sink);
      return new Parts(micros, remainder(n, micros, sink));
    });
  }

  /** {@code n - quotient * 1000}, which is exact where the product wraps. */
  private static VarkaVectorIR remainder(
      VarkaVectorIR n, VarkaVectorIR quotient, DeclineSink sink) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, n,
        new IntArith(IntOp.MUL, Overflow.WRAP, quotient, sink.longSlot(NANOS_PER_MICRO)));
  }

  /** A sum that the caller knows to be a long. */
  private static VarkaVectorIR plus(VarkaVectorIR x, VarkaVectorIR y) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, x, y);
  }

  /** Whether {@code e} is a constant that is not null. */
  private static boolean isKnown(Expression e) {
    if (!e.foldable()) {
      return false;
    }
    try {
      return e.eval(null) != null;
    } catch (RuntimeException raised) {
      return false;
    }
  }

  /** 0 on the rows where {@code value} is valid, null on the others: both words share a null. */
  private static VarkaVectorIR zeroWhereValid(VarkaVectorIR value, DeclineSink sink) {
    return new BitOp(BitOpKind.AND, value, sink.longSlot(0));
  }

  /**
   * Whether {@code si} is what the optimizer makes of a cast from {@code TIME} to a nanosecond
   * timestamp: {@code makeTimestampNTZNanos(date, time, precision)}, or {@code
   * makeTimestampLTZNanos} with a time zone after them. The date is the query's, a literal, so the
   * answer is null on the rows where the time is.
   */
  private static boolean isMadeOfTime(StaticInvoke si) {
    if (si.staticObject() != DateTimeUtils$.class) {
      return false;
    }
    int arguments = switch (si.functionName()) {
      case "makeTimestampNTZNanos" -> 3;
      case "makeTimestampLTZNanos" -> 4;
      default -> -1;
    };
    return si.arguments().length() == arguments
        && si.arguments().apply(0) instanceof Literal date && date.value() != null;
  }

  /** The first word of a date and a time: what the microsecond functions make of the two. */
  private static Optional<VarkaVectorIR> microsOfTime(
      StaticInvoke si, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (si.dataType() instanceof TimestampLTZNanosType) {
      return VarkaNodeCompiler.inFamily(VarkaFamily.ZONE, () -> VarkaZoneCompiler.madeOfDateAndTime(
          si, si.arguments().apply(3), inputs, literals, sink), si, sink);
    }
    return VarkaNodeCompiler.inFamily(VarkaFamily.TIME, () -> VarkaTimeCompiler.makeTimestampNtz(
        si, "make_timestamp_ntz", si.arguments().apply(0), si.arguments().apply(1),
        VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON, inputs, literals, sink), si, sink);
  }

  /** The second word of a date and a time: the time's nanoseconds past its microsecond. */
  private static Optional<VarkaVectorIR> nanosOfTime(
      StaticInvoke si, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Expression time = si.arguments().apply(1);
    int digits = time.dataType() instanceof TimeType t ? t.precision() : 0;
    if (digits <= TimeType.MICROS_PRECISION()) {
      return microsOfTime(si, inputs, literals, sink).map(m -> zeroWhereValid(m, sink));
    }
    return VarkaNodeCompiler.compileNode(time, inputs, literals, sink).map(t ->
        floored(VarkaTimeCompiler.nanosWithinMicro(t, sink), digits, precision(si.dataType()),
            sink));
  }

  /** The digits of the fraction that {@code nanos}, a nanosecond type, holds: 7 to 9. */
  private static int precision(DataType nanos) {
    return nanos instanceof TimestampNTZNanosType t
        ? t.precision() : ((TimestampLTZNanosType) nanos).precision();
  }

  /** The microsecond type of the kind of {@code nanos}, a nanosecond type. */
  private static DataType microsType(DataType nanos) {
    return nanos instanceof TimestampNTZNanosType
        ? DataTypes.TimestampNTZType : DataTypes.TimestampType;
  }

  /** Why {@code e}, which makes a nanosecond timestamp, declines: the row that fuses it. */
  private static String notBuilt(Expression e) {
    return switch (e) {
      case Cast c when c.child().dataType() instanceof StringType ->
          "CAST(STRING AS " + c.dataType().sql()
              + "): a STRING side is out by the owner's decision of 14 October 2026";
      // One from TIME, which the optimizer rewrites to a call before a query is compiled.
      case Cast c -> "CAST(" + c.child().dataType().sql() + " AS " + c.dataType().sql()
          + "): no kernel makes a nanosecond timestamp of this cast as it stands";
      case TimeBucket _ -> BETWEEN_MICROS_ORIGIN_REASON;
      case NanosToTimestamp _ -> "timestamp_nanos of a DECIMAL: Spark floors the count, which may "
          + "have a fraction and pass a BIGINT, and no kernel floors a decimal's two words by a "
          + "thousand";
      default -> VarkaZonedDeclines.notYet(e.nodeName() + " of a nanosecond timestamp", 675);
    };
  }
}
