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

package org.apache.spark.sql.execution;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.InterpretedUnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaPredicate;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.PartialVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaConjunctSpec;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDerivedInput;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaInputBound;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.DecimalWords;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaGuardSpecs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaGuardSpecs.Verdict;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser$;
import org.apache.spark.sql.catalyst.plans.logical.LogicalPlan;
import org.apache.spark.sql.catalyst.plans.logical.Project;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.execution.varka.VarkaFallbackAccounting;
import org.apache.spark.sql.execution.varka.VarkaKernelRunner;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.ByteType;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DateType;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.DoubleType;
import org.apache.spark.sql.types.FloatType;
import org.apache.spark.sql.types.IntegerType;
import org.apache.spark.sql.types.LongType;
import org.apache.spark.sql.types.ShortType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampNTZType;
import org.apache.spark.sql.types.TimestampType;
import org.apache.spark.sql.types.YearMonthIntervalType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The domains of the coverage table's guarded rows (VARKA-279), below the session (VARKA-509).
 * A row whose kernel can decline a batch names in the table the predicate inside which it
 * answers. Each such row runs over the edges fixture, which straddles every guard's bound, cut
 * as TLP cuts a table - the rows inside the domain, outside it and where it is unknown, each
 * partition a fixture of its own - as a projection and as a filter. Inside and under IS NULL
 * the kernel serves every batch and declines nothing; outside, every batch declines but one the
 * kernel's all-null shortcut answers before any guard runs, every output null; and each
 * batch's status is the one {@code VarkaGuardSpecs}' verdict on its rows calls for, exact under
 * {@code exactRefusalStatus}. The answers are the harness's: Spark's on every batch a kernel
 * answers.
 *
 * <p>The harness hands the evaluator each batch itself, so a batch's status is its own, read off
 * the decline the kernel threw: no JFR recording, and no batch hidden behind a row path that
 * raised before reaching it.
 */
public final class VarkaDomains {

  private VarkaDomains() {}

  // ---------------------------------------------------------------------------------------------
  // The edges fixture
  // ---------------------------------------------------------------------------------------------

  /** The columns an edges row sets, with the mixed fixture's first row's values. */
  private static final Map<String, String> DEFAULTS = defaults();

  private static Map<String, String> defaults() {
    var out = new LinkedHashMap<String, String>();
    out.put("d", "DATE'2024-01-31'");
    out.put("d2", "DATE'2024-02-29'");
    out.put("i", "3");
    out.put("l", "5000000000");
    out.put("l2", "1");
    out.put("m", "0");
    out.put("y", "0");
    out.put("mm", "0");
    out.put("t", "TIME'12:34:56.789'");
    out.put("t2", "TIME'00:00:00'");
    out.put("dt", "INTERVAL '1 02:03:04.5' DAY TO SECOND");
    out.put("dt2", "INTERVAL '0 00:00:00' DAY TO SECOND");
    out.put("y1", "3");
    out.put("y2", "4");
    out.put("s1", "300");
    out.put("s2", "-400");
    return out;
  }

  /** A bigint source value: the map's digits, or a null where the map says NULL. */
  private static String bigint(String value) {
    return value.equals("NULL") ? "CAST(NULL AS BIGINT)" : "CAST('" + value + "' AS BIGINT)";
  }

  /** An edges row: {@link #DEFAULTS} with {@code overrides}, pairs of a column and its value. */
  private static String row(String... overrides) {
    var v = new LinkedHashMap<>(DEFAULTS);
    for (int k = 0; k < overrides.length; k += 2) {
      if (v.put(overrides[k], overrides[k + 1]) == null) {
        throw new IllegalArgumentException("no column " + overrides[k]);
      }
    }
    return "(" + v.get("d") + ", " + v.get("d2") + ", " + v.get("i") + ", " + v.get("m") + ", "
        + v.get("y") + ", " + v.get("mm") + ", " + bigint(v.get("l")) + ", "
        + bigint(v.get("l2")) + ", " + v.get("t") + ", " + v.get("t2") + ", "
        + v.get("dt") + ", " + v.get("dt2") + ", "
        + "CAST(" + v.get("y1") + " AS TINYINT), CAST(" + v.get("y2") + " AS TINYINT), "
        + "CAST(" + v.get("s1") + " AS SMALLINT), CAST(" + v.get("s2") + " AS SMALLINT))";
  }

  /**
   * A row whose {@code ym} is {@code months}, through the view's {@code make_ym_interval(y, mm)};
   * Java's truncating division and remainder agree in sign, so the two parts add back to the
   * count.
   */
  private static String ymRow(long months, String m) {
    return row("m", m, "y", Long.toString(months / 12), "mm", Long.toString(months % 12));
  }

  private static List<Long> around(long lo, long hi) {
    return List.of(lo - 1, lo, hi, hi + 1);
  }

  private static String day(long v) {
    return "date_from_unix_date(" + v + ")";
  }

