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
import java.util.Set;

import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

/**
 * `DECIMAL` above 18 digits held to the conformance contract (`m8/VARKA-359.md` 11.8 point 6),
 * at the type registry's {@code DECIMAL(30, 4)}: two columns read as the 128-bit lane pair, a low
 * and a high word a row, from Arrow's sixteen-byte slots. {@link VarkaDecimalLongConformanceSuite}
 * holds the other representation, the long of 18 digits or fewer, to the same checks.
 *
 * <p>A fixture's value is an index into {@code VALUES}, the unscaled values of a column: the
 * harness writes each slot as the indexed value's two words and hands Spark the {@code Decimal}
 * it names ({@link VarkaTypeConformance#decimalSlots}). The values are the precision's bounds and
 * their neighbours, a low word with its sign bit set under a high word of 0 ({@code 2^63}) and
 * its mirror under -1 ({@code -2^63 - 1}), a value whose low word is 0 ({@code -2^64}), one with
 * both words set ({@code 2^64 + 5}), and zero and one each way, so that both words of a value
 * carry bits and both signs occur.
 *
 * <p>The census marks the comparisons fused in part for {@code dec}: at one scale they fuse, and
 * across two they fuse through row 360's sums and part 363b2's products. So load, null handling
 * and ordering hold every comparison, {@code <=>} and the null tests to the reference and to
 * Spark. The forms the census still owes (the casts, row 364's) must decline, and cancel their
 * checks naming that row. A comparison that declines fails: the census's fused-in-part marker
 * means it fuses. The values that fuse as outputs over the pair's two-word store - the choices,
 * {@code greatest}, {@code least}, the negation and {@code abs} (VARKA-359), the sums and
 * differences, which at this suite's {@code DECIMAL(30, 4)} are within 38 digits (VARKA-360),
 * and the 256-bit cut product, which part 363b2 fuses at this type (VARKA-363.md 11.4.5) - are
 * not read by this harness: they cancel as unverified when the compiled shape stores the pair
 * ({@link VarkaTypeConformance}), and {@link #declinesInPart()} names the operators whose forms
 * may still decline; {@code VarkaDecimalPairSuite} holds them to Spark.
 *
 * <p>In its own JVM, as the long-lane suites are ({@link VarkaSpeciesGuard}).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalConformanceSuite extends VarkaTypeConformance {

  private static final DecimalType TYPE = DataTypes.createDecimalType(30, 4);
  private static final BigInteger BOUND = BigInteger.TEN.pow(30).subtract(BigInteger.ONE);
  private static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

  /** The unscaled values the fixture's indices name. */
  private static final BigInteger[] VALUES = {
    BOUND.negate(), BOUND.negate().add(BigInteger.ONE), TWO_64.negate(),
    TWO_63.negate().subtract(BigInteger.ONE), BigInteger.ONE.negate(), BigInteger.ZERO,
    BigInteger.ONE, TWO_63, TWO_64.add(BigInteger.valueOf(5)), BOUND.subtract(BigInteger.ONE),
    BOUND};

  /** The indices of {@code 2^64 + 5} and of -1, the forms' literals. */
  private static final long[] PICKS = {8, 4};

  @Override
  protected ConformanceType type() {
    return decimal(TYPE, VALUES, PICKS);
  }

  @Override
  protected BigInteger[] decimalSlots() {
    return VALUES;
  }

  /**
   * The product's forms are left unverified here: at this suite's type, two
   * {@code DECIMAL(30, 4)} operands make an exact product of 61 digits, a 256-bit cut product
   * since part 363b2 (VARKA-363.md 11.4.5), stored as the lane pair's two words, which the slot
   * lane's reference and oracle do not read; the census marks {@code dec} fused in part for them
   * (VARKA-361.md 11.3, decision 1 keeps the scale). 361a's widening product fuses two 64-bit
   * operands with the scale kept, and this fixture is not that pair.
   */
  @Override
  protected Set<String> declinesInPart() {
    return Set.of("*", "try_multiply");
  }
}
