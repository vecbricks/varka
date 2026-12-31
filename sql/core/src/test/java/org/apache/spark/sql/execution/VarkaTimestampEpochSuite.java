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

import static org.apache.spark.sql.execution.VarkaHarnessCases.Expect.DECLINES;
import static org.apache.spark.sql.execution.VarkaHarnessCases.Expect.SERVED;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.DoubleStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.execution.VarkaHarnessCases.Case;
import org.apache.spark.sql.execution.VarkaHarnessCases.Expect;
import org.apache.spark.sql.execution.VarkaHarnessCases.Part;
import org.apache.spark.sql.execution.VarkaHarnessCases.Shape;
import org.apache.spark.sql.execution.VarkaHarnessCases.Source;

/**
 * The conversions between a timestamp and a count since the epoch, and the hashes of a {@code
 * TIMESTAMP}, held to Spark's own expressions ({@link VarkaExpressionHarness}) at the ends of a
 * long, at instants before the epoch and at each side of the guards, with ANSI on and off: every
 * one of these answers, and raises, alike in both.
 */
@VarkaSuite
public final class VarkaTimestampEpochSuite {

  private static final long SECOND = DateTimeConstants.MICROS_PER_SECOND;
  private static final long MILLI = DateTimeConstants.MICROS_PER_MILLIS;

  /** The greatest double count of seconds whose microseconds the bounded conversion holds. */
  private static final double WINDOW = 2_251_799_813.0;

  /** {@code v} and its neighbours, but those past an end of the long. */
  private static void around(long v, TreeSet<Long> out) {
    for (long by = -2; by <= 2; by++) {
      if (by < 0 ? v >= Long.MIN_VALUE - by : v <= Long.MAX_VALUE - by) {
        out.add(v + by);
      }
    }
  }

  /**
   * The instants the floor division is cut at: zero, the long's ends, whole units on both sides of
   * the epoch and beside both ends, each power of two, where the high half steps among them, and a
   * spread of every magnitude.
   */
  private static List<Long> instants() {
    var out = new TreeSet<Long>();
    for (long v : new long[] {0, Long.MIN_VALUE, Long.MAX_VALUE}) {
      around(v, out);
    }
    for (long unit : new long[] {MILLI, SECOND}) {
      for (long n : new long[] {-3, -2, -1, 1, 2, 3, Long.MAX_VALUE / unit,
          Long.MIN_VALUE / unit}) {
        around(n * unit, out);
      }
    }
    for (int k = 0; k < Long.SIZE - 1; k++) {
      around(1L << k, out);
      around(-(1L << k), out);
    }
    var random = new Random(667);
    for (int n = 0; n < 2000; n++) {
      out.add(random.nextLong() >> random.nextInt(Long.SIZE));
    }
    return List.copyOf(out);
  }