  /**
   * The fixture the guarded rows' partitions are cut from: for every guard the table's rows
   * carry, its bound and one past it on both sides, in the column the guard reads. {@code i} at
   * the int extremes and one in from each, at the day-interval limit, at the month range and at
   * the months of {@code make_date}, at the ends of {@code make_ym_interval(i, i)}'s sum and of its
   * guard on the years, at the ends of {@code make_dt_interval(i, i, i)}'s sum, and at the ends of
   * the positions {@code bit_get} reads;
   * {@code d} of year 9999 beside the {@code i} that takes
   * {@code year(d) + i} to the int's top and one past, and {@code d} at the column bound's ends
   * and one past each (VARKA-379), and at the days a DATE converts to TIMESTAMP_NTZ without
   * overflow and one past each; the TIMESTAMP_NTZ values a day inside those days, {@code ntz}
   * near the long's top beside {@code ntz2} near its bottom, whose difference and whose sum with
   * a day overflow, {@code ntz} near the bottom beside the greatest interval, whose difference
   * overflows, and the least interval, whose negation does, also beside a null {@code ntz}, and
   * a {@code d} past those days beside a null {@code ntz2}; {@code dt} at the long's top and one
   * in from it beside a one-microsecond {@code dt2}, whose sum overflows at the top, and at the
   * bottom and one in from it beside the same, whose difference overflows at the bottom;
   * {@code ym} at the month range on both
   * signs, at the counts of eight digits that its cast to {@code DECIMAL(10, 2)} admits, at the
   * one count whose negation overflows and one in from it, and at the counts whose
   * difference with {@code ymm} leaves the int, {@code ymm} at its most negative; a time at each
   * end of the day and at the narrow types' bounds in whole seconds; the narrow lanes' bounds.
   * Then rows null in those columns, one column group at a time and all at once, which the
   * {@code IS NULL} partitions select. The other columns hold
   * the mixed fixture's first row. A bigint sits at the narrow types' bounds and one past each, for
   * the integral casts' guards, and at the long's own ends for its arithmetic; {@code l2} is null
   * beside a live {@code l}, and overflows the sum on its own, for the checked sums' domains, and
   * the day-time interval sits at the cast's guard, +/- (2^52 - 1) microseconds and one past each
   * side (VARKA-610), and at the guards of its cast to a decimal and of a decimal's to it.
   */
  static String edgesSql() {
    long dayLimit = VarkaChrono.INTERVAL_DAY_LIMIT_DAYS;
    long minMonths = VarkaChrono.MONTH_ARITH_MIN_MONTHS;
    long maxMonths = VarkaChrono.MONTH_ARITH_MAX_MONTHS;
    long lastNtzDay = VarkaCoverageDifferentialSuite$.MODULE$.lastNtzDay();
    var ints = new ArrayList<Long>(List.of((long) Integer.MIN_VALUE, Integer.MIN_VALUE + 1L,
        Integer.MAX_VALUE - 1L, (long) Integer.MAX_VALUE));
    ints.addAll(around(-dayLimit, dayLimit));
    ints.addAll(around(minMonths, maxMonths));
    ints.addAll(around(1, 12));
    // make_ym_interval(i, i), 13 times the count: its checked sum's ends, and its years' guard's.
    ints.addAll(around(Integer.MIN_VALUE / 13, Integer.MAX_VALUE / 13));
    ints.addAll(around(-(Integer.MAX_VALUE / 12), Integer.MAX_VALUE / 12));
    // make_dt_interval(i, i, i): the ends of its checked sums; its days' guard is dayLimit.
    long dtLimit = Long.MAX_VALUE / (DateTimeConstants.MICROS_PER_DAY
        + DateTimeConstants.MICROS_PER_HOUR + DateTimeConstants.MICROS_PER_MINUTE);
    ints.addAll(around(-dtLimit, dtLimit));
    // The positions bit_get admits at a SMALLINT, an INT and a BIGINT and one past each end: -1
    // and 0, then each last position and the width.
    ints.addAll(List.of(-1L, 0L));
    for (long width : List.of(16L, 32L, 64L)) {
      ints.addAll(List.of(width - 1, width));
    }
    var rows = new ArrayList<String>();
    ints.forEach(i -> rows.add(row("i", Long.toString(i))));
    // A bigint at the narrow types' bounds and one past each, the casts' guards (VARKA-332).
    var longs = new ArrayList<Long>(around(Byte.MIN_VALUE, Byte.MAX_VALUE));
    longs.addAll(around(Short.MIN_VALUE, Short.MAX_VALUE));
    longs.forEach(l -> rows.add(row("l", Long.toString(l))));
    // The long's ends and one in from each, for the checked bigint arithmetic (VARKA-104): with
    // the fixture's l2 of 1, `l + l2` and `l + 1` overflow at Long.MAX_VALUE, and `l - l2`, `-l`
    // and `abs(l)` at Long.MIN_VALUE.
    for (long l : List.of(Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE - 1,
        Long.MAX_VALUE)) {
      rows.add(row("l", Long.toString(l)));
    }
    // The seconds and the milliseconds whose microseconds a long holds, and one past each end,
    // for the conversions from the epoch (row 667).
    for (long unit : List.of(DateTimeConstants.MICROS_PER_SECOND,
        DateTimeConstants.MICROS_PER_MILLIS)) {
      around(-(Long.MAX_VALUE / unit), Long.MAX_VALUE / unit)
          .forEach(l -> rows.add(row("l", Long.toString(l))));
    }
    // The counts of nanoseconds that one division splits, and one past each end (row 699).
    around(-2_251_799_813_685_000L, 2_251_799_813_684_999L)
        .forEach(l -> rows.add(row("l", Long.toString(l))));
    // The sums' second operand (VARKA-610): a null beside a live `l`, which only the domain's
    // `l2 IS NULL` term puts under unknown, and an overflow `l2` alone causes each way, so the
    // guard reads both operands rather than the fixture's constant 1.
    rows.add(row("l2", "NULL"));
    rows.add(row("l", "1", "l2", Long.toString(Long.MAX_VALUE)));
    rows.add(row("l", "1", "l2", Long.toString(Long.MIN_VALUE)));
    // The capped 128-bit sum's check (VARKA-719): the edges view scales `d38` and `d38b` by
    // 10^19, so at both ends of the long their sum passes 10^38 - 1, and at opposite ends their
    // difference does.
    rows.add(row("l", Long.toString(Long.MAX_VALUE), "l2", Long.toString(Long.MAX_VALUE)));
    rows.add(row("l", Long.toString(Long.MIN_VALUE), "l2", Long.toString(Long.MIN_VALUE)));
    rows.add(row("l", Long.toString(Long.MAX_VALUE), "l2", Long.toString(Long.MIN_VALUE)));
    rows.add(row("l", Long.toString(Long.MIN_VALUE), "l2", Long.toString(Long.MAX_VALUE)));
    for (long i : List.of(Integer.MAX_VALUE - 9999L, Integer.MAX_VALUE - 9998L)) {
      rows.add(row("d", "DATE'9999-12-31'", "i", Long.toString(i)));
    }
    around(VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS)
        .forEach(v -> rows.add(row("d", day(v))));
    around(-lastNtzDay, lastNtzDay).forEach(v -> rows.add(row("d", day(v))));
    // The DATE ends, where a shift by the default byte or short offset leaves INT. The low one is
    // a day in, since the view takes the day count's `abs`. A null `i` keeps the rows out of the
    // batch that CAST(i AS INTERVAL DAY) declines on its input bound.
    rows.add(row("d", day(Integer.MAX_VALUE), "i", "NULL"));
    rows.add(row("d", day(Integer.MIN_VALUE + 1L), "i", "NULL"));
    rows.add(row("d", day(lastNtzDay - 1), "d2", day(-(lastNtzDay - 1))));
    rows.add(row("d", day(-(lastNtzDay - 1)), "t", "TIME'00:00:00'",
        "dt", "INTERVAL '106751991 04:00:54.775807' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND"));
    // The day-time sum and difference at the long's ends (VARKA-103): the first pair past it
    // and the last inside it, each way.
    String micro = "INTERVAL '0 00:00:00.000001' DAY TO SECOND";
    rows.add(row("dt", "INTERVAL '106751991 04:00:54.775807' DAY TO SECOND", "dt2", micro));
    rows.add(row("dt", "INTERVAL '106751991 04:00:54.775806' DAY TO SECOND", "dt2", micro));
    rows.add(row("dt", "INTERVAL '-106751991 04:00:54.775807' DAY TO SECOND", "dt2", micro));
    rows.add(row("dt", "INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND", "dt2", micro));
    // The day-time cast's guard (VARKA-332, VARKA-610): its exact bound of 2^52 - 1
    // microseconds, 52124 days 23:53:47.370495, and one microsecond past each side.
    rows.add(row("dt", "INTERVAL '52124 23:53:47.370495' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '-52124 23:53:47.370495' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '52124 23:53:47.370496' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '-52124 23:53:47.370496' DAY TO SECOND"));
    // The guard of dt / 7, half of 7 nearer zero, and one microsecond past each side.
    rows.add(row("dt", "INTERVAL '52124 23:53:47.370492' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '-52124 23:53:47.370492' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '52124 23:53:47.370493' DAY TO SECOND"));
    rows.add(row("dt", "INTERVAL '-52124 23:53:47.370493' DAY TO SECOND"));
    // The guard of 2^58 - 1 microseconds that truncates a DECIMAL(18, 6), and one past each side.
    for (String bound : List.of("3335999 17:22:31.711743", "3335999 17:22:31.711744")) {
      rows.add(row("dt", "INTERVAL '" + bound + "' DAY TO SECOND"));
      rows.add(row("dt", "INTERVAL '-" + bound + "' DAY TO SECOND"));
    }
    // The hundredths of a second whose microseconds a long holds, and one past each side: d18 is
    // the bigint at scale 2.
    around(-(Long.MAX_VALUE / 10_000), Long.MAX_VALUE / 10_000)
        .forEach(l -> rows.add(row("l", Long.toString(l))));
    // The whole seconds at the narrow types' bounds and one past each side, for the casts of a
    // day-time interval to TINYINT and SMALLINT (VARKA-332).
    for (String bound : List.of("00:02:07.999999", "00:02:08", "09:06:07.999999", "09:06:08")) {
      rows.add(row("dt", "INTERVAL '0 " + bound + "' DAY TO SECOND"));
      rows.add(row("dt", "INTERVAL '-0 " + bound + "' DAY TO SECOND"));
    }
    // The same bounds as times of day, for the casts of a TIME to TINYINT and SMALLINT.
    for (String bound : List.of("00:02:07.999999", "00:02:08", "09:06:07.999999", "09:06:08")) {
      rows.add(row("t", "TIME'" + bound + "'"));
    }
    // The last microsecond of the day before the last convertible one, about four hours below
    // the long's top, beside the int's and the long's top: `timestampadd` past the long.
    for (String[] quantity : List.of(new String[] {"i", Integer.toString(Integer.MAX_VALUE)},
        new String[] {"l", Long.toString(Long.MAX_VALUE)})) {
      rows.add(row("d", day(lastNtzDay - 1), "t", "TIME'23:59:59.999999'", quantity[0],
          quantity[1]));
    }
    // An instant at the first and last microsecond of the seconds an INT, a SMALLINT and a
    // TINYINT hold, and the next one past each, for the casts of a TIMESTAMP (row 669).
    for (String[] at : new String[][] {
        {"1901-12-13", "20:45:51.999999"}, {"1901-12-13", "20:45:52"},
        {"2038-01-19", "03:14:07.999999"}, {"2038-01-19", "03:14:08"},
        {"1969-12-31", "14:53:51.999999"}, {"1969-12-31", "14:53:52"},
        {"1970-01-01", "09:06:07.999999"}, {"1970-01-01", "09:06:08"},
        {"1969-12-31", "23:57:51.999999"}, {"1969-12-31", "23:57:52"},
        {"1970-01-01", "00:02:07.999999"}, {"1970-01-01", "00:02:08"}}) {
      rows.add(row("d", "DATE'" + at[0] + "'", "t", "TIME'" + at[1] + "'"));
    }
    // Each guard on one operand alone beside a null in the other: the guard declines the batch
    // though the row's value is null. A batch null on every row in the other column, as each is
    // at one row a batch, takes the all-null shortcut only for a guard the kernel declines on
    // and Spark would not raise on; a check Spark raises on holds the shortcut back.
    rows.add(row("d", "NULL", "dt", "INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND"));
    rows.add(row("d2", "NULL", "d", day(lastNtzDay + 1)));
    var months = new ArrayList<>(around(minMonths, maxMonths));
    months.addAll(around(-maxMonths, -minMonths));
    // The counts of eight digits, which a DECIMAL(10, 2) holds.
    months.addAll(around(-99_999_999, 99_999_999));
    months.forEach(n -> rows.add(ymRow(n, "0")));
    rows.addAll(List.of(ymRow(Integer.MIN_VALUE, "0"), ymRow(Integer.MIN_VALUE, "1"),
        ymRow(Integer.MIN_VALUE + 1L, "0"), ymRow(Integer.MAX_VALUE, "0"),
        ymRow(Integer.MAX_VALUE, "-1"), row("m", Integer.toString(Integer.MIN_VALUE)),
        row("t", "TIME'00:00:00'", "t2", "TIME'23:59:59.999999'"),
        row("t", "TIME'23:59:59.999999'", "t2", "TIME'00:00:00.000001'"),
        // A sum and a product that leave the narrow type, a difference that leaves it in the
        // other direction, and the minimum that negation and abs refuse. The short product needs
        // a row of its own inside the range: the other rows' 300 * -400 is out of it.
        row("s1", "100", "s2", "3"),
        row("y1", "-128", "y2", "-128", "s1", "-32768", "s2", "-32768"),
        row("y1", "127", "y2", "-128", "s1", "32767", "s2", "-32768"),
        // A zero narrow divisor beside a live dividend (VARKA-30): `s1 % s2`, `y1 % y2`, their
        // `pmod`s and `s1 div s2` raise under ANSI, so their kernels decline the batch, as
        // `i div s1` does for its zero s1.
        row("y2", "0", "s1", "0", "s2", "0"),
        row("y1", "NULL", "y2", "NULL", "s1", "NULL", "s2", "NULL"),
        // Both bigints zero, so a checked product of two wide columns, or of a wide one and a
        // BIGINT, has a row inside its 10^38 - 1 bound (VARKA-362b2).
        row("l", "0", "l2", "0"),
        "(NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, "
            + "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)",
        row("i", "NULL"), row("i", "NULL", "d", day(VarkaChrono.CONTRACT_MAX_DAYS + 1)),
        row("d", "NULL"), row("m", "NULL", "y", "NULL", "mm", "NULL"),
        row("t", "NULL", "t2", "NULL")));
    return VarkaCoverageDifferentialSuite$.MODULE$.wideDecimalView(
        CollectionConverters.asScala(rows).toList());
  }

