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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The binary64 structured sampling of {@code RoundToScale} ({@code VARKA-346.md} 3.5): the
 * admission program grown into a suite and run through the kernel, at every scale from 0 to 22
 * and every mode, with seeded mantissas in every binade from the subnormals to past {@code K_s},
 * and the doubles nearest decimals of {@code s + 1} fractional digits below {@code L_s}, ties
 * among them, with three doubles either side, in both signs. The oracle is Spark's answer,
 * {@code BigDecimal.valueOf(d).setScale(s, mode).doubleValue()}, the calls the bound suite's
 * expression makes. A batch holding a band value is left out, the band being the cells suite's
 * to decline.
 *
 * <p>The sweep is opt-in ({@code -Dvarka.sweep=true}) and runs in no default build: it walks
 * every binade at every scale and mode and is too slow for a pull request. With the switch on it
 * checks the sampling's answers against the same oracle the bound suite uses; without it the
 * test is skipped.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaShortestRoundSweepSuite {

  private static final String[] FUNCTIONS = {"round", "bround", "truncate"};

  private static final RoundingMode[] MODES =
      {RoundingMode.HALF_UP, RoundingMode.HALF_EVEN, RoundingMode.DOWN};

  /** Seeded mantissas a binade: forty, since the sweep runs alone under its switch. */
  private static final int MANTISSAS_PER_BINADE = 40;

  /** Decimals of {@code s + 1} digits below {@code L_s} at each scale, half of them ties. */
  private static final int DECIMALS = 20000;

  /** The values at {@code scale}, band values left out, from a seed of the scale's own. */
  private static double[] values(int scale) {
    double lower = VarkaScaleRoundingLowering.lowerBound(scale);
    double keep = VarkaScaleRoundingLowering.keepBound(scale);
    var rnd = new SplittableRandom(3465L * 31 + scale);
    var out = new ArrayList<Double>();
    int topBinade = Math.getExponent(keep) + 3;
    for (int e = -1074; e <= topBinade; e++) {
      for (int i = 0; i < MANTISSAS_PER_BINADE; i++) {
        out.add(Math.scalb(1.0 + rnd.nextDouble(), e));
      }
    }
    long range = (long) Math.min(lower * Math.pow(10, scale + 1), 0x1.0p62);
    for (int i = 0; i < DECIMALS; i++) {
      long j = rnd.nextLong(Math.max(range, 2));
      if (i % 2 == 0) {
        j = j / 10 * 10 + 5;
      }
      double d = BigDecimal.valueOf(j).movePointLeft(scale + 1).doubleValue();
      double up = d;
      double down = d;
      for (int k = 0; k < 4; k++) {
        out.add(up);
        out.add(down);
        up = Math.nextUp(up);
        down = Math.nextDown(down);
      }
    }
    var kept = new ArrayList<Double>();
    for (double v : out) {
      if (!VarkaScaleRoundingLowering.inBand(scale, Math.abs(v))) {
        kept.add(v);
        kept.add(-v);
      }
    }
    return kept.stream().mapToDouble(Double::doubleValue).toArray();
  }

  /** Spark's answer at {@code scale} in {@code mode}, as its bits. */
  private static long spark(double d, int scale, RoundingMode mode) {
    if (Double.isNaN(d) || Double.isInfinite(d)) {
      return Double.doubleToRawLongBits(d);
    }
    return Double.doubleToRawLongBits(BigDecimal.valueOf(d).setScale(scale, mode).doubleValue());
  }

  @Test
  @DisplayName("the kernel is Spark's rounding of the shortest decimal over the structured "
      + "sampling, every scale and mode (opt-in: -Dvarka.sweep=true)")
  void matchesTheShortestDecimalsRounding() {
    assumeTrue(Boolean.getBoolean("varka.sweep"), "an opt-in sweep: -Dvarka.sweep=true");
    for (int scale = 0; scale <= VarkaScaleRoundingLowering.MAX_SCALE; scale++) {
      double[] values = values(scale);
      assertTrue(values.length > 0, "the sampling at scale " + scale + " holds values");
      for (int f = 0; f < FUNCTIONS.length; f++) {
        var c = VarkaEmitterScaleRoundingSuite.Case.of(FUNCTIONS[f], scale);
        try {
          int batch = 4096;
          for (int from = 0; from < values.length; from += batch) {
            int n = Math.min(batch, values.length - from);
            double[] chunk = Arrays.copyOfRange(values, from, from + n);
            long[] got = new long[n];
            assertEquals(0, c.run(chunk, got), c.sql() + " declined a batch outside its band");
            List<String> wrong = new ArrayList<>();
            for (int i = 0; i < n && wrong.size() < 5; i++) {
              long want = spark(chunk[i], scale, MODES[f]);
              if (want != got[i]) {
                wrong.add(chunk[i] + ": want " + Double.longBitsToDouble(want) + ", got "
                    + Double.longBitsToDouble(got[i]));
              }
            }
            assertEquals(List.of(), wrong, c.sql());
          }
        } finally {
          c.release();
        }
      }
    }
  }
}
