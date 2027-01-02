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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.BinaryArithmetic;
import org.apache.spark.sql.catalyst.expressions.ConditionalExpression;
import org.apache.spark.sql.catalyst.expressions.EquivalentExpressions;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.ExprUtils;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExpressionEquals;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.DoubleType;
import org.apache.spark.sql.types.FloatType;

/**
 * Whether a Varka projection or filter is left to Spark because Spark's subexpression elimination
 * would give two of its expressions one value that Varka computes twice, and the two values can
 * differ (VARKA-341).
 *
 * <p>Spark groups the expressions of one projection, or the conjuncts of one filter, by
 * {@code semanticEquals}, which compares {@code canonicalized} forms, and evaluates each group
 * of two or more always-evaluated uses once, giving every member of the group the value of the
 * first one in the list. For a projection that holds in the whole-stage projection, the
 * generated {@code UnsafeProjection} and the interpreted one alike, whenever
 * {@code spark.sql.subexpressionElimination.enabled} is on, the default; a filter eliminates
 * where {@code FilterExec.eliminatesSubexpressions} says so, or, not compiled whole-stage, under
 * the same setting. A canonical form sorts the children of {@code greatest} and {@code least}
 * and flattens and sorts a chain of {@code +} or of {@code *}. So {@code greatest(a, b)} and
 * {@code greatest(b, a)} are one group, as are {@code (a + b) + c} and {@code a + (b + c)}. On
 * {@code FLOAT} and {@code DOUBLE} values the members differ: {@code greatest(-0.0, 0.0)} is
 * {@code -0.0} and {@code greatest(0.0, -0.0)} is {@code 0.0}, two NaNs give the first one's
 * bits, and {@code (0.1 + 0.2) + 0.3} is {@code 0.6000000000000001} where
 * {@code 0.1 + (0.2 + 0.3)} is {@code 0.6}. Spark answers every member with the first member's
 * value; a Varka kernel evaluates each member as written. A filter of Spark's leaves out a group
 * that no conjunct always evaluates, and evaluates a member itself in a conjunct before the first
 * that does (SPARK-60774); such a group is counted here all the same, which costs its filter the
 * kernel and changes no answer.
 *
 * <p>A chain of three or more operands also differs by their order where it can overflow on the way
 * and give NULL for it, or be rounded. Over an INT row {@code (2147483647, -1, 1)},
 * {@code try_add(try_add(a, c), b)} is NULL and {@code try_add(try_add(a, b), c)} is 2147483647.
 * A {@code DECIMAL} chain does so outside ANSI once a step's exact type passes 38 digits, and
 * under ANSI, where an overflow raises, once a step gives up digits of its scale. Integral
 * {@code +} and {@code *} that wrap give one value in any order.
 *
 * <p>Until Varka shares one value as Spark does, such an operator declines: when a group has two
 * members that are not the same expression, one of them holds a floating {@code greatest},
 * {@code least}, {@code +} or {@code *}, or such a chain, and one of them is in an expression the
 * kernel computes. Members that are the same expression give the same value, so sharing them is
 * harmless, and a group whose members are all left to Spark's own per-row evaluation is shared
 * there as Spark shares it.
 *
 * <p>A projection also declines where the members raise on different rows, as
 * {@code a + b + c} and {@code a + c + b} do under ANSI ({@link #raisesElsewhere}). For a filter,
 * whose conjuncts do not all run on every row, {@code VarkaColumnarRule.raisesAlike} decides that.
 *
 * <p>The setting is read when the rule plans the query; a plan reused after the setting changes
 * keeps the decision it was planned with.
 */
public final class VarkaSharedOrderDecline {

  private VarkaSharedOrderDecline() {
  }

  /**
   * One of Spark's groups: {@code common}, its first member, whose value Spark gives every member,
   * and the members as they are written in the expressions the kernel computes and in those the
   * row path does.
   */
  private record Group(Expression common, List<Expression> inKernel, List<Expression> onRows) {
    Stream<Expression> members() {
      return Stream.concat(inKernel.stream(), onRows.stream());
    }
  }

  /**
   * Why an operator over {@code expressions} is left to Spark, or empty when it keeps its
   * kernel. {@code fused} says, for each expression, whether the kernel computes it; the groups
   * are Spark's, over all of them in order. Members are compared as written, so an attribute has
   * to be spelled alike wherever it stands. {@code projection} says whether the operator is a
   * projection, whose errors are then compared too, and not a filter. Empty when
   * {@code eliminates}, whether Spark's operator eliminates common subexpressions, is false.
   */
  public static Optional<String> reason(List<Expression> expressions, List<Boolean> fused,
      boolean eliminates, boolean projection) {
    if (!eliminates || !fused.contains(true)) {
      return Optional.empty();
    }
    var equivalent = new EquivalentExpressions(
        SQLConf.get().subexpressionEliminationSkipForShotcutExpr());
    for (Expression e : expressions) {
      equivalent.addExprTree(e, equivalent.addExprTree$default$2());
    }
    var groups = new LinkedHashMap<ExpressionEquals, Group>();
    for (Expression common : CollectionConverters.asJava(equivalent.getCommonSubexpressions())) {
      groups.put(new ExpressionEquals(common),
          new Group(common, new ArrayList<>(), new ArrayList<>()));
    }
    if (groups.isEmpty()) {
      return Optional.empty();
    }
    for (int i = 0; i < expressions.size(); i++) {
      collect(expressions.get(i), fused.get(i), groups);
    }
    for (Group group : groups.values()) {
      Expression common = group.common();
      Optional<Expression> unlike =
          group.members().filter(member -> !member.equals(common)).findFirst();
      if (group.inKernel().isEmpty() || unlike.isEmpty()) {
        continue;
      }
      // A step of one member can pass 38 digits where no step of the first does.
      boolean ordered = group.members().anyMatch(VarkaSharedOrderDecline::ordered);
      if (ordered || (projection && raisesElsewhere(group, expressions, fused))) {
        return Optional.of("holds " + common.sql() + " and " + unlike.get().sql()
            + ", which Spark's subexpression elimination evaluates once and which can "
            + (ordered ? "differ" : "raise an error on different rows")
            + " by their operands' order (VARKA-341)");
      }
    }
    return Optional.empty();
  }

