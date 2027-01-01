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
import java.time.LocalDate;
import java.util.Optional;
import javax.annotation.Nullable;

import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.MakeTimestamp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;

/**
 * {@code make_timestamp(year, month, day, hour, min, sec)}, its {@code _ntz} and {@code _ltz} forms
 * and the {@code try_} form of each. All six reach the compiler as one class, {@code
 * MakeTimestamp}, whose type says which timestamp it makes and whose {@code failOnError} says what
 * a wrong field does: a {@code try_} form is the plain one outside ANSI mode.
 *
 * <p>The kernel makes the local time of the fields, the answer itself for a {@code TIMESTAMP_NTZ}:
 *
 * <pre>
 *   makeDate(year, month, day) * MICROS_PER_DAY + (hour * 60 + min) * MICROS_PER_MINUTE + sec
 * </pre>
 *
 * where {@code sec} is a {@code DECIMAL(16, 6)}, its unscaled value microseconds. Each field is
 * held to its range, and one outside makes the row null, or declines the batch where Spark raises.
 * Spark takes 60 seconds without a fraction for the start of the next minute, so the seconds are
 * held to 60 million microseconds with that end inside, and the sum rolls the minute, the hour and
 * the date by itself. Any other second from 60 on is an error there and outside the range here.
 * What the literal fields add is one literal of the kernel.
 *
 * <p>The years of {@code MakeDate} are fewer than Spark's. A batch with a live year outside
 * -12799 to 33134 declines in every mode, and the row engine answers or raises: a timestamp that is
 * no long raises in the {@code try_} forms too. Inside those years no product and no sum here can
 * leave its lane, so none is checked.
 */
final class VarkaMakeTimestampCompiler {

  static final String LITERAL_FIELD_REASON =
      "make_timestamp with a literal field outside its range, or a literal year whose dates no"
      + " kernel makes: the row engine answers or raises for every row";
  static final String SECONDS_REASON =
      "make_timestamp whose seconds are no DECIMAL of scale 6 and at most 18 digits, to which the"
      + " analyzer casts them";

  /** The greatest seconds of a row, in microseconds: the start of the next minute. */
  private static final long ROLLED_MINUTE = DateTimeConstants.MICROS_PER_MINUTE;

  private VarkaMakeTimestampCompiler() {
  }

  /**
   * The {@code TIMESTAMP_NTZ} form. A time zone given to {@code make_timestamp} is read and not
   * used where {@code spark.sql.timestampType} makes its answer a {@code TIMESTAMP_NTZ}: a null one
   * makes the row null, and one that names no zone is an error.
   */
  static Optional<VarkaVectorIR> ntz(MakeTimestamp m, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (m.timezone().isDefined()) {
      Optional<String> zone = VarkaZoneCompiler.literalZone(m, m.timezone().get(), sink);
      if (zone.isEmpty()) {
        return Optional.empty();
      }
      if (!VarkaZoneCompiler.resolves(zone.get())) {
        return sink.decline(VarkaZoneCompiler.unresolvedReason(zone.get()), m);
      }
    }
    return localMicros(m, inputs, literals, sink);
  }

