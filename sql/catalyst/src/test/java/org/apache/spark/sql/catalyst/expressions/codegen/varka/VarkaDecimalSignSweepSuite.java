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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;
import scala.runtime.BoxedUnit;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DecimalType;

/**
 * The census's class sweep for the decimal sign functions (VARKA-777): {@code abs}, the
 * negation, {@code try_abs} and {@code try_negative} take one operand and no coercion, so a
 * "form" of one is the operand's type alone. This suite compiles each of them over every
 * {@code DECIMAL(p, s)} with {@code 1 <= p <= 38} and {@code 0 <= s <= p}, both representations
 * (an unscaled long up to 18 digits, the lane pair above), as a projection's output and under a
 * comparison, with ANSI off and on, and fails on any form the compiler declines. The census
 * marks these entries {@code dec} (fused for every form) on this sweep and the coverage rows
 * (`VarkaCoverageSuite`), whose values are held to Spark's by the harness.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalSignSweepSuite {

  private static final List<String> OUTPUTS = List.of("abs(a)", "-a", "try_abs(a)",
      "try_negative(a)");
  private static final List<String> CONDITIONS = List.of("abs(a) >= a", "-a < a",
      "try_abs(a) >= a", "try_negative(a) < a", "abs(a) IS NULL", "(-a) IS NOT NULL");

  @Test
  @DisplayName("abs, negation, try_abs and try_negative fuse over every decimal type, as an "
      + "output and under a comparison, with ANSI off and on")
  void everyTypeFuses() {
    for (boolean ansi : new boolean[] {false, true}) {
      SQLConf conf = SQLConf.get().clone();
      conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
      SQLConf.withExistingConf(conf, () -> {
        var declined = new ArrayList<String>();
        int forms = 0;
        for (int p = 1; p <= 38; p++) {
          for (int s = 0; s <= p; s++) {
            var t = new DecimalType(p, s);
            List<Attribute> columns = List.of(VarkaSqlResolve.column("a", t));
            for (String sql : OUTPUTS) {
              forms++;
              Expression e = VarkaSqlResolve.parse(sql, seq(columns));
              NamedExpression entry = VarkaSqlResolve.named(e, "c");
              var d = VarkaExpressionCompiler.declines(
                  CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns),
                  VarkaMatrixRuns.BASE);
              if (!d.isEmpty()) {
                declined.add(sql + " over " + t.simpleString() + ": "
                    + d.get(d.firstKey()).reason());
              }
            }
            for (String sql : CONDITIONS) {
              forms++;
              Expression e = VarkaSqlResolve.parse(sql, seq(columns));
              var specs = VarkaExpressionCompiler.explainPredicate(e, seq(columns),
                  VarkaMatrixRuns.BASE, VarkaAdmission.NO_HOST_REFUSAL);
              String reason = specs.get(0).decline().map(x -> x.reason()).orElse("fused");
              if (!reason.equals("fused")) {
                declined.add(sql + " over " + t.simpleString() + ": " + reason);
              }
            }
          }
        }
        assertTrue(declined.isEmpty(), () -> "ANSI " + ansi + ", declined forms: "
            + declined.subList(0, Math.min(10, declined.size())));
        assertEquals(779 * (OUTPUTS.size() + CONDITIONS.size()), forms);
        System.out.println("sign sweep: ANSI " + ansi + ", " + forms + " forms, 0 declined");
        return BoxedUnit.UNIT;
      });
    }
  }
}