  // ---------------------------------------------------------------------------------------------
  // The total domains
  // ---------------------------------------------------------------------------------------------

  /** Why a rounding row's outside is empty: the fixture, not the row's own domain. */
  private static final String BAND_ABSENT = "the fixture's x holds only Spark's special values "
      + "and the extremes, none in the rounding band; VarkaEmitterScaleRoundingSuite's "
      + "declinesTheBand holds the guard (VARKA-346)";

  /**
   * Rows whose filter form the compiler declines whole, with the reason it gives: the same
   * promise {@link VarkaAnsiForm#DECLINED} makes for the ANSI form's positions. A row here must
   * still decline for that reason, and a row not here must compile to one kernel.
   */
  static final Map<String, String> FILTER_DECLINED = Map.ofEntries(
      Map.entry("CAST(x AS TINYINT)",
          "a narrow value under a DOUBLE kernel has no lowering (row 343)"));

  /**
   * The bounded D2L's window under TRY: a live lane between 2^51 and the long's end declines the
   * batch, and the fixture's floating columns hold no such value, so no batch of it reaches the
   * window (the TRY cast suites' sweeps and the differential harness hold it).
   */
  private static final String TRY_WINDOW_UNREACHED = "the fixture's floating columns hold no "
      + "value between the window 2^51 and the long's end, so no batch meets the guard";

