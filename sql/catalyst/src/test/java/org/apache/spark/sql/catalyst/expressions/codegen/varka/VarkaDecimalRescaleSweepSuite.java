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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;
import scala.runtime.BoxedUnit;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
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
 * a form the compiler declines. The census marks the entries {@code dec} (fused for every form)
 * on this sweep and the coverage rows, whose values the harness holds to Spark's.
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
   * Forms over {@code a} beside an int and a bigint column. Reported, not asserted: they are
   * outside the census's claim, and a few decline at the emitter's budget (a cut of 28 digits
   * beside an int rescaled by 10^28) or for a choice's integral branch (VARKA-350).
   */
  private static final List<String> INTEGRAL = List.of("a = i", "i < a", "a >= l", "l <=> a",
      "equal_null(a, l)", "coalesce(a, i)", "coalesce(l, a)", "if(c, a, l)",
      "CASE WHEN c THEN i ELSE a END", "a BETWEEN i AND l", "ifnull(l, a)", "nvl2(c, a, i)");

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
                Expression e = VarkaSqlResolve.parse(sql, seq(columns));
                NamedExpression entry = VarkaSqlResolve.named(e, "o");
                var d = VarkaExpressionCompiler.declines(
                    CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns),
                    VarkaMatrixRuns.CREDIT);
                if (!d.isEmpty()) {
                  note(declined, byReason, byForm, "out " + sql, ta, tb,
                      d.get(d.firstKey()).reason());
                }
                String cond = condition(sql);
                forms++;
                Expression ce = VarkaSqlResolve.parse(cond, seq(columns));
                var specs = VarkaExpressionCompiler.explainPredicate(ce, seq(columns),
                    VarkaMatrixRuns.CREDIT, VarkaAdmission.NO_HOST_REFUSAL);
                String reason = specs.get(0).decline().map(x -> x.reason()).orElse("fused");
                if (!reason.equals("fused")) {
                  note(declined, byReason, byForm, "cond " + sql, ta, tb, reason);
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
          total[0] += declined.size();
          assertEquals(2 * (OUTPUTS.size() * types.size() * types.size()
              + LITERALS.size() * types.size()), forms);
          reportIntegral(types, ansi, loss);
          return BoxedUnit.UNIT;
        });
      }
    }
    assertTrue(total[0] == 0, () -> total[0] + " forms declined");
  }

  /** Prints how many {@link #INTEGRAL} forms decline, over the types, as an output. */
  private static void reportIntegral(List<DecimalType> types, boolean ansi, boolean loss) {
    int declined = 0;
    int forms = 0;
    for (var ta : types) {
      List<Attribute> columns = List.of(VarkaSqlResolve.column("a", ta),
          VarkaSqlResolve.column("c", DataTypes.BooleanType),
          VarkaSqlResolve.column("i", DataTypes.IntegerType),
          VarkaSqlResolve.column("l", DataTypes.LongType));
      for (String sql : INTEGRAL) {
        forms++;
        NamedExpression entry = VarkaSqlResolve.named(
            VarkaSqlResolve.parse(sql, seq(columns)), "o");
        if (!VarkaExpressionCompiler.declines(
            CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns),
            VarkaMatrixRuns.CREDIT).isEmpty()) {
          declined++;
        }
      }
    }
    System.out.println("  integral column beside a decimal, as an output (not asserted): ANSI "
        + ansi + ", allowPrecisionLoss " + loss + ": " + forms + " forms, " + declined
        + " declined");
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
