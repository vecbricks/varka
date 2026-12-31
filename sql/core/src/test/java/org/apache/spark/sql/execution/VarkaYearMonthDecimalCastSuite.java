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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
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
 * The casts of a year-month interval to a decimal, each kernel held to Spark's own expression,
 * interpreted and generated ({@link VarkaExpressionHarness}). Spark casts the months, or for a
 * {@code YEAR} end the whole years, and past the digits of the target it raises under LEGACY as
 * under ANSI, where the cast of an {@code INT} answers null under LEGACY.
 */
@VarkaSuite
public final class VarkaYearMonthDecimalCastSuite {

  /** An interval's field range. */
  private record Range(String sql, boolean years) {
    /** Spark's count of the interval of {@code months}. */
    long units(int months) {
      return years ? months / 12 : months;
    }
  }

  private static final List<Range> RANGES = List.of(new Range("INTERVAL YEAR", true),
      new Range("INTERVAL YEAR TO MONTH", false), new Range("INTERVAL MONTH", false));

  /** A decimal of {@code p} digits, {@code s} of them after the point. */
  private record Target(int p, int s) {
    String sql() {
      return "DECIMAL(" + p + ", " + s + ")";
    }

    /** The first count past the target's integral digits, or one that no interval reaches. */
    long limit() {
      return Decimal.POW_10()[Math.min(p - s, 10)];
    }
  }

  /**
   * The cast matrix's decimals, then: 10 integral digits, which hold every count, within 18
   * digits and past them; 9, which hold every year and not every month; and none.
   */
  private static final List<Target> TARGETS = List.of(new Target(10, 2), new Target(7, 4),
      new Target(18, 2), new Target(30, 4), new Target(20, 0), new Target(20, 5),
      new Target(18, 8), new Target(38, 10), new Target(18, 9), new Target(10, 10));

  /** How a cast is written and the ANSI setting it runs under. */
  private enum Mode {
    LEGACY("CAST", false), ANSI("CAST", true), TRY("try_cast", true);

    private final String function;
    private final boolean ansi;

    Mode(String function, boolean ansi) {
      this.function = function;
      this.ansi = ansi;
    }

    String cast(Target to) {
      return function + "(m AS " + to.sql() + ")";
    }
  }

  @BeforeEach
  void matrixOptions() {
    options(VarkaMatrixRuns.credited(VarkaMatrixRuns.BASE));
  }

  @AfterAll
  static void defaultOptions() {
    options(VarkaEmitOptions.DEFAULTS);
  }

  private static void options(VarkaEmitOptions options) {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(options);
  }

  /** The ends of the int, the counts around a year, and those around the target's last. */
  private static List<Integer> months(Range range, Target to) {
    var out = new ArrayList<Integer>(List.of(Integer.MIN_VALUE, Integer.MIN_VALUE + 1,
        Integer.MAX_VALUE, Integer.MAX_VALUE - 1, 0, 1, -1, 11, -11, 12, -12, 13, -13));
    long unit = range.years() ? 12 : 1;
    // The last month of the last count that fits, and the first of the next.
    for (long v : new long[] {to.limit() * unit - 1, to.limit() * unit}) {
      if (v <= Integer.MAX_VALUE) {
        out.add((int) v);
        out.add((int) -v);
      }
    }
    return out;
  }

  private static boolean holds(Range range, Target to, int months) {
    return Math.abs(range.units(months)) < to.limit();
  }

