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

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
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
 * {@code make_timestamp} of six columns, five ints and a {@code DECIMAL(16, 6)} of seconds, each
 * kernel held to Spark's own expression, interpreted and generated ({@link
 * VarkaExpressionHarness}). A row with a wrong field is null in the {@code try_} forms and outside
 * ANSI mode, where the kernel answers it, and raises otherwise, where its batch must go to the row
 * path.
 */
@VarkaSuite
public final class VarkaMakeTimestampSuite {

  private static final String FIELDS = "(y, mo, dd, h, mi, s)";

  /** 60 seconds, which Spark takes for the start of the next minute. */
  private static final long ROLLED = 60_000_000L;

  /** A row's arguments, any of them null, the seconds as their unscaled value. */
  private record Args(Integer y, Integer mo, Integer dd, Integer h, Integer mi, Long s) {

    /** Whether every field is inside its range, the year inside the kernel's. */
    boolean fits() {
      if (!(h >= 0 && h < 24 && mi >= 0 && mi < 60 && s >= 0 && s <= ROLLED) || yearPast()) {
        return false;
      }
      try {
        LocalDate.of(y, mo, dd);
        return true;
      } catch (DateTimeException e) {
        return false;
      }
    }

    boolean yearPast() {
      return y < VarkaChrono.MAKE_DATE_MIN_YEAR || y > VarkaChrono.MAKE_DATE_MAX_YEAR;
    }
  }

