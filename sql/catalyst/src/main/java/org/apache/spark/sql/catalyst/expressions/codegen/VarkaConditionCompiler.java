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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;
import java.util.stream.Stream;

import javax.annotation.Nullable;

import scala.Tuple2;
import scala.jdk.javaapi.CollectionConverters;
import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.And;
import org.apache.spark.sql.catalyst.expressions.BinaryComparison;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.CaseWhen;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.EqualNullSafe;
import org.apache.spark.sql.catalyst.expressions.EqualTo;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GreaterThan;
import org.apache.spark.sql.catalyst.expressions.GreaterThanOrEqual;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.In;
import org.apache.spark.sql.catalyst.expressions.InSet;
import org.apache.spark.sql.catalyst.expressions.IsNaN;
import org.apache.spark.sql.catalyst.expressions.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.IsNull;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.LessThan;
import org.apache.spark.sql.catalyst.expressions.LessThanOrEqual;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NaNvl;
import org.apache.spark.sql.catalyst.expressions.Not;
import org.apache.spark.sql.catalyst.expressions.Or;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypeId;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * Two families of the compiler, each with its own switch (VARKA-318). The predicate family is the
 * three-valued conditions - comparisons, {@code IN} over date literals, the validity predicates
 * and the connectives - compiled by {@link #compileCond} for a filter's mask root and for the
 * conditions of the value-side conditionals. The condition family is those conditionals,
 * {@code IF}, {@code CASE WHEN} and {@code coalesce}, which fold onto {@code IfElse} over the
 * predicate family's conditions.
 *
 * <p>{@link #arm} is the condition family's one entry from the chain
 * {@code VarkaExpressionCompiler} dispatches through, in the form {@code VarkaIntervalCompiler}
 * set: a {@code switch} that tests and deconstructs a node and returns the lowering as a deferred
 * call, or {@code null} for a node the family does not claim; {@link #condArm} is the predicate
 * family's claim in the same form. {@code compilePredicate} reaches {@link #compileCond} and the
 * balanced {@link #andFold} directly.
 *
 * <p>The literal and input tables are the classifier's {@link VarkaSlotTable}s.
 */
final class VarkaConditionCompiler {


  private VarkaConditionCompiler() {
  }

  /**
   * The arm that claims {@code e}, or {@code null}: the conditional arms of {@code compileNode},
   * {@code IF}, {@code CASE WHEN} and {@code coalesce}, in their original order.
   */
  static VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      // A choice whose branches are booleans is a condition, not a value: the predicate family's
      // (condArm), so the two families claim disjoint nodes.
      case If expr when !expr.dataType().equals(DataTypes.BooleanType) ->
          () -> ifElse(expr, inputs, literals, sink);
      // A boolean CASE WHEN and a boolean coalesce are conditions too: the predicate family's.
      case CaseWhen c when c.dataType().equals(DataTypes.BooleanType) -> null;
      case Coalesce c when c.dataType().equals(DataTypes.BooleanType) -> null;
      // With no ELSE the missing branch is the null of the result's lane (NullValue), which
      // makes nulls from valid inputs, so the kernel takes the masked body for every batch.
      // CASE WHEN right-folds into nested IfElse - SQL's first-match semantics is
      // exactly nested if-else. Compilation runs in query order (branches left to right, then
      // the ELSE) so input ordinals and literal slots register deterministically in reading
      // order; only the fold is right-associative.
      case CaseWhen expr -> () -> caseWhen(expr, inputs, literals, sink);
      // Coalesce right-folds onto the validity condition: `coalesce(a, b)` is
      // `IfElse(IsNotNull(a), a, b)`, whose masked validity - (kT & valid(a)) | (~kT & valid(b))
      // with kT = valid(a) - reduces to valid(a) | valid(b), exactly SQL's coalesce. Every
      // operand before the last must be a bare column read as plain values, of any lane - a
      // decimal column, its own node, is not one (the IsNotNull child restriction); `nvl`/`ifnull`
      // arrive here already rewritten to Coalesce by the optimizer, and `nvl2` arrives as
      // `If(IsNotNull(...), ...)` and rides the same condition node.
      case Coalesce c when c.children().nonEmpty() ->
          () -> compileCoalesce(c, CollectionConverters.asJava(c.children()), 0, inputs,
              literals, sink);
      // `nanvl(a, b)` is `IF(isnan(a), b, a)`: `isnan` is false on a null `a`, so the answer is
      // `a` and null there, as `NaNvl.eval` has it.
      case NaNvl n -> () -> nanvl(n, inputs, literals, sink);
      default -> null;
    };
  }

  /**
   * The lowering of {@code IF}: the condition, the two branches and, only then, whether they
   * share a lane.
   */
  private static Optional<VarkaVectorIR> ifElse(
      If expr,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Cond> cond = compileCond(expr.predicate(), inputs, literals, sink);
    if (cond.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> thenNode =
        choiceValue(expr.trueValue(), expr, inputs, literals, sink);
    if (thenNode.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> elseNode =
        choiceValue(expr.falseValue(), expr, inputs, literals, sink);
    if (elseNode.isEmpty()) {
      return Optional.empty();
    }
    Cond lifted = cond.get();
    VarkaVectorIR then = thenNode.get();
    VarkaVectorIR otherwise = elseNode.get();
    if (anyLane(LaneType.LONG, lifted, then, otherwise)) {
      lifted = onValueLane(lifted, then, otherwise);
    } else if (anyLane(LaneType.INT, lifted, then, otherwise)) {
      lifted = onIntLane(lifted);
      then = onIntValue(then);
      otherwise = onIntValue(otherwise);
    }
    lifted = onValueKind(lifted, then);
    if (!sameLane(expr, sink, lifted, then, otherwise)) {
      return Optional.empty();
    }
    return Optional.of(storedNarrow(new IfElse(lifted, then, otherwise), expr.dataType()));
  }

  /**
   * The lowering of {@code CASE WHEN}. Every branch is compiled, in order, even after one
   * declines, as the entry's input and literal tables are rolled back by the caller; the lanes
   * are then checked, and the fold runs from the last branch. A missing ELSE is the null of the
   * result's lane ({@link #nullLeaf}).
   */
  private static Optional<VarkaVectorIR> caseWhen(
      CaseWhen expr,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    List<Tuple2<Expression, Expression>> branches = CollectionConverters.asJava(expr.branches());
    List<Optional<Cond>> conds = new ArrayList<>();
    List<Optional<VarkaVectorIR>> values = new ArrayList<>();
    for (Tuple2<Expression, Expression> branch : branches) {
      conds.add(compileCond(branch._1(), inputs, literals, sink));
      values.add(choiceValue(branch._2(), expr, inputs, literals, sink));
    }
    Optional<VarkaVectorIR> compiledElse = expr.elseValue().isDefined()
        ? choiceValue(expr.elseValue().get(), expr, inputs, literals, sink)
        : nullLeaf(expr, sink);
    boolean all = compiledElse.isPresent();
    for (int i = 0; i < branches.size(); i++) {
      all &= conds.get(i).isPresent() && values.get(i).isPresent();
    }
    if (!all) {
      return Optional.empty();
    }
    List<VarkaVectorIR> nodes = new ArrayList<>();
    for (int i = 0; i < branches.size(); i++) {
      nodes.add(conds.get(i).get());
      nodes.add(values.get(i).get());
    }
    nodes.add(compiledElse.get());
    // One lane for the whole fold, decided once from every condition and value: the branches are
    // nested choices, so a branch lifted on its own would meet an unlifted sibling.
    boolean longLane = anyLane(LaneType.LONG, nodes.toArray(new VarkaVectorIR[0]));
    boolean intLane = !longLane && anyLane(LaneType.INT, nodes.toArray(new VarkaVectorIR[0]));
    VarkaVectorIR[] lifted = new VarkaVectorIR[nodes.size()];
    for (int i = 0; i < branches.size(); i++) {
      Cond cond = conds.get(i).get();
      VarkaVectorIR value = values.get(i).get();
      if (longLane) {
        cond = onValueLane(cond, value, compiledElse.get());
      } else if (intLane) {
        cond = onIntLane(cond);
        value = onIntValue(value);
      }
      lifted[2 * i] = onValueKind(cond, value);
      lifted[2 * i + 1] = value;
    }
    lifted[nodes.size() - 1] = intLane ? onIntValue(compiledElse.get()) : compiledElse.get();
    if (!sameLane(expr, sink, lifted)) {
      return Optional.empty();
    }
    VarkaVectorIR rest = lifted[nodes.size() - 1];
    for (int i = branches.size() - 1; i >= 0; i--) {
      rest = new IfElse((Cond) lifted[2 * i], lifted[2 * i + 1], rest);
    }
    return Optional.of(storedNarrow(rest, expr.dataType()));
  }

  /**
   * A value at a position of a choice - a branch of {@code IF} or {@code CASE WHEN}, an operand
   * of {@code coalesce}, {@code greatest} or {@code least} - whose whole expression is
   * {@code whole} (`VARKA-333.md` 3.1 and 3.2). A {@code NULL} literal is the null leaf of its
   * type. Where {@code whole} is an {@code INT}, the position takes the int operand's rule
   * ({@link VarkaNodeCompiler#compileIntOperand}): an int column, an int literal, or an int
   * expression through {@code compileNode}. A bare int is admitted here only, never by
   * {@code compileNode}'s leaves, which are typed by their position and would otherwise read an
   * int as a date ({@code VARKA-122.md} 3.2). Anything else goes to {@code compileNode}.
   */
  private static Optional<VarkaVectorIR> choiceValue(
      Expression e,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (isNullLiteral(e)) {
      return nullLeaf(e, sink);
    }
    if (DataTypes.IntegerType.equals(whole.dataType())) {
      return VarkaNodeCompiler.compileIntOperand(
          e, intChoicePosition(whole), inputs, literals, sink);
    }
    return VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
  }

  /**
   * The position {@link #choiceValue} names when an int choice's value is not an int: a branch
   * of {@code IF} or {@code CASE} (its {@code ELSE} included), an operand of {@code COALESCE},
   * {@code GREATEST} or {@code LEAST}, written with the SQL keyword. Only those five reach
   * {@code choiceValue}, so another expression is a caller's error.
   */
  private static String intChoicePosition(Expression whole) {
    return switch (whole) {
      case If i -> "a branch of an int IF";
      case CaseWhen c -> "a branch of an int CASE";
      case Coalesce c -> "an operand of an int COALESCE";
      case Greatest g -> "an operand of an int GREATEST";
      case Least l -> "an operand of an int LEAST";
      default -> throw VarkaErrors.illegalState(
          "a choice value of " + whole.nodeName() + ", which is no choice");
    };
  }

  /**
   * The null of {@code e}'s type as a value ({@link VarkaLeafNodes.NullValue}): the missing ELSE
   * of a {@code CASE WHEN}, or a {@code NULL} literal at a choice's position. It exists for the
   * types the narrow, int, long and floating lanes carry as plain values, and the two timestamps
   * on the long lane; every other type declines with its name.
   */
  private static Optional<VarkaVectorIR> nullLeaf(Expression e, DeclineSink sink) {
    DataType t = e.dataType();
    Optional<LaneType> lane = VarkaTypes.of(t).flatMap(id -> switch (id) {
      case DATE, INT, YM_INTERVAL -> Optional.of(LaneType.INT);
      case LONG, TIME, DT_INTERVAL -> Optional.of(LaneType.LONG);
      // A boolean choice is a condition, whose null is CondConst's, not a value's.
      case BOOLEAN -> Optional.empty();
      // The narrow lanes carry their own null (VARKA-329): a broadcast zero in the narrow species.
      case BYTE -> Optional.of(LaneType.BYTE);
      case SHORT -> Optional.of(LaneType.SHORT);
      // The floating lanes carry a broadcast zero in their own species, null by its clear word.
      case FLOAT -> Optional.of(LaneType.FLOAT);
      case DOUBLE -> Optional.of(LaneType.DOUBLE);
      // Both timestamps ride the long lane as their microseconds.
      case TIMESTAMP_NTZ, TIMESTAMP -> Optional.of(LaneType.LONG);
      // A decimal's choices are VarkaDecimalCompiler's, which builds their null itself.
      case DECIMAL -> Optional.empty();
      // A nanosecond timestamp is two words (row 699): no lane holds its null as a value.
      case TIMESTAMP_NTZ_NANOS, TIMESTAMP_LTZ_NANOS -> Optional.empty();
    });
    if (lane.isEmpty()) {
      return sink.decline("no null leaf for type " + t.simpleString()
          + (e instanceof CaseWhen ? ", the missing ELSE of a CASE WHEN" : ""), e);
    }
    return Optional.of(new VarkaLeafNodes.NullValue(lane.get()));
  }

  /**
   * {@code cond} on the lane of the values it chooses between, where that is the long lane and the
   * condition has a form there ({@link #onLongLane}): a condition that reads no lane of its own, a
   * boolean column beside long branches ({@code IF(b, l, l2)}), has no sibling to take the lane
   * from, and the leaf is lifted here as the connectives lift theirs. {@code cond} as it is when
   * the values are not both long, when it is already long, or when it has no long form; the lane
   * check that follows then declines the mix.
   */
  private static Cond onValueLane(Cond cond, VarkaVectorIR then, VarkaVectorIR otherwise) {
    if (cond.laneType() != LaneType.LONG && then.laneType() == LaneType.LONG
        && otherwise.laneType() == LaneType.LONG) {
      return onLongLane(cond).orElse(cond);
    }
    return cond;
  }

  /** Whether any of {@code nodes} is on {@code lane}. */
  private static boolean anyLane(LaneType lane, VarkaVectorIR... nodes) {
    for (VarkaVectorIR node : nodes) {
      if (node.laneType() == lane) {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code node} on the int lane: a narrow value widened to it, any other value as it is. The
   * widening is exact in every mode and the emitter's load already widens a narrow column, so
   * the conversion names the lane the value is emitted at and costs no instruction; it is what
   * makes a narrow branch of an int-lane choice - `CASE WHEN rid < 0 THEN y1 ELSE y2 END` - an
   * int-lane value stored narrow, the widened arm of VARKA-329.
   */
  private static VarkaVectorIR onIntValue(VarkaVectorIR node) {
    return node.laneType().isNarrow()
        ? new VarkaConversionNodes.WidenLane(node, LaneType.INT) : node;
  }

  /**
   * {@code node} as the value of a narrow-typed expression is stored: computed on the int lane
   * and narrowed once at its store, which is a {@link VarkaConversionNodes.NarrowLane} to the
   * output's
   * lane that nothing else reads. A choice whose guard is int-typed - `CASE WHEN rid < 0 THEN y1
   * ELSE y2 END` - has its narrow branches widened to choose on the int lane ({@link
   * #onIntValue}), and this is what makes the root store one byte or two a row instead of a
   * whole int lane; a node already on a narrow lane, or one whose type is not narrow, is
   * returned as it is (VARKA-329).
   */
  private static VarkaVectorIR storedNarrow(VarkaVectorIR node, DataType type) {
    Optional<LaneType> narrow = VarkaTypes.lane(type).filter(LaneType::isNarrow);
    if (narrow.isEmpty() || node.laneType() != LaneType.INT) {
      return node;
    }
    return new VarkaConversionNodes.NarrowLane(node, narrow.get());
  }

  /**
   * {@code cond} on the int lane, which every condition has: its value operands widen
   * ({@link #onIntValue}) and a boolean leaf names the int lane, since a sign extension keeps
   * every value and its order and a validity word is the column's whichever lane reads it. A
   * comparison and a null-safe equality widen their two operands, a range set its child, a test
   * or a connective its condition, and a comparison of two conditions, a null-safe test of them
   * or a choice between them lifts every condition it is built from. This is how a narrow
   * predicate joins an int one in one kernel - the WHERE of `rid < 0 AND (y1 < y2)`, the guard of
   * `CASE WHEN rid < 0 THEN y1 ELSE y2 END` - instead of the long lift that would give the kernel
   * a long lane a narrow value has no lowering for (VARKA-329). A condition already on the int
   * or the long lane is itself, so the caller may pass a whole connective and take the result
   * without checking the lanes again.
   */
  static Cond onIntLane(Cond cond) {
    return onIntLane(cond, new IdentityHashMap<>());
  }

  /**
   * {@link #onIntLane(Cond)} with {@code memo}, the lift of each condition already met, by
   * identity: a condition reached by several paths is lifted once and the copies share it, where
   * a lift without it rebuilt a shared condition once per path (VARKA-630).
   */
  private static Cond onIntLane(Cond cond, IdentityHashMap<Cond, Cond> memo) {
    if (!cond.laneType().isNarrow()) {
      return cond;
    }
    Cond known = memo.get(cond);
    if (known != null) {
      return known;
    }
    Cond lifted = switch (cond) {
      case Compare c -> new Compare(c.op(), onIntValue(c.left()), onIntValue(c.right()));
      case VarkaCondNodes.NullSafeEqual c ->
          new VarkaCondNodes.NullSafeEqual(onIntValue(c.left()), onIntValue(c.right()));
      // Over a condition the test lifts with it; over a column it reads the column widened.
      case VarkaCondNodes.IsNotNull n -> n.child() instanceof Cond c
          ? new VarkaCondNodes.IsNotNull(onIntLane(c, memo))
          : new VarkaCondNodes.IsNotNull(onIntValue(n.child()));
      case VarkaCondNodes.IsNull n -> n.child() instanceof Cond c
          ? new VarkaCondNodes.IsNull(onIntLane(c, memo))
          : new VarkaCondNodes.IsNull(onIntValue(n.child()));
      case InRanges r -> new InRanges(onIntValue(r.child()), r.bounds());
      case VarkaCondNodes.And a ->
          new VarkaCondNodes.And(onIntLane(a.left(), memo), onIntLane(a.right(), memo));
      case VarkaCondNodes.Or o ->
          new VarkaCondNodes.Or(onIntLane(o.left(), memo), onIntLane(o.right(), memo));
      case VarkaCondNodes.Not n -> new VarkaCondNodes.Not(onIntLane(n.child(), memo));
      case VarkaCondNodes.BoolColumn b -> new VarkaCondNodes.BoolColumn(b.ordinal(), LaneType.INT);
      case VarkaCondNodes.CondConst c -> new VarkaCondNodes.CondConst(c.value(), LaneType.INT);
      // A mask compared with a mask, at the lane its operands lift to, as on the long lane.
      case VarkaCondNodes.BoolCompare c ->
          new VarkaCondNodes.BoolCompare(c.op(), onIntLane(c.left(), memo),
              onIntLane(c.right(), memo));
      case VarkaCondNodes.BoolNullSafeEq c ->
          new VarkaCondNodes.BoolNullSafeEq(onIntLane(c.left(), memo), onIntLane(c.right(), memo));
      case VarkaCondNodes.CondIf c -> new VarkaCondNodes.CondIf(
          onIntLane(c.cond(), memo), onIntLane(c.thenCond(), memo), onIntLane(c.elseCond(), memo));
      // Never narrow, so the return above takes it; named so that the switch stays exhaustive.
      case VarkaCondNodes.CrossLane c -> c;
    };
    memo.put(cond, lifted);
    return lifted;
  }

  /** {@code conds} on the int lane, each through {@link #onIntLane}. */
  static List<Cond> onIntLaneAll(List<Cond> conds) {
    // One memo for the list: a condition two conjuncts share is lifted once, into one object.
    IdentityHashMap<Cond, Cond> memo = new IdentityHashMap<>();
    return conds.stream().map(c -> onIntLane(c, memo)).toList();
  }

  /**
   * Whether {@code nodes} share a lane, noting the mismatch against {@code whole} when they do
   * not. Every IR node whose operands may disagree - the connectives, the blend - refuses a mix in
   * its constructor, so this is asked first wherever Spark's typing does not already force the
   * agreement: {@code CASE WHEN l > 0 THEN d ELSE d2} type-checks, and its condition is on the
   * long lane while its branches are on the int one.
   */
  private static boolean sameLane(Expression whole, DeclineSink sink, VarkaVectorIR... nodes) {
    List<LaneType> lanes = new ArrayList<>();
    for (VarkaVectorIR node : nodes) {
      if (!lanes.contains(node.laneType())) {
        lanes.add(node.laneType());
      }
    }
    if (lanes.size() <= 1) {
      return true;
    }
    return notMixed(whole, sink, lanes.get(0), lanes.get(1));
  }

  /** Notes that {@code whole} mixes two lanes in one kernel, and returns false. */
  private static boolean notMixed(Expression whole, DeclineSink sink, LaneType a, LaneType b) {
    sink.note("one kernel holds one lane, and this mixes the " + a + " and " + b + " lanes",
        whole);
    return false;
  }

  /**
   * The conditions of a connective, a boolean choice or a comparison on one lane: as they are
   * where they agree, all on the long lane where they do not and each has a form there, and
   * otherwise empty with the lane's reason noted.
   */
  private static Optional<List<Cond>> meetAll(Expression whole, DeclineSink sink, List<Cond> in) {
    Optional<List<Cond>> crossed = acrossKinds(in);
    if (crossed.isPresent()) {
      return crossed;
    }
    if (in.stream().map(VarkaVectorIR::laneType).distinct().count() > 1) {
      // A narrow condition beside an int one - `rid < 0 AND (y1 < y2)`, or two narrow types -
      // joins it on the int lane (VARKA-329): the long lift below would give the kernel a long
      // lane a narrow value has no lowering for.
      if (in.stream().allMatch(c -> c.laneType() == LaneType.INT || c.laneType().isNarrow())) {
        return Optional.of(onIntLaneAll(in));
      }
      List<Cond> lifted = new ArrayList<>();
      for (Cond c : in) {
        Optional<Cond> l = onLongLane(c);
        if (l.isEmpty()) {
          break;
        }
        lifted.add(l.get());
      }
      if (lifted.size() == in.size()) {
        return Optional.of(lifted);
      }
    }
    return sameLane(whole, sink, in.toArray(new VarkaVectorIR[0])) ? Optional.of(in)
        : Optional.empty();
  }

  /**
   * {@code in} on one lane where a floating condition is among conditions of two lanes, or empty
   * where none is or they share one (`VARKA-343.md` 2.2.1): the meeting lane by the width rule
   * read over the conditions' lanes - {@code LONG} if one is, else {@code DOUBLE}, else
   * {@code INT} if one is integral, else {@code FLOAT} - the integral ones lifted there among
   * themselves where it is integral ({@link #onLongLane}, {@link #onIntLane}), a narrow one to the
   * int lane first, and each condition still off it read there: a lane-free one - its leaves
   * boolean columns and constants - relabelled, any other through a
   * {@link VarkaCondNodes.CrossLane}. A condition crossed before is crossed again from its own
   * lane, so a meeting that grows, as a filter's conjuncts do, never stacks crossings.
   * Conditions of the integral kind alone are not this rule's: they meet as before, so their
   * kernels' bytes stay as they were.
   */
  static Optional<List<Cond>> acrossKinds(List<Cond> in) {
    List<Cond> own = new ArrayList<>();
    for (Cond c : in) {
      own.add(c instanceof VarkaCondNodes.CrossLane x ? x.child() : c);
    }
    Set<LaneType> lanes = EnumSet.noneOf(LaneType.class);
    for (Cond c : own) {
      lanes.add(c.laneType());
    }
    boolean crossedBefore = !own.equals(in);
    if (!crossedBefore
        && (lanes.size() <= 1 || lanes.stream().noneMatch(LaneType::isFloating))) {
      return Optional.empty();
    }
    LaneType meeting = lanes.contains(LaneType.LONG) ? LaneType.LONG
        : lanes.contains(LaneType.DOUBLE) ? LaneType.DOUBLE
        : lanes.stream().anyMatch(l -> !l.isFloating()) ? LaneType.INT : LaneType.FLOAT;
    List<Cond> out = new ArrayList<>();
    for (Cond c : own) {
      Cond on = c;
      if (!on.laneType().isFloating()) {
        on = meeting == LaneType.LONG ? onLongLane(on).orElse(onIntLane(on)) : onIntLane(on);
      }
      out.add(on.laneType() == meeting ? on : crossTo(on, meeting));
    }
    return Optional.of(out);
  }

  /** {@code c} at {@code lane}: a lane-free condition relabelled, any other crossed. */
  private static Cond crossTo(Cond c, LaneType lane) {
    return VarkaIntegralCastCompiler.onLane(c, lane)
        .orElseGet(() -> new VarkaCondNodes.CrossLane(c, lane));
  }

  /**
   * A choice's condition at its value's lane where one of the two is floating and the other not
   * (`VARKA-343.md` 2.2.1): {@code CASE WHEN f > 1.5 THEN i END}, {@code IF(i > 3, x, x2)}. A
   * narrow condition is lifted to the int lane first; a narrow value, or two lanes of one kind,
   * leave {@code cond} as it is for the lane check.
   */
  private static Cond onValueKind(Cond cond, VarkaVectorIR value) {
    LaneType lane = value.laneType();
    if (lane.isNarrow() || cond.laneType() == lane
        || cond.laneType().isFloating() == lane.isFloating()) {
      return cond;
    }
    Cond on = onIntLane(cond);
    return on.laneType() == lane ? on : crossTo(on, lane);
  }

  /** The conditions {@code exprs} compile to, in order, or empty at the first that declines. */
  private static Optional<List<Cond>> compileConds(
      List<Expression> exprs, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    List<Cond> out = new ArrayList<>();
    for (Expression e : exprs) {
      Optional<Cond> c = compileCond(e, inputs, literals, sink);
      if (c.isEmpty()) {
        return Optional.empty();
      }
      out.add(c.get());
    }
    return Optional.of(out);
  }

  /**
   * A boolean {@code IF} or {@code CASE WHEN}: its branches are conditions, and the result is one
   * (an unknown condition takes ELSE, as in Spark). {@code tests} and {@code values} are the
   * conditions and the values they choose, in order; {@code otherwise} is the ELSE, null for an
   * absent one, which is a null constant.
   */
  private static Optional<Cond> boolChoice(
      Expression whole, List<Expression> tests, List<Expression> values, Expression otherwise,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    List<Expression> all = new ArrayList<>(tests);
    all.addAll(values);
    if (otherwise != null) {
      all.add(otherwise);
    }
    return compileConds(all, inputs, literals, sink)
        .flatMap(compiled -> meetAll(whole, sink, compiled))
        .map(c -> {
          int n = tests.size();
          return foldChoice(c.subList(0, n), c.subList(n, 2 * n),
              otherwise != null ? c.get(2 * n) : null, c.get(0).laneType());
        });
  }

  /**
   * A boolean {@code coalesce}: the right fold of {@code CondIf(isnotnull(p), p, rest)}, whose
   * tests are its values, so the children compile once and the last is the ELSE.
   */
  private static Optional<Cond> boolCoalesce(
      Expression whole, List<Expression> children,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return compileConds(children, inputs, literals, sink)
        .flatMap(compiled -> meetAll(whole, sink, compiled))
        .map(c -> {
          int n = c.size() - 1;
          List<Cond> values = c.subList(0, n);
          List<Cond> tests = values.stream()
              .map(v -> (Cond) new VarkaCondNodes.IsNotNull(v)).toList();
          return foldChoice(tests, values, c.get(n), c.get(0).laneType());
        });
  }

  /**
   * The right fold of {@code CondIf(test, value, rest)} over the pairs, ending in {@code
   * otherwise}, or in a null constant on {@code lane} when it is null.
   */
  private static Cond foldChoice(
      List<Cond> tests, List<Cond> values, Cond otherwise, LaneType lane) {
    Cond acc = otherwise != null ? otherwise
        : new VarkaCondNodes.CondConst(VarkaVectorIR.Truth.NULL, lane);
    for (int i = tests.size() - 1; i >= 0; i--) {
      acc = new VarkaCondNodes.CondIf(tests.get(i), values.get(i), acc);
    }
    return acc;
  }

  /**
   * {@code cond} on the long lane, or empty where it has no form there (VARKA-28): every int
   * comparison compares its operands widened, which keeps every answer since a sign extension
   * keeps every value and its order, and an int {@code IS NOT NULL} reads its column through a
   * widening, whose validity is the column's. A range set has no long-lane form. A long-lane
   * condition is itself. This is how an int conjunct joins a filter whose other conjuncts compare
   * on the long lane, as the {@code isnotnull(i)} the optimizer infers beside {@code i < l}.
   */
  static Optional<Cond> onLongLane(Cond cond) {
    return onLongLane(cond, new IdentityHashMap<>());
  }

  /**
   * {@code predicate} as the condition of a choice between long values, on their lane whatever it
   * reads, or empty with the reason noted. A floating condition crosses as {@link #onValueKind} has
   * it.
   */
  static Optional<Cond> longChoiceCond(
      Expression predicate, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Cond> compiled = compileCond(predicate, inputs, literals, sink);
    if (compiled.isEmpty()) {
      return compiled;
    }
    Cond cond = compiled.get();
    if (cond.laneType().isFloating()) {
      return Optional.of(crossTo(cond, LaneType.LONG));
    }
    Optional<Cond> lifted = onLongLane(cond);
    return lifted.isPresent() ? lifted : sink.decline(
        "a choice of 64-bit values under a condition with no form on the long lane", predicate);
  }

  /** {@link #onLongLane(Cond)} with the memo of {@link #onIntLane(Cond, IdentityHashMap)}. */
  private static Optional<Cond> onLongLane(Cond cond,
      IdentityHashMap<Cond, Optional<Cond>> memo) {
    if (cond.laneType() == VarkaVectorIR.LaneType.LONG) {
      return Optional.of(cond);
    }
    // A floating condition - a null test of a FLOAT or DOUBLE value - has no long-lane form of
    // its own: a floating value is not a narrower integer to widen. It reaches the long lane only
    // through a CrossLane, which the meeting rule places (acrossKinds, `VARKA-343.md` 2.2.1).
    if (cond.laneType().isFloating()) {
      return Optional.empty();
    }
    Optional<Cond> known = memo.get(cond);
    if (known != null) {
      return known;
    }
    Optional<Cond> lifted = switch (cond) {
      case Compare c -> Optional.of(new Compare(c.op(), new VarkaConversionNodes.WidenLane(
          c.left()),
          new VarkaConversionNodes.WidenLane(c.right())));
      case VarkaCondNodes.NullSafeEqual c -> Optional.of(new VarkaCondNodes.NullSafeEqual(
          new VarkaConversionNodes.WidenLane(c.left()), new VarkaConversionNodes.WidenLane(
              c.right())));
      // Over a condition the test lifts with it; over a column it reads the column widened,
      // once: a test the int lift already widened (onIntLane) reads the column, not the
      // widening, so the kernel holds no int node for it (VARKA-619).
      case VarkaCondNodes.IsNotNull n -> n.child() instanceof Cond c
          ? onLongLane(c, memo).map(l -> (Cond) new VarkaCondNodes.IsNotNull(l))
          : Optional.of(new VarkaCondNodes.IsNotNull(
              new VarkaConversionNodes.WidenLane(VarkaVectorIR.unwidened(n.child()))));
      case VarkaCondNodes.IsNull n -> n.child() instanceof Cond c
          ? onLongLane(c, memo).map(l -> (Cond) new VarkaCondNodes.IsNull(l))
          : Optional.of(new VarkaCondNodes.IsNull(
              new VarkaConversionNodes.WidenLane(VarkaVectorIR.unwidened(n.child()))));
      case VarkaCondNodes.And a -> onLongLane(a.left(), memo).flatMap(l ->
          onLongLane(a.right(), memo).map(r -> (Cond) new VarkaCondNodes.And(l, r)));
      case VarkaCondNodes.Or o -> onLongLane(o.left(), memo).flatMap(l ->
          onLongLane(o.right(), memo).map(r -> (Cond) new VarkaCondNodes.Or(l, r)));
      case VarkaCondNodes.Not n ->
          onLongLane(n.child(), memo).map(c -> (Cond) new VarkaCondNodes.Not(c));
      case VarkaCondNodes.BoolColumn b -> Optional.of(new VarkaCondNodes.BoolColumn(
          b.ordinal(), LaneType.LONG));
      case VarkaCondNodes.CondConst c -> Optional.of(new VarkaCondNodes.CondConst(
          c.value(), LaneType.LONG));
      case VarkaCondNodes.BoolCompare c -> onLongLane(c.left(), memo).flatMap(l ->
          onLongLane(c.right(), memo).map(r -> (Cond) new VarkaCondNodes.BoolCompare(c.op(), l,
              r)));
      case VarkaCondNodes.BoolNullSafeEq c -> onLongLane(c.left(), memo).flatMap(l ->
          onLongLane(c.right(), memo).map(r -> (Cond) new VarkaCondNodes.BoolNullSafeEq(l, r)));
      case VarkaCondNodes.CondIf c -> onLongLane(c.cond(), memo).flatMap(k ->
          onLongLane(c.thenCond(), memo).flatMap(t -> onLongLane(c.elseCond(), memo).map(
              e -> (Cond) new VarkaCondNodes.CondIf(k, t, e))));
      case InRanges r -> Optional.empty();
      // A crossing onto a floating lane leaves at the check above, which reads its target lane;
      // one from a floating lane onto an integral one reaches here and crosses straight to the
      // long lane instead, or is its child where that is already long.
      case VarkaCondNodes.CrossLane c -> Optional.of(c.child().laneType() == LaneType.LONG
          ? c.child() : new VarkaCondNodes.CrossLane(c.child(), LaneType.LONG));
    };
    memo.put(cond, lifted);
    return lifted;
  }

  /**
   * Folds the fused conjuncts back into one root, <b>balanced</b> like {@link #orFold} and for
   * the same reason: Kleene AND is associative, so the shape is a canonicalization, and a left
   * fold would grow the chain depth by one per conjunct - a WHERE of 16 fusible conjuncts would
   * trip {@code MAX_CHAIN_DEPTH} (the cap of a tree whose lane has no deeper one,
   * {@code VarkaEmitBudget.chainDepthCap}) for no semantic reason, where the balanced fold stays
   * logarithmic.
   */
  static Cond andFold(List<Cond> conds) {
    return balancedFold(new ArrayList<>(conds), VarkaCondNodes.And::new);
  }

  /**
   * The disjunction of {@code conds} as a balanced tree, as {@link #andFold} is of a
   * conjunction; the partial roots of a split predicate are folded with it.
   */
  static Cond orFold(List<Cond> conds) {
    return balancedOr(new ArrayList<>(conds));
  }

  /**
   * The Coalesce right-fold from operand {@code from}. Every operand except the last compiles and
   * must be a bare column the lanes read as plain values ({@code ColumnRef}), whatever its lane,
   * so a decimal column ({@code DecimalColumn}) is not one: {@code IsNotNull} reads the per-input
   * validity word, which only a column has before value emission (the recorded milestone-3
   * restriction) - a computed operand, or a {@code NULL} literal, declines with its own reason.
   * The {@code ColumnRef} match below is a proxy for "this operand is a bare column" that is
   * exact only because every {@code compileNode} arm producing a {@code ColumnRef} today is either
   * an actual column read or a null-intolerant identity relabel ({@code unix_date}/{@code
   * date_from_unix_date} and the identity date {@code Cast}) - a future relabel that changes
   * nullability or value would silently break this guard.
   */
  private static Optional<VarkaVectorIR> compileCoalesce(
      Expression whole,
      List<Expression> children,
      int from,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (from == children.size() - 1) {
      return choiceValue(children.get(from), whole, inputs, literals, sink);
    }
    Expression head = children.get(from);
    Optional<VarkaVectorIR> compiled = choiceValue(head, whole, inputs, literals, sink);
    if (compiled.isEmpty()) {
      return compiled;
    }
    if (compiled.get() instanceof ColumnRef ref) {
      Optional<VarkaVectorIR> rest =
          compileCoalesce(whole, children, from + 1, inputs, literals, sink);
      if (rest.isEmpty()) {
        return rest;
      }
      return Optional.of(new IfElse(new VarkaCondNodes.IsNotNull(ref), ref, rest.get()));
    }
    // A narrow column promoted to the int lane, as type coercion does in `zeroifnull(y1)` =
    // `coalesce(CAST(y1 AS INT), 0)` (VARKA-329): the null test reads the column's own validity
    // word, which the widening does not change, and the test and the value lift to the int lane
    // together, as an `IF` over a narrow test does.
    if (compiled.get() instanceof VarkaConversionNodes.WidenLane w && w.target() == LaneType.INT
        && w.child() instanceof ColumnRef ref && ref.laneType().isNarrow()) {
      Optional<VarkaVectorIR> rest =
          compileCoalesce(whole, children, from + 1, inputs, literals, sink);
      if (rest.isEmpty()) {
        return rest;
      }
      VarkaVectorIR otherwise = onIntValue(rest.get());
      if (!sameLane(whole, sink, compiled.get(), otherwise)) {
        return Optional.empty();
      }
      return Optional.of(new IfElse(
          onIntLane(new VarkaCondNodes.IsNotNull(ref)), compiled.get(), otherwise));
    }
    return sink.decline("coalesce operand before the last is not a bare column", head);
  }

  /** Whether {@code t} is {@code FLOAT} or {@code DOUBLE}. */
  private static boolean isFloating(DataType t) {
    return DataTypes.FloatType.equals(t) || DataTypes.DoubleType.equals(t);
  }

  /**
   * {@code isnan(x)}, which is total: true where {@code x} is NaN and false everywhere else, a
   * null {@code x} included. It is {@code x = NaN} under the lane's equality, which is true
   * exactly where {@code x} is NaN and unknown where {@code x} is null, made total by
   * {@code (x = NaN) IS NOT NULL AND x = NaN}: the test of a condition is whether it is known,
   * and the comparison node is shared, so it is computed once.
   */
  private static Optional<Cond> isNaN(
      Expression child,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> x = VarkaNodeCompiler.compileNode(child, inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Cond equal = constantCompare(CompareOp.EQ, x.get(),
        x.get().laneType().floatingBits(Double.NaN), literals, sink);
    return Optional.of(new VarkaCondNodes.And(new VarkaCondNodes.IsNotNull(equal), equal));
  }

  /** {@code nanvl(a, b)}: {@code b} where {@code a} is NaN, and {@code a} everywhere else. */
  private static Optional<VarkaVectorIR> nanvl(
      NaNvl n,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Cond> test = isNaN(n.left(), inputs, literals, sink);
    if (test.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> right =
        VarkaNodeCompiler.compileNode(n.right(), inputs, literals, sink);
    if (right.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> left = VarkaNodeCompiler.compileNode(n.left(), inputs, literals, sink);
    if (left.isEmpty()) {
      return Optional.empty();
    }
    if (!sameLane(n, sink, test.get(), right.get(), left.get())) {
      return Optional.empty();
    }
    return Optional.of(new IfElse(test.get(), right.get(), left.get()));
  }

  /** {@code greatest} and {@code least}: every operand compiled, then folded from the left. */
  static Optional<VarkaVectorIR> foldPick(
      Expression whole,
      scala.collection.immutable.Seq<Expression> children,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink,
      BinaryOperator<VarkaVectorIR> combine) {
    // Every operand is compiled, in order, even after one declines: the tables are rolled back by
    // the caller, and a declined entry leaves them as it found them.
    List<VarkaVectorIR> compiled = new ArrayList<>();
    boolean all = true;
    for (Expression child : CollectionConverters.asJava(children)) {
      Optional<VarkaVectorIR> node = choiceValue(child, whole, inputs, literals, sink);
      if (node.isPresent()) {
        compiled.add(node.get());
      } else {
        all = false;
      }
    }
    if (!all || compiled.isEmpty()) {
      return Optional.empty();
    }
    // The operand widths have to agree: the pick nodes are lane-wise, so a narrow lane beside an
    // int one has no lowering. Declined with the lane's reason rather than thrown, as compare
    // does for its two operands.
    if (!sameLane(whole, sink, compiled.toArray(VarkaVectorIR[]::new))) {
      return Optional.empty();
    }
    VarkaVectorIR folded = compiled.get(0);
    for (int i = 1; i < compiled.size(); i++) {
      folded = combine.apply(folded, compiled.get(i));
    }
    return Optional.of(folded);
  }

  /**
   * The condition compiler: interior comparisons and the connectives, three-valued at run time
   * via the emitter's known-true/known-false pairs. {@code EqualNullSafe}, the one comparison that
   * is not null-intolerant, is its own total node over value operands, and a predicate compared
   * with a boolean literal ({@code p IS TRUE}) is composed from the validity node (VARKA-336).
   *
   * <p>Every node {@link #condArm} claims is the predicate family's and lowers under its switch
   * (VARKA-318), wherever it is reached: a filter's conjunct, the condition of an {@code IF} or a
   * {@code CASE WHEN} branch, or an operand of a connective, since the connectives recurse
   * through here. A node it does not claim declines as unsupported whatever the switch.
   */
  static Optional<Cond> compileCond(
      Expression expr,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // Defensive, mirroring compileNode: hand-built Nvl/Nvl2 in tests and the fusion report
    // arrive unreplaced; real queries never do.
    if (expr instanceof RuntimeReplaceable r) {
      return compileCond(r.replacement(), inputs, literals, sink);
    }
    Optional<String> floating = VarkaNodeCompiler.floatingDecline(expr);
    if (floating.isPresent()) {
      return sink.decline(floating.get(), expr);
    }
    // A number cast to BOOLEAN is a condition of the integral cast family, under its switch.
    Supplier<Optional<Cond>> cast = VarkaIntegralCastCompiler.condArm(expr, inputs, literals,
        sink);
    if (cast != null) {
      return VarkaNodeCompiler.inFamily(VarkaFamily.INTEGRAL_CAST, cast, expr, sink);
    }
    // A decimal cast to BOOLEAN is the decimal cast family's (VARKA-350).
    Supplier<Optional<Cond>> decimalCast = VarkaDecimalCastCompiler.condArm(expr, inputs,
        literals, sink);
    if (decimalCast != null) {
      return VarkaNodeCompiler.inFamily(VarkaFamily.DECIMAL_CAST, decimalCast, expr, sink);
    }
    Supplier<Optional<Cond>> arm;
    try {
      arm = condArm(expr, inputs, literals, sink);
    } catch (RuntimeException e) {
      // The claim's guards are the family's code too, as in compileNode: a throw there names it.
      throw new VarkaNodeCompiler.FamilyFailure(VarkaFamily.PREDICATE, e);
    }
    if (arm == null) {
      return sink.decline(VarkaNodeCompiler.unclaimedReason(expr, "unsupported predicate"), expr);
    }
    return VarkaNodeCompiler.inFamily(VarkaFamily.PREDICATE, arm, expr, sink);
  }

  /**
   * {@code CAST(x AS BOOLEAN)} over a floating {@code x}: Spark's {@code x != 0}, the negation of
   * the lane's {@code EQ} against zero. That {@code EQ} is Spark's order, under which both zeros
   * are equal and a NaN equals only a NaN, so {@code -0.0} is false and a NaN true, as Java's
   * {@code !=} has them; a null is unknown, as the cast's null is.
   */
  private static Optional<Cond> nonZero(Cast c, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    // Positive zero is the all-zero bit pattern at either width.
    return VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink).map(x ->
        new VarkaCondNodes.Not(new Compare(CompareOp.EQ, x,
            VarkaNodeCompiler.bitsSlot(0L, x.laneType(), literals, sink))));
  }

  /**
   * The lowering {@link #compileCond} runs for {@code expr}, deferred, or {@code null} for a node
   * the predicate family does not claim: the claim of the family, in the form of the chain's
   * arms, which {@code VarkaNodeCompiler.predicates} hands to the suites that check no node is
   * claimed twice and that each switch declines exactly its nodes. The classes are disjoint, so
   * the order only matters where a guard falls through.
   */
  static @Nullable Supplier<Optional<Cond>> condArm(
      Expression expr,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (expr) {
      case LessThan n -> () -> compare(CompareOp.LT, n, inputs, literals, sink);
      case LessThanOrEqual n ->
          () -> compare(CompareOp.LE, n, inputs, literals, sink);
      case GreaterThan n ->
          () -> compare(CompareOp.GT, n, inputs, literals, sink);
      case GreaterThanOrEqual n ->
          () -> compare(CompareOp.GE, n, inputs, literals, sink);
      case EqualTo n -> () -> compare(CompareOp.EQ, n, inputs, literals, sink);
      case EqualNullSafe n -> () -> nullSafeEqual(n, inputs, literals, sink);
      // A BOOLEAN column or literal in condition position, and the choices over booleans.
      case BoundReference br when br.dataType().equals(DataTypes.BooleanType) ->
          () -> Optional.of(new VarkaCondNodes.BoolColumn(inputs.intern(br.ordinal())));
      case Literal l when l.dataType().equals(DataTypes.BooleanType) -> () -> Optional.of(
          new VarkaCondNodes.CondConst(l.value() == null ? VarkaVectorIR.Truth.NULL
              : (Boolean) l.value() ? VarkaVectorIR.Truth.TRUE : VarkaVectorIR.Truth.FALSE));
      case If i when i.dataType().equals(DataTypes.BooleanType) -> () -> boolChoice(expr,
          List.of(i.predicate()), List.of(i.trueValue()), i.falseValue(), inputs, literals, sink);
      case CaseWhen cw when cw.dataType().equals(DataTypes.BooleanType) -> () -> {
        List<Expression> tests = new ArrayList<>();
        List<Expression> values = new ArrayList<>();
        for (scala.Tuple2<Expression, Expression> b : CollectionConverters.asJava(cw.branches())) {
          tests.add(b._1());
          values.add(b._2());
        }
        return boolChoice(expr, tests, values, cw.elseValue().isDefined() ? cw.elseValue().get()
            : null, inputs, literals, sink);
      };
      case Coalesce c when c.dataType().equals(DataTypes.BooleanType) -> () -> boolCoalesce(expr,
          CollectionConverters.asJava(c.children()), inputs, literals, sink);
      // IN over literals: an EQ chain joined by OR, which the mask algebra makes exactly SQL's
      // IN inside a condition - a null value leaves every comparison unknown, the OR of unknowns
      // is unknown, and an unknown condition falls to ELSE. One arm serves every type a lane
      // reads: each literal is read as its lane bits through the type registry, so the chain is
      // the same over dates, narrow and floating values and the long lane's types, and the EQ is
      // the lane's own, under which `-0.0 IN (0.0)` and `NaN IN (NaN)` are true as Spark's
      // ordering says, so the literals Spark finds equal are kept once. `In` holds its elements
      // as literals, `InSet` as the values themselves.
      case In in -> inArm(in.value(), in, inputs, literals, sink);
      case InSet inSet -> inArm(inSet.child(), inSet, inputs, literals, sink);
      // The floating lanes' own test (VARKA-341): `isnan`, total, as the lane's EQ against NaN.
      case IsNaN n when isFloating(n.child().dataType()) ->
          () -> isNaN(n.child(), inputs, literals, sink);
      // A floating value as a boolean (VARKA-343 2.5): Spark's `x != 0` in every mode, never an
      // error.
      case Cast c when c.dataType().equals(DataTypes.BooleanType)
          && isFloating(c.child().dataType()) -> () -> nonZero(c, inputs, literals, sink);
      case And and -> () -> {
        Optional<Cond> left = compileCond(and.left(), inputs, literals, sink);
        if (left.isEmpty()) {
          return left;
        }
        Optional<Cond> right = compileCond(and.right(), inputs, literals, sink);
        if (right.isEmpty()) {
          return right;
        }
        return meetAll(expr, sink, List.of(left.get(), right.get()))
            .map(both -> new VarkaCondNodes.And(both.get(0), both.get(1)));
      };
      case Or or -> () -> {
        // A disjunction of ranges over one int or date column - the partition-key filter a BI
        // tool writes for a set of date ranges - is one range set, whose code does not grow with
        // the ranges, instead of a tree of comparisons whose code does.
        if (sink.rangeSets()) {
          Optional<RangeSet> set = rangeSet(or);
          if (set.isPresent()) {
            return Optional.of(new InRanges(
                VarkaNodeCompiler.columnRef(set.get().column(), inputs, LaneType.INT),
                set.get().bounds()));
          }
        }
        Optional<Cond> left = compileCond(or.left(), inputs, literals, sink);
        if (left.isEmpty()) {
          return left;
        }
        Optional<Cond> right = compileCond(or.right(), inputs, literals, sink);
        if (right.isEmpty()) {
          return right;
        }
        return meetAll(expr, sink, List.of(left.get(), right.get()))
            .map(both -> new VarkaCondNodes.Or(both.get(0), both.get(1)));
      };
      case Not not ->
          () -> compileCond(not.child(), inputs, literals, sink).map(v -> new VarkaCondNodes.Not(
              v));
      // The validity predicates: IS NOT NULL is the IR's first total condition
      // (never unknown), and IS NULL of a predicate is its unknownness, one node over the
      // condition itself so that the derived null test costs one level of an operation path.
      case IsNotNull n -> () -> compileValidity(n.child(), expr, inputs, literals, sink);
      case IsNull n -> () -> {
        if (n.child().dataType().equals(DataTypes.BooleanType)) {
          return compileCond(n.child(), inputs, literals, sink)
              .map(v -> new VarkaCondNodes.IsNull(v));
        }
        // A value's null test: its validity-derived condition inverted, which is total.
        return compileValidity(n.child(), expr, inputs, literals, sink)
            .map(v -> new VarkaCondNodes.Not(v));
      };
      default -> null;
    };
  }

  /**
   * The arm of an {@code IN} over {@code value}, or {@code null} for one it leaves unclaimed: the
   * registry has to read the value's literals, which {@link VarkaTypes.Info#laneBits} does for
   * every type whose admission is a lane of its own. A decimal's literal is read instead at the
   * value's scale ({@link #compileDecimalIn}, VARKA-348): every decimal is claimed: one
   * whose common type passes 18 digits is read over two words ({@link #compileWideDecimalIn}),
   * a rescale into it included, which the decimal compiler builds as a pair's. A nanosecond
   * timestamp's literal is two words as well ({@link #compileNanosIn}).
   * The type is looked up once, here, and the arm reads its elements against the entry it found.
   */
  private static @Nullable Supplier<Optional<Cond>> inArm(
      Expression value,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    VarkaTypeId id = VarkaTypes.idOf(value.dataType());
    if (id == null) {
      return null;
    }
    VarkaTypes.Info info = VarkaTypes.info(id);
    return switch (info.admission()) {
      // A comparison's operand: an int column is read as one here as in `i = 5`.
      case VarkaTypes.Admission.OnLane onLane -> () -> compileIn(
          inElements(whole, id).map(v -> NOT_CONSTANT.equals(v) ? OptionalLong.empty()
              : info.laneBits(v)).iterator(),
          () -> operand(value, inputs, literals, sink), info, whole, literals, sink);
      case VarkaTypes.Admission.ByPrecision by -> value.dataType() instanceof DecimalType t
          ? () -> compileDecimalIn(value, t, info, whole, inputs, literals, sink) : null;
      case VarkaTypes.Admission.AsCondition condition -> null;
      case VarkaTypes.Admission.AsParts parts ->
          () -> compileNanosIn(value, info, whole, inputs, literals, sink);
      case VarkaTypes.Admission.Owed owed -> null;
      case VarkaTypes.Admission.Declined declined -> null;
    };
  }

  /**
   * A decimal {@code IN}: a type past the long lane goes to {@link #compileWideDecimalIn}; the
   * value of a narrower one through {@link VarkaDecimalCompiler#value}, first, so that a rescale
   * it cannot take declines with that compiler's reason before an
   * element is read, and each element as its unscaled long at the value's scale. Type coercion
   * gives the value and every element of an {@code In} one type, a column of the smaller scale
   * sitting under its rescale, so each {@code In} element is held exactly. An {@code InSet}'s
   * raw {@code Decimal}s compare with Spark's {@code Decimal} equality, by value, so one that no
   * value of the type can equal - more digits of scale than the type's, or past its precision -
   * is dropped, as false on every row, never as unknown; a list that drops to nothing declines
   * as an empty one. A type wider than 18 digits is {@link #compileWideDecimalIn}'s.
   */
  private static Optional<Cond> compileDecimalIn(
      Expression value,
      DecimalType type,
      VarkaTypes.Info info,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (type.precision() > VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION) {
      return compileWideDecimalIn(value, type, info, whole, inputs, literals, sink);
    }
    sink.enterDecimal();
    try {
      Optional<VarkaVectorIR> compiled = VarkaDecimalCompiler.value(value, inputs, literals, sink)
          .map(VarkaDecimalCompiler.Scaled::unscaled);
      if (compiled.isEmpty()) {
        return Optional.empty();
      }
      Iterator<OptionalLong> elements = inElements(whole, info.id())
          .filter(v -> !(v instanceof Decimal d) || VarkaDecimalCompiler.unscaledAt(d, type)
              .isPresent())
          .map(v -> v instanceof Decimal d ? VarkaDecimalCompiler.unscaledAt(d, type)
              : OptionalLong.empty())
          .iterator();
      return compileIn(elements, () -> compiled, info, whole, literals, sink);
    } finally {
      sink.exitDecimal();
    }
  }

  /**
   * A decimal {@code IN} wider than 18 digits (`m8/VARKA-359.md` 2.5): the value as its two words,
   * first, as {@link #compileDecimalIn} reads a long's, then each element as its unscaled value at
   * the value's scale, dropped where no value of the type equals it, and the chain the balanced
   * {@code OR} of {@code x = c} over the words, two long-table slots a literal. A null or
   * non-constant element declines the list and an empty list declines, as for every other lane.
   * Each leaf is three nodes where a long's is one, so the cap is half the long's,
   * {@link #MAX_WIDE_IN}: eight values make the 31 op nodes {@code MAX_IN_LITERALS} was sized to.
   */
  private static Optional<Cond> compileWideDecimalIn(
      Expression value,
      DecimalType type,
      VarkaTypes.Info info,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    sink.enterDecimal();
    try {
      Optional<VarkaDecimalCompiler.Pair> compiled =
          VarkaDecimalCompiler.wideOperand(value, inputs, literals, sink);
      if (compiled.isEmpty()) {
        return Optional.empty();
      }
      TreeSet<BigInteger> values = new TreeSet<>();
      Iterator<Object> elements = inElements(whole, info.id()).iterator();
      while (elements.hasNext()) {
        Object element = elements.next();
        if (!(element instanceof Decimal d)) {
          sink.note("IN list has a null or non-literal element", whole);
          return Optional.empty();
        }
        VarkaDecimalCompiler.wideUnscaledAt(d, type).ifPresent(values::add);
        if (values.size() > MAX_WIDE_IN) {
          sink.note("IN list longer than the fused cap of " + MAX_WIDE_IN + " for a decimal "
              + "wider than " + VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION + " digits",
              whole);
          return Optional.empty();
        }
      }
      if (values.isEmpty()) {
        sink.note("IN list is empty", whole);
        return Optional.empty();
      }
      List<Cond> leaves = new ArrayList<>();
      for (BigInteger v : values) {
        leaves.add(VarkaDecimalCompiler.equalsConstant(compiled.get(), v, sink));
      }
      return Optional.of(balancedOr(leaves));
    } finally {
      sink.exitDecimal();
    }
  }

  /**
   * An {@code IN} over a nanosecond timestamp: the balanced {@code OR} of {@code x = c} over the
   * two words of each, two long-table slots a literal, sorted and each value once. A null or
   * non-constant element declines the list and an empty list declines, as for every other lane.
   * A leaf is three nodes, as a wide decimal's is, so the cap is the same, {@link #MAX_WIDE_IN}.
   */
  private static Optional<Cond> compileNanosIn(
      Expression value,
      VarkaTypes.Info info,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // The value first: a switched-off family, or a cast it holds, is the reason that is kept.
    Optional<VarkaNanosCompiler.Parts> compiled =
        VarkaNanosCompiler.parts(value, inputs, literals, sink);
    if (compiled.isEmpty()) {
      return Optional.empty();
    }
    var values = new TreeSet<TimestampNanosVal>();
    Iterator<Object> elements = inElements(whole, info.id()).iterator();
    while (elements.hasNext()) {
      if (!(elements.next() instanceof TimestampNanosVal v)) {
        return sink.decline("IN list has a null or non-literal element", whole);
      }
      values.add(v);
      if (values.size() > MAX_WIDE_IN) {
        return sink.decline("IN list longer than the fused cap of " + MAX_WIDE_IN
            + " for a nanosecond timestamp", whole);
      }
    }
    if (values.isEmpty()) {
      return sink.decline("IN list is empty", whole);
    }
    var leaves = new ArrayList<Cond>();
    for (TimestampNanosVal v : values) {
      leaves.add(VarkaNanosCompiler.equalsConstant(compiled.get(), v, sink));
    }
    return Optional.of(balancedOr(leaves));
  }

  /**
   * The most values an {@code IN} over values of two words fuses ({@link #compileWideDecimalIn},
   * {@link #compileNanosIn}).
   */
  static final int MAX_WIDE_IN = VarkaNodeCompiler.MAX_IN_LITERALS / 2;

  /** An {@code In} element that is not a constant of the value's type, which declines the list. */
  private static final Object NOT_CONSTANT = new Object();

  /**
   * The elements of {@code whole}, an {@code In} or an {@code InSet}, as Spark values, read one at
   * a time as the stream is consumed, so that a list longer than the cap is read only up to the
   * element that passes it: an {@code InSet} can hold thousands. {@code In} holds expressions,
   * each read through {@link #constantValue}, and {@code InSet} the values themselves.
   */
  private static Stream<Object> inElements(Expression whole, VarkaTypeId id) {
    return switch (whole) {
      case In in -> CollectionConverters.asJava(in.list()).stream()
          .map(element -> constantValue(element, id));
      case InSet inSet -> CollectionConverters.asJava(inSet.hset()).stream().map(v -> (Object) v);
      default -> throw VarkaErrors.illegalArgument("not an IN: " + whole);
    };
  }

  /**
   * The value of an {@code In} element that is a constant of the value's type, null for a null:
   * a literal, or a foldable expression evaluated once here, such as the cast type coercion puts
   * over an int literal in a bigint {@code IN}, which a query's optimizer folds and a hand-built
   * tree may not. {@link #NOT_CONSTANT} for anything else, and for an element whose evaluation
   * throws - an ANSI cast out of range - which the row engine then raises on the row. Any throw
   * Spark's {@code NonFatal} admits declines, a checked one out of Scala code as well, so that the
   * list stays on the row engine instead of failing the plan; a fatal one, such as running out of
   * memory, propagates.
   */
  private static @Nullable Object constantValue(Expression element, VarkaTypeId id) {
    if (!element.foldable() || VarkaTypes.idOf(element.dataType()) != id) {
      return NOT_CONSTANT;
    }
    if (element instanceof Literal l) {
      return l.value();
    }
    try {
      return element.eval(null);
    } catch (Throwable t) {
      if (!NonFatal.apply(t)) {
        throw t;
      }
      return NOT_CONSTANT;
    }
  }

  /**
   * Compiles an IN list whose elements are lane bits, empty for a null or non-literal element:
   * dedup and sort them - Kleene OR is commutative and EQ is pure, so the order is free, and a
   * canonical order keeps the literal slots and the shape hash deterministic ({@code InSet} hands
   * the values over as an unordered set) - then a <b>balanced</b> pairwise fold of OR over the EQ
   * leaves. Sign-extended to a long, the bits of an int lane sort as its ints do; a floating
   * value is kept under {@link #sparkEqualityKey}, so both zeros are one element and every NaN
   * one, as Spark's {@code IN} has them. The fold shape is part of the cap arithmetic:
   * balanced, {@code MaxInLiterals} literals are {@code ceil(log2 n) + 1} levels and
   * {@code 2n - 1} op nodes; a right-nested fold would hit the emitter's depth cap at 15. Above
   * the cap, with any non-literal or null element, or with no element, the entry declines with
   * its reason. The elements are read in order and the reading stops at the first that declines
   * the list - a null or non-literal one, or the one whose value passes the cap - so a list
   * that is both too long and holds a null names whichever its reading meets first.
   *
   * <p>The value, compiled by {@code value} once the elements are read, has to be on its type's
   * own lane, and each literal takes a slot on that lane, in the table of its width
   * ({@link VarkaNodeCompiler#bitsSlot}). A value on any other lane declines: an int's literal
   * slotted on a narrower lane would be truncated ({@code 300} on the byte lane is {@code 44}),
   * and a float's bits compared as ints are not its equality. No compiled value is on another
   * lane than its type's, since every widening is a cast that changes the type as well, so the
   * decline guards against a lowering that breaks that rule.
   */
  private static Optional<Cond> compileIn(
      Iterator<OptionalLong> elements,
      Supplier<Optional<VarkaVectorIR>> value,
      VarkaTypes.Info info,
      Expression whole,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (!elements.hasNext()) {
      // Spark's answer is false, or null over a null value under its legacy flag; the optimizer
      // folds it before a plan reaches here, so only a hand-built tree arrives.
      sink.note("IN list is empty", whole);
      return Optional.empty();
    }
    LaneType own = info.lane().orElseThrow();
    TreeSet<Long> values = new TreeSet<>();
    while (elements.hasNext()) {
      OptionalLong element = elements.next();
      if (element.isEmpty()) {
        sink.note("IN list has a null or non-literal element", whole);
        return Optional.empty();
      }
      values.add(sparkEqualityKey(element.getAsLong(), own));
      if (values.size() > VarkaNodeCompiler.MAX_IN_LITERALS) {
        sink.note("IN list longer than the fused cap of " + VarkaNodeCompiler.MAX_IN_LITERALS,
            whole);
        return Optional.empty();
      }
    }
    Optional<VarkaVectorIR> compiledValue = value.get();
    if (compiledValue.isEmpty()) {
      return Optional.empty();
    }
    LaneType at = compiledValue.get().laneType();
    if (at != own) {
      if (at.isFloating() || own.isFloating()) {
        notMixed(whole, sink, at, own);
        return Optional.empty();
      }
      return sink.decline("an IN value off its type's lane", whole);
    }
    List<Cond> leaves = new ArrayList<>();
    for (long v : values) {
      leaves.add(at.isFloating() ? constantCompare(CompareOp.EQ, compiledValue.get(), v, literals,
          sink) : new Compare(CompareOp.EQ, compiledValue.get(),
          VarkaNodeCompiler.bitsSlot(v, at, literals, sink)));
    }
    return Optional.of(balancedOr(leaves));
  }

  /**
   * The bits an IN literal is kept under, one per value Spark's {@code IN} tells apart: the bits
   * themselves on an integral lane, and on a floating one {@code 0.0}'s for both zeros and the
   * canonical NaN's for every NaN. {@code In} compares through {@code SQLOrderingUtil}'s order,
   * where {@code -0.0} equals {@code 0.0} and every NaN every other, and {@code InSet} finds the
   * zeros equal and any NaN by its NaN test; the lane's EQ is that equality too. So the values
   * this merges are one leaf of the chain, and one literal against the cap.
   */
  private static long sparkEqualityKey(long bits, LaneType lane) {
    if (!lane.isFloating()) {
      return bits;
    }
    double x = lane.floatingValue(bits);
    return Double.isNaN(x) ? lane.floatingBits(Double.NaN) : x == 0.0d ? 0L : bits;
  }

  /** Pairwise-reduces conditions into a balanced OR tree; the base of the cap arithmetic. */
  private static Cond balancedOr(List<Cond> level) {
    return balancedFold(level, VarkaCondNodes.Or::new);
  }

  /**
   * Pairwise-reduces conditions into a balanced tree of {@code combine} - the shared shape behind
   * {@link #balancedOr} and the predicate's {@link #andFold}.
   */
  private static Cond balancedFold(List<Cond> conds, BinaryOperator<Cond> combine) {
    if (conds.isEmpty()) {
      throw VarkaErrors.illegalArgument(
          "requirement failed: balancedFold needs at least one condition");
    }
    List<Cond> level = conds;
    while (level.size() > 1) {
      List<Cond> next = new ArrayList<>();
      for (int i = 0; i < level.size(); i += 2) {
        next.add(i + 1 < level.size() ? combine.apply(level.get(i), level.get(i + 1))
            : level.get(i));
      }
      level = next;
    }
    return level.get(0);
  }

  /**
   * Compiles the operand of a validity predicate, which must be a predicate itself, a decimal
   * value, or land on a bare column. A predicate compiles as a condition, whose validity is
   * whether it is known. A decimal value of any form {@code VarkaDecimalCompiler} builds has its
   * validity derived from its leaves' words ({@code VarkaDecimalCompiler.nullTested}), so it
   * need not be a bare column. Any other value must land on a bare column: the emitter reads the
   * column's per-lane-group validity word, and only a column's word is live before value
   * emission (the recorded milestone-3 restriction). As in {@code compileCoalesce} above, the
   * {@code ColumnRef} match is a proxy for "bare column" that depends on every relabel
   * expression compiling to {@code ColumnRef} staying a null-intolerant identity.
   *
   * <p>The column may be a date or an {@code IntegerType} one. Both are the same int32 lane and
   * the same validity word, and the int case is not optional: Spark's optimizer infers
   * {@code isnotnull(i)} beside any null-intolerant predicate on {@code i}, so refusing it would
   * leave a residual row filter above every fused int comparison (VARKA-122) - the kernel would do
   * the comparison and the row engine would still visit every row to check the null.
   */
  private static Optional<Cond> compileValidity(
      Expression child,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // A predicate's validity is whether it is known, true or false: `(a < b) IS NULL` is the
    // unknown partition of `a < b`, read off the masks the condition computes (VARKA-334).
    if (child.dataType().equals(DataTypes.BooleanType)) {
      return compileCond(child, inputs, literals, sink).map(VarkaCondNodes.IsNotNull::new);
    }
    // A decimal value's null test reads its leaves' words, over the decimal leaf (VARKA-347,
    // VARKA-348).
    if (VarkaDecimalCompiler.isDecimal(child)) {
      return VarkaDecimalCompiler.nullTested(child, inputs, literals, sink);
    }
    Optional<VarkaVectorIR> compiled;
    if (VarkaTypes.isNanos(child.dataType())) {
      // Both words of a nanosecond timestamp are valid on the same rows, so the first says it.
      compiled = VarkaNanosCompiler.micros(child, inputs, literals, sink);
    } else if (child instanceof BoundReference br && br.dataType().equals(DataTypes.IntegerType)) {
      compiled = Optional.of(VarkaNodeCompiler.columnRef(br, inputs, LaneType.INT));
    } else {
      compiled = VarkaNodeCompiler.compileNode(child, inputs, literals, sink);
    }
    if (compiled.isEmpty()) {
      return Optional.empty();
    }
    if (compiled.get() instanceof ColumnRef ref) {
      return Optional.of(new VarkaCondNodes.IsNotNull(ref));
    }
    return sink.decline("validity predicate over a non-column operand", whole);
  }

  /** The column and the sorted, merged range ends of a disjunction that is a range set. */
  record RangeSet(BoundReference column, List<Integer> bounds) {
  }

  /** One range over a column, inclusive at both ends. */
  private record Range(BoundReference column, long lo, long hi) {
  }

  /** One side of a range: the column, and a lower or an upper bound as an inclusive long. */
  private record Side(BoundReference column, OptionalLong lower, OptionalLong upper) {
  }

  /**
   * {@code or} as a range set, if it is one: two or more disjuncts, each a range over the same int
   * or date column with literal bounds - {@code c >= a and c <= b} in either order and either
   * operand order, {@code c = a}, or a strict bound, which moves by one - as the column and the
   * ranges' bounds, sorted by lower bound and merged where they overlap or touch. Empty for
   * anything else, which then compiles as the comparisons it is written as. A disjunct whose range
   * is empty ({@code c > a and c < a + 1}) selects nothing and is dropped; if all are, it is not a
   * set.
   */
  static Optional<RangeSet> rangeSet(Or or) {
    List<Expression> parts = new ArrayList<>();
    disjuncts(or, parts);
    List<Range> ranges = new ArrayList<>();
    for (Expression part : parts) {
      range(part).ifPresent(ranges::add);
    }
    if (parts.size() < 2 || ranges.size() != parts.size() || !oneColumn(ranges)) {
      return Optional.empty();
    }
    List<Range> nonEmpty = new ArrayList<>(ranges.size());
    for (Range r : ranges) {
      if (r.lo() <= r.hi()) {
        nonEmpty.add(r);
      }
    }
    // A stable sort by lower bound, as the merge below needs.
    nonEmpty.sort(Comparator.comparingLong(Range::lo));
    List<long[]> merged = new ArrayList<>();
    for (Range r : nonEmpty) {
      long[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
      if (last != null && r.lo() <= last[1] + 1) {
        last[1] = Math.max(last[1], r.hi());
      } else {
        merged.add(new long[] {r.lo(), r.hi()});
      }
    }
    if (merged.isEmpty()) {
      return Optional.empty();
    }
    // The strict bounds moved by one in longs; clamp back into the int range, which a moved
    // bound can only have left by stepping past an int extreme that no int value is beyond.
    List<Integer> bounds = new ArrayList<>();
    for (long[] range : merged) {
      bounds.add(clamp(range[0]));
      bounds.add(clamp(range[1]));
    }
    return Optional.of(new RangeSet(ranges.get(0).column(), List.copyOf(bounds)));
  }

  private static int clamp(long v) {
    return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v));
  }

  /** Whether every range is over the same (ordinal, data type) column as the first. */
  private static boolean oneColumn(List<Range> ranges) {
    BoundReference first = ranges.get(0).column();
    for (Range r : ranges) {
      if (r.column().ordinal() != first.ordinal()
          || !r.column().dataType().equals(first.dataType())) {
        return false;
      }
    }
    return true;
  }

  private static void disjuncts(Expression e, List<Expression> out) {
    if (e instanceof Or or) {
      disjuncts(or.left(), out);
      disjuncts(or.right(), out);
    } else {
      out.add(e);
    }
  }

  private static Optional<BoundReference> column(Expression e) {
    if (e instanceof BoundReference br
        && (br.dataType().equals(DataTypes.IntegerType)
            || br.dataType().equals(DataTypes.DateType))) {
      return Optional.of(br);
    }
    return Optional.empty();
  }

  private static OptionalLong bound(Expression e, BoundReference of) {
    if (e instanceof Literal l && l.value() instanceof Integer v
        && l.dataType().equals(of.dataType())) {
      return OptionalLong.of(v.longValue());
    }
    return OptionalLong.empty();
  }

  /**
   * One side of a range. Which bound it is depends on the operator and on which operand is the
   * column: {@code c >= a} is a lower bound, {@code a >= c} an upper one.
   */
  private static Optional<Side> side(Expression e) {
    return switch (e) {
      case GreaterThanOrEqual n -> oriented(n.left(), n.right(), true, false);
      case GreaterThan n -> oriented(n.left(), n.right(), true, true);
      case LessThanOrEqual n -> oriented(n.left(), n.right(), false, false);
      case LessThan n -> oriented(n.left(), n.right(), false, true);
      default -> Optional.empty();
    };
  }

  /**
   * {@code columnIsLower}: whether the operator bounds the column from below when the column is
   * its left operand.
   */
  private static Optional<Side> oriented(
      Expression l, Expression r, boolean columnIsLower, boolean strict) {
    long step = strict ? 1L : 0L;
    Optional<BoundReference> left = column(l);
    if (left.isPresent()) {
      OptionalLong v = bound(r, left.get());
      if (v.isPresent()) {
        return Optional.of(sideOf(left.get(), v.getAsLong(), columnIsLower, step));
      }
    }
    Optional<BoundReference> right = column(r);
    if (right.isPresent()) {
      OptionalLong v = bound(l, right.get());
      if (v.isPresent()) {
        return Optional.of(sideOf(right.get(), v.getAsLong(), !columnIsLower, step));
      }
    }
    return Optional.empty();
  }

  private static Side sideOf(BoundReference col, long v, boolean lower, long step) {
    return lower
        ? new Side(col, OptionalLong.of(v + step), OptionalLong.empty())
        : new Side(col, OptionalLong.empty(), OptionalLong.of(v - step));
  }

  private static Optional<Range> range(Expression e) {
    if (e instanceof EqualTo eq) {
      Optional<BoundReference> left = column(eq.left());
      if (left.isPresent() && bound(eq.right(), left.get()).isPresent()) {
        long v = bound(eq.right(), left.get()).getAsLong();
        return Optional.of(new Range(left.get(), v, v));
      }
      Optional<BoundReference> right = column(eq.right());
      if (right.isPresent() && bound(eq.left(), right.get()).isPresent()) {
        long v = bound(eq.left(), right.get()).getAsLong();
        return Optional.of(new Range(right.get(), v, v));
      }
      return Optional.empty();
    }
    if (e instanceof And and) {
      Optional<Side> l = side(and.left());
      Optional<Side> r = side(and.right());
      if (l.isEmpty() || r.isEmpty()) {
        return Optional.empty();
      }
      Side a = l.get();
      Side b = r.get();
      if (a.column().ordinal() != b.column().ordinal()
          || !a.column().dataType().equals(b.column().dataType())) {
        return Optional.empty();
      }
      OptionalLong lo = a.lower().isPresent() ? a.lower() : b.lower();
      OptionalLong hi = a.upper().isPresent() ? a.upper() : b.upper();
      if (lo.isEmpty() || hi.isEmpty() || a.lower().isPresent() == b.lower().isPresent()) {
        return Optional.empty();
      }
      return Optional.of(new Range(a.column(), lo.getAsLong(), hi.getAsLong()));
    }
    return Optional.empty();
  }

  private static Optional<Cond> compare(
      CompareOp op,
      BinaryComparison cmp,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (cmp.left().dataType().equals(DataTypes.BooleanType)) {
      return compileConds(List.of(cmp.left(), cmp.right()), inputs, literals, sink)
          .flatMap(both -> meetAll(cmp, sink, both))
          .map(both -> new VarkaCondNodes.BoolCompare(op, both.get(0), both.get(1)));
    }
    // Two decimals compare as their unscaled values at the common scale coercion gave them,
    // longs within 18 digits (VARKA-347, VARKA-348) and two words each above (VARKA-359), read by
    // the decimal compiler rather than by compileNode, which declines a decimal in a value
    // position.
    if (VarkaDecimalCompiler.isDecimal(cmp.left())) {
      return VarkaDecimalCompiler.comparison(op, cmp, cmp.left(), cmp.right(), inputs, literals,
          sink);
    }
    // Two nanosecond timestamps compare over the two words of each. Type coercion gives them one
    // type, an operand of fewer digits or of microseconds under a cast that names itself.
    if (VarkaTypes.isNanos(cmp.left().dataType())) {
      return VarkaNanosCompiler.comparison(op, cmp.left(), cmp.right(), inputs, literals, sink);
    }
    // A floating value against a literal of its type (VARKA-341): the constant's bits choose
    // the lowering, so the literal is read here and only the other operand compiled. A literal
    // of another type, which only a hand-built tree holds, is left to the general form below,
    // whose lane check declines it: its bits are not a value at this lane.
    Optional<LaneType> floating = VarkaFloatingCompiler.floatingLane(cmp.left().dataType());
    if (floating.isPresent()) {
      OptionalLong right = floatingConstant(cmp.right(), floating.get());
      OptionalLong left = right.isPresent() ? OptionalLong.empty()
          : floatingConstant(cmp.left(), floating.get());
      if (right.isPresent() || left.isPresent()) {
        Optional<VarkaVectorIR> x = operand(right.isPresent() ? cmp.left() : cmp.right(),
            inputs, literals, sink);
        if (x.isEmpty()) {
          return Optional.empty();
        }
        if (x.get().laneType() != floating.get()) {
          notMixed(cmp, sink, x.get().laneType(), floating.get());
          return Optional.empty();
        }
        return Optional.of(right.isPresent()
            ? constantCompare(op, x.get(), right.getAsLong(), literals, sink)
            : constantCompare(swapped(op), x.get(), left.getAsLong(), literals, sink));
      }
    }
    Optional<VarkaVectorIR> left = operand(cmp.left(), inputs, literals, sink);
    if (left.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> right = operand(cmp.right(), inputs, literals, sink);
    if (right.isEmpty()) {
      return Optional.empty();
    }
    // A narrow column compared with an int literal, which is what `smallint_col > 5` becomes
    // when a suite hands the compiler the unresolved tree, is two lanes in one comparison. The
    // IR has no conversion for it here (VARKA-329 leaves `CAST(smallint AS int)` to its own
    // row), so the conjunct declines with the lane's reason rather than throwing.
    if (!sameLane(cmp, sink, left.get(), right.get())) {
      return Optional.empty();
    }
    return Optional.of(new Compare(op, left.get(), right.get()));
  }

  /**
   * The lane bits of {@code e} when it is a non-null literal whose type is on the floating
   * {@code lane}, else empty.
   */
  private static OptionalLong floatingConstant(Expression e, LaneType lane) {
    if (!(e instanceof Literal l) || l.value() == null
        || !VarkaFloatingCompiler.floatingLane(l.dataType()).equals(Optional.of(lane))) {
      return OptionalLong.empty();
    }
    VarkaTypeId id = VarkaTypes.idOf(l.dataType());
    return id == null ? OptionalLong.empty() : VarkaTypes.info(id).laneBits(l.value());
  }

  /** {@code op} with its operands swapped: {@code c < x} is {@code x > c}. */
  private static CompareOp swapped(CompareOp op) {
    return switch (op) {
      case LT -> CompareOp.GT;
      case LE -> CompareOp.GE;
      case GT -> CompareOp.LT;
      case GE -> CompareOp.LE;
      case EQ -> CompareOp.EQ;
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE ->
          throw VarkaErrors.illegalArgument("no SQL comparison is " + op);
    };
  }

  /**
   * Spark's {@code x op c} at a floating lane, {@code c} a constant of the lane given by its
   * bits: the literal-specialised compares (VARKA-341). Spark's order is IEEE's with NaN placed
   * above every value, so the NaN tests of the general lowering
   * ({@code VarkaVectorWalk.emitFloatingCompare}) are only needed where a NaN can meet one:
   * <ul>
   *   <li>against a {@code c} that is not NaN, {@code =}, {@code <} and {@code <=} are the bare
   *       IEEE compares - a NaN {@code x} is equal to, less than and at most no such {@code c} -
   *       and {@code >} and {@code >=} are the negations of {@code <=} and {@code <}, true for a
   *       NaN {@code x} as Spark has it; IEEE's {@code ==} already takes {@code -0.0} as
   *       {@code 0.0};
   *   <li>against a NaN, {@code x = NaN} and {@code x >= NaN} hold exactly where {@code x} is
   *       NaN, and {@code x < NaN} exactly where it is not. The one IEEE compare that is false
   *       for NaN alone is {@code x <= +Infinity}, so those are its negation and itself, with no
   *       NaN test; {@code x <= NaN} and {@code x > NaN} answer the same on every valid row and
   *       keep the general form, Spark's optimizer leaving them as rare as they are.
   * </ul>
   * Each is one node a null {@code x} leaves unknown, as Spark's comparison is null there.
   */
  private static Cond constantCompare(CompareOp op, VarkaVectorIR x, long bits,
      VarkaSlotTable literals, DeclineSink sink) {
    LaneType lane = x.laneType();
    if (Double.isNaN(lane.floatingValue(bits))) {
      return switch (op) {
        case EQ, GE -> new VarkaCondNodes.Not(notNaN(x, literals, sink));
        case LT -> notNaN(x, literals, sink);
        case LE, GT -> new Compare(op, x, VarkaNodeCompiler.bitsSlot(bits, lane, literals, sink));
        case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE ->
            throw VarkaErrors.illegalArgument("no SQL comparison is " + op);
      };
    }
    VarkaVectorIR c = VarkaNodeCompiler.bitsSlot(bits, lane, literals, sink);
    return switch (op) {
      case EQ -> new Compare(CompareOp.IEEE_EQ, x, c);
      case LT -> new Compare(CompareOp.IEEE_LT, x, c);
      case LE -> new Compare(CompareOp.IEEE_LE, x, c);
      case GT -> new VarkaCondNodes.Not(new Compare(CompareOp.IEEE_LE, x, c));
      case GE -> new VarkaCondNodes.Not(new Compare(CompareOp.IEEE_LT, x, c));
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE ->
          throw VarkaErrors.illegalArgument("no SQL comparison is " + op);
    };
  }

  /** {@code x <= +Infinity}, the IEEE compare false where {@code x} is NaN and nowhere else. */
  private static Cond notNaN(VarkaVectorIR x, VarkaSlotTable literals, DeclineSink sink) {
    return new Compare(CompareOp.IEEE_LE, x, VarkaNodeCompiler.bitsSlot(
        x.laneType().floatingBits(Double.POSITIVE_INFINITY), x.laneType(), literals, sink));
  }

  /**
   * {@code left <=> right}: never null, true where both operands are null or both are equal.
   * Over value operands it is {@link VarkaCondNodes.NullSafeEqual}. A predicate against a boolean
   * literal, which is how {@code p IS [NOT] TRUE|FALSE} parses and what the optimizer makes of
   * {@code IF(p, true, false)}, is composed from the nodes that exist: {@code p <=> true} is known
   * true exactly where {@code p} is, and known false everywhere else, which is {@code p AND p IS
   * NOT NULL}; {@code p <=> false} is the same over {@code NOT p}. Two predicates compared with
   * each other are not claimed: they wait on the boolean operand forms. A null literal operand
   * declines; the optimizer has made it {@code IS NULL} by default.
   */
  private static Optional<Cond> nullSafeEqual(
      EqualNullSafe n,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (isNullLiteral(n.left()) || isNullLiteral(n.right())) {
      return sink.decline("null-safe equality with a null literal", n);
    }
    if (n.left().dataType().equals(DataTypes.BooleanType)) {
      Optional<Boolean> right = booleanLiteral(n.right());
      Optional<Boolean> left = booleanLiteral(n.left());
      if (right.isPresent() == left.isPresent()) {
        // Two predicates (or two literals the optimizer left): a node of its own, total.
        return compileConds(List.of(n.left(), n.right()), inputs, literals, sink)
            .flatMap(both -> meetAll(n, sink, both))
            .map(both -> new VarkaCondNodes.BoolNullSafeEq(both.get(0), both.get(1)));
      }
      Expression predicate = right.isPresent() ? n.left() : n.right();
      boolean expected = right.isPresent() ? right.get() : left.get();
      Optional<Cond> p = compileCond(predicate, inputs, literals, sink);
      if (p.isEmpty()) {
        return p;
      }
      Cond known = expected ? p.get() : new VarkaCondNodes.Not(p.get());
      return Optional.of(new VarkaCondNodes.And(known, new VarkaCondNodes.IsNotNull(known)));
    }
    // Two decimals at their common scale, as compare takes them (VARKA-347, VARKA-348,
    // VARKA-359).
    if (VarkaDecimalCompiler.isDecimal(n.left())) {
      return VarkaDecimalCompiler.nullSafeEqual(n, n.left(), n.right(), inputs, literals, sink);
    }
    if (VarkaTypes.isNanos(n.left().dataType())) {
      return VarkaNanosCompiler.nullSafeEqual(n.left(), n.right(), inputs, literals, sink);
    }
    Optional<VarkaVectorIR> left = operand(n.left(), inputs, literals, sink);
    if (left.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> right = operand(n.right(), inputs, literals, sink);
    if (right.isEmpty()) {
      return Optional.empty();
    }
    // The two operands' widths have to agree, as they do for compare: NullSafeEqual is lane-wise,
    // and a narrow lane beside an int one has no lowering. Declined, not thrown.
    if (!sameLane(n, sink, left.get(), right.get())) {
      return Optional.empty();
    }
    return Optional.of(new VarkaCondNodes.NullSafeEqual(left.get(), right.get()));
  }

  private static boolean isNullLiteral(Expression e) {
    return e instanceof Literal l && l.value() == null;
  }

  /** The value of a non-null boolean literal, or empty for anything else. */
  private static Optional<Boolean> booleanLiteral(Expression e) {
    return e instanceof Literal l && l.value() instanceof Boolean b ? Optional.of(b)
        : Optional.empty();
  }

  /**
   * What a comparison's operands may be, beyond what {@code compileNode} yields. An int literal
   * against a fused int field - {@code weekofyear(d) = 53}, {@code month(d) = 6} - is a comparison
   * of two int lanes like any other, and the literal takes a slot the way a date literal does. An
   * {@code IntegerType} column is the same lane read from a different place, which
   * {@code intOperand} already admits for arithmetic (VARKA-63), so {@code i > 0} and
   * {@code i < i2} compare in the kernel rather than leaving a residual row filter above it. Both
   * cases are stated here rather than in {@code compileNode}, whose value leaves stay
   * {@code DateType}: a bare int has no meaning as a <i>date</i> operand, and widening that would
   * admit {@code date_add(d, i)}'s offset as a date.
   *
   * <p>There is no guard question. A comparison produces a mask, not a value, so no result can
   * leave the int range - which is why this takes one rule where VARKA-63's arithmetic needed an
   * overflow mode.
   */
  private static Optional<VarkaVectorIR> operand(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> leaf = VarkaNodeCompiler.intLeaf(e, inputs, literals);
    return leaf.isPresent() ? leaf : VarkaNodeCompiler.compileNode(e, inputs, literals, sink);
  }
}
