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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.DEEP;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.check;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.decline;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.inMode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;

import scala.runtime.BoxedUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.Row;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

/**
 * The decimal product over operands whose digits sum to 38 or fewer, VARKA-362's shortcut
 * (`m8/VARKA-362.md` 11.4.2, form N), compiled from SQL by the real compiler and run over Arrow
 * decimal vectors at every width by {@link VarkaDecimalPairSuite}'s harness under its
 * {@link VarkaDecimalPairSuite#DEEP} options, each answer held to Spark's own expression. The
 * rows are every pair of the word edges, the limb edges ({@code 1}, {@code 2^31} and
 * {@code 2^32 - 1} in each of the four 32-bit limbs, at both signs), the precisions' bounds, a
 * seeded draw of values of every digit count, and every null pattern. In a JVM of its own, for
 * the several species (VARKA-246).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalProductSuite {

  /** The comparisons each type pair's product is read through. */
  private static final List<String> FORMS = List.of("a * b < b", "a * b >= a", "a * b > 0",
      "a * b = b * a", "try_multiply(a, b) <= b", "(a * b) IS NULL");

  /** The values of {@code t}'s limb edges within its precision, at both signs. */
  private static List<BigInteger> limbEdges(DataType t) {
    BigInteger bound = VarkaDecimalPairSuite.bound(t);
    var out = new ArrayList<BigInteger>();
    for (long limb : new long[] {1L, 1L << 31, (1L << 32) - 1}) {
      for (int k = 0; k < 4; k++) {
        BigInteger v = BigInteger.valueOf(limb).shiftLeft(32 * k);
        if (v.compareTo(bound) <= 0) {
          out.add(v);
          out.add(v.negate());
        }
      }
    }
    return out;
  }

  /** A seeded value of {@code t}: any digit count up to its precision, either sign. */
  private static BigInteger draw(DataType t, Random r) {
    BigInteger bound = VarkaDecimalPairSuite.bound(t);
    int digits = bound.toString().length();
    BigInteger v = new BigInteger(130, r).mod(BigInteger.TEN.pow(1 + r.nextInt(digits)));
    v = v.min(bound);
    return r.nextBoolean() ? v.negate() : v;
  }

  /**
   * Every pair of {@code ta}'s and {@code tb}'s word and limb edges, 256 seeded pairs, and the
   * null patterns of {@link VarkaDecimalPairSuite#rows}.
   */
  private static List<Row> rows(DataType ta, DecimalType tb) {
    var as = new LinkedHashSet<>(VarkaDecimalPairSuite.edges(ta));
    as.addAll(limbEdges(ta));
    var bs = new LinkedHashSet<>(VarkaDecimalPairSuite.edges(tb));
    bs.addAll(limbEdges(tb));
    var rows = new ArrayList<Row>();
    for (BigInteger a : as) {
      for (BigInteger b : bs) {
        rows.add(new Row(a, b));
      }
    }
    var r = new Random(362);
    for (int i = 0; i < 256; i++) {
      rows.add(new Row(draw(ta, r), draw(tb, r)));
    }
    for (Row row : VarkaDecimalPairSuite.rows(ta, tb)) {
      if (row.a() == null || row.b() == null) {
        rows.add(row);
      }
    }
    return rows;
  }

  private static void checkAll(DataType ta, DecimalType tb) {
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (String sql : FORMS) {
          check(sql, ta, tb, rows(ta, tb), DEEP);
        }
      });
    }
  }

  /** Runs {@code body} with {@code allowPrecisionLoss} set to {@code allow}. */
  private static void withPrecisionLoss(boolean allow, Runnable body) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(),
        Boolean.toString(allow));
    SQLConf.withExistingConf(conf, () -> {
      body.run();
      return BoxedUnit.UNIT;
    });
  }

  /**
   * Both operands past 18 digits, and one of them past 18 beside one within it, at the shortcut's
   * edge {@code p1 + p2 = 38} (Spark's {@code P = 39}, capped to 38 with the scale kept, where
   * {@code (10^19 - 1)^2} is the widest product) and inside it, at scales that keep the
   * comparisons' casts infallible.
   */
  @Test
  @DisplayName("the shortcut's product answers as Spark's in every mode, on the word and limb "
      + "edges and a seeded draw, up to p1 + p2 = 38")
  void shortcutProducts() {
    record Types(DecimalType ta, DecimalType tb) { }
    for (Types t : List.of(new Types(new DecimalType(19, 0), new DecimalType(19, 0)),
        new Types(new DecimalType(20, 2), new DecimalType(17, 2)),
        new Types(new DecimalType(20, 2), new DecimalType(18, 2)),
        new Types(new DecimalType(30, 4), new DecimalType(8, 2)),
        new Types(new DecimalType(37, 2), new DecimalType(1, 0)),
        new Types(new DecimalType(19, 2), new DecimalType(19, 2)))) {
      checkAll(t.ta(), t.tb());
    }
  }

  /**
   * 5,000 seeded pairs of every digit count, over the shortcut inside its bound and at its edge,
   * each answer held to Spark's in LEGACY, ANSI and TRY.
   */
  @Test
  @DisplayName("5,000 seeded shortcut products answer as Spark's in every mode")
  void seededDraws() {
    record Types(DecimalType ta, DecimalType tb) { }
    for (Types t : List.of(new Types(new DecimalType(20, 2), new DecimalType(17, 2)),
        new Types(new DecimalType(19, 0), new DecimalType(19, 0)))) {
      var drawn = new ArrayList<Row>();
      var r = new Random(4362 + t.ta().precision());
      for (int i = 0; i < 5000; i++) {
        drawn.add(new Row(draw(t.ta(), r), draw(t.tb(), r)));
      }
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          for (String sql : List.of("a * b < b", "a * b = b * a",
              "try_multiply(a, b) <= b")) {
            check(sql, t.ta(), t.tb(), drawn, DEEP);
          }
        });
      }
    }
  }

  /**
   * Every null pattern of the two columns: a null operand makes the product null, and the
   * comparison over it unknown, in every mode.
   */
  @Test
  @DisplayName("every null pattern of the two operands answers as Spark's, the product null")
  void nullPatterns() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(17, 2);
    BigInteger a = VarkaDecimalPairSuite.bound(ta);
    BigInteger b = VarkaDecimalPairSuite.bound(tb);
    var rows = List.of(new Row(null, null), new Row(null, b), new Row(a, null),
        new Row(a.negate(), b.negate()));
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (String sql : FORMS) {
          check(sql, ta, tb, rows, DEEP);
        }
      });
    }
  }

  /**
   * A 64-bit operand beside a pair, its high word its sign: the product is 128 by 64, the
   * 64-bit side's cross term dropped, in either operand order. The row's named draw
   * {@code (2^64 - 1) * (2^34 - 1)} (`VARKA-362.md` 3 item 2) is read as a
   * {@code DECIMAL(20, 0)} by a {@code DECIMAL(11, 0)}, at both signs of each operand.
   */
  @Test
  @DisplayName("a pair times a 64-bit value, and the named draw (2^64 - 1) * (2^34 - 1), "
      + "answer as Spark's")
  void pairByLongAndNamedDraw() {
    for (DecimalType[] t : new DecimalType[][] {
        {new DecimalType(20, 2), new DecimalType(9, 0)},
        {new DecimalType(9, 0), new DecimalType(20, 2)},
        {new DecimalType(18, 0), new DecimalType(20, 0)}}) {
      checkAll(t[0], t[1]);
    }
    BigInteger a = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    BigInteger b = BigInteger.ONE.shiftLeft(34).subtract(BigInteger.ONE);
    var ta = new DecimalType(20, 0);
    var tb = new DecimalType(11, 0);
    var rows = new ArrayList<Row>();
    for (BigInteger x : List.of(a, a.negate())) {
      for (BigInteger y : List.of(b, b.negate())) {
        rows.add(new Row(x, y));
      }
    }
    rows.add(new Row(null, b));
    rows.add(new Row(a, null));
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (String sql : FORMS) {
          check(sql, ta, tb, rows, DEEP);
        }
      });
    }
  }

  @Test
  @DisplayName("a shortcut product compiles to one shape in LEGACY, ANSI and TRY")
  void oneShapeInEveryMode() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(17, 2);
    var hashes = new ArrayList<String>();
    inMode(false, () -> hashes.add(VarkaDecimalPairSuite.shapeHash("a * b", ta, tb)));
    inMode(true, () -> hashes.add(VarkaDecimalPairSuite.shapeHash("a * b", ta, tb)));
    hashes.add(VarkaDecimalPairSuite.shapeHash("try_multiply(a, b)", ta, tb));
    assertEquals(1, new LinkedHashSet<>(hashes).size(), hashes::toString);
  }

  /**
   * The products the shortcut does not take decline naming their rows: the scale kept past
   * {@code p1 + p2 = 38}, 362b's column sum, a {@code BIGINT} beside a pair there too; and a cut
   * scale, row 363's, rapids' opposite-sign overflow among them (`READING_RAPIDS.md` 3 item 1).
   */
  @Test
  @DisplayName("a product outside the shortcut declines naming 362's column sum or row 363")
  void otherProductsDecline() {
    record Case(String sql, DataType ta, DecimalType tb, String row) { }
    for (Case c : List.of(
        new Case("a * b = a * b", new DecimalType(20, 2), new DecimalType(19, 2), "column sum"),
        new Case("a * b = a * b", new DecimalType(20, 2), new DecimalType(20, 2), "column sum"),
        new Case("a * b = a * b", new DecimalType(38, 2), new DecimalType(38, 2), "column sum"),
        new Case("a * b = a * b", DataTypes.LongType, new DecimalType(19, 2), "column sum"),
        new Case("try_multiply(a, b) = a * b", new DecimalType(20, 2), new DecimalType(19, 2),
            "column sum"),
        new Case("a * b = a * b", new DecimalType(38, 10), new DecimalType(38, 10), "row 363"),
        // Rapids' 577694938495380589068894346.7625198736 times
        // -1258508260891400005608241690.15647: DECIMAL(37, 10) by DECIMAL(33, 5), its scale cut.
        new Case("a * b = a * b", new DecimalType(37, 10), new DecimalType(33, 5), "row 363"))) {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          String reason = decline(c.sql(), c.ta(), c.tb(), DEEP);
          assertTrue(reason.contains(c.row()), () -> c + ": " + reason);
        });
      }
    }
    // The setting moves the type rule too: DECIMAL(19, 2) by DECIMAL(19, 8) is DECIMAL(39, 10)
    // cut to DECIMAL(38, 9) under the default, row 363's, and bounded to DECIMAL(38, 10) with
    // the scale kept without precision loss, where the operands' digits sum to 38 and the
    // shortcut fuses (VARKA-362.md 11.4.1).
    var ta = new DecimalType(19, 2);
    var tb = new DecimalType(19, 8);
    withPrecisionLoss(false, () -> {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> check("a * b = b * a", ta, tb, rows(ta, tb), DEEP));
      }
    });
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> assertTrue(
          decline("a * b = a * b", ta, tb, DEEP).contains("row 363"),
          "DECIMAL(19, 2) * DECIMAL(19, 8) cuts its scale by default"));
    }
  }
}
