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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.HashMix;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * The IR's hash nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaHashNodes {

  /**
   * One step of Spark's {@code hash} or {@code xxhash64} fold: {@code mix} of {@code word} into
   * {@code seed}, both on the mix's lane, Spark's primitive lane by lane with its own constants
   * (VARKA-337 2.2). The compiler folds a hash's children through the steps in Spark's order,
   * the first step's seed the expression's literal seed, and gives each step a word Spark's
   * per-type rule makes: an int, a long, the low or high half of one, or a floating value's
   * {@link CanonicalBits}. A null word is skipped, as Spark skips a null child: its lane answers
   * the seed, so the step's validity is the seed's, and a fold from a literal seed is never
   * null.
   */
  record HashStep(HashMix mix, VarkaVectorIR seed, VarkaVectorIR word, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public HashStep {
      Objects.requireNonNull(mix, "mix");
      if (seed.laneType() != mix.lane() || word.laneType() != mix.lane()) {
        throw VarkaErrors.illegalArgument("a " + mix + " hash step folds a " + mix.lane()
            + " word into a " + mix.lane() + " seed, not a " + word.laneType() + " word into a "
            + seed.laneType() + " seed");
      }
      if (seed instanceof Cond || word instanceof Cond) {
        throw VarkaErrors.illegalArgument("a hash step folds values, not conditions: " + mix);
      }
      hash = hashOf(mix, seed, word);
    }

    public HashStep(HashMix mix, VarkaVectorIR seed, VarkaVectorIR word) {
      this(mix, seed, word, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The lane operations of each step (VARKA-337 2.4), the operand fetches not counted. A
      // null word leaves the hash unchanged, so the word is the seed's alone (operand 0).
      int weight = switch (mix) {
        case MURMUR3_INT, MURMUR3_HIGH -> 17;
        case MURMUR3_LOW -> 8;
        case XXH64_INT -> 15;
        case XXH64_LONG -> 16;
      };
      return new VarkaNodeProps(NEVER, false, new Validity.Operand(0), weight,
          getClass().getSimpleName() + '/' + mix, FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * The bits of a canonical floating value as an integral value of the same width,
   * {@code Float.floatToIntBits} at the {@code FLOAT} lane (an {@code INT} result) and
   * {@code Double.doubleToLongBits} at the {@code DOUBLE} lane (a {@code LONG} one): the word
   * Spark's hash reads for a floating value (VARKA-337 2.2). Over a canonical value the raw bits
   * are those functions' answers, since its only NaN is the one they map every NaN to, so the
   * lowering is a reinterpretation, {@code viewAsIntegralLanes}, which C2 emits as nothing. The
   * constructor takes a {@link CanonicalFloat} child and nothing else, so no caller can read a
   * floating value's bits without Spark's {@code -0.0} and NaN rule. Its validity is the child's.
   */
  record CanonicalBits(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CanonicalBits {
      if (!(child instanceof CanonicalFloat)) {
        throw VarkaErrors.illegalArgument("the bits of a floating value are read from its "
            + "canonicalisation, not from a " + child.getClass().getSimpleName());
      }
      hash = hashOf(child);
    }

    public CanonicalBits(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // A reinterpretation: one lane call, which C2 emits as nothing.
      return new VarkaNodeProps(NEVER, false, STRICT, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }

    /** The integral lane of the same width as the child's. */
    public LaneType lane() {
      return child.laneType() == LaneType.FLOAT ? LaneType.INT : LaneType.LONG;
    }
  }
}