  /** One column {@code v} of {@code type}, a null after every sixth value. */
  private static Source column(String type, Stream<?> values) {
    var rows = new ArrayList<Object[]>();
    values.forEach(v -> {
      rows.add(new Object[] {rows.size(), v});
      if (rows.size() % 7 == 6) {
        rows.add(new Object[] {rows.size(), null});
      }
    });
    rows.add(new Object[] {rows.size(), null});
    return VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS " + type + ")) AS v(rid, v)", rows);
  }

  private static Source longs(long... values) {
    return column("BIGINT", LongStream.of(values).boxed());
  }

  /** Checks each of {@code expressions} over {@code source}, with ANSI on and off. */
  private static void check(Source source, UnaryOperator<VarkaEmitOptions> options, Expect expect,
      String... expressions) {
    var shapes = Stream.of(expressions)
        .map(e -> new Shape("SELECT " + e + " AS o FROM t", expect)).toList();
    var parts = Stream.of(true, false)
        .map(ansi -> new Part(source, Optional.of(ansi), options, shapes)).toList();
    assertEquals(List.of(), VarkaHarnessCases.check(new Case("epoch", parts)));
  }

  @BeforeAll
  static void matrixOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaMatrixRuns.BASE);
  }

  @AfterAll
  static void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  @Test
  @DisplayName("unix_seconds, unix_millis and unix_micros round down over the whole long, for a "
      + "TIMESTAMP and a TIMESTAMP_NTZ, and no instant declines")
  void unitsOfAnInstant() {
    for (String type : List.of("TIMESTAMP", "TIMESTAMP_NTZ")) {
      check(column(type, instants().stream()), UnaryOperator.identity(), SERVED,
          "unix_seconds(v)", "unix_millis(v)", "unix_micros(v)");
    }
  }

  @Test
  @DisplayName("unix_seconds and unix_millis are the same with the long division that has no mask")
  void unitsWithNoMask() {
    for (String type : List.of("TIMESTAMP", "TIMESTAMP_NTZ")) {
      check(column(type, instants().stream()),
          o -> o.withLongDivide(VarkaEmitOptions.LongDivide.HALF_FIRST), SERVED,
          "unix_seconds(v)", "unix_millis(v)");
    }
  }

  @Test
  @DisplayName("hash and xxhash64 of a TIMESTAMP equal Spark's over the whole long")
  void hashes() {
    check(column("TIMESTAMP", instants().stream()), UnaryOperator.identity(), SERVED,
        "hash(v)", "xxhash64(v)");
  }

  @Test
  @DisplayName("timestamp_seconds and timestamp_millis serve a BIGINT count to the last one whose "
      + "microseconds a long holds, and decline the batch one past it, where Spark raises")
  void countsAtTheGuards() {
    for (long unit : new long[] {SECOND, MILLI}) {
      String function = unit == SECOND ? "timestamp_seconds(v)" : "timestamp_millis(v)";
      long bound = Long.MAX_VALUE / unit;
      check(longs(-bound, 1 - bound, -1, 0, 1, bound - 1, bound), UnaryOperator.identity(),
          SERVED, function);
      for (long past : new long[] {-bound - 1, bound + 1, Long.MIN_VALUE, Long.MAX_VALUE}) {
        check(longs(0, past, -1), UnaryOperator.identity(), DECLINES, function);
      }
    }
    check(longs(Long.MIN_VALUE, Long.MIN_VALUE + 1, -1, 0, 1, Long.MAX_VALUE),
        UnaryOperator.identity(), SERVED, "timestamp_micros(v)");
  }

  @Test
  @DisplayName("an INT count is served at both ends of its type")
  void intCounts() {
    check(column("INT", Stream.of(Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE)),
        UnaryOperator.identity(), SERVED,
        "timestamp_seconds(v)", "timestamp_millis(v)", "timestamp_micros(v)");
  }

  // Some options of the matrix leave a narrow column no load, and the kernel declines there.
  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a SMALLINT and a TINYINT count are served at both ends of their types")
  void narrowCounts() {
    String[] functions = {"timestamp_seconds(v)", "timestamp_millis(v)", "timestamp_micros(v)"};
    check(column("SMALLINT", Stream.of(Short.MIN_VALUE, (short) -1, (short) 0, Short.MAX_VALUE)),
        UnaryOperator.identity(), SERVED, functions);
    check(column("TINYINT", Stream.of(Byte.MIN_VALUE, (byte) -1, (byte) 0, Byte.MAX_VALUE)),
        UnaryOperator.identity(), SERVED, functions);
  }

  @Test
  @DisplayName("timestamp_seconds of a DOUBLE and a FLOAT drops the fraction of a microsecond "
      + "toward zero, is null for NaN and the infinities and saturates; the bounded conversion "
      + "declines a batch past its window")
  void floatingSeconds() {
    double[] inside = {0.0, -0.0, 1.5, -1.5, 0.0000019, -0.0000019, -0.0000001, 1e-300,
        Double.MIN_VALUE, 1615716000.123456, -1615716000.9999999, WINDOW, -WINDOW, Double.NaN,
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    double end = Long.MAX_VALUE / 1e6;
    double[] past = {end, Math.nextDown(end), Math.nextUp(end), -end, Math.nextDown(-end), 1e13,
        -1e13, 1e300, Double.MAX_VALUE, -Double.MAX_VALUE};
    UnaryOperator<VarkaEmitOptions> direct = o -> o.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);
    UnaryOperator<VarkaEmitOptions> bounded = o -> o.withUseAVX(2)
        .withWideConversionForm(VarkaEmitOptions.WideConversionForm.MAGIC);
    for (String type : List.of("DOUBLE", "FLOAT")) {
      check(floating(type, DoubleStream.concat(DoubleStream.of(inside), DoubleStream.of(past))),
          direct, SERVED, "timestamp_seconds(v)");
      check(floating(type, DoubleStream.of(inside)), bounded, SERVED, "timestamp_seconds(v)");
      check(floating(type, DoubleStream.of(0.0, 1e13)), bounded, DECLINES,
          "timestamp_seconds(v)");
    }
  }

  private static Source floating(String type, DoubleStream values) {
    return column(type,
        values.mapToObj(v -> type.equals("DOUBLE") ? (Object) v : (Object) (float) v));
  }
}