  @BeforeAll
  static void matrixOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaMatrixRuns.BASE);
  }

  @AfterAll
  static void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  /** {@code list} over {@code rows}, {@code batchRows} to a batch, held to Spark. */
  private static Outcome run(String list, List<Args> rows, int batchRows, boolean ansi,
      String timestampType, Consumer consumer) {
    var numbered = new ArrayList<Object[]>();
    for (Args a : rows) {
      numbered.add(new Object[] {numbered.size(), a.y(), a.mo(), a.dd(), a.h(), a.mi(),
          a.s() == null ? null : Decimal.createUnsafe(a.s(), 16, 6)});
    }
    var fixture = VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS INT), "
        + "CAST(NULL AS INT), CAST(NULL AS INT), CAST(NULL AS INT), CAST(NULL AS INT), "
        + "CAST(NULL AS DECIMAL(16, 6))) AS v(rid, y, mo, dd, h, mi, s)", numbered).fixture();
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    conf.setConfString(SQLConf.TIMESTAMP_TYPE().key(), timestampType);
    String context = list + ", ansi " + ansi + ", " + consumer;
    Outcome outcome = VarkaCoverageHarnessSuite.withConf(conf, () -> {
      var query = (VarkaHarnessPlans.Query.Projection) VarkaHarnessPlans.query(
          "SELECT " + list + " FROM t", fixture.columns());
      return VarkaExpressionHarness.projection(
          context, query.list(), fixture, conf, consumer, Options.COLUMN_PATH);
    });
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  /** Each field at its edges and past them beside a good row's others, and drawn rows. */
  private static List<Args> arguments() {
    var rows = new ArrayList<Args>();
    for (long s : new long[] {0, 1, 59_999_999, ROLLED, ROLLED + 1, 61_000_000, -1,
        4_294_967_356_000_000L, 2_147_483_648_000_000L, 9_999_999_999_999_999L}) {
      rows.add(new Args(2019, 12, 31, 23, 59, s));
      rows.add(new Args(2020, 2, 28, 23, 59, s));
    }
    for (int[] d : new int[][] {{2019, 2, 29}, {2020, 2, 29}, {1900, 2, 29}, {2000, 2, 29},
        {2021, 4, 31}, {2021, 0, 1}, {2021, 13, 1}, {2021, 1, 0}, {2021, 1, 32}, {1, 1, 1},
        {0, 12, 31}, {-1, 1, 1}, {VarkaChrono.MAKE_DATE_MIN_YEAR, 1, 1},
        {VarkaChrono.MAKE_DATE_MAX_YEAR, 12, 31}}) {
      rows.add(new Args(d[0], d[1], d[2], 0, 0, 0L));
      rows.add(new Args(d[0], d[1], d[2], 23, 59, ROLLED));
    }
    for (int past : new int[] {-1, 24, 60, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
      rows.add(new Args(2021, 6, 1, past, 0, 0L));
      rows.add(new Args(2021, 6, 1, 0, past, 0L));
    }
    var random = new Random(670);
    for (int i = 0; i < 300; i++) {
      rows.add(new Args(random.nextInt(1600, 2600), random.nextInt(1, 14), random.nextInt(1, 32),
          random.nextInt(25), random.nextInt(61), random.nextLong(61_000_001L)));
    }
    return rows;
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("in ANSI mode make_timestamp_ntz of six fields declines exactly the batches with a "
      + "wrong field, on which Spark raises")
  void declinesWhereSparkRaises() {
    List<Args> rows = arguments();
    long wrong = rows.stream().filter(a -> !a.fits()).count();
    assertTrue(wrong > 0 && wrong < rows.size(), wrong + " rows are wrong");
    for (Consumer consumer : Consumer.values()) {
      Outcome outcome =
          run("make_timestamp_ntz" + FIELDS + " AS v", rows, 1, true, "TIMESTAMP_LTZ", consumer);
      assertEquals(rows.size(), outcome.batches.size());
      for (Batch batch : outcome.batches) {
        Args row = rows.get(batch.start());
        assertEquals(row.fits(), batch.status() == Batch.ANSWERED,
            row + ": status " + batch.status());
      }
      assertEquals(wrong, outcome.sparkRaised);
      assertEquals(wrong, outcome.rowPathErrors.size());
    }
  }

  /** {@code rows}, and one in seven again with each of its fields null. */
  private static List<Args> withNulls(List<Args> rows) {
    var out = new ArrayList<>(rows);
    for (int i = 0; i < rows.size(); i += 7) {
      Args a = rows.get(i);
      out.add(new Args(null, a.mo(), a.dd(), a.h(), a.mi(), a.s()));
      out.add(new Args(a.y(), null, a.dd(), a.h(), a.mi(), a.s()));
      out.add(new Args(a.y(), a.mo(), null, a.h(), a.mi(), a.s()));
      out.add(new Args(a.y(), a.mo(), a.dd(), null, a.mi(), a.s()));
      out.add(new Args(a.y(), a.mo(), a.dd(), a.h(), null, a.s()));
      out.add(new Args(a.y(), a.mo(), a.dd(), a.h(), a.mi(), null));
    }
    return out;
  }

  @Test
  @DisplayName("the try_ form in either mode, and the plain one outside ANSI mode, answer a wrong "
      + "field with null in the kernel")
  void answersWrongFieldsWithNull() {
    List<Args> rows = withNulls(arguments());
    String tried = "try_make_timestamp_ntz" + FIELDS + " AS v";
    for (Consumer consumer : Consumer.values()) {
      for (int batchRows : new int[] {10_000, 64, 3}) {
        assertTrue(run(tried, rows, batchRows, true, "TIMESTAMP_LTZ", consumer).served());
        assertTrue(run(tried, rows, batchRows, false, "TIMESTAMP_LTZ", consumer).served());
        assertTrue(run("make_timestamp_ntz" + FIELDS + " AS v", rows, batchRows, false,
            "TIMESTAMP_LTZ", consumer).served());
      }
    }
  }

  @Test
  @DisplayName("good rows with nulls in any field are served in ANSI mode, with literals or other "
      + "types for some fields, beside a reader, and by make_timestamp where its type is "
      + "TIMESTAMP_NTZ, whose zone moves nothing")
  void servesGoodRows() {
    List<Args> rows = withNulls(arguments().stream().filter(Args::fits).toList());
    var none = new ArrayList<Args>();
    for (int i = 0; i < 65; i++) {
      none.add(new Args(null, null, null, null, null, null));
    }
    for (String list : List.of("make_timestamp_ntz" + FIELDS + " AS v",
        "make_timestamp_ntz(y, mo, dd, 0, 0, 0) AS v, make_timestamp_ntz(y, 2, 28, h, 30, 60) AS w",
        "make_timestamp_ntz(2024, 2, 29, h, mi, s) AS v, make_timestamp_ntz(y, 7, 4, 12, mi, 1.25) "
            + "AS w",
        "make_timestamp_ntz(y, mo, dd, h, mi, mi) AS v",
        "make_timestamp_ntz" + FIELDS + " AS v, make_date(y, mo, dd) AS d, s + 1 AS n",
        "hour(make_timestamp_ntz" + FIELDS + ") AS v",
        "make_timestamp" + FIELDS + " AS v, try_make_timestamp" + FIELDS + " AS w",
        "make_timestamp(y, mo, dd, h, mi, s, 'Asia/Kathmandu') AS v")) {
      for (List<Args> batch : List.of(rows, none)) {
        for (boolean ansi : new boolean[] {true, false}) {
          Outcome outcome = run(list, batch, 10_000, ansi, "TIMESTAMP_NTZ", Consumer.COLUMNS);
          assertTrue(outcome.served(), list + ": " + outcome.batches);
        }
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a year that is Spark's and not the kernel's goes to the row path in every mode, "
      + "which answers it, and raises in the try_ form too where the count is no long")
  void yearsPastTheKernels() {
    var rows = new ArrayList<Args>();
    for (int y : new int[] {VarkaChrono.MAKE_DATE_MIN_YEAR - 1, VarkaChrono.MAKE_DATE_MAX_YEAR + 1,
        290_000, -290_000, 294_248, -290_309, 999_999_999, Integer.MAX_VALUE}) {
      rows.add(new Args(y, 6, 1, 12, 0, 1L));
    }
    for (boolean ansi : new boolean[] {true, false}) {
      Outcome outcome = run("try_make_timestamp_ntz" + FIELDS + " AS v", rows, 1, ansi,
          "TIMESTAMP_LTZ", Consumer.ROWS);
      assertEquals(rows.size(), outcome.declined);
      // 294248, -290309 and 999999999; the last year is no LocalDate's, and null.
      assertEquals(3, outcome.sparkRaised);
    }
  }
}
