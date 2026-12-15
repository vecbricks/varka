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

import java.util.stream.DoubleStream;

import org.apache.spark.sql.types.DataTypes;

/**
 * `DOUBLE` held to the conformance contract (VARKA-484, VARKA-341): the checks of
 * {@link VarkaTypeConformance} at the DOUBLE lane, whose values are the raw bits of Spark's
 * special values - the canonical NaN and one with its sign bit set and another payload, both
 * zeros, both infinities, the extremes, the smallest subnormal - and of one and minus one, the
 * values the contract's literals name. Every pair of them meets in the ordering and choice
 * checks, so `NaN = NaN`, `-0.0 = 0.0` and NaN above every other value are held to Spark's
 * `eval` and to the reference evaluator, bit for bit on the picks.
 *
 * <p>The null-handling and overflow checks hold the floating arithmetic (VARKA-342) to Spark,
 * a NaN computed from two NaNs compared by being NaN; its overflow reaches an infinity, which
 * Spark answers in every mode. The registers mark the cast to {@code FLOAT} fused, so the cast
 * row runs it and is cancelled once its fused forms have run, naming its other
 * {@code casts.tsv} pairs' rows, 343 for most and 346, 350 and 364 for the cast to
 * {@code DECIMAL}.
 *
 * <p>In its own JVM: its cast to {@code FLOAT} stores the low half of a float species of the
 * double lane's width (VARKA-343), and under the option matrix's lane-pinning configurations
 * that species is of a size the float-lane suites do not use, a second one a shared JVM refuses
 * ({@link VarkaSpeciesGuard}).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDoubleConformanceSuite extends VarkaTypeConformance {

  @Override
  protected ConformanceType type() {
    long[] values = DoubleStream.of(Double.NaN, 0.0, -0.0, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.MAX_VALUE, -Double.MAX_VALUE, Double.MIN_VALUE, 1.0,
            -1.0)
        .mapToLong(Double::doubleToRawLongBits)
        .toArray();
    long[] withPayloads = new long[values.length + 2];
    System.arraycopy(values, 0, withPayloads, 0, values.length);
    withPayloads[values.length] = 0xfff8000000000000L;
    withPayloads[values.length + 1] = 0x7ff8000000000001L;
    // The picks are the bits of one and minus one, and a literal spells the double of its bits.
    return new ConformanceType("double", DataTypes.DoubleType, "DOUBLE",
        v -> Double.longBitsToDouble(v) + "D", withPayloads,
        new long[] {Double.doubleToRawLongBits(1.0), Double.doubleToRawLongBits(-1.0)},
        new PairForm("x + y", "+"));
  }

  /**
   * Under the bounded {@code D2L} or {@code F2L} a cast to BIGINT declines a batch past its
   * window, {@code |x| <= 2^51}, NaN and the infinities included, so it runs inside it
   * (VARKA-343, 343b2b).
   */
  @Override
  protected long[] castValues(String to) {
    if (!to.equals("bigint") || !VarkaMatrixRuns.BASE.convertsFallBack()
        || VarkaMatrixRuns.BASE.wideConversionForm()
            != VarkaEmitOptions.WideConversionForm.MAGIC) {
      return null;
    }
    double w = VarkaConversionLowering.MAGIC_WINDOW;
    return DoubleStream.of(0.0, -0.0, 1.0, -1.0, 0.5, -0.5, 1.5, -1.5, 2.5, 1e5 + 0.5, w, -w,
            Math.nextDown(w), -Math.nextDown(w), Double.MIN_VALUE)
        .mapToLong(Double::doubleToRawLongBits)
        .toArray();
  }
}
