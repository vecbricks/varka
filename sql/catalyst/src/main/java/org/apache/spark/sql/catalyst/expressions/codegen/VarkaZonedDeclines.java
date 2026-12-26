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
import org.apache.spark.sql.catalyst.expressions.ConvertTimezone;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.FromUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.In;
import org.apache.spark.sql.catalyst.expressions.InSet;
import org.apache.spark.sql.catalyst.expressions.KnownNotNull;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeTimestamp;
import org.apache.spark.sql.catalyst.expressions.MicrosToTimestamp;
import org.apache.spark.sql.catalyst.expressions.MillisToTimestamp;
import org.apache.spark.sql.catalyst.expressions.Minute;
import org.apache.spark.sql.catalyst.expressions.MonthsBetween;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.SecondWithFraction;
import org.apache.spark.sql.catalyst.expressions.SecondsToTimestamp;
import org.apache.spark.sql.catalyst.expressions.SubtractTimestamps;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.TimestampAdd;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampAddYMInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampDiff;
import org.apache.spark.sql.catalyst.expressions.ToUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.TruncTimestamp;
import org.apache.spark.sql.catalyst.expressions.TryEval;
import org.apache.spark.sql.catalyst.expressions.UnixMicros;
import org.apache.spark.sql.catalyst.expressions.UnixMillis;
import org.apache.spark.sql.catalyst.expressions.UnixSeconds;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StringType;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;

/**
 * The reason an expression over a {@code TIMESTAMP} that no arm claimed declines with. Both ends
 * of the fallback ask it, {@code VarkaNodeCompiler.fallback} and the end of
 * {@code VarkaConditionCompiler.compileCond}, and so do the sites that answer before either: the
 * floating check, the hash's word and the decimal compiler.
 *
 * <p>It answers for an expression with a {@code TIMESTAMP} operand or result, and for every
 * {@code ConvertTimezone}. A {@code RuntimeReplaceable} is compiled as its replacement before
 * this is asked, so the classes named here are the ones the compiler sees, not the ones SQL
 * writes. A text is {@code <what> is row <n>'s: not fused yet}, naming the row that fuses the
 * expression, but where no row does: a cast to or from a {@code STRING}, a form that is NULL on
 * an error ({@link #nullOnErrorReason}), and what no row of the milestone names.
 */
final class VarkaZonedDeclines {

  private VarkaZonedDeclines() {
  }

  /** The text of an expression that a later row fuses: what it is, and the row. */
  static String notYet(String what, int row) {
    return what + " is row " + row + "'s: not fused yet";
  }

