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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaIntervalCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Batch;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Consumer;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Options;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Outcome;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.Decimal;

/**
 * The quotients of intervals, {@code dt / k} by a literal that does not divide a day,
 * {@code dt / i} by an integral or a decimal column, {@code dt div dt2} and
 * {@code ym div ym2}, each kernel held to
 * Spark's own expression, interpreted and generated ({@link VarkaExpressionHarness}). A row to a
 * batch shows which rows a kernel declines: those Spark raises on, and those past a bound of the
 * lowering's own, which the row path answers. The emit level is the one a column's long division
 * needs.
 */
@VarkaSuite
public final class VarkaIntervalQuotientSuite {

  private static final long MIN = Long.MIN_VALUE;
  private static final long MAX = Long.MAX_VALUE;
  private static final long BOUND = 1L << 52;

  /** The run's options, at the level whose long conversions a column's division needs. */
  private static final VarkaEmitOptions OPTIONS =
      VarkaMatrixRuns.BASE.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);

  @BeforeAll
  static void levelOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(OPTIONS);
  }

  @AfterAll
  static void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  /** {@code list} over {@code rows} of the columns {@code schema} names after the row's number. */
  private static Outcome run(
      String list, String schema, List<Object[]> rows, int batchRows, boolean ansi) {
    var numbered = new ArrayList<Object[]>();
    for (Object[] row : rows) {
      var out = new Object[row.length + 1];
      out[0] = numbered.size();
      System.arraycopy(row, 0, out, 1, row.length);
      numbered.add(out);
    }
    var fixture = VarkaHarnessCases.source(schema, numbered).fixture();
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    String context = list + ", ansi " + ansi + ", over " + schema;
    Outcome outcome = VarkaCoverageHarnessSuite.withConf(conf, () -> {
      var query = (VarkaHarnessPlans.Query.Projection) VarkaHarnessPlans.query(
          "SELECT " + list + " FROM t", fixture.columns());
      return VarkaExpressionHarness.projection(
          context, query.list(), fixture, conf, Consumer.COLUMNS, Options.COLUMN_PATH);
    });
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  /**
   * Runs {@code list} a row to a batch: the kernel must answer exactly the rows {@code answers}
   * holds for, one of them at least, and Spark must raise on those {@code raises} holds for.
   */
  private static void answersExactly(String list, String schema, List<Object[]> rows,
      boolean ansi, Predicate<Object[]> answers, Predicate<Object[]> raises) {
    Outcome outcome = run(list, schema, rows, 1, ansi);
    assertEquals(rows.size(), outcome.batches.size());
    int answered = 0;
    for (Batch batch : outcome.batches) {
      Object[] row = rows.get(batch.start());
      boolean want = answers.test(row);
      answered += want ? 1 : 0;
      assertEquals(want, batch.status() == Batch.ANSWERED,
          list + ", ansi " + ansi + ", " + List.of(row) + ": status " + batch.status());
    }
    assertTrue(answered > 0, list + ": no row is served");
    assertEquals(rows.stream().filter(raises).count(), outcome.sparkRaised, list);
    // The same answered rows in full batches, with a null of each column among them.
    var served = new ArrayList<Object[]>();
    for (Object[] row : rows) {
      if (answers.test(row)) {
        served.add(row);
        if (served.size() % 7 == 0) {
          for (int c = 0; c < row.length; c++) {
            Object[] nulled = row.clone();
            nulled[c] = null;
            served.add(nulled);
          }
        }
      }
    }
    assertTrue(run(list, schema, served, 10_000, ansi).served(), list + ": a batch declined");
  }

  private static final String DT = "SELECT * FROM VALUES (0, CAST(NULL AS INTERVAL DAY TO SECOND)";

  @Test
  @DisplayName("dt over a literal that does not divide a day rounds half away from zero, and a "
      + "batch past the division's bound is the row path's, which never raises on it")
  void byALiteral() {
    // Each divisor's reciprocal, in lowest terms.
    String[][] divisors = {{"7", "1", "7"}, {"-7", "1", "7"}, {"14", "1", "14"},
        {"-365", "1", "365"}, {"1.3", "10", "13"}, {"-365.25", "4", "1461"},
        {"1000000007", "1", "1000000007"}};
    var rnd = new Random(1030);
    for (String[] divisor : divisors) {
      var n = new BigInteger(divisor[1]);
      long d = Long.parseLong(divisor[2]);
      long most = VarkaIntervalCompiler.halfUpLimit(n, BigInteger.valueOf(d));
      var micros = new ArrayList<Long>(List.of(0L, 1L, most, most + 1, MAX, BOUND, d, d >> 1,
          (d >> 1) + 1));
      // Each side of a half: 2 * n * x beside an odd multiple of d.
      for (long k = 0; k < 12; k++) {
        long near = (2 * k + 1) * d / (2 * n.longValue());
        micros.addAll(List.of(Math.max(0, near - 1), near, near + 1));
      }
      for (int k = 0; k < 60; k++) {
        micros.add(rnd.nextLong(most + 1) >> rnd.nextInt(50));
      }
      var rows = new ArrayList<Object[]>();
      for (long x : micros) {
        rows.add(new Object[] {x});
        rows.add(new Object[] {-x});
      }
      rows.add(new Object[] {MIN});
      Predicate<Object[]> inBound = row -> (long) row[0] >= -most && (long) row[0] <= most;
      for (boolean ansi : new boolean[] {true, false}) {
        for (String f : List.of("dt / %s AS v", "try_divide(dt, %s) AS v")) {
          answersExactly(f.formatted(divisor[0]), DT + ") AS v(rid, dt)", rows, ansi, inBound,
              row -> false);
        }
      }
    }
  }

  /** Pairs of the long's corners and small values, and drawn pairs, half of them at a tie. */
  private static List<long[]> pairs() {
    long[] corners = {0, 1, -1, 2, -2, 3, -3, 5, 7, 1L << 62, -(1L << 62), (1L << 62) + 1,
        (1L << 62) - 1, MAX, MAX - 1, MIN, MIN + 1, 86_400_000_000L, 1L << 31};
    var out = new ArrayList<long[]>();
    for (long x : corners) {
      for (long y : corners) {
        out.add(new long[] {x, y});
      }
    }
    var rnd = new Random(1031);
    for (int k = 0; k < 200; k++) {
      long y = rnd.nextLong() >> rnd.nextInt(64);
      long x = rnd.nextLong() >> rnd.nextInt(64);
      if (k % 2 == 0) {
        y = (rnd.nextInt() >> rnd.nextInt(31)) | 1;
        x = y * rnd.nextInt(1 << 20) + y / 2 + rnd.nextInt(3) - 1;
      }
      out.add(new long[] {x, y});
    }
    return out;
  }

  @Test
  @DisplayName("dt over a BIGINT, INT or SMALLINT column rounds half away from zero, a zero "
      + "divisor and the least interval over -1 raise in both ANSI modes, and try_divide is null")
  void byAColumn() {
    for (String type : List.of("BIGINT", "INT", "SMALLINT")) {
      var rows = new ArrayList<Object[]>();
      for (long[] p : pairs()) {
        Object y = switch (type) {
          case "BIGINT" -> p[1];
          case "INT" -> (int) p[1];
          default -> (short) p[1];
        };
        rows.add(new Object[] {p[0], y});
      }
      String schema = DT + ", CAST(NULL AS " + type + ")) AS v(rid, dt, n)";
      Predicate<Object[]> raises = row -> {
        long y = ((Number) row[1]).longValue();
        return y == 0 || (y == -1 && (long) row[0] == MIN);
      };
      for (boolean ansi : new boolean[] {true, false}) {
        answersExactly("dt / n AS v", schema, rows, ansi, raises.negate(), raises);
        // With cse off this quotient reads its divisor 17 times, and the epilogue loads a SMALLINT
        // one row at a time at each of them, which is past the size a method may have. So that one
        // kernel keeps cse on; the others are the configuration's.
        if (type.equals("SMALLINT")) {
          VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(OPTIONS.withCse(true));
        }
        try {
          answersExactly("try_divide(dt, n) AS v", schema, rows, ansi, row -> (long) row[0] != MIN,
              row -> false);
        } finally {
          levelOptions();
        }
      }
    }
  }

  @Test
  @DisplayName("dt over a decimal column rounds half away from zero, a zero divisor raises in both "
      + "ANSI modes and is null to try_divide, and a batch past the product's bound is the row "
      + "path's, which raises where the quotient leaves the long")
  void byADecimalColumn() {
    for (int[] type : new int[][] {{18, 0}, {4, 2}, {18, 2}, {18, 6}, {18, 8}}) {
      int precision = type[0];
      int scale = type[1];
      long one = BigInteger.TEN.pow(scale).longValueExact();
      long widest = BigInteger.TEN.pow(precision).longValueExact() - 1;
      long most = VarkaIntervalCompiler.decimalDivisorLimit(scale);
      var pairs = new ArrayList<long[]>();
      for (long x : new long[] {0, 1, -1, most, -most, most + 1, -most - 1, MAX, MIN, MIN + 1}) {
        for (long u : new long[] {0, 1, -1, 3, one, -one, one / 2 + 1, widest, -widest}) {
          pairs.add(new long[] {x, u});
        }
      }
      var rnd = new Random(1032 + scale);
      for (int k = 0; k < 150; k++) {
        long u = 1 + (rnd.nextLong(widest) >> rnd.nextInt(60));
        long x = rnd.nextLong(most) >> rnd.nextInt(60);
        // Every other pair beside a half: 2 * x * 10^s near an odd multiple of u.
        if (k % 2 == 0) {
          BigInteger odd = BigInteger.valueOf(2L * rnd.nextInt(1000) + 1);
          x = odd.multiply(BigInteger.valueOf(u)).divide(BigInteger.valueOf(2 * one))
              .min(BigInteger.valueOf(most - 1)).longValueExact() + rnd.nextInt(2);
        }
        pairs.add(new long[] {rnd.nextBoolean() ? x : -x, rnd.nextBoolean() ? u : -u});
      }
      var rows = new ArrayList<Object[]>();
      for (long[] p : pairs) {
        rows.add(new Object[] {p[0], Decimal.apply(p[1], precision, scale)});
      }
      String schema = DT + ", CAST(NULL AS DECIMAL(" + precision + ", " + scale
          + "))) AS v(rid, dt, c)";
      Predicate<Object[]> admitted = row -> (long) row[0] >= -most && (long) row[0] <= most;
      Predicate<Object[]> zero = row -> ((Decimal) row[1]).isZero();
      Predicate<Object[]> raises = row -> zero.test(row) || overflows(row, scale);
      for (boolean ansi : new boolean[] {true, false}) {
        answersExactly("dt / c AS v", schema, rows, ansi, admitted.and(zero.negate()), raises);
        answersExactly("try_divide(dt, c) AS v", schema, rows, ansi, admitted, row -> false);
      }
    }
  }

  /** Whether {@code dt / c}, rounded half away from zero, is no long, {@code c} not zero. */
  private static boolean overflows(Object[] row, int scale) {
    BigInteger product = BigInteger.valueOf((long) row[0]).multiply(BigInteger.TEN.pow(scale));
    BigInteger u = BigInteger.valueOf(((Decimal) row[1]).toUnscaledLong());
    BigInteger[] parts = product.abs().divideAndRemainder(u.abs());
    BigInteger rounded = parts[1].shiftLeft(1).compareTo(u.abs()) >= 0
        ? parts[0].add(BigInteger.ONE) : parts[0];
    boolean negative = product.signum() * u.signum() < 0;
    return (negative ? rounded.negate() : rounded).bitLength() > 63;
  }

  @Test
  @DisplayName("dt div dt2 truncates, is null or raises on a zero divisor as ANSI says, and wraps "
      + "the least interval over a microsecond below zero")
  void dayTimeQuotients() {
    var rows = new ArrayList<Object[]>();
    for (long[] p : pairs()) {
      rows.add(new Object[] {p[0], p[1]});
    }
    String schema = DT + ", CAST(NULL AS INTERVAL DAY TO SECOND)) AS v(rid, dt, dt2)";
    Predicate<Object[]> zero = row -> (long) row[1] == 0;
    Predicate<Object[]> wraps = row -> (long) row[0] == MIN && (long) row[1] == -1;
    // The ANSI kernel's check of that pair is BIGINT's: its batch declines and is not raised on.
    answersExactly("dt div dt2 AS v", schema, rows, true, zero.or(wraps).negate(), zero);
    answersExactly("dt div dt2 AS v", schema, rows, false, row -> true, row -> false);
    for (boolean ansi : new boolean[] {true, false}) {
      answersExactly("dt div INTERVAL '-0.000001' SECOND AS v", schema, rows, ansi, row -> true,
          row -> false);
      answersExactly("dt div INTERVAL '7' SECOND AS v", schema, rows, ansi,
          row -> (long) row[0] > -BOUND && (long) row[0] < BOUND, row -> false);
    }
  }

  @Test
  @DisplayName("ym div ym2 truncates, is null or raises on a zero divisor as ANSI says, and wraps "
      + "at the int before it is a BIGINT")
  void yearMonthQuotients() {
    var rows = new ArrayList<Object[]>();
    int[] months = {0, 1, -1, 2, -2, 7, 12, -12, 46341, Integer.MAX_VALUE, Integer.MIN_VALUE,
        Integer.MIN_VALUE + 1};
    for (int x : months) {
      for (int y : months) {
        rows.add(new Object[] {x, y});
      }
    }
    String type = "CAST(NULL AS INTERVAL YEAR TO MONTH)";
    String schema = "SELECT * FROM VALUES (0, " + type + ", " + type + ") AS v(rid, ym, ym2)";
    Predicate<Object[]> zero = row -> (int) row[1] == 0;
    answersExactly("ym div ym2 AS v", schema, rows, true, zero.negate(), zero);
    answersExactly("ym div ym2 AS v", schema, rows, false, row -> true, row -> false);
    for (boolean ansi : new boolean[] {true, false}) {
      for (String by : List.of("'-1' MONTH", "'1' MONTH", "'5' MONTH", "'-178956970-8' YEAR TO "
          + "MONTH")) {
        answersExactly("ym div INTERVAL " + by + " AS v", schema, rows, ansi, row -> true,
            row -> false);
      }
    }
  }
}
