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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.bound;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.check;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkedOrDeclined;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkNarrowOutput;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkStored;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.inMode;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalRemainderSuite.nodes;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.seq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.Row;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.DecimalType;

/**
 * The decimal {@code %}, {@code mod}, {@code pmod} and {@code try_mod} over two operands that a
 * long holds at their common scale (`m8/VARKA-577.md` 577a), compiled from SQL by the real
 * compiler and run at every width by {@link VarkaDecimalPairSuite}'s harness, each answer held to
 * Spark's own expression. A remainder is an output of its own, one long and its sign extension,
 * or is stored under a cast to 38 digits, which keeps every digit. In a JVM of its own, for the
 * several species (VARKA-246).
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
public final class VarkaDecimalLongRemainderSuite {

  private static final VarkaEmitOptions LEVEL_3 =
      VarkaDecimalPairSuite.DEEP.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);
  private static final VarkaEmitOptions LEVEL_2 = VarkaDecimalPairSuite.DEEP.withUseAVX(2);

  private static DecimalType dec(int precision, int scale) {
    return new DecimalType(precision, scale);
  }

  /**
   * The two types' word edges and null patterns, small values of every sign pair, and drawn pairs
   * of every magnitude, half of them beside a multiple of the divisor at the common scale.
   */
  private static List<Row> rows(DecimalType ta, DecimalType tb) {
    var rows = new ArrayList<>(VarkaDecimalPairSuite.rows(ta, tb));
    for (int a = -8; a <= 8; a++) {
      for (int b = -3; b <= 3; b++) {
        rows.add(new Row(BigInteger.valueOf(a), BigInteger.valueOf(b)));
      }
    }
    var random = new Random(577);
    int s = Math.max(ta.scale(), tb.scale());
    BigInteger ua = BigInteger.TEN.pow(s - ta.scale());
    BigInteger ub = BigInteger.TEN.pow(s - tb.scale());
    for (int i = 0; i < 512; i++) {
      BigInteger b = draw(random, tb);
      BigInteger a = draw(random, ta);
      if (i % 2 == 0 && b.signum() != 0) {
        BigInteger n = b.multiply(ub);
        a = a.multiply(ua).divide(n).multiply(n).divide(ua).add(BigInteger.valueOf(i % 3 - 1))
            .remainder(bound(ta));
      }
      rows.add(new Row(a, b));
    }
    return rows;
  }

  private static BigInteger draw(Random random, DecimalType t) {
    var v = new BigInteger(1 + random.nextInt(60), random).remainder(bound(t));
    return random.nextBoolean() ? v : v.negate();
  }

  private static List<Row> answered(List<Row> rows) {
    return rows.stream().filter(r -> r.a() == null || r.b() == null || r.b().signum() != 0)
        .toList();
  }

  /** {@code sql} under the cast that stores its value as two words. */
  private static String stored(String sql, DecimalType ta, DecimalType tb) {
    return "CAST(" + sql + " AS DECIMAL(38, " + Math.max(ta.scale(), tb.scale()) + "))";
  }

  /** Types whose operands a long holds at the larger scale, equal scales and unequal. */
  private static final List<DecimalType[]> TYPES = List.of(
      new DecimalType[] {dec(9, 2), dec(9, 2)}, new DecimalType[] {dec(18, 4), dec(18, 4)},
      new DecimalType[] {dec(18, 0), dec(5, 0)}, new DecimalType[] {dec(15, 2), dec(9, 4)},
      new DecimalType[] {dec(18, 6), dec(12, 0)}, new DecimalType[] {dec(12, 0), dec(9, 6)},
      new DecimalType[] {dec(18, 18), dec(3, 3)});

  @Test
  @DisplayName("by a column, over equal and unequal scales, each value is Spark's: a zero "
      + "divisor null under LEGACY and TRY, and its batch declined under ANSI")
  void byAColumn() {
    for (DecimalType[] t : TYPES) {
      List<Row> rows = rows(t[0], t[1]);
      List<Row> dense = rows.stream().filter(r -> r.a() != null && r.b() != null).toList();
      for (String sql : List.of("a % b", "pmod(a, b)", "try_mod(a, b)")) {
        String cast = stored(sql, t[0], t[1]);
        boolean raises = !sql.startsWith("try");
        inMode(false, () -> checkNarrowOutput(sql, t[0], t[1], rows, LEVEL_3));
        inMode(false, () -> checkStored(cast, t[0], t[1], dense, LEVEL_3));
        inMode(true, () -> checkNarrowOutput(sql, t[0], t[1], raises ? answered(rows) : rows,
            LEVEL_3));
      }
      for (String sql : List.of("mod(a, b) = 0", "pmod(a, b) >= 0")) {
        inMode(false, () -> check(sql, t[0], t[1], rows, LEVEL_3));
        // The edges alone: each row Spark raises on is a batch of its own at every width.
        inMode(true, () -> checkedOrDeclined(sql, t[0], t[1],
            VarkaDecimalPairSuite.rows(t[0], t[1]), LEVEL_3,
            VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO));
      }
    }
  }

  @Test
  @DisplayName("by a non-zero literal a dividend within 15 digits at the common scale fuses at "
      + "every emit level, with no zero test and no guard")
  void byALiteral() {
    for (DecimalType ta : List.of(dec(9, 2), dec(15, 2), dec(12, 3))) {
      var tb = dec(9, 2);
      List<Row> rows = rows(ta, tb);
      for (String divisor : List.of("7.5", "-7.5", "1", "-1", "8", "3", "99")) {
        for (String sql : List.of("a % " + divisor, "pmod(a, " + divisor + ")")) {
          for (VarkaEmitOptions options : List.of(LEVEL_2, LEVEL_3)) {
            var roots = predicate(sql + " > 0", ta, tb, options);
            assertTrue(nodes(roots, IntDivide.class).isEmpty(), sql);
            assertTrue(nodes(roots, GuardedRange.class).isEmpty(), sql);
          }
          for (boolean ansi : new boolean[] {false, true}) {
            inMode(ansi, () -> checkStored("CAST(" + sql + " AS DECIMAL(38, 4))", ta, tb, rows,
                LEVEL_2));
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a dividend past 15 digits by a literal divides as by a column with no zero test, "
      + "exact past 2^52: it fuses at level 3 and stays the row engine's at level 2")
  void wideDividendByALiteral() {
    var tb = dec(9, 2);
    for (DecimalType ta : List.of(dec(18, 4), dec(15, 0))) {
      var rows = new ArrayList<>(rows(ta, tb));
      // 2^52 at the larger scale, which is 4 for the first type and 1 for the second.
      BigInteger bound = BigInteger.valueOf(ta.scale() == 4 ? 1L << 52 : (1L << 52) / 10);
      for (int i = -1; i <= 1; i++) {
        BigInteger at = bound.add(BigInteger.valueOf(i));
        rows.add(new Row(at, BigInteger.ONE));
        rows.add(new Row(at.negate(), BigInteger.ONE));
      }
      for (String sql : List.of("a % 7.5", "pmod(a, 7.5)", "pmod(a, -0.7)")) {
        assertEquals(VarkaKernelPlan.BIGINT_COLUMN_DIVIDE_LEVEL_REASON,
            reason(sql, ta, tb, LEVEL_2, false), sql);
        var roots = predicate(sql + " > 0", ta, tb, LEVEL_3);
        assertEquals(List.of(Overflow.WRAP),
            nodes(roots, IntDivide.class).stream().map(IntDivide::mode).toList(), sql);
        for (boolean ansi : new boolean[] {false, true}) {
          inMode(ansi, () -> checkStored("CAST(" + sql + " AS DECIMAL(38, 4))", ta, tb, rows,
              LEVEL_3));
        }
      }
    }
    // A power of two at the common scale is exact over every long, so it fuses at level 2.
    assertEquals("fused", reason("a % 8", dec(18, 0), tb, LEVEL_2, false));
  }

  @Test
  @DisplayName("a literal zero divisor keeps the mode's zero test, and a literal dividend is "
      + "read at the common scale")
  void literalZeroAndLiteralDividend() {
    var t = dec(9, 2);
    List<Row> all = rows(t, t);
    // With a literal dividend a zero divisor raises on every row, also where the column a is null.
    List<Row> nonZero = all.stream().filter(r -> r.b() == null || r.b().signum() != 0).toList();
    for (boolean ansi : new boolean[] {false, true}) {
      inMode(ansi, () -> {
        var roots = predicate("a % 0.0 > 0", t, t, LEVEL_3);
        assertEquals(List.of(ansi ? Overflow.FAIL : Overflow.NULL),
            nodes(roots, IntDivide.class).stream().map(IntDivide::mode).toList());
        checkStored("CAST(1234.5678 % b AS DECIMAL(38, 4))", t, t, ansi ? nonZero : all,
            LEVEL_3);
      });
    }
    inMode(true, () -> checkedOrDeclined("1234.5678 % b > 0", t, t,
        VarkaDecimalPairSuite.rows(t, t), LEVEL_3, VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO));
  }

  @Test
  @DisplayName("a column divisor declines below emit level 3, at an unknown level and at two "
      + "long lanes on x86, and a pmod that can pass its type declines at every level")
  void declines() {
    var ta = dec(9, 2);
    var tb = dec(18, 4);
    var unknown = VarkaDecimalPairSuite.DEEP.withUseAVX(VarkaEmitOptions.USE_AVX_UNKNOWN);
    for (String sql : List.of("a % b", "try_mod(a, b)", "pmod(b, a)")) {
      assertEquals(VarkaKernelPlan.BIGINT_COLUMN_DIVIDE_LEVEL_REASON,
          reason(sql, ta, tb, LEVEL_2, false), sql);
      assertEquals(VarkaKernelPlan.BIGINT_COLUMN_DIVIDE_UNKNOWN_REASON,
          reason(sql, ta, tb, unknown, false), sql);
      assertEquals("fused", reason(sql, ta, tb, LEVEL_3, false), sql);
      assertTrue(reason(sql, ta, tb, LEVEL_3, true).contains("two lanes or fewer"), sql);
    }
    assertTrue(reason("pmod(a, b)", ta, tb, LEVEL_3, false).contains("more integral digits"));
  }

  private static List<Attribute> columns(DecimalType ta, DecimalType tb) {
    return List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
  }

  /** The kernel's roots of a condition over the two columns. */
  private static List<VarkaVectorIR> predicate(String sql, DecimalType ta, DecimalType tb,
      VarkaEmitOptions options) {
    // One list for both calls: a column is found by the id it gets where it is made.
    var columns = seq(columns(ta, tb));
    return VarkaExpressionCompiler.compilePredicate(VarkaSqlResolve.parse(sql, columns), columns,
        options, VarkaAdmission.NO_HOST_REFUSAL).orElseThrow().fused().outputs();
  }

  /** The decline reason of {@code sql} as a projection's one output, or "fused". */
  private static String reason(String sql, DecimalType ta, DecimalType tb,
      VarkaEmitOptions options, boolean twoLaneHost) {
    List<Attribute> columns = columns(ta, tb);
    var entries = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
        VarkaSqlResolve.parse(sql, seq(columns)), "c"))).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns), options,
        new VarkaAdmission(Set.of(), twoLaneHost));
    return declines.isEmpty() ? "fused" : declines.get(declines.firstKey()).reason();
  }
}
