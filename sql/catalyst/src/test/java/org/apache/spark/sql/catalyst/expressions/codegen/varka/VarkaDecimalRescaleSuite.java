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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.check;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkStored;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.runtime.BoxedUnit;

import org.apache.spark.sql.catalyst.analysis.DecimalPrecisionTypeCoercion$;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.Row;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DecimalType;

/**
 * The comparisons and conditionals over two decimals whose common type rescales a wide operand
 * up by more than 18 digits or cuts an operand's scale (VARKA-359's remainder), held to Spark's
 * own evaluation of the same expression over the same values. Coercion casts each operand to
 * {@code widerDecimalType} (`DecimalPrecisionTypeCoercion`): the operand of the smaller scale
 * multiplied by {@code 10^k}, and, where {@code scale + range} passes 38, the scale cut so that
 * every integral digit stays, the operand of the finer scale rounded {@code HALF_UP} by
 * {@code 10^k} (Spark's {@code Decimal.changePrecision}). A comparison that Spark coerces itself
 * is exact there: it holds the floor or the ceiling of the finer operand beside the rounded one.
 * So a pair with a cut is compared as Spark coerces it, and again through casts to the common
 * type, where the rounding alone decides. The rows are the word edges of each column and, for
 * each cut, the values on either side of every multiple of {@code 10^k} and every rounding tie.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalRescaleSuite {

  /** The pairs: a rescale up past 18 digits of a narrow and of a 19-digit operand, and cuts. */
  private static final List<DecimalType[]> PAIRS = List.of(
      pair(19, 0, 19, 19), pair(19, 19, 19, 0), pair(19, 0, 38, 19), pair(19, 1, 38, 38),
      pair(1, 0, 38, 38), pair(1, 1, 38, 0), pair(18, 18, 38, 0), pair(38, 0, 18, 9),
      pair(38, 38, 38, 0), pair(38, 10, 38, 2), pair(30, 25, 38, 0), pair(19, 19, 38, 0),
      pair(38, 20, 20, 5), pair(9, 4, 38, 12), pair(20, 2, 20, 4));

  private static DecimalType[] pair(int pa, int sa, int pb, int sb) {
    return new DecimalType[] {new DecimalType(pa, sa), new DecimalType(pb, sb)};
  }

  private static final List<String> CONDITIONS = List.of("a = b", "a <=> b", "a < b",
      "a <= b", "a > b", "a >= b", "a <> b", "coalesce(a, b) >= b", "if(a < b, a, b) <= a",
      "CASE WHEN a <=> b THEN b ELSE a END = a", "nullif(a, b) <=> a", "ifnull(a, b) > b",
      "a BETWEEN b AND a", "nvl2(a, a, b) <= b");

  private static final List<String> OUTPUTS = List.of("coalesce(a, b)", "if(a > b, a, b)",
      "CASE WHEN a < b THEN a ELSE b END", "ifnull(a, b)", "nvl2(a, a, b)");

  /**
   * {@code sql} with each operand cast to the common type of the two where that type cuts a
   * scale, and {@code sql} itself elsewhere. Spark compares such a pair exactly, by the floor and
   * the ceiling of the finer operand; the cast asks for the rounded comparison alone.
   */
  private static String atCommonType(String sql, DecimalType ta, DecimalType tb) {
    DecimalType common = DecimalPrecisionTypeCoercion$.MODULE$.widerDecimalType(ta, tb);
    if (common.scale() >= Math.max(ta.scale(), tb.scale())) {
      return sql;
    }
    // Spark reads the first argument of nullif and BETWEEN through a shared reference unless it
    // is a column.
    return sql.replace("nullif(a, b)", "if(a = b, null, a)")
        .replace("a BETWEEN b AND a", "a >= b AND a <= a")
        .replaceAll("\\b([ab])\\b", "CAST($1 AS " + common.sql() + ")");
  }

  private static BigInteger bound(DecimalType t) {
    return BigInteger.TEN.pow(t.precision()).subtract(BigInteger.ONE);
  }

  /**
   * The unscaled values of {@code t} on either side of every rounding tie of a cut by {@code k}
   * digits: {@code m * 10^k +- r} for r from 0 to the tie and the digit after it.
   */
  private static List<BigInteger> ties(DecimalType t, int k) {
    var held = new LinkedHashSet<BigInteger>();
    BigInteger unit = BigInteger.TEN.pow(k);
    BigInteger half = unit.shiftRight(1);
    BigInteger top = bound(t).divide(unit);
    for (BigInteger m : List.of(BigInteger.ZERO, BigInteger.ONE, BigInteger.valueOf(12345),
        top.subtract(BigInteger.ONE), top)) {
      for (BigInteger r : List.of(BigInteger.ZERO, BigInteger.ONE, half.subtract(BigInteger.ONE),
          half, half.add(BigInteger.ONE), unit.subtract(BigInteger.ONE))) {
        for (int sign : new int[] {1, -1}) {
          BigInteger v = m.multiply(unit).add(r).multiply(BigInteger.valueOf(sign));
          if (v.abs().compareTo(bound(t)) <= 0) {
            held.add(v);
          }
        }
      }
    }
    return List.copyOf(held);
  }

  /**
   * The unscaled value of {@code other}'s type that equals {@code v}, of {@code from}'s type,
   * once {@code v} is rounded to the common type's scale, where there is one: the row on which
   * a comparison is decided by the rounding.
   */
  private static java.util.Optional<BigInteger> sameValue(BigInteger v, DecimalType from,
      DecimalType other, DecimalType common) {
    BigInteger rounded = new java.math.BigDecimal(v, from.scale())
        .setScale(common.scale(), java.math.RoundingMode.HALF_UP).unscaledValue();
    try {
      BigInteger same = new java.math.BigDecimal(rounded, common.scale())
          .setScale(other.scale(), java.math.RoundingMode.UNNECESSARY).unscaledValue();
      return same.abs().compareTo(bound(other)) <= 0 ? java.util.Optional.of(same)
          : java.util.Optional.empty();
    } catch (ArithmeticException notExact) {
      return java.util.Optional.empty();
    }
  }

  /** The edges of both columns crossed, the ties of each cut crossed with the other's edges. */
  private static List<Row> rows(DecimalType ta, DecimalType tb) {
    DecimalType common = DecimalPrecisionTypeCoercion$.MODULE$.widerDecimalType(ta, tb);
    var rows = new ArrayList<>(VarkaDecimalPairSuite.rows(ta, tb));
    List<BigInteger> edgesA = VarkaDecimalPairSuite.edges(ta);
    List<BigInteger> edgesB = VarkaDecimalPairSuite.edges(tb);
    int ka = ta.scale() - common.scale();
    int kb = tb.scale() - common.scale();
    if (ka > 0) {
      for (BigInteger a : ties(ta, ka)) {
        for (BigInteger b : edgesB) {
          rows.add(new Row(a, b));
        }
        sameValue(a, ta, tb, common).ifPresent(same -> rows.add(new Row(a, same)));
      }
    }
    if (kb > 0) {
      for (BigInteger b : ties(tb, kb)) {
        for (BigInteger a : edgesA) {
          rows.add(new Row(a, b));
        }
        sameValue(b, tb, ta, common).ifPresent(same -> rows.add(new Row(same, b)));
      }
    }
    return rows;
  }

  private static void inModes(Runnable body) {
    for (boolean ansi : new boolean[] {false, true}) {
      for (boolean loss : new boolean[] {true, false}) {
        SQLConf conf = SQLConf.get().clone();
        conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
        conf.setConfString(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(),
            Boolean.toString(loss));
        SQLConf.withExistingConf(conf, () -> {
          body.run();
          return BoxedUnit.UNIT;
        });
      }
    }
  }

  @Test
  @DisplayName("comparisons and conditionals over a rescale up past 18 digits or a cut scale "
      + "answer as Spark's, as a condition, with ANSI and allowPrecisionLoss both ways")
  void conditions() {
    inModes(() -> {
      for (DecimalType[] p : PAIRS) {
        List<Row> rows = rows(p[0], p[1]);
        for (String sql : CONDITIONS) {
          for (String form : new LinkedHashSet<>(
              List.of(sql, atCommonType(sql, p[0], p[1])))) {
            check(form, p[0], p[1], rows, VarkaDecimalPairSuite.DEEP);
          }
        }
      }
    });
  }

  /**
   * An 18-digit operand cut by one digit, whose divisions on the long are guarded: the rows
   * inside both guards, {@code |a| < 2^52}, are served and answer as Spark's.
   */
  @Test
  @DisplayName("an exact comparison whose long divisions are guarded answers as Spark's inside "
      + "the guard")
  void insideTheGuard() {
    var a = new DecimalType(18, 18);
    var b = new DecimalType(38, 17);
    BigInteger inside = BigInteger.ONE.shiftLeft(52);
    var rows = new ArrayList<Row>();
    for (Row r : rows(a, b)) {
      if (r.a() == null || r.a().abs().compareTo(inside) < 0) {
        rows.add(r);
      }
    }
    inModes(() -> {
      for (String sql : CONDITIONS) {
        check(sql, a, b, rows, VarkaDecimalPairSuite.DEEP);
      }
    });
  }

  @Test
  @DisplayName("one value past the guard of the long divisions sends its batch to the row engine")
  void pastTheGuard() {
    var a = new DecimalType(18, 18);
    Row small = new Row(BigInteger.ONE, BigInteger.ONE);
    inModes(() -> {
      for (BigInteger past : List.of(bound(a), bound(a).negate())) {
        for (String sql : List.of("a = b", "a < b", "a >= b")) {
          VarkaDecimalPairSuite.checkDeclines(sql, a, new DecimalType(38, 17),
              List.of(small, new Row(past, BigInteger.ONE), small), VarkaDecimalPairSuite.DEEP);
        }
      }
    });
  }

  @Test
  @DisplayName("conditionals over a rescale up past 18 digits or a cut scale store as Spark's")
  void outputs() {
    inModes(() -> {
      for (DecimalType[] p : PAIRS) {
        List<Row> rows = rows(p[0], p[1]);
        for (String sql : OUTPUTS) {
          for (String form : new LinkedHashSet<>(
              List.of(sql, atCommonType(sql, p[0], p[1])))) {
            checkStored(form, p[0], p[1], rows, VarkaDecimalPairSuite.DEEP);
          }
        }
      }
    });
  }
}
