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

import java.util.Arrays;
import java.util.function.DoubleUnaryOperator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathProbe.Verdict;

/**
 * The start-up probe of a port against {@code Math} (VARKA-774): the fixed probe set, the
 * comparison on raw bits, and the fall-back to the per-lane call on any difference and off x86.
 * The planted mismatches are the test of the fall-back, which no JDK that agrees would exercise.
 */
@VarkaSuite
public final class VarkaMathProbeSuite {

  private static final long[] INPUTS = VarkaMathProbe.sinCosInputs();

  private static boolean has(long bits) {
    return Arrays.stream(INPUTS).anyMatch(b -> b == bits);
  }

  /** A port that equals {@code reference} except that it answers {@code wrong} for one input. */
  private static DoubleUnaryOperator planted(
      DoubleUnaryOperator reference, long inputBits, double wrong) {
    return x -> Double.doubleToRawLongBits(x) == inputBits ? wrong : reference.applyAsDouble(x);
  }

  @Test
  @DisplayName("the probe set is the same on every call and holds no input twice")
  void probeSetIsFixed() {
    assertTrue(Arrays.equals(INPUTS, VarkaMathProbe.sinCosInputs()));
    assertEquals(INPUTS.length, Arrays.stream(INPUTS).distinct().count());
    assertTrue(INPUTS.length > 1500 && INPUTS.length < 6000, "size " + INPUTS.length);
  }

  @Test
  @DisplayName("the probe set holds both sides of the limits that Intel's code branches on")
  void probeSetHoldsTheEdges() {
    long[] edges = {
      0x0000000000000000L, 0x0000000000000001L, 0x000FFFFFFFFFFFFFL, 0x0010000000000000L,
      0x302FFFFFFFFFFFFFL, 0x3030000000000000L, 0x3030000000000001L,
      0x40F5FFFFFFFFFFFFL, 0x40F6000000000000L, 0x40F6000000000001L,
      0x7FEFFFFFFFFFFFFFL, 0x7FF0000000000000L, 0x7FF8000000000000L, 0x7FF0000000000001L,
      Double.doubleToRawLongBits(Math.PI / 32), Double.doubleToRawLongBits(0.5 * Math.PI / 32),
    };
    for (long e : edges) {
      assertTrue(has(e), String.format("0x%016X", e));
      assertTrue(has(e ^ Long.MIN_VALUE), String.format("-0x%016X", e));
    }
    // 2^-252 is exactly the main path's lower limit, 90112 = 0x40F6 << 48 its upper.
    assertEquals(Math.scalb(1.0, -252), Double.longBitsToDouble(0x3030000000000000L));
    assertEquals(90112.0, Double.longBitsToDouble(0x40F6000000000000L));
  }

  @Test
  @DisplayName("a port equal to the reference is used on x86, and only there")
  void agreeingPortIsUsedOnX86() {
    Verdict v = VarkaMathProbe.probe("amd64", Math::sin, Math::sin, INPUTS);
    assertTrue(v.usePort());
    assertEquals(0, v.mismatches());
    assertTrue(VarkaMathProbe.probe("x86_64", Math::cos, Math::cos, INPUTS).usePort());
    for (String arch : new String[] {"aarch64", "arm64", "riscv64", "ppc64le", ""}) {
      Verdict off = VarkaMathProbe.probe(arch, Math::sin, Math::sin, INPUTS);
      assertFalse(off.usePort(), arch);
      assertTrue(off.why().startsWith("not x86"), off.why());
    }
  }

  @Test
  @DisplayName("one input of the probe set answered with another last bit keeps the call")
  void oneWrongInputFallsBack() {
    // The planted input is a value of the draws, not an edge, and the wrong answer is one ulp.
    long bits = INPUTS[INPUTS.length - 1];
    double x = Double.longBitsToDouble(bits);
    double wrong = Math.nextUp(Math.sin(x));
    Verdict v = VarkaMathProbe.probe("amd64", planted(Math::sin, bits, wrong), Math::sin, INPUTS);
    assertFalse(v.usePort());
    assertEquals(1, v.mismatches());
    assertEquals(bits, v.firstInputBits());
    assertTrue(v.why().contains(String.format("0x%016X", bits)), v.why());
  }

  @Test
  @DisplayName("a mismatch on an edge, on the first input and on the last are each found")
  void everyPositionIsCompared() {
    for (int i : new int[] {0, 1, INPUTS.length / 2, INPUTS.length - 1}) {
      double x = Double.longBitsToDouble(INPUTS[i]);
      double wrong = Math.nextUp(Math.cos(x));
      if (Double.isNaN(wrong)) {
        wrong = 1.0;
      }
      Verdict v = VarkaMathProbe.probe(
          "amd64", planted(Math::cos, INPUTS[i], wrong), Math::cos, INPUTS);
      assertFalse(v.usePort(), "input " + i);
      assertEquals(1, v.mismatches(), "input " + i);
    }
  }

  @Test
  @DisplayName("bits are compared raw: -0.0 against 0.0 and a NaN of another payload differ")
  void rawBitsAreCompared() {
    Verdict zero =
        VarkaMathProbe.probe("amd64", x -> x == 0 ? 0.0 : Math.sin(x), Math::sin, INPUTS);
    assertFalse(zero.usePort());
    assertEquals(1, zero.mismatches(), "only -0.0 differs: sin(+0.0) is +0.0");
    DoubleUnaryOperator otherNaN =
        x -> Double.isNaN(x) ? Double.longBitsToDouble(0x7FF8000000000777L) : Math.sin(x);
    Verdict nan = VarkaMathProbe.probe("amd64", otherNaN, Math::sin, INPUTS);
    assertFalse(nan.usePort());
    assertTrue(nan.mismatches() >= 1);
  }

  @Test
  @DisplayName("an empty probe set and a port that throws both say no, never an exception")
  void emptyOrThrowingPortSaysNo() {
    Verdict empty = VarkaMathProbe.probe("amd64", Math::sin, Math::sin, new long[0]);
    assertFalse(empty.usePort());
    DoubleUnaryOperator throwing = x -> {
      throw new IllegalStateException("no intrinsic");
    };
    Verdict v = VarkaMathProbe.probe("amd64", throwing, Math::sin, INPUTS);
    assertFalse(v.usePort());
    assertTrue(v.why().contains("no intrinsic"), v.why());
  }

  @Test
  @DisplayName("the probe set reaches large arguments and the whole tiny window")
  void probeSetCoversTheRanges() {
    double[] xs = Arrays.stream(INPUTS).mapToDouble(Double::longBitsToDouble).toArray();
    assertTrue(Arrays.stream(xs).filter(x -> Math.abs(x) > 750 && Math.abs(x) < 90112).count()
        > 200);
    assertTrue(Arrays.stream(xs).filter(x -> Math.abs(x) > 1e-70 && Math.abs(x) < 1e-20).count()
        > 40);
    assertTrue(Arrays.stream(xs).filter(x -> Math.abs(x) >= 90112 && Double.isFinite(x)).count()
        > 100);
  }

  @Test
  @DisplayName("the host's own verdict never throws and a port equal to Math is accepted on x86")
  void hostVerdict() {
    String arch = System.getProperty("os.arch");
    Verdict v = VarkaMathProbe.probe(arch, Math::sin, Math::sin, INPUTS);
    assertEquals(VarkaHostIsa.isX86(arch), v.usePort());
  }
}
