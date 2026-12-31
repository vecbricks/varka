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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaIntervalCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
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
 * The casts of a decimal to an interval and of a day-time interval to a decimal, each kernel held
 * to Spark's own cast, interpreted and generated ({@link VarkaExpressionHarness}). A row to a
 * batch shows which rows a kernel declines: those Spark raises on, under LEGACY as under ANSI,
 * and those past a bound of the lowering's own, which the row path answers. {@code try_cast} is
 * null where Spark raises.
 */
@VarkaSuite
public final class VarkaDecimalIntervalCastSuite {

  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final long BOUND = 1L << 52;

  /** How a cast is written and the ANSI setting it runs under. */
  private enum Mode {
    LEGACY("CAST", false), ANSI("CAST", true), TRY("try_cast", true);

    private final String function;
    private final boolean ansi;

    Mode(String function, boolean ansi) {
      this.function = function;
      this.ansi = ansi;
    }
  }

  /** What Spark and the kernel do with a value: Spark raises on it, the kernel's own bound. */
  private record Fate(boolean raises, boolean past) {}

  /** An interval type and its end field's unit, in months or in microseconds. */
  private record Interval(String sql, long unit, boolean months) {}

  private static final List<Interval> DAY_TIMES = List.of(
      new Interval("INTERVAL DAY", DateTimeConstants.MICROS_PER_DAY, false),
      new Interval("INTERVAL DAY TO HOUR", DateTimeConstants.MICROS_PER_HOUR, false),
      new Interval("INTERVAL MINUTE", DateTimeConstants.MICROS_PER_MINUTE, false),
      new Interval("INTERVAL SECOND", DateTimeConstants.MICROS_PER_SECOND, false),
      new Interval("INTERVAL DAY TO SECOND", DateTimeConstants.MICROS_PER_SECOND, false));

  private static final List<Interval> YEAR_MONTHS = List.of(
      new Interval("INTERVAL YEAR", 12, true), new Interval("INTERVAL YEAR TO MONTH", 1, true));

