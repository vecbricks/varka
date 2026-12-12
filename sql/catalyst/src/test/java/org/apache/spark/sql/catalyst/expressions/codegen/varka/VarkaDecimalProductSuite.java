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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.AUTO_CAP;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.DEEP;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.check;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkedOrDeclined;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkStored;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.decline;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.inMode;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.shapeHash;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.storedOrDeclined;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.seq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import scala.jdk.javaapi.CollectionConverters;
import scala.runtime.BoxedUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaPredicate;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaConjunctSpec;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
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
/*
 * {@code watchdogMinutes = 20} gives the child JVM 19 minutes for the whole suite (1,140 s),
 * 1.9 times the 592.5 s the runners measured and the 602.2 s weight of the 21-test form part
 * 363b2 adds (PR #2032); the 14-test form on this tree takes 12.9 s here. The 10-minute
 * default's 9-minute child (540 s) would kill the 21-test form. Each test's own cap rises from
 * 10 to 20 minutes; in the child the 19-minute budget binds first, and the cap binds the direct
 * {@code -Dvarka.ownJvm=true} run.
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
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
   * The products the shortcut does not take: a kept-scale product past {@code p1 + p2 = 38} is
   * form C, the checked column sum, a value now (VARKA-362b2); a scale cut by one digit is part
   * 363a3's product, a value too; a scale cut wider than that is part 363b2's 256-bit cut product
   * ({@link VarkaDecimalPairSuite} and its callers' test below), the rapids' opposite-sign
   * overflow among them (`READING_RAPIDS.md` 3 item 1).
   */
  @Test
  @DisplayName("a kept-scale product past 38 operand digits, a one-digit cut and a wider cut "
      + "are values")
  void otherProducts() {
    // 362a2's test (6): the line that named the column sum as a decline is a value check now.
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(19, 2);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        if (ansi) {
          checkedOrDeclined("a * b = b * a", ta, tb, checkedRows(ta, tb), DEEP);
        } else {
          check("a * b = b * a", ta, tb, checkedRows(ta, tb), DEEP);
          check("try_multiply(a, b) = b * a", ta, tb, checkedRows(ta, tb), DEEP);
        }
      });
    }
    // 362a2's test (6) held these two to a decline naming row 363; part 363b2 builds them. Small
    // values stay inside the cut's 38-digit bound, so every mode answers.
    record Case(DecimalType ta, DecimalType tb) { }
    for (Case c : List.of(new Case(new DecimalType(38, 10), new DecimalType(38, 10)),
        // Rapids' 577694938495380589068894346.7625198736 times
        // -1258508260891400005608241690.15647: DECIMAL(37, 10) by DECIMAL(33, 5), its scale cut.
        new Case(new DecimalType(37, 10), new DecimalType(33, 5)))) {
      BigInteger small = BigInteger.TEN.pow(9);
      var rows = List.of(new Row(small, small), new Row(small.negate(), small),
          new Row(null, small));
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> checkStored("a * b", c.ta, c.tb, rows, DEEP));
      }
    }
    // The setting moves the type rule too: DECIMAL(19, 2) by DECIMAL(19, 8) is DECIMAL(39, 10)
    // cut to DECIMAL(38, 9) under the default, part 363a3's product (a value), and bounded to
    // DECIMAL(38, 10) with the scale kept without precision loss, where the operands' digits
    // sum to 38 and the shortcut fuses (VARKA-362.md 11.4.1).
    var narrow = new DecimalType(19, 2);
    var fine = new DecimalType(19, 8);
    withPrecisionLoss(false, () -> {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> check("a * b = b * a", narrow, fine, rows(narrow, fine), DEEP));
      }
    });
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a * b", narrow, fine, DEEP));
    }
  }

  /** Rows of a checked product: an overflow at each sign, values that fit, and both nulls. */
  private static List<Row> checkedRows(DecimalType ta, DecimalType tb) {
    BigInteger top = VarkaDecimalPairSuite.bound(ta);
    BigInteger side = VarkaDecimalPairSuite.bound(tb);
    return List.of(new Row(top, side), new Row(top.negate(), side), new Row(BigInteger.ZERO, side),
        new Row(BigInteger.ZERO, BigInteger.ZERO), new Row(BigInteger.ONE, BigInteger.ONE),
        new Row(null, side), new Row(top, null));
  }

  /**
   * Form C's check at its edge (`VARKA-362.md` 11.4.4): {@code (10^19 - 1) * (10^19 + 1)} is
   * exactly {@code 10^38 - 1} and answers in every mode, and {@code 10^19 * 10^19} is a null
   * lane under LEGACY and TRY and a declined batch under ANSI, where Spark raises.
   */
  @Test
  @DisplayName("the checked product at 10^38 - 1 answers in every mode, and one past it is null "
      + "under LEGACY and TRY and declines the batch under ANSI")
  void checkedProductAtTheBound() {
    var t = new DecimalType(38, 2);
    BigInteger edge = BigInteger.TEN.pow(19);
    BigInteger one = BigInteger.ONE;
    var rows = List.of(new Row(edge.subtract(one), edge.add(one)),
        new Row(edge.add(one), edge.subtract(one)),
        new Row(edge.subtract(one).negate(), edge.add(one).negate()),
        new Row(BigInteger.ZERO, VarkaDecimalPairSuite.bound(t)), new Row(edge, edge),
        new Row(edge.negate(), edge), new Row(null, edge), new Row(edge, null));
    inMode(false, () -> {
      check("a * b = b * a", t, t, rows, DEEP);
      check("try_multiply(a, b) = b * a", t, t, rows, DEEP);
    });
    inMode(true, () -> checkedOrDeclined("a * b = b * a", t, t, rows, DEEP));
  }

  /**
   * Arrow-rs's defect, caught: a 61-digit product whose low 128 bits fall inside
   * {@code 10^38 - 1} must be null under LEGACY and TRY and a declined batch under ANSI, never
   * the wrapped value. A check that reads the low pair alone returns a value here.
   */
  @Test
  @DisplayName("a wrapped product whose low 128 bits fall inside 10^38 - 1 is null, never a "
      + "value")
  void wrappedProductIsNull() {
    var ta = new DecimalType(38, 0);
    var tb = new DecimalType(23, 0);
    BigInteger a = new BigInteger("77175736680830244327067381487379067960");
    BigInteger b = new BigInteger("20939809963070202291280");
    var rows = List.of(new Row(a, b), new Row(a.negate(), b), new Row(a, b.negate()),
        new Row(a.negate(), b.negate()), new Row(a, BigInteger.ZERO), new Row(a, BigInteger.ONE),
        new Row(BigInteger.ZERO, b), new Row(BigInteger.ONE, BigInteger.ONE), new Row(null, b));
    inMode(false, () -> {
      check("a * b = b * a", ta, tb, rows, DEEP);
      check("try_multiply(a, b) = b * a", ta, tb, rows, DEEP);
    });
    inMode(true, () -> checkedOrDeclined("a * b = b * a", ta, tb, rows, DEEP));
  }

  /**
   * A {@code BIGINT} beside a pair, its high word its sign: the product is 128 by 64, the
   * 64-bit side's terms dropped, either operand order, at the long's two extremes where the
   * check fires.
   */
  @Test
  @DisplayName("DECIMAL(20, 2) times a BIGINT answers at the long's two extremes, the 64-bit "
      + "operand on the right in either order")
  void decimalByBigintAtTheLongExtremes() {
    var t = new DecimalType(20, 2);
    BigInteger top = VarkaDecimalPairSuite.bound(t);
    BigInteger max = BigInteger.valueOf(Long.MAX_VALUE);
    BigInteger min = BigInteger.valueOf(Long.MIN_VALUE);
    var rows = List.of(new Row(max, top), new Row(min, top.negate()), new Row(max, BigInteger.ONE),
        new Row(min, BigInteger.ONE), new Row(BigInteger.ONE, top),
        new Row(BigInteger.ZERO, top), new Row(null, top), new Row(max, null));
    inMode(false, () -> {
      check("a * b = b * a", DataTypes.LongType, t, rows, DEEP);
      check("b * a = a * b", DataTypes.LongType, t, rows, DEEP);
      check("try_multiply(a, b) = b * a", DataTypes.LongType, t, rows, DEEP);
    });
    inMode(true, () -> {
      checkedOrDeclined("a * b = b * a", DataTypes.LongType, t, rows, DEEP);
      checkedOrDeclined("b * a = a * b", DataTypes.LongType, t, rows, DEEP);
    });
  }

  /**
   * Polars's test grid (`m7/READING_POLARS.md` 7): scales {@code {0, 1, 6, 18, 37, 38}} cubed,
   * the cells whose scale Spark keeps (row 363's cut the others), 200 seeded draws each from
   * {@code 10^e}, {@code 10^e / 2}, {@code 2^k}, the maximum and the maximum minus one at both
   * signs plus random values, against Spark's {@code Decimal}.
   */
  @Test
  @DisplayName("Polars's decimal grid, in the kept-scale cells, answers as Spark's")
  void polarsGrid() {
    int[] scales = {0, 1, 6, 18, 37, 38};
    for (int s1 : scales) {
      for (int s2 : scales) {
        // Two 38-digit operands type a product (77, s1 + s2), which Spark adjusts to
        // (38, max(s1 + s2 - 39, min(s1 + s2, 6))): the scale is kept exactly where the two
        // sum to 6 or fewer, and a larger one is row 363's cut.
        if (s1 + s2 > 6) {
          continue;
        }
        var ta = new DecimalType(38, s1);
        var tb = new DecimalType(38, s2);
        inMode(false, () -> check("a * b = b * a", ta, tb, polarsRows(ta, tb), DEEP));
      }
    }
  }

  /** The values Polars's grid draws from, at {@code t}'s precision. */
  private static List<BigInteger> polarsPool(DecimalType t) {
    BigInteger top = VarkaDecimalPairSuite.bound(t);
    var pool = new ArrayList<BigInteger>();
    for (int e = 0; e <= t.precision(); e++) {
      BigInteger p = BigInteger.TEN.pow(e);
      if (p.compareTo(top) <= 0) {
        pool.add(p);
        pool.add(p.negate());
      }
      BigInteger half = p.shiftRight(1);
      if (half.signum() > 0 && half.compareTo(top) <= 0) {
        pool.add(half);
        pool.add(half.negate());
      }
    }
    for (int k = 0; k < 127; k++) {
      BigInteger two = BigInteger.ONE.shiftLeft(k);
      if (two.compareTo(top) <= 0) {
        pool.add(two);
        pool.add(two.negate());
      }
    }
    pool.add(top);
    pool.add(top.negate());
    pool.add(top.subtract(BigInteger.ONE));
    pool.add(top.subtract(BigInteger.ONE).negate());
    return pool;
  }

  /** {@link #polarsPool}'s values drawn 200 times a row, a third of them random. */
  private static List<Row> polarsRows(DecimalType ta, DecimalType tb) {
    var r = new Random(362_000L + 100 * ta.scale() + tb.scale());
    List<BigInteger> pa = polarsPool(ta);
    List<BigInteger> pb = polarsPool(tb);
    var rows = new ArrayList<Row>();
    for (int i = 0; i < 200; i++) {
      BigInteger a = r.nextInt(3) == 0 ? draw(ta, r) : pa.get(r.nextInt(pa.size()));
      BigInteger b = r.nextInt(3) == 0 ? draw(tb, r) : pb.get(r.nextInt(pb.size()));
      rows.add(new Row(a, b));
    }
    rows.add(new Row(null, pb.get(0)));
    rows.add(new Row(pa.get(0), null));
    return rows;
  }

  /**
   * The checked product's guard is its mode's: LEGACY and TRY share the NULL guard, ANSI's is
   * FAIL, so two shapes.
   */
  @Test
  @DisplayName("a checked product compiles to one shape in LEGACY and TRY and another in ANSI")
  void twoShapesByMode() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(20, 2);
    var hashes = new String[3];
    inMode(false, () -> hashes[0] = VarkaDecimalPairSuite.shapeHash("a * b", ta, tb));
    inMode(true, () -> hashes[1] = VarkaDecimalPairSuite.shapeHash("a * b", ta, tb));
    hashes[2] = VarkaDecimalPairSuite.shapeHash("try_multiply(a, b)", ta, tb);
    assertEquals(hashes[0], hashes[2], "LEGACY and TRY share the NULL guard");
    assertNotEquals(hashes[0], hashes[1], "ANSI's guard is FAIL");
  }

  /**
   * 5,000 seeded products of every digit count, drawn in range so that ANSI answers them too,
   * each answer held to Spark's in LEGACY, ANSI and TRY.
   */
  @Test
  @DisplayName("5,000 seeded checked products answer as Spark's in every mode")
  void seededCheckedDraws() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(20, 2);
    BigInteger top = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    var rows = new ArrayList<Row>();
    var r = new Random(50362);
    while (rows.size() < 5000) {
      BigInteger a = draw(ta, r);
      BigInteger b = draw(tb, r);
      if (a.multiply(b).abs().compareTo(top) <= 0) {
        rows.add(new Row(a, b));
      }
    }
    inMode(false, () -> {
      check("a * b = b * a", ta, tb, rows, DEEP);
      check("try_multiply(a, b) = b * a", ta, tb, rows, DEEP);
    });
    inMode(true, () -> check("a * b = b * a", ta, tb, rows, DEEP));
  }

  /**
   * The long lane's cap refuses the shape, and the cap's words are {@code Analysis}'s: the
   * compiler reports the entry as over the emitter's fused budget, so the exact text is read
   * where the emitter throws it.
   */
  @Test
  @DisplayName("at maxChainDepth(16) the checked product is declined by the long lane's cap")
  void deeperThanTheCapDeclines() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(20, 2);
    VarkaEmitOptions capped = DEEP.toBuilder()
        .maxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH).build();
    assertNotEquals("fused", decline("a * b = b * a", ta, tb, capped),
        "the compiler declines the 28-level shape at the 16-level cap");
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(
        VarkaSqlResolve.parse("a * b = b * a", seq(columns)), seq(columns), DEEP,
        VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError("a * b = b * a does not fuse under DEEP"));
    IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
        () -> VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaCheckedProduct",
            compiled.fused().outputs(), compiled.fused().inputOrdinals().size(),
            compiled.fused().numLiterals(), null, null, capped));
    assertTrue(refused.getMessage().contains("chain deeper than MAX_CHAIN_DEPTH=16"),
        refused::getMessage);
  }

  /**
   * The checked product's two-lane refusals, each by the call that makes it: the root's, by
   * {@link VarkaKernelPlan#admit} over the stored product and the filter, and the value root's,
   * by the operands' reader, which declines a DECIMAL operand at two long lanes.
   */
  @Test
  @DisplayName("a checked product declines at two long lanes by its root stored or filtered, and "
      + "by its operands' reader as a value")
  void checkedProductTwoLaneRefusals() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(20, 2);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse("a * b", seq(columns)), "c");
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var projection = VarkaExpressionCompiler.compile(entries, seq(columns), DEEP)
        .orElseThrow(() -> new AssertionError("a * b does not fuse as an output"));
    Optional<VarkaKernelPlan.Refusal> refused = VarkaKernelPlan.admit(
        List.of(projection.outputs().get(0)), VarkaMatrixRuns.BASE, true);
    assertEquals(VarkaKernelPlan.TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON,
        refused.orElseThrow().reason());
    assertTrue(VarkaKernelPlan.admit(List.of(projection.outputs().get(0)),
        VarkaMatrixRuns.BASE, false).isEmpty());
    CompiledVarkaPredicate filter = VarkaExpressionCompiler.compilePredicate(
        VarkaSqlResolve.parse("a * b < b", seq(columns)), seq(columns), DEEP,
        VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError("a * b < b does not fuse"));
    var root = filter.fused().outputs().get(0);
    refused = VarkaKernelPlan.admit(List.of(root), VarkaMatrixRuns.BASE, true);
    assertEquals(VarkaKernelPlan.TWO_LANE_CONDITION_REASON, refused.orElseThrow().reason());
    assertTrue(VarkaKernelPlan.admit(List.of(root), VarkaMatrixRuns.BASE, false).isEmpty());
    // VarkaDecimalCompiler.TWO_LANE_READ_REASON, a constant of a class this package cannot see.
    String twoLane = "a DECIMAL operand of a projection entry, on an x86 host whose 64-bit "
        + "species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so "
        + "the decimal slots' load and check, and a lane pair's compares, would run the Vector "
        + "API's Java fallback, slower than the row engine (VARKA-597)";
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns), VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(twoLane, declines.get(declines.firstKey()).reason());
    assertTrue(VarkaExpressionCompiler.compile(entries, seq(columns), DEEP).isPresent());
  }

  /**
   * The cut product over 256 bits (`VARKA-363.md` 11.4.5): DECIMAL(38, 10) times
   * DECIMAL(38, 10) is DECIMAL(38, 6), its scale cut by 14 digits. {@code 10^19 * 10^19}
   * unscaled is {@code 10^24}; {@code (10^38 - 1)^2} needs 253 bits, so Spark nulls it under
   * LEGACY and TRY and raises on it under ANSI, where the batch declines.
   */
  @Test
  @DisplayName("a cut product of two DECIMAL(38, 10)s answers at DECIMAL(38, 6), and past the "
      + "38-digit bound nulls under LEGACY and TRY and declines the batch under ANSI")
  void wideCutProductAtScale() {
    var t = new DecimalType(38, 10);
    BigInteger edge = BigInteger.TEN.pow(19);
    BigInteger top = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    var rows = List.of(new Row(edge, edge), new Row(edge, edge.negate()),
        new Row(edge.negate(), edge), new Row(edge.negate(), edge.negate()),
        new Row(BigInteger.ZERO, BigInteger.ZERO), new Row(BigInteger.ONE, BigInteger.ONE),
        new Row(top, top), new Row(top, top.negate()), new Row(null, top), new Row(top, null));
    inMode(false, () -> checkStored("a * b", t, t, rows, DEEP));
    labelled("the DECIMAL(38, 6) cut", () -> storedOrDeclined("a * b", t, t, true, DEEP, rows));
  }

  /** Runs {@code body}, naming {@code label} in any assertion it fails. */
  private static void labelled(String label, Runnable body) {
    try {
      body.run();
    } catch (AssertionError e) {
      fail(label + ": " + e.getMessage());
    }
  }

  /**
   * The callers' triples (`VARKA-363.md` 3 item 2): arrow-rs's values, Comet's
   * {@code overflow_scale} and {@code overflow_precision} shapes, rapids' opposite-sign overflow,
   * {@code 5e37 * 2} and the 38-nines edge, every expected value Spark's {@code Decimal}. The
   * values are read at the type Spark's own rule gives, which for {@code (38, 18) * (38, 18)}
   * under the default is DECIMAL(38, 6): arrow-rs's 28-digit target is its kernel's scale
   * argument, not a type Spark's product rule reaches.
   */
  @Test
  @DisplayName("arrow-rs's, Comet's and rapids' product triples and the 10^38 edge answer as "
      + "Spark's Decimal")
  void callerTriples() {
    // arrow-rs's 123456789.555555555555555555 * 11.222222222222222222, and
    // 0.000000000000000001 * 1.555555555555555555, as DECIMAL(38, 18) unscaled values.
    var t18 = new DecimalType(38, 18);
    var a1 = new BigInteger("123456789555555555555555555");
    var b1 = new BigInteger("11222222222222222222");
    var arrowRows = List.of(new Row(a1, b1), new Row(a1.negate(), b1),
        new Row(BigInteger.ONE, new BigInteger("1555555555555555555")),
        new Row(BigInteger.ONE, new BigInteger("-1555555555555555555")),
        new Row(BigInteger.ZERO, b1), new Row(null, b1), new Row(a1, null));
    for (boolean ansi : new boolean[] {true, false}) {
      boolean mode = ansi;
      labelled("arrow-rs ANSI=" + mode,
          () -> inMode(mode, () -> checkStored("a * b", t18, t18, arrowRows, DEEP)));
    }
    // Comet's overflow_scale: 64053151420411946063694043751862251568 as DECIMAL(38, 0) times
    // 12345 as DECIMAL(10, 0), the scale kept and the check live.
    var t380 = new DecimalType(38, 0);
    var t100 = new DecimalType(10, 0);
    var comet = new BigInteger("64053151420411946063694043751862251568");
    var cometRows = List.of(new Row(comet, BigInteger.valueOf(12345)),
        new Row(comet.negate(), BigInteger.valueOf(12345)), new Row(BigInteger.ONE, BigInteger.ONE),
        new Row(BigInteger.ZERO, BigInteger.ZERO), new Row(null, BigInteger.valueOf(12345)),
        new Row(comet, null));
    inMode(false, () -> checkStored("a * b", t380, t100, cometRows, DEEP));
    labelled("Comet overflow_scale",
        () -> storedOrDeclined("a * b", t380, t100, true, DEEP, cometRows));
    // Comet's overflow_precision: DECIMAL(38, 37) times DECIMAL(10, 9), its scale cut by 11
    // digits with the check dead by the operands' bounds.
    var t3837 = new DecimalType(38, 37);
    var t109 = new DecimalType(10, 9);
    BigInteger top = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    BigInteger nine = BigInteger.TEN.pow(9).subtract(BigInteger.ONE);
    var precRows = List.of(new Row(top, nine), new Row(top.negate(), nine),
        new Row(BigInteger.ONE, BigInteger.ONE), new Row(BigInteger.ZERO, nine),
        new Row(null, nine), new Row(top, null));
    for (boolean ansi : new boolean[] {true, false}) {
      boolean mode = ansi;
      labelled("Comet overflow_precision ANSI=" + mode,
          () -> inMode(mode, () -> checkStored("a * b", t3837, t109, precRows, DEEP)));
    }
    // Rapids' 577694938495380589068894346.7625198736 as DECIMAL(37, 10) times
    // -1258508260891400005608241690.15647 as DECIMAL(33, 5): the opposite-sign overflow.
    var t3710 = new DecimalType(37, 10);
    var t335 = new DecimalType(33, 5);
    var ra = new BigInteger("5776949384953805890688943467625198736");
    var rb = new BigInteger("-125850826089140000560824169015647");
    var rapidsRows = List.of(new Row(ra, rb), new Row(ra, rb.negate()), new Row(BigInteger.ONE,
        BigInteger.ONE), new Row(BigInteger.ZERO, BigInteger.ZERO), new Row(null, rb),
        new Row(ra, null));
    inMode(false, () -> checkStored("a * b", t3710, t335, rapidsRows, DEEP));
    labelled("rapids", () -> storedOrDeclined("a * b", t3710, t335, true, DEEP, rapidsRows));
    // The 38-nines edge: 5e37 times 2 is 10^38, one past the bound, and (10^38 - 1) * 1 fits.
    var t38 = new DecimalType(38, 0);
    var t1 = new DecimalType(1, 0);
    BigInteger five = BigInteger.valueOf(5).multiply(BigInteger.TEN.pow(37));
    var edgeRows = List.of(new Row(five, BigInteger.valueOf(2)), new Row(top, BigInteger.ONE),
        new Row(top, BigInteger.ZERO), new Row(BigInteger.ONE, BigInteger.ONE),
        new Row(BigInteger.ZERO, BigInteger.ZERO), new Row(null, BigInteger.TWO),
        new Row(five, null));
    inMode(false, () -> checkStored("a * b", t38, t1, edgeRows, DEEP));
    labelled("the 10^38 edge", () -> storedOrDeclined("a * b", t38, t1, true, DEEP, edgeRows));
  }

  /**
   * The deepest cut: {@code DECIMAL(38, 38) * DECIMAL(38, 38)} is DECIMAL(38, 37), 39 digits
   * dropped. The product is below 1, so the check is dead by the operands' bounds and every mode
   * answers.
   */
  @Test
  @DisplayName("DECIMAL(38, 38) times DECIMAL(38, 38) cuts 39 digits and answers as Spark's")
  void cutByThirtyNineDigits() {
    var t = new DecimalType(38, 38);
    BigInteger top = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    var rows = List.of(new Row(top, top), new Row(top, top.negate()),
        new Row(top.negate(), top), new Row(top, BigInteger.ONE),
        new Row(BigInteger.ZERO, top), new Row(BigInteger.ONE, BigInteger.ONE),
        new Row(null, top), new Row(top, null));
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> check("a * b > 0", t, t, rows, DEEP));
    }
  }

  /**
   * Polars's grid (`m7/READING_POLARS.md` 7) in the cells whose scale Spark cuts, the kept-scale
   * cells being {@link #polarsGrid}'s: every pair of the scales {@code {0, 1, 6, 18, 37, 38}}
   * whose sum passes 6, 200 seeded draws each against Spark's {@code Decimal}.
   */
  @Test
  @DisplayName("Polars's decimal grid in the cut cells answers as Spark's")
  void polarsCutCells() {
    int[] scales = {0, 1, 6, 18, 37, 38};
    for (int s1 : scales) {
      for (int s2 : scales) {
        if (s1 + s2 <= 6) {
          continue;
        }
        var ta = new DecimalType(38, s1);
        var tb = new DecimalType(38, s2);
        inMode(false, () -> checkStored("a * b", ta, tb, polarsRows(ta, tb), DEEP));
      }
    }
  }

  /**
   * The wide cut's guard is its mode's: a live check shares the NULL guard between LEGACY and
   * TRY and has another under ANSI, whose guard is FAIL; a dead check is one kernel in all three
   * modes.
   */
  @Test
  @DisplayName("a live cut check compiles to two shapes by mode, a dead one to a single shape")
  void wideCutShapesByMode() {
    var live = new DecimalType(38, 10);
    var hashes = new ArrayList<String>();
    inMode(false, () -> hashes.add(shapeHash("a * b", live, live)));
    inMode(true, () -> hashes.add(shapeHash("a * b", live, live)));
    inMode(false, () -> hashes.add(shapeHash("try_multiply(a, b)", live, live)));
    assertEquals(hashes.get(0), hashes.get(2), "LEGACY and TRY share the NULL guard");
    assertEquals(2, new LinkedHashSet<>(hashes).size(), hashes::toString);
    var dead = new DecimalType(20, 10);
    var deadHashes = new ArrayList<String>();
    for (boolean ansi : new boolean[] {false, true}) {
      boolean mode = ansi;
      inMode(mode, () -> deadHashes.add(shapeHash("a * b", dead, dead)));
    }
    inMode(false, () -> deadHashes.add(shapeHash("try_multiply(a, b)", dead, dead)));
    assertEquals(1, new LinkedHashSet<>(deadHashes).size(), deadHashes::toString);
  }

  /**
   * A product class's key: its form (N, C, a one-digit cut over 128 bits or the 256-bit cut), and
   * for a cut its dividend's rung ({@link VarkaDecimalScale#BOUNDS}), {@code k}, whether the
   * check is live, and whether a 64-bit operand makes the product 128 by 64.
   */
  private record ProductClass(String form, int rung, int k, boolean live, boolean byLong) { }

  /** The result type Spark's own rule gives {@code t1 * t2} under {@code allow}. */
  private static DecimalType productType(DecimalType t1, DecimalType t2, boolean allow) {
    NumericEvalContext context = NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.LEGACY(),
        allow);
    return (DecimalType) new Multiply(new BoundReference(0, t1, true),
        new BoundReference(1, t2, true), context).dataType();
  }

  /**
   * The class of {@code t1 * t2} under one setting whose result is {@code result}, or null where
   * a long multiply (row 349) or the widening product (row 361) builds it.
   */
  private static ProductClass productClass(DecimalType t1, DecimalType t2, DecimalType result) {
    int p1 = t1.precision();
    int s1 = t1.scale();
    int p2 = t2.precision();
    int s2 = t2.scale();
    if (result.precision() <= 18) {
      return null;
    }
    boolean byLong = p1 <= 18 || p2 <= 18;
    if (result.scale() == s1 + s2) {
      if (p1 <= 18 && p2 <= 18) {
        return null;
      }
      return new ProductClass(p1 + p2 <= 38 ? "N" : "C", 0, 0, false, byLong);
    }
    int k = s1 + s2 - result.scale();
    BigInteger bound = BigInteger.TEN.pow(p1).subtract(BigInteger.ONE)
        .multiply(BigInteger.TEN.pow(p2).subtract(BigInteger.ONE));
    BigInteger ten = BigInteger.TEN.pow(k);
    boolean live = bound.add(ten.shiftRight(1)).divide(ten)
        .compareTo(BigInteger.TEN.pow(38).subtract(BigInteger.ONE)) > 0;
    int rung = 0;
    while (VarkaDecimalScale.BOUNDS.get(rung).compareTo(bound) < 0) {
      rung++;
    }
    return new ProductClass(p1 + p2 <= 38 ? "cut128" : "widecut", rung, k, live, byLong);
  }

  /** Why a product of {@code t1} and {@code t2} does not compile as an output, or empty. */
  private static Optional<String> outputDecline(DecimalType t1, DecimalType t2) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", t1), VarkaSqlResolve.column("b", t2));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse("a * b", seq(columns)), "c");
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns), AUTO_CAP,
        VarkaAdmission.NO_HOST_REFUSAL);
    return declines.isEmpty() ? Optional.empty()
        : Optional.of(declines.get(declines.firstKey()).reason());
  }

  /**
   * Why the product's comparison does not compile, or empty. The comparison is with a column of
   * the operands' type where the coercion leaves the product's type unchanged and only rescales
   * that column up by at most 18 digits (a pair's rescale; a long's is exact to 38)
   * ({@code a * b < a}); otherwise it is with a column of the product's own type
   * ({@code a * b < c}), so that no product is cast to another scale.
   */
  private static Optional<String> conditionDecline(DecimalType t1, DecimalType t2,
      DecimalType result) {
    boolean byFirst = t1.scale() <= result.scale()
        && (t1.precision() <= 18 || result.scale() - t1.scale() <= 18)
        && comparisonType(result, t1).equals(result);
    List<Attribute> columns = byFirst
        ? List.of(VarkaSqlResolve.column("a", t1), VarkaSqlResolve.column("b", t2))
        : List.of(VarkaSqlResolve.column("a", t1), VarkaSqlResolve.column("b", t2),
            VarkaSqlResolve.column("c", result));
    Expression e = VarkaSqlResolve.parse(byFirst ? "a * b < a" : "a * b < c", seq(columns));
    List<VarkaConjunctSpec> specs = VarkaExpressionCompiler.explainPredicate(e, seq(columns),
        AUTO_CAP, VarkaAdmission.NO_HOST_REFUSAL);
    for (VarkaConjunctSpec spec : specs) {
      if (spec.decline().isPresent()) {
        return Optional.of(spec.decline().get().reason());
      }
    }
    return Optional.empty();
  }

  /** The comparison's common type for a value of {@code result} and a column of {@code t}. */
  private static DecimalType comparisonType(DecimalType result, DecimalType t) {
    int scale = Math.max(result.scale(), t.scale());
    int range = Math.max(result.precision() - result.scale(), t.precision() - t.scale());
    int precision = scale + range;
    if (precision <= 38) {
      return new DecimalType(precision, scale);
    }
    return new DecimalType(38, Math.max(0, scale - (precision - 38)));
  }

  /**
   * Whether {@code reason} is the auto cap's, the deliberate skip the census names. The compiler
   * reports a shape over the cap as the emitter's fused budget, because the cap is one of
   * {@link VarkaLoopEmitter#fitsBudgets}' structural budgets; the emitter's own words,
   * {@code chain deeper than MAX_CHAIN_DEPTH=}, are read where it throws (this suite's
   * {@code deeperThanTheCapDeclines}). {@link VarkaDecimalPairSuite#AUTO_CAP} pins the method
   * byte budget to the defaults, so no other budget produces the fused-budget reason here.
   */
  private static boolean atTheCap(String reason) {
    return reason.contains("exceeds the emitter's fused budget")
        || reason.contains("chain deeper than MAX_CHAIN_DEPTH=");
  }

  /** Whether {@code reason} is the emitter's method byte budget, a size bound on one shape. */
  private static boolean overASizeBound(String reason) {
    return reason.contains("over the method budget");
  }

  /**
   * The products' class sweep (`VARKA-363.md` 363b2 test 8): every class one type pair reaches,
   * the first in the order {@code p1, s1, p2, s2}, compiled as an output and under a comparison
   * with a column at the session's auto cap ({@link VarkaDecimalPairSuite#AUTO_CAP}), once under
   * the default setting and once with {@code allowPrecisionLoss=false}, each settings' SQL
   * analysed under its own rule. A class is examined when one of its two shapes compiles, and
   * the shape that declines may then take the cap's reason or the emitter's method byte budget.
   * A class whose two shapes both decline is skipped only when each reason is the cap's, the
   * deliberate skip the census names; any other reason fails, because no product was emitted and
   * no answer checked. 180 classes are the 256-bit cut's under the default setting.
   */
  @Test
  @DisplayName("every product class compiles in one shape, or both shapes decline only at the "
      + "auto cap, in both settings")
  void productClassSweep() {
    for (boolean allow : new boolean[] {true, false}) {
      var first = new LinkedHashMap<ProductClass, DecimalType[]>();
      for (int p1 = 1; p1 <= 38; p1++) {
        for (int s1 = 0; s1 <= p1; s1++) {
          var t1 = new DecimalType(p1, s1);
          for (int p2 = 1; p2 <= 38; p2++) {
            for (int s2 = 0; s2 <= p2; s2++) {
              var t2 = new DecimalType(p2, s2);
              ProductClass c = productClass(t1, t2, productType(t1, t2, allow));
              if (c != null) {
                first.putIfAbsent(c, new DecimalType[] {t1, t2});
              }
            }
          }
        }
      }
      long wide = first.keySet().stream().filter(c -> c.form().equals("widecut")).count();
      assertEquals(allow ? 180 : 174, wide, () -> "the 256-bit cut's classes under allow="
          + allow);
      // The classes are keyed under the setting's own rule, and the SQL must be analysed under
      // the same one, or a false-setting class would compile as the default setting's type.
      boolean setting = allow;
      withPrecisionLoss(setting, () -> {
        int examined = 0;
        int skipped = 0;
        int capShape = 0;
        int size = 0;
        var failed = new ArrayList<String>();
        for (var e : first.entrySet()) {
          DecimalType t1 = e.getValue()[0];
          DecimalType t2 = e.getValue()[1];
          Optional<String> output = outputDecline(t1, t2);
          Optional<String> condition =
              conditionDecline(t1, t2, productType(t1, t2, setting));
          String where =
              e.getKey() + " over " + t1.simpleString() + ", " + t2.simpleString();
          if (output.isPresent() && condition.isPresent()) {
            // Neither shape answers. The cap is the deliberate skip the census names; any
            // other reason here emitted no product and checked no answer, so it fails.
            if (atTheCap(output.get()) && atTheCap(condition.get())) {
              skipped++;
            } else {
              failed.add(where + " declined as an output by " + output.get()
                  + " and under a comparison by " + condition.get());
            }
            continue;
          }
          examined++;
          // One shape answered. The other may decline for the cap's reason or the emitter's
          // method byte budget; any other reason is a form's gap and fails. AUTO_CAP pins the
          // method byte budget to its default, so a fused-budget refusal here is the cap's.
          for (Optional<String> reason : List.of(output, condition)) {
            if (reason.isPresent()) {
              if (atTheCap(reason.get())) {
                capShape++;
              } else if (overASizeBound(reason.get())) {
                size++;
              } else {
                failed.add(where + " declined by " + reason.get());
              }
            }
          }
        }
        assertTrue(failed.isEmpty(),
            () -> "these product classes have a decline the sweep does not accept, a reason "
                + "other than the cap's or a size bound's, or two declines not both the cap's: "
                + String.join("; ", failed));
        assertEquals(first.size(), examined + skipped, "every class is examined or skipped");
        System.out.println("product class sweep: " + first.size() + " classes, " + examined
            + " examined, " + skipped + " skipped, " + capShape
            + " with one shape at the cap"
            + (size == 0 ? "" : ", " + size + " with one shape over a size bound"));
      });
    }
  }

  /**
   * SPARK-45786's random test ported (`ArithmeticExpressionSuite`, "SPARK-45786: Decimal
   * multiply, divide, remainder, quot"): its generator's decimal strings, Multiply only, a
   * thousand draws through the kernel under both settings, the answer Spark's own {@code
   * Decimal}. The generator draws a type a row, so the rows are grouped by their type pair and
   * each group compiles once; a long product (row 349) is not a pair and is not drawn.
   */
  @Test
  @DisplayName("SPARK-45786's generator, a thousand Multiply draws, answers as Spark's under both "
      + "settings")
  void spark45786Generator() {
    record Types(DecimalType ta, DecimalType tb, boolean allow) { }
    var groups = new LinkedHashMap<Types, List<Row>>();
    var rand = new Random(45786);
    int drawn = 0;
    int wide = 0;
    while (drawn < 1000) {
      drawn++;
      int p1 = rand.nextInt(38) + 1; // 1 <= p1 <= 38
      int s1 = rand.nextInt(p1 + 1); // 0 <= s1 <= p1
      int p2 = rand.nextInt(38) + 1;
      int s2 = rand.nextInt(p2 + 1);
      BigInteger a = makeNum(p1, s1, rand);
      BigInteger b = makeNum(p2, s2, rand);
      var ta = new DecimalType(p1, s1);
      var tb = new DecimalType(p2, s2);
      for (boolean allow : new boolean[] {true, false}) {
        if (productType(ta, tb, allow).precision() <= 18) {
          continue;
        }
        groups.computeIfAbsent(new Types(ta, tb, allow), k -> new ArrayList<>())
            .add(new Row(a, b));
        wide++;
      }
    }
    for (var e : groups.entrySet()) {
      Types t = e.getKey();
      List<Row> rows = e.getValue();
      inMode(false, () -> withPrecisionLoss(t.allow(),
          () -> checkStored("a * b", t.ta(), t.tb(), rows, DEEP)));
    }
    assertEquals(1000, drawn);
    int through = wide;
    assertTrue(through >= 1000, () -> through + " wide draws through the kernel");
  }

  /** {@code ArithmeticExpressionSuite}'s SPARK-45786 generator: a value of {@code (p, s)}. */
  private static BigInteger makeNum(int p, int s, Random rand) {
    long int1 = rand.nextLong();
    long int2 = Math.abs(rand.nextLong());
    long frac1 = Math.abs(rand.nextLong());
    long frac2 = Math.abs(rand.nextLong());
    String ints = Long.toString(int1) + Long.toString(int2);
    int take = p - s + (int1 < 0 ? 1 : 0);
    String fracs = Long.toString(frac1) + Long.toString(frac2);
    String text = ints.substring(0, Math.min(take, ints.length())) + "."
        + fracs.substring(0, Math.min(s, fracs.length()));
    return new BigDecimal(text).movePointRight(s).toBigIntegerExact();
  }
}