  /** Whether {@code e} has a TIMESTAMP operand or result. */
  private static boolean touches(Expression e) {
    if (VarkaTypes.isLtz(e.dataType())) {
      return true;
    }
    var children = e.children().iterator();
    while (children.hasNext()) {
      if (VarkaTypes.isLtz(children.next().dataType())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Why {@code e}, which no arm claimed, declines, where it is an expression over a
   * TIMESTAMP or convert_timezone; empty for any other expression.
   */
  static Optional<String> reason(Expression e) {
    // Row 670 owns convert_timezone whichever timestamp it is given: its operand is a
    // TIMESTAMP_NTZ, and a TIMESTAMP reaches it under a cast.
    if (e instanceof ConvertTimezone) {
      return Optional.of(notYet("convert_timezone", 670));
    }
    if (!touches(e)) {
      return Optional.empty();
    }
    return Optional.of(switch (e) {
      // A literal and an IN list are read once the type is on the long lane.
      case Literal _ -> notYet("a TIMESTAMP literal", 656);
      case In _ -> notYet("IN over a TIMESTAMP", 656);
      case InSet _ -> notYet("IN over a TIMESTAMP", 656);
      case Hour _ -> notYet("hour of a TIMESTAMP", 657);
      case Minute _ -> notYet("minute of a TIMESTAMP", 657);
      case Second _ -> notYet("second of a TIMESTAMP", 657);
      case SecondWithFraction _ -> notYet("the fractional second of a TIMESTAMP", 668);
      case TimeBucket _ -> notYet("time_bucket of a TIMESTAMP", 668);
      case Cast c -> cast(c);
      case TruncTimestamp _ -> notYet("date_trunc", 670);
      case MonthsBetween _ -> notYet("months_between", 670);
      case FromUTCTimestamp _ -> notYet("from_utc_timestamp", 670);
      case ToUTCTimestamp _ -> notYet("to_utc_timestamp", 670);
      case MakeTimestamp _ -> notYet("make_timestamp", 670);
      // make_timestamp of a date and a time, and a TIME cast to TIMESTAMP after the
      // optimizer's rewrite, arrive as this call.
      case StaticInvoke si when "makeTimestamp".equals(si.functionName()) ->
          notYet("make_timestamp", 670);
      case SubtractTimestamps _ -> notYet("TIMESTAMP minus TIMESTAMP", 671);
      case TimestampAddInterval _ -> notYet("a TIMESTAMP plus a day-time interval", 671);
      case TimestampAddYMInterval _ ->
          notYet("a TIMESTAMP plus a year-month interval", 671);
      case TimestampAdd _ -> notYet("timestampadd of a TIMESTAMP", 671);
      case TimestampDiff _ -> notYet("timestampdiff of a TIMESTAMP", 671);
      case SecondsToTimestamp _ -> notYet("timestamp_seconds", 667);
      case MillisToTimestamp _ -> notYet("timestamp_millis", 667);
      case MicrosToTimestamp _ -> notYet("timestamp_micros", 667);
      case UnixSeconds _ -> notYet("unix_seconds", 667);
      case UnixMillis _ -> notYet("unix_millis", 667);
      case UnixMicros _ -> notYet("unix_micros", 667);
      case KnownNotNull _ -> notYet("known_not_null of a TIMESTAMP", 667);
      case TryEval _ -> notYet("try_eval of a TIMESTAMP", 667);
      default -> e.nodeName() + " over a TIMESTAMP: no row of milestone 9 fuses it";
    });
  }

  /**
   * Why {@code e}, arithmetic that is NULL on an error, declines where it is over a TIMESTAMP;
   * empty for any other expression. It is the form a {@code try_} function compiles to, and no
   * row fuses it: row 671 takes the forms that raise.
   */
  static Optional<String> nullOnErrorReason(Expression e) {
    if (!touches(e)) {
      return Optional.empty();
    }
    String what = switch (e) {
      case SubtractTimestamps _ -> "TIMESTAMP minus TIMESTAMP";
      case TimestampAddInterval _ -> "a TIMESTAMP plus a day-time interval";
      case TimestampAddYMInterval _ -> "a TIMESTAMP plus a year-month interval";
      default -> e.nodeName() + " over a TIMESTAMP";
    };
    return Optional.of(what + " that is NULL on an error: no row fuses it yet");
  }

  /** A cast with a TIMESTAMP side: the row of the pair, as the cast matrix has it. */
  private static String cast(Cast c) {
    DataType from = c.child().dataType();
    DataType to = c.dataType();
    String spelled = "CAST(" + from.sql() + " AS " + to.sql() + ")";
    if (from instanceof StringType || to instanceof StringType) {
      return spelled + ": a STRING side is out by the owner's decision of 14 October 2026";
    }
    DataType other = VarkaTypes.isLtz(from) ? to : from;
    // Ahead of the registry's lookup: the nanosecond casts are one row's, whatever it holds.
    if (other instanceof TimestampLTZNanosType || other instanceof TimestampNTZNanosType) {
      return notYet(spelled, 674);
    }
    if (VarkaTypes.idOf(other) == null) {
      return c.nodeName() + " over a TIMESTAMP: no row of milestone 9 fuses it";
    }
    if (VarkaTypes.isLtz(from) && DataTypes.DateType.equals(to)) {
      return notYet(spelled, 657);
    }
    boolean toInstant = VarkaTypes.isLtz(to)
        && (DataTypes.DateType.equals(from) || VarkaTypes.isNtz(from));
    return notYet(spelled, toInstant ? 690 : 669);
  }
}
