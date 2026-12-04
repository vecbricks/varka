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

package org.apache.spark.sql.catalyst.expressions.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigDecimal;
import java.util.SplittableRandom;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.types.Decimal;

/**
 * The scalar arithmetic of {@code VarkaDecimalCastCompiler}'s casts to {@code DOUBLE} and
 * {@code FLOAT} (`VARKA-350.md` 11.3 items 3 and 4), held to {@code BigDecimal}'s correctly
 * rounded answer, the one Spark gives: {@code (double) u / 10^s} for every precision to 15, and
 * that quotient narrowed to a float for every precision to 7, where each of the two operands is
 * exact in the target. It runs plain Java and no kernel; the kernel's division and conversions
 * are IEEE's, which the floating suites hold.
 *
 * <p>The {@code FLOAT} half is exhaustive over every unscaled value under
 * {@code -Dvarka.sweep=true} and takes every 97th value without it (the proof of item 4 by
 * exhaustion, PLAN.md section 5: a source of at most 32 bits).
 */
@VarkaSuite
public final class VarkaDecimalFloatingCastSweepSuite {

  private static final long[] POW10 = Decimal.POW_10();

  private static final int DRAWS = 200_000;

  private static final int SLICE = 97;

  /** The number of unscaled values of precision {@code p} at scale {@code s} that differ. */
  private static long floatMismatches(int p, int s, int step) {
    long max = POW10[p] - 1L;
    double divisor = (double) POW10[s];
    return LongStream.rangeClosed(0, 2 * max / step).parallel()
        .map(i -> -max + i * step)
        .filter(u -> Float.floatToRawIntBits((float) ((double) u / divisor))
            != Float.floatToRawIntBits(BigDecimal.valueOf(u, s).floatValue()))
        .count();
  }

  private static void sweepFloat(int step) {
    for (int p = 1; p <= 7; p++) {
      for (int s = 1; s <= p; s++) {
        assertEquals(0L, floatMismatches(p, s, step), "DECIMAL(" + p + ", " + s + ") to FLOAT");
      }
    }
  }

  @Test
  @DisplayName("every 97th unscaled value of precision 7 or less, divided as doubles and "
      + "narrowed, is the correctly rounded float")
  void floatSlices() {
    sweepFloat(SLICE);
  }

  @Test
  @DisplayName("every unscaled value of precision 7 or less, divided as doubles and narrowed, is "
      + "the correctly rounded float (opt-in: -Dvarka.sweep=true)")
  void floatWhole() {
    assumeTrue("true".equals(System.getProperty("varka.sweep")),
        "set -Dvarka.sweep=true to sweep every value");
    sweepFloat(1);
  }

  @Test
  @DisplayName("the bounds and 200000 drawn unscaled values of precision 15 or less, divided as "
      + "doubles, are the correctly rounded double")
  void doubleDraws() {
    var random = new SplittableRandom(350);
    for (int p = 1; p <= 15; p++) {
      long max = POW10[p] - 1L;
      for (int s = 1; s <= p; s++) {
        double divisor = (double) POW10[s];
        for (int i = -2; i < DRAWS; i++) {
          long u = i == -2 ? max : i == -1 ? -max : random.nextLong(-max, max + 1);
          assertEquals(Double.doubleToRawLongBits(BigDecimal.valueOf(u, s).doubleValue()),
              Double.doubleToRawLongBits((double) u / divisor),
              "DECIMAL(" + p + ", " + s + ") of " + u + " to DOUBLE");
        }
      }
    }
  }
}
