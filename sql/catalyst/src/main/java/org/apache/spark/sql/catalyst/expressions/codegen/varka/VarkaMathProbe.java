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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.DoubleUnaryOperator;

/**
 * The start-up probe of a port that reproduces one JDK build's {@code Math} function bit for bit
 * (VARKA-774): the port is used only where it and {@code Math} give the same bits on a fixed set
 * of inputs, and only on x86, the one architecture whose {@code Math.sin} and {@code Math.cos}
 * are Intel's library the port transliterates. A later JDK can change its stubs, so the check
 * runs when the compiler starts, never at build time; any difference, one lane of one input,
 * keeps the per-lane {@code Math} call. Row 773 reuses it for {@code tanh} and {@code cbrt}.
 *
 * <p>Bits are compared raw, so a NaN of another payload and {@code -0.0} against {@code 0.0}
 * count as differences.
 */
final class VarkaMathProbe {

  /** What the probe found: whether to use the port, and why not when it says no. */
  record Verdict(boolean usePort, int mismatches, long firstInputBits, String why) {}

  /** The seed of {@code dev/varka_canary/MathHostProbe} (row 587), whose four draws are used. */
  private static final long SEED = 587;

  /** Inputs per draw: 2^20 would cost milliseconds at every start-up for no extra coverage. */
  private static final int PER_DRAW = 256;

  private VarkaMathProbe() {}

  /**
   * Runs the port and {@code reference} over {@code inputs} (the bits of doubles). The port is
   * chosen only on x86 and only when every result has the reference's bits.
   */
  static Verdict probe(
      String osArch, DoubleUnaryOperator port, DoubleUnaryOperator reference, long[] inputs) {
    if (!VarkaHostIsa.isX86(osArch)) {
      return new Verdict(false, 0, 0L, "not x86: os.arch is " + osArch);
    }
    int mismatches = 0;
    long first = 0L;
    for (long bits : inputs) {
      double x = Double.longBitsToDouble(bits);
      // The strictest level, EXACT: the same 64 bits, a NaN payload included.
      long got = Double.doubleToRawLongBits(port.applyAsDouble(x));
      long want = Double.doubleToRawLongBits(reference.applyAsDouble(x));
      if (got != want) { // nan-compare: ok
        if (mismatches++ == 0) {
          first = bits;
        }
      }
    }
    if (mismatches > 0) {
      return new Verdict(false, mismatches, first,
          String.format("%d of %d probe inputs differ, the first 0x%016X", mismatches,
              inputs.length, first));
    }
    return new Verdict(true, 0, 0L, "");
  }

  /**
   * The fixed probe set of {@code sin} and {@code cos}: the edges of Intel's code, then the four
   * draws of row 587's probe. Each edge is present with both signs.
   *
   * <p>The edges are read off {@code s_sin.S} and {@code s_cos.S}: the main path is taken when
   * the top 16 bits of {@code |x|} lie in {@code [0x3030, 0x40F8]}, that is
   * {@code 2^-252 <= |x| < 102400} (the files' comment says 90112, which is where the reduction
   * stops being accurate), so both sides of both limits are probed, and so are 90112. Below the
   * window, a top word of zero (zero and subnormals, where {@code s_sin.S} multiplies by a
   * constant) takes another arm than the other tiny values (scaled by 2^55). The reduction rounds
   * {@code x * 32/pi + 0.5} toward zero, so the multiples and the half-way points of {@code
   * pi/32} are probed with their neighbours. NaN of several payloads and the infinities take the
   * files' non-finite arm.
   */
  static long[] sinCosInputs() {
    List<Long> edges = new ArrayList<>();
    long[] limits = {
      0x0000000000000000L, 0x0000000000000001L, 0x000FFFFFFFFFFFFFL, 0x0010000000000000L,
      // The top word of zero and subnormals ends at 0x0000FFFF; the next top word is 0x0001.
      0x0000FFFFFFFFFFFFL, 0x0001000000000000L,
      0x302FFFFFFFFFFFFFL, 0x3030000000000000L, 0x3030000000000001L,
      0x40F5FFFFFFFFFFFFL, 0x40F6000000000000L, 0x40F6000000000001L,
      0x40F7FFFFFFFFFFFFL, 0x40F8000000000000L, 0x40F8FFFFFFFFFFFFL, 0x40F9000000000000L,
      0x40F9000000000001L, 0x7FEFFFFFFFFFFFFFL,
      0x3FF0000000000000L, 0x3FE0000000000000L, 0x4330000000000000L, 0x7FF0000000000000L,
      0x7FF8000000000000L, 0x7FF0000000000001L, 0x7FF8000000000123L, 0x7FFFFFFFFFFFFFFFL,
    };
    for (long b : limits) {
      edges.add(b);
    }
    for (int j = -70; j <= 70; j++) {
      addWithNeighbours(edges, j * Math.PI / 32);
      addWithNeighbours(edges, (j + 0.5) * Math.PI / 32);
    }
    long[] out = new long[2 * edges.size() + 4 * PER_DRAW];
    int n = 0;
    for (long b : edges) {
      out[n++] = b;
      out[n++] = b ^ Long.MIN_VALUE;
    }
    SplittableRandom r = new SplittableRandom(SEED);
    for (int d = 0; d < 4; d++) {
      for (int i = 0; i < PER_DRAW; i++) {
        out[n++] = Double.doubleToRawLongBits(draw(d, r));
      }
    }
    return Arrays.stream(out).distinct().toArray();
  }

  private static void addWithNeighbours(List<Long> out, double x) {
    out.add(Double.doubleToRawLongBits(Math.nextDown(x)));
    out.add(Double.doubleToRawLongBits(x));
    out.add(Double.doubleToRawLongBits(Math.nextUp(x)));
  }

  /** Row 587's draws: bit patterns, [-750, 750], [-2, 2], and (u - 0.5) * 2^-j for j below 60. */
  private static double draw(int d, SplittableRandom r) {
    return switch (d) {
      case 0 -> Double.longBitsToDouble(r.nextLong());
      case 1 -> (r.nextDouble() * 2 - 1) * 750;
      case 2 -> (r.nextDouble() * 2 - 1) * 2;
      default -> (r.nextDouble() - 0.5) * Math.scalb(1.0, -r.nextInt(60));
    };
  }
}
