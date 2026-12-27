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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeChecks.requireNarrowOrInt;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeChecks.requireSameLane;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.NO_WORD;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.List;
import java.util.Objects;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Truth;

/**
 * The IR's cond nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaCondNodes {

  /**
   * {@code left OP right} over two operands on one lane, which the constructor requires to
   * agree - dates at the int lane, and the mask this produces is of that lane's species.
   * Null-intolerant: the result is known (true or false) exactly where both operands are valid,
   * unknown elsewhere.
   */
  record Compare(CompareOp op, VarkaVectorIR left, VarkaVectorIR right, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Compare {
      requireSameLane("a comparison", left, right);
      if (op.isUnsigned() && left.laneType().isFloating()) {
        throw VarkaErrors.illegalArgument("an unsigned comparison " + op + " takes an integral "
            + "lane, not " + left.laneType());
      }
      if (op.isIeee() && !left.laneType().isFloating()) {
        throw VarkaErrors.illegalArgument("an IEEE comparison " + op + " takes a floating "
            + "lane, not " + left.laneType());
      }
      hash = hashOf(op, left, right);
    }

    public Compare(CompareOp op, VarkaVectorIR left, VarkaVectorIR right) {
      this(op, left, right, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the compare (an unsigned one too: it is the lane's own
      // operator). At a floating lane a non-IEEE compare is Spark's order built from IEEE
      // compares and NaN tests.
      int weight = left.laneType().isFloating() && !op.isIeee()
          ? VarkaEmitBudget.FLOATING_ORDER_WEIGHT : 1;
      return new VarkaNodeProps(NEVER, false, NO_WORD, weight,
          getClass().getSimpleName() + '/' + op + '/' + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.VALUE);
    }
  }

  /**
   * Null-safe equality, {@code left <=> right}, over two operands on one lane (the constructor
   * requires the lanes to agree, as {@link Compare}'s does). Unlike every other comparison it is
   * not null-intolerant: two null operands are equal and one null operand is not equal to a valid
   * one. So it is <i>total</i>, as {@link IsNotNull} is: with {@code vA}, {@code vB} the operands'
   * validity words and {@code E} the lane's equality mask,
   * {@code kT = (E & vA & vB) | ~(vA | vB)} (both valid and equal, or both null) and
   * {@code kF = ~kT}, so no lane is ever unknown and {@link Not}, {@link And}, {@link Or} and a
   * filter root read it through the known-true and known-false masks unchanged. A null lane's
   * stored value is undefined and never reaches the answer: {@code E} is ANDed with both
   * validity words. A dense body has no null lane, so there it is {@link Compare}'s EQ mask.
   * The operands are value nodes, so a computed operand's validity is read after its value walk,
   * which {@link IsNotNull} over a value cannot do; a predicate operand is not one, and
   * {@code p <=> true} is composed from {@link And} and {@link IsNotNull} by the compiler.
   */
  record NullSafeEqual(VarkaVectorIR left, VarkaVectorIR right, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public NullSafeEqual {
      requireSameLane("a null-safe equality", left, right);
      hash = hashOf(left, right);
    }

    public NullSafeEqual(VarkaVectorIR left, VarkaVectorIR right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the compare, or Spark's floating order at a floating lane.
      return new VarkaNodeProps(NEVER, false, NO_WORD,
          left.laneType().isFloating() ? VarkaEmitBudget.FLOATING_ORDER_WEIGHT : 1,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.VALUE);
    }
  }

  /**
   * A {@code BOOLEAN} input column read as a condition. Arrow keeps a boolean column as two
   * bitmaps in the layout of a validity bitmap: a data bit (1 is true) and a validity bit, so
   * the leaf reads its data word exactly as an input's validity word is read, {@code d}. With
   * {@code v} the column's validity word, {@code kT = d & v} and {@code kF = ~d & v}: the data bit
   * under a null slot is arbitrary (Spark's writer clears only the validity bit) and the AND with
   * {@code v} keeps it from the answer. In a dense body, where nothing is null, the leaf is the
   * mask {@code VectorMask.fromLong(species, d)}. The lane is the one the leaf's siblings compare
   * in, since a connective refuses to mix lanes; the bit read does not depend on it. The
   * one-argument form is the int lane, as {@link ColumnRef}'s is.
   */
  record BoolColumn(int ordinal, LaneType lane) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BoolColumn {
      Objects.requireNonNull(lane, "lane");
    }

    public BoolColumn(int ordinal) {
      this(ordinal, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // A leaf: a data word read, no lane call; its validity word is the column's.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal), 0,
          getClass().getSimpleName() + '/' + lane, FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * A boolean constant as a condition. The value is structure, not a slot, so it is in the shape.
   * {@code TRUE} is known true everywhere, {@code FALSE} known false everywhere and {@code NULL}
   * neither, which makes a null of valid inputs: a kernel holding one has no dense body, as a
   * {@code CASE WHEN} without an {@code ELSE} has none. The lane is its siblings', as
   * {@link BoolColumn}'s; the one-argument form is the int lane.
   */
  record CondConst(Truth value, LaneType lane) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CondConst {
      Objects.requireNonNull(value, "value");
      Objects.requireNonNull(lane, "lane");
    }

    public CondConst(Truth value) {
      this(value, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // A constant: no lane call.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 0, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A comparison of two boolean conditions, {@code false < true}, null-intolerant like
   * {@link Compare}. With {@code t}, {@code f} the children's known-true and known-false words
   * and {@code k = (t1 | f1) & (t2 | f2)} the lanes where both are known: {@code EQ} is
   * {@code kT = (t1 & t2) | (f1 & f2)}, {@code kF = (t1 & f2) | (f1 & t2)}; {@code LT} is
   * {@code kT = f1 & t2}, {@code GT} is {@code kT = t1 & f2}, {@code LE} is {@code kT = (f1 | t2)
   * & k} and {@code GE} is {@code kT = (t1 | f2) & k}, and for the four orderings
   * {@code kF = k & ~kT}. It is not built from {@link And} and {@link Or}: {@code EQ} would be
   * Kleene-correct that way, but {@code LE} and {@code GE} are not ({@code NOT a OR b} is true
   * for {@code a = NULL, b = TRUE}, where {@code a <= b} is null).
   */
  record BoolCompare(CompareOp op, Cond left, Cond right, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BoolCompare {
      requireSameLane("a boolean comparison", left, right);
      if (op.isUnsigned() || op.isIeee()) {
        throw VarkaErrors.illegalArgument("a boolean comparison has no unsigned or IEEE form: "
            + op);
      }
      hash = hashOf(op, left, right);
    }

    public BoolCompare(CompareOp op, Cond left, Cond right) { this(op, left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + op + '/' + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Choice between two conditions, {@code IF(c, t, e)} over booleans: {@code kT = (kT(c) & kT(t))
   * | (~kT(c) & kT(e))} and {@code kF} likewise, so an unknown {@code c} takes the ELSE branch, as
   * {@code If(null, a, b)} does. {@code CASE WHEN} and {@code coalesce} over booleans fold onto
   * it.
   */
  record CondIf(Cond cond, Cond thenCond, Cond elseCond, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CondIf {
      requireSameLane("a boolean choice", cond, thenCond, elseCond);
      hash = hashOf(cond, thenCond, elseCond);
    }

    public CondIf(Cond cond, Cond thenCond, Cond elseCond) { this(cond, thenCond, elseCond, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Null-safe equality of two boolean conditions, {@code a <=> b}: total, never unknown. With
   * {@code t}, {@code f} the known-true and known-false words and {@code k = t | f}:
   * {@code kT = (t1 & t2) | (f1 & f2) | (~k1 & ~k2)} (both true, both false or both unknown) and
   * {@code kF = (t1 & f2) | (f1 & t2) | (k1 ^ k2)}. The two words of a lane are complements, so
   * a consumer that truncates the bits above the lane count reads it as any other condition.
   */
  record BoolNullSafeEq(Cond left, Cond right, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BoolNullSafeEq {
      requireSameLane("a boolean null-safe equality", left, right);
      hash = hashOf(left, right);
    }

    public BoolNullSafeEq(Cond left, Cond right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Three-valued AND: known-true where both sides are known true, known-false where either
   * side is known false.
   */
  record And(Cond left, Cond right, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public And {
      requireSameLane("and", left, right);
      hash = hashOf(left, right);
    }

    public And(Cond left, Cond right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.COND);
    }
  }

  /** Three-valued OR, the dual of {@link And}. */
  record Or(Cond left, Cond right, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Or {
      requireSameLane("or", left, right);
      hash = hashOf(left, right);
    }

    public Or(Cond left, Cond right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.COND);
    }
  }

  /** Three-valued NOT: swaps the known-true and known-false masks - why known-false exists. */
  record Not(Cond child, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Not {
      hash = hashOf(child);
    }

    public Not(Cond child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.COND);
    }
  }

  /**
   * {@code child}'s three-valued answer read at {@code lane}, another lane than the child's own:
   * how conditions of two kinds - a {@code FLOAT} comparison and an int column's null test - meet
   * under one connective, whose operands must agree on their lane (`VARKA-343.md` 2.2.1). The
   * answer is the child's, row for row. In the masked body the node is free: a known-true or
   * known-false word holds a bit a row whatever the lane, so its words are the child's. In the
   * dense body it is the child's mask as one of {@code lane}'s species: by
   * {@code VectorMask.cast} between two lanes of one width, which have one lane count in a kernel,
   * and through the mask's word between the widths, where the 32-bit species has twice the 64-bit
   * one's lanes and its low half holds the group's rows. A narrow lane is refused: a narrow
   * condition is lifted to the int lane before it crosses.
   */
  record CrossLane(Cond child, LaneType lane, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CrossLane {
      Objects.requireNonNull(lane, "lane");
      if (lane == child.laneType() || lane.isNarrow() || child.laneType().isNarrow()) {
        throw VarkaErrors.illegalArgument("crossLane takes a condition to another lane and no "
            + "narrow one, not " + child.laneType() + " to " + lane + ", from a "
            + child.getClass().getSimpleName());
      }
      hash = hashOf(child, lane);
    }

    public CrossLane(Cond child, LaneType lane) { this(child, lane, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group. The cost feature names
      // both lanes of the cast or the word round trip.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + '/' + child.laneType() + '/' + lane, FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.COND);
    }
  }

  /**
   * The validity predicate: true exactly where {@code child} is non-null. The first
   * condition that reads an input's <i>validity</i> rather than comparing lane values - and the
   * first <i>total</i> one: SQL's {@code IS [NOT] NULL} never returns unknown, so its
   * known-true and known-false masks cover every lane ({@code kT = valid(child)},
   * {@code kF = ~valid(child)}). {@link And}/{@link Or}'s pair rules combine only their
   * children's pairs, so totality composes without change; what it retires is the reading that
   * an unknown lane always means "some operand was null" - here no lane is ever unknown.
   * {@code IS NULL} of a predicate is {@link IsNull} over it, its own node. The child is
   * a {@link ColumnRef} or a {@link Cond}, never another computed node: a column's validity word
   * is live at every lane group unconditionally, while a computed node's word materializes only
   * during its value walk, which runs after condition emission. Over a condition the node is the
   * condition being known, true or false: {@code kT = kT(child) | kF(child)} and
   * {@code kF = ~kT}, what SQL's {@code (a < b) IS NOT NULL} asks (VARKA-334). A dense body has no
   * unknown lane, so there it is true, as over a column.
   */
  record IsNotNull(VarkaVectorIR child, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IsNotNull {
      hash = hashOf(child);
    }

    public IsNotNull(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    /**
     * Whether the test is over a condition's known-ness rather than over an input's validity word.
     * A {@link BoolColumn} is a condition, but its validity word is the column's, so a test over
     * it is the column form, with none of the special cases a test over a larger predicate has.
     */
    public boolean overCondition() {
      return child instanceof Cond && !(child instanceof BoolColumn);
    }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + (overCondition() ? "/cond/" : "/") + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.VALUE_OR_COND);
    }
  }

  /**
   * The unknownness predicate: true exactly where {@code child} is unknown, and total like
   * {@link IsNotNull}, of which it is the condition form's complement. Over a condition
   * {@code kT = ~(kT(child) | kF(child))} and {@code kF = kT(child) | kF(child)}, so SQL's
   * {@code (a < b) IS NULL} is this node over the comparison (VARKA-334); over a column or a
   * decimal leaf it is the input's validity word, negated. A dense body has no unknown lane, so
   * there it is false.
   *
   * <p>It is one node rather than {@link Not} over {@link IsNotNull} because the two masks are
   * one computation, and because a derived null test then costs one level of an operation path
   * instead of two: a null test over a deep condition fits a chain cap that the same test
   * written as a pair cannot.
   */
  record IsNull(VarkaVectorIR child, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IsNull {
      hash = hashOf(child);
    }

    public IsNull(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    /**
     * Whether the test is over a condition's unknown-ness rather than over an input's validity
     * word, answered as {@link IsNotNull#overCondition} answers it: a {@link BoolColumn} is a
     * condition, but its validity word is the column's.
     */
    public boolean overCondition() {
      return child instanceof Cond && !(child instanceof BoolColumn);
    }

    @Override
    public VarkaNodeProps props() {
      // The connectives emit only mask calls, which no weight counts; 1 is a floor, so that
      // a connective is never free to join a group.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 1,
          getClass().getSimpleName() + (overCondition() ? "/cond/" : "/") + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.VALUE_OR_COND);
    }
  }

  /**
   * Whether {@code child} lies in one of a set of ranges: true where some range
   * {@code [bounds[2i], bounds[2i + 1]]} contains it, false where none does, unknown where
   * {@code child} is null. It is what a disjunction of ranges over one int value compiles to -
   * {@code c between a and b or c between d and e or ...}, the partition-key filter a BI tool
   * writes for a set of date ranges - instead of a tree of comparisons whose code grows with
   * every range. The emitter evaluates it with a loop over the bounds, which the class holds in a
   * static table, so its code is the same size whatever the number of ranges.
   *
   * <p>The bounds are part of the node, for {@link GuardedRange}'s reason: two plans with the same
   * tree and different ranges must not share a kernel. The compiler sorts and merges them, so the
   * node holds disjoint, non-adjacent ranges in ascending order, which the constructor checks;
   * that makes the set's rendering, and so the shape, the same however the query ordered its
   * ranges. The int lane only: the ranges are over an int value and the table is an
   * {@code int[]}.
   */
  record InRanges(VarkaVectorIR child, List<Integer> bounds, int hash) implements Cond {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public InRanges {
      requireNarrowOrInt("inRanges", child);
      bounds = List.copyOf(bounds);
      if (bounds.isEmpty() || bounds.size() % 2 != 0) {
        throw VarkaErrors.illegalArgument(
            "a range set needs pairs of bounds, got " + bounds.size());
      }
      Lane of = Lane.of(child.laneType());
      for (int i = 0; i < bounds.size(); i += 2) {
        // The emitter narrows each bound into the child's lane, so a bound the lane cannot hold
        // would be compared against its truncated value. Refused here, where the tree is, as the
        // analysis refuses a guarded range's bounds at a narrow or the int lane.
        if (bounds.get(i) < of.mostNegative() || bounds.get(i + 1) > of.mostPositive()) {
          String name = switch (child.laneType()) {
            case BYTE -> "byte";
            case SHORT -> "short";
            case INT -> "int";
            case LONG -> "long";
            case FLOAT -> "float";
            case DOUBLE -> "double";
          };
          throw VarkaErrors.illegalArgument("a range set at the " + name + " lane needs " + name
              + " bounds: [" + bounds.get(i) + ", " + bounds.get(i + 1) + "]");
        }
        if (bounds.get(i) > bounds.get(i + 1)) {
          throw VarkaErrors.illegalArgument("an empty range in a range set: [" + bounds.get(i)
              + ", " + bounds.get(i + 1) + "]");
        }
        if (i > 0 && (long) bounds.get(i - 1) + 1 >= bounds.get(i)) {
          throw VarkaErrors.illegalArgument("a range set's ranges must be sorted, disjoint and"
              + " not adjacent: [.., " + bounds.get(i - 1) + "] then [" + bounds.get(i) + ", ..]");
        }
      }
      hash = hashOf(child, bounds);
    }

    public InRanges(VarkaVectorIR child, List<Integer> bounds) { this(child, bounds, 0); }
    @Override public int hashCode() { return hash; }

    /** How many ranges the set has. */
    public int ranges() {
      return bounds.size() / 2;
    }

    /** The ranges as {@code lo-hi,lo-hi,...}, for the canonical form. */
    String renderBounds() {
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < bounds.size(); i += 2) {
        if (i > 0) {
          out.append(',');
        }
        out.append(bounds.get(i)).append('-').append(bounds.get(i + 1));
      }
      return out.toString();
    }

    @Override
    public VarkaNodeProps props() {
      // Emitted as one loop whatever the number of ranges: a start mask and a body of
      // scalar compares, three lane calls past the column's load.
      return new VarkaNodeProps(NEVER, false, NO_WORD, 3, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }
}
