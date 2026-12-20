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

import java.math.BigInteger;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The faults a test plants in the 128-bit pair's lowering, one switch each (row 504,
 * `m8/VARKA-359.md` 11.7): a check that guards the pair must fail when its lowering is wrong, and
 * these are the wrong lowerings it must fail on. A switch is read while the lowering builds an
 * IR node or emits a column's load, never while a kernel runs, so a kernel built with none set
 * is the production kernel byte for byte. It is per thread and is set only by {@link #run} and
 * {@link #call}, which clear it on the way out. The emitting faults change bytes under an
 * unchanged shape key, so a suite plants them only where it emits directly, never through the
 * shape cache.
 */
final class VarkaPairFaults {

  private VarkaPairFaults() {
  }

  /** A wrong lowering of the pair. */
  enum Fault {
    /**
     * The pair's comparison reads its low words with the signed {@code LT} or {@code LE} where
     * `decimal128.smt2` has the unsigned {@code ULT} or {@code ULE}: wrong wherever two values
     * share a high word and their low words lie either side of {@code 2^63}.
     */
    ULT_AS_SIGNED,
    /**
     * The load's check bounds the value at {@code 10^p} where Spark's reader raises above
     * {@code 10^p - 1}: the one value {@code 10^p}, and its negation, pass.
     */
    BOUND_ONE_PAST,
    /**
     * The load parks the high word from the low word's rearrange, so both words of a column are
     * its low words: every value whose high word is not its low word's is read wrong.
     */
    HIGH_FROM_LOW_REARRANGE
  }

  private static final ThreadLocal<Set<Fault>> PLANTED =
      ThreadLocal.withInitial(() -> EnumSet.noneOf(Fault.class));

  /** Whether {@code fault} is planted on this thread. */
  static boolean planted(Fault fault) {
    return PLANTED.get().contains(fault);
  }

  /**
   * The words of the bound the load's check compares against: {@code bound} itself, or, under
   * {@link Fault#BOUND_ONE_PAST}, the words of the bound plus one.
   */
  static DecimalWords checkBound(DecimalWords bound) {
    return planted(Fault.BOUND_ONE_PAST) ? DecimalWords.of(bound.value().add(BigInteger.ONE))
        : bound;
  }

  /** Runs {@code body} with {@code fault} planted on this thread. */
  static void run(Fault fault, Runnable body) {
    call(fault, () -> {
      body.run();
      return null;
    });
  }

  /** {@link #run} for a body that answers. */
  static <T> T call(Fault fault, Supplier<T> body) {
    // A nested scope of the same fault leaves it planted for the outer one.
    boolean added = PLANTED.get().add(fault);
    try {
      return body.get();
    } finally {
      if (added) {
        PLANTED.get().remove(fault);
      }
    }
  }
}