  private static VarkaHarnessPlans.Fixture fixture(String type, List<Integer> values) {
    var rows = new ArrayList<Object[]>();
    for (Integer v : values) {
      rows.add(new Object[] {rows.size(), v});
    }
    return VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS " + type + ")) AS v(rid, m)", rows).fixture();
  }

  private static SQLConf conf(boolean ansi, int batchRows) {
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    return conf;
  }

  /** {@code mode}'s cast to {@code to} over intervals of {@code range}, checked with Spark's. */
  private static Outcome run(
      Range range, Target to, Mode mode, List<Integer> months, int batchRows) {
    String context = mode + " " + mode.cast(to) + " of " + range.sql();
    var fixture = fixture(range.sql(), months);
    SQLConf conf = conf(mode.ansi, batchRows);
    Outcome outcome = VarkaCoverageHarnessSuite.withConf(conf, () ->
        VarkaExpressionHarness.projection(context,
            VarkaHarnessPlans.projection(mode.cast(to), fixture.columns()), fixture, conf,
            Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  @Test
  @DisplayName("every field range casts to every decimal as Spark does in the three modes, the "
      + "counts that fit and nulls in one batch, at the default width, two long lanes and eight")
  void everyFieldRange() {
    var none = new ArrayList<Integer>(Collections.nCopies(65, null));
    for (int lanes : new int[] {0, 2, 8}) {
      if (lanes != 0) {
        options(VarkaMatrixRuns.credited(VarkaMatrixRuns.BASE).withLanesOverride(lanes)
            .withValidityByWidth(true));
      }
      for (Range range : RANGES) {
        for (Target to : TARGETS) {
          var months = new ArrayList<Integer>();
          for (int m : months(range, to)) {
            if (holds(range, to, m)) {
              months.add(m);
            }
          }
          months.add(null);
          // No multiple of a lane count.
          while (months.size() < 37) {
            months.add(months.size() % 5 == 0 ? null : months.get(months.size() / 2));
          }
          for (Mode mode : Mode.values()) {
            String context = range + ", " + to + ", " + mode + ", lanes " + lanes;
            assertTrue(run(range, to, mode, months, 10_000).served(), context);
            assertTrue(run(range, to, mode, none, 10_000).served(), context);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("past the target's digits a batch is declined under LEGACY as under ANSI and the "
      + "row path raises as Spark does, and try_cast answers null in the kernel")
  void pastTheDigits() {
    for (Range range : RANGES) {
      for (Target to : TARGETS) {
        List<Integer> months = months(range, to);
        long past = months.stream().filter(m -> !holds(range, to, m)).count();
        // Ten digits hold every count, and nine every year.
        assertEquals(to.p() - to.s() < (range.years() ? 9 : 10), past > 0, range + ", " + to);
        for (Mode mode : Mode.values()) {
          Outcome outcome = run(range, to, mode, months, 1);
          assertEquals(months.size(), outcome.batches.size());
          for (Batch batch : outcome.batches) {
            int m = months.get(batch.start());
            assertEquals(mode == Mode.TRY || holds(range, to, m),
                batch.status() == Batch.ANSWERED,
                range + ", " + to + ", " + mode + ", " + m + " months: " + batch.status());
          }
          long raised = mode == Mode.TRY ? 0 : past;
          assertEquals(raised, outcome.sparkRaised);
          assertEquals(raised, outcome.rowPathErrors.size());
        }
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("in the arm of a CASE that a row does not take, a count past the digits declines "
      + "nothing, and in the arm it takes the batch is declined under LEGACY as under ANSI")
  void guardUnderChoice() {
    var fixture = fixture("INTERVAL MONTH", Arrays.asList(1, null, 100_000_000, -100_000_000, 7));
    for (Mode mode : List.of(Mode.LEGACY, Mode.ANSI)) {
      SQLConf conf = conf(mode.ansi, 10_000);
      for (boolean taken : new boolean[] {false, true}) {
        String sql = "CASE WHEN m IS " + (taken ? "NOT " : "") + "NULL THEN "
            + mode.cast(new Target(10, 2)) + " ELSE CAST(0 AS DECIMAL(10, 2)) END";
        Outcome outcome = VarkaCoverageHarnessSuite.withConf(conf, () ->
            VarkaExpressionHarness.projection(mode + " " + sql,
                VarkaHarnessPlans.projection(sql, fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(0, outcome.residual, mode + " " + sql);
        assertEquals(!taken, outcome.served(), mode + " " + sql + ": " + outcome.batches);
        assertEquals(taken ? 2 : 0, outcome.sparkRaised);
        assertEquals(taken ? 1 : 0, outcome.rowPathErrors.size());
      }
    }
  }

  /** Why {@code sql}, a value or a condition, declines over {@code columns}; empty if it fuses. */
  private static Optional<String> decline(
      String sql, boolean condition, Seq<Attribute> columns) {
    VarkaEmitOptions options = VarkaColumnarToRowExec$.MODULE$.currentEmitOptions();
    if (condition) {
      return VarkaExpressionCompiler.explainPredicate(VarkaHarnessPlans.condition(sql, columns),
              columns, options, VarkaAdmission.NO_HOST_REFUSAL).stream()
          .flatMap(s -> s.decline().stream()).map(d -> d.reason()).findFirst();
    }
    Seq<NamedExpression> list = VarkaHarnessPlans.projection(sql, columns);
    return VarkaExpressionCompiler.declines(list, columns, options).values().stream()
        .map(d -> d.reason()).findFirst();
  }

  @Test
  @DisplayName("a null test of the cast, a comparison and the cast in a choice fuse where those of "
      + "an INT's cast do, decline for the same reasons elsewhere, and answer as Spark does")
  void nullTestAndChoice() {
    var months = new ArrayList<Integer>(List.of(0, 1, -1, 11, -11, 12, -12, 23, 99_999, -99_999));
    months.add(null);
    int fused = 0;
    SQLConf conf = conf(true, 10_000);
    for (Target to : List.of(new Target(10, 2), new Target(18, 2), new Target(20, 5))) {
      String cast = Mode.ANSI.cast(to);
      String zero = "CAST(0 AS " + to.sql() + ")";
      for (String sql : List.of("CASE WHEN m IS NULL THEN " + zero + " ELSE " + cast + " END",
          "coalesce(" + cast + ", " + zero + ")", "greatest(" + cast + ", " + zero + ")",
          cast + " IS NULL", cast + " IS NOT NULL", cast + " > " + zero)) {
        boolean condition = sql.startsWith("CAST");
        for (Range range : RANGES) {
          String context = sql + " of " + range.sql();
          var fixture = fixture(range.sql(), months);
          boolean fuses = VarkaCoverageHarnessSuite.withConf(conf, () -> {
            Optional<String> want = decline(sql, condition, fixture("INT", months).columns());
            assertEquals(want, decline(sql, condition, fixture.columns()), context);
            if (want.isPresent()) {
              return false;
            }
            Outcome outcome = condition
                ? VarkaExpressionHarness.filter(context,
                    VarkaHarnessPlans.condition(sql, fixture.columns()), fixture, conf)
                : VarkaExpressionHarness.projection(context,
                    VarkaHarnessPlans.projection(sql, fixture.columns()), fixture, conf);
            assertTrue(outcome.ok(), String.join("\n", outcome.findings));
            assertTrue(outcome.served(), context + ": " + outcome.batches);
            return true;
          });
          fused += fuses ? 1 : 0;
        }
      }
    }
    assertTrue(fused > 0, "no form fused");
  }
}
