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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.seq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import jdk.incubator.vector.LongVector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;
import scala.runtime.BoxedUnit;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.ExactDecimalBound;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

/**
 * The census's class sweep for the decimal comparisons and conditionals (VARKA-359's remainder):
 * the eight comparisons, {@code coalesce}, {@code if}, {@code CASE WHEN} and the functions the
 * optimizer rewrites to them ({@code ifnull}, {@code nvl}, {@code nvl2}, {@code nullif},
 * {@code nullifzero}, {@code between}) take two operands whose common type Spark's type
 * coercion picks, a cast of each to {@code (max(s1, s2) + max(p1 - s1, p2 - s2), max(s1, s2))}
 * (cut to 38 digits with the integral digits kept). A "form" is one such expression over an
 * ordered pair of the 32 decimal types in {@link #TYPES}, as a projection's output and under a
 * comparison, with ANSI off and on and {@code allowPrecisionLoss} both ways. The suite fails on
 * a form the compiler declines, but for the comparisons Spark makes exactly, which it counts
 * ({@link #comparesExactly}). The census marks the entries {@code dec} (fused for every form)
 * on this sweep and the coverage rows, whose values the harness holds to Spark's. At two long
 * lanes (128-bit hardware) a form the chain cap declines, and that fuses at four, is counted and
 * not failed: see {@link #real}.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalRescaleSweepSuite {

  /** The probe's types: precisions of both representations, five scales each. */
  static List<DecimalType> types() {
    var out = new ArrayList<DecimalType>();
    for (int p : new int[] {1, 9, 18, 19, 20, 28, 38}) {
      var scales = new java.util.TreeSet<Integer>(List.of(0, 1, p / 2, p - 1, p));
      for (int s : scales) {
        out.add(new DecimalType(p, s));
      }
    }
    return out;
  }

  private static final List<String> OUTPUTS = List.of("a = b", "a == b", "a <=> b", "a < b",
      "a <= b", "a > b", "a >= b", "equal_null(a, b)", "coalesce(a, b)", "if(c, a, b)",
      "CASE WHEN c THEN a ELSE b END", "ifnull(a, b)", "nvl(a, b)", "nvl2(c, a, b)",
      "nullif(a, b)", "nullifzero(a)", "a BETWEEN b AND a");

  /** Forms over {@code a} beside decimal literals, which coercion casts likewise. */
  private static final List<String> LITERALS = List.of("a = 1.5", "a < 0", "coalesce(a, 0)",
      "if(c, a, 0.5)", "a <=> 123456789012345678901234567890", "nvl(a, 1)", "nullif(a, 0.5)",
      "CASE WHEN c THEN a END");

  /**
   * Forms over {@code a} beside an int and a bigint column. Asserted (VARKA-359c) to decline only
   * at the emitter's budget, and only for {@link #WIDEST_SCALE_FORMS}:
   * an {@code INT}, {@code SMALLINT} or {@code TINYINT} cast straight into a wide choice type
   * ({@code coalesce(a, i)}, {@code CASE}, {@code nvl2}) and a {@code BIGINT} head of
   * {@code coalesce} or {@code ifnull} fuse at every other type.
   */
  private static final List<String> INTEGRAL = List.of("a = i", "i < a", "a >= l", "l <=> a",
      "equal_null(a, l)", "coalesce(a, i)", "coalesce(l, a)", "if(c, a, l)",
      "CASE WHEN c THEN i ELSE a END", "a BETWEEN i AND l", "ifnull(l, a)", "nvl2(c, a, i)",
      "coalesce(a, y)", "if(c, s, a)");

  /**
   * The choice forms of a {@code TINYINT}, {@code SMALLINT} or {@code INT} column beside
   * {@code DECIMAL(38, 37)} and {@code DECIMAL(38, 38)}, the two types whose cut by 9 or more
   * digits stands beside the column widened into the long chain. That tree holds two lanes, whose
   * cap is 32 at best ({@code VarkaEmitBudget.chainDepthCap}), and the cut alone is deeper: the
   * same forms fuse under an explicit {@code maxChainDepth} of 64, which is why a {@code BIGINT}
   * head (one lane, 64 at 256 bits) fuses at the same types. The cap, not a
   * missing arm.
   */
  private static final List<String> WIDEST_SCALE_FORMS = List.of("coalesce(a, i)",
      "CASE WHEN c THEN i ELSE a END", "nvl2(c, a, i)", "coalesce(a, y)", "if(c, s, a)");

  /** Output forms that decline for the cap, per mode, over the 32 types: 5 forms by 2. */
  private static final int INTEGRAL_BUDGET_OUTPUTS = 10;

  /** Condition forms that decline for the cap, per mode: none, Spark compares them exactly. */
  private static final int INTEGRAL_BUDGET_CONDITIONS = 0;

  /** A form that is no boolean is compared with {@code a}, as a condition's operand. */
  private static String condition(String sql) {
    boolean bool = sql.contains(" = ") || sql.contains(" == ") || sql.contains("<")
        || sql.contains(">") || sql.startsWith("equal_null") || sql.contains("BETWEEN");
    return bool ? sql : "(" + sql + ") >= a";
  }

  @Test
  @DisplayName("the comparisons and conditionals fuse over every pair of decimal types, as an "
      + "output and under a comparison, with ANSI and allowPrecisionLoss both ways")
  void everyPairFuses() {
    var types = types();
    var total = new int[1];
    for (boolean ansi : new boolean[] {false, true}) {
      for (boolean loss : new boolean[] {true, false}) {
        SQLConf conf = SQLConf.get().clone();
        conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
        conf.setConfString(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(),
            Boolean.toString(loss));
        SQLConf.withExistingConf(conf, () -> {
          var declined = new ArrayList<String>();
          var byReason = new TreeMap<String, Integer>();
          var byForm = new TreeMap<String, Integer>();
          int forms = 0;
          atTwoLanes = 0;
          atExactBound = 0;
          for (var ta : types) {
            for (var tb : types) {
              List<Attribute> columns = List.of(VarkaSqlResolve.column("a", ta),
                  VarkaSqlResolve.column("b", tb),
                  VarkaSqlResolve.column("c", DataTypes.BooleanType),
                  VarkaSqlResolve.column("i", DataTypes.IntegerType),
                  VarkaSqlResolve.column("l", DataTypes.LongType));
              List<String> own = tb.equals(types.get(0)) ? LITERALS : List.of();
              for (String sql : concat(OUTPUTS, own)) {
                forms++;
                var outReason = outDecline(sql, columns);
                if (outReason != null) {
                  note(declined, byReason, byForm, "out " + sql, ta, tb, outReason);
                }
                String cond = condition(sql);
                forms++;
                String condReason = condDecline(cond, columns);
                if (condReason != null) {
                  note(declined, byReason, byForm, "cond " + sql, ta, tb, condReason);
                }
              }
            }
          }
          System.out.println("rescale sweep: ANSI " + ansi + ", allowPrecisionLoss " + loss
              + ": " + forms + " forms, " + declined.size() + " declined");
          for (Map.Entry<String, Integer> x : byForm.entrySet()) {
            System.out.println("  form " + x.getKey() + ": " + x.getValue());
          }
          for (Map.Entry<String, Integer> x : byReason.entrySet()) {
            System.out.println("  reason " + x.getValue() + ": " + x.getKey());
          }
          for (String s : declined.subList(0, Math.min(5, declined.size()))) {
            System.out.println("  e.g. " + s);
          }
          if (atTwoLanes > 0) {
            System.out.println("  at " + HOST_LONG_LANES + " long lanes the row engine answers "
                + atTwoLanes + " forms that fuse at four (the chain cap, see the class comment)");
          }
          if (HOST_LONG_LANES == 2) {
            // Pinned so that the forms the row engine answers at 128 bits cannot grow unseen.
            assertEquals(TWO_LANE_BUDGET_FORMS, atTwoLanes);
          }
          total[0] += declined.size();
          assertEquals(2 * (OUTPUTS.size() * types.size() * types.size()
              + LITERALS.size() * types.size()), forms);
          checkIntegral(types, ansi, loss);
          System.out.println("  " + atExactBound + " forms Spark compares exactly decline");
          assertEquals(EXACT_BOUND_FORMS, atExactBound);
          return BoxedUnit.UNIT;
        });
      }
    }
    assertTrue(total[0] == 0, () -> total[0] + " forms declined");
  }

  /** The host's long lane count: 128-bit hardware (x86 at 128 bits, Neoverse-N2) has two. */
  private static final int HOST_LONG_LANES = LongVector.SPECIES_PREFERRED.length();

  /** The reason an entry declines for when its kernel's chain is deeper than the lane allows. */
  private static final String BUDGET = "exceeds the emitter's fused budget";

  /** Forms per mode that decline at two long lanes and fuse at four (x86 and Neoverse-N2). */
  private static final int TWO_LANE_BUDGET_FORMS = 1926;

  /** Forms per mode that decline for Spark's exact comparison, the integral ones included. */
  private static final int EXACT_BOUND_FORMS = 5960;

  /** Forms declined at two long lanes only, as the budget, counted by the sweep's last pass. */
  private static int atTwoLanes;

  /** Forms that decline for Spark's exact comparison, counted by the sweep's last pass. */
  private static int atExactBound;

  /**
   * Whether Spark compares {@code e}'s decimals exactly, through {@code ExactDecimalBound}: a
   * comparison whose common type drops fraction digits. No kernel holds that node (VARKA-810), so
   * the row engine answers the form, and the sweep counts it rather than failing on it.
   */
  private static boolean comparesExactly(Expression e) {
    return e.exists(x -> x instanceof ExactDecimalBound);
  }

  /**
   * Why {@code sql} as an output declines, or null where it fuses or where it declines at two
   * long lanes only (see {@link #real}).
   */
  private static String outDecline(String sql, List<Attribute> columns) {
    var entry = VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "o");
    var d = VarkaExpressionCompiler.declines(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns),
        VarkaMatrixRuns.CREDIT);
    String reason = d.isEmpty() ? null : d.get(d.firstKey()).reason();
    if (reason != null && comparesExactly((Expression) entry)) {
      atExactBound++;
      return null;
    }
    if (reason == null || HOST_LONG_LANES > 2 || !reason.equals(BUDGET)) {
      return reason;
    }
    var four = VarkaExpressionCompiler.declines(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns),
        VarkaMatrixRuns.CREDIT.withLanesOverride(4));
    return real(four.isEmpty() ? null : four.get(four.firstKey()).reason(), reason);
  }

  /** {@link #outDecline} for {@code cond} as a filter's condition. */
  private static String condDecline(String cond, List<Attribute> columns) {
    Expression ce = VarkaSqlResolve.parse(cond, seq(columns));
    String reason = predicateReason(ce, columns, VarkaMatrixRuns.CREDIT);
    if (reason != null && comparesExactly(ce)) {
      atExactBound++;
      return null;
    }
    if (reason == null || HOST_LONG_LANES > 2 || !reason.equals(BUDGET)) {
      return reason;
    }
    return real(predicateReason(ce, columns, VarkaMatrixRuns.CREDIT.withLanesOverride(4)),
        reason);
  }

  private static String predicateReason(Expression ce, List<Attribute> columns,
      VarkaEmitOptions options) {
    var specs = VarkaExpressionCompiler.explainPredicate(ce, seq(columns), options,
        VarkaAdmission.NO_HOST_REFUSAL);
    String reason = specs.get(0).decline().map(x -> x.reason()).orElse("fused");
    return reason.equals("fused") ? null : reason;
  }

  /**
   * At two long lanes a form that declines for the budget is the documented behaviour, not a
   * miss, where it fuses at four lanes: an auto {@code maxChainDepth} is 16 for a long-lane tree
   * at 128 bits and 64 from 256 ({@code VarkaEmitOptions}), and a rescale's wide constant
   * multiply, cut and check are deeper than 16, as the {@code VarkaCoverageSuite} rows of
   * VARKA-360c2 and VARKA-362b2 note ("fuses at four and eight long lanes only"); the row engine
   * answers. A form that declines at four lanes too, or for another reason, is a miss at every
   * width.
   */
  private static String real(String atFour, String atTwo) {
    if (atFour == null) {
      atTwoLanes++;
      return null;
    }
    return atTwo + " (and at four long lanes: " + atFour + ")";
  }

  /**
   * Holds the {@link #INTEGRAL} forms, as an output and under a comparison, to fusing but for
   * {@link #WIDEST_SCALE_FORMS}, which may decline for the budget and no other reason, and counts
   * them against {@link #INTEGRAL_BUDGET_OUTPUTS} and {@link #INTEGRAL_BUDGET_CONDITIONS}.
   */
  private static void checkIntegral(List<DecimalType> types, boolean ansi, boolean loss) {
    var stray = new ArrayList<String>();
    int outputs = 0;
    int conditions = 0;
    int forms = 0;
    for (var ta : types) {
      List<Attribute> columns = List.of(VarkaSqlResolve.column("a", ta),
          VarkaSqlResolve.column("c", DataTypes.BooleanType),
          VarkaSqlResolve.column("i", DataTypes.IntegerType),
          VarkaSqlResolve.column("l", DataTypes.LongType),
          VarkaSqlResolve.column("y", DataTypes.ByteType),
          VarkaSqlResolve.column("s", DataTypes.ShortType));
      for (String sql : INTEGRAL) {
        forms += 2;
        String out = outDecline(sql, columns);
        String cond = condDecline(condition(sql), columns);
        if (out != null) {
          outputs++;
        }
        if (cond != null) {
          conditions++;
        }
        for (String reason : Arrays.asList(out, cond)) {
          boolean cap = reason != null && reason.startsWith(BUDGET)
              && WIDEST_SCALE_FORMS.contains(sql) && ta.scale() >= 37;
          if (reason != null && !cap) {
            stray.add(sql + " over " + ta.simpleString() + ": " + reason);
          }
        }
      }
    }
    System.out.println("  integral column beside a decimal: ANSI " + ansi
        + ", allowPrecisionLoss " + loss + ": " + forms + " forms, " + outputs
        + " outputs and " + conditions + " conditions decline");
    assertTrue(stray.isEmpty(), () -> stray.size() + " integral forms decline outside the "
        + "chain-depth cap, first " + stray.subList(0, Math.min(5, stray.size())));
    assertEquals(INTEGRAL_BUDGET_OUTPUTS, outputs);
    assertEquals(INTEGRAL_BUDGET_CONDITIONS, conditions);
  }

  private static List<String> concat(List<String> a, List<String> b) {
    var all = new ArrayList<>(a);
    all.addAll(b);
    return all;
  }

  private static void note(List<String> declined, Map<String, Integer> byReason,
      Map<String, Integer> byForm, String form, DecimalType a, DecimalType b, String reason) {
    declined.add(form + " over " + a.simpleString() + ", " + b.simpleString() + ": " + reason);
    byReason.merge(reason.length() > 160 ? reason.substring(0, 160) : reason, 1, Integer::sum);
    byForm.merge(form, 1, Integer::sum);
  }
}
