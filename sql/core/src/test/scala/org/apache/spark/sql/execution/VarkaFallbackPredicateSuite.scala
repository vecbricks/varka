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

package org.apache.spark.sql.execution

import org.apache.spark.SparkArithmeticException
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.catalyst.plans.PlanTest
import org.apache.spark.sql.execution.VarkaFallbackPredicate.Sharing
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.IntegerType

/**
 * The common subexpressions that the per-row predicate of Varka's filters eliminates, one
 * [[VarkaFallbackPredicate.Sharing]] at a time. The predicate is asked directly: in a plan, the
 * residual filter above the Varka node can raise an error that the predicate missed.
 */
class VarkaFallbackPredicateSuite extends PlanTest with VarkaTestWatchdog {

  private val a = AttributeReference("a", IntegerType)()
  private val b = AttributeReference("b", IntegerType)()
  private val c = AttributeReference("c", IntegerType)()
  private val n = AttributeReference("n", IntegerType)()

  // Of this row's sums, `a + c` alone overflows; `n` is NULL.
  private val row = InternalRow(Int.MaxValue, -1, 1, null)

  private def sum(x: Expression, y: Expression, z: Expression): Expression =
    Add(Add(x, y, EvalMode.ANSI), z, EvalMode.ANSI)

  private def keeps(
      condition: Expression,
      sharing: Sharing,
      skipForShortcut: Boolean = false,
      factoryMode: String = "CODEGEN_ONLY"): Boolean =
    withSQLConf(SQLConf.CODEGEN_FACTORY_MODE.key -> factoryMode,
        SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key -> "true",
        SQLConf.SUBEXPRESSION_ELIMINATION_SKIP_FOR_SHORTCUT_EXPR.key -> skipForShortcut.toString) {
      val predicate = VarkaFallbackPredicate.create(condition, Seq(a, b, c, n), sharing)
      predicate.initialize(0)
      predicate.eval(row)
    }

  private def raises(
      condition: Expression, sharing: Sharing, skipForShortcut: Boolean = false): Unit =
    intercept[SparkArithmeticException](keeps(condition, sharing, skipForShortcut))

  test("a null test reads no shared sum as Spark's compiled filter evaluates it, and reads it as " +
      "Predicate.create does") {
    val positive = GreaterThan(sum(a, b, c), Literal(0))
    val test = IsNotNull(sum(a, c, b))
    // In the second condition the first two conjuncts share the sum between themselves.
    for (condition <- Seq(And(positive, test),
        And(And(positive, GreaterThan(sum(a, b, c), Literal(1))), test))) {
      raises(condition, Sharing.FILTER_EXEC)
      raises(condition, Sharing.NONE)
      assert(keeps(condition, Sharing.PREDICATE))
      // The interpreted predicate, which takes the place of one whose code does not compile.
      intercept[SparkArithmeticException](
        keeps(condition, Sharing.FILTER_EXEC, factoryMode = "NO_CODEGEN"))
    }
  }

  test("a null test is no second use of a sum as Spark's compiled filter evaluates it") {
    // The NULL operand hides the sum, and the conjunct after it drops the row. In the second
    // condition two more conjuncts share another sum, so that there is one to eliminate.
    val hidden = Coalesce(Seq(GreaterThan(n, sum(a, c, b)), Literal.TrueLiteral))
    val conjuncts = Seq(hidden, LessThan(b, Literal(-5)), IsNotNull(sum(a, c, b)))
    val sharing =
      Seq(GreaterThan(sum(a, b, b), Literal(0)), GreaterThan(sum(a, b, b), Literal(1)))
    for (all <- Seq[Seq[Expression]](conjuncts, sharing ++ conjuncts)) {
      val condition = all.reduceLeft(And(_, _))
      assert(!keeps(condition, Sharing.FILTER_EXEC))
      assert(!keeps(condition, Sharing.NONE))
      raises(condition, Sharing.PREDICATE)
    }
  }

  test("the conjuncts after the first are searched under skipForShortcutExpr as Spark's compiled " +
      "filter searches them") {
    // The NULL operand hides the sum in the first conjunct, which drops the row.
    val condition = And(Coalesce(Seq(GreaterThan(n, sum(a, c, b)), Literal.FalseLiteral)),
      GreaterThan(sum(a, c, b), Literal(0)))
    raises(condition, Sharing.FILTER_EXEC, skipForShortcut = true)
    assert(!keeps(condition, Sharing.PREDICATE, skipForShortcut = true))
    assert(!keeps(condition, Sharing.NONE, skipForShortcut = true))
  }
}
