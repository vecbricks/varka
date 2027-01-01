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

import scala.collection.immutable.Seq;

import org.apache.spark.sql.catalyst.expressions.And;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BasePredicate;
import org.apache.spark.sql.catalyst.expressions.BindReferences;
import org.apache.spark.sql.catalyst.expressions.CodeGeneratorWithInterpretedFallback;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.InterpretedPredicate;
import org.apache.spark.sql.catalyst.expressions.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.GeneratePredicate$;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaConjunctOrder;
import org.apache.spark.sql.catalyst.expressions.package$;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The per-row predicate behind Varka's filter nodes: what {@code Predicate.create} builds, except
 * that which common subexpressions the generated code eliminates is the caller's argument, a
 * {@link Sharing}, not the session's {@code subexpressionElimination.enabled}.
 *
 * <p>The argument is what Spark's own filter does in the same place, which the driver resolves
 * ({@code VarkaFilterExecBase.fallbackSharing}). Where Spark compiles the filter,
 * its whole-stage code eliminates common subexpressions only when one of them is not cheap
 * ({@code FilterExec.eliminatesSubexpressions}); without elimination each conjunct, and each
 * operand inside one, short-circuits. {@code GeneratePredicate} with elimination on evaluates a
 * shared {@code arr[5]} just before the first conjunct that always evaluates it, so for {@code
 * c + arr[5] > 0} it would raise under ANSI on a row whose {@code c} is NULL, where Spark's filter,
 * with the cheap {@code arr[5]} alone to share, answers (VARKA-541).
 *
 * <p>A compiled filter that does eliminate them also finds other ones than {@code
 * Predicate.create}, which searches the condition as a whole:
 *
 * <ul>
 *   <li>It evaluates the null tests of null-intolerant expressions apart, and shares nothing with
 *       them. In {@code coalesce(nullif(b, 1) + arr[i], 1) > 0 AND b < 0 AND arr[i] IS NOT NULL}
 *       the null test is no second use of {@code arr[i]}, which is then not read before the sum on
 *       a row whose {@code b} is 1. And {@code a + c + b IS NOT NULL} computes that sum, also
 *       beside {@code a + b + c > 0}, and raises where {@code a + c} overflows.
 *   <li>It searches each conjunct, where {@code
 *       spark.sql.subexpressionElimination.skipForShortcutExpr} limits the search of an {@code AND}
 *       to its first operand, and it evaluates an {@code AND} of conjuncts one by one, also one
 *       that is itself a common subexpression.
 * </ul>
 *
 * <p>As in {@code Predicate}, a code generation that fails, or the test-only
 * {@code spark.sql.codegen.factoryMode=NO_CODEGEN}, gives the interpreted predicate, which reads
 * the session's setting itself. Its elimination evaluates a subexpression lazily, at its first
 * use, so it never evaluates one earlier than the conjuncts do, with or without the argument.
 */
public final class VarkaFallbackPredicate {

  /** Which common subexpressions the generated predicate eliminates. */
  public enum Sharing {
    /** None: each conjunct, and each operand inside one, is evaluated where it stands. */
    NONE,
    /** Those of {@code Predicate.create} with subexpression elimination on. */
    PREDICATE,
    /**
     * Those of a whole-stage compiled {@code FilterExec} that eliminates any. They are searched in
     * the task, where {@code EquivalentExpressions} skips a conjunct that holds a subquery, which
     * {@code FilterExec}, compiled on the driver, does not.
     */
    FILTER_EXEC;

    /** What {@code Predicate.create} does under the session's setting. */
    static Sharing ofSession() {
      return SQLConf.get().subexpressionEliminationEnabled() ? PREDICATE : NONE;
    }
  }

  private VarkaFallbackPredicate() {
  }

  /**
   * The predicate of {@code condition} over rows of {@code childOutput}, which eliminates the
   * common subexpressions of {@code sharing}.
   */
  static BasePredicate create(Expression condition, Seq<Attribute> childOutput, Sharing sharing) {
    var factory = new CodeGeneratorWithInterpretedFallback<Expression, BasePredicate>() {
      @Override
      public BasePredicate createCodeGeneratedObject(Expression bound) {
        return switch (sharing) {
          case NONE -> GeneratePredicate$.MODULE$.generate(bound, false, false);
          case PREDICATE -> GeneratePredicate$.MODULE$.generate(bound, true, false);
          case FILTER_EXEC ->
              GeneratePredicate$.MODULE$.generate(
                  nullTestsApart(condition, childOutput), true, true);
        };
      }

      @Override
      public BasePredicate createInterpretedObject(Expression bound) {
        return new InterpretedPredicate(bound);
      }
    };
    return factory.createObject(bind(condition, childOutput));
  }

  private static Expression bind(Expression e, Seq<Attribute> childOutput) {
    return BindReferences.bindReference(e, package$.MODULE$.AttributeSeq(childOutput), false);
  }

  /**
   * {@code condition} bound to {@code childOutput}, with each conjunct that {@code FilterExec}
   * evaluates apart, the null test of a null-intolerant expression, as a {@link
   * VarkaNullTestApart}. The test is read before it is bound: a column is null-intolerant as an
   * attribute and not once bound.
   */
  private static Expression nullTestsApart(Expression condition, Seq<Attribute> childOutput) {
    if (condition instanceof And and) {
      return new And(nullTestsApart(and.left(), childOutput),
          nullTestsApart(and.right(), childOutput));
    }
    Expression bound = bind(condition, childOutput);
    return condition instanceof IsNotNull test && VarkaConjunctOrder.isNullIntolerant(test.child())
        ? new VarkaNullTestApart((IsNotNull) bound) : bound;
  }
}