  @BeforeAll
  static void matrixOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(
        VarkaMatrixRuns.credited(VarkaMatrixRuns.BASE));
  }

  @AfterAll
  static void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  private static Outcome run(String cast, String from, List<Object> values, int batchRows,
      boolean ansi) {
    var rows = new ArrayList<Object[]>();
    for (Object v : values) {
      rows.add(new Object[] {rows.size(), v});
    }
    var fixture = VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS " + from + ")) AS v(rid, x)", rows).fixture();
    SQLConf conf = VarkaCoverageHarnessSuite.conf(ansi);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    String context = cast + " of " + from + ", ansi " + ansi;
    Outcome outcome = VarkaCoverageHarnessSuite.withConf(conf, () ->
        VarkaExpressionHarness.projection(context,
            VarkaHarnessPlans.projection(cast, fixture.columns()), fixture, conf,
            Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  /** Runs the cast in the three modes, a value to a batch and then the served ones together. */
  private static void check(String from, String to, List<Object> values,
      Function<Object, Fate> fates) {
    for (Mode mode : Mode.values()) {
      String cast = mode.function + "(x AS " + to + ")";
      Outcome outcome = run(cast, from, values, 1, mode.ansi);
      assertEquals(values.size(), outcome.batches.size());
      var served = new ArrayList<Object>();
      long raised = 0;
      for (Batch batch : outcome.batches) {
        Object v = values.get(batch.start());
        Fate fate = fates.apply(v);
        boolean raises = mode != Mode.TRY && fate.raises();
        raised += raises ? 1 : 0;
        boolean want = !raises && !fate.past();
        assertEquals(want, batch.status() == Batch.ANSWERED,
            mode + " " + cast + " of " + from + " " + v + ": status " + batch.status());
        if (want) {
          served.add(v);
          if (served.size() % 5 == 0) {
            served.add(null);
          }
        }
      }
      assertTrue(served.size() > 1, cast + " of " + from + ": no value is served");
      assertEquals(raised, outcome.sparkRaised, cast + " of " + from);
      assertTrue(run(cast, from, served, 10_000, mode.ansi).served(), cast + " of " + from);
    }
  }

  @Test
  @DisplayName("a decimal casts to every interval as Spark does in the three modes: half away from "
      + "zero, a value past the target raising under LEGACY as under ANSI and null in try_cast")
  void toIntervals() {
    int[][] types = {{9, 2}, {9, 4}, {10, 10}, {18, 0}, {18, 2}, {18, 6}, {18, 7}, {18, 8},
        {18, 9}, {18, 14}};
    var targets = new ArrayList<Interval>(DAY_TIMES);
    targets.addAll(YEAR_MONTHS);
    var rnd = new Random(1032);
    int checked = 0;
    for (Interval to : targets) {
      for (int[] t : types) {
        int p = t[0];
        int s = t[1];
        long[] f = VarkaIntervalCompiler.unitFraction(to.unit(), s);
        BigInteger a = BigInteger.valueOf(f[0]);
        long b = f[1];
        long digits = Decimal.POW_10()[p] - 1;
        boolean oneDivision = BigInteger.valueOf(digits).multiply(a)
            .add(BigInteger.valueOf(b >> 1)).compareTo(BigInteger.valueOf(BOUND)) < 0;
        if (b > 1 && !oneDivision && DateTimeConstants.MICROS_PER_DAY % b != 0) {
          continue;
        }
        BigInteger greatest =
            to.months() ? BigInteger.valueOf(Integer.MAX_VALUE) : LONG_MAX;
        BigInteger least = greatest.negate().subtract(BigInteger.ONE);
        // The least and the greatest value, each side of the last that fits and of some halves.
        var unscaled = new ArrayList<Long>(List.of(0L, 1L, digits, digits - 1));
        BigInteger last = greatest.multiply(BigInteger.valueOf(b)).divide(a);
        for (long k = -2; k <= 2; k++) {
          unscaled.add(last.add(BigInteger.valueOf(k)).min(BigInteger.valueOf(digits))
              .longValue());
        }
        for (long k = 0; k < 6; k++) {
          long half = (2 * k + 1) * b / (2 * f[0]);
          unscaled.add(half);
          unscaled.add(half + 1);
        }
        for (int k = 0; k < 20; k++) {
          unscaled.add(rnd.nextLong(digits) / Decimal.POW_10()[rnd.nextInt(p)]);
        }
        var values = new ArrayList<Object>();
        for (long v : unscaled) {
          if (v <= digits) {
            values.add(Decimal.apply(v, p, s));
            values.add(Decimal.apply(-v, p, s));
          }
        }
        check("DECIMAL(" + p + ", " + s + ")", to.sql(), values, x -> {
          BigDecimal v = ((Decimal) x).toJavaBigDecimal();
          BigInteger units = v.multiply(BigDecimal.valueOf(to.unit()))
              .setScale(0, RoundingMode.HALF_UP).unscaledValue();
          boolean raises = units.compareTo(least) < 0 || units.compareTo(greatest) > 0;
          boolean past = b > 1 && !oneDivision
              && v.unscaledValue().abs().multiply(a).compareTo(LONG_MAX) > 0;
          return new Fate(raises, past);
        });
        checked++;
      }
    }
    assertTrue(checked > 50, checked + " casts fused");
  }

  @Test
  @DisplayName("a day-time interval casts to a decimal as Spark does in the three modes: its whole "
      + "units, or its seconds with six digits rounded half up, past the digits raising under "
      + "LEGACY as under ANSI and null in try_cast")
  void fromDayTimes() {
    int[][] types = {{10, 2}, {18, 6}, {18, 0}, {18, 5}, {18, 8}, {9, 9}, {5, 0}, {38, 6},
        {38, 10}, {30, 4}};
    var rnd = new Random(1033);
    for (Interval from : DAY_TIMES) {
      boolean seconds = from.unit() == DateTimeConstants.MICROS_PER_SECOND;
      boolean guarded = !seconds && from.unit() != DateTimeConstants.MICROS_PER_DAY;
      for (int[] t : types) {
        int p = t[0];
        int s = t[1];
        // A pair of seconds keeps every digit or declines.
        if (seconds && p > 18 && s < 6) {
          continue;
        }
        BigInteger digits = BigInteger.TEN.pow(p);
        // The last interval that fits, and the bounds of the two divisions.
        BigInteger last = BigInteger.TEN.pow(p - s).multiply(BigInteger.valueOf(from.unit()));
        var micros = new ArrayList<Long>(List.of(0L, 1L, 499_999L, 500_000L, 1_500_000L, 5L, 50L,
            from.unit() - 1, from.unit(), BOUND - 1, BOUND, Long.MAX_VALUE, Long.MAX_VALUE - 1));
        for (long k = -1; k <= 1; k++) {
          micros.add(last.add(BigInteger.valueOf(k)).min(LONG_MAX).longValue());
        }
        for (int k = 0; k < 20; k++) {
          micros.add(rnd.nextLong(Long.MAX_VALUE) >> rnd.nextInt(60));
        }
        var values = new ArrayList<Object>(List.of(Long.MIN_VALUE));
        for (long x : micros) {
          values.add(x);
          values.add(-x);
        }
        check(from.sql(), "DECIMAL(" + p + ", " + s + ")", values, v -> {
          long x = (Long) v;
          BigDecimal units = seconds ? BigDecimal.valueOf(x, 6)
              : BigDecimal.valueOf(x / from.unit());
          BigInteger unscaled = units.setScale(s, RoundingMode.HALF_UP).unscaledValue();
          // The magnitude moved by the half that rounds it, under 2^52 once shifted.
          int k = 6 - s;
          boolean past = guarded ? x <= -BOUND || x >= BOUND
              : seconds && k > 0 && BigInteger.valueOf(x).abs()
                  .add(BigInteger.valueOf(Decimal.POW_10()[k] / 2))
                  .compareTo(BigInteger.valueOf(BOUND << k)) >= 0;
          return new Fate(unscaled.abs().compareTo(digits) >= 0, past);
        });
      }
    }
  }
}