  private static final String CURRENT_DATE = "the current date is not the last day whose midnight "
      + "is a long, the one the add can overflow on";
  private static final String DAY_OF_2021 = "dy is a day of 2021, whose midnight is a long";
  private static final String INSTANT_OF_2021 = "ltzy is an instant of 2021, so a sum with a few "
      + "hours or days is a long";
  private static final String SUM_OF_2021 = "ltzy is an instant of 2021 and what is added is "
      + "under a year, so the sum is a long";
  private static final String DATE_OF_2021 = "ltzy is an instant of 2021, whose date in any zone "
      + "is far inside the calendar's days";
  private static final String MONTHS_OF_2021 = "ltzy is an instant of 2021, and an hour less 12 "
      + "is a count of months from -12 to 11";
  private static final String DAYS_OF_2021 = "ltzy and dy are of 2021, so the days between them, "
      + "and a date a few days off, are far inside INT";
  private static final String YEAR_2021 = "the year is the literal 2021, which make_date's guard "
      + "admits, and any other wrong field is null";
  private static final String DAYS_OF_NTZ = "the date of a count of microseconds is within "
      + "106751992 days of 1970, so the days between two of them, and a date a few days off, are "
      + "inside INT";

  /**
   * Rows whose outside partition is empty by construction - the guard's bound is the column
   * type's own range, or the guarded value cannot reach the bound from any value of the column -
   * with the reason. Checked both ways: an unlisted row with no row outside fails, so the check
   * cannot pass on a partition that selects nothing, and a listed row with rows outside fails as
   * stale.
   */
  static final Map<String, String> TOTAL = Map.ofEntries(
      Map.entry("ym * 0.5D", "half of an int month count rounds to an int, so the guard never "
          + "fires on any month count"),
      Map.entry("try_mod(x, x2)", "a zero divisor is answered, and no pair of the fixture's x and "
          + "x2 puts a finite dividend over a divisor 2^53 times smaller"),
      Map.entry("extract(YEAR FROM ym) - 1",
          "the quotient is within +/-178956970, so the checked subtract cannot overflow"),
      Map.entry("time_from_millis(time_to_millis(t2))",
          "a TIME's millisecond count is inside the day by construction"),
      Map.entry("time_from_micros(time_to_micros(t))",
          "a TIME's microsecond count is inside the day by construction"),
      Map.entry("t + INTERVAL '0 00:00:00' DAY TO SECOND",
          "a zero interval leaves the sum where the time was, inside the day"),
      Map.entry("CAST(time_to_millis(t) AS INT)",
          "a day's milliseconds, under 86400000, always fit an int"),
      Map.entry("CAST(time_to_millis(t) AS INT) > i",
          "a day's milliseconds, under 86400000, always fit an int"),
      Map.entry("CAST(dy AS TIMESTAMP)", DAY_OF_2021),
      Map.entry("CAST(dy AS TIMESTAMP_NTZ(9))", DAY_OF_2021),
      Map.entry("CAST(dy AS TIMESTAMP_LTZ(9))", DAY_OF_2021),
      Map.entry("CAST(dy AS TIMESTAMP) <= ltzy", DAY_OF_2021),
      Map.entry("hour(ltzy + INTERVAL '1' HOUR)", INSTANT_OF_2021),
      Map.entry("date_trunc('SECOND', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('MINUTE', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('HOUR', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('DAY', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('WEEK', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('MONTH', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('QUARTER', ltzy)", DATE_OF_2021),
      Map.entry("date_trunc('YEAR', ltzy)", DATE_OF_2021),
      Map.entry("year(ltzy)", DATE_OF_2021),
      Map.entry("quarter(ltzy)", DATE_OF_2021),
      Map.entry("month(ltzy)", DATE_OF_2021),
      Map.entry("day(ltzy)", DATE_OF_2021),
      Map.entry("dayofyear(ltzy)", DATE_OF_2021),
      Map.entry("weekofyear(ltzy)", DATE_OF_2021),
      Map.entry("extract(YEAROFWEEK FROM ltzy)", DATE_OF_2021),
      Map.entry("last_day(ltzy)", DATE_OF_2021),
      Map.entry("trunc(ltzy, 'YEAR')", DATE_OF_2021),
      Map.entry("trunc(ltzy, 'QUARTER')", DATE_OF_2021),
      Map.entry("trunc(ltzy, 'MONTH')", DATE_OF_2021),
      Map.entry("datediff(ltzy, dy)", DAYS_OF_2021),
      Map.entry("date_diff(ltzy, dy)", DAYS_OF_2021),
      Map.entry("date_add(ltzy, 1)", DAYS_OF_2021),
      Map.entry("date_sub(ltzy, 1)", DAYS_OF_2021),
      Map.entry("dateadd(ltzy, 7)", DAYS_OF_2021),
      Map.entry("add_months(ltzy, 1)", DATE_OF_2021),
      Map.entry("minute(greatest(ltzy, ltzy + INTERVAL '-90' MINUTE))", INSTANT_OF_2021),
      Map.entry("ltzy + INTERVAL '1' DAY", INSTANT_OF_2021),
      Map.entry("ltzy + INTERVAL '-1 02:30:00' DAY TO SECOND", INSTANT_OF_2021),
      Map.entry("ltzy - TIMESTAMP '2021-06-01 00:00:00'", INSTANT_OF_2021),
      Map.entry("ltzy - INTERVAL '1' DAY", INSTANT_OF_2021),
      Map.entry("ltzy - dy", DAY_OF_2021),
      Map.entry("timestampdiff(HOUR, TIMESTAMP '2021-06-01 00:00:00', ltzy)", INSTANT_OF_2021),
      Map.entry("timestampdiff(HOUR, dy, ltzy)", DAY_OF_2021),
      Map.entry("timestampdiff(DAY, dy, ltzy)", DAY_OF_2021),
      Map.entry("timestampdiff(WEEK, dy, ltzy)", DAY_OF_2021),
      Map.entry("timestampdiff(MICROSECOND, dy, ltzy)", DAY_OF_2021),
      Map.entry("timestampdiff(MONTH, TIMESTAMP '2019-08-20 12:00:00', ltzy)", DATE_OF_2021),
      Map.entry("timestampdiff(QUARTER, ltzy, TIMESTAMP '2019-08-20 12:00:00')", DATE_OF_2021),
      Map.entry("timestampdiff(YEAR, TIMESTAMP '2019-08-20 12:00:00', ltzy)", DATE_OF_2021),
      Map.entry("timestampdiff(MONTH, dy, ltzy)", DAYS_OF_2021),
      Map.entry("months_between(ltzy, TIMESTAMP '2021-06-01 00:00:00')", DATE_OF_2021),
      Map.entry("hour(ltzy + INTERVAL '1' MONTH)", DATE_OF_2021),
      Map.entry("CAST(date_trunc('MONTH', ltzy) AS DATE)", DATE_OF_2021),
      Map.entry("ltzy + (ntzy - TIMESTAMP_NTZ '2021-06-01 00:00:00')", SUM_OF_2021),
      Map.entry("ltzy - (ntzy - TIMESTAMP_NTZ '2021-06-01 00:00:00')", SUM_OF_2021),
      Map.entry("timestampadd(DAY, unix_date(dy) - 18628, ltzy)", SUM_OF_2021),
      Map.entry("timestampadd(WEEK, 1, ltzy)", SUM_OF_2021),
      Map.entry("extract(YEAR FROM ltzy)", DATE_OF_2021),
      Map.entry("time_bucket(INTERVAL '15' MINUTE, ltzy)", DATE_OF_2021),
      Map.entry("time_bucket(INTERVAL '7' DAY, ltzy)", DATE_OF_2021),
      Map.entry("time_bucket(INTERVAL '1' MONTH, ltzy)", DATE_OF_2021),
      Map.entry("make_timestamp(dy, t)", DAY_OF_2021),
      Map.entry("make_timestamp(dy, t, 'America/Los_Angeles')", DAY_OF_2021),
      Map.entry("make_timestamp(dy)", DAY_OF_2021),
      Map.entry("make_timestamp_ltz(dy, t)", DAY_OF_2021),
      Map.entry("try_make_timestamp(dy, t)", DAY_OF_2021),
      Map.entry("try_make_timestamp_ltz(dy, t)", DAY_OF_2021),
      Map.entry("try_make_timestamp(2021, i, 1, i, i, i)", YEAR_2021),
      Map.entry("try_make_timestamp(2021, i, 1, i, i, i, 'America/Los_Angeles')",
          YEAR_2021),
      Map.entry("try_make_timestamp_ltz(2021, i, 1, i, i, i)", YEAR_2021),
      Map.entry("ltzy + INTERVAL '1' MONTH", DATE_OF_2021),
      Map.entry("ltzy - INTERVAL '1' MONTH", DATE_OF_2021),
      Map.entry("ltzy - CAST(hour(t) - 12 AS INTERVAL MONTH)", MONTHS_OF_2021),
      Map.entry("timestampadd(MONTH, hour(t) - 12, ltzy)", MONTHS_OF_2021),
      Map.entry("timestampadd(QUARTER, 1, ltzy)", DATE_OF_2021),
      Map.entry("timestampadd(YEAR, -1, ltzy)", DATE_OF_2021),
      Map.entry("hour(t) + 1", "an hour is at most 23, so the checked add cannot overflow"),
      Map.entry("try_cast(x AS BIGINT)", TRY_WINDOW_UNREACHED),
      Map.entry("try_cast(f AS BIGINT)", TRY_WINDOW_UNREACHED),
      Map.entry("CAST(d9 AS DOUBLE)", "a nine-digit decimal's unscaled long is under 10^9, far "
          + "inside the bounded L2D's window of 2^51"),
      Map.entry("round(x, 2)", BAND_ABSENT),
      Map.entry("bround(x, 2)", BAND_ABSENT),
      Map.entry("truncate(x, 2)", BAND_ABSENT),
      Map.entry("datediff(ntz, ntz2)", DAYS_OF_NTZ),
      Map.entry("date_diff(ntz, ntz2)", DAYS_OF_NTZ),
      Map.entry("date_add(ntz, 1)", DAYS_OF_NTZ),
      Map.entry("date_sub(ntz, 1)", DAYS_OF_NTZ),
      Map.entry("dateadd(ntz, 7)", DAYS_OF_NTZ),
      Map.entry("try_make_timestamp_ntz(2021, i, 1, i, i, d9)", YEAR_2021),
      Map.entry("make_timestamp_ntz(DATE'2021-06-01', t)",
          "only the last day whose midnight is a long can pass the long with a time of day"),
      Map.entry("CAST(t AS TIMESTAMP_NTZ)", CURRENT_DATE),
      Map.entry("CAST(t AS TIMESTAMP)", CURRENT_DATE),
      Map.entry("time_bucket(INTERVAL '15' MINUTE, ntz)",
          "every NTZ value of the fixtures is a day inside the long, and a 15-minute bucket "
              + "from the epoch starts within 15 minutes below its value"));

