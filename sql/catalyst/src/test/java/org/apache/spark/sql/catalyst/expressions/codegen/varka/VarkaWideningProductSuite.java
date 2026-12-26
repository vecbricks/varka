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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkStored;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.inMode;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.compile;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.seq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import scala.jdk.javaapi.CollectionConverters;
import scala.runtime.BoxedUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.EqualTo;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.Row;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

/**
 * The widening decimal multiply, two 64-bit values into 128 bits (`m8/VARKA-361.md` 3, its tests
 * 1 to 4 at the SQL level), compiled from SQL by the real compiler and run over Arrow vectors at
 * every width by {@link VarkaDecimalPairSuite}'s harness, each answer held to Spark's own
 * expression, interpreted and generated. The product is read through a comparison and as a
 * projection's output, the pair's store. The rows are every pair of the word edges, the limb
 * edges ({@code 1}, {@code 2^31} and {@code 2^32 - 1} in each 32-bit limb, at both signs), the
 * precisions' bounds, the planted carry's witnesses of each sign class
 * (`results/VARKA-361-planted-carry.txt`), a seeded draw of every digit count, and every null
 * pattern. The kernel tests run under {@link VarkaDecimalPairSuite#DEEP}, the options of a wide
 * decimal shape. In a JVM of its own, for the several species (VARKA-246).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaWideningProductSuite {

  /** The comparisons each type pair's product is read through. */
  private static final List<String> FORMS = List.of("a * b < b", "a * b >= a", "a * b > 0",
      "a * b = b * a", "try_multiply(a, b) <= b", "(a * b) IS NULL");

  /**
   * The planted middle column's first witnesses in a million draws within 18 digits, one with
   * one negative operand and one with two, and {@code -(10^18 - 1)} squared, which the row's text
   * names but the planted order answers right (`results/VARKA-361-planted-carry.txt`).
   */
  static final long[][] WITNESSES = {
      {818970913745787777L, -37375742756067484L},
      {-122646352919130545L, -34701017952321210L},
      {-999999999999999999L, -999999999999999999L}};

  /** The values of {@code t}'s limb edges within its bound, at both signs. */
  private static List<BigInteger> limbEdges(DataType t) {
    var out = new ArrayList<BigInteger>();
    for (long limb : new long[] {1L, 1L << 31, (1L << 32) - 1}) {
      for (int k = 0; k < 2; k++) {
        BigInteger v = BigInteger.valueOf(limb).shiftLeft(32 * k);
        // A value and its negation both go in only where the column holds both: a long's
        // 2^63 lives at Long.MIN_VALUE alone (VARKA-361).
        if (inRange(v, t) && inRange(v.negate(), t)) {
          out.add(v);
          out.add(v.negate());
        }
      }
    }
    return out;
  }

  /** Whether {@code v} is a value a column of {@code t} holds: the magnitude up to a decimal's,
   *  and the signed long range for a {@code BIGINT}, whose {@code -2^63} the magnitude's bound
   *  reaches. */
  private static boolean inRange(BigInteger v, DataType t) {
    BigInteger bound = VarkaDecimalPairSuite.bound(t);
    if (t instanceof DecimalType) {
      return v.abs().compareTo(bound) <= 0;
    }
    return v.compareTo(bound.negate()) >= 0
        && v.compareTo(bound.subtract(BigInteger.ONE)) <= 0;
  }

  /** A seeded value of {@code t}: any digit count up to its bound, either sign. */
  private static BigInteger draw(DataType t, Random r) {
    BigInteger bound = VarkaDecimalPairSuite.bound(t);
    int digits = bound.toString().length();
    BigInteger v = new BigInteger(70, r).mod(BigInteger.TEN.pow(1 + r.nextInt(digits)));
    v = v.min(bound);
    // A long column holds [-2^63, 2^63-1], so the magnitude's top is reachable only below zero.
    return r.nextBoolean() ? v.negate().max(bound.negate())
        : v.min(BigInteger.ONE.shiftLeft(63).subtract(BigInteger.ONE));
  }

  /**
   * Every pair of {@code ta}'s and {@code tb}'s word and limb edges, the witnesses that fit both
   * types, 256 seeded pairs, and the null patterns of {@link VarkaDecimalPairSuite#rows}.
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
    for (long[] w : WITNESSES) {
      var a = BigInteger.valueOf(w[0]);
      var b = BigInteger.valueOf(w[1]);
      if (inRange(a, ta) && inRange(b, tb)) {
        rows.add(new Row(a, b));
        rows.add(new Row(b, a));
      }
    }
    var r = new Random(361);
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

  private static void checkAll(DataType ta, DecimalType tb, List<String> forms) {
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (String sql : forms) {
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
   * Two decimals within 18 digits whose product passes 18, q6's {@code DECIMAL(15, 2)} pair among
   * them, and a {@code BIGINT} under coercion's cast beside one, up to {@code DECIMAL(18, 4)},
   * and the product as an output beside each form: alone, as {@code try_multiply}, negated and
   * summed with itself, which Spark types within 38 digits for the pairs that keep to 37.
   */
  @Test
  @DisplayName("the widening product answers as Spark's in every mode, on the word and limb "
      + "edges, the planted carry's witnesses and a seeded draw")
  void wideningProducts() {
    record Types(DataType ta, DecimalType tb) { }
    for (Types t : List.of(new Types(new DecimalType(15, 2), new DecimalType(15, 2)),
        new Types(new DecimalType(9, 2), new DecimalType(9, 2)),
        new Types(new DecimalType(18, 2), new DecimalType(18, 2)),
        new Types(new DecimalType(17, 0), new DecimalType(18, 4)),
        new Types(DataTypes.LongType, new DecimalType(9, 2)),
        new Types(DataTypes.LongType, new DecimalType(18, 4)))) {
      boolean decimal = t.ta() instanceof DecimalType;
      // The null probe over a BIGINT's cast declines (row 350's integral sources), so a BIGINT's
      // product is read through the comparisons alone.
      checkAll(t.ta(), t.tb(), decimal ? FORMS : FORMS.subList(0, FORMS.size() - 1));
      var stored = new ArrayList<>(List.of("a * b", "try_multiply(a, b)", "-(a * b)"));
      // The sum of two products is one digit wider: it fuses only where that is still 38.
      int digits = (decimal ? ((DecimalType) t.ta()).precision() : 20) + t.tb().precision() + 1;
      if (digits <= 37) {
        stored.add("a * b + a * b");
      }
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          for (String sql : stored) {
            checkStored(sql, t.ta(), t.tb(), DEEP);
          }
        });
      }
    }
    checkAll(DataTypes.LongType, new DecimalType(9, 2),
        List.of("CAST(a AS DECIMAL(20, 0)) * CAST(a AS DECIMAL(20, 0)) > 0",
            "CAST(a AS DECIMAL(20, 0)) * CAST(a AS DECIMAL(20, 0)) >= a"));
  }

  /** The widening multiplies of the first conjunct's one output, in build order. */
  private static List<WideMul> wideMuls(String sql, DataType ta, DecimalType tb) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    var found = new ArrayList<WideMul>();
    var seen = new HashSet<VarkaVectorIR>();
    for (VarkaVectorIR root : compile(sql, columns).fused().outputs()) {
      collect(root, seen, found);
    }
    return found;
  }

  private static void collect(VarkaVectorIR node, Set<VarkaVectorIR> seen, List<WideMul> out) {
    if (!seen.add(node)) {
      return;
    }
    if (node instanceof WideMul m) {
      out.add(m);
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      collect(child, seen, out);
    }
  }

  /**
   * A constant operand on either side: one limb for {@code 0}, {@code 3}, {@code 10^9} and
   * {@code 2^32 - 1}, whose limb is all ones, and two for {@code 10^12} and a negative one.
   */
  @Test
  @DisplayName("a constant multiplier answers as Spark's, one limb below 2^32 and two otherwise")
  void constantMultipliers() {
    var ta = new DecimalType(18, 2);
    var tb = new DecimalType(9, 2);
    List<String> oneLimb = List.of("a * 3 > b", "a * 100 > b", "a * 4294967295 >= b",
        "3 * a > b");
    List<String> twoLimbs = List.of("a * 4294967296 > b", "a * 999999999999999999 > b",
        "a * -7 <= b", "a * 1000000000000 < b");
    checkAll(ta, tb, oneLimb);
    checkAll(ta, tb, twoLimbs);
    checkAll(ta, tb, List.of("a * 0 = b"));
    for (String sql : oneLimb) {
      var muls = wideMuls(sql, ta, tb);
      assertEquals(2, muls.size(), sql);
      assertTrue(muls.stream().allMatch(WideMul::rightOneLimb), () -> sql + ": " + muls);
    }
    for (String sql : twoLimbs) {
      var muls = wideMuls(sql, ta, tb);
      assertEquals(2, muls.size(), sql);
      assertTrue(muls.stream().noneMatch(WideMul::rightOneLimb), () -> sql + ": " + muls);
    }
  }

  /**
   * The type rule against Spark's own (`VARKA-361.md` 11.3 decision 4): over every ordered pair
   * of a {@code DECIMAL(p, s)} within 18 digits or a {@code BIGINT} (190 types, 36100 pairs),
   * under both settings of {@code allowPrecisionLoss}, the compiler fuses where Spark's result
   * is within 18 digits (row 349's long multiply), keeps the scale {@code s1 + s2}, or cuts it
   * by one digit (part 363a3), which only a {@code BIGINT} beside {@code DECIMAL(18, s)} for
   * {@code s > 6} under precision loss does.
   */
  @Test
  @DisplayName("the compiler fuses a widening product exactly where Spark keeps the scale, "
      + "under both settings of allowPrecisionLoss")
  void typeRule() {
    var types = new ArrayList<DataType>();
    for (int p = 1; p <= 18; p++) {
      for (int s = 0; s <= p; s++) {
        types.add(new DecimalType(p, s));
      }
    }
    types.add(DataTypes.LongType);
    assertEquals(190, types.size());
    var wrong = new ArrayList<String>();
    int[] counts = new int[3]; // long multiplies, kept scales and cut scales of one setting
    int[] kept = new int[2];
    for (boolean allow : new boolean[] {true, false}) {
      withPrecisionLoss(allow, () -> {
        counts[0] = counts[1] = counts[2] = 0;
        for (DataType ta : types) {
          for (DataType tb : types) {
            List<Attribute> columns =
                List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
            // Two BIGINT columns multiply as longs, so that pair is read under the casts
            // coercion puts over a BIGINT beside a decimal.
            String sql = ta instanceof DecimalType || tb instanceof DecimalType ? "a * b = a * b"
                : "CAST(a AS DECIMAL(20, 0)) * CAST(b AS DECIMAL(20, 0)) = "
                    + "CAST(a AS DECIMAL(20, 0)) * CAST(b AS DECIMAL(20, 0))";
            Expression product = VarkaSqlResolve.parse(sql, seq(columns));
            var type = (DecimalType) ((Multiply) ((EqualTo) product).left()).dataType();
            var spec = VarkaExpressionCompiler.explainPredicate(product, seq(columns), DEEP,
                VarkaAdmission.NO_HOST_REFUSAL).get(0);
            String got = spec.decline().map(d -> d.reason()).orElse("fused");
            // A BIGINT is read as its cast to DECIMAL(20, 0), whose scale is 0.
            int scales = scaleOf(ta) + scaleOf(tb);
            boolean cut = type.precision() > 18 && type.scale() != scales;
            counts[type.precision() <= 18 ? 0 : cut ? 2 : 1]++;
            // Part 363a3: every cut in this sweep is by one digit, its product within 128
            // bits, so it fuses too; a wider cut still declines naming row 363.
            if (!got.equals("fused")) {
              wrong.add(ta.simpleString() + " * " + tb.simpleString()
                  + " (allowPrecisionLoss " + allow + "): " + got);
            }
          }
        }
        kept[allow ? 0 : 1] = counts[1];
        assertEquals(allow ? 24 : 0, counts[2]);
        assertEquals(5644, counts[0]);
      });
    }
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " pairs disagree, the first: "
        + wrong.subList(0, Math.min(10, wrong.size())));
    assertEquals(30432, kept[0]);
    assertEquals(30456, kept[1]);
  }

  private static int scaleOf(DataType t) {
    return t instanceof DecimalType d ? d.scale() : 0;
  }

  @Test
  @DisplayName("a widening product compiles to one kernel in LEGACY, ANSI and TRY")
  void oneKernelInEveryMode() {
    for (DataType ta : List.of(new DecimalType(15, 2), DataTypes.LongType)) {
      var tb = new DecimalType(15, 2);
      List<Attribute> columns =
          List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
      var kernels = new ArrayList<Object>();
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> kernels.add(compile("a * b < b", columns).fused().outputs()));
      }
      kernels.add(compile("try_multiply(a, b) < b", columns).fused().outputs());
      assertEquals(1, new LinkedHashSet<>(kernels).size(), () -> kernels.toString());
    }
  }

  @Test
  @DisplayName("a widening product as an output is stored as its two words in every mode, with "
      + "the bitmap validity pass off too")
  void storedProductsWithoutTheBitmapPass() {
    var t = new DecimalType(15, 2);
    for (boolean first : new boolean[] {false, true}) {
      VarkaEmitOptions options = DEEP.toBuilder().validityByBitmap(false)
          .denseValidityOnce(false).validityOrFirst(first).build();
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> checkStored("a * b", t, t, options));
      }
    }
  }

  /** The decline reason of {@code sql} as a projection's one output, or "fused". */
  private static String outputDecline(String sql, DataType ta, DecimalType tb,
      VarkaAdmission admission) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    var entry = VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "c");
    var declines = VarkaExpressionCompiler.declines(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), DEEP, admission);
    return declines.isEmpty() ? "fused" : declines.get(declines.firstKey()).reason();
  }

  @Test
  @DisplayName("a product past 18 digits that is two words as a value, over a pair or with a "
      + "cut scale declines naming its row, and at two long lanes the two-lane reason")
  void productsThatDecline() {
    var open = VarkaAdmission.NO_HOST_REFUSAL;
    var t15 = new DecimalType(15, 2);
    // Under a consumer of one long the cast's own row speaks (row 364's); under a cast, a
    // choice or a pick the product's two words are row 359's, as a sum's are.
    for (String sql : List.of("CAST(a * b AS BIGINT)", "CAST(try_multiply(a, b) AS BIGINT)")) {
      assertTrue(outputDecline(sql, t15, t15, open).contains("row 364's"), sql);
    }
    assertEquals("a cast, a negation, a choice or a pick over decimals wider than 18 digits is "
        + "rows 350, 359 and 363's", outputDecline("CAST(a * b AS DECIMAL(10, 2))", t15, t15,
        open));
    // BIGINT * DECIMAL(18, 10) is DECIMAL(39, 10) exact, capped at 38 with the scale cut by
    // one digit: part 363a3's product, a value now (363a3's test 6).
    var cutT = new DecimalType(18, 10);
    withPrecisionLoss(true, () -> {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> VarkaDecimalPairSuite.checkStored("a * b", DataTypes.LongType, cutT,
            VarkaDecimalPairSuite.DEEP));
      }
      inMode(false, () -> VarkaDecimalPairSuite.checkStored("try_multiply(a, b)",
          DataTypes.LongType, cutT, VarkaDecimalPairSuite.DEEP));
    });
    // A product over an operand past 18 digits whose operands' digits sum to 38 or fewer is the
    // shortcut's (VARKA-362), so it is a value now: its two words under the pair's store.
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a * b", new DecimalType(20, 2), new DecimalType(17, 2),
          DEEP));
    }
    // A kept-scale product past 38 operand digits is form C, the checked column sum
    // (VARKA-362b2), so it is a value too: its words under the pair's store. LEGACY only, since
    // the suite's own rows overflow the check, which ANSI raises on (VarkaDecimalProductSuite
    // holds the three modes).
    inMode(false, () -> checkStored("a * b", new DecimalType(20, 2), new DecimalType(20, 2),
        DEEP));
    // VarkaDecimalCompiler.TWO_LANE_READ_REASON, a constant of a class this package cannot see.
    String twoLane = "a DECIMAL operand of a projection entry, on an x86 host whose 64-bit "
        + "species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so "
        + "the decimal slots' load and check, and a lane pair's compares, would run the Vector "
        + "API's Java fallback, slower than the row engine (VARKA-597)";
    var host = new VarkaAdmission(Set.of(), true);
    assertEquals(twoLane, outputDecline("a * b", t15, t15, host));
    assertEquals(twoLane, outputDecline("CAST(a * b < b AS INT)", t15, t15, host));
    assertEquals("fused", outputDecline("a * b", t15, t15, open));
  }
}
