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

import org.apache.spark.sql.types.DataTypes;

/**
 * `FLOAT` held to the conformance contract (VARKA-484, VARKA-341): the checks of
 * {@link VarkaTypeConformance} at the FLOAT lane, over the raw bits, sign-extended to a long, of
 * the same values as {@link VarkaDoubleConformanceSuite}'s at single precision, two NaN payloads
 * included.
 *
 * <p>The arithmetic and the casts are cancelled as {@link VarkaDoubleConformanceSuite}'s are,
 * naming the rows the census entry or the {@code casts.tsv} pair gives each form.
 *
 * <p>In its own JVM: its cast to {@code DOUBLE} runs at the double lane with its float values in
 * the low half of the float species of that width (VARKA-343), and under the option matrix's
 * lane-pinning configurations that species is of a size the float-lane suites do not use, a
 * second one a shared JVM refuses ({@link VarkaSpeciesGuard}).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaFloatConformanceSuite extends VarkaTypeConformance {

  @Override
  protected ConformanceType type() {
    float[] specials = {Float.NaN, 0.0f, -0.0f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
        Float.MAX_VALUE, -Float.MAX_VALUE, Float.MIN_VALUE, 1.0f, -1.0f};
    long[] values = new long[specials.length + 2];
    for (int k = 0; k < specials.length; k++) {
      values[k] = Float.floatToRawIntBits(specials[k]);
    }
    values[specials.length] = 0xffc00000;
    values[specials.length + 1] = 0x7fc00001;
    // The picks are the bits of one and minus one, and a literal spells the float of its bits.
    return new ConformanceType("float", DataTypes.FloatType, "FLOAT",
        v -> Float.intBitsToFloat((int) v) + "F",
        values, new long[] {Float.floatToRawIntBits(1.0f), Float.floatToRawIntBits(-1.0f)},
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
    float w = (float) VarkaConversionLowering.MAGIC_WINDOW;
    float[] inside = {0.0f, -0.0f, 1.0f, -1.0f, 0.5f, -0.5f, 1.5f, -1.5f, 2.5f, 1e5f + 0.5f, w, -w,
        Math.nextDown(w), -Math.nextDown(w), Float.MIN_VALUE};
    long[] bits = new long[inside.length];
    for (int k = 0; k < inside.length; k++) {
      bits[k] = Float.floatToRawIntBits(inside[k]);
    }
    return bits;
  }
}