  /** The local time of the six fields: its microseconds since the epoch on a clock at UTC. */
  static Optional<VarkaVectorIR> localMicros(MakeTimestamp m, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_FIELDS_MAKE_REASON, m);
    }
    if (!(m.sec().dataType() instanceof DecimalType t) || t.scale() != 6
        || t.precision() > Decimal.MAX_LONG_DIGITS()) {
      return sink.decline(SECONDS_REASON, m);
    }
    Long year = literal(m.year());
    Long month = literal(m.month());
    Long day = literal(m.day());
    Long hour = literal(m.hour());
    Long min = literal(m.min());
    Long sec = literal(m.sec());
    if (isOutside(year, VarkaChrono.MAKE_DATE_MIN_YEAR, VarkaChrono.MAKE_DATE_MAX_YEAR)
        || isOutside(month, 1, 12) || isOutside(day, 1, 31) || isOutside(hour, 0, 23)
        || isOutside(min, 0, 59) || isOutside(sec, 0, ROLLED_MINUTE)) {
      return sink.decline(LITERAL_FIELD_REASON, m);
    }
    Overflow wrong = m.failOnError() ? Overflow.FAIL : Overflow.NULL;
    // The sum of the literal fields, and that of the others.
    long known = 0;
    VarkaVectorIR sum = null;
    if (year != null && month != null && day != null) {
      try {
        known = DateTimeConstants.MICROS_PER_DAY * LocalDate.of(
            year.intValue(), month.intValue(), day.intValue()).toEpochDay();
      } catch (DateTimeException e) {
        return sink.decline(LITERAL_FIELD_REASON, m);
      }
    } else {
      var y = field(m.year(), "year", inputs, literals, sink);
      var mo = y.flatMap(_ -> field(m.month(), "month", inputs, literals, sink));
      var d = mo.flatMap(_ -> field(m.day(), "day", inputs, literals, sink));
      if (d.isEmpty()) {
        return d;
      }
      sum = VarkaNodeCompiler.midnightOf(
          new WidenLane(new MakeDate(y.get(), mo.get(), d.get(), m.failOnError())), sink);
    }
    VarkaVectorIR hours = null;
    if (hour != null) {
      known += hour * DateTimeConstants.MICROS_PER_HOUR;
    } else {
      var h = field(m.hour(), "hour", inputs, literals, sink);
      if (h.isEmpty()) {
        return h;
      }
      hours = new GuardedRange(h.get(), 0, 23, wrong);
    }
    if (min != null) {
      known += min * DateTimeConstants.MICROS_PER_MINUTE;
      if (hours != null) {
        sum = plus(sum, micros(hours, DateTimeConstants.MICROS_PER_HOUR, sink));
      }
    } else {
      var mi = field(m.min(), "minute", inputs, literals, sink);
      if (mi.isEmpty()) {
        return mi;
      }
      VarkaVectorIR minutes = new GuardedRange(mi.get(), 0, 59, wrong);
      if (hours != null) {
        // On the int lane, so that the hour and the minute take one long multiply and not two.
        minutes = plus(new IntArith(IntOp.MUL, Overflow.WRAP, hours, VarkaNodeCompiler.intSlot(
            (int) DateTimeConstants.MINUTES_PER_HOUR, literals)), minutes);
      }
      sum = plus(sum, micros(minutes, DateTimeConstants.MICROS_PER_MINUTE, sink));
    }
    if (sec != null) {
      known += sec;
    } else {
      var s = VarkaDecimalCompiler.value(m.sec(), inputs, literals, sink);
      if (s.isEmpty()) {
        return Optional.empty();
      }
      sum = plus(sum, new GuardedRange(s.get().unscaled(), 0, ROLLED_MINUTE, wrong));
    }
    return Optional.of(known == 0 && sum != null ? sum : plus(sum, sink.longSlot(known)));
  }

  /** An int field of the timestamp, by the rules of {@code make_date}'s operands. */
  private static Optional<VarkaVectorIR> field(Expression e, String name, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    return VarkaNodeCompiler.compileIntOperand(
        e, "make_timestamp's " + name, inputs, literals, sink);
  }

  /**
   * The value of an int or a decimal constant, unscaled; null for a null one, for one that raises
   * and for what is no constant.
   */
  private static @Nullable Long literal(Expression e) {
    if (!e.foldable()) {
      return null;
    }
    Object value;
    try {
      value = e.eval(null);
    } catch (Throwable t) {
      if (!NonFatal.apply(t)) {
        throw t;
      }
      return null;
    }
    return switch (value) {
      case Integer n -> Long.valueOf(n);
      case Decimal d -> Long.valueOf(d.toUnscaledLong());
      case null, default -> null;
    };
  }

  private static boolean isOutside(@Nullable Long value, long least, long most) {
    return value != null && (value < least || value > most);
  }

  /** {@code count}, on the int lane, in microseconds: {@code unit} of them each. */
  private static VarkaVectorIR micros(VarkaVectorIR count, long unit, DeclineSink sink) {
    return new IntArith(IntOp.MUL, Overflow.WRAP, new WidenLane(count), sink.longSlot(unit));
  }

  /** {@code sum + term}, or the term alone where there is no sum yet. */
  private static VarkaVectorIR plus(@Nullable VarkaVectorIR sum, VarkaVectorIR term) {
    return sum == null ? term : new IntArith(IntOp.ADD, Overflow.WRAP, sum, term);
  }
}