  /**
   * Whether a projection's kernel, with the entries it leaves to the row path, would raise an
   * error that Spark does not, or skip one, for a group whose members are not all the same
   * expression. Spark computes the first member, {@code common}, on every row and no other. The
   * row path computes the members it holds, so they have to be {@code common}. The kernel can hold
   * others: it declines the batch of a row on which one of them raises, and the fallback projects
   * that batch as Spark does. But it has to decline for {@code common} too, so one of its
   * expressions has to compute it on every row. Where only the row path computes {@code common},
   * the answer is true, although that path may raise alike.
   *
   * <p>One operation that can raise, over operands that cannot, raises on the same rows whichever
   * operand comes first, as {@code a + b} and {@code b + a} do.
   */
  private static boolean raisesElsewhere(Group group, List<Expression> expressions,
      List<Boolean> fused) {
    Expression common = group.common();
    if (ExprUtils.canEvaluateUnconditionally(common) || CollectionConverters
        .asJava(common.children()).stream().allMatch(ExprUtils::canEvaluateUnconditionally)) {
      return false;
    }
    if (group.onRows().stream().anyMatch(member -> !member.equals(common))) {
      return true;
    }
    for (int i = 0; i < expressions.size(); i++) {
      if (fused.get(i) && computedOnEveryRow(expressions.get(i), common)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether the kernel of a fused expression {@code e} computes {@code sub}, as it is written, on
   * every row, and so declines the batch of a row on which it raises. A kernel computes every
   * operand, whatever the others are, and only the arms of a choice are checked on the rows that
   * take them alone ({@code VarkaEmitOptions.guardUnderArm}): an arm counts where every other one
   * holds {@code sub} too.
   */
  static boolean computedOnEveryRow(Expression e, Expression sub) {
    if (e.equals(sub)) {
      return true;
    }
    if (e instanceof ConditionalExpression choice) {
      return CollectionConverters.asJava(choice.alwaysEvaluatedInputs()).stream()
              .anyMatch(input -> computedOnEveryRow(input, sub))
          || CollectionConverters.asJava(choice.branchGroups()).stream()
              .anyMatch(group -> group.nonEmpty() && CollectionConverters.asJava(group).stream()
                  .allMatch(branch -> computedOnEveryRow(branch, sub)));
    }
    return CollectionConverters.asJava(e.children()).stream()
        .anyMatch(child -> computedOnEveryRow(child, sub));
  }

  /** Whether {@code e} holds a node whose value depends on its operands' order. */
  private static boolean ordered(Expression e) {
    if (e.dataType() instanceof DoubleType || e.dataType() instanceof FloatType) {
      if (e instanceof Greatest || e instanceof Least || e instanceof Add
          || e instanceof Multiply) {
        return true;
      }
    } else if (e instanceof Add || e instanceof Multiply) {
      var node = (BinaryArithmetic) e;
      if (orderedChain(node, node.left()) || orderedChain(node, node.right())) {
        return true;
      }
    }
    var children = e.children();
    for (int i = 0; i < children.size(); i++) {
      if (ordered(children.apply(i))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code node}, a {@code +} or {@code *} over no floating value, and its operand
   * {@code child} are one chain, which Spark reorders, whose value depends on the order: one that
   * is NULL after an overflow on the way, or a {@code DECIMAL} one that can be rounded.
   */
  private static boolean orderedChain(BinaryArithmetic node, Expression child) {
    if (!(child instanceof BinaryArithmetic inner) || inner.getClass() != node.getClass()
        || !inner.evalContext().equals(node.evalContext())) {
      return false;
    }
    if (node.dataType() instanceof DecimalType) {
      return changesDecimal(node) || changesDecimal(inner);
    }
    return EvalMode.TRY().equals(node.evalMode());
  }

  /**
   * Whether a {@code DECIMAL} {@code +} or {@code *} can give another value than the exact one:
   * rounded, where its type keeps less than the exact scale, or NULL for an overflow.
   */
  private static boolean changesDecimal(BinaryArithmetic node) {
    if (!(node.left().dataType() instanceof DecimalType l)
        || !(node.right().dataType() instanceof DecimalType r)
        || !(node.dataType() instanceof DecimalType result)) {
      return true;
    }
    boolean product = node instanceof Multiply;
    int scale = product ? l.scale() + r.scale() : Math.max(l.scale(), r.scale());
    int precision = product
        ? l.precision() + r.precision() + 1
        : Math.max(l.precision() - l.scale(), r.precision() - r.scale()) + scale + 1;
    return result.scale() < scale || (precision > DecimalType.MAX_PRECISION()
        && !EvalMode.ANSI().equals(node.evalMode()));
  }

  /**
   * Adds {@code e} and each of its subtrees that is in one of {@code groups} to that group.
   * {@code fused} says whether the kernel computes {@code e}.
   */
  private static void collect(Expression e, boolean fused, Map<ExpressionEquals, Group> groups) {
    Group group = groups.get(new ExpressionEquals(e));
    if (group != null) {
      (fused ? group.inKernel() : group.onRows()).add(e);
    }
    var children = e.children();
    for (int i = 0; i < children.size(); i++) {
      collect(children.apply(i), fused, groups);
    }
  }
}
