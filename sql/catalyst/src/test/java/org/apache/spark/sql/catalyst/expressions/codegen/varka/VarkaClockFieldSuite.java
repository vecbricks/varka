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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimeType;

/**
 * The fields of a clock as fractions of a turn, {@link ClockField} (VARKA-879), at two, four and
 * eight lanes: {@code java.time}'s answers, which {@link VarkaReference} takes, for the node over
 * the whole long and every second of four days; the calls it is made of; and Spark's answers for
 * the SQL functions, with {@link VarkaEmitOptions#clockTurns} on and off. {@code clock_turns.smt2}
 * proves the arithmetic for every count; this suite holds the emitted code to it.
 *
 * <p>In its own JVM: a field of a column has values of both lanes, and the suite runs three widths.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaClockFieldSuite {

  private static final int[] LANES = {2, 4, 8};

  private static final long NANOS_PER_DAY = 86_400_000_000_000L;

  private static final String CLASS_NAME =
      "org.apache.spark.sql.varka.execution.VarkaClockFieldKernel";

  private static List<VarkaVectorIR> field(VarkaClockTurn turn) {
    return List.of(new ClockField(new ColumnRef(0, LaneType.LONG), turn));
  }

  /** The counts in a second: microseconds of a timestamp, nanoseconds of a {@code TIME}. */
  private static long second(boolean anyLong) {
    return anyLong ? DateTimeConstants.MICROS_PER_SECOND : NANOS_PER_DAY / 86400;
  }

  /**
   * Where a wrong field shows: the boundaries of seconds, minutes, hours and days and their
   * neighbours near zero and near both ends, the ends, and a spread of magnitudes. A {@code TIME}'s
   * counts are within a day.
   */
  private static List<Long> edges(boolean anyLong) {
    long second = second(anyLong);
    long most = anyLong ? Long.MAX_VALUE : NANOS_PER_DAY - 1;
    long least = anyLong ? Long.MIN_VALUE : 0;
    var out = new TreeSet<Long>(List.of(least, least + 1, 0L, most - 1, most));
    for (long unit : new long[] {second, 60 * second, 3600 * second, 86400 * second}) {
      for (long n : new long[] {least / unit, least / unit + 1, -61, -60, -2, -1, 0, 1, 2, 23, 24,
          59, 60, most / unit - 1, most / unit}) {
        for (long by = -1; by <= 1; by++) {
          // The product is within a long; a neighbour past its end wraps to the other end.
          long v = n * unit + by;
          if (v >= least && v <= most) {
            out.add(v);
          }
        }
      }
    }
    var random = new Random(879);
    for (int i = 0; i < 2000; i++) {
      long v = random.nextLong() >> random.nextInt(Long.SIZE);
      out.add(anyLong ? v : Math.floorMod(v, NANOS_PER_DAY));
    }
    return List.copyOf(out);
  }

  /** The {@code values}, every seventh row null, with a value of the column's under the null. */
  private static LongBatch batch(List<Long> values) {
    int rows = values.size() + values.size() / 6;
    var data = new long[1][rows];
    var nulls = new boolean[1][rows];
    for (int i = 0, next = 0; i < rows; i++) {
      nulls[0][i] = i % 7 == 6;
      data[0][i] = nulls[0][i] ? values.get(0) : values.get(Math.min(next++, values.size() - 1));
    }
    return new LongBatch(rows, nulls, data, false);
  }

  @Test
  @DisplayName("each field is java.time's over the whole long, and over the day for a TIME")
  void fields() {
    for (VarkaClockTurn turn : VarkaClockTurn.values()) {
      compare(turn, edges(turn.anyLong()));
    }
  }

  @Test
  @DisplayName("each field is java.time's at the first and the last count of every second of the "
      + "two days before 1970 and the two after, and of a TIME's day")
  void everySecond() {
    for (VarkaClockTurn turn : VarkaClockTurn.values()) {
      long second = second(turn.anyLong());
      int from = turn.anyLong() ? -2 * 86400 : 0;
      int to = turn.anyLong() ? 2 * 86400 : 86400;
      var values = new ArrayList<Long>();
      for (int s = from; s < to; s++) {
        values.add(s * second);
        values.add(s * second + second - 1);
      }
      compare(turn, values);
    }
  }

  private static void compare(VarkaClockTurn turn, List<Long> values) {
    LongBatch batch = batch(values);
    for (int lanes : LANES) {
      var options = VarkaMatrixRuns.BASE.withLanesOverride(lanes);
      byte[] bytes =
          VarkaLoopEmitter.emit(CLASS_NAME, field(turn), 1, 0, null, null, options);
      assertTrue(VarkaKernelChecks.runAndCompareLong(turn + " at " + lanes + " lanes", CLASS_NAME,
          bytes, field(turn), 1, new long[0], batch, false, null), turn + " declined");
    }
  }

  @Test
  @DisplayName("the loop has the lane calls its weight says at every level, none on a mask, none a "
      + "compare and none a conversion")
  void structure() {
    for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 0, 1, 2, 3}) {
      for (VarkaClockTurn turn : VarkaClockTurn.values()) {
        byte[] bytes = VarkaLoopEmitter.emit(CLASS_NAME, field(turn), 1, 0, null, null,
            VarkaMatrixRuns.BASE.withUseAVX(level));
        String where = turn + " at useAVX " + level;
        int calls = 0;
        for (String owner : List.of("LongVector", "DoubleVector", "Vector")) {
          calls += VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
              "jdk.incubator.vector." + owner,
              List.of("fromMemorySegment", "intoMemorySegment", "broadcast"));
          for (String name : List.of("compare", "blend", "convertShape", "castShape", "div")) {
            assertFalse(VarkaEmitterTestSupport.invokedNames(bytes,
                "jdk.incubator.vector." + owner).contains(name), where + " calls " + name);
          }
        }
        assertEquals(0, VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
            "jdk.incubator.vector.VectorMask", List.of()), where);
        // The count leaves every broadcast out: one for each product of longs.
        int products = turn.anyLong() ? 2 : 1;
        assertEquals(VarkaClockLowering.laneCalls(turn) - products, calls, where);
      }
    }
  }

  private static scala.collection.immutable.Seq<Attribute> columns(Attribute column) {
    return CollectionConverters.asScala(List.of(column)).toSeq();
  }

  private static boolean holdsField(VarkaVectorIR node) {
    return node instanceof ClockField
        || Arrays.stream(VarkaVectorIR.childrenOf(node)).anyMatch(VarkaClockFieldSuite::holdsField);
  }

  @Test
  @DisplayName("hour, minute and second of a TIMESTAMP_NTZ are Spark's over the whole long, as "
      + "fractions of a turn and as divisions")
  void timestampsAreSparks() {
    sparkAnswers(DataTypes.TimestampNTZType, edges(true), List.of("hour(v)", "minute(v)",
        "second(v)", "hour(v) + minute(v)"));
  }

  @Test
  @DisplayName("minute and second of a TIME are Spark's over the day, as fractions of a turn and "
      + "as divisions")
  void timesAreSparks() {
    sparkAnswers(new TimeType(TimeType.NANOS_PRECISION()), edges(false),
        List.of("minute(v)", "second(v)", "minute(v) + second(v)"));
  }

  private static void sparkAnswers(DataType type, List<Long> values, List<String> functions) {
    Attribute column = VarkaSqlResolve.column("v", type);
    LongBatch batch = batch(values);
    for (String sql : functions) {
      Expression e = VarkaSqlResolve.parse(sql, columns(column));
      var oracle = new VarkaSparkOracle(
          CollectionConverters.asScala(List.of(e)).toSeq(), columns(column));
      for (boolean turns : new boolean[] {true, false}) {
        for (int lanes : LANES) {
          var options = VarkaMatrixRuns.BASE.withClockTurns(turns).withLanesOverride(lanes);
          String where = sql + " at " + lanes + " lanes with clockTurns=" + turns;
          CompiledVarkaProjection plan = VarkaExpressionCompiler.compile(
              CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(),
              columns(column), options).orElseThrow(() -> new AssertionError(where + " declines"));
          assertEquals(turns, plan.outputs().stream().anyMatch(VarkaClockFieldSuite::holdsField),
              where);
          byte[] bytes = VarkaLoopEmitter.emit(CLASS_NAME, plan.outputs(), 1, plan.numLiterals(),
              null, null, options);
          assertTrue(VarkaKernelChecks.runAndCompareLong(where, CLASS_NAME, bytes, plan.outputs(),
              1, plan.longLiterals().stream().mapToLong(Long::longValue).toArray(),
              plan.literals().stream().mapToInt(Integer::intValue).toArray(), batch, false,
              answersOf(oracle)), where + " declined a batch; it cannot fail");
        }
      }
    }
  }

  private static SparkAnswers answersOf(VarkaSparkOracle oracle) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        Option<Object> value = isNull[0] ? Option.empty() : Option.apply((Object) values[0]);
        return switch (oracle.answer(output,
            CollectionConverters.asScala(List.of(value)).toList())) {
          case VarkaSparkOracle.Value v -> new VarkaKernelChecks.Answer.Value(v.v());
          case VarkaSparkOracle.Raised r -> new VarkaKernelChecks.Answer.Raised(r.e());
          default -> new VarkaKernelChecks.Answer.Null();
        };
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }
}
