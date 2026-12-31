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

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.LongStream;

import org.apache.spark.sql.types.DataTypes;

/**
 * `TIMESTAMP` held to the conformance contract (VARKA-484, VARKA-656): the checks of
 * {@link VarkaTypeConformance} over microseconds since the epoch at the long lane. The values are
 * the long range's extremes and their neighbours, zero and one each way, Spark's first and last
 * instant, and the microsecond before and at each of the two changes of 2021 in
 * {@code America/Los_Angeles}. The pair is {@code x - y} (the census entry {@code ntz_minus_ntz},
 * which admits {@code ltz}), the difference of two local times, over values whose every pair stays
 * a long; the overflow check runs it over the extremes. The checks resolve under UTC. The casts to
 * the integral types run over {@link #castValues}; a cast that does not fuse is owed to the row
 * {@code casts.tsv} names.
 *
 * <p>In its own JVM: a cast to {@code DATE} runs a kernel of both lanes, whose int species is the
 * long species' width beside the int lane's own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTimestampConformanceSuite extends VarkaTypeConformance {

  private static final DateTimeFormatter LITERAL =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS");

  @Override
  protected ConformanceType type() {
    long[] values = LongStream.concat(
        LongStream.of(integralValues(Long.MIN_VALUE, Long.MAX_VALUE)),
        LongStream.of(-62135596800000000L, 253402300799999999L, 1615715999999999L,
            1615716000000000L, 1636275599999999L, 1636275600000000L)).toArray();
    return new ConformanceType("ltz", DataTypes.TimestampType, "TIMESTAMP",
        VarkaTimestampConformanceSuite::literal, values, new long[] {1, -1},
        new PairForm("x - y", "ntz_minus_ntz", halfRange(Long.MIN_VALUE, Long.MAX_VALUE)));
  }

  @Override
  protected List<OverflowForm> overflowForms() {
    return List.of(new OverflowForm("x - y", "ntz_minus_ntz"));
  }

  /**
   * A cast to an integral type takes the whole seconds, rounded down, and a target narrower than
   * {@code BIGINT} raises past its range: the checks run over the counts at the ends of each
   * target's seconds, so that the values Spark answers compare more than zeros. A cast to a
   * floating type converts the count to a double, whose bounded form declines a batch past its
   * window, so it runs inside that. A cast to the census's {@code DECIMAL(10, 2)} runs at the ends
   * of its eight integral digits, the last half cent rounding past them.
   */
  @Override
  protected long[] castValues(String to) {
    return switch (to) {
      case "int" -> secondsWithin(Integer.MIN_VALUE, Integer.MAX_VALUE);
      case "short" -> secondsWithin(Short.MIN_VALUE, Short.MAX_VALUE);
      case "byte" -> secondsWithin(Byte.MIN_VALUE, Byte.MAX_VALUE);
      case "double", "float" -> VarkaMatrixRuns.boundedForms(VarkaMatrixRuns.BASE)
          ? integralValues(-VarkaConversionLowering.MAGIC_WINDOW,
              VarkaConversionLowering.MAGIC_WINDOW) : null;
      case "dec" -> secondsWithin(-99_999_999, 99_999_999);
      default -> null;
    };
  }

  /** The microseconds around both ends of the seconds {@code [lo, hi]} and around zero. */
  private static long[] secondsWithin(long lo, long hi) {
    long second = 1_000_000L;
    return new long[] {lo * second - 1, lo * second, lo * second + 1, -second - 1, -second, -1, 0,
        1, second - 1, second, hi * second, (hi + 1) * second - 1, (hi + 1) * second};
  }

  /** A literal for the instant {@code micros}: the UTC wall clock it counts to, ending in Z. */
  static String literal(long micros) {
    LocalDateTime t = LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
        (int) Math.floorMod(micros, 1_000_000L) * 1000, ZoneOffset.UTC);
    return "TIMESTAMP '" + LITERAL.format(t) + "Z'";
  }
}
