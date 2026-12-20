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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.types.DecimalType;

/**
 * The lane ops of the 128-bit pair's comparisons and null test (`m8/VARKA-359.md` 10.4 and 11.7
 * prediction 1), pinned on the scale of {@code dev/varka_emit.sh --table}: the invocations of the
 * vector classes in {@code loopDense0} over two {@code DECIMAL(38, 2)} columns, each expression
 * compiled alone as a projection's one output. A column's shared load and its {@code 10^p}
 * check cost ten lane calls however many of its words a body reads; an operator adds its own
 * word compares, the mask calls that join them being a {@code VectorMask} count this scale
 * leaves out. A change that moves one of these numbers is a change to what the pair's kernels
 * cost, and says so here before a benchmark does.
 *
 * <p>Emitted at four long lanes, where the pair fuses on every host: at two it is the Java
 * fallback (`m8/VARKA-359.md` 11.4). In a JVM of its own for the species, as the suites that
 * emit the pair at several widths are (VARKA-246).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalOpCountSuite {

  private static final int LANES = 4;
  private static final DecimalType TYPE = new DecimalType(38, 2);
  private static final String CLASS_NAME = "org.apache.spark.sql.varka.execution.VarkaFusedOpCount";

  /** The vector classes whose invocations the table counts, as {@code VarkaEmitDump} counts. */
  private static final List<String> OWNERS =
      List.of("IntVector", "LongVector", "DoubleVector", "Vector");

  /** A column's shared load of its slots, the two rearranges and the six compares of its check. */
  private static final int LOAD_AND_CHECK = 10;

  /** {@code sql} compiled alone as a projection's output, and its {@code loopDense0}'s lane ops. */
  private static int laneOps(String sql) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", TYPE), VarkaSqlResolve.column("b", TYPE));
    var childOutput = CollectionConverters.asScala(columns).toSeq();
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, childOutput), "c");
    var options = VarkaMatrixRuns.BASE.withLanesOverride(LANES);
    CompiledVarkaProjection fused = VarkaExpressionCompiler.compile(
            CollectionConverters.asScala(List.of(entry)).toSeq(), childOutput, options)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse as an output"));
    byte[] bytes = VarkaLoopEmitter.emit(CLASS_NAME, fused.outputs(),
        fused.inputOrdinals().size(), fused.numLiterals(), null, null, options);
    int sum = 0;
    for (String owner : OWNERS) {
      sum += VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
          "jdk.incubator.vector." + owner);
    }
    return sum;
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a wide comparison costs its two columns' loads and checks and the word compares "
      + "of its operator, and a null test one column's load and check")
  void comparisonsAndNullTest() {
    // The word compares of 2.5: x < y is LT(hi), EQ(hi) and ULT(lo); x = y is EQ(hi) and EQ(lo);
    // x <> y is its negation; x <=> y is the null-safe equality of each word.
    var expected = Map.of(
        "a < b", 2 * LOAD_AND_CHECK + 3,
        "a = b", 2 * LOAD_AND_CHECK + 2,
        "a <> b", 2 * LOAD_AND_CHECK + 2,
        "a <=> b", 2 * LOAD_AND_CHECK + 2,
        "a IS NULL", LOAD_AND_CHECK);
    for (var entry : expected.entrySet()) {
      assertEquals(entry.getValue(), laneOps(entry.getKey()),
          () -> entry.getKey() + " over two DECIMAL(38, 2) columns at " + LANES + " long lanes");
    }
  }
}
