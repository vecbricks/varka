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

package org.apache.spark.sql.catalyst.expressions.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataTypes;

/**
 * The numeric functions that a projection leaves to the row path at two long lanes on x86
 * (VARKA-689): the floating remainders, {@code factorial}, {@code asinh}, {@code acosh}, the
 * logarithms, the roundings and the casts that the never-slower gate timed slower under a count and
 * under a max, each with its reason there and its kernel on a host with more lanes, and the
 * neighbours that keep their kernels. {@code VarkaTwoLaneDefault128Suite} runs the refused ones.
 */
@VarkaSuite
public final class VarkaTwoLaneMathSuite {

  private static final Seq<Attribute> COLUMNS = CollectionConverters.asScala(List.<Attribute>of(
      VarkaSqlResolve.column("b", DataTypes.BooleanType),
      VarkaSqlResolve.column("i", DataTypes.IntegerType),
      VarkaSqlResolve.column("l", DataTypes.LongType),
      VarkaSqlResolve.column("x", DataTypes.DoubleType),
      VarkaSqlResolve.column("x2", DataTypes.DoubleType),
      VarkaSqlResolve.column("f", DataTypes.FloatType),
      VarkaSqlResolve.column("f2", DataTypes.FloatType))).toSeq();

  /** Each expression refused in both modes with its reason. */
  private static final Map<String, String> REFUSED = Map.ofEntries(
      Map.entry("x % x2", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("x % 2.5D", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("mod(x, x2)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("pmod(x, x2)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("try_mod(x, x2)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("f % f2", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("pmod(f, f2)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("factorial(i)", VarkaKernelPlan.TWO_LANE_FACTORIAL_REASON),
      Map.entry("asinh(x)", VarkaKernelPlan.TWO_LANE_INVERSE_HYPERBOLIC_REASON),
      Map.entry("acosh(x)", VarkaKernelPlan.TWO_LANE_INVERSE_HYPERBOLIC_REASON),
      Map.entry("ln(x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("log(x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("log(x2, x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("log(2.0D, x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("log2(x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("log10(x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("log1p(x)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
      Map.entry("rint(x)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("round(x, 2)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("bround(x, 2)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("truncate(x, 2)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("round(l, -1)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("bround(l, -1)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("bround(l, -19)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
      Map.entry("CAST(x AS BOOLEAN)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
      Map.entry("CAST(l > 5 AS DOUBLE)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
      Map.entry("CAST(l > 5 AS FLOAT)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
      Map.entry("CAST(b AS BIGINT)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
      // Inside another function and inside a choice.
      Map.entry("abs(x % x2) + 1.0D", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("CASE WHEN x > 1.0D THEN x % 2.5D ELSE x END",
          VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
      Map.entry("greatest(factorial(i), l)", VarkaKernelPlan.TWO_LANE_FACTORIAL_REASON),
      Map.entry("IF(x > 1.0D, ln(x), x2)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON));

  /** Each cast refused under ANSI, whose range guard LEGACY does not have. */
  private static final Map<String, String> REFUSED_UNDER_ANSI = Map.of(
      "CAST(x AS TINYINT)", VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON,
      "CAST(f AS BIGINT)", VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON,
      "CAST(l AS TINYINT)", VarkaKernelPlan.TWO_LANE_CHECK_REASON,
      "CAST(l AS SMALLINT)", VarkaKernelPlan.TWO_LANE_CHECK_REASON,
      "CAST(CAST(l AS INT) AS FLOAT)", VarkaKernelPlan.TWO_LANE_CHECK_REASON);

  private static final List<String> KEPT = List.of(
      "atanh(x)", "sinh(x)", "x * 2.0D", "i % 7", "pmod(i, 7)", "round(x, 0)", "round(l, -12)",
      "truncate(l, -2)", "round(i, -1)", "try_cast(x AS INT)", "try_cast(l AS INT)",
      "CAST(l AS INT)", "CAST(f AS INT)", "CAST(f AS BOOLEAN)", "CAST(b AS DOUBLE)",
      "CAST(b AS INT)", "l > 5");

  /** The reasons {@code sql} declines with, resolved under the ANSI mode {@code ansi}. */
  private static List<String> reasons(String sql, boolean ansi, boolean twoLanes) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
    Expression e =
        SQLConf.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, COLUMNS));
    Seq<NamedExpression> entry =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    // At the unknown level the plan refuses a conversion to BIGINT by a reason of its own.
    return VarkaExpressionCompiler.declines(entry, COLUMNS,
        VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL),
        new VarkaAdmission(Set.of(), twoLanes)).values().stream().map(VarkaDecline::reason)
        .toList();
  }

  @Test
  @DisplayName("the forms timed slower decline at two long lanes, each by its reason, a guarded "
      + "cast under ANSI alone, and fuse where 64-bit masks are instructions")
  void declines() {
    for (boolean ansi : new boolean[] {false, true}) {
      REFUSED.forEach((sql, reason) -> {
        assertEquals(List.of(reason), reasons(sql, ansi, true), sql + ", ansi " + ansi);
        assertEquals(List.of(), reasons(sql, ansi, false), sql + ", ansi " + ansi);
      });
      REFUSED_UNDER_ANSI.forEach((sql, reason) -> {
        assertEquals(ansi ? List.of(reason) : List.of(), reasons(sql, ansi, true), sql);
        assertEquals(List.of(), reasons(sql, ansi, false), sql + ", ansi " + ansi);
      });
    }
  }

  @Test
  @DisplayName("their neighbours keep their kernels at two long lanes")
  void kept() {
    for (String sql : KEPT) {
      assertEquals(List.of(), reasons(sql, true, true), sql);
    }
  }
}
