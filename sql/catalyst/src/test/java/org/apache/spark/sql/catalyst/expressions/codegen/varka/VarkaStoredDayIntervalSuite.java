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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.DateAdd;
import org.apache.spark.sql.catalyst.expressions.DateSub;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalDays;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.internal.SQLConf$;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;

/**
 * {@code d + dt} over a stored {@code INTERVAL DAY} column: the date arm reads the column as its
 * day offset, {@code IntervalUtils.getDays}, the microseconds divided by a day toward zero. The
 * column is a long of microseconds that need not be whole days, so the batches here hold the
 * boundaries of that division, raw, which no SQL literal of the type can write. Every answer is
 * compared with Spark's, under both ANSI modes, and a sum that leaves INT declines the batch,
 * where Spark raises DATETIME_OVERFLOW.
 *
 * <p>In its own JVM: each kernel reads an int column and a long one, whose int species is the long
 * species' width beside the int lane's own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaStoredDayIntervalSuite {

  private static final long DAY = DateTimeConstants.MICROS_PER_DAY;

  /** The microseconds at the edges of the division: its ends, a day and one short of it, one. */
  private static final long[] MICROS = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -365 * DAY,
      -DAY - 1, -DAY, -DAY + 1, -1, 0, 1, DAY - 1, DAY, DAY + 1, 2 * DAY - 1, 365 * DAY,
      Long.MAX_VALUE - 1, Long.MAX_VALUE};

  /** Epoch days a calendar field answers for, with leap days and the eve of the epoch. */
  private static final long[] DAYS = {-25567, -1, 0, 19782, 19783, 2932896};

  private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();

  private final Attribute d = VarkaSqlResolve.column("d", DataTypes.DateType);
  private final Attribute iv = VarkaSqlResolve.column("iv",
      new DayTimeIntervalType(DayTimeIntervalType.DAY(), DayTimeIntervalType.DAY()));
  private final List<Attribute> columns = List.of(d, iv);

  /** {@code sql} resolved over the columns, ANSI on or off. */
  private Expression resolve(String sql, boolean ansi) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
    var cols = CollectionConverters.asScala(columns).toSeq();
    return SQLConf$.MODULE$.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, cols));
  }

  private Optional<CompiledVarkaProjection> compile(Expression e) {
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(),
        CollectionConverters.asScala(columns).toSeq(), VarkaMatrixRuns.BASE);
  }

  private CompiledVarkaProjection compiled(Expression e) {
    return compile(e).orElseThrow(() -> new AssertionError(e.sql() + " declines"));
  }

  @Test
  @DisplayName("d + dt and dt + d are one checked difference over "
      + "the negated day quotient, in both modes")
  void trees() {
    for (boolean ansi : new boolean[] {false, true}) {
      for (String sql : List.of("d + iv", "iv + d")) {
        VarkaVectorIR root = compiled(resolve(sql, ansi)).outputs().get(0);
        if (!(root instanceof IntArith a) || a.op() != IntOp.SUB || a.mode() != Overflow.FAIL
            || !(a.right() instanceof IntNeg n) || n.mode() != Overflow.WRAP
            || !(n.child() instanceof NarrowLane)) {
          fail(sql + " (ANSI " + ansi + ") compiles to " + root);
        }
      }
      // The subtraction is the analyzer's own negation of the same quotient.
      VarkaVectorIR minus = compiled(resolve("d - iv", ansi)).outputs().get(0);
      assertTrue(minus instanceof IntArith a && a.op() == IntOp.ADD
          && a.right() instanceof IntNeg, "d - iv compiles to " + minus);
    }
    assertTrue(compile(resolve("try_add(d, iv)", true)).isEmpty(), "try_add fused");
    // `date_add(d, extract(DAY FROM dt))` as the optimizer hands it over, `Extract` replaced, is
    // the same expression over a column of any day-time end field; `date_sub` of it declines.
    Attribute wide = VarkaSqlResolve.column("dt", new DayTimeIntervalType(
        DayTimeIntervalType.DAY(), DayTimeIntervalType.SECOND()));
    Expression days = new ExtractANSIIntervalDays(wide);
    var withWide = CollectionConverters.asScala(List.of(d, wide)).toSeq();
    for (Expression shift : List.of(new DateAdd(d, days, false), new DateSub(d, days, false))) {
      boolean fused = VarkaExpressionCompiler.compile(
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(shift, "c"))).toSeq(),
          withWide, VarkaMatrixRuns.BASE).isPresent();
      assertEquals(shift instanceof DateAdd, fused, shift.sql());
    }
  }

  @Test
  @DisplayName("the kernels answer as Spark does at the edges of the day division, with a null on "
      + "either side, at both widths and in both modes")
  void answersAsSpark() {
    var rows = new ArrayList<long[]>();
    for (long day : DAYS) {
      for (long micros : MICROS) {
        rows.add(new long[] {day, micros});
      }
    }
    for (boolean ansi : new boolean[] {false, true}) {
      for (String sql : List.of("d + iv", "iv + d", "d - iv")) {
        for (int lanes : new int[] {0, 2}) {
          assertTrue(answers(resolve(sql, ansi), lanes, rows), sql + " declined");
        }
      }
    }
    // Under a calendar field the moved day must stay where the field decomposes exactly, so the
    // counts here are within a thousand days.
    var near = new ArrayList<long[]>();
    for (long day : new long[] {-25567, -1, 0, 19782}) {
      for (long micros : new long[] {-1000 * DAY, -DAY - 1, -DAY + 1, -1, 0, 1, DAY - 1,
          DAY, 1000 * DAY}) {
        near.add(new long[] {day, micros});
      }
    }
    for (String sql : List.of("year(d + iv)", "dayofweek(d + iv)")) {
      assertTrue(answers(resolve(sql, true), 0, near), sql + " declined");
    }
  }

  @Test
  @DisplayName("a calendar field of a day moved past the calendar range declines the batch")
  void pastCalendarRange() {
    assertFalse(answers(resolve("year(d + iv)", true), 0,
        List.of(new long[] {0, 100_000_000 * DAY})), "a day past the calendar range answered");
  }

  @Test
  @DisplayName("a sum past INT declines the batch, where Spark raises, and the last inside it "
      + "answers")
  void pastInt() {
    long max = Integer.MAX_VALUE;
    long min = Integer.MIN_VALUE;
    for (boolean ansi : new boolean[] {false, true}) {
      Expression plus = resolve("d + iv", ansi);
      assertTrue(answers(plus, 0, List.of(new long[] {max, DAY - 1}, new long[] {max, -DAY})));
      assertTrue(answers(plus, 0, List.of(new long[] {min, -DAY + 1}, new long[] {min, DAY})));
      assertFalse(answers(plus, 0, List.of(new long[] {max, DAY})), "past the top");
      assertFalse(answers(plus, 0, List.of(new long[] {min, -DAY})), "past the bottom");
      Expression minus = resolve("d - iv", ansi);
      assertFalse(answers(minus, 0, List.of(new long[] {max, -DAY})), "past the top by minus");
      assertFalse(answers(minus, 0, List.of(new long[] {min, DAY})), "past the bottom by minus");
    }
  }

  /**
   * Whether the kernel of {@code e} answers a batch of {@code rows}, each a day and a count of
   * microseconds, every row compared with Spark, beside a row null in each column and one null in
   * both; false when it declines the batch.
   */
  private boolean answers(Expression e, int lanes, List<long[]> rows) {
    CompiledVarkaProjection plan = compiled(e);
    assertEquals(2, plan.inputOrdinals().size(), e.sql());
    String className = "org.apache.spark.sql.varka.execution.VarkaStoredDayInterval"
        + CLASS_COUNTER.incrementAndGet();
    byte[] bytes = VarkaLoopEmitter.emit(className, plan.outputs(), 2, plan.numLiterals(), null,
        null, lanes == 0 ? VarkaMatrixRuns.BASE : VarkaMatrixRuns.BASE.withLanesOverride(lanes));
    int n = rows.size() + 3;
    var data = new long[2][n];
    var nulls = new boolean[2][n];
    var inputs = new ArrayList<Attribute>();
    for (int c = 0; c < 2; c++) {
      int ordinal = plan.inputOrdinals().get(c);
      inputs.add(columns.get(ordinal));
      for (int r = 0; r < n; r++) {
        data[c][r] = rows.get(r % rows.size())[ordinal];
      }
    }
    nulls[0][n - 3] = true;
    nulls[1][n - 2] = true;
    nulls[0][n - 1] = true;
    nulls[1][n - 1] = true;
    var oracle = new VarkaSparkOracle(CollectionConverters.asScala(List.of(e)).toSeq(),
        CollectionConverters.asScala(inputs).toSeq());
    return VarkaKernelChecks.runAndCompareLong(className + " " + e.sql(), className, bytes,
        plan.outputs(), 2,
        plan.longLiterals().stream().mapToLong(Long::longValue).toArray(),
        plan.literals().stream().mapToInt(Integer::intValue).toArray(),
        new LongBatch(n, nulls, data, false), true, sparkAnswers(oracle));
  }

  private static SparkAnswers sparkAnswers(VarkaSparkOracle oracle) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        var row = new ArrayList<Option<Object>>();
        for (int c = 0; c < values.length; c++) {
          row.add(isNull[c] ? Option.empty() : Option.apply((Object) values[c]));
        }
        VarkaSparkOracle.Answer a = oracle.answer(output,
            CollectionConverters.asScala(row).toList());
        if (a instanceof VarkaSparkOracle.Value v) {
          return new VarkaKernelChecks.Answer.Value(v.v());
        }
        return a instanceof VarkaSparkOracle.Raised r
            ? new VarkaKernelChecks.Answer.Raised(r.e())
            : new VarkaKernelChecks.Answer.Null();
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }
}
