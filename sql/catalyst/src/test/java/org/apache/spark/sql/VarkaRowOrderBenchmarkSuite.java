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

package org.apache.spark.sql;

import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.VarkaRowOrderBenchmark.Keys;
import org.apache.spark.sql.VarkaRowOrderBenchmark.Order;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The checks of {@link VarkaRowOrderBenchmark} in every build, so that a wrong loop fails a pull
 * request and not a runner dispatch. The loops are written by hand and read no emit option, so the
 * option matrix runs the suite at the defaults alone.
 */
@VarkaSuite
public final class VarkaRowOrderBenchmarkSuite {

  /** One row, a batch shorter than any vector, one that ends inside a vector, and the timed. */
  private static final int[] ROWS = {1, 3, 1_001, 4_096, 10_000};

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("every arm that orders a batch gives the positions an object sort gives")
  void ordering() {
    for (int n : ROWS) {
      for (Keys keys : Keys.values()) {
        for (Order order : Order.values()) {
          VarkaRowOrderBenchmark.ordering(keys, order, n, 2)
              .forEach(VarkaRowOrderBenchmark.Arm::verify);
        }
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("every arm that moves columns moves each row, and a column put back is as it was")
  void moving() {
    for (int n : ROWS) {
      for (Order order : Order.values()) {
        VarkaRowOrderBenchmark.moving(order, n, 2).forEach(VarkaRowOrderBenchmark.Arm::verify);
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the check for order sees one fall at any row, and none in equal keys")
  void oneFall() {
    int n = 67;
    for (int fall = 0; fall < n; fall++) {
      int at = fall;
      // The keys rise by one every other row, and at row `fall` start again from the least.
      int[] ints = IntStream.range(0, n).map(i -> i < at || at == 0 ? i / 2 + 1 : 0).toArray();
      long[] longs = IntStream.of(ints).asLongStream().toArray();
      boolean inOrder = fall == 0;
      assertEquals(inOrder, VarkaRowOrderBenchmark.inOrderByRow(ints), "ints, row " + fall);
      assertEquals(inOrder, VarkaRowOrderBenchmark.inOrderByRow(longs), "longs, row " + fall);
      assertEquals(inOrder, VarkaRowOrderBenchmark.inOrderByVector(ints),
          "ints by vector, row " + fall);
      assertEquals(inOrder, VarkaRowOrderBenchmark.inOrderByVector(longs),
          "longs by vector, row " + fall);
    }
  }
}
