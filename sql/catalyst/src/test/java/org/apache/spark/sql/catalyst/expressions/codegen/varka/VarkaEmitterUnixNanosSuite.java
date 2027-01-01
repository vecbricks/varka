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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.SparkArithmeticException;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.UnixNanos;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.InterleaveDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The two words of {@code unix_nanos}, a {@code DECIMAL(21, 0)}, against Spark's own evaluation at
 * two, four and eight long lanes, and that a kernel answers no batch on which Spark raises. In a
 * JVM of its own, for the several species.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterUnixNanosSuite {

  private static final int[] WIDTHS = {2, 4, 8};

  /** The first count of microseconds whose nanoseconds have 22 digits. */
  private static final long PAST = 1_000_000_000_000_000_000L;

  /**
   * The microseconds of the values: the ends of the range and each side of the epoch, a value of
   * 2021, and on each side of every multiple of 2^64 nanoseconds in the range, where the sum of
   * the low words carries for some nanoseconds within the microsecond and not for others.
   */
  private static List<Long> micros() {
    var values = new TreeSet<Long>(List.of(
        1 - PAST, 2 - PAST, -1L, 0L, 1L, 1_615_716_000_000_000L, PAST - 2, PAST - 1));
    BigInteger word = BigInteger.ONE.shiftLeft(64);
    for (long k = -54; k <= 54; k++) {
      long near = word.multiply(BigInteger.valueOf(k)).divide(BigInteger.valueOf(1000)).longValue();
      values.addAll(List.of(near - 1, near, near + 1));
    }
    return List.copyOf(values);
  }

  private static List<TimestampNanosVal> values(List<Long> micros) {
    var values = new ArrayList<TimestampNanosVal>();
    for (long m : micros) {
      for (int nanos : new int[] {0, 1, 383, 384, 385, 616, 617, 998, 999}) {
        values.add(TimestampNanosVal.fromParts(m, (short) nanos));
      }
    }
    return values;
  }

  /** Spark's {@code unix_nanos} of {@code v}, which raises past 21 digits. */
  private static BigInteger spark(TimestampNanosVal v, DataType type) {
    var bound = new UnixNanos(new BoundReference(0, type, true));
    return ((Decimal) bound.eval(new GenericInternalRow(new Object[] {v})))
        .toJavaBigDecimal().unscaledValue();
  }

  private static CompiledVarkaProjection compiled(DataType type, VarkaEmitOptions options) {
    var column = VarkaSqlResolve.column("t", type);
    return VarkaExpressionCompiler.compile(CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(new UnixNanos(column), "o"))).toSeq(),
        CollectionConverters.asScala(List.<Attribute>of(column)).toSeq(), options).orElseThrow();
  }

  /** The two words as two long outputs, which the reference and the harness read. */
  private static List<VarkaVectorIR> words(CompiledVarkaProjection plan) {
    var stored = (InterleaveDecimal) plan.outputs().getFirst();
    return List.of(stored.lo(), stored.hi());
  }

  private static long[] longs(CompiledVarkaProjection plan) {
    return plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
  }

  /** Word {@code output} of {@code v}: its low 64 bits, or those above them. */
  private static long word(BigInteger v, int output) {
    return v.shiftRight(output * Long.SIZE).longValue();
  }

  private static VarkaKernelChecks.SparkAnswers answers(DataType type) {
    return new VarkaKernelChecks.SparkAnswers() {
      @Override public VarkaKernelChecks.Answer answer(int output, long[] row, boolean[] isNull) {
        return isNull[0] ? new VarkaKernelChecks.Answer.Null()
            : new VarkaKernelChecks.Answer.Value(word(
                spark(TimestampNanosVal.fromParts(row[0], (short) row[1]), type), output));
      }

      @Override public String sql(int output) {
        return (output == 0 ? "the low" : "the high") + " word of unix_nanos(t)";
      }
    };
  }

  /** A batch of {@code rows}, every {@code n}th null, or none where {@code n} is 0. */
  private static VarkaKernelChecks.LongBatch batch(List<TimestampNanosVal> rows, int n) {
    var nulls = new boolean[2][rows.size()];
    var data = new long[2][rows.size()];
    for (int i = 0; i < rows.size(); i++) {
      nulls[0][i] = n != 0 && i % n == n - 1;
      nulls[1][i] = nulls[0][i];
      data[0][i] = rows.get(i).epochMicros;
      data[1][i] = rows.get(i).nanosWithinMicro;
    }
    return new VarkaKernelChecks.LongBatch(rows.size(), nulls, data, false);
  }

  @Test
  @DisplayName("both words are Spark's over the range, at every carry out of the low word")
  void everyCarry() {
    var rows = values(micros());
    for (DataType type : List.<DataType>of(
        new TimestampNTZNanosType(9), new TimestampLTZNanosType(9))) {
      for (int lanes : WIDTHS) {
        var options = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(lanes);
        var plan = compiled(type, options);
        var emitted = VarkaEmitterFixtures.emit(words(plan), 2, plan.numLiterals(), options);
        for (int length : new int[] {rows.size(), 7}) {
          for (int nullEvery : new int[] {0, 3, 1}) {
            VarkaKernelChecks.runAndCompareMixed("unix_nanos at " + lanes + " long lanes, length "
                + length + ", a null every " + nullEvery, emitted.className(), emitted.bytes(),
                words(plan), 2, new int[0], longs(plan), batch(rows.subList(0, length), nullEvery),
                false, answers(type));
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a batch with a value past 21 digits is declined, and Spark raises on that value")
  void pastTheRange() {
    var type = new TimestampNTZNanosType(9);
    var options = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(4);
    var plan = compiled(type, options);
    var emitted = VarkaEmitterFixtures.emit(words(plan), 2, plan.numLiterals(), options);
    for (var v : values(List.of(PAST, -PAST, -PAST - 1, Long.MIN_VALUE, Long.MAX_VALUE))) {
      if (v.epochMicros == -PAST && v.nanosWithinMicro > 0) {
        // The one microsecond that the guard gives to the row engine though Spark answers it.
        assertEquals(21, spark(v, type).negate().toString().length());
      } else {
        assertThrows(SparkArithmeticException.class, () -> spark(v, type));
      }
      var rows = new ArrayList<>(values(List.of(0L, 1L)));
      rows.set(5, v);
      assertTrue(0 != VarkaKernelChecks.runAndCompareMixedStatus("unix_nanos of " + v,
          emitted.className(), emitted.bytes(), words(plan), 2, new int[0], longs(plan),
          batch(rows, 0), true), v.toString());
      // Under a null the value is nobody's: row 5 is the one that is null. The harness runs the
      // values again with no null, which declines, and answers for the first run.
      assertTrue(VarkaKernelChecks.runAndCompareMixed("unix_nanos of a null " + v,
          emitted.className(), emitted.bytes(), words(plan), 2, new int[0], longs(plan),
          batch(rows, 6), true, null), v.toString());
    }
  }

  @Test
  @DisplayName("the values tell a high word without the carry of the low one")
  void plantedFault() {
    var type = new TimestampNTZNanosType(9);
    var plan = compiled(type, VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(4));
    var high = (IntArith) words(plan).get(1);
    assertEquals(0L, wrong(high, plan, type));
    assertTrue(wrong(high.left(), plan, type) > 0);
  }

  private static long wrong(VarkaVectorIR high, CompiledVarkaProjection plan, DataType type) {
    return values(micros()).stream().filter(v -> VarkaReference.mixedValue(high,
        new long[] {v.epochMicros, v.nanosWithinMicro}, new boolean[2], new int[0], longs(plan))
        .getAsLong() != word(spark(v, type), 1)).count();
  }
}