  /** The text of a row that reads a nanosecond timestamp, and of one that also reads {@code l}. */
  private static final Pattern NANOS = Pattern.compile("\\b[nz][789]b?\\b");
  private static final Pattern BIGINT = Pattern.compile("\\bl\\b");

  /** Why {@code sql}'s outside partition is empty by construction, null where it is not. */
  private static @Nullable String total(String sql) {
    if (TOTAL.containsKey(sql)) {
      return TOTAL.get(sql);
    }
    if (sql.startsWith("CAST(t9 AS TIMESTAMP_")) {
      return CURRENT_DATE;
    }
    // A count of nanoseconds in `l` leaves the range a kernel splits exactly.
    return NANOS.matcher(sql).find() && !BIGINT.matcher(sql).find()
        ? "every nanosecond timestamp of the fixtures is of 2021, and the row moves it by less "
            + "than a year" : null;
  }

  // ---------------------------------------------------------------------------------------------
  // The check
  // ---------------------------------------------------------------------------------------------

  /** What a row's domain check found, and what it saw, for the test's report. */
  record Result(List<String> findings, List<String> answered, List<String> declined,
      int mayBatches) {
    String report() {
      return String.join("\n\n", findings) + "\n\nanswered: " + String.join(", ", answered)
          + "\ndeclined: " + (declined.isEmpty() ? "nothing" : String.join(", ", declined))
          + "\nbatches whose verdict leaves a guard free to fire: " + mayBatches;
    }
  }

  /** One way a row runs: a projection list, or a filter's condition. */
  private record Form(String name, @Nullable Seq<NamedExpression> list,
      @Nullable Expression condition) {}

  /**
   * {@code expression}'s value on each of {@code fixture}'s rows, by Spark's interpreter, over the
   * plan the optimizer leaves: a stack of projections over the scan, where a domain's
   * {@code BETWEEN} puts its operand in a projection of its own below the comparison.
   */
  static List<InternalRow> sparkValues(String expression, VarkaHarnessPlans.Fixture fixture) {
    NamedExpression alias = VarkaSqlResolve.named(
        CatalystSqlParser$.MODULE$.parseExpression(expression), "v");
    LogicalPlan plan = VarkaHarnessPlans.optimize(new Project(
        CollectionConverters.asScala(List.of(alias)).toList(),
        new VarkaHarnessScan(fixture.columns())));
    var projects = new ArrayList<Project>();
    while (plan instanceof Project p) {
      projects.add(0, p);
      plan = p.child();
    }
    if (!(plan instanceof VarkaHarnessScan) || projects.isEmpty()) {
      throw new IllegalArgumentException(expression + " is no projection over the scan:\n"
          + plan.treeString());
    }
    return evaluate(projects, fixture);
  }

