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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.IntervalFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Batch;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Consumer;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Options;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Outcome;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.Decimal;

/**
 * {@code make_dt_interval} over int columns and a {@code DECIMAL(18, 6)} column of seconds, each
 * kernel held to Spark's own expression, interpreted and generated
 * ({@link VarkaExpressionHarness}). Spark adds the days, the hours and the minutes to the seconds
 * in that order and checks every product and every sum in every evaluation mode, so a batch must
 * be declined exactly where one of them is no long, and the row path then raises Spark's error.
 */
@VarkaSuite
public final class VarkaMakeDtIntervalSuite {

  /** The most days whose microseconds fit a long. */
  private static final int MOST = 106_751_991;

  /** The microseconds between {@link #MOST} days and the long's greatest value. */
  private static final long ROOM = Long.MAX_VALUE - MOST * DateTimeConstants.MICROS_PER_DAY;

  /** The greatest unscaled {@code DECIMAL(18, 6)}. */
  private static final long MOST_SECONDS = 999_999_999_999_999_999L;

  private static final int[] DAYS = {0, 1, -1, MOST, -MOST, MOST + 1, -MOST - 1,
      Integer.MAX_VALUE, Integer.MIN_VALUE};

  /** With {@link #MOST} days and no minutes, 4 hours are the last that fit. */
  private static final int[] HOURS = {0, -1, 4, 5, Integer.MAX_VALUE, Integer.MIN_VALUE};

  private static final int[] MINUTES = {0, 1, -1, Integer.MAX_VALUE, Integer.MIN_VALUE};

  private static final long[] SECONDS = {0, 1, -1, ROOM, ROOM + 1, -ROOM - 1, -ROOM - 2,
      MOST_SECONDS, -MOST_SECONDS};

  private static final String LIST = "make_dt_interval(d, h, m, s) AS v";

  /** A row's arguments, any of them null, the seconds as their unscaled value. */
  private record Args(Integer days, Integer hours, Integer mins, Long secs) {
    /** Spark's rule in exact arithmetic: each product and each partial sum is a long. */
    boolean fits() {
      BigInteger sum = BigInteger.valueOf(secs);
      long[][] terms = {{days, DateTimeConstants.MICROS_PER_DAY},
          {hours, DateTimeConstants.MICROS_PER_HOUR}, {mins, DateTimeConstants.MICROS_PER_MINUTE}};
      for (long[] term : terms) {
        BigInteger product = BigInteger.valueOf(term[0]).multiply(BigInteger.valueOf(term[1]));
        sum = sum.add(product);
        if (product.bitLength() > 63 || sum.bitLength() > 63) {
          return false;
        }
      }
      return true;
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

  /** {@code list} over {@code rows}, {@code batchRows} to a batch, with what disagreed. */
  private static Outcome outcome(
      String list, List<Args> rows, int batchRows, boolean ansi, Consumer consumer) {
    var numbered = new ArrayList<Object[]>();
    for (Args a : rows) {
      numbered.add(new Object[] {numbered.size(), a.days(), a.hours(), a.mins(),
          a.secs() == null ? null : Decimal.createUnsafe(a.secs(), 18, 6)});
    }
    var fixture = VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS INT), "
        + "CAST(NULL AS INT), CAST(NULL AS INT), CAST(NULL AS DECIMAL(18, 6))) "
        + "AS v(rid, d, h, m, s)", numbered).fixture();
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    return VarkaCoverageHarnessSuite.withConf(conf, () -> {
      var query = (VarkaHarnessPlans.Query.Projection) VarkaHarnessPlans.query(
          "SELECT " + list + " FROM t", fixture.columns());
      return VarkaExpressionHarness.projection(
          list + ", ansi " + ansi, query.list(), fixture, conf, consumer, Options.COLUMN_PATH);
    });
  }

