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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.Objects;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.RoundMode;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleMode;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleOut;

/**
 * The IR's rounding nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaRoundingNodes {

  /**
   * A rounding of a double to an integral value ({@code VARKA-344}). {@code RINT} answers the
   * nearest integer-valued double ({@code Spark's rint}), and {@code FLOOR} and {@code CEIL} the
   * integer at or below and at or above the operand as a {@code LONG}, Spark's {@code floor} and
   * {@code ceil} to {@code BIGINT}: Java's {@code (long)} of the integral double, so a NaN is 0
   * in every mode and an infinity saturates. The vector API has no rounding operator on any host,
   * so the emitter builds it from IEEE additions (the 2^52 construction of
   * {@code VarkaRoundingLowering}), exact for every input.
   *
   * <p>{@code result} is the node's own lane: {@code DOUBLE} for {@code RINT} and {@code LONG}
   * for {@code FLOOR} and {@code CEIL}. It is a component, so the constructor refuses a pair no
   * function reads. Null-intolerant: the validity is the child's. A discrete consumer of a
   * contracted child (row 345's question 2) is a decline that row owns.
   */
  record RoundToIntegral(RoundMode mode, VarkaVectorIR child, LaneType result, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public RoundToIntegral {
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(result, "result");
      if (child.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument("a rounding takes a double child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (mode == RoundMode.RINT ? result != LaneType.DOUBLE : result != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a " + mode + " rounding answers "
            + (mode == RoundMode.RINT ? "a double" : "a long") + ", not a " + result);
      }
      hash = hashOf(mode, child, result);
    }

    /** {@code rint}'s form: the nearest integer, as a double. */
    public RoundToIntegral(RoundMode mode, VarkaVectorIR child) {
      this(mode, child, LaneType.DOUBLE, 0);
    }

    public RoundToIntegral(RoundMode mode, VarkaVectorIR child, LaneType result) {
      this(mode, child, result, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The rint construction: the absolute value, the add and subtract of 2^52, the sign's
      // AND and OR, the compare against 2^52 and the blend, and three reinterpretations, which
      // the budget counts as calls though they emit no instruction; then the NaN's compare and
      // blend, where the operand can hold a NaN other than the canonical one. A floor or a
      // ceiling adds the correction's compare and blend and the conversion to the long, which
      // the budget weighs per arm in VarkaEmitBudget.weightOf.
      return new VarkaNodeProps(NEVER, false, STRICT,
          result == LaneType.DOUBLE
              ? (VarkaRoundingLowering.mayHoldOtherNaN(this) ? 12 : 10)
              : 14,
          getClass().getSimpleName() + '/' + mode + '/' + result, FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code round}, {@code bround} or {@code truncate} of a double at a scale from 0 to
   * 22: the double's shortest decimal ({@code BigDecimal.valueOf}) rounded to {@code scale}
   * places by {@code mode}, as a double, NaN and the infinities returned as they are and a zero
   * result always {@code +0.0}, since a {@code BigDecimal} has no negative zero. The lowering
   * ({@code VarkaScaleRoundingLowering}) computes it exactly by IEEE operations below a bound per
   * scale, answers the operand from a second bound up, and declines a batch holding a
   * non-integral value between them, the band whose shortest decimal no lane selects
   * ({@code Analysis.Refusal.ROUNDING_BAND}). Null-intolerant: the validity is the child's.
   *
   * <p>With {@link ScaleOut#UNSCALED} it is the unscaled value of Spark's
   * {@code CAST(d AS DECIMAL(precision, scale))}, {@code HALF_UP} of the same decimal times
   * {@code 10^scale} with {@code d}'s sign, on the long lane. A lane whose answer would not fit,
   * {@code |d| >= 10^(precision - scale)}, and NaN and the infinities, which Spark answers null
   * in every mode, take the value {@code 10^precision}, outside every guard of the target's
   * digits; a rounding that carries into {@code 10^precision} reaches the same guard by its own
   * value. The node nulls and raises nothing itself: the compiler puts the target's guard over
   * it. Its band is the non-integral values from the scale's lower bound to
   * {@code 10^(precision - scale)}, and every value from {@code 2^52} to there.
   * {@code precision} is 0 for a {@link ScaleOut#DOUBLE} answer.
   */
  record RoundToScale(ScaleMode mode, int scale, VarkaVectorIR child, ScaleOut out,
      int precision, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public RoundToScale {
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(out, "out");
      if (child.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument("a rounding to a scale takes a double child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (scale < 0 || scale > MAX_SCALE) {
        throw VarkaErrors.illegalArgument("a rounding scale outside [0, " + MAX_SCALE + "]: "
            + scale);
      }
      if (out == ScaleOut.DOUBLE && precision != 0) {
        throw VarkaErrors.illegalArgument("a double answer has no precision: " + precision);
      }
      if (out == ScaleOut.UNSCALED && (mode != ScaleMode.HALF_UP || precision < 1
          || precision > MAX_PRECISION || scale > precision)) {
        throw VarkaErrors.illegalArgument("an unscaled answer is HALF_UP into a DECIMAL(p, s) "
            + "with s <= p <= " + MAX_PRECISION + ", not " + mode + " into (" + precision + ", "
            + scale + ")");
      }
      hash = hashOf(mode, scale, child, out, precision);
    }

    /** The largest scale: {@code 10^22} is the largest power of ten exact as a double. */
    public static final int MAX_SCALE = 22;

    /** The widest decimal an unscaled answer serves, the long lane's 18 digits. */
    public static final int MAX_PRECISION = 18;

    /** A {@link ScaleOut#DOUBLE} answer, which has no precision. */
    public RoundToScale(ScaleMode mode, int scale, VarkaVectorIR child, ScaleOut out) {
      this(mode, scale, child, out, 0, 0);
    }

    public RoundToScale(ScaleMode mode, int scale, VarkaVectorIR child, ScaleOut out,
        int precision) {
      this(mode, scale, child, out, precision, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The lane calls VarkaScaleRoundingLowering.weight counts: the magnitude, its mode's tie
      // test, the answer's division, sign, + 0.0 and blend, and, at a scale with a band, the
      // band's compares and rint. A feature per mode and output, and per band: the guard is
      // its own lowering. Null where the child is.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaScaleRoundingLowering.weight(this),
          getClass().getSimpleName() + '/' + mode + '/'
              + (out == ScaleOut.UNSCALED ? out + Integer.toString(precision) : out)
              + (VarkaScaleRoundingLowering.hasBand(this) ? "/band" : ""),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's canonical form of a floating value, {@code NormalizeNaNAndZero}'s and the floating
   * step of {@code hash} and {@code xxhash64}: {@code -0.0} becomes {@code 0.0}, every NaN the
   * lane's canonical NaN ({@code 0x7fc00000} or {@code 0x7ff8000000000000}, the bits
   * {@code floatToIntBits} and {@code doubleToLongBits} answer for any NaN), and every other value
   * stays itself. It is the one canonicalisation in the IR (VARKA-337 2.1): a key a later
   * operator evaluates takes this node from {@code NormalizeNaNAndZero} as Spark puts it there,
   * and no second form is written.
   *
   * <p>The lowering is {@code blend(x + 0.0, NaN, isNaN(x))}: under round-to-nearest the sum of
   * {@code -0.0} and {@code +0.0} is {@code +0.0}, any other non-NaN {@code x} plus zero is
   * {@code x} exactly (the JVM keeps subnormals), and the blend replaces whatever NaN the sum
   * holds. The NaN test reads the operand, not the sum, so the add and the test are independent.
   * Null-intolerant: the validity is the child's.
   *
   * <p>Idempotent by construction: {@link #of} answers its operand when that is already a
   * canonicalisation, so a value canonicalised twice - a hash over a normalised join key - is
   * one node. Build it through {@link #of}.
   */
  record CanonicalFloat(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CanonicalFloat {
      if (!child.laneType().isFloating()) {
        throw VarkaErrors.illegalArgument("a canonicalisation takes a floating child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (child instanceof CanonicalFloat) {
        throw VarkaErrors.illegalArgument("a canonicalisation of a canonicalisation: build it "
            + "through CanonicalFloat.of, which answers its operand");
      }
      // The records' formula over the components, as every node's (VarkaVectorIRSharingSuite):
      // like any one-child node it shares its child's hash, and equality tells the two apart.
      hash = hashOf(child);
    }

    public CanonicalFloat(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The canonicalisation: the add of zero, the NaN test and the blend.
      return new VarkaNodeProps(NEVER, false, STRICT, 3,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }

    /** {@code x} canonicalised: {@code x} itself when it already is a canonicalisation. */
    public static VarkaVectorIR of(VarkaVectorIR x) {
      return x instanceof CanonicalFloat ? x : new CanonicalFloat(x);
    }
  }
}
