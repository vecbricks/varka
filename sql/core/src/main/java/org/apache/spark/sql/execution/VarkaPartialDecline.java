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
package org.apache.spark.sql.execution;

import java.util.List;
import java.util.Optional;

import org.apache.spark.sql.catalyst.expressions.Alias;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.PartialVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaOutputSpec;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;

/**
 * Whether a projection that fuses in part is left whole to Spark (VARKA-613), and why: when its
 * residual entries outnumber its fused ones and also outweigh them, an entry weighing the
 * operators of its expression.
 *
 * <p>Such a projection runs its kernel over each batch and evaluates its residual entries per
 * row outside whole-stage code, then merges the two, while Spark's own plan evaluates every
 * entry in one whole-stage loop over the batch. So the kernel wins only where the work it takes
 * off the row path outweighs what it adds, and with more residual entries than fused ones it
 * does not, under a columnar consumer as under a row one: on the EPYC 7763 runners, under a
 * {@code noop} write, the day-time baseline's {@code extract} of four fields, of which only the
 * day fuses, ran at 0.74x and 0.68x the row path at 256 bits and 0.56x and 0.51x at 128, while
 * three fused arithmetic entries beside one residual entry won at 256 bits, 1.40x and 1.32x over
 * the same column and 1.37x and 1.41x beside other columns ({@code VARKA-613.md} 11). So whether
 * the residual entries share the fused ones' columns does not decide it, the weight does. Both
 * must hold, so the rule declines no shape the count alone kept, and one expensive fused entry
 * beside two cheap residual ones, which the count would decline, keeps the kernel that carries
 * most of the work.
 *
 * <p>The rule is asked in {@link VarkaColumnarRule}'s pre stage, before the consumer is known, so
 * it applies under every consumer, and again in its post stage for a projection that stage meets.
 * A test's forced decline ({@link VarkaEmitOptions#forceResidualAt()}) is never declined here,
 * since the force exists to run the merge path.
 */
public final class VarkaPartialDecline {

  private VarkaPartialDecline() {
  }

  /**
   * Why {@code partial} is left to Spark, or empty when it keeps its kernel: empty for a
   * projection whose residual entries are no more in number or in weight than its fused ones,
   * those of every kernel together, and under a forced decline.
   * {@code projectList} is the projection's expressions, one per entry of
   * {@code partial.specs()}. A forwarded column weighs nothing.
   */
  public static Optional<String> reason(
      PartialVarkaProjection partial, List<? extends Expression> projectList,
      VarkaEmitOptions options) {
    if (options.forceResidualAt() != 0) {
      return Optional.empty();
    }
    int fused = 0;
    int residual = 0;
    int fusedWeight = 0;
    int residualWeight = 0;
    List<VarkaOutputSpec> specs = partial.specs();
    for (int i = 0; i < specs.size(); i++) {
      switch (specs.get(i)) {
        case VarkaOutputSpec.FusedOutput f -> {
          fused++;
          fusedWeight += weight(projectList.get(i));
        }
        case VarkaOutputSpec.KernelOutput k -> {
          fused++;
          fusedWeight += weight(projectList.get(i));
        }
        case VarkaOutputSpec.ForwardedOutput f -> { }
        case VarkaOutputSpec.ResidualOutput r -> {
          residual++;
          residualWeight += weight(projectList.get(i));
        }
      }
    }
    if (residual <= fused || residualWeight <= fusedWeight) {
      return Optional.empty();
    }
    return Optional.of("fuses in part, and its residual entries outnumber and outweigh its fused "
        + "ones, " + residual + " entries of " + residualWeight + " operators to " + fused
        + " of " + fusedWeight + ", so evaluating them per row would cost more than the kernel "
        + "saves (VARKA-613)");
  }

  /** The operators in {@code e}: its inner nodes, not counting an alias or a leaf. */
  private static int weight(Expression e) {
    int n = e instanceof Alias || e.children().isEmpty() ? 0 : 1;
    var children = e.children();
    for (int i = 0; i < children.size(); i++) {
      n += weight(children.apply(i));
    }
    return n;
  }
}