  /**
   * {@link #sparkValues(String, VarkaHarnessPlans.Fixture)} of each of {@code expressions}, each
   * to be evaluated when asked, so an error is its own expression's. The expressions are planned
   * together ({@link VarkaHarnessPlans#together}), where the list comes out as one projection of
   * one entry an expression over the scan, each the entry it would be alone; an expression whose
   * plan is a stack of projections, or whose planning raises, is planned alone when asked.
   */
  static List<Supplier<List<InternalRow>>> sparkValues(List<String> expressions,
      VarkaHarnessPlans.Fixture fixture) {
    List<Seq<NamedExpression>> planned = VarkaHarnessPlans.together(expressions, fixture.columns());
    var out = new ArrayList<Supplier<List<InternalRow>>>();
    for (int i = 0; i < expressions.size(); i++) {
      Seq<NamedExpression> list = planned.get(i);
      String expression = expressions.get(i);
      out.add(list == null ? () -> sparkValues(expression, fixture)
          : () -> evaluate(List.of(new Project(list, new VarkaHarnessScan(fixture.columns()))),
              fixture));
    }
    return out;
  }

  /** The fixture's rows through {@code projects}, the lowest first, by Spark's interpreter. */
  private static List<InternalRow> evaluate(List<Project> projects,
      VarkaHarnessPlans.Fixture fixture) {
    List<InternalRow> rows = fixture.rows();
    for (Project p : projects) {
      var bound = new ArrayList<Expression>();
      for (NamedExpression e : CollectionConverters.asJava(p.projectList())) {
        bound.add(VarkaSqlResolve.bind((Expression) e, p.child().output()));
      }
      UnsafeProjection projection = InterpretedUnsafeProjection.createProjection(
          CollectionConverters.asScala(bound).toList());
      var out = new ArrayList<InternalRow>(rows.size());
      for (InternalRow row : rows) {
        out.add(projection.apply(row).copy());
      }
      rows = out;
    }
    return rows;
  }

  /**
   * The domain check for one guarded row on {@code edges}, under the thread's conf and the
   * current emit options: its three partitions, each as a projection of the expression and as a
   * filter comparing it with a column of its type (a predicate row as the filter it is). And
   * first, on Spark, that each partition has rows, the outside one unless the domain is total.
   */
  static Result check(VarkaCoverageHarnessSuite.Row row, VarkaHarnessPlans.Fixture edges,
      SQLConf conf) {
    String domain = row.domain().orElseThrow();
    var findings = new ArrayList<String>();
    var answered = new ArrayList<String>();
    var declined = new ArrayList<String>();
    int mayBatches = 0;
    // Spark's value of the domain on each row cuts the fixture: each row has exactly one.
    List<InternalRow> truth = sparkValues("(" + domain + ")", edges);
    Map<String, List<InternalRow>> parts = new LinkedHashMap<>();
    for (String p : List.of("inside", "outside", "null")) {
      parts.put(p, new ArrayList<>());
    }
    for (int r = 0; r < truth.size(); r++) {
      InternalRow v = truth.get(r);
      parts.get(v.isNullAt(0) ? "null" : v.getBoolean(0) ? "inside" : "outside")
          .add(edges.rows().get(r));
    }
    if (parts.get("inside").isEmpty()) {
      findings.add("no row inside the domain");
    }
    if (parts.get("null").isEmpty()) {
      findings.add("no row where the domain is unknown");
    }
    String reason = total(row.sql());
    List<InternalRow> outside = parts.get("outside");
    if (reason == null && outside.isEmpty()) {
      findings.add("no row outside the domain, and the row is not listed as a total domain");
    } else if (reason != null && !outside.isEmpty()) {
      findings.add("rows outside the domain (rid " + rids(outside, edges) + "), but the row is "
          + "listed as a total domain: " + reason);
    }
    Seq<Attribute> columns = edges.columns();
    String e = row.executable();
    var forms = new ArrayList<Form>();
    if (row.form().equals("predicate")) {
      forms.add(new Form("a filter", null, VarkaHarnessPlans.condition(e, columns)));
    } else {
      Seq<NamedExpression> list = VarkaHarnessPlans.projection(e, columns);
      DataType t = ((Expression) list.head()).dataType();
      String compared = VarkaAnsiForm.comparison(e, t).orElseThrow(
          () -> new IllegalStateException("no column of type " + t + " beside " + e));
      forms.add(new Form("a projection", list, null));
      forms.add(new Form("a filter", null,
          VarkaHarnessPlans.condition(compared, columns)));
    }
    VarkaEmitOptions options = VarkaColumnarToRowExec$.MODULE$.currentEmitOptions();
    String filterDeclared = FILTER_DECLINED.get(row.sql());
    if (filterDeclared != null) {
      // The filter form is declared declined whole, and it is the same condition under every
      // partition: check it once, and a compile that now fuses is a stale declaration.
      Optional<Form> filter = forms.stream().filter(f -> f.condition() != null).findFirst();
      if (filter.isEmpty()) {
        findings.add(row.sql() + ": a declared filter refusal, but the row has no filter form");
      } else {
        List<VarkaConjunctSpec> specs = VarkaExpressionCompiler.explainPredicate(
            filter.get().condition(), columns, options, VarkaAdmission.NO_HOST_REFUSAL);
        boolean holds = specs.stream().anyMatch(s -> s.decline()
            .map(d -> d.reason().equals(filterDeclared)).orElse(false));
        if (!holds) {
          findings.add(row.sql() + ": the filter's declared refusal `" + filterDeclared
              + "` no longer holds: " + specs);
        }
      }
    }
    // An empty partition - a total domain's outside - has no batch for a kernel to serve or
    // decline, so nothing runs over it; its emptiness is what the list above polices.
    for (Map.Entry<String, List<InternalRow>> part : parts.entrySet()) {
      if (part.getValue().isEmpty()) {
        continue;
      }
      String partition = part.getKey();
      var fixture = new VarkaHarnessPlans.Fixture(columns, part.getValue());
      for (Form form : forms) {
        String where = partition + " the domain, in " + form.name();
        String context = row.sql() + ", " + where;
        if (form.condition() != null && filterDeclared != null) {
          continue;
        }
        VarkaExpressionHarness.Outcome outcome = form.list() != null
            ? VarkaExpressionHarness.projection(context, form.list(), fixture, conf)
            : VarkaExpressionHarness.filter(context, form.condition(), fixture, conf);
        findings.addAll(outcome.findings);
        Optional<CompiledVarkaProjection> kernel = kernel(form, columns, options, findings,
            where);
        if (kernel.isEmpty()) {
          continue;
        }
        List<Verdict> verdicts = verdicts(kernel.get(), options, fixture, outcome.batches);
        mayBatches += (int) verdicts.stream().filter(v -> v.may() != 0).count();
        boolean anyMust = verdicts.stream().anyMatch(v -> v.must() != 0);
        // The domain itself is what is held here: no batch inside it or under IS NULL may be one
        // the verdict condemns, and every batch outside it must be, so a domain that is too wide
        // or too narrow disagrees with the guards' own verdict.
        if (!partition.equals("outside") && verdicts.stream().anyMatch(v -> !v.answers())) {
          findings.add(where + ": the domain admits batches the verdict condemns: "
              + render(verdicts));
        }
        // Outside, a batch the all-null shortcut answers is the one exception: its guards never
        // run, and every output is null, as Spark's is.
        if (partition.equals("outside")
            && !verdicts.stream().allMatch(v -> v.must() != 0 || v.shortcut())) {
          findings.add(where + ": the domain excludes batches the verdict answers: "
              + render(verdicts));
        }
        // But a partition none of whose batches reached the guards left them unexercised: a
        // batch the all-null shortcut answers and one the input bound declines are both settled
        // before any guard runs. That is a finding when some row could have reached them in a
        // batch of its own - inside the input bounds and not answered by the shortcut - and the
        // fixture owes it one. A domain that is the input bound itself has no such row, and
        // nothing outside it can reach a guard.
        int reaching = rowsReachingGuards(kernel.get(), options, fixture);
        if (partition.equals("outside") && !verdicts.isEmpty() && reaching > 0
            && verdicts.stream().noneMatch(VarkaDomains::reachesGuards)) {
          long shortcuts = verdicts.stream().filter(Verdict::shortcut).count();
          findings.add(where + ": no batch outside the domain reached the guards ("
              + shortcuts + " answered by the all-null shortcut, " + (verdicts.size() - shortcuts)
              + " declined by the input bound), though " + reaching + " of its rows would reach "
              + "them in a batch of their own, so the guard was not exercised");
        }
        for (int b = 0; b < verdicts.size(); b++) {
          VarkaExpressionHarness.Batch batch = outcome.batches.get(b);
          Verdict v = verdicts.get(b);
          if (batch.status() == VarkaExpressionHarness.Batch.FELL_BACK) {
            findings.add(where + ", rows " + batch.start() + " to "
                + (batch.start() + batch.rows() - 1) + ": the evaluator ran no kernel");
          } else if (!v.admits(batch.status())) {
            findings.add(where + ", rows " + batch.start() + " to "
                + (batch.start() + batch.rows() - 1) + ": "
                + (batch.status() == VarkaExpressionHarness.Batch.ANSWERED ? "answered"
                    : "declined with " + VarkaFallbackAccounting.describeStatus(batch.status()))
                + " where the verdict is " + render(v));
          }
        }
        if (!anyMust && !outcome.served()) {
          findings.add(where + ": not served whole by a kernel (" + outcome.answered
              + " answered, " + outcome.declined + " declined, " + outcome.residual
              + " outputs residual)");
        }
        if (anyMust) {
          declined.add(where + " (" + verdicts.stream().filter(v -> v.must() != 0)
              .map(v -> VarkaFallbackAccounting.describeStatus(v.must()))
              .collect(Collectors.joining("; ")) + ")");
        } else {
          answered.add(where);
        }
      }
    }
    return new Result(findings, answered, declined, mayBatches);
  }

