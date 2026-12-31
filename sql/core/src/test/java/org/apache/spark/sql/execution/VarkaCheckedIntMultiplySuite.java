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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.CheckedIntMultiply;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Batch;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Consumer;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Options;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Outcome;
import org.apache.spark.sql.internal.SQLConf;

/**
 * Spark's int {@code *} and {@code try_multiply} over int columns under both forms of
 * {@link CheckedIntMultiply}, each kernel held to Spark's own expression, interpreted and
 * generated ({@link VarkaExpressionHarness}). Under ANSI a batch must be declined exactly where a
 * product is no int, and the row path then raises Spark's error; {@code try_multiply} is null
 * there, and with ANSI off {@code *} wraps, so neither declines a batch.
 */
@VarkaSuite
public final class VarkaCheckedIntMultiplySuite {

  /** Factors whose products meet both ends of the int, and values with either word's sign. */
  private static final int[] EDGES = {0, 1, -1, 2, -2, 3, 46340, 46341, -46340, -46341, 65535,
      65536, -65536, 32768, -32769, 1 << 30, -(1 << 30), (1 << 30) - 1, Integer.MAX_VALUE,
      Integer.MAX_VALUE - 1, Integer.MIN_VALUE, Integer.MIN_VALUE + 1};

  @AfterEach
  void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  private static boolean fits(Integer[] row) {
    long product = (long) row[0] * row[1];
    return product == (int) product;
  }

  private static List<Integer[]> pairs() {
    var rows = new ArrayList<Integer[]>();
    for (int i : EDGES) {
      for (int j : EDGES) {
        rows.add(new Integer[] {i, j});
      }
    }
    return rows;
  }

  /** {@code pairs} with a row null in each column and one null in both after every fifth. */
  private static List<Integer[]> withNulls(List<Integer[]> pairs) {
    var rows = new ArrayList<Integer[]>();
    for (Integer[] pair : pairs) {
      rows.add(pair);
      if (rows.size() % 5 == 0) {
        rows.add(new Integer[] {null, pair[1]});
        rows.add(new Integer[] {pair[0], null});
        rows.add(new Integer[] {null, null});
      }
    }
    return rows;
  }

  /** {@code list} over {@code rows} under {@code form}, {@code batchRows} to a batch. */
  private static Outcome run(CheckedIntMultiply form, String list, List<Integer[]> rows,
      int batchRows, boolean ansi, Consumer consumer) {
    // The check is the subject: with it off both forms are the one node, which wraps.
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(
        VarkaMatrixRuns.BASE.withCheckIntOverflow(true).withCheckedIntMultiply(form));
    var numbered = new ArrayList<Object[]>();
    for (Integer[] row : rows) {
      numbered.add(new Object[] {numbered.size(), row[0], row[1]});
    }
    var fixture = VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS INT), CAST(NULL AS INT)) AS v(rid, i, j)",
        numbered).fixture();
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    String context = list + ", " + form + ", ansi " + ansi;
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

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("under ANSI each form of i * j declines a batch exactly where the product is no "
      + "int, and the row path raises as Spark does")
  void declinesWhereSparkRaises() {
    List<Integer[]> rows = pairs();
    int raising = (int) rows.stream().filter(r -> !fits(r)).count();
    assertTrue(raising > 0 && raising < rows.size(), raising + " products are no int");
    for (CheckedIntMultiply form : CheckedIntMultiply.values()) {
      for (Consumer consumer : Consumer.values()) {
        Outcome outcome = run(form, "i * j AS v", rows, 1, true, consumer);
        assertEquals(rows.size(), outcome.batches.size());
        for (Batch batch : outcome.batches) {
          Integer[] row = rows.get(batch.start());
          assertEquals(fits(row), batch.status() == Batch.ANSWERED,
              form + ", " + row[0] + " * " + row[1] + ": status " + batch.status());
        }
        assertEquals(raising, outcome.sparkRaised);
        assertEquals(raising, outcome.rowPathErrors.size());
      }
    }
  }

  @Test
  @DisplayName("each form serves the products that fit under ANSI, and every product under "
      + "try_multiply and with ANSI off, beside nulls and under other int operations")
  void servesTheRest() {
    List<Integer[]> all = withNulls(pairs());
    List<Integer[]> fitting = withNulls(
        pairs().stream().filter(VarkaCheckedIntMultiplySuite::fits).toList());
    for (CheckedIntMultiply form : CheckedIntMultiply.values()) {
      for (String list : List.of("i * j AS v", "i * j AS v, CAST(i * j AS BIGINT) AS w")) {
        assertTrue(run(form, list, fitting, 10_000, true, Consumer.COLUMNS).served(), list);
        assertTrue(run(form, list, all, 10_000, false, Consumer.COLUMNS).served(), list);
      }
      for (boolean ansi : new boolean[] {true, false}) {
        for (String list : List.of("try_multiply(i, j) AS v", "try_multiply(i, 3) AS v",
            "coalesce(try_multiply(i, j), i) AS v",
            "try_add(try_multiply(i, j), j) AS v, try_multiply(i, j) IS NULL AS w")) {
          assertTrue(run(form, list, all, 10_000, ansi, Consumer.COLUMNS).served(),
              form + ", " + list);
        }
      }
    }
  }
}
