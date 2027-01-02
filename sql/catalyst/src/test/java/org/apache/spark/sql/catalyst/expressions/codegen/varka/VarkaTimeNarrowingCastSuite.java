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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.internal.SQLConf$;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.TimeType;

/**
 * The cast of a {@code TIME} to a lower precision (VARKA-873): a quotient by a power of ten and a
 * product, which no value and no mode can fail. Each kernel is run over a column of the source
 * precision, so of multiples of its unit, and held to Spark's evaluation of the cast and to
 * {@code t - t % unit}.
 *
 * <p>In its own JVM: the kernels run at the default lane count, at 128 and at 512 bits.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTimeNarrowingCastSuite {

  private static final long DAY = DateTimeConstants.NANOS_PER_DAY;

  /** The long lane's counts the casts run at: the default, and 128 and 512 bits. */
  private static final int[] LANES = {0, 2, 8};

  private static final int DRAWN = 200;

  /** The nanoseconds of one unit of the last digit of a {@code TIME(precision)}. */
  private static long unit(int precision) {
    return Decimal.POW_10()[TimeType.NANOS_PRECISION() - precision];
  }

  /** {@code sql} resolved over {@code column}, ANSI on or off. */
  private static Expression resolve(String sql, Attribute column, boolean ansi) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
    var cols = CollectionConverters.asScala(List.of(column)).toSeq();
    return SQLConf$.MODULE$.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, cols));
  }

  /** The three spellings of the cast, one per evaluation mode, resolved. */
  private static List<Expression> modes(Attribute column, int to) {
    String target = "(" + column.name() + " AS TIME(" + to + "))";
    return List.of(resolve("CAST" + target, column, false),
        resolve("CAST" + target, column, true), resolve("try_cast" + target, column, true));
  }

  private static CompiledVarkaProjection compile(Expression cast, Attribute column) {
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(cast, "c"))).toSeq(),
        CollectionConverters.asScala(List.of(column)).toSeq(), VarkaMatrixRuns.BASE)
        .orElseThrow(() -> new AssertionError(cast.sql() + " declines"));
  }

  /**
   * The times a {@code TIME(from)} column can hold at the edges of the cast to
   * {@code TIME(to)}: midnight, the day's last value, the values about the first multiples of
   * each coarser unit and about its last one in the day, and drawn ones.
   */
  private static long[] times(int from, int to) {
    long step = unit(from);
    var values = new TreeSet<Long>(List.of(0L, DAY - step));
    for (int p = to; p < from; p++) {
      long unit = unit(p);
      for (long whole : new long[] {unit, 2 * unit, DAY / 2, DAY - unit}) {
        values.addAll(List.of(whole - step, whole, whole + step));
      }
    }
    values.removeIf(v -> v < 0 || v >= DAY);
    var random = new Random(873L * 100 + from * 10L + to);
    for (int i = 0; i < DRAWN; i++) {
      values.add(random.nextLong(DAY / step) * step);
    }
    return values.stream().mapToLong(Long::longValue).toArray();
  }

  /**
   * Each value once live and once null, so both bodies and a null lane run, and the first value
   * live again: an odd count, so each lane count leaves a last vector that is not full and holds a
   * live row.
   */
  private static LongBatch halfNull(long[] values) {
    int n = values.length * 2 + 1;
    var data = new long[1][n];
    var nulls = new boolean[1][n];
    for (int i = 0; i < n; i++) {
      data[0][i] = values[i / 2 % values.length];
      nulls[0][i] = i % 2 == 1;
    }
    return new LongBatch(n, nulls, data, false);
  }

  private static LongBatch allNull(long[] values) {
    var nulls = new boolean[1][values.length];
    Arrays.fill(nulls[0], true);
    return new LongBatch(values.length, nulls, new long[][] {values}, false);
  }

  /** Spark's evaluation of {@code cast}, which must also be {@code t - t % unit}. */
  private static SparkAnswers answers(Expression cast, Attribute column, long unit) {
    var oracle = new VarkaSparkOracle(CollectionConverters.asScala(List.of(cast)).toSeq(),
        CollectionConverters.asScala(List.of(column)).toSeq());
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        if (isNull[0]) {
          return new VarkaKernelChecks.Answer.Null();
        }
        var row = CollectionConverters.asScala(
            List.of(Option.apply((Object) values[0]))).toList();
        long expected = values[0] - values[0] % unit;
        assertEquals(new VarkaSparkOracle.Value(expected), oracle.answer(output, row),
            cast.sql() + " in Spark at " + values[0]);
        return new VarkaKernelChecks.Answer.Value(expected);
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }

  @Test
  @DisplayName("a TIME of every precision cast to every lower one is rounded down as Spark does, "
      + "in the three modes, at three lane counts, and no batch is declined")
  void everyLowerPrecision() {
    int kernels = 0;
    for (int from = 1; from <= TimeType.NANOS_PRECISION(); from++) {
      Attribute column = VarkaSqlResolve.column("tm", new TimeType(from));
      for (int to = 0; to < from; to++) {
        long[] values = times(from, to);
        var trees = new ArrayList<List<VarkaVectorIR>>();
        for (Expression cast : modes(column, to)) {
          CompiledVarkaProjection plan = compile(cast, column);
          trees.add(plan.outputs());
          long[] literals = plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
          SparkAnswers spark = answers(cast, column, unit(to));
          for (int lanes : LANES) {
            String className = "org.apache.spark.sql.varka.execution.VarkaTimeNarrowing"
                + kernels++;
            byte[] bytes = VarkaLoopEmitter.emit(className, plan.outputs(),
                plan.inputOrdinals().size(), plan.numLiterals(), null, null, lanes == 0
                    ? VarkaMatrixRuns.BASE : VarkaMatrixRuns.BASE.withLanesOverride(lanes));
            for (LongBatch batch : List.of(halfNull(values), allNull(values))) {
              String where = cast.sql() + " of a TIME(" + from + ") at " + lanes + " long lanes";
              assertTrue(VarkaKernelChecks.runAndCompareLong(where, className, bytes,
                  plan.outputs(), 1, literals, batch, false, spark), where + " declined");
            }
          }
        }
        assertEquals(1, trees.stream().distinct().count(), "the modes of the cast of a TIME("
            + from + ") to a TIME(" + to + ") are one tree: " + trees);
      }
    }
    assertEquals(45 * 3 * LANES.length, kernels);
  }

  @Test
  @DisplayName("a cast to a TIME cast again to a lower precision is the one cast to the lower")
  void castOfCast() {
    Attribute ntz = VarkaSqlResolve.column("x", DataTypes.TimestampNTZType);
    Attribute time = VarkaSqlResolve.column("x", new TimeType(4));
    for (Attribute column : List.of(ntz, time)) {
      for (int middle : new int[] {4, 6, 9}) {
        var twice = compile(resolve(
            "CAST(CAST(x AS TIME(" + middle + ")) AS TIME(3))", column, true), column);
        var once = compile(resolve("CAST(x AS TIME(3))", column, true), column);
        assertEquals(once.outputs(), twice.outputs(), column.sql() + " through " + middle);
        assertEquals(once.longLiterals(), twice.longLiterals());
      }
    }
  }
}
