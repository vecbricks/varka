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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.SparkThrowable;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.BooleanType;
import org.apache.spark.sql.types.ByteType;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DateType;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.DoubleType;
import org.apache.spark.sql.types.FloatType;
import org.apache.spark.sql.types.IntegerType;
import org.apache.spark.sql.types.LongType;
import org.apache.spark.sql.types.ShortType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.sql.types.TimestampNTZType;
import org.apache.spark.sql.types.TimestampType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The ANSI form of the coverage table's rows (VARKA-138, VARKA-317), below the session
 * (VARKA-509). The extremes fixture holds the types' bounds, so under ANSI the rows that can
 * overflow or leave a range raise; each row runs where Spark evaluates it and where Spark skips
 * it - the untaken arm of a CASE, a later COALESCE argument, the right side of a false AND, of a
 * true OR - and the harness holds the kernel to Spark's per row: a batch it answers holds no row
 * Spark raises on, and a batch it declines is the row path's, which raises Spark's own error.
 *
 * <p>At the defaults a skipped position must also be served whole by a kernel, or the check
 * compared Spark with itself; {@link #DECLINED} lists where it is not, with the reason, and a
 * listed position that is served fails as stale. What a configuration of the option matrix
 * fuses is the matrix's own business, so the reach check runs at the defaults only.
 */
public final class VarkaAnsiForm {

  private VarkaAnsiForm() {}

  /** The positions; every one but the first is one Spark skips on both rows. */
  public static final String ALONE = "alone";
  public static final String CASE_ARM = "the untaken arm of a CASE";
  public static final String COALESCE_TAIL = "a later COALESCE argument";
  public static final String FALSE_AND = "the right side of a false AND";
  public static final String TRUE_OR = "the right side of a true OR";

  /**
   * The extremes fixture's {@code rid} at the lane of {@code t}: {@code lrid} for the long lane,
   * {@code xrid} and {@code frid} for the floating ones, {@code rid} for every other, so a guard
   * and the expression it guards share a kernel.
   */
  static String guardOf(DataType t) {
    if (VarkaTypes.isNanos(t)) {
      return "lrid";
    }
    Optional<LaneType> lane = VarkaTypes.read(t)
        .map(r -> r instanceof VarkaTypes.Read.Lanes l ? l.lane() : null);
    if (lane.isEmpty()) {
      return "rid";
    }
    return switch (lane.get()) {
      case LONG -> "lrid";
      case DOUBLE -> "xrid";
      case FLOAT -> "frid";
      default -> "rid";
    };
  }

  /**
   * The guard of an expression whose lane is its columns', a condition's: the first column off
   * the int lane picks it.
   */
  private static String guardOfColumns(Expression value) {
    for (Attribute a : CollectionConverters.asJava(value.references().toSeq())) {
      String g = guardOf(a.dataType());
      if (!g.equals("rid")) {
        return g;
      }
    }
    return "rid";
  }

  /**
   * A value of the extremes fixture of {@code t}'s type that never raises, to stand beside an
   * expression of that type in a CASE ({@code caseArm}) or ahead of it in a COALESCE: a column,
   * non-null on both rows. Varka compiles a bare int column as no value, so the int CASE's other
   * arm is {@code year(d2)}; the int COALESCE keeps the bare column, and the declined list says
   * why it is not fused. A narrow CASE arm is the int guard and a narrow branch, which the
   * compiler widens to the int lane and stores narrow (VARKA-329). A decimal's is a typed null,
   * for want of a column of every decimal type: the optimizer drops it from a COALESCE, so that
   * position runs the expression as Spark does alone, and folds a comparison with it, so the
   * false AND compares with {@link #comparand} instead. A nanosecond timestamp's in a CASE is
   * the column of its own precision, so that no cast stands over the expression. The choice is one
   * level over each of its words there, as in the COALESCE.
   */
  static Optional<String> standIn(DataType t, boolean caseArm) {
    if (t instanceof DateType) {
      return Optional.of("d2");
    } else if (t instanceof IntegerType) {
      return Optional.of(caseArm ? "year(d2)" : "i");
    } else if (t instanceof ByteType) {
      return Optional.of("y2");
    } else if (t instanceof ShortType) {
      return Optional.of("s2");
    } else if (t instanceof LongType) {
      return Optional.of("l2");
    } else if (t instanceof TimestampNTZType) {
      return Optional.of("ntz2");
    } else if (t instanceof TimestampType) {
      return Optional.of("ts2");
    } else if (VarkaTypes.isNanos(t)) {
      int digits = t instanceof TimestampNTZNanosType ntz
          ? ntz.precision() : ((TimestampLTZNanosType) t).precision();
      String column = (t instanceof TimestampNTZNanosType ? "n" : "z")
          + (caseArm && digits < 9 ? digits : "9b");
      return Optional.of(column);
    } else if (t instanceof DoubleType) {
      return Optional.of("x2");
    } else if (t instanceof FloatType) {
      return Optional.of("f2");
    } else if (t instanceof TimeType time) {
      return Optional.of(time.precision() > TimeType.MICROS_PRECISION() ? "t9" : "t2");
    } else if (t instanceof DayTimeIntervalType) {
      return Optional.of("dt2");
    } else if (t instanceof BooleanType) {
      // A boolean output (VARKA-27): the fixture's second boolean column.
      return Optional.of("b2");
    } else if (t instanceof YearMonthIntervalType ym) {
      if (ym.startField() == ym.endField()) {
        return Optional.of(ym.startField() == YearMonthIntervalType.YEAR() ? "ymy" : "ymm");
      }
      return Optional.of("ym");
    } else if (t instanceof DecimalType) {
      // The fixture has no column of every decimal type; a typed null stands in (VARKA-157).
      return Optional.of("CAST(NULL AS " + t.sql() + ")");
    }
    return Optional.empty();
  }

  /**
   * What an expression of type {@code t} is compared with on the right side of a false AND: its
   * {@link #standIn}, but a typed zero for a decimal. A comparison with the typed null is null,
   * so the optimizer folds the filter to an empty relation and no kernel would see it.
   */
  static Optional<String> comparand(DataType t) {
    if (t instanceof DecimalType) {
      return Optional.of("CAST(0 AS " + t.sql() + ")");
    }
    return standIn(t, false);
  }

  /**
   * The condition that compares {@code e}, of type {@code t}, with its {@link #comparand}. A
   * nanosecond timestamp is compared by its microseconds, as its microsecond twin is: a tree with
   * the {@code SMALLINT} word too may be half as deep, and the compiler declines some of them.
   */
  static Optional<String> comparison(String e, DataType t) {
    if (VarkaTypes.isNanos(t)) {
      return Optional.of(t instanceof TimestampNTZNanosType
          ? "CAST((" + e + ") AS TIMESTAMP_NTZ) = ntz2" : "CAST((" + e + ") AS TIMESTAMP) = ts2");
    }
    return comparand(t).map(c -> "(" + e + ") = " + c);
  }

  /**
   * A position's query over {@code t}, and for a projection {@code SELECT <x> AS v FROM t} its
   * {@code x}, which {@link #check} plans beside the row's other projections.
   */
  record Written(String sql, Optional<String> projected) {
    static Written projection(String x) {
      return new Written("SELECT " + x + " AS v FROM t", Optional.of(x));
    }

    static Written filter(String where) {
      return new Written("SELECT rid FROM t WHERE " + where, Optional.empty());
    }
  }

  /** Each row of the coverage table as the value {@link #queries} plans for its type. */
  static List<String> values() {
    return Values.ALL;
  }

  /** Read from the table on first use, so the suite is set up before the form reads it. */
  private static final class Values {
    static final List<String> ALL = VarkaCoverageHarnessSuite.rows().stream()
        .map(r -> "(" + r.executable() + ")").toList();
  }

  /**
   * A row's positions and their queries over {@code t}, empty where a position cannot be written
   * for the row. A projection {@code e} runs alone, in the untaken arm of
   * {@code CASE WHEN rid < 0}, after a column in a COALESCE, and compared with its
   * {@link #comparand} behind {@code rid < 0}; a predicate {@code p} behind {@code rid < 0 AND}
   * and {@code rid >= 0 OR}.
   * {@code rid} is 0 and 1, so each guard decides every row and Spark never evaluates the guarded
   * side. Where the guard and the guarded side form one Varka expression, the guard is at the
   * expression's lane.
   */
  static Map<String, Optional<Written>> queries(VarkaCoverageHarnessSuite.Row row,
      VarkaHarnessPlans.Fixture fixture) {
    String e = row.executable();
    var out = new LinkedHashMap<String, Optional<Written>>();
    // Only the type and the columns are read, so the plan is remembered across the tests, with
    // every row's planned together on the first ask.
    Expression value = (Expression) CollectionConverters.asJava(
        VarkaHarnessPlans.remembered("(" + e + ")", values(), fixture.columns())).get(0);
    if (row.form().equals("predicate")) {
      String guard = guardOfColumns(value);
      out.put(FALSE_AND, Optional.of(Written.filter(guard + " < 0 AND (" + e + ")")));
      out.put(TRUE_OR, Optional.of(Written.filter(guard + " >= 0 OR (" + e + ")")));
    } else {
      DataType t = value.dataType();
      // A boolean output has no lane of its own: its condition takes its operands' (VARKA-27).
      String guard = t instanceof BooleanType ? guardOfColumns(value) : guardOf(t);
      out.put(ALONE, Optional.of(Written.projection(e)));
      out.put(CASE_ARM, standIn(t, true).map(c ->
          Written.projection("CASE WHEN " + guard + " < 0 THEN " + e + " ELSE " + c + " END")));
      out.put(COALESCE_TAIL, standIn(t, false).map(c ->
          Written.projection("coalesce(" + c + ", " + e + ")")));
      // e = <comparand>, not e IS NOT NULL: Varka fuses no IS NOT NULL over a computed value.
      out.put(FALSE_AND, comparison(e, t).map(c ->
          Written.filter(guard + " < 0 AND " + c)));
    }
    return out;
  }

  /**
   * {@code queries}' plans under the thread's conf, by position: the projections planned
   * together in one run of the optimizer ({@link VarkaHarnessPlans#projections}), each filter
   * alone, and none for a position that cannot be written.
   */
  static Map<String, VarkaHarnessPlans.Query> plans(Map<String, Optional<Written>> queries,
      VarkaHarnessPlans.Fixture fixture) {
    var positions = new ArrayList<String>();
    var texts = new ArrayList<String>();
    for (Map.Entry<String, Optional<Written>> q : queries.entrySet()) {
      Optional<String> x = q.getValue().flatMap(Written::projected);
      if (x.isPresent()) {
        positions.add(q.getKey());
        texts.add(x.get());
      }
    }
    var lists = VarkaHarnessPlans.projections(texts, fixture.columns());
    var out = new LinkedHashMap<String, VarkaHarnessPlans.Query>();
    for (Map.Entry<String, Optional<Written>> q : queries.entrySet()) {
      int at = positions.indexOf(q.getKey());
      if (at >= 0) {
        out.put(q.getKey(), new VarkaHarnessPlans.Query.Projection(lists.get(at)));
      } else if (q.getValue().isPresent()) {
        out.put(q.getKey(), VarkaHarnessPlans.query(q.getValue().get().sql(), fixture.columns()));
      }
    }
    return out;
  }

  /**
   * The positions where Varka does not serve a row's expression, with the reason, keyed by the
   * row's {@code sql} and the position, as {@code sql + "\t" + position}.
   */
  public static final Map<String, String> DECLINED = declined();

  private static Map<String, String> declined() {
    var out = new HashMap<String, String>();
    // CAST(i AS INTERVAL DAY) throws past INTERVAL_DAY_LIMIT_DAYS, so the compiler bounds i and
    // the evaluator checks the bound before the kernel runs; the bound belongs to the column,
    // not to the arm reading it, and Int.MaxValue declines the batch wherever the expression sits.
    String columnBound = "the offset column's bound is checked per batch whichever arm reads "
        + "it, and Int.MaxValue is past it, so the batch declines (m10/SCOPE.md item 96)";
    for (String position : List.of(CASE_ARM, COALESCE_TAIL, FALSE_AND)) {
      out.put("d + CAST(i AS INTERVAL DAY)\t" + position, columnBound);
    }
    // A check that condemns the batch is qualified by a CASE arm's condition (guardUnderArm) but
    // not by the left side of an AND: the kernel computes the right side on every lane, and the
    // extremes row's lane condemns the batch although rid < 0 already rejected it.
    String unqualified = "a check on the right side of an AND condemns the batch from a lane "
        + "the left side rejected (m10/SCOPE.md item 96)";
    for (String sql : List.of("make_date(2021, i, 1)", "make_timestamp_ntz(2021, i, i, i, i, i)",
        "make_timestamp(2021, i, i, i, i, i)", "make_timestamp_ltz(2021, i, i, i, i, i)",
        "date_add(d, i)", "add_months(d, i)",
        "d + ym", "d - ym", "ym - ymm", "abs(ym - ymm)", "ym + ym", "make_ym_interval(i, i)",
        "make_dt_interval(i, i, i)", "i + 1", "year(d) + i",
        "i * 3", "i * i", "datediff(d2, d) * i", "CAST(i * i AS BIGINT) + l",
        "if(i < 0, i, i + 1)", "y1 + y2",
        "y1 - y2", "y1 * y2", "-y1", "abs(y1)", "s1 + s2", "s1 - s2", "s1 * s2", "-s1",
        "abs(s1)", "x / x2", "x % x2", "mod(x, x2)", "pmod(x, x2)", "f / f2", "ntz + dt",
        "CAST(s1 AS TINYINT)", "CAST(i AS TINYINT)",
        "CAST(i AS SMALLINT)", "CAST(l AS TINYINT)", "CAST(l AS SMALLINT)",
        "CAST(i + 1 AS TINYINT)", "CAST(CAST(l AS INT) AS FLOAT)", "CAST(i AS INTERVAL YEAR)",
        "CAST(dt AS BIGINT)", "CAST(l AS DOUBLE)", "timestampadd(MICROSECOND, l, ntz)",
        "timestampadd(HOUR, l, ntz)", "timestampadd(HOUR, l, ts)",
        "timestampadd(NANOSECOND, l, n9)", "timestampadd(NANOSECOND, l, z9)",
        "timestamp_seconds(l)", "timestamp_millis(l)",
        "timestampadd(DAY, i, ntz)", "timestampadd(DAY, l, ntz)", "timestampadd(WEEK, i, ntz)",
        "timestampadd(WEEK, l, ntz)", "ntz + ym", "ntz - ym", "timestampadd(MONTH, i, ntz)",
        "timestampadd(MONTH, l, ntz)", "timestampadd(QUARTER, i, ntz)",
        "timestampadd(QUARTER, l, ntz)", "timestampadd(YEAR, i, ntz)",
        "timestampadd(YEAR, l, ntz)", "add_months(ntz, i)", "add_months(ltzy, i)",
        "round(i, -1)", "bround(i, -1)",
        "round(y1, -1)", "bround(y1, -1)", "round(s1, -1)", "bround(s1, -2)", "l + 1",
        "l div 7", "l % 7", "pmod(l, -7)", "try_mod(l, 7)",
        "l - l2", "dt - dt2", "dt + INTERVAL '1' DAY", "dt * 3", "-2 * dt", "ym * 3",
        "dt * 1.5", "dt / 1.5", "bit_get(i, i)", "bit_get(s1, i)", "bit_get(l, i)",
        "CAST(d18 AS BIGINT)", "dt / 7", "dt / 0.5", "dt div INTERVAL '1' MINUTE",
        "d38 * d38b", "d20 * l", "d18 * d38", "d38s10 * d38s10b",
        "CAST(d18 AS INT)", "CAST(d9 AS SMALLINT)", "CAST(d9s4 AS TINYINT)",
        "try_cast(d18 AS INT)", "CAST(CAST(d18 AS DECIMAL(12, 2)) AS BIGINT)",
        "CAST(CAST(d9 AS DECIMAL(9, 4)) AS BIGINT)", "CAST(CAST(l AS DECIMAL(18, 2)) AS BIGINT)",
        "CAST(i AS INTERVAL DAY)", "CAST(l AS INTERVAL MONTH)", "CAST(l AS INTERVAL YEAR)",
        "CAST(l AS INTERVAL SECOND)", "CAST(ymy AS SMALLINT)", "CAST(ym AS TINYINT)",
        "CAST(ym AS DECIMAL(10, 2))",
        "CAST(CAST(dt AS DECIMAL(18, 6)) AS BIGINT)", "CAST(d18 AS INTERVAL SECOND)",
        "CAST(dt AS INT)", "CAST(dt AS SMALLINT)", "try_cast(dt AS TINYINT)",
        "CAST(t AS SMALLINT)", "CAST(t AS TINYINT)",
        "date_add(d, CAST(l AS INT))", "date_sub(d, CAST(l AS INT))",
        "time_from_millis(l)", "time_from_micros(l)", "time_from_millis(i)",
        "time_from_millis(s1)", "time_from_micros(y1)", "time_from_millis(y1)",
        "time_from_micros(s1)",
        "CAST(CAST(d9 AS DECIMAL(7, 2)) AS FLOAT)",
        "time_bucket(INTERVAL '7' HOUR, ntz)", "time_bucket(INTERVAL '1' MONTH, ntz)",
        "CAST(ts AS INT)", "CAST(ts AS SMALLINT)", "CAST(ts AS DOUBLE)", "CAST(ts AS FLOAT)")) {
      out.put(sql + "\t" + FALSE_AND, unqualified);
    }
    // A byte computed on the long lane (the hour and the minute of a day-time interval) beside a
    // byte column: the choice's lanes differ, which has no lowering, as `coalesce(y2, CAST(l AS
    // TINYINT))` declines the same way; a CASE arm of the minute's depth also passes the budget.
    String narrowUnderLong = "a narrow value under a bigint kernel has no lowering, or the tree "
        + "passes the emitter's fused budget, so the batch is not served";
    out.put("extract(HOUR FROM dt)\t" + COALESCE_TAIL, narrowUnderLong);
    for (String position : List.of(CASE_ARM, COALESCE_TAIL)) {
      out.put("extract(MINUTE FROM dt)\t" + position, narrowUnderLong);
    }
    // A BIGINT rounding at a negative scale carries the long lane's pre-shift guard,
    // |x| < 2^(52 + k) below k = 12, or at -19 ANSI's window, which on the right side of an AND
    // is unqualified: the extremes row's Long.MinValue or Long.MaxValue is past it, so the batch
    // declines (VARKA-344 2.5). At -12 the whole long range is inside the pre-shift and ANSI's
    // window, so that row is served and is not listed.
    String preShift = "the long lane's pre-shift guard (or, at -19, ANSI's window) is a check on "
        + "the right side of the AND, and the extremes row's Long.MinValue or Long.MaxValue lane "
        + "is past it, so the batch declines (VARKA-344 2.5)";
    for (String sql : List.of("round(l, -1)", "bround(l, -1)", "truncate(l, -2)",
        "bround(l, -19)")) {
      out.put(sql + "\t" + FALSE_AND, preShift);
    }
    // A floating-to-integral cast's own ANSI guard - the conversion's GuardedRange of
    // VarkaTypes.castBounds in FAIL mode - declines the batch with VALUE_RANGE from the
    // fixture's NaN lane, which the left side of the AND already rejected: the unqualified
    // check above, with the guard the code emits (VARKA-343.md 2.4, m10/SCOPE.md item 96).
    // A BIGINT target is admitted at every emit level on this branch, as every target is; its
    // AVX2 form and the unknown level's conversion refusal come with 343b2b.
    String castBound = "the conversion's guard of VarkaTypes.castBounds declines the batch with "
        + "VALUE_RANGE from a lane the left side of the AND rejected (VARKA-343.md 2.4, "
        + "m10/SCOPE.md item 96)";
    for (String sql : List.of("CAST(x AS INT)", "CAST(f AS INT)", "CAST(x AS BIGINT)",
        "CAST(f AS BIGINT)", "CAST(x AS TIMESTAMP)", "CAST(f AS TIMESTAMP)")) {
      out.put(sql + "\t" + FALSE_AND, castBound);
    }
    // time_from_seconds over a floating value (VARKA-911): its one floating guard on the seconds,
    // which must lie in (-5.0E-7, 86399.9999995), sits on the right of a false AND, which does not
    // mask it, so the fixture's NaN, infinite and out-of-day lanes decline the batch although the
    // left side rejected them. Only the AND position is listed: a CASE arm's condition
    // qualifies the guard (guardUnderArm), and the harness compiles at the credit level, where
    // D2L is admitted.
    String secondsGuard = "the floating guard on the seconds (outside -5.0E-7 to 86399.9999995) "
        + "declines the batch from the fixture's NaN, infinite and out-of-day lanes, which the "
        + "left side of the AND rejected (VARKA-911.md 3, m10/SCOPE.md item 96)";
    for (String sql : List.of("time_from_seconds(x)", "time_from_seconds(f)")) {
      out.put(sql + "\t" + FALSE_AND, secondsGuard);
    }
    // The untaken arm's cast to a narrow type, beside the ELSE's narrow column, leaves a narrow
    // value under the kernel's DOUBLE drive: VarkaKernelPlan.narrowRefusal declines the shape
    // whole with "a narrow value under a DOUBLE kernel has no lowering (row 343)".
    String narrowUnderDouble = "a narrow value under the DOUBLE kernel's drive has no lowering "
        + "(row 343, VarkaKernelPlan.narrowRefusal)";
    for (String sql : List.of("try_cast(x AS SMALLINT)", "CAST(x AS TINYINT)")) {
      out.put(sql + "\t" + CASE_ARM, narrowUnderDouble);
      out.put(sql + "\t" + COALESCE_TAIL, narrowUnderDouble);
      out.put(sql + "\t" + FALSE_AND, narrowUnderDouble);
    }
    // An interval times a floating factor is a month or microsecond count under a DOUBLE
    // kernel's drive, and its guard (the double product's HALF_UP range, NaN outside) is qualified
    // by a CASE arm but not by the left side of an AND: on the right of a false AND it declines the
    // extremes batch with VALUE_RANGE from a lane the left side rejected (VARKA-342.md A.5,
    // scaledHalfUp).
    String ymProductGuard = "the product's HALF_UP guard declines the extremes batch with "
        + "VALUE_RANGE from the fixture's NaN and infinite lanes (and, for a day-time count, its "
        + "extreme ones), which the left side of the AND rejected (VARKA-342.md A.5)";
    String ymQuotientGuard = "the quotient's zero-divisor test and HALF_UP guard decline the "
        + "extremes batch from the fixture's zero, NaN and infinite lanes, which the left side of "
        + "the AND rejected (VARKA-342.md A.5)";
    for (String sql : List.of("ym * x", "ym * f", "dt * x", "dt * f", "ym / x", "ym / f", "dt / x",
        "dt / f")) {
      out.put(sql + "\t" + FALSE_AND, sql.contains("/") ? ymQuotientGuard : ymProductGuard);
    }
    // The try_ forms of the day-time pair null the lanes Spark raises on, and keep the window of
    // the bounded L2D and D2L, which the left side of an AND does not qualify either.
    String tryWindow = "the bounded conversions' window declines the extremes batch with "
        + "VALUE_RANGE from the day-time count's extreme lanes, which the left side of the AND "
        + "rejected";
    for (String sql : List.of("try_multiply(dt, x)", "try_divide(dt, x)")) {
      out.put(sql + "\t" + FALSE_AND, tryWindow);
    }
    // A bigint, a decimal, a day-time interval's whole units or a TIME's whole seconds, narrowed
    // to a narrow type, or the TINYINT bit of a bigint, as a COALESCE argument beside a narrow
    // column: a narrow choice in a long kernel, which has no lowering there (VARKA-332.md 10.1).
    String narrowChoice = "a narrow choice beside a bigint value has no lowering in a long "
        + "kernel (VARKA-332.md 10.1)";
    for (String sql : List.of("CAST(l AS TINYINT)", "CAST(l AS SMALLINT)",
        "try_cast(l AS TINYINT)", "try_cast(l AS SMALLINT)", "bit_get(l, i)",
        "getbit(l, 63)", "CAST(ts AS SMALLINT)", "try_cast(ts AS TINYINT)",
        "CAST(d9 AS SMALLINT)", "CAST(d9s4 AS TINYINT)",
        "CAST(dt AS SMALLINT)", "try_cast(dt AS TINYINT)", "CAST(t AS SMALLINT)",
        "CAST(t AS TINYINT)", "try_cast(t AS SMALLINT)", "try_cast(t AS TINYINT)")) {
      out.put(sql + "\t" + COALESCE_TAIL, narrowChoice);
    }
    // The COALESCE's stand-in is a typed null the optimizer drops, so the cast runs alone.
    out.put("CAST(ym AS DECIMAL(10, 2))\t" + COALESCE_TAIL, "the cast runs alone, and its guard "
        + "of eight digits declines the extremes batch, on which Spark raises (VARKA-672)");
    // Two digits of scale divide the microseconds by 10^4, whose guard holds the dividend below
    // 2^56 at every width. The extremes fixture's ts, the last microsecond of 9999, is about
    // 2^57.8. A CASE arm qualifies the guard. Eight digits of scale divide nothing, and their bound
    // of 10^18 microseconds holds that instant, so CAST(ts AS DECIMAL(20, 8)) is served and is not
    // listed (VARKA-669).
    String instantGuard = "the rounding division's guard of 2^56 microseconds, the year 4253, "
        + "declines the extremes batch, whose instant is in 9999 (VARKA-669)";
    for (String position : List.of(COALESCE_TAIL, FALSE_AND)) {
      out.put("CAST(ts AS DECIMAL(20, 2))\t" + position, instantGuard);
    }
    // A checked product in a COALESCE's last argument fuses, and its check declines the
    // extremes batch under ANSI: the batch's overflow is the product's, not its operands'
    // (VARKA-362b2).
    String checkedValidity = "the checked product fuses, and its guard declines the extremes "
        + "batch under ANSI (VARKA-362b2)";
    for (String sql : List.of("d38 * d38b", "d20 * l", "d18 * d38")) {
      out.put(sql + "\t" + COALESCE_TAIL, checkedValidity);
    }
    // A 256-bit cut product fuses alone (62 levels), but a CASE or IF over its two-word pair
    // declines at the defaults: the choice's computed cut-product branch is not emitted, the
    // compiler's reason "exceeds the emitter's fused budget". The untaken arm is not the cause:
    // a CASE with the same product in both arms, a missing ELSE and a decimal condition decline
    // too, while a CASE over a wide column fuses; maxChainDepth=80 with methodByteBudget=64000
    // does not lift it. The d20s10 and d38s38 products' choices are served, so they are not
    // listed (VARKA-363b2).
    String wideCutChoice = "the 256-bit cut product fuses alone (62 levels), but a CASE or IF "
        + "over its two-word pair declines at the defaults: the choice's computed cut-product "
        + "branch is not emitted (\"exceeds the emitter's fused budget\"); the untaken arm is "
        + "not the cause, and maxChainDepth=80 with methodByteBudget=64000 does not lift it "
        + "(VARKA-363b2)";
    for (String sql : List.of("d38s10 * d38s10b", "try_multiply(d38s10, d38s10b)")) {
      out.put(sql + "\t" + CASE_ARM, wideCutChoice);
    }
    // The digit form's difference fuses alone (50 levels, its coverage row), but a CASE over
    // its two-word pair declines at the defaults while the sum's and try_add's arms are served:
    // a CASE with the difference in both arms declines too, so the untaken arm is not the
    // cause, and the compiler's reason is the emitter's fused budget (part 363c2).
    String digitChoice = "the digit form's difference fuses alone (50 levels, its coverage row), "
        + "but a CASE over its two-word pair declines at the defaults (\"exceeds the emitter's "
        + "fused budget\"); a CASE with the difference in both arms declines too, so the untaken "
        + "arm is not the cause (part 363c2)";
    out.put("d38s10 - d38s9\t" + CASE_ARM, digitChoice);
    // Its live guard, in a COALESCE's last argument, declines the extremes batch under ANSI as
    // the checked product's does.
    out.put("d38s10 * d38s10b\t" + COALESCE_TAIL, "the wide cut product fuses, and its live "
        + "10^38 guard declines the extremes batch under ANSI (VARKA-363b2)");
    // The guarded split form is 49 levels; a CASE arm is 50 and the comparison beside a BIGINT
    // 52, within the long lane's auto cap at 256 bits and more. In a CASE arm its 10^32 - 1
    // rescale guard is qualified by the arm, so the arm not taken is served and is not listed. A
    // false AND's right side is no arm, and the extremes fixture's d38s0, a bigint's digits and
    // nineteen zeros, past that bound, declines its batch. The COALESCE's stand-in is a typed
    // null the optimizer drops, so the expression runs alone and declines the same way. At two
    // long lanes the cap is 16 and the shape declines at compile, the CASE arm's too (part
    // 363c3).
    String guardedFalseAnd = "the guarded split sum's 10^32 - 1 rescale guard declines the "
        + "extremes batch from lanes the left side of the AND rejected: d38s0 is a bigint's "
        + "digits and nineteen zeros, past that bound (part 363c3)";
    String guardedGuard = "the guarded split sum runs alone here (the stand-in is a typed null "
        + "the optimizer drops), and its 10^32 - 1 rescale guard declines the extremes batch in "
        + "every mode: d38s0 is a bigint's digits and nineteen zeros, past that bound (part "
        + "363c3)";
    for (String sql : List.of("d38s0 + d38s10", "d38s10 - d38s0", "try_add(d38s0, d38s10)")) {
      out.put(sql + "\t" + FALSE_AND, guardedFalseAnd);
      out.put(sql + "\t" + COALESCE_TAIL, guardedGuard);
    }
    return Map.copyOf(out);
  }

  /**
   * The error conditions the coverage rows raise alone on the extremes fixture under ANSI, each
   * with the first row of the table that raises it: the rows the end-to-end suite runs through a
   * session, one a condition, so that each error reaches a user as Spark raises it.
   * {@code VarkaCoverageHarnessSuite} holds the list to the table both ways.
   */
  public static final Map<String, String> RAISES = Map.ofEntries(
      Map.entry("ARITHMETIC_OVERFLOW", "add_months(d, i)"),
      Map.entry("BINARY_ARITHMETIC_OVERFLOW", "y1 + y2"),
      Map.entry("CAST_INVALID_INPUT", "CAST(x AS TIMESTAMP)"),
      Map.entry("CAST_OVERFLOW", "d + CAST(i AS INTERVAL DAY)"),
      Map.entry("DATETIME_FIELD_OUT_OF_BOUNDS.WITHOUT_SUGGESTION", "make_date(2021, i, 1)"),
      Map.entry("DATETIME_OVERFLOW", "date_add(d, i)"),
      Map.entry("DIVIDE_BY_ZERO", "x / x2"),
      Map.entry("INTERVAL_ARITHMETIC_OVERFLOW.WITHOUT_SUGGESTION", "make_ym_interval(i, i)"),
      Map.entry("INTERVAL_ARITHMETIC_OVERFLOW.WITH_SUGGESTION", "ym - ymm"),
      Map.entry("INVALID_PARAMETER_VALUE.BIT_POSITION_RANGE", "bit_get(i, i)"),
      Map.entry("NUMERIC_VALUE_OUT_OF_RANGE.DEFAULT", "d38 * d38b"),
      Map.entry("REMAINDER_BY_ZERO", "x % x2"),
      Map.entry("java.lang.ArithmeticException", "ym * 3"));

  /**
   * The condition Spark's interpreter raises evaluating {@code expression} over the fixture's
   * rows under the thread's conf, or empty where it raises none.
   */
  static Optional<String> sparkCondition(String expression, VarkaHarnessPlans.Fixture fixture) {
    return condition(() -> VarkaDomains.sparkValues(expression, fixture));
  }

  /**
   * {@link #sparkCondition} of each of {@code expressions}, the expressions planned together
   * ({@link VarkaDomains#sparkValues(List, VarkaHarnessPlans.Fixture)}) and each evaluated alone,
   * so a condition is still the one its own expression raises.
   */
  static List<Optional<String>> sparkConditions(List<String> expressions,
      VarkaHarnessPlans.Fixture fixture) {
    var out = new ArrayList<Optional<String>>();
    for (Supplier<List<InternalRow>> values :
        VarkaDomains.sparkValues(expressions, fixture)) {
      out.add(condition(values));
    }
    return out;
  }

  /**
   * The condition {@code values} raises, or empty. Spark's one overflow with no condition, the
   * overflow of {@code java.lang.Math}'s exact arithmetic (TIMESTAMP_NTZ arithmetic's and an
   * interval product's), is named by its class, as {@code VarkaMaybeThrows.raised} names an
   * error with no condition for the end-to-end suite ({@link #isExactOverflow}); any other error
   * is the harness's own and is thrown.
   */
  static Optional<String> condition(Supplier<List<InternalRow>> values) {
    try {
      values.get();
      return Optional.empty();
    } catch (RuntimeException e) {
      if (e instanceof SparkThrowable t && t.getCondition() != null) {
        return Optional.of(t.getCondition());
      }
      if (e instanceof ArithmeticException a && isExactOverflow(a)) {
        return Optional.of(e.getClass().getName());
      }
      throw e;
    }
  }

  /** The methods of {@code java.lang.Math} whose overflow Spark raises with no condition. */
  private static final Set<String> EXACT_METHODS =
      Set.of("addExact", "subtractExact", "multiplyExact", "negateExact", "toIntExact");

  /**
   * Whether {@code trace} is {@code BigDecimal.longValueExact}'s overflow raised for a Catalyst
   * expression: its frames inside {@code java.math} end in that method, and the first frame
   * past them is the expression's.
   */
  private static boolean fromLongValueExact(StackTraceElement[] trace) {
    int i = 0;
    while (i < trace.length && trace[i].getClassName().startsWith("java.math.")) {
      i++;
    }
    return i > 0 && i < trace.length
        && trace[i - 1].getClassName().equals("java.math.BigDecimal")
        && trace[i - 1].getMethodName().equals("longValueExact")
        && trace[i].getClassName().startsWith("org.apache.spark.sql.catalyst.expressions.");
  }

  /**
   * Whether {@code e} is the overflow of {@code Math}'s exact arithmetic: the message
   * {@code long overflow} thrown from one of {@link #EXACT_METHODS}, or
   * {@code integer overflow} thrown from one of them called by a Catalyst expression,
   * {@code ym * k}'s int product or its {@code BIGINT} factor's {@code toIntExact} (an int
   * overflow the harness's own arithmetic throws is called from elsewhere), or {@code Overflow}
   * from {@code BigDecimal.longValueExact} called by one, {@code dt * c}'s decimal product. Or
   * the JVM's preallocated {@code ArithmeticException}, with no message and
   * no stack trace: once such a site has trapped often enough, C2 throws that shared instance in
   * place of the overflow ({@code inline_math_mathExact}, under the default
   * {@code OmitStackTraceInFastThrow}), as {@code VarkaMaybeThrows.sameError} records. That
   * instance is also what a hot implicit division by zero throws, so it cannot be told apart; a
   * {@code / by zero} with its message, or an overflow thrown anywhere else is the harness's own.
   * {@code VarkaUpstreamPinsSuite} pins the dropped message.
   */
  static boolean isExactOverflow(ArithmeticException e) {
    StackTraceElement[] trace = e.getStackTrace();
    if (e.getMessage() == null) {
      return trace.length == 0;
    }
    boolean fromMath = trace.length > 0 && trace[0].getClassName().equals("java.lang.Math")
        && EXACT_METHODS.contains(trace[0].getMethodName());
    // A Catalyst expression or its generated class, not Varka's own compilers and helpers.
    String caller = trace.length > 1 ? trace[1].getClassName() : "";
    boolean byExpression = caller.startsWith("org.apache.spark.sql.catalyst.expressions.")
        && !caller.startsWith("org.apache.spark.sql.catalyst.expressions.codegen.");
    return switch (e.getMessage()) {
      case "long overflow" -> fromMath;
      case "integer overflow" -> fromMath && byExpression;
      // A day-time interval times a decimal, rounded to a long by BigDecimal.longValueExact,
      // which throws itself or from its LongOverflow.check, for a 19-digit value.
      case "Overflow" -> fromLongValueExact(trace);
      // A year-month interval times or over a floating factor, rounded to the months by Guava's
      // DoubleMath.roundToInt (VARKA-342): NaN, an infinity, or a product past the int.
      case String m when m.equals("input is infinite or NaN")
          || m.startsWith("rounded value is out of range for input") -> fromGuavaRounding(trace);
      default -> false;
    };
  }

  /**
   * Whether the frames start inside Guava's math classes ({@code DoubleMath} or its
   * {@code MathPreconditions}) and the first frame past them is a Catalyst expression's, as
   * {@code MultiplyYMInterval}'s rounding of the double product is, or {@code IntervalMathUtils},
   * through which {@code DivideYMInterval} rounds the quotient.
   */
  private static boolean fromGuavaRounding(StackTraceElement[] trace) {
    int i = 0;
    while (i < trace.length && trace[i].getClassName().startsWith("com.google.common.math.")) {
      i++;
    }
    return i > 0 && i < trace.length
        && (trace[i].getClassName().startsWith("org.apache.spark.sql.catalyst.expressions.")
            || trace[i].getClassName().startsWith(
                "org.apache.spark.sql.catalyst.util.IntervalMathUtils"));
  }

  /**
   * The ANSI form for {@code row} on the extremes fixture, under the thread's conf, which must
   * have ANSI on; {@code strict} adds the reach check, at the defaults.
   */
  public static List<String> check(VarkaCoverageHarnessSuite.Row row,
      VarkaHarnessPlans.Fixture fixture, SQLConf conf, boolean strict) {
    var out = new ArrayList<String>();
    Map<String, Optional<Written>> queries = queries(row, fixture);
    Map<String, VarkaHarnessPlans.Query> plans = plans(queries, fixture);
    for (Map.Entry<String, Optional<Written>> q : queries.entrySet()) {
      String position = q.getKey();
      String declined = DECLINED.get(row.sql() + "\t" + position);
      if (q.getValue().isEmpty()) {
        if (strict && declined == null) {
          out.add(position + ": no column of the expression's type, and not on the declined "
              + "list");
        }
        continue;
      }
      String sql = q.getValue().get().sql();
      VarkaHarnessPlans.Query plan = plans.get(position);
      VarkaExpressionHarness.Outcome outcome = switch (plan) {
        case VarkaHarnessPlans.Query.Projection p ->
            VarkaExpressionHarness.projection(position + ": " + sql, p.list(), fixture, conf);
        case VarkaHarnessPlans.Query.Selection s ->
            VarkaExpressionHarness.filter(position + ": " + sql, s.condition(), fixture, conf);
        case VarkaHarnessPlans.Query.Constant c -> null;
      };
      if (outcome != null) {
        out.addAll(outcome.findings);
      }
      boolean served = outcome != null && outcome.served();
      if (!strict || position.equals(ALONE)) {
        continue;
      }
      if (served && declined != null) {
        out.add(position + ": " + sql + "\nserved by a kernel, but on the declined list: remove "
            + "the stale entry");
      } else if (!served && declined == null) {
        out.add(position + ": " + sql + "\nnot served by a kernel ("
            + (outcome == null ? "the optimizer left no expression"
                : outcome.answered + " answered, " + outcome.declined + " declined, "
                    + outcome.residual + " residual")
            + "), and not on the declined list");
      }
    }
    return out;
  }
}
