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

import java.util.EnumMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecimalCompiler.ProductForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.types.DecimalType;

/**
 * The decimal product's type rule against Spark's own (`VARKA-362.md` 11.4.1): every ordered
 * pair of the 779 decimal types with {@code 1 <= p <= 38} and {@code 0 <= s <= p}, under both
 * settings of {@code allowPrecisionLoss}, typed by Spark's {@code Multiply} and classed by the
 * compiler's {@link ProductForm}, whose counts are held to the shapes the plan's script found
 * ({@code results/VARKA-363-shapes.txt}). A pure function of the types, so the sweep is the
 * whole space.
 */
@VarkaSuite
public final class VarkaDecimalProductFormSuite {

  /** The counts of one setting, and the pairs at {@code p1 + p2 = 38} whose scale is kept. */
  private record Census(Map<ProductForm, Integer> forms, int keptAtThirtyEight) { }

  private static Census sweep(boolean allowPrecisionLoss) {
    var forms = new EnumMap<ProductForm, Integer>(ProductForm.class);
    int kept = 0;
    var context = NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.LEGACY(),
        allowPrecisionLoss);
    for (int p1 = 1; p1 <= 38; p1++) {
      for (int s1 = 0; s1 <= p1; s1++) {
        var t1 = new DecimalType(p1, s1);
        for (int p2 = 1; p2 <= 38; p2++) {
          for (int s2 = 0; s2 <= p2; s2++) {
            var t2 = new DecimalType(p2, s2);
            var result = (DecimalType) new Multiply(new BoundReference(0, t1, true),
                new BoundReference(1, t2, true), context).dataType();
            ProductForm form = ProductForm.of(t1, t2, result, p1 <= 18 && p2 <= 18);
            forms.merge(form, 1, Integer::sum);
            if (p1 + p2 == 38 && result.scale() == s1 + s2) {
              kept++;
            }
          }
        }
      }
    }
    return new Census(forms, kept);
  }

  @Test
  @DisplayName("the product's forms over every type pair match the plan's census under "
      + "allowPrecisionLoss = true")
  void withPrecisionLoss() {
    Census c = sweep(true);
    // The script's classes: 5644 of 349, 30077 of 361, 64068 shortcut pairs with P <= 38 and
    // 21574 capped ones whose scale is kept, 966 of them at P = 39, which the sharp shortcut
    // takes, and 485478 cut.
    assertEquals(966, c.keptAtThirtyEight());
    assertEquals(Map.of(ProductForm.LONG, 5644, ProductForm.WIDENING, 30077,
        ProductForm.SHORTCUT, 64068 + 966, ProductForm.COLUMN_SUM, 21574 - 966,
        ProductForm.CUT, 485478), c.forms());
  }

  @Test
  @DisplayName("the product's forms over every type pair match the plan's census under "
      + "allowPrecisionLoss = false")
  void withoutPrecisionLoss() {
    Census c = sweep(false);
    // bounded keeps the scale wherever s1 + s2 <= 38, so every pair at P = 39 keeps it: the
    // 966 kept and the 9616 cut under the default setting.
    assertEquals(966 + 9616, c.keptAtThirtyEight());
    assertEquals(Map.of(ProductForm.LONG, 5644, ProductForm.WIDENING, 30077,
        ProductForm.SHORTCUT, 64068 + 966 + 9616,
        ProductForm.COLUMN_SUM, 405782 - 966 - 9616, ProductForm.CUT, 101270), c.forms());
  }
}