  private static String rids(List<InternalRow> rows, VarkaHarnessPlans.Fixture fixture) {
    int rid = fixture.ordinal("rid");
    var ids = new TreeSet<Integer>();
    rows.forEach(r -> ids.add(r.getInt(rid)));
    return ids.stream().map(String::valueOf).collect(Collectors.joining(", "));
  }

  /**
   * How many of {@code fixture}'s rows a batch of their own would take to the guards: the verdict
   * of each row alone, read by {@link #reachesGuards}. A row with a live input outside the input
   * bounds is declined before any guard runs, and so is answered one the all-null shortcut takes,
   * such as a row whose bounded inputs are all NULL; neither counts.
   */
  private static int rowsReachingGuards(CompiledVarkaProjection kernel,
      VarkaEmitOptions options, VarkaHarnessPlans.Fixture fixture) {
    var alone = new ArrayList<VarkaExpressionHarness.Batch>();
    for (int r = 0; r < fixture.rows().size(); r++) {
      alone.add(new VarkaExpressionHarness.Batch(r, 1, VarkaExpressionHarness.Batch.ANSWERED));
    }
    return (int) verdicts(kernel, options, fixture, alone).stream()
        .filter(VarkaDomains::reachesGuards).count();
  }

  /**
   * Whether a batch's verdict came from the guards: not the all-null shortcut's answer and not
   * the input bound's decline, which {@link #verdicts} gives before any guard runs.
   */
  private static boolean reachesGuards(Verdict v) {
    return !v.shortcut() && v.must() != VarkaKernelRunner.STATUS_INPUT_BOUND;
  }

  /** A verdict in the accounting's words: the bits a batch must decline with, and may. */
  private static String render(Verdict v) {
    if (v.answers()) {
      return v.shortcut() ? "answer (the all-null shortcut)" : "answer";
    }
    return (v.must() != 0 ? VarkaFallbackAccounting.describeStatus(v.must()) : "nothing")
        + (v.may() != 0 ? " (may " + VarkaFallbackAccounting.describeStatus(v.may()) + ")" : "");
  }

  private static String render(List<Verdict> verdicts) {
    return verdicts.stream().map(VarkaDomains::render).collect(Collectors.joining("; "));
  }

  /**
   * The one kernel {@code form} compiles to under {@code options}, as the harness's evaluator
   * compiles it, or empty with a finding where it compiles to none or to several: a verdict is
   * per kernel.
   */
  private static Optional<CompiledVarkaProjection> kernel(Form form, Seq<Attribute> columns,
      VarkaEmitOptions options, List<String> findings, String where) {
    CompiledVarkaProjection kernel;
    if (form.condition() != null) {
      Optional<CompiledVarkaPredicate> p =
          VarkaExpressionCompiler.compilePredicate(form.condition(), columns, options,
              VarkaAdmission.NO_HOST_REFUSAL);
      // A residual conjunct is the row FilterExec's above the Varka node, outside any verdict.
      if (p.isEmpty() || !p.get().specs().stream().allMatch(VarkaConjunctSpec::fused)) {
        findings.add(where + ": the condition does not compile to one kernel whole: "
            + p.map(Object::toString).orElse(form.condition().toString()));
        return Optional.empty();
      }
      kernel = p.get().fused();
    } else {
      Optional<PartialVarkaProjection> p =
          VarkaExpressionHarness.partialOf(form.list(), columns, options);
      if (p.isEmpty() || !p.get().more().isEmpty() || !p.get().declines().isEmpty()) {
        findings.add(where + ": the projection does not compile to one kernel: "
            + p.map(Object::toString).orElse(form.list().toString()));
        return Optional.empty();
      }
      kernel = p.get().fused();
    }
    if (kernel.derivedInputs().stream().anyMatch(d -> d.kind().computed)) {
      findings.add(where + ": a derived input is the row engine's own map of a column, which "
          + "this verdict does not model");
      return Optional.empty();
    }
    return Optional.of(kernel);
  }

