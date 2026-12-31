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

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Batch;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Consumer;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Options;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Outcome;
import org.apache.spark.sql.internal.SQLConf;

/**
 * {@code make_ym_interval} over int columns, {@code months + 12 * years}, each kernel held to
 * Spark's own expression, interpreted and generated ({@link VarkaExpressionHarness}). Spark checks
 * the product and then the sum in every evaluation mode, so a batch must be declined exactly where
 * one of the two is no int, and the row path then raises Spark's error.
 */
@VarkaSuite
public final class VarkaMakeYmIntervalSuite {

  /** The most years whose months fit an int. */
  private static final int MOST = 178_956_970;

  private static final int[] YEARS = {0, 1, -1, MOST - 1, MOST, 1 - MOST, -MOST, MOST + 1,
      -MOST - 1, Integer.MAX_VALUE, Integer.MIN_VALUE};

  /** With {@link #MOST} years 7 and -8 are the last months that fit, and 8 and -9 are not. */
  private static final int[] MONTHS = {0, 1, -1, 7, 8, -8, -9, Integer.MAX_VALUE,
      Integer.MIN_VALUE};

  @BeforeAll
  static void matrixOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaMatrixRuns.BASE);
  }

  @AfterAll
  static void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  /** Spark's rule in exact arithmetic: the product fits an int, and then the sum does. */
  private static boolean fits(long years, long months) {
    long product = 12 * years;
    return product == (int) product && product + months == (int) (product + months);
  }

  /** {@code list} over {@code rows} of years and months, {@code batchRows} to a batch. */
  private static Outcome run(
      String list, List<Integer[]> rows, int batchRows, boolean ansi, Consumer consumer) {
    var numbered = new ArrayList<Object[]>();
    for (Integer[] row : rows) {
      numbered.add(new Object[] {numbered.size(), row[0], row[1]});
    }
    var fixture = VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS INT), CAST(NULL AS INT)) AS v(rid, y, m)",
        numbered).fixture();
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    Outcome outcome = VarkaCoverageHarnessSuite.withConf(conf, () -> {
      var query = (VarkaHarnessPlans.Query.Projection) VarkaHarnessPlans.query(
          "SELECT " + list + " FROM t", fixture.columns());
      return VarkaExpressionHarness.projection(
          list + ", ansi " + ansi, query.list(), fixture, conf, consumer, Options.COLUMN_PATH);
    });
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, list + ": left to the row path");
    return outcome;
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("make_ym_interval declines a batch exactly where the product or the sum is no int, "
      + "in both ANSI modes, and the row path raises as Spark does")
  void declinesWhereSparkRaises() {
    var rows = new ArrayList<Integer[]>();
    for (int y : YEARS) {
      for (int m : MONTHS) {
        rows.add(new Integer[] {y, m});
      }
    }
    for (boolean ansi : new boolean[] {true, false}) {
      for (Consumer consumer : Consumer.values()) {
        Outcome outcome = run("make_ym_interval(y, m) AS v", rows, 1, ansi, consumer);
        assertEquals(rows.size(), outcome.batches.size());
        int raised = 0;
        for (Batch batch : outcome.batches) {
          Integer[] row = rows.get(batch.start());
          boolean fits = fits(row[0], row[1]);
          raised += fits ? 0 : 1;
          assertEquals(fits, batch.status() == Batch.ANSWERED,
              row[0] + " years and " + row[1] + " months: status " + batch.status());
        }
        assertEquals(raised, outcome.sparkRaised);
        assertEquals(raised, outcome.rowPathErrors.size());
      }
    }
  }

  @Test
  @DisplayName("counts that fit, at both ends of the int, and rows with a null of either operand "
      + "are served in one batch")
  void servesWhatFits() {
    var rows = new ArrayList<Integer[]>();
    for (int y : YEARS) {
      for (int m : MONTHS) {
        if (fits(y, m)) {
          rows.add(new Integer[] {y, m});
          rows.add(new Integer[] {null, m});
          rows.add(new Integer[] {y, null});
        }
      }
    }
    rows.add(new Integer[] {null, null});
    var none = new ArrayList<Integer[]>();
    for (int i = 0; i < 65; i++) {
      none.add(new Integer[] {null, null});
    }
    // The second list has a sum of literal months that cannot overflow, and the third readers.
    for (String list : List.of("make_ym_interval(y, m) AS v",
        "make_ym_interval(y) AS v, make_ym_interval(y, 7) AS w",
        "extract(YEAR FROM make_ym_interval(y, m)) AS v, "
            + "CAST(make_ym_interval(y, m) AS INTERVAL YEAR) AS w")) {
      for (boolean ansi : new boolean[] {true, false}) {
        for (List<Integer[]> batch : List.of(rows, none)) {
          Outcome outcome = run(list, batch, 10_000, ansi, Consumer.COLUMNS);
          assertTrue(outcome.served(), list + ": " + outcome.batches);
        }
      }
    }
  }
}
