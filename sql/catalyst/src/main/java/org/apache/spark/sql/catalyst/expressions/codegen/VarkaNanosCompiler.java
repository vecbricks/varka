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

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.CaseWhen;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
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
 * <p>Both words are computed on the long lane, and both are valid on the same rows. The null
 * tests read the first word alone.
 */
final class VarkaNanosCompiler {

  private VarkaNanosCompiler() {
  }

  /** A value's two words on the long lane. */
  record Parts(VarkaVectorIR micros, VarkaVectorIR nanos) {}

  /**
   * The family's claim: a cast of a nanosecond timestamp to a microsecond type or to {@code DATE},
   * each of which declines naming the row that fuses it.
   */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(e instanceof Cast c) || !VarkaTypes.isNanos(c.child().dataType())) {
      return null;
    }
    DataType to = c.dataType();
    if (to.equals(DataTypes.DateType) || VarkaTypes.isNtz(to) || VarkaTypes.isLtz(to)) {
      return () -> sink.off(VarkaFamily.NANOS)
          ? sink.decline(VarkaFamily.NANOS.offReason(), c) : sink.decline(notBuilt(c), c);
    }
    return null;
  }

  /**
   * Both words of {@code e}, a nanosecond timestamp. A form that needs the first alone asks
   * {@link #micros}, which reads no second input.
   */
  static Optional<Parts> parts(Expression e, VarkaSlotTable inputs, DeclineSink sink) {
    return micros(e, inputs, sink).flatMap(m ->
        word(e, VarkaDerivedKind.NANOS_WITHIN_MICRO, inputs, sink).map(n -> new Parts(m, n)));
  }

  /** The first word of {@code e}, a nanosecond timestamp: its value floored to a microsecond. */
  static Optional<VarkaVectorIR> micros(
      Expression e, VarkaSlotTable inputs, DeclineSink sink) {
    return word(e, VarkaDerivedKind.NANOS_MICROS, inputs, sink);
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
      case Literal l when l.value() instanceof TimestampNanosVal v ->
          Optional.of(sink.longSlot(first ? v.epochMicros : v.nanosWithinMicro));
      // More digits of the fraction hold the same nanoseconds.
      case Cast c when widens(c.child().dataType(), c.dataType()) ->
          word(c.child(), kind, inputs, sink);
      default -> sink.decline(notBuilt(e), e);
    };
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

  /** Whether a cast between the two reads the first word alone: to its own kind, or to a date. */
  private static boolean dropsNanos(DataType from, DataType to) {
    return to.equals(DataTypes.DateType)
        || (from instanceof TimestampNTZNanosType ? VarkaTypes.isNtz(to) : VarkaTypes.isLtz(to));
  }

  /** Why {@code e}, over a nanosecond timestamp, declines: the row that fuses it. */
  private static String notBuilt(Expression e) {
    return switch (e) {
      case Cast c -> VarkaZonedDeclines.notYet(
          "CAST(" + c.child().dataType().sql() + " AS " + c.dataType().sql() + ")",
          dropsNanos(c.child().dataType(), c.dataType()) ? 699 : 674);
      case If _, CaseWhen _, Coalesce _, Greatest _, Least _ -> VarkaZonedDeclines.notYet(
          e.nodeName() + " of a nanosecond timestamp", 699);
      default -> VarkaZonedDeclines.notYet(e.nodeName() + " of a nanosecond timestamp", 675);
    };
  }
}