  /**
   * The verdict on each of {@code batches}, the batches the harness handed the evaluator, for
   * {@code kernel}: the rows read as the kernel reads them - epoch days, month counts,
   * nanoseconds, a floating value's raw bits, a wide decimal's two words, the word of a
   * nanosecond timestamp that the input is - and the evaluator's
   * per-batch input bound applied first, as the runner applies it: a live lane outside it
   * declines the batch with
   * {@code STATUS_INPUT_BOUND} and the kernel's guards never run. Then the verdict itself, which
   * is the batch's: one the kernel's all-null shortcut answers is {@link Verdict#SHORTCUT}.
   */
  static List<Verdict> verdicts(CompiledVarkaProjection kernel,
      VarkaEmitOptions options, VarkaHarnessPlans.Fixture fixture,
      List<VarkaExpressionHarness.Batch> batches) {
    // The long harness at every 64-bit lane, DOUBLE's bits included.
    boolean isLong = kernel.lane(options).bits() == Long.SIZE;
    var guards = new VarkaGuardSpecs.Guards(kernel.outputs(), kernel.inputOrdinals().size(),
        kernel.numLiterals(), options, isLong).in(kernel.zones());
    long[] lits = isLong
        ? kernel.longLiterals().stream().mapToLong(Long::longValue).toArray()
        : kernel.literals().stream().mapToLong(Integer::longValue).toArray();
    // A kernel of both lanes (VARKA-28) reads the int table beside the long one.
    int[] intLits = isLong
        ? kernel.literals().stream().mapToInt(Integer::intValue).toArray() : new int[0];
    List<Integer> ordinals = kernel.inputOrdinals();
    List<Attribute> columns = CollectionConverters.asJava(fixture.columns());
    // A 128-bit decimal input's high word travels beside its low one; a kernel reading none
    // keeps the long-only path below, its own arrays doubled for nothing (VARKA-719).
    boolean wideDecimal = false;
    for (int o : ordinals) {
      if (columns.get(o).dataType() instanceof DecimalType d
          && d.precision() > Decimal.MAX_LONG_DIGITS()) {
        wideDecimal = true;
      }
    }
    var out = new ArrayList<Verdict>();
    for (VarkaExpressionHarness.Batch batch : batches) {
      var values = new long[batch.rows()][ordinals.size()];
      var highs = wideDecimal ? new long[batch.rows()][ordinals.size()] : null;
      var isNull = new boolean[batch.rows()][ordinals.size()];
      for (int r = 0; r < batch.rows(); r++) {
        InternalRow row = fixture.rows().get(batch.start() + r);
        for (int k = 0; k < ordinals.size(); k++) {
          int o = ordinals.get(k);
          isNull[r][k] = row.isNullAt(o);
          if (!isNull[r][k]) {
            DataType type = columns.get(o).dataType();
            Lane v = VarkaTypes.isNanos(type)
                ? nanosWord(row, o, type, kernel.derivedAt(k).orElseThrow())
                : laneValue(row, o, type);
            values[r][k] = v.lo();
            if (wideDecimal) {
              highs[r][k] = v.hi();
            }
          }
        }
      }
      boolean outside = false;
      for (VarkaInputBound b : kernel.inputBounds()) {
        DataType boundType = columns.get(ordinals.get(b.inputIndex())).dataType();
        if (boundType instanceof DecimalType d && d.precision() > Decimal.MAX_LONG_DIGITS()) {
          // A bound is one long lane's range, which a 128-bit decimal's value is not, and no
          // compiler arm records one for such a column. Refuse rather than read the low word
          // alone, which would admit a value the runner declines (VARKA-719).
          throw new IllegalArgumentException("no long-lane bound on a " + boundType + " input");
        }
        for (int r = 0; r < batch.rows(); r++) {
          long v = values[r][b.inputIndex()];
          outside |= !isNull[r][b.inputIndex()] && (v < b.lo() || v > b.hi());
        }
      }
      out.add(outside ? new Verdict(VarkaKernelRunner.STATUS_INPUT_BOUND, 0)
          : VarkaGuardSpecs.verdict(guards, lits, intLits, values, highs, isNull, List.of()));
    }
    return out;
  }

  /**
   * A column's value as its lane holds it: the one long, and, for a 128-bit decimal, the second
   * word beside it. {@code hi} is 0 for every other type.
   */
  record Lane(long lo, long hi) {
    static Lane of(long lo) {
      return new Lane(lo, 0L);
    }
  }

  /** The word of column {@code o}, a nanosecond timestamp, that {@code input} reads. */
  private static Lane nanosWord(InternalRow row, int o, DataType t, VarkaDerivedInput input) {
    var v = (TimestampNanosVal) row.get(o, t);
    return Lane.of(input.kind() == VarkaDerivedKind.NANOS_MICROS
        ? v.epochMicros : v.nanosWithinMicro);
  }

  /**
   * Column {@code o}'s value as its lane holds it. A narrow type is an int in a narrower lane
   * (VARKA-329): the kernel's check reads the sign-extended value, so the verdict does too.
   * A decimal of 18 digits or fewer is its unscaled long on the long lane (VARKA-347); a wider
   * one is a 128-bit pair whose high word no long holds (VARKA-719).
   */
  static Lane laneValue(InternalRow row, int o, DataType t) {
    if (t instanceof DateType || t instanceof IntegerType || t instanceof YearMonthIntervalType) {
      return Lane.of(row.getInt(o));
    } else if (t instanceof ByteType) {
      return Lane.of(row.getByte(o));
    } else if (t instanceof ShortType) {
      return Lane.of(row.getShort(o));
    } else if (t instanceof LongType || t instanceof TimestampType || t instanceof TimestampNTZType
        || t instanceof TimeType || t instanceof DayTimeIntervalType) {
      return Lane.of(row.getLong(o));
    } else if (t instanceof DoubleType) {
      // A floating value is its raw bits on its lane (VARKA-341).
      return Lane.of(Double.doubleToRawLongBits(row.getDouble(o)));
    } else if (t instanceof FloatType) {
      return Lane.of(Float.floatToRawIntBits(row.getFloat(o)));
    } else if (t instanceof DecimalType d) {
      Decimal unscaled = row.getDecimal(o, d.precision(), d.scale());
      if (d.precision() <= Decimal.MAX_LONG_DIGITS()) {
        return Lane.of(unscaled.toUnscaledLong());
      }
      DecimalWords words = DecimalWords.of(unscaled.toJavaBigDecimal().unscaledValue());
      return new Lane(words.lo(), words.hi());
    }
    throw new IllegalArgumentException("no lane reads a " + t + " input");
  }
}
