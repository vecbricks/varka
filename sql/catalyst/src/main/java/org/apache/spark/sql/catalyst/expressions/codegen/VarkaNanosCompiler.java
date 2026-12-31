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

import java.util.List;
import java.util.Optional;

import javax.annotation.Nullable;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.CaseWhen;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.SecondWithFractionNanos;
import org.apache.spark.sql.catalyst.expressions.UnixMicros;
import org.apache.spark.sql.catalyst.expressions.UnixMillis;
import org.apache.spark.sql.catalyst.expressions.UnixSeconds;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.NanosWords;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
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
 * microsecond: the null tests, the cast to the microsecond type of the same kind, the cast to
 * {@code DATE}, and the counts of seconds, milliseconds and microseconds since the epoch. The
 * analyzer puts one of the two casts under the clock and the calendar fields, so {@code hour(nt)}
 * and {@code year(nt)} are the microsecond type's own kernels over the first word.
 *
 * <p>An entry of a projection that makes a value of the types has two roots, one for each word
 * ({@link #output}), which the evaluator points at the two vectors of one struct.
 *
 * <p>The comparisons are the predicate family's, which asks this class for the condition over the
 * words ({@link #comparison}, {@link #nullSafeEqual}, {@link #equalsConstant}).
 */
final class VarkaNanosCompiler {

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
   * The claim of a cast of a nanosecond timestamp: to the microsecond type of its kind, or to
   * {@code DATE}. A cast to the other kind's microsecond type moves the value by the session time
   * zone; it is claimed to decline by name.
   */
  private static @Nullable VarkaFamilyArm castArm(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    DataType micros = microsType(c.child().dataType());
    if (c.dataType().equals(micros)) {
      return () -> micros(c.child(), inputs, sink);
    }
    if (c.dataType().equals(DataTypes.DateType)) {
      // The date of the first word, by the microsecond type's own cast and under its switch. For
      // an instant it is the date in the session time zone, which that cast reads.
      return () -> VarkaNodeCompiler.compileNode(
          new Cast(firstWord(c.child()), DataTypes.DateType, c.timeZoneId(), c.evalMode()),
          inputs, literals, sink);
    }
    if (VarkaTypes.isNtz(c.dataType()) || VarkaTypes.isLtz(c.dataType())) {
      return () -> sink.decline(notBuilt(c), c);
    }
    return null;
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
   * The two roots of the projection entry {@code e}, in the order {@link CompiledVarkaProjection}
   * wants them: the first word, and the second at the width the struct stores it in.
   */
  static Optional<List<VarkaVectorIR>> output(
      Coalesce e, VarkaSlotTable inputs, DeclineSink sink) {
    return parts(e, inputs, sink)
        .map(p -> List.of(p.micros(), new NarrowLane(p.nanos(), LaneType.SHORT)));
  }

  /**
   * Both words of {@code e}, a nanosecond timestamp. A form that needs the first alone asks
   * {@link #micros}, which reads no second input.
   */
  static Optional<Parts> parts(Expression e, VarkaSlotTable inputs, DeclineSink sink) {
    return micros(e, inputs, sink).flatMap(m ->
        word(e, VarkaDerivedKind.NANOS_WITHIN_MICRO, inputs, sink).map(n -> new Parts(m, n)));
  }

  /**
   * The words Spark hashes of {@code e}, in its order: the first as a long, then the second as an
   * int. A column's second word is loaded at the int width, as a {@code SMALLINT} child's is, so
   * the hash of a value and that of its two words as columns are one kernel.
   */
  static Optional<List<VarkaVectorIR>> hashWords(
      Expression e, VarkaSlotTable inputs, DeclineSink sink) {
    return parts(e, inputs, sink).map(p -> List.of(p.micros(),
        p.nanos() instanceof WidenLane w && w.child() instanceof ColumnRef column
            ? new WidenLane(column, LaneType.INT) : new NarrowLane(p.nanos(), LaneType.INT)));
  }

  /** The first word of {@code e}, a nanosecond timestamp: its value floored to a microsecond. */
  static Optional<VarkaVectorIR> micros(
      Expression e, VarkaSlotTable inputs, DeclineSink sink) {
    return word(e, VarkaDerivedKind.NANOS_MICROS, inputs, sink);
  }

  /**
   * {@code extract(SECOND FROM ts)}, the unscaled value of its {@code DECIMAL(11, 9)}: the
   * microseconds of the local minute times a thousand, and the second word, so 0 to
   * 59,999,999,999. An offset is whole seconds, so the zone moves the first word alone. As the
   * microsecond type's, it is the zone family's for an instant and the time family's otherwise.
   */
  static Optional<VarkaVectorIR> secondsWithNanos(
      SecondWithFractionNanos s, VarkaSlotTable inputs, DeclineSink sink) {
    boolean instant = microsType(s.child().dataType()).equals(DataTypes.TimestampType);
    return VarkaNodeCompiler.inFamily(instant ? VarkaFamily.ZONE : VarkaFamily.TIME,
        () -> parts(s.child(), inputs, sink).flatMap(p -> {
          Optional<VarkaVectorIR> local = instant
              ? VarkaZoneCompiler.toLocal(s, s.timeZoneId(), p.micros(), sink)
              : Optional.of(p.micros());
          return local.map(t -> new IntArith(IntOp.ADD, Overflow.WRAP,
              new IntArith(IntOp.MUL, Overflow.WRAP, VarkaTimeCompiler.microsOfLocalMinute(t, sink),
                  sink.longSlot(DateTimeConstants.NANOS_PER_MICROS)), p.nanos()));
        }), s, sink);
  }

  /** {@code left op right}, two nanosecond timestamps of one kind ({@link NanosWords#compare}). */
  static Optional<Cond> comparison(CompareOp op, Expression left, Expression right,
      VarkaSlotTable inputs, DeclineSink sink) {
    return parts(left, inputs, sink).flatMap(x -> parts(right, inputs, sink).map(y ->
        NanosWords.compare(op, x.micros(), x.nanos(), y.micros(), y.nanos())));
  }

  /** {@code left <=> right}, as {@link #comparison}. */
  static Optional<Cond> nullSafeEqual(Expression left, Expression right,
      VarkaSlotTable inputs, DeclineSink sink) {
    return parts(left, inputs, sink).flatMap(x -> parts(right, inputs, sink).map(y ->
        NanosWords.nullSafeEqual(x.micros(), x.nanos(), y.micros(), y.nanos())));
  }

  /** {@code x = v}, one element of an {@code IN}. */
  static Cond equalsConstant(Parts x, TimestampNanosVal v, DeclineSink sink) {
    return NanosWords.compare(CompareOp.EQ, x.micros(), x.nanos(), sink.longSlot(v.epochMicros),
        sink.longSlot(v.nanosWithinMicro));
  }

  /** The word {@code kind} of {@code e} on the long lane. */
  private static Optional<VarkaVectorIR> word(
      Expression e, VarkaDerivedKind kind, VarkaSlotTable inputs, DeclineSink sink) {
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
      // More digits of the fraction hold the same nanoseconds.
      case Cast c when widens(c.child().dataType(), c.dataType()) ->
          word(c.child(), kind, inputs, sink);
      case Coalesce c when c.children().nonEmpty() ->
          VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> coalesce(
              CollectionConverters.asJava(c.children()), 0, kind, inputs, sink), c, sink);
      case RuntimeReplaceable r -> word(r.replacement(), kind, inputs, sink);
      default -> sink.decline(notBuilt(e), e);
    };
  }

  /**
   * The word {@code kind} of the first child from {@code from} on that is not null. Both words
   * pick by one condition, the null test of the child's first word. As for every other type, each
   * child before the last is a bare column, whose validity a kernel has before it computes.
   */
  private static Optional<VarkaVectorIR> coalesce(List<Expression> children, int from,
      VarkaDerivedKind kind, VarkaSlotTable inputs, DeclineSink sink) {
    Expression head = children.get(from);
    if (from == children.size() - 1) {
      return word(head, kind, inputs, sink);
    }
    Optional<VarkaVectorIR> tested = micros(head, inputs, sink);
    if (tested.isEmpty()) {
      return tested;
    }
    if (!(tested.get() instanceof ColumnRef column)) {
      return sink.decline("coalesce operand before the last is not a bare column", head);
    }
    return word(head, kind, inputs, sink).flatMap(value ->
        coalesce(children, from + 1, kind, inputs, sink).map(rest ->
            new IfElse(new IsNotNull(column), value, rest)));
  }

  /** Whether a cast between the two is of one kind and drops no digit. */
  private static boolean widens(DataType from, DataType to) {
    return switch (from) {
      case TimestampNTZNanosType f ->
          to instanceof TimestampNTZNanosType t && f.precision() <= t.precision();
      case TimestampLTZNanosType f ->
          to instanceof TimestampLTZNanosType t && f.precision() <= t.precision();
      default -> false;
    };
  }

  /** The microsecond type of the kind of {@code nanos}, a nanosecond type. */
  private static DataType microsType(DataType nanos) {
    return nanos instanceof TimestampNTZNanosType
        ? DataTypes.TimestampNTZType : DataTypes.TimestampType;
  }

  /** Why {@code e}, which makes a nanosecond timestamp, declines: the row that fuses it. */
  private static String notBuilt(Expression e) {
    return switch (e) {
      case Cast c -> VarkaZonedDeclines.notYet(
          "CAST(" + c.child().dataType().sql() + " AS " + c.dataType().sql() + ")", 674);
      case If _, CaseWhen _, Greatest _, Least _ -> VarkaZonedDeclines.notYet(
          e.nodeName() + " of a nanosecond timestamp", 699);
      default -> VarkaZonedDeclines.notYet(e.nodeName() + " of a nanosecond timestamp", 675);
    };
  }
}