  private static Outcome run(
      String list, List<Args> rows, int batchRows, boolean ansi, Consumer consumer) {
    Outcome outcome = outcome(list, rows, batchRows, ansi, consumer);
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, list + ": left to the row path");
    return outcome;
  }

  /** Every combination of the edges, and drawn arguments of every size. */
  private static List<Args> arguments() {
    var rows = new ArrayList<Args>();
    for (int d : DAYS) {
      for (int h : HOURS) {
        for (int m : MINUTES) {
          for (long s : SECONDS) {
            rows.add(new Args(d, h, m, s));
          }
        }
      }
    }
    var rnd = new Random(103);
    for (int i = 0; i < 500; i++) {
      rows.add(new Args(rnd.nextInt(-MOST - 50, MOST + 50) >> rnd.nextInt(27),
          rnd.nextInt() >> rnd.nextInt(32), rnd.nextInt() >> rnd.nextInt(32),
          rnd.nextLong(-MOST_SECONDS, MOST_SECONDS + 1) >> rnd.nextInt(60)));
    }
    return rows;
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("make_dt_interval declines a batch exactly where a product or a partial sum is no "
      + "long, in both ANSI modes, and the row path raises as Spark does")
  void declinesWhereSparkRaises() {
    List<Args> rows = arguments();
    for (boolean ansi : new boolean[] {true, false}) {
      for (Consumer consumer : Consumer.values()) {
        Outcome outcome = run(LIST, rows, 1, ansi, consumer);
        assertEquals(rows.size(), outcome.batches.size());
        int raised = 0;
        for (Batch batch : outcome.batches) {
          Args row = rows.get(batch.start());
          raised += row.fits() ? 0 : 1;
          assertEquals(row.fits(), batch.status() == Batch.ANSWERED,
              row + ": status " + batch.status());
        }
        assertTrue(raised > 0 && raised < rows.size(), raised + " rows raise");
        assertEquals(raised, outcome.sparkRaised);
        assertEquals(raised, outcome.rowPathErrors.size());
      }
    }
  }

  @Test
  @DisplayName("arguments that fit, at both ends of the long, and rows with a null of any argument "
      + "are served in one batch")
  void servesWhatFits() {
    var rows = new ArrayList<Args>();
    for (Args a : arguments()) {
      if (a.fits()) {
        rows.add(a);
      }
    }
    int fitting = rows.size();
    for (int i = 0; i < fitting; i += 7) {
      Args a = rows.get(i);
      rows.add(new Args(null, a.hours(), a.mins(), a.secs()));
      rows.add(new Args(a.days(), null, a.mins(), a.secs()));
      rows.add(new Args(a.days(), a.hours(), null, a.secs()));
      rows.add(new Args(a.days(), a.hours(), a.mins(), null));
    }
    var none = new ArrayList<Args>();
    for (int i = 0; i < 65; i++) {
      none.add(new Args(null, null, null, null));
    }
    // Arguments left out, literals in place of a column, a reader over the sum, hours and
    // minutes whose sum cannot leave the long, and a choice of seconds beside another decimal's.
    for (String list : List.of(LIST, "make_dt_interval(d) AS v, make_dt_interval(0, h, m) AS w",
        "make_dt_interval(0, h, 7, 1.5) AS v, make_dt_interval(0, 0, 0, s) AS w",
        "make_dt_interval(0, h, m, IF(h > 0, s, 2.5)) AS v, IF(h > 0, s, 3.5) AS w",
        "extract(DAY FROM make_dt_interval(d, h, m, s)) AS v")) {
      for (boolean ansi : new boolean[] {true, false}) {
        for (List<Args> batch : List.of(rows, none)) {
          Outcome outcome = run(list, batch, 10_000, ansi, Consumer.COLUMNS);
          assertTrue(outcome.served(), list + ": " + outcome.batches);
        }
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("days past the long beside a null argument decline the batch, whose row is null")
  void pastTheLongBesideANull() {
    for (boolean ansi : new boolean[] {true, false}) {
      // The second row keeps the hours from being null throughout, which no guard would run for.
      Outcome outcome = run(LIST, List.of(new Args(MOST + 1, null, 0, 0L), new Args(1, 1, 1, 1L)),
          2, ansi, Consumer.ROWS);
      assertEquals(1, outcome.declined);
      assertEquals(0, outcome.sparkRaised);
      assertEquals(0, outcome.rowPathErrors.size());
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a kernel that adds the days last answers a row on which Spark raises, and the "
      + "harness reports it")
  void daysAddedLastFails() {
    // The seconds and the days pass the long by one microsecond and the hours bring the sum back.
    var row = List.of(new Args(MOST, -1, 0, ROOM + 1));
    assertEquals(1, run(LIST, row, 1, true, Consumer.COLUMNS).declined);
    try {
      VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(
          VarkaMatrixRuns.BASE.withIntervalFault(IntervalFault.DAYS_ADDED_LAST));
      Outcome planted = outcome(LIST, row, 1, true, Consumer.COLUMNS);
      assertEquals(1, planted.answered, "the planted kernel declined the batch");
      assertTrue(planted.findings.stream().anyMatch(f -> f.contains("Spark raises on")),
          "the harness missed the planted answer: " + planted.findings);
    } finally {
      VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaMatrixRuns.BASE);
    }
  }
}
