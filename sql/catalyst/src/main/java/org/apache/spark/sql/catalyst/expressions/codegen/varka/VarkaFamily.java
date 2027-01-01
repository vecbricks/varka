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

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The expression families of the compiler that a session can switch off one at a time
 * (VARKA-318): the families of the chain {@code VarkaNodeCompiler} dispatches every node
 * through, less the date leaves, which read columns and fuse nothing of their own, and the
 * predicate family, whose nodes {@code VarkaConditionCompiler.compileCond} lowers outside the
 * chain. A family that is off declines every node it would claim, with {@link #offReason()} as
 * the reason, so the entry around that node runs on Spark's row engine and the rest of the
 * projection still fuses.
 *
 * <p>The switch is {@link #switchKey()}, a session configuration declared in {@code SQLConf}, and
 * every message about a family names it, as StarRocks's "set jit_level = 0 to disable jit and
 * retry" names its own: the decline reason, the planning error a failure inside the family raises
 * ({@link #retry()}), and the {@code families:} line of the context record a kernel failure's
 * warning carries ({@link VarkaErrorContext}).
 *
 * <p>The switch covers the nodes the family <em>claims</em>, wherever they sit, so each node of a
 * query is under exactly one switch: a node of the family that another family's lowering builds
 * or reaches directly - the calendar's negated interval in {@code d - ym}, its years-to-months
 * cast, a comparison in the condition of an {@code IF} or a {@code CASE WHEN} branch - asks its
 * own family's switch. Helper code two families share and that builds no node of its own - the
 * overflow decision of the int and interval arithmetic, the pick fold {@code greatest} and
 * {@code least} borrow from the condition family, the validity test {@code coalesce} folds onto -
 * runs under the switch of the node it serves. A column or literal read, and a cast of one that
 * lowers to the bare read, is no family's, but for a nanosecond timestamp's, which the nanoseconds
 * family reads out of two vectors: its switch covers every read of one, a null test's among them.
 */
public enum VarkaFamily {
  /** {@code VarkaChronoCompiler}. */
  CALENDAR("calendar", "calendar", "day arithmetic (date_add, date_sub, datediff, unix_date,"
      + " date_from_unix_date), the calendar fields (year to weekofyear), make_date, last_day,"
      + " next_day, trunc, add_months and a date plus a year-month interval, and the same fields"
      + " and month shifts of a TIMESTAMP_NTZ through its date, its sum with a year-month interval"
      + " and timestampadd of months, quarters or years, and time_bucket of a TIMESTAMP_NTZ by"
      + " months"),
  /** {@code VarkaIntervalCompiler}. */
  INTERVAL("interval", "interval", "year-month and day-time interval arithmetic, negation and"
      + " abs, make_ym_interval, make_dt_interval, the year and month extractions,"
      + " extract(DAY) of a day-time interval, the multiply by an int and the casts between"
      + " year-month intervals and ints"),
  /** {@code VarkaTimeCompiler}. */
  TIME("time", "time", "the TIME functions (hour, minute, second, time_trunc, time_diff, the"
      + " conversions to and from micros and millis, a time plus a day-time interval), the"
      + " casts to TIME and to a day-time interval, the casts of a TIME to an integral type, hour,"
      + " minute, second and extract(SECOND) of a TIMESTAMP_NTZ,"
      + " make_timestamp_ntz of a date and a time or of six fields and the cast of a TIME to"
      + " TIMESTAMP_NTZ,"
      + " TIMESTAMP_NTZ minus TIMESTAMP_NTZ, a TIMESTAMP_NTZ plus or minus a day-time interval,"
      + " timestampadd of a TIMESTAMP_NTZ by a unit from a microsecond to a week,"
      + " time_bucket of a TIMESTAMP_NTZ by a day-time width, timestamp_seconds,"
      + " timestamp_millis, timestamp_micros, unix_seconds, unix_millis and unix_micros, and the"
      + " casts between a TIMESTAMP and an integral type"),
  /** {@code VarkaConditionCompiler.compileCond}, reached outside the chain. */
  PREDICATE("predicate", "predicate", "the comparisons, IN over dates and year-month intervals,"
      + " IS NULL and IS NOT NULL, AND, OR and NOT, wherever they sit: a filter's predicates, so"
      + " that no filter fuses, and the conditions of IF and CASE WHEN"),
  /** {@code VarkaConditionCompiler.arm}. */
  CONDITION("condition", "condition", "the conditionals IF, CASE WHEN and coalesce (the"
      + " comparisons in their conditions are the predicate family's)"),
  /** The int arithmetic arm of {@code VarkaNodeCompiler}, the int-bigint casts among it. */
  INT_ARITHMETIC("int arithmetic", "intArithmetic", "+, -, * and unary minus over int,"
      + " bigint, tinyint and smallint operands and abs over bigint and the narrow two, checked"
      + " under ANSI,"
      + " %, try_mod, pmod and div over int, bigint, tinyint and smallint operands, a zero"
      + " divisor null or raised by the row engine,"
      + " greatest and least, the casts between int and bigint, and a tinyint or smallint"
      + " widened to int"),
  /** {@code VarkaFloatingCompiler}. */
  FLOATING_ARITHMETIC("floating arithmetic", "floatingArithmetic", "+, -, *, unary minus and abs"
      + " over double and float operands, and /, try_divide, sqrt, signum, degrees and radians"
      + " over double ones, signum over year-month and day-time intervals too, a zero divisor"
      + " null under LEGACY and TRY and raised by the row engine under ANSI, and the"
      + " canonicalisation of a double or float key (NormalizeNaNAndZero: -0.0 to 0.0, every NaN"
      + " to the canonical NaN)"),
  /** {@code VarkaFloatingCastCompiler}. */
  FLOATING_CAST("floating casts", "floatingCast", "the casts to float from tinyint, smallint,"
      + " int, bigint and boolean, to double from tinyint, smallint, int, bigint and boolean, and"
      + " between float and double, and from float and double to tinyint, smallint, int and"
      + " bigint (ANSI declines a batch holding a value past the type, TRY nulls it, LEGACY wraps"
      + " or saturates); a cast between bigint and float or double at the default emit level is"
      + " left to the row engine: a session naming a level fuses the bigint ones (level 3 in one"
      + " instruction, below it by exact AVX2 forms), as does one asking for the host's on a CPU"
      + " whose features are read: aarch64, or x86 with AVX512DQ or a long species of 256 bits"
      + " or more; and the casts between a TIMESTAMP and float or double, which hold such a cast"),
  /** {@code VarkaIntegralCastCompiler}, its condition arm reached from {@code compileCond}. */
  INTEGRAL_CAST("integral cast", "integralCast", "the casts among tinyint, smallint, int,"
      + " bigint and boolean that the int arithmetic family does not hold: the narrowings to"
      + " tinyint and smallint (wrapping, or checked under ANSI), a tinyint or smallint widened"
      + " to smallint or bigint, a number cast to boolean and a boolean cast to a number, and the"
      + " casts between a TIMESTAMP and boolean"),
  /** {@code VarkaDecimalCastCompiler}, its condition arm reached from {@code compileCond}. */
  DECIMAL_CAST("decimal cast", "decimalCast", "the casts of a decimal of precision 18 or less to"
      + " tinyint, smallint, int, bigint, boolean, double (to precision 15, or at scale 0) and"
      + " float (to precision 7, or at scale 0), and into such a decimal from another, from an"
      + " integral type and from boolean, rounding half up where the scale drops (checked under"
      + " ANSI, null on overflow under LEGACY and TRY), between a decimal and an interval, checked"
      + " under LEGACY as under ANSI, and between a decimal and a TIMESTAMP;"
      + " the widening rescale between two decimals"
      + " that type coercion puts under a comparison is not the family's, its cast of an integral"
      + " operand into a decimal is, and so are the cut, the floor and the ceiling it puts over an"
      + " operand where the common type drops fraction digits"),
  /** {@code VarkaRoundingCompiler}. */
  ROUNDING("rounding", "rounding", "rint over a double; floor, ceil and ceiling over double,"
      + " bigint and int operands; factorial over an int; and round, bround and truncate over"
      + " tinyint, smallint and int at a constant scale, and over bigint at every constant"
      + " scale"),
  /** {@code VarkaMathCompiler}. */
  MATH("math", "math", "the math functions over double operands (sin, cos, tan, asin, acos,"
      + " atan, atan2, sec, csc, cot, sinh, cosh, tanh, asinh, acosh, atanh, exp, expm1, ln,"
      + " log, log10, log1p, log2, pow, hypot and cbrt), each bit for bit Spark's unless"
      + " spark.sql.codegen.varka.math.ulpContract.enabled is true; hypot"
      + " fuses only as its fdlibm port, behind its emit flag, on by default, and otherwise"
      + " declines naming why"),
  /** {@code VarkaZoneCompiler}. */
  ZONE("zone", "zone", "hour, minute and second of a TIMESTAMP and the cast of a TIMESTAMP to DATE,"
      + " which the calendar fields of a TIMESTAMP read, and to TIMESTAMP_NTZ and TIME, each in the"
      + " session time zone, and the cast of a TIMESTAMP_NTZ or of a DATE to TIMESTAMP, and a"
      + " TIMESTAMP plus or minus an interval, and the difference of two TIMESTAMPs, and"
      + " timestampadd of a TIMESTAMP and timestampdiff of two, under every zone, and"
      + " months_between of two, under every zone where vectors have 256 bits or more and else with"
      + " no rounding under UTC; and"
      + " from_utc_timestamp and to_utc_timestamp of a TIMESTAMP, each in the literal zone it is"
      + " given, and convert_timezone of either timestamp between two literal zones, and date_trunc"
      + " of a TIMESTAMP to a literal unit, and make_timestamp and its forms of a date and a time"
      + " or of six fields, and the cast of a TIME to TIMESTAMP, and extract(SECOND) of a"
      + " TIMESTAMP, and time_bucket of a TIMESTAMP by a day-time width under a day or of whole"
      + " days, or by a year-month width"),
  /** {@code VarkaNanosCompiler}. */
  NANOS("nanoseconds", "nanos", "every kernel that reads a TIMESTAMP_NTZ or TIMESTAMP_LTZ column"
      + " of precision 7 to 9: its IS NULL and IS NOT NULL, its comparisons, IN and BETWEEN, its"
      + " extract(SECOND), its casts to the microsecond timestamps, to TIME and to DATE, one of"
      + " which the clock and calendar fields read, unix_seconds, unix_millis, unix_micros and"
      + " unix_nanos of it, hash and xxhash64 of it,"
      + " and what makes one: the casts from a timestamp, a DATE and a"
      + " TIME, timestamp_nanos of an integral count, its sum with an interval, timestampadd,"
      + " date_trunc, time_bucket from an origin on a microsecond, from_utc_timestamp,"
      + " to_utc_timestamp and convert_timezone, coalesce, ifnull and nvl of such columns, and if,"
      + " CASE, nullif, nvl2, greatest and least of such values; the predicate family holds the"
      + " null tests and the comparisons too, the condition family the choices, the int arithmetic"
      + " family greatest and least, the hash family the hashes, the zone family what reads a"
      + " time zone, and the family of the microsecond type's own form what is computed from the"
      + " first word"),
  /** {@code VarkaHashCompiler}. */
  HASH("hash", "hash", "hash and xxhash64 over boolean, tinyint, smallint, int, bigint, float,"
      + " double, date, timestamp and timestamp_ntz of any precision, time, the interval types and"
      + " a decimal of precision 18 or less, Spark's seed folded through the children and a null"
      + " child skipped; a float or double child is canonicalised by the floating arithmetic"
      + " family, a boolean child cast to int by the integral cast family and a timestamp of"
      + " precision 7 to 9 read by the nanoseconds family, whose switches it asks too");

  /** The prefix every family's switch shares. */
  public static final String SWITCH_PREFIX = "spark.sql.codegen.varka.family.";

  private final String label;
  private final String key;
  private final String covers;

  VarkaFamily(String label, String key, String covers) {
    this.label = label;
    this.key = key;
    this.covers = covers;
  }

  /**
   * What the family covers, in the words its switch's documentation uses: the one copy, which the
   * {@code SQLConf} entry's doc and {@code docs/sql-varka.md}'s generated switch table render.
   */
  public String covers() {
    return covers;
  }

  /** The family's name in prose and in the compiler's chain, e.g. {@code int arithmetic}. */
  public String label() {
    return label;
  }

  /**
   * The family's name inside its switch, {@code spark.sql.codegen.varka.family.<key>.enabled},
   * e.g. {@code intArithmetic}: what the coverage table's switch column prints.
   */
  public String key() {
    return key;
  }

  /** The configuration that switches the family off when false. */
  public String switchKey() {
    return SWITCH_PREFIX + key + ".enabled";
  }

  /** The reason every node of the family declines with while its switch is off. */
  public String offReason() {
    return "Varka's " + label + " family is switched off (" + switchKey() + "=false)";
  }

  /** What a failure inside the family asks of the user who wants the query to run meanwhile. */
  public String retry() {
    return "To plan the query with Varka's " + label + " family on Spark's row engine, set "
        + switchKey() + " to false and retry.";
  }

  /**
   * {@code families} as the context record's {@code families:} line renders them: each family's
   * label and its switch, in declaration order, comma-separated; empty for none.
   */
  public static String render(Collection<VarkaFamily> families) {
    return List.of(values()).stream()
        .filter(families::contains)
        .map(f -> f.label + " (" + f.switchKey() + ")")
        .collect(Collectors.joining(", "));
  }
}
