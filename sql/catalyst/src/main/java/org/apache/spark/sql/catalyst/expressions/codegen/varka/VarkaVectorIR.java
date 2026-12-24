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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.PICK;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.ALL_TRUE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.NO_WORD;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.OWN;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.SKIPS_NULL;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;

import java.lang.reflect.RecordComponent;
import java.math.BigInteger;
import java.util.EnumSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToIntFunction;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.types.Decimal;

/**
 * The vector IR a fused Varka loop is emitted from. A node is a value over
 * int32 lanes; {@link VarkaLoopEmitter} walks a tree of them post-order, leaving intermediates on
 * the JVM operand stack so they live in vector registers, never in memory.
 *
 * <p>Literal values never appear in the IR. A folded literal occupies a {@link LiteralSlot} - an
 * index into the {@code scalarArgs} array of {@link VarkaFusedKernel#run} - so one emitted class
 * serves every literal a query might use, and a chain's identity is its shape, not its
 * constants. That identity is what a future cross-task cache will key on (milestone 3).
 *
 * <p>Every node reports a {@link LaneType}: the two leaves carry one, every other node derives
 * it from its children, and the constructors refuse a tree whose lanes do not fit - a calendar
 * node over a 64-bit child, or a binary node whose operands disagree. {@link VarkaLoopEmitter}
 * emits both lanes, the calendar lowerings excepted: those decompose a 32-bit epoch day and
 * have no meaning at another width, which is why their constructors refuse a wider child here
 * rather than the emitter refusing the tree later.
 *
 * <p>The IR is a DAG in effect if not in shape: the records carry structural
 * {@code equals}/{@code hashCode}, and the emitter memoizes on them, so a subtree appearing in
 * several outputs is computed once per lane group no matter how the caller built the trees.
 *
 * <p>So every node with a child carries its structural hash as its last component, {@code hash},
 * computed once in its constructor from its other components ({@code hashOf}) and returned by
 * its {@code hashCode}: a node reached by several paths - an interval's {@code abs} reads its
 * operand three times, a {@code signum} four - would otherwise be hashed once per path, which is
 * exponential in the depth of a chain of them, paid by every hash set the planning walks keep,
 * before the fused budget can decline the chain (VARKA-559). The
 * constructor without {@code hash} is the one to call; the canonical one ignores the value it is
 * given and computes its own, so no node can carry a hash its structure does not have. The
 * generated {@code equals} compares the last component first, so two nodes of different hashes
 * differ in one comparison, and a shared node equals itself by identity.
 *
 * <p>The IR splits into values and <i>conditions</i>: a {@link Cond} node is
 * mask-valued - per lane a known-true and a known-false bit, SQL's three-valued logic.
 * {@link IfElse#cond} is typed {@code Cond}, so a value cannot appear where a condition
 * belongs; the reverse direction (a condition in a value position) is rejected by the
 * emitter's analysis, since {@code Cond} must extend {@code VarkaVectorIR} for the shared
 * memo machinery to see condition nodes at all. A condition <i>as an output root</i> is legal
 * and means a selection bitmap - see {@link Cond} for the null rule there.
 */
public sealed interface VarkaVectorIR
    permits VarkaVectorIR.ColumnRef, VarkaVectorIR.DecimalColumn, VarkaVectorIR.DecimalWord,
            VarkaVectorIR.DecimalPair, VarkaVectorIR.LiteralSlot, VarkaVectorIR.WordConst,
            VarkaVectorIR.NullValue,
            VarkaVectorIR.AddDays, VarkaVectorIR.SubDays, VarkaVectorIR.DateDiff,
            VarkaVectorIR.IfElse, VarkaVectorIR.CondValue, VarkaVectorIR.BoolOutput,
            VarkaVectorIR.Greatest, VarkaVectorIR.Least, VarkaVectorIR.DayOfWeek,
            VarkaVectorIR.WeekDay, VarkaVectorIR.DayOfWeekIso,
            VarkaVectorIR.NextDay, VarkaVectorIR.ThursdayOf, VarkaVectorIR.Chrono,
            VarkaVectorIR.AddMonths, VarkaVectorIR.MakeDate,
            VarkaVectorIR.IntArith, VarkaVectorIR.IntNeg, VarkaVectorIR.WideMul,
            VarkaVectorIR.ScaleDown, VarkaVectorIR.PairMul,
            VarkaVectorIR.ConstDivide,
            VarkaVectorIR.BoundedDivide, VarkaVectorIR.BitOp, VarkaVectorIR.BitCount,
            VarkaVectorIR.MathUnary, VarkaVectorIR.Fma, VarkaVectorIR.FloatRemainder,
            VarkaVectorIR.TableLookup,
            VarkaVectorIR.MathBinary, VarkaVectorIR.MathFinish, VarkaVectorIR.RoundToIntegral,
            VarkaVectorIR.RoundToScale, VarkaVectorIR.Cond,
            VarkaVectorIR.CanonicalFloat, VarkaVectorIR.CanonicalBits, VarkaVectorIR.HashStep,
            VarkaVectorIR.GuardedDay, VarkaVectorIR.GuardedRange, VarkaVectorIR.WidenLane,
            VarkaVectorIR.ConvertLane, VarkaVectorIR.ReinterpretLane,
            VarkaVectorIR.NarrowLane, VarkaVectorIR.WidenDecimal,
            VarkaVectorIR.InterleaveDecimal {

  /**
   * The physical lane a node's value occupies, a kind and a width: {@code BYTE} is an 8-bit
   * integral lane, {@code SHORT} a 16-bit one, {@code INT} a 32-bit one and {@code LONG} a 64-bit
   * one; {@code FLOAT} and {@code DOUBLE} are the 32-bit and 64-bit floating lanes. It is a
   * property of the representation and not of the Spark type - {@code DATE} is epoch days,
   * {@code INT} is an int and a year-month interval is a month count, and all three are the same
   * 32-bit lane - which is why the lane rides the IR rather than being inferred from the type
   * above it.
   *
   * <p>The integral lanes are declared in their width order, {@code BYTE < SHORT < INT < LONG},
   * which the conversion nodes read through {@link #isWiderThan(LaneType)} and the emitter's lane
   * rules through {@link #isNarrow()}. The floating lanes are outside that order: a floating value
   * is not a wider integer, so no lane is wider than a floating one or narrower than it, and a
   * conversion between the kinds is a cast of its own (VARKA-341, 343).
   */
  enum LaneType {
    BYTE(Kind.INTEGRAL, 8), SHORT(Kind.INTEGRAL, 16), INT(Kind.INTEGRAL, 32),
    LONG(Kind.INTEGRAL, 64), FLOAT(Kind.FLOATING, 32), DOUBLE(Kind.FLOATING, 64);

    /** Whether a lane holds integers or floating values. */
    public enum Kind { INTEGRAL, FLOATING }

    private final Kind kind;
    private final int bits;

    LaneType(Kind kind, int bits) {
      this.kind = kind;
      this.bits = bits;
    }

    /** The kind of value the lane holds. */
    public Kind kind() {
      return kind;
    }

    /** The lane's width in bits: a value of it is this wide in a vector and in its column. */
    public int bits() {
      return bits;
    }

    /** Whether this lane holds floating values, {@code FLOAT} or {@code DOUBLE}. */
    public boolean isFloating() {
      return kind == Kind.FLOATING;
    }

    /** Whether this lane is one of the two narrow ones, {@code BYTE} or {@code SHORT}. */
    public boolean isNarrow() {
      return this == BYTE || this == SHORT;
    }

    /**
     * Whether this lane's values are wider than {@code other}'s: both integral, and this one later
     * in the declaration order, narrowest first - the order the conversion nodes' rules are
     * written in. Never across the kinds, so a widening to or from a floating lane does not
     * exist.
     */
    public boolean isWiderThan(LaneType other) {
      return kind == Kind.INTEGRAL && other.kind == Kind.INTEGRAL && compareTo(other) > 0;
    }
  }

  /**
   * The facts the compiler's passes ask of this node - whether it is ring arithmetic under a
   * narrow reduction, how its validity word is made, its grouping weight, its cost feature, its
   * restricted operand positions and what it reads of narrow children at the long lane -
   * answered by the node from its own fields and its operands' structure. Every record
   * implements it and the interface gives no default, so a new node does not compile until it
   * has decided each one. See {@link VarkaNodeProps}.
   */
  VarkaNodeProps props();

  /**
   * The lane this node's value occupies, carried by the leaves and derived everywhere else. A
   * value node answers its operands' lane, a condition answers the lane it compares in, and
   * every calendar node answers {@code INT}, because it consumes epoch days and those are
   * 32 bits by definition. The switch is exhaustive over the sealed interface, so a new node
   * type refuses to compile until it says which lane it is on.
   */
  default LaneType laneType() {
    return switch (this) {
      case ColumnRef n -> n.lane();
      case DecimalColumn n -> n.lane();
      case DecimalWord n -> LaneType.LONG;
      case DecimalPair n -> LaneType.LONG;
      case LiteralSlot n -> n.lane();
      case WordConst n -> n.lane();
      case IntArith n -> n.left().laneType();
      case WideMul n -> LaneType.LONG;
      case ScaleDown n -> LaneType.LONG;
      case PairMul n -> LaneType.LONG;
      case IntNeg n -> n.child().laneType();
      case ConstDivide n -> n.child().laneType();
      case BoundedDivide n -> LaneType.INT;
      case BitOp n -> n.left().laneType();
      case BitCount n -> n.child().laneType();
      case MathUnary n -> n.child().laneType();
      case Fma n -> n.a().laneType();
      case TableLookup n -> LaneType.DOUBLE;
      case FloatRemainder n -> n.dividend().laneType();
      case MathBinary n -> LaneType.DOUBLE;
      case MathFinish n -> LaneType.DOUBLE;
      case RoundToIntegral n -> n.result();
      case RoundToScale n -> n.out() == ScaleOut.UNSCALED ? LaneType.LONG : LaneType.DOUBLE;
      case CanonicalFloat n -> n.child().laneType();
      case CanonicalBits n -> n.lane();
      case HashStep n -> n.mix().lane();
      case Greatest n -> n.left().laneType();
      case Least n -> n.left().laneType();
      case IfElse n -> n.thenNode().laneType();
      case CondValue n -> n.lane();
      case BoolOutput n -> n.cond().laneType();
      case Compare n -> n.left().laneType();
      case NullSafeEqual n -> n.left().laneType();
      case BoolColumn n -> n.lane();
      case CondConst n -> n.lane();
      case NullValue n -> n.lane();
      case BoolCompare n -> n.left().laneType();
      case CondIf n -> n.cond().laneType();
      case BoolNullSafeEq n -> n.left().laneType();
      case And n -> n.left().laneType();
      case Or n -> n.left().laneType();
      case Not n -> n.child().laneType();
      case CrossLane n -> n.lane();
      case IsNotNull n -> n.child().laneType();
      case IsNull n -> n.child().laneType();
      case InRanges n -> n.child().laneType();
      case AddDays n -> LaneType.INT;
      case SubDays n -> LaneType.INT;
      case DateDiff n -> LaneType.INT;
      case GuardedDay n -> LaneType.INT;
      case GuardedRange n -> n.child().laneType();
      case WidenLane n -> n.target();
      case ConvertLane n -> n.target();
      case ReinterpretLane n -> n.target();
      case NarrowLane n -> n.target();
      case WidenDecimal n -> n.child().laneType();
      case InterleaveDecimal n -> LaneType.LONG;
      case DayOfWeek n -> LaneType.INT;
      case WeekDay n -> LaneType.INT;
      case DayOfWeekIso n -> LaneType.INT;
      case NextDay n -> LaneType.INT;
      case ThursdayOf n -> LaneType.INT;
      case AddMonths n -> LaneType.INT;
      case MakeDate n -> LaneType.INT;
      // The nine calendar extractions are named one by one rather than caught by a `Chrono`
      // arm: an umbrella would let a member added later inherit the int lane silently, which is
      // the opposite of what an exhaustive switch is here for. `canonical` and
      // `canonicalShallow` enumerate them for the same reason.
      case Year n -> LaneType.INT;
      case Month n -> LaneType.INT;
      case DayOfMonth n -> LaneType.INT;
      case Quarter n -> LaneType.INT;
      case DayOfYear n -> LaneType.INT;
      case LastDay n -> LaneType.INT;
      case TruncDate n -> LaneType.INT;
      case TruncDateDynamic n -> LaneType.INT;
      case WeekOfYear n -> LaneType.INT;
    };
  }

  /**
   * The input ordinal a leaf reads, or -1 for a node that is not an input leaf: a
   * {@link ColumnRef}, a {@link DecimalColumn}, a {@link DecimalWord} or a {@link BoolColumn},
   * whose {@link VarkaNodeProps#validity()} is a {@link Validity.Input}. Every place that asks
   * "which column does this node read" goes through here, so a new kind of input leaf states it
   * in one place, its own record.
   */
  static int inputOrdinal(VarkaVectorIR node) {
    return switch (node.props().validity()) {
      case Validity.Input in -> in.ordinal();
      case Validity.AllTrue _, Validity.Strict _, Validity.SkipsNull _, Validity.Own _,
          Validity.NoWord _, Validity.Operand _ -> -1;
    };
  }

  /**
   * Whether an output root writes bitmaps rather than a lane value a row: a {@link Cond} root,
   * a filter's selection bitmap, and a {@link BoolOutput} root, a {@code BitVector}'s two. Such a
   * root has no stored width, maps no lane-width data segment, stores nothing under the
   * epilogue's bounds mask, has no pure validity word for the bitmap pass to serve, and is never
   * answered by the all-null shortcut. Every place that asks one of those questions of a root
   * asks it here, so a third bitmap root is added in one place.
   */
  static boolean writesBitmaps(VarkaVectorIR root) {
    return root instanceof Cond || root instanceof BoolOutput;
  }

  /**
   * The lanes {@code root}'s tree holds, which is what a kernel plan's lane for it decides on
   * ({@code VarkaKernelPlan.emissionLane}).
   */
  static Set<LaneType> lanesIn(VarkaVectorIR root) {
    Set<LaneType> lanes = EnumSet.noneOf(LaneType.class);
    lanesIn(root, lanes, new HashSet<>());
    return lanes;
  }

  /** Adds every lane {@code node}'s tree holds to {@code lanes}, memoised on {@code seen}. */
  private static void lanesIn(VarkaVectorIR node, Set<LaneType> lanes, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return;
    }
    lanes.add(node.laneType());
    for (VarkaVectorIR child : childrenOf(node)) {
      lanesIn(child, lanes, seen);
    }
  }

  /** Whether {@code root}'s tree holds a {@link ReinterpretLane}, built by the math ports only. */
  static boolean holdsReinterpret(VarkaVectorIR root) {
    return holdsReinterpret(root, new HashSet<>());
  }

  /**
   * Whether {@code root}'s tree holds a binary {@link MathFinish}, {@code pow}'s port's or
   * {@code atan2}'s dispatched form's.
   */
  static boolean holdsFinish(VarkaVectorIR root) {
    return holdsFinish(root, new HashSet<>());
  }

  private static boolean holdsFinish(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return false;
    }
    if (node instanceof MathFinish finish && finish.fn().binary()) {
      return true;
    }
    for (VarkaVectorIR child : childrenOf(node)) {
      if (holdsFinish(child, seen)) {
        return true;
      }
    }
    return false;
  }

  private static boolean holdsReinterpret(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return false;
    }
    if (node instanceof ReinterpretLane) {
      return true;
    }
    for (VarkaVectorIR child : childrenOf(node)) {
      if (holdsReinterpret(child, seen)) {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code node} below every widening that wraps it: the value a chain of {@link WidenLane}
   * reads, which is {@code node} itself when it is no widening. A widening keeps its child's
   * validity word, so a null test over the chain tests the value at its bottom; the compiler's
   * long lift and the emitter's analysis both read a null test's column through this.
   */
  static VarkaVectorIR unwidened(VarkaVectorIR node) {
    VarkaVectorIR value = node;
    while (value instanceof WidenLane w) {
      value = w.child();
    }
    return value;
  }

  /**
   * The narrow lanes {@code root}'s tree reads as values: a narrow column leaf, which a widening
   * load spans parts of. A narrow column read only for its validity word - the {@code y1 IS NOT
   * NULL} of a predicate - reads the bitmap and loads no species, so it is not one, and neither
   * is a narrow literal, which is broadcast rather than loaded. The emitter's part-form load and
   * the analysis's iteration shape both rest on this answer.
   */
  static Set<LaneType> narrowValuesIn(VarkaVectorIR root) {
    Set<LaneType> lanes = EnumSet.noneOf(LaneType.class);
    narrowValuesIn(root, lanes, new HashSet<>());
    return lanes;
  }

  private static void narrowValuesIn(VarkaVectorIR node, Set<LaneType> lanes,
      Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return;
    }
    // A switch with no default (sql/varka/AGENTS.md): a node that reads a narrow column's values
    // itself must be named here, or the loop's iteration would be sized without its load.
    switch (node) {
      // Over a condition the word is computed from the condition's operands, which may read
      // values; over a value it is the input validity words alone.
      case IsNotNull n -> {
        if (n.child() instanceof Cond c && !(c instanceof BoolColumn)) {
          narrowValuesIn(c, lanes, seen);
        }
      }
      case IsNull n -> {
        if (n.child() instanceof Cond c && !(c instanceof BoolColumn)) {
          narrowValuesIn(c, lanes, seen);
        }
      }
      case ColumnRef c -> {
        if (c.laneType().isNarrow()) {
          lanes.add(c.laneType());
        }
      }
      case LiteralSlot _, WordConst _, BoolColumn _, CondConst _, DecimalColumn _,
          DecimalWord _, DecimalPair _, NullValue _ -> { }
      case WidenLane _, NarrowLane _, ConvertLane _, WidenDecimal _, InterleaveDecimal _,
          AddDays _, SubDays _,
          ReinterpretLane _, AddMonths _,
          MakeDate _, IntArith _, IntNeg _, WideMul _, ScaleDown _, PairMul _, GuardedDay _,
          GuardedRange _, NextDay _, TruncDateDynamic _,
          DateDiff _, Greatest _, Least _, IfElse _, CondValue _, BoolOutput _, DayOfWeek _,
          WeekDay _, DayOfWeekIso _, ThursdayOf _, Year _, Month _, DayOfMonth _, Quarter _,
          DayOfYear _, LastDay _, TruncDate _, WeekOfYear _, ConstDivide _, BoundedDivide _,
          BitOp _, BitCount _, MathUnary _, Fma _, FloatRemainder _, TableLookup _, MathBinary _,
          MathFinish _, RoundToIntegral _, RoundToScale _, Compare _, NullSafeEqual _,
          BoolCompare _, CondIf _, BoolNullSafeEq _,
          And _, Or _, Not _, CrossLane _, InRanges _, CanonicalFloat _, CanonicalBits _,
          HashStep _ -> {
        for (VarkaVectorIR child : childrenOf(node)) {
          narrowValuesIn(child, lanes, seen);
        }
      }
    }
  }


  /**
   * Whether {@code root}'s lowering names a narrow species somewhere: a narrow column read as a
   * value (widened once at its load), or a conversion into a narrow lane (the truncation into
   * the narrow species). A narrow column read only for its validity word - the
   * {@code y1 IS NOT NULL} of a predicate - needs neither.
   *
   * <p>The walk is per node rather than {@link VarkaVectorIR#lanesIn}'s per tree because a
   * narrow <i>type</i> in the tree is not the same question: validity is a bit a row, whatever
   * the lane, and only a value crosses the species.
   */
  static boolean needsNarrowSpecies(VarkaVectorIR root) {
    return needsNarrowSpecies(root, new HashSet<>());
  }

  private static boolean needsNarrowSpecies(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return false;
    }
    // A switch with no default, as narrowValuesIn's: the two walks decide the refusal and the
    // loop's iteration, and must name the same nodes.
    return switch (node) {
      // Over a condition the word is computed from the condition's operands, which may read
      // values; over a value it is the input validity words alone.
      case IsNotNull n -> n.child() instanceof Cond c && !(c instanceof BoolColumn)
          && needsNarrowSpecies(c, seen);
      case IsNull n -> n.child() instanceof Cond c && !(c instanceof BoolColumn)
          && needsNarrowSpecies(c, seen);
      case ColumnRef c -> c.laneType().isNarrow();
      case LiteralSlot l -> l.laneType().isNarrow();
      case BoolColumn _, CondConst _, DecimalColumn _, DecimalWord _, DecimalPair _,
          NullValue _, WordConst _ -> false;
      case NarrowLane n -> n.target().isNarrow() || needsNarrowSpecies(n.child(), seen);
      case WidenLane _, ConvertLane _, WidenDecimal _, InterleaveDecimal _, AddDays _, SubDays _,
          AddMonths _,
          ReinterpretLane _, MakeDate _,
          IntArith _, IntNeg _, WideMul _, ScaleDown _, PairMul _,
          GuardedDay _, GuardedRange _, NextDay _, TruncDateDynamic _, DateDiff _, Greatest _,
          Least _, IfElse _, CondValue _, BoolOutput _, DayOfWeek _, WeekDay _, DayOfWeekIso _,
          ThursdayOf _, Year _,
          Month _, DayOfMonth _, Quarter _, DayOfYear _, LastDay _, TruncDate _, WeekOfYear _,
          ConstDivide _, BoundedDivide _, BitOp _, BitCount _, MathUnary _, Fma _, FloatRemainder _,
          TableLookup _, MathBinary _, MathFinish _, RoundToIntegral _, RoundToScale _,
          Compare _, NullSafeEqual _, BoolCompare _, CondIf _, BoolNullSafeEq _, And _, Or _, Not _,
          CrossLane _, InRanges _, CanonicalFloat _, CanonicalBits _, HashStep _ -> {
        boolean any = false;
        for (VarkaVectorIR child : childrenOf(node)) {
          any |= needsNarrowSpecies(child, seen);
        }
        yield any;
      }
    };
  }

  /**
   * A node's structural hash from its components but {@code hash}, in declaration order: the value
   * a record's generated {@code hashCode} gives them ({@code 31 * h + hashCode(component)} from
   * zero), with a child's hash its cached one, so computing it reads each child once.
   */
  static int hashOf(Object... components) {
    int h = 0;
    for (Object c : components) {
      h = 31 * h + Objects.hashCode(c);
    }
    return h;
  }

  /**
   * Refuses a child on any lane but the int one. The calendar lowerings decompose a 32-bit
   * epoch day: a wider value reaching them would be reinterpreted rather than converted, so it
   * has to be narrowed by a node above them instead.
   */
  private static void requireInt(String what, VarkaVectorIR... children) {
    for (VarkaVectorIR child : children) {
      if (child.laneType() != LaneType.INT) {
        // The child's type name, not `canonical(child)`: that rendering recurses without a memo
        // over what is a DAG in effect, so a shared subtree is re-rendered once per edge and a
        // deep tree would cost exponential time to build a message nobody needs it in.
        throw VarkaErrors.illegalArgument(what + " takes int lanes, not " + child.laneType()
            + ", from a " + child.getClass().getSimpleName());
      }
    }
  }

  /**
   * Refuses a child on the long lane, admitting the int lane and the two narrow ones: a node
   * that reads one value against a constant - the range set is the one - carries the value's own
   * lane, whichever of the three its type names, and compares it at that lane's width.
   */
  private static void requireNarrowOrInt(String what, VarkaVectorIR child) {
    if (child.laneType() == LaneType.LONG) {
      throw VarkaErrors.illegalArgument(what + " takes a narrow or int child, not "
          + child.laneType() + ", from a " + child.getClass().getSimpleName());
    }
  }

  /**
   * Refuses operands that disagree on their lane. A node is emitted as vector instructions over
   * one species - a blend and a comparison need their mask and their values to agree as much as
   * an add needs its two operands to - so two lanes inside one node have no lowering. Mixing
   * them is a conversion, which is a node in its own right rather than a silent widening here.
   */
  private static void requireSameLane(String what, VarkaVectorIR first, VarkaVectorIR... rest) {
    LaneType lane = first.laneType();
    for (VarkaVectorIR other : rest) {
      if (other.laneType() != lane) {
        throw VarkaErrors.illegalArgument(
            what + " mixes lanes: " + lane + " and " + other.laneType());
      }
    }
  }

  /**
   * How a leaf's lane renders in {@link #canonical}. The int lane renders as nothing, so every
   * shape hash committed before the lane existed still holds - the same elision, and for the
   * same reason, as {@link VarkaEmitOptions#canonical()} rendering empty for the defaults.
   */
  private static String laneTag(LaneType lane) {
    return lane == LaneType.INT ? "" : ":" + lane.name().toLowerCase(Locale.ROOT);
  }

  /**
   * A {@link DecimalColumn}'s lane in its rendering, named on either lane: {@code :long}, or
   * {@code :int} for the int arm (VARKA-347 2.3), which {@link #laneTag} would elide.
   */
  private static String decimalLaneTag(LaneType lane) {
    return ":" + lane.name().toLowerCase(Locale.ROOT);
  }

  /** A {@link DecimalWord}'s rendering: {@code decw:<ordinal>:lo:p<precision>}, or {@code :hi:}. */
  private static String wordTag(DecimalWord n) {
    return "decw:" + n.ordinal() + (n.word() == Word.LOW ? ":lo" : ":hi") + ":p" + n.precision();
  }

  /** A {@link DecimalPair}'s rendering: {@code decp:<ordinal>:p<precision>}. */
  private static String pairTag(DecimalPair n) {
    return "decp:" + n.ordinal() + ":p" + n.precision();
  }

  /** A {@link WordConst}'s rendering: {@code wconst:<value>} and its lane's tag. */
  private static String constTag(WordConst n) {
    return "wconst:" + n.value() + laneTag(n.lane());
  }

  /** A {@link WideMul}'s head: {@code wmul:lo} or {@code wmul:hi}, then {@code :1} for one limb. */
  private static String mulTag(WideMul n) {
    return "wmul:" + (n.word() == Word.LOW ? "lo" : "hi") + (n.rightOneLimb() ? ":1" : "");
  }

  /**
   * A {@link ScaleDown}'s head, {@code sdown<words>:<k>:<round>:<word>:r<rung>}, the rung the
   * index of its bound in {@code VarkaDecimalScale.BOUNDS}: the bound's width class, which picks
   * the constant and so the code.
   */
  private static String scaleDownTag(ScaleDown n) {
    return "sdown" + n.magnitude().size() + ":" + n.k() + ":" + n.round() + ":" + n.word() + ":r"
        + VarkaDecimalScale.BOUNDS.indexOf(n.bound());
  }

  /** A {@link ScaleDown}'s magnitude words, each rendered by {@code render} after a space. */
  private static String words(ScaleDown n, Function<VarkaVectorIR, String> render) {
    var out = new StringBuilder();
    for (VarkaVectorIR w : n.magnitude()) {
      out.append(' ').append(render.apply(w));
    }
    return out.toString();
  }

  /**
   * A {@link PairMul}'s head: {@code pmul<words>:<word>}, then {@code :l} for a long right and
   * {@code :u} for the unsigned reading, in that order.
   */
  private static String pairMulTag(PairMul n) {
    return "pmul" + n.words() + ":" + n.word() + (n.rightLong() ? ":l" : "")
        + (n.sign() == PairMul.Sign.UNSIGNED ? ":u" : "");
  }

  /**
   * A range guard's mode in its rendering: none for {@code FAIL}, the form the three-argument
   * constructor builds, the way {@link #laneTag} elides the int lane, so a failing guard's
   * shape hash and class name do not depend on the mode.
   */
  private static String guardTag(GuardedRange n) {
    return n.mode() == Overflow.FAIL ? "" : ":" + n.mode().name();
  }

  /**
   * The comparison a {@link Compare} node performs. The first five are the lane's own ordering,
   * signed for an integral lane and IEEE's (with Spark's NaN rules) for a floating one; the four
   * unsigned members order an integral lane's bits as an unsigned number, the
   * {@code VectorOperators} of the same names and {@code Long.compareUnsigned}. No SQL
   * expression maps to an unsigned member: they are the words' compares of a 128-bit decimal
   * (a pair's low words, VARKA-359) and an add's carry (VARKA-360).
   *
   * <p>The three IEEE members exist at a floating lane only: the bare IEEE compare, NaN
   * unordered, so that each is false wherever an operand is NaN, and {@code -0.0} equal to
   * {@code 0.0}, the {@code VectorOperators} {@code EQ}, {@code LT} and {@code LE} and Java's
   * {@code ==}, {@code <} and {@code <=}. They are the literal-specialised compares
   * (VARKA-341): against a constant {@code c} that is not NaN, Spark's {@code x = c},
   * {@code x < c} and {@code x <= c} are exactly these, and {@code x > c} and {@code x >= c}
   * the negations of {@code x <= c} and {@code x < c}, so the compiler builds them where it sees
   * the constant, and the NaN tests of Spark's general order fall away.
   */
  enum CompareOp {
    LT, LE, GT, GE, EQ, ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE;

    private static final List<CompareOp> SIGNED = List.of(LT, LE, GT, GE, EQ);
    private static final List<CompareOp> INTEGRAL =
        List.of(LT, LE, GT, GE, EQ, ULT, ULE, UGT, UGE);

    /** Whether the comparison reads the lanes' bits as unsigned numbers. */
    public boolean isUnsigned() {
      return switch (this) {
        case LT, LE, GT, GE, EQ, IEEE_EQ, IEEE_LT, IEEE_LE -> false;
        case ULT, ULE, UGT, UGE -> true;
      };
    }

    /** Whether the comparison is the bare IEEE one, which a floating lane alone has. */
    public boolean isIeee() {
      return switch (this) {
        case LT, LE, GT, GE, EQ, ULT, ULE, UGT, UGE -> false;
        case IEEE_EQ, IEEE_LT, IEEE_LE -> true;
      };
    }

    /** The five members every lane has, in declaration order, which a boolean compare takes. */
    public static List<CompareOp> signed() {
      return SIGNED;
    }

    /** The nine members an integral lane has, signed then unsigned, in declaration order. */
    public static List<CompareOp> integral() {
      return INTEGRAL;
    }
  }

  /**
   * The period {@link TruncDate} rounds a date down to. {@code WEEK} is deliberately
   * absent: Spark defines it as {@code next_day(d - 7, 'MONDAY')}, and the compiler rewrites it
   * onto {@link NextDay} over {@link SubDays} rather than giving it a lowering of its own.
   */
  enum TruncLevel { YEAR, MONTH, QUARTER }

  /**
   * The lane-wise operation an {@link IntArith} performs. {@code DIV} is the IEEE division and
   * exists at a floating lane only: the lane has no integer divide, and an integral division is a
   * {@link ConstDivide} by a constant.
   */
  enum IntOp { ADD, SUB, MUL, DIV }

  /**
   * The lane-wise math function a {@link MathUnary} calls. {@code SQRT} is IEEE's square root,
   * correctly rounded as {@code Math.sqrt} is, so the lanewise operator answers its bits.
   *
   * <p>Every other member is computed by a per-lane call (the {@code LANE_CALL} form of
   * {@code VARKA-345.md} 2.2): each lane is read out of the vector, passed to the scalar method
   * named by {@link #owner} and {@link #method}, and written back, so its bits are that method's
   * on every input. The owner is the class Spark's generated code reaches: {@code java.lang.Math}
   * for {@code sin}, {@code cos} and {@code tan}, whose answer is the host's intrinsic and differs
   * from {@code StrictMath}'s on x86, and for {@code asin}, {@code acos} and {@code atan}, which
   * {@code Math} delegates to {@code StrictMath} on JDK 25 and so is fdlibm's there
   * ({@code VARKA-356.md} 12.7); the call names Spark's class, so it stays exact on a JDK where
   * that changes. The exponential, logarithmic and root members are the ones
   * Spark's generated code names: {@code StrictMath}'s {@code exp}, {@code expm1}, {@code log},
   * {@code log10} and {@code log1p}, and {@code Math.cbrt}, the host's answer, which on x86
   * differs from {@code StrictMath}'s. {@code sinh}, {@code cosh} and {@code tanh} are the methods
   * Spark's code names too, {@code java.lang.Math}'s, so a lane answers whatever {@code Math}
   * answers on the running JVM: on JDK 25 {@code sinh} and {@code cosh} are fdlibm's, to which
   * {@code Math} delegates, and {@code tanh} is the host's answer ({@code VARKA-357.md} 4.1); on
   * JDK 26 on x86 {@code sinh} is the host's answer too. Which methods differ from
   * {@code StrictMath}'s is not fixed here: {@code VarkaMathExactSuite} derives it at runtime.
   * {@code POW} takes two operands, a {@link MathBinary}'s: {@code StrictMath.pow}, the method
   * Spark's generated code names. {@code ATAN2} takes two operands too, and names
   * {@code java.lang.Math}, the class Spark's code names, which on JDK 25 is
   * fdlibm's. These take {@code DOUBLE} operands only, as Spark does.
   */
  enum MathFn {
    SQRT(null, null),
    SIN("java/lang/Math", "sin"),
    COS("java/lang/Math", "cos"),
    TAN("java/lang/Math", "tan"),
    ASIN("java/lang/Math", "asin"),
    ACOS("java/lang/Math", "acos"),
    ATAN("java/lang/Math", "atan"),
    EXP("java/lang/StrictMath", "exp"),
    EXPM1("java/lang/StrictMath", "expm1"),
    LOG("java/lang/StrictMath", "log"),
    LOG10("java/lang/StrictMath", "log10"),
    LOG1P("java/lang/StrictMath", "log1p"),
    CBRT("java/lang/Math", "cbrt"),
    SINH("java/lang/Math", "sinh"),
    COSH("java/lang/Math", "cosh"),
    TANH("java/lang/Math", "tanh"),
    POW("java/lang/StrictMath", "pow", true),
    ATAN2("java/lang/Math", "atan2", true);

    private final @Nullable String owner;
    private final @Nullable String method;
    private final boolean binary;

    MathFn(@Nullable String owner, @Nullable String method) {
      this(owner, method, false);
    }

    MathFn(@Nullable String owner, @Nullable String method, boolean binary) {
      this.owner = owner;
      this.method = method;
      this.binary = binary;
    }

    /** Whether this function takes two operands, a {@link MathBinary}'s, rather than one. */
    public boolean binary() {
      return binary;
    }

    /** Whether this function is computed by a per-lane call rather than a lanewise operator. */
    public boolean laneCall() {
      return owner != null;
    }

    /** The internal name of the class whose static method a per-lane call invokes. */
    public String owner() {
      if (owner == null) {
        throw VarkaErrors.illegalState(this + " is a lanewise operator, not a per-lane call");
      }
      return owner;
    }

    /**
     * The name of the static method a per-lane call invokes, {@code (D)D}, or {@code (DD)D} for a
     * {@link #binary} function.
     */
    public String method() {
      if (method == null) {
        throw VarkaErrors.illegalState(this + " is a lanewise operator, not a per-lane call");
      }
      return method;
    }
  }

  /**
   * How a {@link RoundToIntegral} picks the integer: {@code RINT} is the nearest, a tie going to
   * the even one, as {@code Math.rint} does, and the canonical NaN for a NaN, as Spark's
   * {@code MathUtils.rint} does; {@code FLOOR} and {@code CEIL} are the nearest integer at or
   * below and at or above the operand, Java's {@code Math.floor} and {@code Math.ceil}, whose
   * {@code (long)} of a NaN is 0 and whose conversion saturates the infinities.
   */
  enum RoundMode { RINT, FLOOR, CEIL }


  /**
   * How a {@link RoundToScale} rounds the shortest decimal to its scale: Spark's {@code round}
   * is {@code HALF_UP}, {@code bround} {@code HALF_EVEN} and {@code truncate} {@code DOWN}, each
   * {@code BigDecimal.setScale}'s mode of the same name.
   */
  enum ScaleMode { HALF_UP, HALF_EVEN, DOWN }

  /**
   * What a {@link RoundToScale} answers: {@code DOUBLE}, the rounded decimal as a double, which
   * is {@code BigDecimal.doubleValue}; or {@code UNSCALED}, the {@code HALF_UP} rounding's
   * integer with the operand's sign on the long lane, the unscaled value of
   * {@code CAST(d AS DECIMAL(p, s))} (VARKA-346 2.4). The {@code FLOAT} result, narrowed by
   * rounding to odd, joins them with the lowering that builds it (VARKA-346 2.6).
   */
  enum ScaleOut { DOUBLE, UNSCALED }

  /**
   * The lane-wise bitwise operation a {@link BitOp} performs: the three logical ones and Java's
   * three shifts, {@code <<}, {@code >>} and {@code >>>}.
   */
  enum BitOpKind { AND, OR, XOR, SHL, SHR, USHR }

  /**
   * The step a {@link HashStep} folds into its seed: one of Spark's per-value hash primitives,
   * {@code Murmur3_x86_32}'s on the int lane and {@code XXH64}'s on the long lane (VARKA-337 2.2).
   * {@code MURMUR3_INT} is {@code hashInt(word, seed)}. Murmur3's {@code hashLong} reads the low
   * and then the high int of its value before one finalisation, so it is two steps:
   * {@code MURMUR3_LOW}, the first {@code mixH1} with no finalisation, and {@code MURMUR3_HIGH},
   * the second with {@code fmix(h, 8)}; {@code hashLong(v, seed)} is
   * {@code MURMUR3_HIGH(MURMUR3_LOW(seed, low(v)), high(v))}. {@code XXH64_INT} is
   * {@code hashInt} of the low 32 bits of its long word, which it zero-extends as Spark's
   * {@code input & 0xFFFFFFFFL} does, and {@code XXH64_LONG} is {@code hashLong}.
   */
  enum HashMix {
    MURMUR3_INT(LaneType.INT), MURMUR3_LOW(LaneType.INT), MURMUR3_HIGH(LaneType.INT),
    XXH64_INT(LaneType.LONG), XXH64_LONG(LaneType.LONG);

    private final LaneType lane;

    HashMix(LaneType lane) {
      this.lane = lane;
    }

    /** The lane of the seed, the word and the result. */
    public LaneType lane() {
      return lane;
    }
  }

  /**
   * What an integer operation does when its result leaves the int32 range, which is
   * Spark's {@code EvalMode} under a different name: {@code WRAP} is {@code LEGACY}, where the
   * lane wraps exactly as the JVM's own {@code iadd} does and as Spark's non-ANSI arithmetic
   * does; {@code FAIL} is {@code ANSI}, where an overflowing live lane declines the batch so
   * the row engine can raise Spark's own error; {@code NULL} is {@code TRY}, where an
   * overflowing lane becomes a null output and the batch runs on.
   *
   * <p>The mode rides the node rather than the emit options because it is semantics, not a
   * lowering choice: two projections that differ only in it must not share a kernel, which is
   * what putting it in {@link #canonical} and so in the shape hash guarantees.
   */
  enum Overflow { WRAP, FAIL, NULL }

  /**
   * A mask-valued node: per lane group it evaluates to a known-true and a
   * known-false mask, and an unknown lane (a null input somewhere below) is neither - which is
   * what makes {@code CASE WHEN}'s null condition fall through to ELSE.
   *
   * <p>As an output root a condition is a <i>selection bitmap</i>,
   * and the rule at the root is written down once, here: <b>unknown is false</b>. A row is
   * selected exactly where the condition is known true - SQL's {@code WHERE} semantics, where
   * a NULL predicate drops the row - and the emitter gets it for free for every condition but the
   * <i>total</i> ones: the known-true mask is a subset of the operands' validity by construction,
   * except for a condition such as {@link NullSafeEqual} (true where both operands are null) or
   * {@link IsNotNull} and {@link IsNull} (never unknown) and a {@link Not} of any of them, which
   * is not confined to valid lanes. Whoever reads a condition's mask against a validity word (a
   * selection bitmap, a validity AND) must not assume the subset for those. Interior semantics
   * are unchanged:
   * {@code IfElse} still distinguishes unknown from known false (both take ELSE today, but
   * validity follows the branch), and the known-false mask keeps {@link Not} a zero-cost slot
   * swap. In the emitter's dense body every input is valid, so no lane is unknown and the
   * degenerate single-mask form gives the same answer.
   */
  sealed interface Cond extends VarkaVectorIR
      permits Compare, NullSafeEqual, And, Or, Not, CrossLane, IsNotNull, IsNull, InRanges,
          BoolColumn, CondConst, BoolCompare, CondIf, BoolNullSafeEq {}

  /**
   * The input column at {@code ordinal}, loaded once per lane group however often it is used,
   * into a lane of {@code lane}'s width.
   *
   * <p>The one-argument form is the int lane, which every column the compiler admits today is
   * on; it keeps the several hundred int-lane trees in the suites reading as they did.
   */
  record ColumnRef(int ordinal, LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ColumnRef {
      Objects.requireNonNull(lane, "lane");
    }

    public ColumnRef(int ordinal) {
      this(ordinal, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // A leaf: its load is paid once per column, not per node. A column stands in every
      // restricted position.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal), 0,
          getClass().getSimpleName() + '/' + lane, EnumSet.allOf(VarkaOperandPosition.class),
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@code DECIMAL(p, s)} column with {@code p <= 18}, read as its unscaled values on the long
   * lane (VARKA-347). Arrow holds every decimal in a sixteen-byte slot, the low word first and its
   * sign extension next, so the leaf loads two vectors of slots per lane group and keeps the low
   * words. The scale is not here: the values are unscaled, and the nodes above carry the scale.
   * With {@code p <= 9} it can also be read on the int lane, twice the rows a register for every
   * node above it: the int arm (VARKA-347 2.3), which loads the slots as long vectors, checks
   * them there and narrows the low words into one int vector. The check bounds every value
   * within 9 digits, so the narrowing is exact.
   *
   * <p>The leaf also checks every valid slot for one that does not hold a value of the type: a
   * high word that is not the low word's sign (the value is then at least 2^63 in magnitude), or
   * a low word with more than {@code precision} digits. What Spark answers on such a slot depends
   * on how it reads the batch: the Arrow cache's row reader takes the low word with no check,
   * and {@code ArrowColumnVector}'s decimal accessor raises. A batch with such a slot declines
   * with {@code STATUS_DECIMAL_SLOT}, and the fallback reads it as vanilla Spark reads that
   * source: the low word over the Arrow cache, through the accessor (raising) over any other
   * (VARKA-365, which records one known limit). A null slot is never read by Spark, so whatever
   * it holds never declines. The check is part of the leaf rather than a node above it because
   * without it the leaf would compute over a slot Spark may raise on, and it is unconditional, as
   * {@link GuardedRange}'s is.
   *
   * <p>It renders as {@code dec:} with the ordinal, the lane and the precision, so it shares no
   * kernel with a {@code BIGINT} {@link ColumnRef} of the same ordinal, and two precisions, whose
   * bounds are constants in the code, take two classes.
   */
  record DecimalColumn(int ordinal, LaneType lane, int precision) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    /**
     * The widest precision whose unscaled values fit a long, {@code 10^18 - 1 < 2^63}: Spark's own
     * {@code Decimal.MAX_LONG_DIGITS}, the precision up to which its readers and writers keep an
     * unscaled long.
     */
    public static final int MAX_LONG_PRECISION = Decimal.MAX_LONG_DIGITS();

    /**
     * The widest precision whose unscaled values fit an int, {@code 10^9 - 1 < 2^31}: the
     * precision up to which the int arm reads the column on the int lane (VARKA-347 2.3).
     */
    public static final int MAX_INT_PRECISION = 9;

    public DecimalColumn {
      Objects.requireNonNull(lane, "lane");
      if (lane != LaneType.LONG && lane != LaneType.INT) {
        throw VarkaErrors.illegalArgument("a decimal column is read on the long or the int lane, "
            + "not " + lane);
      }
      int widest = lane == LaneType.INT ? MAX_INT_PRECISION : MAX_LONG_PRECISION;
      if (precision < 1 || precision > widest) {
        throw VarkaErrors.illegalArgument("a decimal column on the " + lane.name()
            .toLowerCase(Locale.ROOT) + " lane has a precision from 1 to " + widest
            + ", not " + precision);
      }
    }

    /**
     * The largest unscaled value of the precision, {@code 10^precision - 1}, from Spark's own
     * table of powers; its negation is the smallest.
     */
    public long bound() {
      return Decimal.POW_10()[precision] - 1L;
    }

    @Override
    public VarkaNodeProps props() {
      // The load is paid as a leaf's, and the rest per node: the second of its two loads,
      // the two shuffles that take the low and the high words, the sign shift and its
      // compare, and the add and unsigned compare of the digit check. The OR that gathers
      // the compares is a mask call, not a lane call. An unscaled decimal is no day count,
      // month count, weekday or level. On the int lane (VARKA-347 2.3): the three loads past
      // the first, the four shuffles, the sign shift, its compare, the add and the unsigned
      // compare of each half, the two L2I and the OR that splices them.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal),
          lane == LaneType.INT ? 18 : 7, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Which of a 128-bit decimal's two words a {@link DecimalWord} reads. */
  enum Word { LOW, HIGH }

  /**
   * One word of a {@code DECIMAL(p, s)} column with {@code 19 <= p <= 38}, on the long lane
   * (VARKA-359): {@code LOW} the unscaled value's low 64 bits, which the pair's comparisons read
   * unsigned, {@code HIGH} its high 64 bits, signed, so {@code v = hi * 2^64 + lo}. Arrow's
   * sixteen-byte slot holds exactly these two words, the low first, so a lane group's two
   * vectors of slots de-interleave into a vector of low words and one of high words by the
   * same two rearranges {@link DecimalColumn}'s load takes.
   *
   * <p>The two words of one column share one load: whichever a body visits first loads both
   * vectors of slots, takes both rearranges, parks both words and checks the slots; the other
   * word, and every later visit, reads its parked local ({@code VarkaVectorWalk}'s pair load).
   * The check declines a batch with a valid slot outside {@code [-(10^p - 1), 10^p - 1]}, which
   * Spark's column reader raises on, as {@link DecimalColumn}'s does; a null slot never
   * declines. Every slot is a value of 128 bits, so there is no high-word check here.
   *
   * <p>It renders as {@code decw:} with the ordinal, the word and the precision, so it shares
   * no kernel with a {@link DecimalColumn} or a {@code BIGINT} column of the same ordinal, and
   * two precisions, whose bounds are constants in the code, take two classes.
   */
  record DecimalWord(int ordinal, Word word, int precision) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DecimalWord {
      Objects.requireNonNull(word, "word");
      DecimalPair.require(ordinal, precision);
    }

    /**
     * The pair this word projects: the one node that loads, checks and parks both words of the
     * column, and whose locals ({@code Slots.decimalTmp}) and load flag
     * ({@code Slots.pairLoaded}) both words key by. It is derived, not a child: the walks read a
     * word as a leaf, and only the passes that plan the load ask for its pair.
     */
    public DecimalPair pair() {
      return new DecimalPair(ordinal, precision);
    }

    /** The column's other word. */
    public DecimalWord sibling() {
      return new DecimalWord(ordinal, word == Word.LOW ? Word.HIGH : Word.LOW, precision);
    }

    /** The words of the largest unscaled value of the precision, {@code 10^p - 1}. */
    public DecimalWords bound() {
      return pair().bound();
    }

    @Override
    public VarkaNodeProps props() {
      // The two words share one load a body, which the first visit of either emits whole;
      // each word weighs the whole load (the pair's weight), so that a body holding one word is
      // never under-charged, and GroupOps takes it back from the second word of a column.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal),
          VarkaEmitBudget.DECIMAL_PAIR_LOAD_WEIGHT, getClass().getSimpleName() + '/' + word,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * The load of a {@code DECIMAL(p, s)} column with {@code 19 <= p <= 38} (VARKA-359): both
   * vectors of sixteen-byte slots of a lane group, the two rearranges that take the low and the
   * high words, their parking in the pair's own four locals, and the digit check of the slots.
   * The two {@link DecimalWord}s project it: whichever a body visits first runs the load and the
   * check ({@code VarkaVectorWalk.emitDecimalWord}), and every later visit of either reads its
   * parked local. So the pair is the one place that says which locals a column owns, whether a
   * body has loaded it, what the load weighs and which refusal it raises; the words key their
   * locals, their load flag and their refusal by it.
   *
   * <p>It is never an operand and no tree holds it. {@code m8/VARKA-359.md} 2.2 refuses a pair as
   * a value inside the tree, and this node is not one: the lowerings are written over the two
   * words as long-lane leaves and read the same whether those are leaves or projections, the
   * budget, the validity passes and liveness read a word as a leaf of height 0 and one node, and
   * {@link #refusal} is the only fact the analysis takes from the pair. A pair that reaches a
   * walk is refused by name, so a tree that holds one is a construction error.
   *
   * <p>It renders as {@code decp:<ordinal>:p<precision>}, which no kernel's class name carries,
   * since a word renders as {@code decw:}.
   */
  record DecimalPair(int ordinal, int precision) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DecimalPair {
      require(ordinal, precision);
    }

    /** The ordinal and precision rules of a pair and of each of its words, held once. */
    static void require(int ordinal, int precision) {
      if (ordinal < 0) {
        throw VarkaErrors.illegalArgument("a decimal column's ordinal is not negative: "
            + ordinal);
      }
      DecimalWords.requirePairPrecision(precision);
    }

    /** The words of the largest unscaled value of the precision, {@code 10^p - 1}. */
    public DecimalWords bound() {
      return DecimalWords.bound(precision);
    }

    /** The column's low word. */
    public DecimalWord low() {
      return new DecimalWord(ordinal, Word.LOW, precision);
    }

    /** The column's high word. */
    public DecimalWord high() {
      return new DecimalWord(ordinal, Word.HIGH, precision);
    }

    /**
     * What a slot outside the bound raises: the check the load makes, which the analysis
     * registers for each word the walk visits, since whichever a body visits first emits it.
     */
    Analysis.Refusal refusal() {
      return Analysis.Refusal.DECIMAL_SLOT;
    }

    @Override
    public VarkaNodeProps props() {
      // The pair's own weight: the shared load, which a word charges whole (see DecimalWord).
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal),
          VarkaEmitBudget.DECIMAL_PAIR_LOAD_WEIGHT, getClass().getSimpleName(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * The runtime scalar argument at {@code index}, broadcast into every lane once per call,
   * outside the loop, into a lane of {@code lane}'s width.
   *
   * <p><b>One index space per lane.</b> {@code index} addresses the table its own lane owns -
   * the {@code int[]} of the seven-argument {@link VarkaFusedKernel#run} at the int lane, and
   * the {@code long[]} of the eight-argument one at the long lane - and {@link VarkaShapeKey}
   * carries one literal count, because a class holds one species and so reads one table.
   *
   * <p>The one-argument form is the int lane, as {@link ColumnRef}'s is.
   */
  record LiteralSlot(int index, LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public LiteralSlot {
      Objects.requireNonNull(lane, "lane");
    }

    public LiteralSlot(int index) {
      this(index, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // A leaf: its broadcast is paid once per literal, not per node.
      return new VarkaNodeProps(NEVER, false, ALL_TRUE, 0, getClass().getSimpleName() + '/' + lane,
          VarkaOperandPosition.LITERAL_FILLS, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A constant the emitter writes into the code, not a slot of the literal table: a mask or a
   * shift count of a lowered network (`VARKA-506.md` 2.1), which must be a constant in C2's graph
   * for the matcher to see it. A {@link LiteralSlot} is a broadcast of a table load, so a
   * {@code MulVL} over a limb masked by one is the emulation and not {@code vpmuludq}
   * (`VARKA-361.md` 0.7). A lowering builds it; no compiler arm does, since a SQL literal is a
   * slot. Its value is in the shape, as an {@link InRanges} bound is, and it is valid on every
   * lane. Only the long lane takes one.
   */
  record WordConst(long value, LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WordConst {
      if (lane != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a word constant is on the long lane, not " + lane);
      }
    }

    public WordConst(long value) {
      this(value, LaneType.LONG);
    }

    @Override
    public VarkaNodeProps props() {
      // A constant in the code, valid on every lane, an immediate of its operator.
      return new VarkaNodeProps(NEVER, false, ALL_TRUE, 0,
          getClass().getSimpleName() + '/' + lane, FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * The null of a value lane: a value that is null on every row, its vector zero and its
   * validity word all clear. It is the branch a {@code CASE WHEN} without an {@code ELSE} lacks
   * and the {@code NULL} of {@code IF(c, x, NULL)}, which is what {@code nullif} and
   * {@code nullifzero} become after the optimizer (`VARKA-333.md` 3.2). It reads nothing and holds
   * no slot, so it is structure and in the shape, as {@link CondConst} is. A null from valid
   * inputs, which a dense body cannot hold: {@code Analysis} sets {@code nullsFromValidInputs}
   * for a kernel holding one, so every batch takes the masked body, where the blend of
   * {@link IfElse} answers null wherever it chooses this branch. Every value lane carries it
   * ({@code nullif} over a {@code TINYINT} or {@code SMALLINT}, a {@code DOUBLE} or a
   * {@code TIMESTAMP_NTZ}): the emission is lane-generic, a broadcast zero in the lane's own
   * species, and no consumer reads the zero of a lane whose validity word is clear.
   */
  record NullValue(LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public NullValue {
      Objects.requireNonNull(lane, "lane");
    }

    @Override
    public VarkaNodeProps props() {
      // Its broadcast zero; the all-clear word is a scalar store, written by the node
      // itself and so not a function of the input bitmaps.
      return new VarkaNodeProps(NEVER, false, OWN, 1, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code days}, checked at runtime to lie in the range the calendar lowering decomposes
   * exactly, and reported through {@code STATUS_DAY_RANGE} where it does not.
   *
   * <p><b>Why the compiler inserts a node instead of the emitter finding the place.</b> The
   * range analysis lives in {@code VarkaChronoCompiler.dayRange}, and it needs literal
   * values to run: a literal day shift moves the interval by its own amount. The emitter never
   * sees those - {@link LiteralSlot} carries an index and {@code emit} is handed
   * {@code numLiterals}, not the values - so it cannot decide where a check belongs. Nor can it
   * be told out of band, because {@code VarkaShapeKey} keys the emitted class on
   * {@code (outputs, numInputs, numLiterals, options)}: two plans with this same IR and
   * different literals share one kernel, so a placement carried beside the IR rather than
   * inside it would let one shape be served the other's guards. Inside the IR, the shape key
   * separates them for free.
   *
   * <p><b>What it means for the interval above it.</b> Everything above a {@code GuardedDay}
   * may assume {@code [NARROW_MIN_DAYS, NARROW_MAX_DAYS]}, which is what lets a second shift
   * compose where the analysis would otherwise have run out of range and declined the whole
   * expression. That is the node's entire purpose: a producer guard covers one producer, and a
   * second guarded shift above it has no budget left, because the first already promised the whole
   * range (see {@code VARKA-93.md} 2).
   *
   * <p>Its check is unconditional, not behind {@link VarkaEmitOptions#guardDayProducers}, for
   * the reason the column-count {@code AddMonths} is: the compiler admits the expression on the
   * strength of this check, so a flag that removed it would leave the compile-time bound
   * standing over a value nothing bounds - a wrong answer rather than a slower one.
   */
  record GuardedDay(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public GuardedDay {
      requireInt("guardedDay", days);
      hash = hashOf(days);
    }

    public GuardedDay(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.GUARD_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code child}, passed through unchanged, with the batch declined if any live lane is
   * outside {@code [lo, hi]}. {@link GuardedDay}'s sibling for a range the caller names and a
   * lane the caller chooses: the day guard's range is the calendar's and its lane is the int
   * one by construction, where this one exists for values the row engine would <i>throw</i> on
   * rather than compute - {@code TIME + INTERVAL} past midnight is the first - so that the
   * batch goes to the row engine, which raises the identical error on the identical row. The
   * second use is a date column the compiler admitted a calendar lowering or removed an overflow
   * check over on the strength of the column bound ({@code VarkaRangeAnalysis.CONTRACT}): the
   * compiler wraps each such column in this node over that bound
   * ({@code VarkaRangeAnalysis.guardColumns}), so a batch holding a day the lowering is not exact
   * over goes to the row engine, which computes it (VARKA-379). That use reads the column's stored
   * days, null rows included, and folds them into a min and a max in a loop
   * ({@code Analysis.guardsStoredValues}); every other use checks live lanes by compares.
   *
   * <p>The bounds are part of the node, for the reason {@link GuardedDay}'s placement is: two
   * plans with the same tree and different bounds must not share a kernel, and the shape key
   * separates them only if the bounds are inside the IR. They are {@code long} because the
   * node serves both lanes; at the int lane they must fit an int, which the emitter checks
   * when it pushes them.
   *
   * <p>Like the day guard, the check is unconditional: the compiler admits the expression on
   * the strength of it, so an option that removed it would produce a wrong answer, not a
   * slower one.
   *
   * <p>{@code mode} says what an out-of-range live lane does, in {@link Overflow}'s terms:
   * {@code FAIL} declines the batch, as above, and {@code NULL} - Spark's {@code TRY} - makes
   * the lane null and lets the batch run on, so the node owns a validity word, the child's with
   * the out-of-range lanes cleared, as a {@code NULL} {@link IntArith} does. A nulled lane
   * keeps the child's value, which no consumer reads, so the bounds hold on live lanes only.
   * There is no {@code WRAP} guard: a guard that let every value through would guard nothing.
   * The mode is part of the node's identity, rendered by {@link #canonical}, so a failing and
   * a nulling guard never share a kernel. The three-argument form is {@code FAIL}.
   *
   * <p>At a floating lane the bounds are the lane's own bits, a float's sign-extended, built by
   * {@link #floating} and read back by {@link #loValue} and {@link #hiValue}: an IEEE value, never
   * a NaN, compared by IEEE, so that a NaN lane is outside every bound and both zeros are inside
   * any bound that holds one ({@code VARKA-343.md} 2.4). The integral lanes' bytes and renderings
   * are the ones they were.
   */
  record GuardedRange(VarkaVectorIR child, long lo, long hi, Overflow mode, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public GuardedRange {
      if (child.laneType().isFloating()) {
        double low = valueOf(child.laneType(), lo);
        double high = valueOf(child.laneType(), hi);
        if (Double.isNaN(low) || Double.isNaN(high) || !(low <= high)) {
          throw VarkaErrors.illegalArgument("a floating range guard takes two ordered values, "
              + "not [" + low + ", " + high + "]");
        }
      } else if (lo > hi) {
        throw VarkaErrors.illegalArgument("an empty range guards nothing: [" + lo + ", " + hi
            + "]");
      }
      Objects.requireNonNull(mode, "mode");
      if (mode == Overflow.WRAP) {
        throw VarkaErrors.illegalArgument("a range guard fails or nulls; WRAP guards nothing: ["
            + lo + ", " + hi + "]");
      }
      hash = hashOf(child, lo, hi, mode);
    }

    public GuardedRange(VarkaVectorIR child, long lo, long hi, Overflow mode) {
      this(child, lo, hi, mode, 0);
    }
    @Override public int hashCode() { return hash; }

    /** {@code child} guarded by {@code [lo, hi]}, the batch declined where a lane is outside. */
    public GuardedRange(VarkaVectorIR child, long lo, long hi) {
      this(child, lo, hi, Overflow.FAIL);
    }

    @Override
    public VarkaNodeProps props() {
      // A FAIL guard forwards its child's word; a NULL one clears lanes from a copy of it,
      // a word that follows the values. The two modes lower differently, so NULL is a
      // cost feature of its own.
      return new VarkaNodeProps(NEVER, false, mode == Overflow.NULL ? OWN : STRICT,
          VarkaEmitBudget.GUARD_WEIGHT,
          getClass().getSimpleName() + (mode == Overflow.NULL ? "/NULL/" : "/") + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }


    /**
     * {@code child}, on a floating lane, guarded by the values {@code [lo, hi]}, each exactly a
     * value of the child's lane: a {@code FLOAT} bound that a float does not hold is refused
     * rather than rounded, since a rounded bound would move the guard.
     */
    public static GuardedRange floating(VarkaVectorIR child, double lo, double hi,
        Overflow mode) {
      LaneType lane = child.laneType();
      return new GuardedRange(child, bitsOf(lane, lo), bitsOf(lane, hi), mode);
    }

    /** The lower bound's value at a floating lane. */
    public double loValue() {
      return valueOf(child.laneType(), lo);
    }

    /** The upper bound's value at a floating lane. */
    public double hiValue() {
      return valueOf(child.laneType(), hi);
    }

    private static long bitsOf(LaneType lane, double v) {
      return switch (lane) {
        case FLOAT -> {
          if ((double) (float) v != v && !Double.isNaN(v)) {
            throw VarkaErrors.illegalArgument("a FLOAT range guard's bound " + v
                + " is not a float");
          }
          yield Float.floatToRawIntBits((float) v);
        }
        case DOUBLE -> Double.doubleToRawLongBits(v);
        case BYTE, SHORT, INT, LONG ->
            throw VarkaErrors.illegalArgument("value bounds at the integral " + lane + " lane");
      };
    }

    private static double valueOf(LaneType lane, long bits) {
      return switch (lane) {
        case FLOAT -> {
          if (bits != (int) bits) {
            throw VarkaErrors.illegalArgument("a FLOAT range guard's bound is not a float's "
                + "bits: " + bits);
          }
          yield Float.intBitsToFloat((int) bits);
        }
        case DOUBLE -> Double.longBitsToDouble(bits);
        case BYTE, SHORT, INT, LONG ->
            throw VarkaErrors.illegalArgument("value bounds at the integral " + lane + " lane");
      };
    }
  }

  /**
   * {@code (long) child}: an int-lane value sign-extended into a 64-bit lane, Spark's
   * {@code CAST(int AS BIGINT)} and the widening Catalyst's type coercion puts under every
   * operator that meets an int and a bigint ({@code i < l} arrives as
   * {@code CAST(i AS BIGINT) < l}). Exact for every int, so it has no overflow mode and no
   * guard, and its validity is its child's.
   *
   * <p>The emitter lowers it as one {@code I2L} conversion, part 0, from the int species of the
   * long species' width: a kernel holding it is driven at the long lane, so its int values fill
   * the low half of their species and the conversion takes exactly them (`VARKA-28.md` 9).
   *
   * <p>The child must be on a strictly narrower lane than {@code target}: a widening to the same
   * lane or to a narrower one is the identity or a narrowing and would only hide a missing
   * conversion somewhere below it. The target is carried rather than inferred so that the
   * narrow lanes' convert-then-compute lowerings - a {@code TINYINT} multiply widened to the int
   * lane, a {@code CAST(byte AS int)} - need no node of their own; with no target given it is
   * the long lane, the int-to-long cast this node was introduced for.
   */
  record WidenLane(VarkaVectorIR child, LaneType target, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WidenLane {
      Objects.requireNonNull(target, "target");
      if (!target.isWiderThan(child.laneType())) {
        throw VarkaErrors.illegalArgument("widenLane takes a child on a lane narrower than "
            + target + ", not " + child.laneType() + ", from a "
            + child.getClass().getSimpleName());
      }
      hash = hashOf(child, target);
    }

    public WidenLane(VarkaVectorIR child, LaneType target) { this(child, target, 0); }
    @Override public int hashCode() { return hash; }

    /** {@code child} widened to the long lane, the int-to-long cast. */
    public WidenLane(VarkaVectorIR child) {
      this(child, LaneType.LONG);
    }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the conversion. A narrow column widened to the int lane
      // (VARKA-329) is a day offset: its value is the column's, a sign extension its load
      // already does; the widening of anything computed is not.
      Set<VarkaOperandPosition> fills = target == LaneType.INT
          && child instanceof ColumnRef c && c.laneType().isNarrow()
          ? Set.of(VarkaOperandPosition.DAY_OFFSET) : FILLS_NOTHING;
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), fills,
          RESTRICTS_NOTHING, LongNarrowReader.VALUE);
    }
  }

  /**
   * {@code (int) child}: a value computed in 64-bit lanes, delivered as a 32-bit one - the low 32
   * bits, Spark's {@code CAST(bigint AS int)} under {@code LEGACY}. The {@code TIME} extracts
   * build it as an output root - {@code hour(t)} is a division of nanoseconds of day whose
   * quotient is an {@code IntegerType} (VARKA-102 group C, {@code VARKA-102.md} 8.3) - and the
   * cast builds it anywhere an int goes, under another node as well as at a root.
   *
   * <p>At an output root that nothing else reads, the value stays in the long lane and narrows
   * once, at its store, into a four-byte-per-row destination under a mask of the low half of the
   * int lanes. Anywhere else it is one {@code L2I} conversion, part 0, into the int species of the
   * long species' width, so the int value fills the low half of its lanes as every int value of a
   * kernel driven at the long lane does (`VARKA-28.md` 9).
   *
   * <p>The narrowing is a truncation of the low 32 bits, with no overflow check of its own: the
   * {@code TIME} extracts build it only over values they have proven to fit - a field of a time is
   * at most 86399 - and the ANSI cast, which must raise where the value does not fit, builds it
   * over a {@link GuardedRange} of the int range, which declines the batch so that the row engine
   * raises Spark's own error on the row. So does {@code bit_count} of a {@code BIGINT}, over a
   * {@link BitCount}, which is at most 64.
   *
   * <p>The child must be on a strictly wider lane than {@code target}: a narrowing to the same
   * lane or to a wider one is the identity or a widening and would only hide a missing
   * conversion somewhere below it. With no target given it is the int lane, the long-to-int cast
   * this node was introduced for; a narrow target is the wrap of a computed int value at a
   * {@code TINYINT} or {@code SMALLINT} store.
   */
  record NarrowLane(VarkaVectorIR child, LaneType target, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public NarrowLane {
      Objects.requireNonNull(target, "target");
      if (!child.laneType().isWiderThan(target)) {
        throw VarkaErrors.illegalArgument("narrowLane takes a child on a lane wider than "
            + target + ", not " + child.laneType() + ", from a "
            + child.getClass().getSimpleName());
      }
      hash = hashOf(child, target);
    }

    public NarrowLane(VarkaVectorIR child, LaneType target) { this(child, target, 0); }
    @Override public int hashCode() { return hash; }

    /** {@code child} narrowed to the int lane, the long-to-int cast. */
    public NarrowLane(VarkaVectorIR child) {
      this(child, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the conversion. A bigint narrowed to the int lane under a FAIL
      // guard inside the month range is a month count (VARKA-339): the guard declines a
      // batch with a lane past the range, so the narrowing is exact on every lane it
      // passes.
      Set<VarkaOperandPosition> fills = target == LaneType.INT
          && child instanceof GuardedRange g && g.mode() == Overflow.FAIL
          && g.lo() >= VarkaChrono.MONTH_ARITH_MIN_MONTHS
          && g.hi() <= VarkaChrono.MONTH_ARITH_MAX_MONTHS
          ? Set.of(VarkaOperandPosition.MONTH_COUNT) : FILLS_NOTHING;
      // A bigint column cast to int, `date_add(d, CAST(l AS INT))`, is a day offset: the cast
      // is Spark's own, a wrap under LEGACY or a range guard under ANSI, and the sum is an int
      // add that wraps as Spark's does, so the narrowed column is any int32 a column would be.
      boolean nulling = child instanceof GuardedRange g && g.mode() == Overflow.NULL;
      VarkaVectorIR read = child instanceof GuardedRange g ? g.child() : child;
      if (target == LaneType.INT && !nulling && read instanceof ColumnRef c
          && c.laneType() == LaneType.LONG) {
        var withDays = new HashSet<>(fills);
        withDays.add(VarkaOperandPosition.DAY_OFFSET);
        fills = Set.copyOf(withDays);
      }
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), fills,
          RESTRICTS_NOTHING, LongNarrowReader.VALUE);
    }
  }

  /**
   * Java's primitive cast of {@code child} to {@code target} where one side is floating: the ten
   * conversions {@code I2F}, {@code I2D}, {@code L2F}, {@code L2D}, {@code F2I}, {@code F2L},
   * {@code D2I}, {@code D2L}, {@code F2D} and {@code D2F}, each JLS 5.1.2's or 5.1.3's answer:
   * an integer to a floating type rounds the exact value to nearest, ties to even, once;
   * {@code float} to {@code double} is exact, and {@code double} to {@code float} rounds once.
   * The integral pairs are {@link WidenLane} and {@link NarrowLane}, so the constructor refuses
   * them, and a narrow side: a {@code TINYINT} or {@code SMALLINT} source is the {@code INT}
   * value a {@link WidenLane} gives it, and a narrow target is a {@link NarrowLane} over the
   * {@code INT} result (`VARKA-343.md` 2.1). No conversion raises or nulls, so the validity is
   * the child's.
   *
   * <p>The node has one meaning on every host; the emitter lowers it as one
   * {@code convertShape}, part 0, into the target's species of the kernel's width: a widening
   * reads the low half of a 32-bit source, as {@code I2L} does, and a narrowing writes the low
   * half of the 32-bit target, as {@code L2I} does. {@code L2F} and {@code L2D}, which a host
   * without AVX512DQ runs as the Vector API's Java loop, take their AVX2 forms below emit level 3
   * ({@code VarkaConversionLowering}), and the kernel plan refuses them at the unknown level.
   * {@code F2I} and {@code D2I} are admitted at every level, and {@code F2L} and {@code D2L} at
   * every level but the unknown one (row 343).
   */
  record ConvertLane(VarkaVectorIR child, LaneType target, boolean portK, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ConvertLane {
      Objects.requireNonNull(target, "target");
      LaneType from = child.laneType();
      if ((!from.isFloating() && !target.isFloating()) || from == target || from.isNarrow()
          || target.isNarrow()) {
        throw VarkaErrors.illegalArgument("convertLane takes one floating side and no narrow"
            + " one, not " + from + " to " + target + ", from a "
            + child.getClass().getSimpleName());
      }
      hash = hashOf(child, target, portK);
    }

    public ConvertLane(VarkaVectorIR child, LaneType target) {
      this(child, target, false, 0);
    }

    /**
     * The conversion of a fdlibm math port's reduction accumulator to the long lane
     * ({@code VarkaMathPort.reduce}), marked so {@code VarkaKernelPlan} does not refuse it at
     * the unknown emit level: the port reads the level's form itself.
     */
    public ConvertLane(VarkaVectorIR child, LaneType target, boolean portK) {
      this(child, target, portK, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the conversion; a long converted to a floating lane is one
      // convertShape at level 3, and below it the default AVX2 form; another L2F form the
      // options choose is weighed by VarkaEmitBudget.weightOf's overload, which reads them.
      // A floating lane converted to the long one weighs the assembly, an F2L one its F2D too.
      int weight = child.laneType() == LaneType.LONG
          ? (target == LaneType.FLOAT
              ? VarkaConversionLowering.ODD_CALLS : VarkaConversionLowering.SPLIT_CALLS)
          : VarkaConversionLowering.toLong(this)
              ? VarkaConversionLowering.ASSEMBLY_CALLS
                  + (child.laneType() == LaneType.FLOAT ? 1 : 0)
              : 1;
      return new VarkaNodeProps(NEVER, false, STRICT, weight, getClass().getSimpleName(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * The raw bits of {@code child} read at {@code target}, the other lane of the same width with
   * the other kind: {@code DOUBLE} to {@code LONG} and back, {@code Double.doubleToRawLongBits}
   * and {@code Double.longBitsToDouble}, and {@code FLOAT} to {@code INT} and back, their 32-bit
   * twins. No bit changes, a NaN's payload and sign included, so the node is a view and no
   * conversion: the emitter lowers it as {@code reinterpretAsLongs}, {@code reinterpretAsDoubles},
   * {@code reinterpretAsInts} or {@code reinterpretAsFloats} of the child's vector, whose species
   * has the target's lane count at the same width. The validity is the child's.
   *
   * <p>It is the high- and low-word access of an fdlibm port ({@code VarkaMathPort},
   * {@code VARKA-345.md} 2.2): {@code __HI(x)} is a shift of {@code x}'s long view, and a result
   * assembled from words is the double view of a long.
   */
  record ReinterpretLane(VarkaVectorIR child, LaneType target, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ReinterpretLane {
      Objects.requireNonNull(target, "target");
      LaneType from = child.laneType();
      if (from.isNarrow() || target.isNarrow() || from.bits() != target.bits()
          || from.isFloating() == target.isFloating()) {
        throw VarkaErrors.illegalArgument("reinterpretLane takes a lane to the other kind of its "
            + "width, not " + from + " to " + target + ", from a "
            + child.getClass().getSimpleName());
      }
      if (child instanceof Cond) {
        throw VarkaErrors.illegalArgument("reinterpretLane reads a value's bits, not the "
            + "condition " + child);
      }
      hash = hashOf(child, target);
    }

    public ReinterpretLane(VarkaVectorIR child, LaneType target) { this(child, target, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // A reinterpretation: one lane call, which C2 emits as nothing; its word is its child's.
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@code DECIMAL(p, s)} output of precision 18 or less, written from the unscaled values its
   * long-lane child computes (VARKA-157). Its value is the child's, unchanged; what it adds is the
   * store. Arrow holds every decimal in a sixteen-byte slot, the unscaled value's low word first
   * and its high word after, and for a value that fits a long every writer Spark has puts that
   * long and its sign extension there ({@code DecimalVector.set(int, long)}), so the store writes
   * each lane's word {@code u} and {@code u >> 63}: Spark's {@code ArrowColumnVector} reads a
   * slot whose high word is anything else as a value of at least {@code 2^63} and raises.
   *
   * <p>The node is an output root and nothing else: no other node consumes a decimal output yet,
   * so the emitter's analysis refuses it below a root, and refuses it in a kernel not driven at
   * the long lane. It carries no precision or scale, since the bytes depend on neither; the
   * evaluator builds the destination vector from the output's own type, whose field carries
   * both. Its rendering, {@code (wdec <child>)}, keeps a decimal root from sharing a kernel class
   * with a {@code BIGINT} root of the same tree, whose store writes eight bytes a row.
   */
  record WidenDecimal(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WidenDecimal {
      if (child.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a decimal output widens a long-lane value, not a "
            + child.laneType() + " one from a " + child.getClass().getSimpleName());
      }
      if (child instanceof Cond) {
        throw VarkaErrors.illegalArgument("a decimal output widens a value, not the condition "
            + child);
      }
      hash = hashOf(child);
    }

    public WidenDecimal(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The decimal store: the sign shift, the two interleaves and the second of its two
      // stores; the first store is the one every value root pays.
      return new VarkaNodeProps(NEVER, false, STRICT, 4, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@code DECIMAL(p, s)} output of precision 19 to 38, written from the two words of its
   * unscaled value {@code v = hi * 2^64 + lo} (`m8/VARKA-359.md` 2.4): row {@code r}'s slot takes
   * lane {@code r} of {@code lo} and then lane {@code r} of {@code hi}, the interleave
   * {@link WidenDecimal}'s store makes of a long and its sign extension, here with a high word of
   * its own. Both children are long-lane values; the compiler builds them as one value's words,
   * so they are valid on the same rows, and the output's validity is the low word's, which every
   * producer of a pair makes the value's own. An output root and nothing else, refused below a
   * root and in a kernel not driven at the long lane, as {@link WidenDecimal} is. Its rendering
   * is {@code (idec <lo> <hi>)}.
   */
  record InterleaveDecimal(VarkaVectorIR lo, VarkaVectorIR hi, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public InterleaveDecimal {
      for (VarkaVectorIR w : new VarkaVectorIR[] {lo, hi}) {
        if (w.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a decimal's words are long-lane values, not a "
              + w.laneType() + " one from a " + w.getClass().getSimpleName());
        }
        if (w instanceof Cond) {
          throw VarkaErrors.illegalArgument("a decimal's words are values, not the condition "
              + w);
        }
      }
      hash = hashOf(lo, hi);
    }

    public InterleaveDecimal(VarkaVectorIR lo, VarkaVectorIR hi) { this(lo, hi, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The pair's store: the two interleaves and the second of its two stores. The two words
      // are valid on the same rows, so the output's word is the low word's (operand 0).
      return new VarkaNodeProps(NEVER, false, new Validity.Operand(0), 3,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code days + offset}, lane-wise, wrapping on overflow. Spark's {@code DateAdd} raises there,
   * so the compiler builds this node only where no wrapped day can be answered and a checked
   * {@link IntArith} elsewhere (VARKA-809). {@code offset} is a {@link LiteralSlot} for a foldable day count, or a {@link ColumnRef}
   * for an {@code IntegerType} column - a nullable one makes the result's
   * validity the AND of both children's, not just {@code days}' (see
   * {@code Slots.planWordRef}).
   */
  record AddDays(VarkaVectorIR days, VarkaVectorIR offset, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public AddDays {
      requireInt("addDays", days, offset);
      hash = hashOf(days, offset);
    }

    public AddDays(VarkaVectorIR days, VarkaVectorIR offset) { this(days, offset, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the add.
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.DAY_OFFSET, offset, "date_add's day offset"));
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          restricted, LongNarrowReader.NONE);
    }
  }

  /** {@code days - offset}, lane-wise; the {@code DateSub} counterpart of {@link AddDays}. */
  record SubDays(VarkaVectorIR days, VarkaVectorIR offset, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public SubDays {
      requireInt("subDays", days, offset);
      hash = hashOf(days, offset);
    }

    public SubDays(VarkaVectorIR days, VarkaVectorIR offset) { this(days, offset, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the subtract.
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.DAY_OFFSET, offset, "date_sub's day offset"));
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code end - start}, lane-wise, over two date operands - Spark's {@code DateDiff}.
   * Lane math is the same {@code isub} as {@link SubDays}; the difference is at the
   * Spark level, where the result is an {@code IntegerType} day count rather than a date, which
   * the compiler tracks per output so the evaluator allocates the right vector.
   */
  record DateDiff(VarkaVectorIR end, VarkaVectorIR start, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DateDiff {
      requireInt("dateDiff", end, start);
      hash = hashOf(end, start);
    }

    public DateDiff(VarkaVectorIR end, VarkaVectorIR start) { this(end, start, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the subtract.
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code left OP right} over two lanes of one width - Spark's {@code Add}, {@code Subtract}
   * and {@code Multiply}. The node's lane is its operands', which the constructor requires to
   * agree; the emitter serves the int lane, where both operands and the result are
   * {@code IntegerType}, and the narrow lanes, where they are {@code TINYINT} or
   * {@code SMALLINT} and the node wraps or is checked at that width even when the widened arm
   * computes it in the int lane (VARKA-330). The int lane's
   * operands are int-valued nodes - a fused field such as {@link Year} or {@link DateDiff}, an
   * {@code IntegerType} column, an int literal, or nested arithmetic - never a date, which is
   * what separates this from {@link AddDays}, whose left operand is a date and whose result is
   * one.
   *
   * <p>{@code mode} carries the overflow behaviour and is part of the node's identity; see
   * {@link Overflow} for why it belongs here rather than in the emit options. Under
   * {@code WRAP} and {@code FAIL} the result's validity is the AND of the operands', the
   * null-intolerant rule every other binary node follows; under {@code NULL} it is that AND
   * with the overflowing lanes cleared, which makes this the second node after
   * {@link MakeDate} that can null a lane both of whose inputs are valid.
   *
   * <p><b>At a floating lane</b> the node is Spark's floating {@code +}, {@code -}, {@code *} and
   * {@code /}, the IEEE operation Java's operators compute. {@code ADD}, {@code SUB} and
   * {@code MUL} are {@code WRAP} only: Spark checks no floating operation, so an infinity or a
   * NaN is an answer. {@code DIV}'s mode is the zero divisor's disposal, the divisor tested by
   * the IEEE {@code y == 0.0}, true at both zeros and never at NaN, which is Spark's
   * {@code DivModLike} test: {@code WRAP} divides with no test, a zero divisor answering an
   * infinity or a NaN, for a non-zero literal divisor and for the compositions that divide by a
   * computed value; {@code NULL} is a zero divisor's lane null, LEGACY's and TRY's {@code /};
   * {@code FAIL} condemns the batch on a live zero divisor, ANSI's, so the row engine raises
   * {@code DIVIDE_BY_ZERO}. The test is the node's own correctness and is never behind
   * {@code checkIntOverflow}. Two rules hold at a floating lane: no algebraic rewrite
   * ({@code x + 0.0} is not {@code x} at {@code -0.0}, {@code x * 0.0} is not {@code 0.0} at NaN
   * or an infinity, {@code x - x} is not {@code 0.0}), and the operands keep Spark's order.
   */
  record IntArith(IntOp op, Overflow mode, VarkaVectorIR left, VarkaVectorIR right, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IntArith {
      requireSameLane("int arithmetic", left, right);
      if (left.laneType().isFloating()) {
        if (op != IntOp.DIV && mode != Overflow.WRAP) {
          throw VarkaErrors.illegalArgument("a floating " + op + " has no check, so no " + mode
              + " mode: Spark answers the IEEE operation in every mode");
        }
      } else if (op == IntOp.DIV) {
        throw VarkaErrors.illegalArgument("an integral lane has no lanewise divide; a division "
            + "by a constant is a ConstDivide");
      }
      hash = hashOf(op, mode, left, right);
    }

    public IntArith(IntOp op, Overflow mode, VarkaVectorIR left, VarkaVectorIR right) {
      this(op, mode, left, right, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Under NULL the word is the operands' AND narrowed by the overflow mask, its own.
      // The weight is one lanewise op, plus the four the sign test costs where there is
      // one; a wrapping narrow node is the op and the shift pair it may reduce with at the
      // int lane (Analysis.wrapAt), the larger form, since the arm and the readers are not
      // known here. A floating division is the divide, and under FAIL and NULL the zero
      // test's compare.
      int weight = op == IntOp.DIV ? (mode == Overflow.WRAP ? 1 : 2)
          : mode != Overflow.WRAP ? 5 : laneType().isNarrow() ? 3 : 1;
      // An integral node's FAIL and NULL modes are its overflow check; a floating division's
      // are its zero test, which checkIntOverflow does not drop.
      boolean checked = mode != Overflow.WRAP && !laneType().isFloating();
      return new VarkaNodeProps(new Ring.Arith(mode), checked, mode == Overflow.NULL ? OWN : STRICT,
          weight, getClass().getSimpleName() + '/' + op + '/' + mode + '/' + laneType(),
          VarkaOperandPosition.ARITH_FILLS, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * One word of the exact 128-bit product of two long values read as signed 64-bit integers
   * (`VARKA-361.md` 2.2): {@code LOW} its low 64 bits, {@code HIGH} its high 64 bits, signed, so
   * {@code left * right = hi * 2^64 + lo} with no wrap, since {@code |left * right| <= 2^126}.
   * Java has no vector multiply-high, so the node is a composite: {@code VarkaDecimalLowering}
   * lowers it, before the analysis, to a network of 32-bit limb products C2 selects
   * {@code vpmuludq} for, and the two words of one product share that network as two nodes
   * equal by value. The reference answers {@code a * b} and {@code Math.multiplyHigh(a, b)}.
   *
   * <p>{@code rightOneLimb} says {@code right} is a non-negative value below {@code 2^32}, so its
   * high limb and the products and the sign correction it feeds are dropped. The flag is a
   * promise the caller proves before setting it, over a constant it knows ({@code 10^k} for
   * {@code k <= 9}) or a value masked to its low 32 bits: the constructor checks a
   * {@link WordConst} alone, and a literal slot or a column under the flag is trusted, so a
   * right operand outside that range answers a wrong high word. Row 360's rescales by
   * {@code 10^k}, {@code k <= 9}, set it; {@code VarkaReference} refuses a row that breaks it.
   * It is in the shape. Row 360 builds the node over constant multipliers, row 361 over two
   * columns. Null-intolerant; it never
   * overflows.
   */
  record WideMul(VarkaVectorIR left, VarkaVectorIR right, Word word, boolean rightOneLimb,
      int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WideMul {
      Objects.requireNonNull(word, "word");
      if (left.laneType() != LaneType.LONG || right.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a wide product takes long lanes, not "
            + left.laneType() + " and " + right.laneType());
      }
      // The one-limb network drops the right operand's high limb, so a constant must fit in it.
      if (rightOneLimb && right instanceof WordConst c && (c.value() >>> 32) != 0) {
        throw VarkaErrors.illegalArgument("a one-limb wide product's constant must be in "
            + "[0, 2^32), not " + c.value());
      }
      hash = hashOf(left, right, word, rightOneLimb);
    }

    public WideMul(VarkaVectorIR left, VarkaVectorIR right, Word word, boolean rightOneLimb) {
      this(left, right, word, rightOneLimb, 0);
    }

    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Null where an operand is; the weight is its lowered network's lane calls, for a caller
      // weighing the composite, since the emitter's grouping runs on the lowered graph.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
          getClass().getSimpleName() + '/' + word + (rightOneLimb ? "/1" : ""), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** How a {@link ScaleDown} rounds its quotient: half away from zero, or toward zero. */
  enum ScaleRound { HALF_UP, DOWN }

  /**
   * Word {@code word} of {@code n / 10^k} rounded by {@code round}, {@code n} the unsigned value
   * of the {@code magnitude} words, least significant first, two or four of them, and every
   * {@code n} at most {@code bound} (`VARKA-363.md` 2.2). Word {@code i} holds bits {@code 64 i}
   * to {@code 64 i + 63} of the quotient, read unsigned: the sign is outside the node, the
   * compiler taking the magnitude first and negating the quotient after. {@code HALF_UP} is
   * Spark's rescale, {@code DOWN} a truncation's.
   *
   * <p>The bound is held as the least rung of {@code VarkaDecimalScale.BOUNDS} at or above the one
   * given, since the rung picks the constant and so the code: two nodes whose bounds share a rung
   * are one shape. A magnitude past the bound answers a wrong quotient, so only the compiler
   * builds the node, over values whose bound it knows. Java has no wide multiply, so the node is
   * a composite: {@code VarkaDecimalLowering} lowers it before the analysis to a pre-shift and a
   * column sum of 32-bit limb products by the table's constant, and the words of one quotient
   * share that network as nodes equal by value. The reference answers with {@code BigInteger}.
   * Null where any magnitude word is; it never overflows.
   */
  record ScaleDown(List<VarkaVectorIR> magnitude, int k, BigInteger bound, ScaleRound round,
      int word, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ScaleDown {
      magnitude = List.copyOf(magnitude);
      Objects.requireNonNull(round, "round");
      if (magnitude.size() != 2 && magnitude.size() != 4) {
        throw VarkaErrors.illegalArgument("a scale-down divides two words or four, not "
            + magnitude.size());
      }
      for (VarkaVectorIR w : magnitude) {
        if (w.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a scale-down's words are on the long lane, not "
              + w.laneType());
        }
      }
      if (word < 0 || word >= magnitude.size()) {
        throw VarkaErrors.illegalArgument("a scale-down of " + magnitude.size()
            + " words has no word " + word);
      }
      bound = VarkaDecimalScale.of(k, bound).bound();
      if (bound.bitLength() > 64 * magnitude.size()) {
        throw VarkaErrors.illegalArgument("a bound of " + bound.bitLength() + " bits does not "
            + "fit " + magnitude.size() + " words");
      }
      hash = hashOf(magnitude, k, bound, round, word);
    }

    public ScaleDown(List<VarkaVectorIR> magnitude, int k, BigInteger bound, ScaleRound round,
        int word) {
      this(magnitude, k, bound, round, word, 0);
    }

    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Null where any magnitude word is; the weight is its lowered network's lane calls, for a
      // caller weighing the composite, since the emitter's grouping runs on the lowered graph.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
          getClass().getSimpleName() + "/" + magnitude.size() + "/r"
              + VarkaDecimalScale.BOUNDS.indexOf(bound) + "/k" + k + "/" + round + "/" + word,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Word {@code word} of the product of two 128-bit values held as lane pairs, {@code x} as
   * {@code (xLo, xHi)} and {@code y} as {@code (yLo, yHi)}, each {@code v = hi * 2^64 + lo}
   * with {@code hi} signed and {@code lo} read unsigned under {@link Sign#TWOS}
   * ({@code VARKA-362.md} 2.2), or both words unsigned under {@link Sign#UNSIGNED} (see
   * {@code sign} below). {@code words} is
   * the product's width in words: 2 is form N, the product modulo {@code 2^128}, which is the
   * product itself where it fits 128 bits, as the compiler's shortcut guarantees; word 0 is its
   * low 64 bits and word 1 its high 64 bits, signed. 4 is form C, the exact 256-bit column sum
   * (`VARKA-362.md` 11.4.3), whose word 0 is the product's low 64 bits, signed upward by word.
   *
   * <p>{@code rightLong} says {@code y} is a 64-bit value and {@code yHi} its sign extension, so
   * the product is 128 by 64: the term of {@code y}'s high part is zero and dropped. The caller
   * passes as {@code yHi} the sign extension of {@code yLo}, {@code new BitOp(BitOpKind.SHR,
   * yLo, new WordConst(63))}, never a constant and never another node, since its validity is then
   * {@code yLo}'s. Only the compiler sets the flag, over a value it knows within a long; it is
   * in the shape.
   *
   * <p>{@code sign} says how the words are read: {@link Sign#TWOS} is the two's-complement
   * pair above, and {@link Sign#UNSIGNED} reads each pair as a magnitude, {@code hi * 2^64 + lo}
   * with both words unsigned. {@code UNSIGNED} is form C only, the exact product of two
   * magnitudes, and its folds are dropped ({@code VARKA-362.md} 11.4.3's sign). Under
   * {@code rightLong} and {@code UNSIGNED} the right operand is one unsigned word, and the
   * caller passes as {@code yHi} the magnitude pair's own high word, zero on every valid lane,
   * valid exactly where {@code yLo} is ({@code VARKA-363.md} 11.4.5); under {@code TWOS} the
   * sign-extension rule above holds. The lowering reads no bit of {@code yHi} under either sign,
   * so the null rule gives the same validity for both.
   *
   * <p>Java has no vector multiply-high, so the node is a composite, as
   * {@link WideMul} is: {@code VarkaDecimalLowering} lowers it before the analysis to
   * {@link WideMul}'s network over the low words and the cross terms' long products, and the
   * words of one product share that network as nodes equal by value. Form C lowers to the column
   * sum instead. The reference answers the {@code BigInteger} product's words modulo
   * {@code 2^128} for form N and {@code 2^256} for form C. Null where any of its four operand
   * words is null, whether the word reads it or not; it never overflows.
   */
  record PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
      int words, int word, boolean rightLong, Sign sign, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }

    /** How a pair's two words read as a value: signed, the default, or as a magnitude. */
    public enum Sign { TWOS, UNSIGNED }

    public PairMul {
      for (VarkaVectorIR w : new VarkaVectorIR[] {xLo, xHi, yLo, yHi}) {
        if (w.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a pair product's words are on the long lane, not "
              + w.laneType());
        }
      }
      if (words != 2 && words != 4) {
        throw VarkaErrors.illegalArgument("a pair product has two words, form N, or four, form "
            + "C, not " + words);
      }
      if (word < 0 || word >= words) {
        throw VarkaErrors.illegalArgument("a pair product of " + words + " words has no word "
            + word);
      }
      if (sign == Sign.UNSIGNED && words != 4) {
        throw VarkaErrors.illegalArgument("an unsigned PairMul is the 256-bit form, words = 4");
      }
      hash = hashOf(xLo, xHi, yLo, yHi, words, word, rightLong, sign);
    }

    public PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
        int words, int word, boolean rightLong) {
      this(xLo, xHi, yLo, yHi, words, word, rightLong, Sign.TWOS, 0);
    }

    public PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
        int words, int word, boolean rightLong, Sign sign) {
      this(xLo, xHi, yLo, yHi, words, word, rightLong, sign, 0);
    }

    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Null where any operand word is; the weight is its lowered network's lane calls, for a
      // caller weighing the composite, since the grouping runs on the lowered graph.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
          getClass().getSimpleName() + words + (rightLong ? "/l" : "")
              + (sign == Sign.UNSIGNED ? "/u" : ""),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code -child} over one lane, Spark's {@code UnaryMinus}. Only
   * {@link Overflow#WRAP} and {@link Overflow#FAIL} occur: {@code try_negative} and
   * {@code try_abs} null the lane's minimum through a {@link GuardedRange} under a
   * {@link Overflow#WRAP} node, so a negation never nulls a valid lane, and the emitter rejects
   * {@link Overflow#NULL} here rather than emitting a form nothing can produce.
   *
   * <p>The one overflowing input is the node's lane's most negative value, whose negation is
   * itself: {@link Integer#MIN_VALUE} at the int lane, {@link Long#MIN_VALUE} at the long one,
   * -128 and -32768 at the narrow ones. The lane is the node's, not the emitted one: the widened
   * arm computes a narrow negation in the int lane, where {@code -(-128)} is 128 and the guard is
   * still -128. A guard written against a constant rather than against the node's lane is wrong
   * on both sides - it misses the overflow it exists for, and condemns a value the wider lane
   * represents exactly.
   *
   * <p>A decimal's negation is {@code WRAP} by its bound: its unscaled value is within 18 digits,
   * {@code |u| <= 10^18 - 1 < 2^63}, so the one overflowing input never reaches it and the check
   * {@code FAIL} would build is dead (VARKA-348, {@code decimal64.smt2}).
   *
   * <p>With {@code abs} set the node is {@code abs(child)} instead, on a narrow or floating lane
   * or on the long lane, where a decimal's unscaled value reaches it wrapping and a bigint in
   * either mode (VARKA-104): Spark's
   * {@code x < 0 ? -x : x}, the negation taken where the operand is negative. It shares the
   * negation's one overflowing input and its check, and its validity is the child's, so the two
   * are one node with one flag, emitted on a narrow, int or floating lane as one lanewise
   * {@code ABS} rather than a compare, a negation and a blend; on the long lane the blend is the
   * default and the lanewise form an option ({@code VarkaEmitOptions.decimalAbsLanewise}). Where
   * the negation commutes with reduction modulo the narrow width, {@code abs} does not -
   * {@code abs(-128)}
   * and {@code abs(128)} differ - so a wrapping {@code abs} at the int lane is never a ring node
   * and reduces its own result.
   *
   * <p>At a floating lane the node is {@code WRAP} only, and both forms are bit operations: the
   * negation flips the sign bit and {@code abs} clears it, NaN included, as Java's {@code dneg}
   * and {@code Math.abs} do, so a NaN keeps its payload.
   */
  record IntNeg(Overflow mode, VarkaVectorIR child, boolean abs, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IntNeg {
      if (child.laneType().isFloating() && mode != Overflow.WRAP) {
        throw VarkaErrors.illegalArgument("a floating negation or abs cannot overflow, so it has "
            + "no " + mode + " mode");
      }
      hash = hashOf(mode, child, abs);
    }

    public IntNeg(Overflow mode, VarkaVectorIR child, boolean abs) { this(mode, child, abs, 0); }
    @Override public int hashCode() { return hash; }

    /** A negation. */
    public IntNeg(Overflow mode, VarkaVectorIR child) {
      this(mode, child, false);
    }

    @Override
    public VarkaNodeProps props() {
      // A wrapping abs leaves 128 for -128, which is not a ring value. The weight is the
      // negation or abs, plus one compare where the mode checks, plus the shift pair a
      // wrapping narrow one may reduce with. A long-lane abs, a decimal's, is the
      // negation, a compare with zero and a blend: the larger of its two forms. A floating
      // negation or abs is one lanewise call.
      int weight = mode != Overflow.WRAP ? 2
          : laneType().isNarrow() || (abs && laneType() == LaneType.LONG) ? 3 : 1;
      // An abs is no ring node, but it checks the negation's overflow as the negation does.
      return new VarkaNodeProps(abs ? NEVER : new Ring.Arith(mode), mode != Overflow.WRAP, STRICT,
          weight, getClass().getSimpleName() + (abs ? "/abs/" : "/") + mode + '/' + laneType(),
          VarkaOperandPosition.ARITH_FILLS, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code child / divisor} by a compile-time constant, truncating toward zero the way Java's
   * {@code /} does.
   *
   * <p>The lane has neither an integer divide nor a multiply-high, so a constant division has
   * only two lowerings: a range-narrowed magic multiply, which the calendar prefix uses over
   * dividends it can prove bounded, and a conversion through double lanes, which is exact for
   * every dividend the int lane can hold, and for a 64-bit one under the bound below. This
   * node is the second one. It exists for the
   * divisions Varka cannot bound - {@code extract(YEAR FROM ym)} over a stored month count
   * above all, where the magic's exact range covers about one forty-thousandth of the type -
   * and it is therefore emitted through the double route whatever
   * {@code VarkaEmitOptions.division} says, since that option chooses among lowerings the
   * calendar has and this node has only one.
   *
   * <p>Truncation rather than floor is the contract. Through the conversion route it is free:
   * {@code D2I} and {@code D2L} are the {@code (int)} and {@code (long)} casts, which truncate
   * toward zero, so a negative dividend needs no correction step and the round-down carry the
   * sibling calendar divisions run has nothing to correct here. The magic-number route a host
   * without those conversions takes is not free: it produces a floor, so it divides the
   * magnitude and restores the sign afterwards. Removing that tail would be correct for a
   * non-negative dividend and wrong for every negative non-multiple.
   * {@code sql/varka/plans/verify_ym_division.py} checks the equivalence against
   * {@code IntervalUtils.getYears} over all 2^32 month counts.
   *
   * <p>A zero divisor has no lowering and is refused here: a division by zero raises rather
   * than producing a value, which is the row engine's job through the ghost fallback.
   *
   * <p><b>At the 64-bit lane the route is exact only under a bound, and the caller owns it.</b>
   * Every int32 dividend converts to a double exactly, so the int lane needs no precondition at
   * all. A 64-bit dividend does not: the true divide's relative error is at most 2^-53 and a
   * non-multiple's quotient lies at least {@code 1/divisor} from an integer, so truncation
   * cannot cross one while the dividend stays under {@link #EXACT_DIVIDEND_BOUND}, and is
   * silently off by one above it. The magic-number form a host without the conversion
   * instructions takes fails far harder there and not by one: bit 52 of the dividend is the low
   * bit of the exponent field its {@code 0x4330000000000000} identity relies on, so past the
   * bound the OR drops the bit and the value read back is the dividend modulo {@code 2^52}.
   *
   * <p><b>So a long-lane division states the bound its caller proved</b>, in
   * {@code dividendBound}, and cannot be built without one: the two-argument constructor
   * serves the int lane alone and refuses a {@code LONG} child, and the compact constructor
   * refuses a bound above what a lowering can honour. No static check can know a column's
   * values, so what the node enforces is that a claim was made and is admissible; making it
   * true is the caller's, and there are two ways. Structurally, the way nanoseconds of day are
   * under {@code NANOS_PER_DAY} by the type of a {@code TIME} - which is every long-lane
   * division the compiler builds today. Or by guarding: a caller with nothing to prove wraps
   * its child in a {@link GuardedRange} over the bound it then states, and a batch with a lane
   * outside it goes to the row engine.
   *
   * <p>The bound is deliberately absent from {@link #canonical}. It changes no emitted byte -
   * the guard, where there is one, is a separate node the shape key already separates - so two
   * trees differing only in what their caller proved are one kernel. It is a component all the
   * same, and therefore part of this record's equality, so a caller must derive it from the
   * tree rather than from the call site: two equal subtrees carrying different bounds would
   * stop being common subexpressions.
   */
  record ConstDivide(VarkaVectorIR child, long divisor, long dividendBound, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }

    /**
     * The exclusive bound on a 64-bit dividend's magnitude that a caller must prove. It is a
     * bound on the <i>dividend</i> and does not depend on the divisor, which is what makes it
     * one number rather than a table.
     *
     * <p>It is the tighter of the two lowerings' own bounds, because which one emits is a
     * property of the machine and not of the tree. The conversion form is exact to
     * {@code 2^53}, where a true divide's relative error of {@code 2^-53} cannot carry
     * truncation across an integer. The magic-number form that a host without the conversion
     * instructions takes is exact to {@code 2^52}, which is where its
     * {@code v | 0x4330000000000000} identity stops holding. A tree is built before either is
     * chosen, so the contract is the bound that holds under both.
     *
     * <p>{@code sql/varka/plans/verify_double_division.py} derives the wider bound and checks
     * every divisor Varka divides by against the range that divisor's lowering actually sees.
     */
    public static final long EXACT_DIVIDEND_BOUND = 1L << 52;

    /**
     * The bound every int-lane dividend satisfies by its type, and what the two-argument
     * constructor fills in. It is one past the magnitude of {@code Integer.MIN_VALUE}, which
     * is the widest an int32 dividend can be. An int32 converts to a double exactly, so the
     * int lane has no precondition of its own; carrying the bound all the same keeps one
     * record rather than two.
     */
    public static final long INT_DIVIDEND_BOUND = (1L << 31) + 1;

    /**
     * What the two-argument form passes, so the checks below can tell it from a real bound.
     * Negative rather than zero: a bound of zero is nonsense but reachable, since a caller
     * that divides a bounded value far enough arrives there, and a sentinel it collides with
     * would report a missing bound where one was given.
     */
    private static final long UNSTATED = -1;

    /**
     * The int lane's form, where the bound is the lane's own and there is nothing to prove. It
     * refuses a {@code LONG} child rather than filling one in: at the long lane the bound is
     * the caller's undertaking and stating it is the whole point, so a call that leaves it out
     * must not quietly acquire one - that would be the gap this record's javadoc describes,
     * moved one level up.
     */
    public ConstDivide(VarkaVectorIR child, long divisor) {
      this(child, divisor, UNSTATED);
    }

    public ConstDivide {
      if (divisor == 0) {
        throw VarkaErrors.illegalArgument("a constant division by zero has no lowering");
      }
      // The lowering that divides by the magnitude cannot form this one: negating
      // Long.MIN_VALUE yields Long.MIN_VALUE, so the division would be by a negative
      // magnitude and the quotient would be neither Java's nor anything else's.
      if (divisor == Long.MIN_VALUE) {
        throw VarkaErrors.illegalArgument(
            "a constant division by Long.MIN_VALUE has no representable magnitude");
      }
      // A divisor wider than the dividend's lane quotients every input to zero, which is a
      // mistake in the tree rather than a shape worth emitting.
      if (child.laneType() == LaneType.INT && (int) divisor != divisor) {
        throw VarkaErrors.illegalArgument(
            "a constant division at the int lane needs an int divisor, not " + divisor);
      }
      // The bound is the caller's undertaking and this is where it becomes unforgeable: a node
      // claiming more than a lowering can honour does not exist, so no walk downstream has to
      // ask whether one does. A claim it cannot honour is refused; a claim it can is trusted,
      // because no static check can know a column's values. The two checks above run first so
      // that a division by zero or by -1 reports what is wrong with the divisor rather than
      // what is missing beside it.
      if (dividendBound == UNSTATED) {
        if (child.laneType() != LaneType.INT) {
          throw VarkaErrors.illegalArgument("a constant division at the long lane must state "
              + "the dividend bound its caller proved: / " + divisor + " over a "
              + child.getClass().getSimpleName());
        }
        dividendBound = INT_DIVIDEND_BOUND;
      }
      // One ceiling for both lanes: a claim above what the long lane's lowerings honour means
      // nothing anywhere, and an int-lane value is under INT_DIVIDEND_BOUND whatever is
      // claimed, so the int lane needs no ceiling of its own.
      if (dividendBound < 1 || dividendBound > EXACT_DIVIDEND_BOUND) {
        throw VarkaErrors.illegalArgument("a constant division's dividend bound must lie in "
            + "[1, " + EXACT_DIVIDEND_BOUND + "], not " + dividendBound);
      }
      hash = hashOf(child, divisor, dividendBound);
    }

    public ConstDivide(VarkaVectorIR child, long divisor, long dividendBound) {
      this(child, divisor, dividendBound, 0);
    }
    @Override public int hashCode() { return hash; }

    /**
     * The bound this quotient hands a division over it: {@code |x| < b} divided by {@code d}
     * gives {@code |x / d| < ceil(b / |d|)}, and at least one. Derived from the node rather than
     * restated beside it, because the bound is part of this record's equality: two equal
     * subtrees carrying bounds that were written out separately would stop being one common
     * subexpression. {@code time_bounds.smt2} proves the rule with the bound symbolic
     * (VARKA-281).
     */
    public long quotientBound() {
      long d = Math.abs(divisor);
      return Math.max(1L, (dividendBound + d - 1) / d);
    }

    @Override
    public VarkaNodeProps props() {
      // The weight approximates lane ops over every vector type the lowering touches.
      // Each lane has two forms, and which one emits cannot be asked while the groups are
      // formed, before an Analysis exists, so the larger is used: over-weighing costs an
      // extra loop method on a host that did not need one, under-weighing puts more work
      // in a method than the budget means.
      int weight = laneType() == LaneType.LONG
          ? VarkaEmitBudget.LONG_CONST_DIVIDE_WEIGHT
          : VarkaEmitBudget.INT_CONST_DIVIDE_WEIGHT + (divisor < 0 ? 1 : 0);
      return new VarkaNodeProps(NEVER, false, STRICT, weight,
          getClass().getSimpleName() + '/' + laneType() + (divisor < 0 ? "/neg" : "/pos"),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code child / divisor} for a non-negative int dividend the caller proves under
   * {@code bound}: one multiply and one logical shift, exact by construction.
   *
   * <p>The pair {@code (multiplier, shift)} is the largest shift whose multiplier fits an int
   * and whose unsigned product {@code (bound - 1) * multiplier} stays under {@code 2^32}, with
   * {@code (x * multiplier) >>> shift == x / divisor} proven by exhaustion over
   * {@code [0, bound)} where it is built ({@link #of}); a pair that does not exist is refused
   * there. So the lowering is the calendar prefix's magic multiply given a node - two lane
   * operations where {@link ConstDivide}'s conversion route costs seven - and its precondition
   * is the bound, which the caller discharges structurally: a seconds-of-day column is under
   * 86400 by the leaf that made it, the seconds after the hours under 3600 by arithmetic. No
   * guard rides the node and none should; a caller that cannot prove the bound guards below it
   * with {@link GuardedRange} or uses {@link ConstDivide} (`VARKA-102.md` 8.4).
   *
   * <p>Int lane only: the search is over 32-bit products, and the 64-bit lane has its own
   * division family. The components carry the pair so the record's equality and canonical
   * form are its arithmetic, not a search that has to be repeated to compare two nodes.
   */
  record BoundedDivide(VarkaVectorIR child, int divisor, int bound, int multiplier, int shift,
      int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }

    /** The node over {@code child}, with the pair found by search and proven over the bound. */
    public static BoundedDivide of(VarkaVectorIR child, int divisor, int bound) {
      int[] pair = magic(divisor, bound);
      return new BoundedDivide(child, divisor, bound, pair[0], pair[1]);
    }

    public BoundedDivide {
      if (child.laneType() != LaneType.INT) {
        throw VarkaErrors.illegalArgument("boundedDivide takes an INT child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (divisor < 2 || bound < 2) {
        throw VarkaErrors.illegalArgument(
            "a bounded division needs a divisor and a bound of at least 2, not / " + divisor
                + " over [0, " + bound + ")");
      }
      int[] pair = magic(divisor, bound);
      if (pair[0] != multiplier || pair[1] != shift) {
        throw VarkaErrors.illegalArgument("the pair (" + multiplier + ", " + shift
            + ") is not the exact single-multiply form of / " + divisor + " over [0, " + bound
            + "), which is (" + pair[0] + ", " + pair[1] + ")");
      }
      hash = hashOf(child, divisor, bound, multiplier, shift);
    }

    public BoundedDivide(VarkaVectorIR child, int divisor, int bound, int multiplier, int shift) {
      this(child, divisor, bound, multiplier, shift, 0);
    }
    @Override public int hashCode() { return hash; }

    /**
     * The exact single-multiply form of {@code / divisor} over {@code [0, bound)}: the largest
     * shift whose multiplier fits and whose product cannot overflow the unsigned 32-bit
     * product the lane computes, checked over every dividend rather than argued.
     */
    static int[] magic(int divisor, int bound) {
      for (int k = 31; k >= 1; k--) {
        long m = ((1L << k) + divisor - 1) / divisor;
        if (m > Integer.MAX_VALUE || (bound - 1L) * m >= (1L << 32)) {
          continue;
        }
        boolean exact = true;
        for (int x = 0; x < bound && exact; x++) {
          exact = ((x * m) >>> k) == x / divisor;
        }
        if (exact) {
          return new int[] {(int) m, k};
        }
      }
      throw VarkaErrors.illegalArgument(
          "no exact single-multiply form for / " + divisor + " over [0, " + bound + ")");
    }

    @Override
    public VarkaNodeProps props() {
      // The single multiply-high and its shift.
      return new VarkaNodeProps(NEVER, false, STRICT, 2, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code left OP right} lane-wise for one of the bitwise operations of {@link BitOpKind} -
   * Spark's {@code BitwiseAnd}, {@code BitwiseOr} and {@code BitwiseXor}, and {@code ShiftLeft},
   * {@code ShiftRight} and {@code ShiftRightUnsigned} with {@code right} the shift count. Both
   * operands are on the node's lane, which the constructor requires to agree: a {@code BIGINT}
   * shifted by an {@code INT} literal carries the count as a long literal, and one shifted by an
   * {@code INT} column or expression carries it under a {@link WidenLane}.
   *
   * <p>The shifts mask their count as Java does, to its low five bits at the int lane and six at
   * the long lane, because the Vector API's {@code LSHL}, {@code ASHR} and {@code LSHR} are
   * defined with exactly that mask; Spark's shift expressions are Java's operators, so a count
   * of 33 or -1 is answered as the row engine answers it. No operation here overflows or nulls a
   * valid lane, so the node is null-intolerant like every plain binary node: its result is
   * valid where both operands are. {@code ~x} is {@code XOR} with a literal -1, which is why the
   * IR has no unary bitwise node.
   */
  record BitOp(BitOpKind op, VarkaVectorIR left, VarkaVectorIR right, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BitOp {
      Objects.requireNonNull(op, "op");
      requireSameLane("a bitwise operation", left, right);
      hash = hashOf(op, left, right);
    }

    public BitOp(BitOpKind op, VarkaVectorIR left, VarkaVectorIR right) {
      this(op, left, right, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op: the logical operation, or the shift by its count's vector.
      return new VarkaNodeProps(NEVER, false, STRICT, 1,
          getClass().getSimpleName() + '/' + op + '/' + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code bit_count}: the number of one bits of the value sign-extended to 64 bits,
   * {@code Long.bitCount} of the widened operand, which is what {@code BitwiseCount} computes for
   * every integral type. At the long lane that is the popcount itself. At a lane of {@code w}
   * bits the {@code 64 - w} high bits the widening adds are all ones exactly when the value is
   * negative, so the count is {@code bitCount(x) + ((x >> (w - 1)) & (64 - w))}: 32 of them at
   * the int lane, 48 at the short lane and 56 at the byte lane. The compiler builds the node at
   * the int and long lanes only, over a narrow operand widened first, as Spark types the answer
   * an {@code INT}; a narrow child is the IR's to accept all the same, and the emitter counts it
   * at the lane the kernel computes it on. The result is at most 64 on every lane, so a long-lane
   * count is delivered as an int by a {@link NarrowLane} over it, at a root or under another node.
   */
  record BitCount(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BitCount {
      hash = hashOf(child);
    }

    public BitCount(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The popcount alone at the long lane; at a narrower lane the popcount, the sign
      // shift, the mask and the add of the high bits the widening to 64 gains.
      return new VarkaNodeProps(NEVER, false, STRICT, laneType() == LaneType.LONG ? 1 : 4,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * {@code fn(child)} over a floating lane, the function Spark's generated code calls: a lanewise
   * operator where its bits are that function's on every input ({@code SQRT}), and otherwise a
   * per-lane call of the scalar method itself ({@link MathFn#laneCall}), at {@code DOUBLE} only.
   * Null-intolerant: the validity is the child's, and no input nulls a lane.
   */
  record MathUnary(MathFn fn, VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public MathUnary {
      if (!child.laneType().isFloating()) {
        throw VarkaErrors.illegalArgument(fn + " takes a floating child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (fn.laneCall() && child.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument(fn + " takes a DOUBLE child, as Spark's function "
            + "does, not " + child.laneType());
      }
      if (fn.binary()) {
        throw VarkaErrors.illegalArgument(fn + " takes two operands, a MathBinary's");
      }
      hash = hashOf(fn, child);
    }

    public MathUnary(MathFn fn, VarkaVectorIR child) { this(fn, child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The lanewise square root: one call. A per-lane call extracts and inserts each lane, at
      // most eight double lanes at 512 bits, the larger form; the scalar calls between them are
      // no vector op.
      return new VarkaNodeProps(NEVER, false, STRICT, fn.laneCall() ? 16 : 1,
          getClass().getSimpleName() + '/' + fn + '/' + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code a * b + c} over a floating lane with one rounding, {@code Math.fma}: the lanewise
   * {@code FMA}, which is IEEE's fused multiply-add on every host the Vector API intrinsifies it
   * on, and {@code Math.fma}'s own exact computation in each lane elsewhere. No Spark expression
   * is an FMA, so the node is built only by a lowering that needs the single rounding (the
   * floating remainder and the round-to-odd narrowing, VARKA-346), and never from a multiply and
   * an add: those stay two {@link IntArith} nodes, rounded twice, as Spark computes them.
   * Null-intolerant: the validity is the three operands' AND.
   *
   * <p>Its NaN's bits are fixed nowhere. {@code Math.fma} run in Java answers the canonical NaN
   * for any NaN and for {@code inf * 0}; the instruction answers by its own rule over its own
   * operand order (x86's {@code vfmadd231}, {@code c = a * b + c}), an operand's NaN or the
   * host's default one; so a NaN answer is compared by NaN-ness.
   */
  record Fma(VarkaVectorIR a, VarkaVectorIR b, VarkaVectorIR c, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Fma {
      requireSameLane("an FMA", a, b, c);
      if (!a.laneType().isFloating()) {
        throw VarkaErrors.illegalArgument("an FMA takes floating operands, not "
            + a.laneType() + ", from a " + a.getClass().getSimpleName());
      }
      hash = hashOf(a, b, c);
    }

    public Fma(VarkaVectorIR a, VarkaVectorIR b, VarkaVectorIR c) { this(a, b, c, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The lanewise fused multiply-add: one call, null where any of its three operands is.
      return new VarkaNodeProps(NEVER, false, STRICT, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A double read from a constant table at a per-lane index: lane {@code k} is
   * {@code table[index[k]]}. It is the node an exact port of a library that reads constants by
   * a lane's own bits needs (Intel's {@code tanh}, {@code cbrt}, {@code sin}, {@code cos}: two
   * to twenty lookups a lane, VARKA-771 3.3). The table is part of the node, as
   * {@link InRanges}' bounds are, held as the raw bits of its doubles so that two tables are
   * equal exactly when every bit is, a NaN payload and a negative zero included, and so that a
   * shape key separates two kernels that differ in one entry; a long read is the same table read
   * through a {@link ReinterpretLane}. The class holds it in a static field, filled in its
   * class initialiser.
   *
   * <p><b>The index is in range or the node cannot be built.</b> It is an {@code INT} lane value
   * (a {@code BIGINT} index goes through a {@link NarrowLane}), and one of two forms proves it
   * inside {@code [0, table.size())} on every lane, null and padding lanes included: a
   * {@link NarrowLane} to {@code INT} over a {@link BitOp} {@code AND} with a {@link WordConst}
   * of that range, which is in range whatever the lane holds, so the lowering adds no check; or
   * a {@link GuardedRange} of mode {@code FAIL} inside that range, which declines the batch where
   * a <i>live</i> lane is outside it. A dead lane of the second form may hold anything, and
   * both lowerings read every lane, so the lowering clamps the index into the table first (a
   * lane's value there is no value anyone reads); a guard bounds that does not fit the table is
   * refused here.
   *
   * <p>The emitter lowers it either way, by {@link VarkaEmitOptions#tableLookup}: the Vector
   * API's gather, {@code DoubleVector.fromArray} with an index map, whose map is an {@code int[]},
   * so the index vector is spilled to an array first; or one scalar load a lane, unrolled over the
   * baked lane count. The answers are the table's entries, so the forms are bit-identical. Valid
   * where the index is.
   */
  record TableLookup(VarkaVectorIR index, List<Long> table, int hash) implements VarkaVectorIR {
    /** The most entries one table holds, so that its initialiser fits a method's budget. */
    public static final int MAX_ENTRIES = 960;

    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public TableLookup {
      if (index.laneType() != LaneType.INT) {
        throw VarkaErrors.illegalArgument("a table lookup takes an INT index, not "
            + index.laneType() + ", from a " + index.getClass().getSimpleName());
      }
      table = List.copyOf(table);
      if (table.isEmpty() || table.size() > MAX_ENTRIES) {
        throw VarkaErrors.illegalArgument("a lookup table holds 1 to " + MAX_ENTRIES
            + " entries, not " + table.size());
      }
      if (!inRange(index, table.size())) {
        throw VarkaErrors.illegalArgument("a table lookup of " + table.size() + " entries needs"
            + " an index that stays inside it: a narrowed AND with a constant of [0, "
            + (table.size() - 1) + "], or a FAIL guard inside that range, not a "
            + index.getClass().getSimpleName());
      }
      hash = hashOf(index, table);
    }

    public TableLookup(VarkaVectorIR index, List<Long> table) { this(index, table, 0); }
    @Override public int hashCode() { return hash; }

    /** A lookup in {@code values}, each held as its raw bits. */
    public static TableLookup of(VarkaVectorIR index, double... values) {
      List<Long> bits = new java.util.ArrayList<>(values.length);
      for (double v : values) {
        bits.add(Double.doubleToRawLongBits(v));
      }
      return new TableLookup(index, bits);
    }

    /** Entry {@code i} as a double. */
    public double entry(int i) {
      return Double.longBitsToDouble(table.get(i));
    }

    /**
     * Whether the index is in range on every lane without a check: the narrowed AND form. The
     * other form needs the lowering to clamp the dead lanes.
     */
    public boolean indexIsTotal() {
      return totalIndex(index, table.size());
    }

    private static boolean inRange(VarkaVectorIR index, int size) {
      return totalIndex(index, size)
          || (index instanceof GuardedRange g && g.mode() == Overflow.FAIL && g.lo() >= 0
              && g.hi() < size);
    }

    private static boolean totalIndex(VarkaVectorIR index, int size) {
      if (!(index instanceof NarrowLane n) || n.target() != LaneType.INT
          || !(n.child() instanceof BitOp b) || b.op() != BitOpKind.AND) {
        return false;
      }
      return (b.left() instanceof WordConst l && l.value() >= 0 && l.value() < size)
          || (b.right() instanceof WordConst r && r.value() >= 0 && r.value() < size);
    }

    /** The table as {@code hex,hex,...}, for the canonical form: every bit of every entry. */
    String renderTable() {
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < table.size(); i++) {
        if (i > 0) {
          out.append(',');
        }
        out.append(Long.toHexString(table.get(i)));
      }
      return out.toString();
    }

    @Override
    public VarkaNodeProps props() {
      // The spill, the gather and the clamp: a few lane calls, and a node that is valid where
      // its index is.
      return new VarkaNodeProps(NEVER, false, STRICT, indexIsTotal() ? 2 : 4,
          getClass().getSimpleName() + (indexIsTotal() ? "/total" : "/clamped"),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Java's floating remainder {@code dividend % divisor} over the double lane, Spark's
   * {@code %}, {@code mod} and {@code try_mod} and each step of its {@code pmod}: the truncating
   * remainder, exact, with the dividend's sign, a zero result included; NaN for a NaN operand or
   * an infinite dividend; a finite dividend over an infinite divisor is the dividend (JLS
   * 15.17.3). The lowering ({@code VarkaFloatRemainderLowering}) is one floor of the quotient's
   * magnitude and one FMA, exact while {@code |dividend / divisor| < 2^53}; a batch holding a
   * live lane past that, a finite dividend over a non-zero divisor, declines
   * ({@code Analysis.Refusal.REMAINDER_BAND}). A zero divisor's lane answers NaN here: Spark's
   * zero test, which nulls it or raises, is the compiler's, around the node. Its NaN answers are
   * computed ones, compared by NaN-ness. Null-intolerant: the validity is the operands' AND.
   */
  record FloatRemainder(VarkaVectorIR dividend, VarkaVectorIR divisor, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public FloatRemainder {
      requireSameLane("a floating remainder", dividend, divisor);
      if (dividend.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument("a floating remainder takes double operands, not "
            + dividend.laneType() + ", from a " + dividend.getClass().getSimpleName());
      }
      hash = hashOf(dividend, divisor);
    }

    public FloatRemainder(VarkaVectorIR dividend, VarkaVectorIR divisor) {
      this(dividend, divisor, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // VarkaFloatRemainderLowering.WEIGHT's lane calls: two magnitudes, the division, the
      // floor's rint (two calls), step and blend, the FMA's negation and FMA, the correction's
      // compare, add and blend, the sign's reinterpretations, AND and OR, the small dividend's
      // compare and blend, and the band's three compares. Null where either operand is.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaFloatRemainderLowering.WEIGHT,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * {@code fn(left, right)} over two {@code DOUBLE} operands, a per-lane call of the scalar
   * {@code (DD)D} method Spark's generated code names ({@link MathFn#binary}): Spark's
   * {@code pow(x, y)} ({@code StrictMath}) and {@code atan2(y, x)} ({@code Math}), operands in
   * Spark's order. Null-intolerant: the validity is the AND of the operands', and no input nulls
   * a lane ({@code pow(-1.0, 0.5)} is a NaN, not a null).
   */
  record MathBinary(MathFn fn, VarkaVectorIR left, VarkaVectorIR right, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public MathBinary {
      if (!fn.binary()) {
        throw VarkaErrors.illegalArgument(fn + " takes one operand, a MathUnary's");
      }
      if (left.laneType() != LaneType.DOUBLE || right.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument(fn + " takes DOUBLE operands, as Spark's function "
            + "does, not " + left.laneType() + " and " + right.laneType());
      }
      hash = hashOf(fn, left, right);
    }

    public MathBinary(MathFn fn, VarkaVectorIR left, VarkaVectorIR right) {
      this(fn, left, right, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Two extracts and an insert a lane, at most eight double lanes at 512 bits; the scalar
      // calls between them are no vector op.
      return new VarkaNodeProps(NEVER, false, STRICT, 24,
          getClass().getSimpleName() + '/' + fn + '/' + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@code DOUBLE} vector whose rare lanes a per-lane call finishes: a lane where
   * {@code vector} is null is null; a valid lane of {@code vector} where {@code rare} is known
   * true is {@code fn(left[k], right[k])}, the call {@link MathBinary} makes, or {@code
   * fn(left[k])}, the call {@link MathUnary} makes, for a one-operand {@code fn}; every other
   * lane is {@code vector}'s. Its validity is the vector's, so no precondition ties {@code rare}'s
   * operands to {@code left} and {@code right}: the lowering ANDs the known-true word with the
   * vector's, and a lane whose vector is null is never called. The node exists so that the call
   * is made only on the rare lanes, which an {@link IfElse} over a {@link MathBinary} arm would
   * not say: every reader of the IR (the reference evaluator, the range analysis, the SMT walk)
   * then sees that meaning. {@code fn} takes two operands; {@code vector}, {@code left} and
   * {@code right} are {@code DOUBLE}; {@code rare} is read at the {@code DOUBLE} lane.
   *
   * <p>A one-operand {@code fn} holds its one operand in both {@code left} and {@code right}
   * ({@link #unary}), so every reader of the node sees the same four children. This is the
   * shape dispatch of a port (VARKA-760): {@code vector} is the port's ordinary body, computed
   * in every lane, and {@code rare} the lanes it is not valid on, which the call answers.
   */
  record MathFinish(MathFn fn, Cond rare, VarkaVectorIR vector, VarkaVectorIR left,
      VarkaVectorIR right, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public MathFinish {
      if (!fn.binary() && !left.equals(right)) {
        throw VarkaErrors.illegalArgument(fn + " takes one operand: a finish holds it as both "
            + "its left and its right");
      }
      if (!fn.laneCall()) {
        throw VarkaErrors.illegalArgument(fn + " is a lanewise operator, which no call finishes");
      }
      if (vector.laneType() != LaneType.DOUBLE || left.laneType() != LaneType.DOUBLE
          || right.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument(fn + " takes DOUBLE operands, as Spark's function "
            + "does, not " + left.laneType() + " and " + right.laneType() + ", and a DOUBLE "
            + "vector, not " + vector.laneType());
      }
      if (rare.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument(
            "a finish's condition is read at the DOUBLE lane, not " + rare.laneType());
      }
      hash = hashOf(fn, rare, vector, left, right);
    }

    /** A finish by the one-operand {@code fn}: its operand is both left and right. */
    public static MathFinish unary(MathFn fn, Cond rare, VarkaVectorIR vector,
        VarkaVectorIR operand) {
      return new MathFinish(fn, rare, vector, operand, operand);
    }

    public MathFinish(MathFn fn, Cond rare, VarkaVectorIR vector, VarkaVectorIR left,
        VarkaVectorIR right) {
      this(fn, rare, vector, left, right, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Two extracts and an insert a lane, as a call's; the test of each lane's bit is a scalar
      // long op, which the weights do not count (the budget suite's measure). Its word is the
      // vector's: the finish calls only where the vector is valid.
      return new VarkaNodeProps(NEVER, false, new Validity.Operand(0), 24,
          getClass().getSimpleName() + '/' + fn + '/' + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A rounding of a double to an integral value ({@code VARKA-344}). {@code RINT} answers the
   * nearest integer-valued double ({@code Spark's rint}), and {@code FLOOR} and {@code CEIL} the
   * integer at or below and at or above the operand as a {@code LONG}, Spark's {@code floor} and
   * {@code ceil} to {@code BIGINT}: Java's {@code (long)} of the integral double, so a NaN is 0
   * in every mode and an infinity saturates. The vector API has no rounding operator on any host,
   * so the emitter builds it from IEEE additions (the 2^52 construction of
   * {@code VarkaRoundingLowering}), exact for every input.
   *
   * <p>{@code result} is the node's own lane: {@code DOUBLE} for {@code RINT} and {@code LONG}
   * for {@code FLOOR} and {@code CEIL}. It is a component, so the constructor refuses a pair no
   * function reads. Null-intolerant: the validity is the child's. A discrete consumer of a
   * contracted child (row 345's question 2) is a decline that row owns.
   */
  record RoundToIntegral(RoundMode mode, VarkaVectorIR child, LaneType result, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public RoundToIntegral {
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(result, "result");
      if (child.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument("a rounding takes a double child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (mode == RoundMode.RINT ? result != LaneType.DOUBLE : result != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a " + mode + " rounding answers "
            + (mode == RoundMode.RINT ? "a double" : "a long") + ", not a " + result);
      }
      hash = hashOf(mode, child, result);
    }

    /** {@code rint}'s form: the nearest integer, as a double. */
    public RoundToIntegral(RoundMode mode, VarkaVectorIR child) {
      this(mode, child, LaneType.DOUBLE, 0);
    }

    public RoundToIntegral(RoundMode mode, VarkaVectorIR child, LaneType result) {
      this(mode, child, result, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The rint construction: the absolute value, the add and subtract of 2^52, the sign's
      // AND and OR, the compare against 2^52 and the blend, and three reinterpretations, which
      // the budget counts as calls though they emit no instruction; then the NaN's compare and
      // blend, where the operand can hold a NaN other than the canonical one. A floor or a
      // ceiling adds the correction's compare and blend and the conversion to the long, which
      // the budget weighs per arm in VarkaEmitBudget.weightOf.
      return new VarkaNodeProps(NEVER, false, STRICT,
          result == LaneType.DOUBLE
              ? (VarkaRoundingLowering.mayHoldOtherNaN(this) ? 12 : 10)
              : 14,
          getClass().getSimpleName() + '/' + mode + '/' + result, FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code round}, {@code bround} or {@code truncate} of a double at a scale from 0 to
   * 22: the double's shortest decimal ({@code BigDecimal.valueOf}) rounded to {@code scale}
   * places by {@code mode}, as a double, NaN and the infinities returned as they are and a zero
   * result always {@code +0.0}, since a {@code BigDecimal} has no negative zero. The lowering
   * ({@code VarkaScaleRoundingLowering}) computes it exactly by IEEE operations below a bound per
   * scale, answers the operand from a second bound up, and declines a batch holding a
   * non-integral value between them, the band whose shortest decimal no lane selects
   * ({@code Analysis.Refusal.ROUNDING_BAND}). Null-intolerant: the validity is the child's.
   *
   * <p>With {@link ScaleOut#UNSCALED} it is the unscaled value of Spark's
   * {@code CAST(d AS DECIMAL(precision, scale))}, {@code HALF_UP} of the same decimal times
   * {@code 10^scale} with {@code d}'s sign, on the long lane. A lane whose answer would not fit,
   * {@code |d| >= 10^(precision - scale)}, and NaN and the infinities, which Spark answers null
   * in every mode, take the value {@code 10^precision}, outside every guard of the target's
   * digits; a rounding that carries into {@code 10^precision} reaches the same guard by its own
   * value. The node nulls and raises nothing itself: the compiler puts the target's guard over
   * it. Its band is the non-integral values from the scale's lower bound to
   * {@code 10^(precision - scale)}, and every value from {@code 2^52} to there.
   * {@code precision} is 0 for a {@link ScaleOut#DOUBLE} answer.
   */
  record RoundToScale(ScaleMode mode, int scale, VarkaVectorIR child, ScaleOut out,
      int precision, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public RoundToScale {
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(out, "out");
      if (child.laneType() != LaneType.DOUBLE) {
        throw VarkaErrors.illegalArgument("a rounding to a scale takes a double child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (scale < 0 || scale > MAX_SCALE) {
        throw VarkaErrors.illegalArgument("a rounding scale outside [0, " + MAX_SCALE + "]: "
            + scale);
      }
      if (out == ScaleOut.DOUBLE && precision != 0) {
        throw VarkaErrors.illegalArgument("a double answer has no precision: " + precision);
      }
      if (out == ScaleOut.UNSCALED && (mode != ScaleMode.HALF_UP || precision < 1
          || precision > MAX_PRECISION || scale > precision)) {
        throw VarkaErrors.illegalArgument("an unscaled answer is HALF_UP into a DECIMAL(p, s) "
            + "with s <= p <= " + MAX_PRECISION + ", not " + mode + " into (" + precision + ", "
            + scale + ")");
      }
      hash = hashOf(mode, scale, child, out, precision);
    }

    /** The largest scale: {@code 10^22} is the largest power of ten exact as a double. */
    public static final int MAX_SCALE = 22;

    /** The widest decimal an unscaled answer serves, the long lane's 18 digits. */
    public static final int MAX_PRECISION = 18;

    /** A {@link ScaleOut#DOUBLE} answer, which has no precision. */
    public RoundToScale(ScaleMode mode, int scale, VarkaVectorIR child, ScaleOut out) {
      this(mode, scale, child, out, 0, 0);
    }

    public RoundToScale(ScaleMode mode, int scale, VarkaVectorIR child, ScaleOut out,
        int precision) {
      this(mode, scale, child, out, precision, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The lane calls VarkaScaleRoundingLowering.weight counts: the magnitude, its mode's tie
      // test, the answer's division, sign, + 0.0 and blend, and, at a scale with a band, the
      // band's compares and rint. A feature per mode and output, and per band: the guard is
      // its own lowering. Null where the child is.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaScaleRoundingLowering.weight(this),
          getClass().getSimpleName() + '/' + mode + '/'
              + (out == ScaleOut.UNSCALED ? out + Integer.toString(precision) : out)
              + (VarkaScaleRoundingLowering.hasBand(this) ? "/band" : ""),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's canonical form of a floating value, {@code NormalizeNaNAndZero}'s and the floating
   * step of {@code hash} and {@code xxhash64}: {@code -0.0} becomes {@code 0.0}, every NaN the
   * lane's canonical NaN ({@code 0x7fc00000} or {@code 0x7ff8000000000000}, the bits
   * {@code floatToIntBits} and {@code doubleToLongBits} answer for any NaN), and every other value
   * stays itself. It is the one canonicalisation in the IR (VARKA-337 2.1): a key a later
   * operator evaluates takes this node from {@code NormalizeNaNAndZero} as Spark puts it there,
   * and no second form is written.
   *
   * <p>The lowering is {@code blend(x + 0.0, NaN, isNaN(x))}: under round-to-nearest the sum of
   * {@code -0.0} and {@code +0.0} is {@code +0.0}, any other non-NaN {@code x} plus zero is
   * {@code x} exactly (the JVM keeps subnormals), and the blend replaces whatever NaN the sum
   * holds. The NaN test reads the operand, not the sum, so the add and the test are independent.
   * Null-intolerant: the validity is the child's.
   *
   * <p>Idempotent by construction: {@link #of} answers its operand when that is already a
   * canonicalisation, so a value canonicalised twice - a hash over a normalised join key - is
   * one node. Build it through {@link #of}.
   */
  record CanonicalFloat(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CanonicalFloat {
      if (!child.laneType().isFloating()) {
        throw VarkaErrors.illegalArgument("a canonicalisation takes a floating child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      if (child instanceof CanonicalFloat) {
        throw VarkaErrors.illegalArgument("a canonicalisation of a canonicalisation: build it "
            + "through CanonicalFloat.of, which answers its operand");
      }
      // The records' formula over the components, as every node's (VarkaVectorIRSharingSuite):
      // like any one-child node it shares its child's hash, and equality tells the two apart.
      hash = hashOf(child);
    }

    public CanonicalFloat(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The canonicalisation: the add of zero, the NaN test and the blend.
      return new VarkaNodeProps(NEVER, false, STRICT, 3,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }

    /** {@code x} canonicalised: {@code x} itself when it already is a canonicalisation. */
    public static VarkaVectorIR of(VarkaVectorIR x) {
      return x instanceof CanonicalFloat ? x : new CanonicalFloat(x);
    }
  }

  /**
   * The bits of a canonical floating value as an integral value of the same width,
   * {@code Float.floatToIntBits} at the {@code FLOAT} lane (an {@code INT} result) and
   * {@code Double.doubleToLongBits} at the {@code DOUBLE} lane (a {@code LONG} one): the word
   * Spark's hash reads for a floating value (VARKA-337 2.2). Over a canonical value the raw bits
   * are those functions' answers, since its only NaN is the one they map every NaN to, so the
   * lowering is a reinterpretation, {@code viewAsIntegralLanes}, which C2 emits as nothing. The
   * constructor takes a {@link CanonicalFloat} child and nothing else, so no caller can read a
   * floating value's bits without Spark's {@code -0.0} and NaN rule. Its validity is the child's.
   */
  record CanonicalBits(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CanonicalBits {
      if (!(child instanceof CanonicalFloat)) {
        throw VarkaErrors.illegalArgument("the bits of a floating value are read from its "
            + "canonicalisation, not from a " + child.getClass().getSimpleName());
      }
      hash = hashOf(child);
    }

    public CanonicalBits(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // A reinterpretation: one lane call, which C2 emits as nothing.
      return new VarkaNodeProps(NEVER, false, STRICT, 1,
          getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }

    /** The integral lane of the same width as the child's. */
    public LaneType lane() {
      return child.laneType() == LaneType.FLOAT ? LaneType.INT : LaneType.LONG;
    }
  }

  /**
   * One step of Spark's {@code hash} or {@code xxhash64} fold: {@code mix} of {@code word} into
   * {@code seed}, both on the mix's lane, Spark's primitive lane by lane with its own constants
   * (VARKA-337 2.2). The compiler folds a hash's children through the steps in Spark's order,
   * the first step's seed the expression's literal seed, and gives each step a word Spark's
   * per-type rule makes: an int, a long, the low or high half of one, or a floating value's
   * {@link CanonicalBits}. A null word is skipped, as Spark skips a null child: its lane answers
   * the seed, so the step's validity is the seed's, and a fold from a literal seed is never
   * null.
   */
  record HashStep(HashMix mix, VarkaVectorIR seed, VarkaVectorIR word, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public HashStep {
      Objects.requireNonNull(mix, "mix");
      if (seed.laneType() != mix.lane() || word.laneType() != mix.lane()) {
        throw VarkaErrors.illegalArgument("a " + mix + " hash step folds a " + mix.lane()
            + " word into a " + mix.lane() + " seed, not a " + word.laneType() + " word into a "
            + seed.laneType() + " seed");
      }
      if (seed instanceof Cond || word instanceof Cond) {
        throw VarkaErrors.illegalArgument("a hash step folds values, not conditions: " + mix);
      }
      hash = hashOf(mix, seed, word);
    }

    public HashStep(HashMix mix, VarkaVectorIR seed, VarkaVectorIR word) {
      this(mix, seed, word, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The lane operations of each step (VARKA-337 2.4), the operand fetches not counted. A
      // null word leaves the hash unchanged, so the word is the seed's alone (operand 0).
      int weight = switch (mix) {
        case MURMUR3_INT, MURMUR3_HIGH -> 17;
        case MURMUR3_LOW -> 8;
        case XXH64_INT -> 15;
        case XXH64_LONG -> 16;
      };
      return new VarkaNodeProps(NEVER, false, new Validity.Operand(0), weight,
          getClass().getSimpleName() + '/' + mix, FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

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

  /** What a {@link CondConst} is: SQL's {@code TRUE}, {@code FALSE} or an unknown boolean. */
  enum Truth { TRUE, FALSE, NULL }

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

  /**
   * SQL's if/else over the {@code cond}'s <i>known-true</i> mask: a lane takes
   * {@code thenNode} where the condition is known true and {@code elseNode} everywhere else,
   * unknown included. Validity follows the chosen branch lane-wise; nothing is ANDed globally.
   */
  record IfElse(Cond cond, VarkaVectorIR thenNode, VarkaVectorIR elseNode, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IfElse {
      requireSameLane("if", thenNode, elseNode, cond);
      hash = hashOf(cond, thenNode, elseNode);
    }

    public IfElse(Cond cond, VarkaVectorIR thenNode, VarkaVectorIR elseNode) {
      this(cond, thenNode, elseNode, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // A blend picks lanes, so reduction modulo a narrow width commutes with it. Its word
      // is a blend by the known-true mask, its own. The weight is the blend, plus the
      // shift pair a narrow pick may reduce with at the int lane.
      return new VarkaNodeProps(PICK, false, OWN, laneType().isNarrow() ? 3 : 1,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * A condition as a value, Spark's {@code CAST(c AS INT)} (or {@code BIGINT} on the long lane):
   * 1 where {@code cond} is known true, 0 where it is known false, and null where it is unknown,
   * so its validity word is {@code kt | kf}. Not {@code IF(c, 1, 0)}, which takes the ELSE arm
   * under an unknown condition and answers 0. The emitted form is a broadcast 0 with 1 added
   * under the known-true mask (`VARKA-460.md` 5). At a narrow lane it is
   * {@code CAST(b AS TINYINT)} or {@code SMALLINT} (VARKA-332): the same two operations at the int
   * lane under the widened arm, and at the narrow lane itself under the native one. A floating
   * lane has no such value.
   */
  record CondValue(Cond cond, LaneType lane, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CondValue {
      if (lane.isFloating()) {
        throw VarkaErrors.illegalArgument("CondValue at the floating lane " + lane);
      }
      if (cond.laneType() != lane) {
        throw VarkaErrors.illegalArgument(
            "CondValue at " + lane + " over a condition at " + cond.laneType());
      }
      hash = hashOf(cond, lane);
    }

    public CondValue(Cond cond, LaneType lane) { this(cond, lane, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The broadcast 0 and the add of 1 under the known-true mask; its word is the
      // condition's known words ORed, a function of the condition's operands' values.
      return new VarkaNodeProps(NEVER, false, OWN, 2, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A condition as a {@code BOOLEAN} output column, a root only (`VARKA-27.md` 2.1): the output
   * is an Arrow {@code BitVector} whose data bit is set where {@code cond} is known true and
   * whose validity bit is set where it is known, true or false, so an unknown row is null, as
   * Spark's three-valued answer has it. Its two bitmaps are the condition's known-true word
   * {@code kt} and the known word {@code kt | kf}, written a lane group or a word at a time as a
   * filter root writes its selection bitmap. It is not a {@link Cond}, so it does not hash like
   * the filter root over the same condition, which writes one bitmap where this writes two; and
   * {@code Analysis} refuses it anywhere but a root. Its lane is its condition's.
   */
  record BoolOutput(Cond cond, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BoolOutput {
      hash = hashOf(cond);
    }

    public BoolOutput(Cond cond) { this(cond, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Its writes are the mask's toLong and two bitmap stores, none a lane call; 1 is
      // the connectives' floor. Its validity is its condition's known word, kt | kf.
      return new VarkaNodeProps(NEVER, false, OWN, 1, getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.COND);
    }
  }

  /**
   * Spark's null-skipping {@code greatest} over two operands: null only where both
   * inputs are null; where one side is null the other's value is taken, so the lane math is a
   * substitute-then-max.
   */
  record Greatest(VarkaVectorIR left, VarkaVectorIR right, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Greatest {
      requireSameLane("greatest", left, right);
      hash = hashOf(left, right);
    }

    public Greatest(VarkaVectorIR left, VarkaVectorIR right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The max, or Spark's floating order and its blend at a floating lane.
      return new VarkaNodeProps(NEVER, false, SKIPS_NULL,
          laneType().isFloating() ? VarkaEmitBudget.FLOATING_ORDER_WEIGHT : 1,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /** The {@code least} counterpart of {@link Greatest}. */
  record Least(VarkaVectorIR left, VarkaVectorIR right, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Least {
      requireSameLane("least", left, right);
      hash = hashOf(left, right);
    }

    public Least(VarkaVectorIR left, VarkaVectorIR right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The min, or Spark's floating order and its blend at a floating lane.
      return new VarkaNodeProps(NEVER, false, SKIPS_NULL,
          laneType().isFloating() ? VarkaEmitBudget.FLOATING_ORDER_WEIGHT : 1,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code dayofweek}: {@code floorMod(days + 4, 7) + 1}, Sunday = 1 -
   * computed as {@code (floorMod(days, 7) + 4) mod 7 + 1} so the offset can never overflow the
   * int days. An {@code IntegerType} output at the Spark level.
   */
  record DayOfWeek(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfWeek {
      requireInt("dayOfWeek", days);
      hash = hashOf(days);
    }

    public DayOfWeek(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.DAY_OF_WEEK_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code weekday}: {@code floorMod(days + 3, 7)}, Monday = 0. */
  record WeekDay(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WeekDay {
      requireInt("weekDay", days);
      hash = hashOf(days);
    }

    public WeekDay(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.WEEK_DAY_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code extract(DAYOFWEEK_ISO FROM d)} / {@code date_part('DOW_ISO', d)}: Monday 1
   * to Sunday 7, which the analyzer spells {@code Add(WeekDay(d), Literal(1))}. One node rather
   * than a general integer add: the value cannot overflow (a constant one over {@code 0..6}),
   * and integer arithmetic over an output is not supported. The tail is {@link WeekDay}'s
   * plus one lanewise add, the same op that separates {@link DayOfWeek} from {@link WeekDay}.
   */
  record DayOfWeekIso(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfWeekIso {
      requireInt("dayOfWeekIso", days);
      hash = hashOf(days);
    }

    public DayOfWeekIso(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.DAY_OF_WEEK_ISO_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code next_day(date, day_of_week)}: the first date strictly later than
   * {@code days} falling on the weekday {@code offset} names. {@code offset} is
   * {@code dayOfWeek - 1}, where {@code dayOfWeek} is the {@code [0, 6]} value
   * ({@code THURSDAY = 0 .. WEDNESDAY = 6}) {@code DateTimeUtils#getDayOfWeekFromString}
   * parses from the weekday argument - so {@code offset} itself ranges over {@code [-1, 5]},
   * not {@code [0, 6]}. A literal weekday resolves at compile time to a {@link LiteralSlot},
   * so one emitted class serves every weekday; a weekday column is a {@link ColumnRef} over
   * the int32 column the evaluator derives from the names before the kernel runs (
   * {@code WeekdayLeaf} ), and the lowering is the same either way, exact for every int
   * {@code offset} since it reproduces Spark's wrapping arithmetic.
   */
  record NextDay(VarkaVectorIR days, VarkaVectorIR offset, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public NextDay {
      requireInt("nextDay", days, offset);
      hash = hashOf(days, offset);
    }

    public NextDay(VarkaVectorIR days, VarkaVectorIR offset) { this(days, offset, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.WEEKDAY, offset, "next_day's weekday"));
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.NEXT_DAY_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * The Thursday of the ISO week {@code days} falls in: {@code d + 3 - weekday0(d)}
   * with a Monday-based weekday, so {@code t} lies in {@code [d - 3, d + 3]} and is the day
   * whose calendar year and ordinal define the ISO week and week-based year. A day-typed
   * producer, not a {@link Chrono} member: it is the child the week tail's prefix runs over,
   * which is why it is a node of its own rather than a step inside {@link WeekOfYear} -
   * {@code Year} over the same node is {@code extract(YEAROFWEEK)}, sharing the
   * prefix. Costs {@code NextDay}'s mod-7 plus four ops.
   */
  record ThursdayOf(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ThursdayOf {
      requireInt("thursdayOf", days);
      hash = hashOf(days);
    }

    public ThursdayOf(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.THURSDAY_OF_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * The civil-from-days extractions, as a sealed family rather than a set the emitter has to
   * recognise by hand. Two of the emitter's decisions key off "is this a calendar node" - the
   * {@code GROUP_BUDGET} weight, and whether a body needs a range-guard accumulator - and
   * before this interface existed both asked an {@code instanceof} chain, which a fifth
   * extraction would have silently answered "no": weight 1 instead of the real one, and no
   * guard at all, publishing wrong dates instead of declining them. Adding a member here
   * makes every exhaustive switch in {@link VarkaLoopEmitter} a compile error until it is
   * handled, which is the same protection {@link Cond} gives the condition nodes.
   */
  sealed interface Chrono extends VarkaVectorIR
      permits Year, Month, DayOfMonth, Quarter, DayOfYear, LastDay,
      TruncDate, TruncDateDynamic, WeekOfYear {}

  /**
   * {@code date +- INTERVAL n MONTH/YEAR} and {@code add_months(date, n)}: month
   * arithmetic over a decomposed date, then Hinnant's {@code days_from_civil} recompose -
   * {@link VarkaChrono#daysFromCivil} is the scalar twin. {@code months} carries the (possibly
   * negative) month count as a {@link LiteralSlot} for a foldable count, or a {@link ColumnRef} for
   * an {@code IntegerType} column - the same widening
   * {@link AddDays#offset} has, with a runtime range guard on the count in place of the
   * literal's compile-time bound. Not a member of {@link Chrono} - it decomposes a date into fields
   * <i>and</i> recomposes one, roughly twice a {@link Chrono} node's cost - but the emitter
   * treats it identically for weighing and guarding, since both concerns are about "does this
   * node run a civil-from-days decomposition", which this one does.
   */
  record AddMonths(VarkaVectorIR days, VarkaVectorIR months, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public AddMonths {
      requireInt("addMonths", days, months);
      hash = hashOf(days, months);
    }

    public AddMonths(VarkaVectorIR days, VarkaVectorIR months) { this(days, months, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.MONTH_COUNT, months, "add_months' month count"));
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.ADD_MONTHS_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code make_date(year, month, day)}: a date built from three int lanes,
   * each a column or a literal. The first node with three value children and the first whose
   * result is null for non-null inputs: an invalid month or day is a null output when
   * {@code failOnError} is false and a declined batch (the row engine raises Spark's error)
   * when it is true, and a year outside {@link VarkaChrono#MAKE_DATE_MIN_YEAR}..
   * {@link VarkaChrono#MAKE_DATE_MAX_YEAR} declines in both modes. The flag is a record
   * component because it selects which code is emitted - two modes are two shapes -
   * on {@link TruncDate}'s precedent. Not a {@link Chrono} member: it recomposes, like
   * {@link AddMonths}, but decomposes nothing.
   */
  record MakeDate(VarkaVectorIR year, VarkaVectorIR month, VarkaVectorIR day, boolean failOnError,
      int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public MakeDate {
      requireInt("makeDate", year, month, day);
      hash = hashOf(year, month, day, failOnError);
    }

    public MakeDate(VarkaVectorIR year, VarkaVectorIR month, VarkaVectorIR day,
        boolean failOnError) {
      this(year, month, day, failOnError, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Its word is computed from the values: an invalid date is null, or fails.
      return new VarkaNodeProps(NEVER, false, OWN, VarkaEmitBudget.MAKE_DATE_WEIGHT,
          getClass().getSimpleName() + (failOnError ? "/ansi" : "/null"), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code year}: the proleptic Gregorian year of a date, as
   * {@code LocalDate#getYear} gives it. An {@code IntegerType} output at the Spark level.
   *
   * <p>The calendar nodes below are unlike every other node here in one way worth naming:
   * each expands to thirty-odd lane ops or more rather than one or two, because there is no
   * vector divide and a civil-from-days decomposition is mostly division. {@link VarkaChrono}
   * holds the arithmetic and the constants; {@link VarkaLoopEmitter} weighs these nodes
   * accordingly when it partitions outputs into loop methods: siblings over one date share a
   * method and run the decomposition once between them, and anything else keeps a
   * calendar node in a method of its own.
   *
   * <p>The sharing is below the node level. Two calendar fields of the same date are two nodes,
   * and the emitter shares the thirty-odd ops in the middle of both their emissions as a
   * fragment keyed on the date, without the IR naming a multi-value node for it.
   */
  record Year(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Year {
      requireInt("year", days);
      hash = hashOf(days);
    }

    public Year(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.YEAR_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code month}, 1-12; see {@link Year} for what the node costs and why. */
  record Month(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Month {
      requireInt("month", days);
      hash = hashOf(days);
    }

    public Month(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.MONTH_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code dayofmonth}, 1-31; see {@link Year}. */
  record DayOfMonth(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfMonth {
      requireInt("dayOfMonth", days);
      hash = hashOf(days);
    }

    public DayOfMonth(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.DAY_OF_MONTH_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code quarter}, 1-4 - the month's own division by three; see {@link Year}. */
  record Quarter(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Quarter {
      requireInt("quarter", days);
      hash = hashOf(days);
    }

    public Quarter(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.QUARTER_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code dayofyear}, 1-365 or 1-366: the January-based day of year, one comparison
   * away from the March-based {@code doy} {@link VarkaChrono} already computes; see
   * {@link Year} for what the node costs and why.
   */
  record DayOfYear(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfYear {
      requireInt("dayOfYear", days);
      hash = hashOf(days);
    }

    public DayOfYear(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.DAY_OF_YEAR_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code last_day}: the last date of the month {@code days} falls in - a
   * {@link org.apache.spark.sql.types.DateType} output, unlike {@link Year}'s three siblings,
   * which all return an int. See {@link Year} for what a chrono node costs and why.
   */
  record LastDay(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public LastDay {
      requireInt("lastDay", days);
      hash = hashOf(days);
    }

    public LastDay(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.LAST_DAY_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code trunc(date, fmt)} at its three date levels: the first day of the
   * year, month or quarter {@code days} falls in - a {@link org.apache.spark.sql.types.DateType}
   * output like {@link LastDay}'s. The level is a record component rather than a literal slot
   * because it selects which code is emitted, not which value is used: two levels are two
   * shapes, and the shape hash must tell them apart. {@link Compare}'s {@link CompareOp} is the
   * precedent. See {@link Year} for what a chrono node costs and why.
   */
  record TruncDate(VarkaVectorIR days, TruncLevel level, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public TruncDate {
      requireInt("truncDate", days);
      hash = hashOf(days, level);
    }

    public TruncDate(VarkaVectorIR days, TruncLevel level) { this(days, level, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      int weight = switch (level) {
        case MONTH -> VarkaEmitBudget.TRUNC_MONTH_WEIGHT;
        case YEAR -> VarkaEmitBudget.TRUNC_YEAR_WEIGHT;
        case QUARTER -> VarkaEmitBudget.TRUNC_QUARTER_WEIGHT;
      };
      return new VarkaNodeProps(NEVER, false, STRICT, weight,
          getClass().getSimpleName() + '/' + level,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code trunc(date, fmt)} with a format <i>column</i>: {@code level} is a
   * {@link ColumnRef} to the int32 column the evaluator derives per batch from the strings
   * ({@code TruncLevelLeaf}), holding {@code DateTimeUtils.parseTruncLevel}'s own code - 6
   * ({@code WEEK}) to 9 ({@code YEAR}) - in every valid lane and a null lane elsewhere. The
   * row picks its period after the fact, so the tail computes all four results off one prefix
   * and one mod-7 and blends on the level: roughly the three literal tails plus the week's,
   * which is why this is a separate node from {@link TruncDate} rather than a fourth level of
   * it, and why a literal format keeps compiling to the literal node. The output's validity
   * is the AND of both inputs', so a null or unrecognised format nulls the row exactly as the
   * row engine's NULL does. A {@link Chrono} member like {@link TruncDate}; its decomposed
   * child is {@code days}.
   */
  record TruncDateDynamic(VarkaVectorIR days, VarkaVectorIR level, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public TruncDateDynamic {
      requireInt("truncDateDynamic", days, level);
      hash = hashOf(days, level);
    }

    public TruncDateDynamic(VarkaVectorIR days, VarkaVectorIR level) { this(days, level, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.TRUNC_LEVEL, level, "trunc's level"));
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.TRUNC_DYNAMIC_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code weekofyear}: the ISO-8601 week of {@code days}, 1 to 53. The
   * lowering is {@code (dayOfYear - 1) / 7 + 1} over the January day of year, which is the
   * ISO week exactly when {@code days} is the Thursday of its week - so the emitter requires
   * the child to be a {@link ThursdayOf}, and the compiler only ever builds the pair
   * {@code WeekOfYear(ThursdayOf(d))}. The node's meaning is the definition, not the
   * lowering: the reference oracle is {@code IsoFields.WEEK_OF_WEEK_BASED_YEAR} of the child's
   * value. See {@link Year} for what a chrono node costs and why.
   */
  record WeekOfYear(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WeekOfYear {
      requireInt("weekOfYear", days);
      hash = hashOf(days);
    }

    public WeekOfYear(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.WEEK_OF_YEAR_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@link RoundToScale}'s answer as its renderings write it: {@code DOUBLE}, or
   * {@code UNSCALED} with the target's precision, which changes the overflow bound.
   */
  private static String scaleOutName(RoundToScale n) {
    return switch (n.out()) {
      case DOUBLE -> n.out().name();
      case UNSCALED -> n.out().name() + n.precision();
    };
  }

  /**
   * A canonical rendering of a node, pinned by hand because the shape hash is
   * derived from it and must be stable across JVMs, restarts and JDK releases - one shape,
   * one {@code VarkaFusedProjection_<hash>} name, everywhere. {@link Record#toString} makes
   * no such promise: its spec fixes only what the string mentions, not the exact format.
   * The switch is exhaustive over the sealed interface, so adding a node type refuses to
   * compile until it renders here; changing an existing rendering changes every committed
   * hash and is caught by the pinned-hash tests in {@code VarkaShapeCacheSuite} - one over a
   * plain chain, one over a key that uses every node type, so no rendering is unguarded.
   *
   * <p>The evaluator's kernel identity points at it as well - already reachable, since
   * an interface member is public - so a fallback warning names the shape the same way the
   * class's own {@link VarkaDebugInfo} does: a log line and the bytes it names agree, and
   * neither rides {@link Record#toString}.
   */
  static String canonical(VarkaVectorIR node) {
    return canonicalWith(node, VarkaVectorIR::canonical);
  }

  /**
   * {@link #canonical}'s one rendering of a node, with {@code kid} giving each child's text: the
   * child's own {@code canonical} for the tree text, a one-character stand-in to measure the
   * node's own part of it ({@link #canonicalLength}). One switch, so the two cannot differ.
   */
  static String canonicalWith(VarkaVectorIR node,
      java.util.function.Function<VarkaVectorIR, String> kid) {
    return switch (node) {
      case ColumnRef n -> "col:" + n.ordinal() + laneTag(n.lane());
      case DecimalColumn n ->
          "dec:" + n.ordinal() + decimalLaneTag(n.lane()) + ":p" + n.precision();
      case DecimalWord n -> wordTag(n);
      case DecimalPair n -> pairTag(n);
      case LiteralSlot n -> "lit:" + n.index() + laneTag(n.lane());
      case WordConst n -> constTag(n);
      case AddDays n -> "(addDays " + kid.apply(n.days()) + " " + kid.apply(n.offset()) + ")";
      case SubDays n -> "(subDays " + kid.apply(n.days()) + " " + kid.apply(n.offset()) + ")";
      case GuardedDay n -> "(guardedDay " + kid.apply(n.days()) + ")";
      case GuardedRange n -> "(guardedRange" + guardTag(n) + " " + kid.apply(n.child()) + " "
          + n.lo() + " " + n.hi() + ")";
      case WidenLane n -> "(widen:" + n.target().name() + " " + kid.apply(n.child()) + ")";
      case ConvertLane n -> (n.portK() ? "(convertK:" : "(convert:")
          + n.target().name() + " " + kid.apply(n.child()) + ")";
      case ReinterpretLane n -> "(bits:" + n.target().name() + " " + kid.apply(n.child())
          + ")";
      case NarrowLane n -> "(narrow:" + n.target().name() + " " + kid.apply(n.child()) + ")";
      case WidenDecimal n -> "(wdec " + kid.apply(n.child()) + ")";
      case InterleaveDecimal n -> "(idec " + kid.apply(n.lo()) + " " + kid.apply(n.hi()) + ")";
      case DateDiff n -> "(dateDiff " + kid.apply(n.end()) + " " + kid.apply(n.start()) + ")";
      case Compare n ->
          "(cmp:" + n.op().name() + " " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case NullSafeEqual n ->
          "(nullSafeEq " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case BoolColumn n -> "bool:" + n.ordinal() + laneTag(n.lane());
      case CondConst n -> "(condConst:" + n.value().name() + laneTag(n.lane()) + ")";
      case NullValue n -> "(null:" + n.lane().name() + ")";
      case BoolCompare n ->
          "(boolCmp:" + n.op().name() + " " + kid.apply(n.left()) + " "
              + kid.apply(n.right()) + ")";
      case CondIf n -> "(condIf " + kid.apply(n.cond()) + " " + kid.apply(n.thenCond()) + " "
          + kid.apply(n.elseCond()) + ")";
      case BoolNullSafeEq n ->
          "(boolNullSafeEq " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case And n -> "(and " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case Or n -> "(or " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case Not n -> "(not " + kid.apply(n.child()) + ")";
      case CrossLane n -> "(cross:" + n.lane().name() + " " + kid.apply(n.child()) + ")";
      case IsNotNull n -> "(isNotNull " + kid.apply(n.child()) + ")";
      case IsNull n -> "(isNull " + kid.apply(n.child()) + ")";
      case InRanges n -> "(inRanges " + kid.apply(n.child()) + " " + n.renderBounds() + ")";
      case IfElse n -> "(if " + kid.apply(n.cond()) + " " + kid.apply(n.thenNode()) + " "
          + kid.apply(n.elseNode()) + ")";
      case CondValue n -> "(condValue " + kid.apply(n.cond()) + ")";
      case BoolOutput n -> "(bool-out " + kid.apply(n.cond()) + ")";
      case Greatest n -> "(greatest " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case Least n -> "(least " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case DayOfWeek n -> "(dayOfWeek " + kid.apply(n.days()) + ")";
      case WeekDay n -> "(weekDay " + kid.apply(n.days()) + ")";
      case DayOfWeekIso n -> "(dayOfWeekIso " + kid.apply(n.days()) + ")";
      case NextDay n -> "(nextDay " + kid.apply(n.days()) + " " + kid.apply(n.offset()) + ")";
      case ThursdayOf n -> "(thursdayOf " + kid.apply(n.days()) + ")";
      case Year n -> "(year " + kid.apply(n.days()) + ")";
      case Month n -> "(month " + kid.apply(n.days()) + ")";
      case DayOfMonth n -> "(dayOfMonth " + kid.apply(n.days()) + ")";
      case Quarter n -> "(quarter " + kid.apply(n.days()) + ")";
      case DayOfYear n -> "(dayOfYear " + kid.apply(n.days()) + ")";
      case LastDay n -> "(lastDay " + kid.apply(n.days()) + ")";
      case TruncDate n -> "(truncDate:" + n.level().name() + " " + kid.apply(n.days()) + ")";
      case TruncDateDynamic n ->
          "(truncDateDynamic " + kid.apply(n.days()) + " " + kid.apply(n.level()) + ")";
      case WeekOfYear n -> "(weekOfYear " + kid.apply(n.days()) + ")";
      case AddMonths n ->
          "(addMonths " + kid.apply(n.days()) + " " + kid.apply(n.months()) + ")";
      case MakeDate n -> "(makeDate:" + (n.failOnError() ? "ANSI" : "NULL") + " "
          + kid.apply(n.year()) + " " + kid.apply(n.month()) + " " + kid.apply(n.day()) + ")";
      case IntArith n -> "(int:" + n.op().name() + ":" + n.mode().name() + " "
          + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case WideMul n -> "(" + mulTag(n) + " " + kid.apply(n.left()) + " "
          + kid.apply(n.right()) + ")";
      case ScaleDown n -> "(" + scaleDownTag(n) + words(n, kid) + ")";
      case PairMul n -> "(" + pairMulTag(n) + " " + kid.apply(n.xLo()) + " " + kid.apply(n.xHi())
          + " " + kid.apply(n.yLo()) + " " + kid.apply(n.yHi()) + ")";
      case IntNeg n -> "(" + (n.abs() ? "abs:" : "neg:") + n.mode().name() + " "
          + kid.apply(n.child()) + ")";
      case ConstDivide n -> "(divc:" + n.divisor() + " " + kid.apply(n.child()) + ")";
      case BoundedDivide n ->
          "(divb:" + n.divisor() + "/" + n.bound() + " " + kid.apply(n.child()) + ")";
      case BitOp n -> "(bit:" + n.op().name() + " " + kid.apply(n.left()) + " "
          + kid.apply(n.right()) + ")";
      case BitCount n -> "(bitCount " + kid.apply(n.child()) + ")";
      case MathUnary n -> "(math:" + n.fn().name() + " " + kid.apply(n.child()) + ")";
      case Fma n -> "(fma " + kid.apply(n.a()) + " " + kid.apply(n.b()) + " "
          + kid.apply(n.c()) + ")";
      case TableLookup n -> "(lookup " + kid.apply(n.index()) + " " + n.renderTable() + ")";
      case FloatRemainder n -> "(frem " + kid.apply(n.dividend()) + " "
          + kid.apply(n.divisor()) + ")";
      case MathBinary n -> "(math2:" + n.fn().name() + " " + kid.apply(n.left()) + " "
          + kid.apply(n.right()) + ")";
      case MathFinish n -> "(finish:" + n.fn().name() + " " + kid.apply(n.vector()) + " "
          + kid.apply(n.rare()) + " " + kid.apply(n.left()) + " " + kid.apply(n.right()) + ")";
      case RoundToIntegral n -> "(round:" + n.mode().name()
          + (n.result() == LaneType.LONG ? ":long" : "") + " " + kid.apply(n.child()) + ")";
      case RoundToScale n -> "(roundScale:" + n.mode().name() + ":" + n.scale() + ":"
          + scaleOutName(n) + " " + kid.apply(n.child()) + ")";
      case CanonicalFloat n -> "(canon " + kid.apply(n.child()) + ")";
      case CanonicalBits n -> "(canonBits " + kid.apply(n.child()) + ")";
      case HashStep n -> "(hash:" + n.mix().name() + " " + kid.apply(n.seed()) + " "
          + kid.apply(n.word()) + ")";
    };
  }

  /**
   * The same vocabulary as {@link #canonical}, rendering one node only: children appear as the
   * numbers {@code lineOf} gives them rather than inlined, for the {@code LineNumberTable} decoding
   * key {@link VarkaDebugInfo} carries, which rendered its nodes
   * through {@link Record#toString} until then - the very format {@link #canonical} exists to
   * avoid depending on, and which no JDK promises.
   *
   * <p>{@link #canonical} is not a drop-in there, because it recurses: every line of the key
   * would carry a whole subtree, repeating each shared node once per parent. Shallow rendering
   * plus the child's line number says the same thing once, and reconstructs the DAG rather than
   * a tree - a shared subexpression is one line that several lines point at, which is exactly
   * what {@code topoOrder} means. A leaf renders identically in both, since it has no children.
   *
   * <p>Pinned the same way and for the same reason as {@link #canonical}: the rendering travels
   * inside the class bytes and is read back by tooling that has no live session, so
   * {@code VarkaEmitterContractSuite} holds a committed line map over every node type. The
   * switch is exhaustive over the sealed interface, so a new node type refuses to compile until
   * it renders here too.
   *
   * @param node the node to render.
   * @param lineOf the line number already assigned to a child node.
   */
  static String canonicalShallow(VarkaVectorIR node, ToIntFunction<VarkaVectorIR> lineOf) {
    return switch (node) {
      case ColumnRef n -> "col:" + n.ordinal() + laneTag(n.lane());
      case DecimalColumn n ->
          "dec:" + n.ordinal() + decimalLaneTag(n.lane()) + ":p" + n.precision();
      case DecimalWord n -> wordTag(n);
      case DecimalPair n -> pairTag(n);
      case LiteralSlot n -> "lit:" + n.index() + laneTag(n.lane());
      case WordConst n -> constTag(n);
      case AddDays n -> "(addDays " + lineOf.applyAsInt(n.days()) + " "
          + lineOf.applyAsInt(n.offset()) + ")";
      case SubDays n -> "(subDays " + lineOf.applyAsInt(n.days()) + " "
          + lineOf.applyAsInt(n.offset()) + ")";
      case GuardedDay n -> "(guardedDay " + lineOf.applyAsInt(n.days()) + ")";
      case GuardedRange n -> "(guardedRange" + guardTag(n) + " " + lineOf.applyAsInt(n.child())
          + " " + n.lo() + " " + n.hi() + ")";
      case WidenLane n -> "(widen:" + n.target().name() + " "
          + lineOf.applyAsInt(n.child()) + ")";
      case NarrowLane n -> "(narrow:" + n.target().name() + " "
          + lineOf.applyAsInt(n.child()) + ")";
      case ConvertLane n -> (n.portK() ? "(convertK:" : "(convert:")
          + n.target().name() + " " + lineOf.applyAsInt(n.child()) + ")";
      case ReinterpretLane n -> "(bits:" + n.target().name() + " "
          + lineOf.applyAsInt(n.child()) + ")";
      case WidenDecimal n -> "(wdec " + lineOf.applyAsInt(n.child()) + ")";
      case InterleaveDecimal n -> "(idec " + lineOf.applyAsInt(n.lo()) + " "
          + lineOf.applyAsInt(n.hi()) + ")";
      case DateDiff n -> "(dateDiff " + lineOf.applyAsInt(n.end()) + " "
          + lineOf.applyAsInt(n.start()) + ")";
      case Compare n -> "(cmp:" + n.op().name() + " " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case NullSafeEqual n -> "(nullSafeEq " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case BoolColumn n -> "bool:" + n.ordinal() + laneTag(n.lane());
      case CondConst n -> "(condConst:" + n.value().name() + laneTag(n.lane()) + ")";
      case NullValue n -> "(null:" + n.lane().name() + ")";
      case BoolCompare n -> "(boolCmp:" + n.op().name() + " " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case CondIf n -> "(condIf " + lineOf.applyAsInt(n.cond()) + " "
          + lineOf.applyAsInt(n.thenCond()) + " " + lineOf.applyAsInt(n.elseCond()) + ")";
      case BoolNullSafeEq n -> "(boolNullSafeEq " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case And n -> "(and " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case Or n -> "(or " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case Not n -> "(not " + lineOf.applyAsInt(n.child()) + ")";
      case CrossLane n -> "(cross:" + n.lane().name() + " "
          + lineOf.applyAsInt(n.child()) + ")";
      case IsNotNull n -> "(isNotNull " + lineOf.applyAsInt(n.child()) + ")";
      case IsNull n -> "(isNull " + lineOf.applyAsInt(n.child()) + ")";
      case InRanges n -> "(inRanges " + lineOf.applyAsInt(n.child()) + " " + n.ranges()
          + " ranges)";
      case IfElse n -> "(if " + lineOf.applyAsInt(n.cond()) + " "
          + lineOf.applyAsInt(n.thenNode()) + " " + lineOf.applyAsInt(n.elseNode()) + ")";
      case CondValue n -> "(condValue " + lineOf.applyAsInt(n.cond()) + ")";
      case BoolOutput n -> "(bool-out " + lineOf.applyAsInt(n.cond()) + ")";
      case Greatest n -> "(greatest " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case Least n -> "(least " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case DayOfWeek n -> "(dayOfWeek " + lineOf.applyAsInt(n.days()) + ")";
      case WeekDay n -> "(weekDay " + lineOf.applyAsInt(n.days()) + ")";
      case DayOfWeekIso n -> "(dayOfWeekIso " + lineOf.applyAsInt(n.days()) + ")";
      case NextDay n -> "(nextDay " + lineOf.applyAsInt(n.days()) + " "
          + lineOf.applyAsInt(n.offset()) + ")";
      case ThursdayOf n -> "(thursdayOf " + lineOf.applyAsInt(n.days()) + ")";
      case Year n -> "(year " + lineOf.applyAsInt(n.days()) + ")";
      case Month n -> "(month " + lineOf.applyAsInt(n.days()) + ")";
      case DayOfMonth n -> "(dayOfMonth " + lineOf.applyAsInt(n.days()) + ")";
      case Quarter n -> "(quarter " + lineOf.applyAsInt(n.days()) + ")";
      case DayOfYear n -> "(dayOfYear " + lineOf.applyAsInt(n.days()) + ")";
      case LastDay n -> "(lastDay " + lineOf.applyAsInt(n.days()) + ")";
      case TruncDate n ->
          "(truncDate:" + n.level().name() + " " + lineOf.applyAsInt(n.days()) + ")";
      case TruncDateDynamic n -> "(truncDateDynamic " + lineOf.applyAsInt(n.days()) + " "
          + lineOf.applyAsInt(n.level()) + ")";
      case WeekOfYear n -> "(weekOfYear " + lineOf.applyAsInt(n.days()) + ")";
      case AddMonths n -> "(addMonths " + lineOf.applyAsInt(n.days()) + " "
          + lineOf.applyAsInt(n.months()) + ")";
      case MakeDate n -> "(makeDate:" + (n.failOnError() ? "ANSI" : "NULL") + " "
          + lineOf.applyAsInt(n.year()) + " " + lineOf.applyAsInt(n.month()) + " "
          + lineOf.applyAsInt(n.day()) + ")";
      case IntArith n -> "(int:" + n.op().name() + ":" + n.mode().name() + " "
          + lineOf.applyAsInt(n.left()) + " " + lineOf.applyAsInt(n.right()) + ")";
      case WideMul n -> "(" + mulTag(n) + " " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case ScaleDown n -> "(" + scaleDownTag(n)
          + words(n, w -> String.valueOf(lineOf.applyAsInt(w))) + ")";
      case PairMul n -> "(" + pairMulTag(n) + " " + lineOf.applyAsInt(n.xLo()) + " "
          + lineOf.applyAsInt(n.xHi()) + " " + lineOf.applyAsInt(n.yLo()) + " "
          + lineOf.applyAsInt(n.yHi()) + ")";
      case IntNeg n -> "(" + (n.abs() ? "abs:" : "neg:") + n.mode().name() + " "
          + lineOf.applyAsInt(n.child()) + ")";
      case ConstDivide n -> "(divc:" + n.divisor() + " " + lineOf.applyAsInt(n.child()) + ")";
      case BoundedDivide n ->
          "(divb:" + n.divisor() + "/" + n.bound() + " " + lineOf.applyAsInt(n.child()) + ")";
      case BitOp n -> "(bit:" + n.op().name() + " " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case BitCount n -> "(bitCount " + lineOf.applyAsInt(n.child()) + ")";
      case MathUnary n -> "(math:" + n.fn().name() + " " + lineOf.applyAsInt(n.child()) + ")";
      case Fma n -> "(fma " + lineOf.applyAsInt(n.a()) + " " + lineOf.applyAsInt(n.b()) + " "
          + lineOf.applyAsInt(n.c()) + ")";
      case TableLookup n -> "(lookup " + lineOf.applyAsInt(n.index()) + " " + n.table().size()
          + " entries)";
      case FloatRemainder n -> "(frem " + lineOf.applyAsInt(n.dividend()) + " "
          + lineOf.applyAsInt(n.divisor()) + ")";
      case MathBinary n -> "(math2:" + n.fn().name() + " " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case MathFinish n -> "(finish:" + n.fn().name() + " " + lineOf.applyAsInt(n.vector()) + " "
          + lineOf.applyAsInt(n.rare()) + " " + lineOf.applyAsInt(n.left()) + " "
          + lineOf.applyAsInt(n.right()) + ")";
      case RoundToIntegral n -> "(round:" + n.mode().name()
          + (n.result() == LaneType.LONG ? ":long" : "") + " "
          + lineOf.applyAsInt(n.child()) + ")";
      case RoundToScale n -> "(roundScale:" + n.mode().name() + ":" + n.scale() + ":"
          + scaleOutName(n) + " " + lineOf.applyAsInt(n.child()) + ")";
      case CanonicalFloat n -> "(canon " + lineOf.applyAsInt(n.child()) + ")";
      case CanonicalBits n -> "(canonBits " + lineOf.applyAsInt(n.child()) + ")";
      case HashStep n -> "(hash:" + n.mix().name() + " " + lineOf.applyAsInt(n.seed()) + " "
          + lineOf.applyAsInt(n.word()) + ")";
    };
  }

  /**
   * The longest tree text {@link #shapeText} keeps: 2^26 characters. Every shape whose tree
   * rendering is shorter keeps it, so the committed shape hashes stay; a longer one, which the
   * old cap of 16 levels could not admit above a fan-out of three and which a deeper cap admits
   * at any fan-out, renders as a DAG ({@link #canonicalDag}). A tree text of 3 to the 16th, the
   * longest an admitted chain of the fan-out-three nodes reached, is 43 million characters.
   */
  long TREE_TEXT_LIMIT = 1L << 26;

  /** The most characters of a rendering a message carries. */
  int BRIEF_LIMIT = 4096;

  /**
   * The longest tree text a reproduction file holds as a tree. The shape hash's limit is sized
   * for a hash; a file is read back by a replay that tokenizes the line, so a longer shape is
   * written as its DAG.
   */
  int FILE_TEXT_LIMIT = 1 << 16;

  /**
   * The length of {@code canonical(node)}, counted once per node and saturating at
   * {@link Long#MAX_VALUE} / 4, so a shared chain a hundred levels deep answers at once where
   * rendering it would not finish. {@link #canonicalWith} renders the node with each child as one
   * character, so its tree length is that rendering's length plus, for each child reference, the
   * child's tree length less the one character.
   */
  static long canonicalLength(VarkaVectorIR node) {
    return canonicalLength(node, new IdentityHashMap<>());
  }

  private static long canonicalLength(VarkaVectorIR node,
      IdentityHashMap<VarkaVectorIR, Long> memo) {
    Long known = memo.get(node);
    if (known != null) {
      return known;
    }
    final long saturated = Long.MAX_VALUE / 4;
    long[] extra = {0L};
    String line = canonicalWith(node, child -> {
      extra[0] = Math.min(saturated, extra[0] + canonicalLength(child, memo) - 1);
      return "0";
    });
    long length = Math.min(saturated, line.length() + extra[0]);
    memo.put(node, length);
    return length;
  }

  /**
   * The text the shape hash is taken over for {@code outputs}: each output's {@link #canonical}
   * tree rendering and a newline where the whole is under {@link #TREE_TEXT_LIMIT}, as it always
   * was, and otherwise the {@link #canonicalDag} of the outputs. A tree text never starts with
   * the DAG's marker, so no two shapes can share a text.
   */
  static String shapeText(List<VarkaVectorIR> outputs) {
    long total = 0;
    for (VarkaVectorIR output : outputs) {
      total = Math.min(Long.MAX_VALUE / 4, total + canonicalLength(output) + 1);
    }
    if (total > TREE_TEXT_LIMIT) {
      return canonicalDag(outputs);
    }
    StringBuilder text = new StringBuilder();
    for (VarkaVectorIR output : outputs) {
      text.append(canonical(output)).append('\n');
    }
    return text.toString();
  }

  /**
   * The DAG rendering of {@code outputs}: one {@code id=line} per distinct node, in the order
   * a node's children precede it, each line its {@link #canonicalWith} rendering with the children
   * as ids, then {@code roots} and the output ids. A node is named once, however many parents and
   * however many equal copies reach it: nodes are numbered by their line, so two equal nodes
   * built as distinct objects, which the lane lifts do, get one id, and two equal shapes always
   * give one text. It starts with {@code dag}, which no tree rendering does. Linear in the
   * distinct nodes, and recursive in the depth, which admission bounds.
   */
  static String canonicalDag(List<VarkaVectorIR> outputs) {
    var idOfObject = new IdentityHashMap<VarkaVectorIR, Integer>();
    var idOfLine = new java.util.HashMap<String, Integer>();
    StringBuilder text = new StringBuilder("dag\n");
    StringBuilder roots = new StringBuilder("roots");
    for (VarkaVectorIR output : outputs) {
      roots.append(' ').append(dagId(output, idOfObject, idOfLine, text));
    }
    return text.append(roots).append('\n').toString();
  }

  private static int dagId(VarkaVectorIR node,
      java.util.Map<VarkaVectorIR, Integer> idOfObject,
      java.util.Map<String, Integer> idOfLine, StringBuilder text) {
    Integer known = idOfObject.get(node);
    if (known != null) {
      return known;
    }
    // canonicalWith, not canonicalShallow: the line carries every field the tree text does, an
    // InRanges node's bounds among them, which the shallow line abbreviates to a count.
    String line = canonicalWith(node,
        child -> String.valueOf(dagId(child, idOfObject, idOfLine, text)));
    Integer id = idOfLine.get(line);
    if (id == null) {
      id = idOfLine.size();
      idOfLine.put(line, id);
      text.append(id).append('=').append(line).append('\n');
    }
    idOfObject.put(node, id);
    return id;
  }

  /**
   * {@link #canonical}'s text where it fits {@link #TREE_TEXT_LIMIT}, which is every shape that
   * ever had a committed hash, and the node's {@link #canonicalDag} where it does not: every
   * field of the node either way, for a reproduction or a debug summary. Only the tree form has a
   * reader ({@code VarkaCanonicalIr}), which reads the DAG form as well (VARKA-630).
   */
  static String canonicalExact(VarkaVectorIR node) {
    return canonicalLength(node) <= TREE_TEXT_LIMIT
        ? canonical(node) : canonicalDag(List.of(node));
  }

  /**
   * A node's rendering on one line, for a file that holds one value to a line: the tree text up
   * to {@link #FILE_TEXT_LIMIT} characters, else its DAG with the lines joined by {@code ;}, which
   * no line of a rendering contains.
   * {@code VarkaCanonicalIr} reads either form back.
   */
  static String canonicalOneLine(VarkaVectorIR node) {
    return canonicalLength(node) <= FILE_TEXT_LIMIT
        ? canonical(node) : canonicalDag(List.of(node)).stripTrailing().replace('\n', ';');
  }

  /**
   * A rendering for a message: {@link #canonical} where it is under {@link #BRIEF_LIMIT}
   * characters, and else the start of the node's DAG with its size, so that an error about a deep
   * shared chain does not build the text the chain's tree would be.
   */
  static String canonicalBrief(VarkaVectorIR node) {
    long length = canonicalLength(node);
    if (length <= BRIEF_LIMIT) {
      return canonical(node);
    }
    String dag = canonicalDag(List.of(node));
    return dag.substring(0, Math.min(dag.length(), 240)) + "... (a tree rendering of "
        + (length >= Long.MAX_VALUE / 4 ? "over 10^18" : String.valueOf(length)) + " characters)";
  }

  /**
   * The deepest node level {@link #boundedToString} prints before an elision marker. It bounds
   * the rendering, not admission: a chain admitted under a raised cap of 128 is printed to this
   * level and then elided, where the record default would print all of it.
   */
  int PRINT_DEPTH_LIMIT = 64;

  /**
   * The most characters {@link #boundedToString} builds before an elision marker. An admitted
   * shape's tree text stays below this; a node reached again costs one marker, not a subtree.
   */
  int PRINT_LENGTH_LIMIT = 8192;

  /**
   * A record's {@code toString}: the shape the default record rendering gives, bounded so a
   * shared or deep node cannot expand it exponentially. Every record of the interface overrides
   * {@code toString} to call this. A node already printed is written {@code <shared SimpleName>},
   * so each object's subtree is printed once however many parents reach it; past
   * {@link #PRINT_DEPTH_LIMIT} or {@link #PRINT_LENGTH_LIMIT} the text ends in {@code ...}. The
   * record default inlines every child, so a node reached k times at each of d levels builds k^d
   * copies - the growth that exhausted a CI test JVM's heap in
   * {@code VarkaCoverageHarnessSuite.ansiForm()} (VARKA-738).
   */
  static String boundedToString(VarkaVectorIR node) {
    StringBuilder out = new StringBuilder();
    renderBounded(node, out, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
    if (out.length() > PRINT_LENGTH_LIMIT) {
      out.setLength(PRINT_LENGTH_LIMIT);
      out.append("...");
    }
    return out.toString();
  }

  private static void renderBounded(VarkaVectorIR node, StringBuilder out,
      Set<VarkaVectorIR> printed, int depth) {
    if (depth > PRINT_DEPTH_LIMIT || out.length() >= PRINT_LENGTH_LIMIT) {
      out.append("...");
      return;
    }
    if (!printed.add(node)) {
      out.append("<shared ").append(node.getClass().getSimpleName()).append('>');
      return;
    }
    out.append(node.getClass().getSimpleName());
    RecordComponent[] components = node.getClass().getRecordComponents();
    if (components == null) {
      // The sealed interface permits records and sealed sub-interfaces over them; a future
      // subtype that is not a record still prints a safe message rather than throwing here.
      out.append("[<not a record>]");
      return;
    }
    out.append('[');
    for (int i = 0; i < components.length; i++) {
      if (out.length() >= PRINT_LENGTH_LIMIT) {
        out.append("...");
        break;
      }
      if (i > 0) {
        out.append(", ");
      }
      out.append(components[i].getName()).append('=');
      Object value;
      try {
        value = components[i].getAccessor().invoke(node);
      } catch (ReflectiveOperationException e) {
        out.append("<unreadable>");
        continue;
      }
      renderComponent(value, out, printed, depth);
    }
    out.append(']');
  }

  private static void renderComponent(Object value, StringBuilder out, Set<VarkaVectorIR> printed,
      int depth) {
    if (value instanceof VarkaVectorIR child) {
      renderBounded(child, out, printed, depth + 1);
    } else if (value instanceof List<?> list) {
      out.append('[');
      for (int i = 0; i < list.size(); i++) {
        if (out.length() >= PRINT_LENGTH_LIMIT) {
          out.append("...");
          break;
        }
        if (i > 0) {
          out.append(", ");
        }
        renderComponent(list.get(i), out, printed, depth);
      }
      out.append(']');
    } else {
      out.append(value);
    }
  }

  /** Whether {@code root}'s subtree contains a member of {@code nodes} (structural equality). */
  static boolean reaches(VarkaVectorIR root, Set<VarkaVectorIR> nodes) {
    if (nodes.contains(root)) {
      return true;
    }
    for (VarkaVectorIR child : childrenOf(root)) {
      if (reaches(child, nodes)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code a} and {@code b} are equal as {@code equals} says, in time linear in the
   * pairs of distinct nodes instead of the paths between them.
   *
   * <p>A record's {@code equals} tries identity first, so a node shared inside one compile is
   * one step; but two equal DAGs that share no object compare a shared node once per path, which
   * at a fan-out of two a level doubles with every level (VARKA-630, measured in
   * {@code results/VARKA-630-shape-key-equals.txt}). This walks the pairs once: a differing class
   * or cached hash ends it at once, the children are compared first, each pair once, and a node is
   * then compared with {@code b} rebuilt over {@code a}'s children, which differs from {@code a}
   * only in what a record holds besides its children. Where a rebuilt node is refused it falls
   * back to the record's own {@code equals}, which is right but may walk every path.
   */
  static boolean sameStructure(VarkaVectorIR a, VarkaVectorIR b) {
    return sameStructure(a, b, new IdentityHashMap<>());
  }

  // The identity test is the point: a node both keys share is one step, as is the memo's.
  @SuppressWarnings("ReferenceEquality")
  private static boolean sameStructure(VarkaVectorIR a, VarkaVectorIR b,
      IdentityHashMap<VarkaVectorIR, Set<VarkaVectorIR>> equalPairs) {
    if (a == b) {
      return true;
    }
    if (a.getClass() != b.getClass() || a.hashCode() != b.hashCode()) {
      return false;
    }
    Set<VarkaVectorIR> known = equalPairs.get(a);
    if (known != null && known.contains(b)) {
      return true;
    }
    VarkaVectorIR[] kidsA = childrenOf(a);
    VarkaVectorIR[] kidsB = childrenOf(b);
    if (kidsA.length != kidsB.length) {
      return false;
    }
    for (int i = 0; i < kidsA.length; i++) {
      if (!sameStructure(kidsA[i], kidsB[i], equalPairs)) {
        return false;
      }
    }
    boolean same;
    try {
      same = kidsA.length == 0 ? a.equals(b) : a.equals(withChildren(b, kidsA));
    } catch (IllegalArgumentException refused) {
      // A constructor refused the rebuild: ask the record, which is right though it may walk
      // every path. The test over every node type pins that no node type is refused.
      same = a.equals(b);
    }
    if (same) {
      equalPairs.computeIfAbsent(a,
          k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(b);
    }
    return same;
  }

  /**
   * A table that makes equal nodes one object: {@link #intern} returns, for a node, the table's
   * node of its structure, with every child interned first, so that two equal subtrees built
   * apart - the same expression in two entries of a projection, or one lowering that builds a
   * subtree twice - become one DAG.
   *
   * <p>A record's {@code equals} on two equal nodes that share no object walks every path
   * between them, which at a fan-out of two a level doubles with every level (the
   * {@link #sameStructure} note, VARKA-630); every hash set the planning walks keep meets such a
   * pair when a node reaches the set a second time from another entry. Interned, the pair is one
   * object and the set's identity test ends it. Each node is visited once and compared once, with
   * children that are already the table's, so a comparison costs the node's own components.
   *
   * <p>One table serves one compile (an entry pass or a predicate pass). It is not rolled back
   * when an entry is declined: it holds every node of every entry the pass classified, those of a
   * declined entry too, and a later entry may share a node object with one. That is harmless,
   * since the nodes are equal by structure, and the table is dropped with the pass. A node a
   * constructor refuses over its interned children stays as it was and is not entered in the
   * table, so a later equal node is not mistaken for it; {@link #refusals} counts them, and a
   * test pins that no node type is refused.
   *
   * <p>The table is keyed by the node's class as well as its record: a one-child node hashes as
   * its child does (the {@code CanonicalFloat} note), so {@code Year(x)}, {@code Month(x)} and
   * {@code x} would share a bucket of the plain table.
   */
  final class Interner {
    private final IdentityHashMap<VarkaVectorIR, VarkaVectorIR> done = new IdentityHashMap<>();
    private final HashMap<Key, VarkaVectorIR> canonical = new HashMap<>();
    private int refusals;

    /** A node with its class, so that nodes that hash alike but differ in kind do not collide. */
    private record Key(Class<?> type, VarkaVectorIR node) {
    }

    /** How many nodes a constructor refused to rebuild over interned children. */
    int refusals() {
      return refusals;
    }

    // The identity test is the point: a child the table already holds is unchanged.
    @SuppressWarnings("ReferenceEquality")
    public VarkaVectorIR intern(VarkaVectorIR node) {
      VarkaVectorIR known = done.get(node);
      if (known != null) {
        return known;
      }
      VarkaVectorIR[] kids = childrenOf(node);
      VarkaVectorIR rebuilt = node;
      boolean refusedRebuild = false;
      if (kids.length > 0) {
        boolean changed = false;
        for (int i = 0; i < kids.length; i++) {
          VarkaVectorIR kid = intern(kids[i]);
          changed |= kid != kids[i];
          kids[i] = kid;
        }
        if (changed) {
          try {
            rebuilt = withChildren(node, kids);
          } catch (IllegalArgumentException refused) {
            rebuilt = node;
            refusedRebuild = true;
            refusals++;
          }
        }
      }
      VarkaVectorIR result = rebuilt;
      if (!refusedRebuild) {
        result = canonical.computeIfAbsent(new Key(rebuilt.getClass(), rebuilt), k -> k.node());
      }
      done.put(node, result);
      return result;
    }
  }

  /** {@link #sameStructure} over two lists of the same length, in order. */
  static boolean sameStructure(List<VarkaVectorIR> a, List<VarkaVectorIR> b) {
    if (a.size() != b.size()) {
      return false;
    }
    var equalPairs = new IdentityHashMap<VarkaVectorIR, Set<VarkaVectorIR>>();
    for (int i = 0; i < a.size(); i++) {
      if (!sameStructure(a.get(i), b.get(i), equalPairs)) {
        return false;
      }
    }
    return true;
  }

  /** {@code node}'s children, in the order its record declares them; a leaf has none. */

  static VarkaVectorIR[] childrenOf(VarkaVectorIR node) {
    return switch (node) {
      case ColumnRef c -> new VarkaVectorIR[0];
      case DecimalColumn c -> new VarkaVectorIR[0];
      case DecimalWord c -> new VarkaVectorIR[0];
      case DecimalPair c -> new VarkaVectorIR[0];
      case LiteralSlot l -> new VarkaVectorIR[0];
      case WordConst w -> new VarkaVectorIR[0];
      case AddDays n -> new VarkaVectorIR[] {n.days(), n.offset()};
      case SubDays n -> new VarkaVectorIR[] {n.days(), n.offset()};
      case GuardedDay n -> new VarkaVectorIR[] {n.days()};
      case GuardedRange n -> new VarkaVectorIR[] {n.child()};
      case WidenLane n -> new VarkaVectorIR[] {n.child()};
      case ConvertLane n -> new VarkaVectorIR[] {n.child()};
      case ReinterpretLane n -> new VarkaVectorIR[] {n.child()};
      case NarrowLane n -> new VarkaVectorIR[] {n.child()};
      case WidenDecimal n -> new VarkaVectorIR[] {n.child()};
      case InterleaveDecimal n -> new VarkaVectorIR[] {n.lo(), n.hi()};
      case DateDiff n -> new VarkaVectorIR[] {n.end(), n.start()};
      case DayOfWeek n -> new VarkaVectorIR[] {n.days()};
      case WeekDay n -> new VarkaVectorIR[] {n.days()};
      case DayOfWeekIso n -> new VarkaVectorIR[] {n.days()};
      case NextDay n -> new VarkaVectorIR[] {n.days(), n.offset()};
      case ThursdayOf n -> new VarkaVectorIR[] {n.days()};
      case Year n -> new VarkaVectorIR[] {n.days()};
      case Month n -> new VarkaVectorIR[] {n.days()};
      case DayOfMonth n -> new VarkaVectorIR[] {n.days()};
      case Quarter n -> new VarkaVectorIR[] {n.days()};
      case DayOfYear n -> new VarkaVectorIR[] {n.days()};
      case LastDay n -> new VarkaVectorIR[] {n.days()};
      case TruncDate n -> new VarkaVectorIR[] {n.days()};
      case TruncDateDynamic n -> new VarkaVectorIR[] {n.days(), n.level()};
      case WeekOfYear n -> new VarkaVectorIR[] {n.days()};
      case AddMonths n -> new VarkaVectorIR[] {n.days(), n.months()};
      case MakeDate n -> new VarkaVectorIR[] {n.year(), n.month(), n.day()};
      case Greatest n -> new VarkaVectorIR[] {n.left(), n.right()};
      case Least n -> new VarkaVectorIR[] {n.left(), n.right()};
      case IfElse n -> new VarkaVectorIR[] {n.cond(), n.thenNode(), n.elseNode()};
      case CondValue n -> new VarkaVectorIR[] {n.cond()};
      case BoolOutput n -> new VarkaVectorIR[] {n.cond()};
      case Compare n -> new VarkaVectorIR[] {n.left(), n.right()};
      case NullSafeEqual n -> new VarkaVectorIR[] {n.left(), n.right()};
      case BoolColumn n -> new VarkaVectorIR[0];
      case CondConst n -> new VarkaVectorIR[0];
      case NullValue n -> new VarkaVectorIR[0];
      case BoolCompare n -> new VarkaVectorIR[] {n.left(), n.right()};
      case CondIf n -> new VarkaVectorIR[] {n.cond(), n.thenCond(), n.elseCond()};
      case BoolNullSafeEq n -> new VarkaVectorIR[] {n.left(), n.right()};
      case And n -> new VarkaVectorIR[] {n.left(), n.right()};
      case Or n -> new VarkaVectorIR[] {n.left(), n.right()};
      case Not n -> new VarkaVectorIR[] {n.child()};
      case CrossLane n -> new VarkaVectorIR[] {n.child()};
      case IsNotNull n -> new VarkaVectorIR[] {n.child()};
      case IsNull n -> new VarkaVectorIR[] {n.child()};
      case InRanges n -> new VarkaVectorIR[] {n.child()};
      case IntArith n -> new VarkaVectorIR[] {n.left(), n.right()};
      case WideMul n -> new VarkaVectorIR[] {n.left(), n.right()};
      case ScaleDown n -> n.magnitude().toArray(new VarkaVectorIR[0]);
      case PairMul n -> new VarkaVectorIR[] {n.xLo(), n.xHi(), n.yLo(), n.yHi()};
      case IntNeg n -> new VarkaVectorIR[] {n.child()};
      case ConstDivide n -> new VarkaVectorIR[] {n.child()};
      case BoundedDivide n -> new VarkaVectorIR[] {n.child()};
      case BitOp n -> new VarkaVectorIR[] {n.left(), n.right()};
      case BitCount n -> new VarkaVectorIR[] {n.child()};
      case MathUnary n -> new VarkaVectorIR[] {n.child()};
      case Fma n -> new VarkaVectorIR[] {n.a(), n.b(), n.c()};
      case TableLookup n -> new VarkaVectorIR[] {n.index()};
      case FloatRemainder n -> new VarkaVectorIR[] {n.dividend(), n.divisor()};
      case MathBinary n -> new VarkaVectorIR[] {n.left(), n.right()};
      case MathFinish n ->
          new VarkaVectorIR[] {n.vector(), n.rare(), n.left(), n.right()};
      case RoundToIntegral n -> new VarkaVectorIR[] {n.child()};
      case RoundToScale n -> new VarkaVectorIR[] {n.child()};
      case CanonicalFloat n -> new VarkaVectorIR[] {n.child()};
      case CanonicalBits n -> new VarkaVectorIR[] {n.child()};
      case HashStep n -> new VarkaVectorIR[] {n.seed(), n.word()};
    };
  }

  /**
   * {@code node} rebuilt over {@code children}, in the order {@link #childrenOf} lists them, with
   * every other field kept: the inverse of {@link #childrenOf}, which a shrinker uses to put a
   * smaller subtree in a node's place. A leaf takes none.
   *
   * <p>The constructors check what they always check, so a tree that does not type - a calendar
   * node over a long, a value where a condition goes - is refused with an
   * {@code IllegalArgumentException}, which is how a caller learns a replacement is not
   * well typed. What is kept is the node's own claim about its operands (a division's bound, a
   * guard's range), which the new children may not honour; that is the caller's to check. The
   * switch is exhaustive over the sealed interface, so a new node type refuses to compile until
   * it says how it is rebuilt.
   */
  static VarkaVectorIR withChildren(VarkaVectorIR node, VarkaVectorIR... children) {
    int expected = childrenOf(node).length;
    if (children.length != expected) {
      throw VarkaErrors.illegalArgument(node.getClass().getSimpleName() + " has " + expected
          + " children, not " + children.length);
    }
    return switch (node) {
      case ColumnRef n -> n;
      case DecimalColumn n -> n;
      case DecimalWord n -> n;
      case DecimalPair n -> n;
      case LiteralSlot n -> n;
      case WordConst n -> n;
      case AddDays n -> new AddDays(children[0], children[1]);
      case SubDays n -> new SubDays(children[0], children[1]);
      case GuardedDay n -> new GuardedDay(children[0]);
      case GuardedRange n -> new GuardedRange(children[0], n.lo(), n.hi(), n.mode());
      case WidenLane n -> new WidenLane(children[0], n.target());
      case ConvertLane n -> new ConvertLane(children[0], n.target(), n.portK());
      case ReinterpretLane n -> new ReinterpretLane(children[0], n.target());
      case NarrowLane n -> new NarrowLane(children[0], n.target());
      case WidenDecimal n -> new WidenDecimal(children[0]);
      case InterleaveDecimal n -> new InterleaveDecimal(children[0], children[1]);
      case DateDiff n -> new DateDiff(children[0], children[1]);
      case DayOfWeek n -> new DayOfWeek(children[0]);
      case WeekDay n -> new WeekDay(children[0]);
      case DayOfWeekIso n -> new DayOfWeekIso(children[0]);
      case NextDay n -> new NextDay(children[0], children[1]);
      case ThursdayOf n -> new ThursdayOf(children[0]);
      case Year n -> new Year(children[0]);
      case Month n -> new Month(children[0]);
      case DayOfMonth n -> new DayOfMonth(children[0]);
      case Quarter n -> new Quarter(children[0]);
      case DayOfYear n -> new DayOfYear(children[0]);
      case LastDay n -> new LastDay(children[0]);
      case TruncDate n -> new TruncDate(children[0], n.level());
      case TruncDateDynamic n -> new TruncDateDynamic(children[0], children[1]);
      case WeekOfYear n -> new WeekOfYear(children[0]);
      case AddMonths n -> new AddMonths(children[0], children[1]);
      case MakeDate n -> new MakeDate(children[0], children[1], children[2], n.failOnError());
      case Greatest n -> new Greatest(children[0], children[1]);
      case Least n -> new Least(children[0], children[1]);
      case IfElse n -> new IfElse(asCond(children[0]), children[1], children[2]);
      case CondValue n -> new CondValue(asCond(children[0]), n.lane());
      case BoolOutput n -> new BoolOutput(asCond(children[0]));
      case Compare n -> new Compare(n.op(), children[0], children[1]);
      case NullSafeEqual n -> new NullSafeEqual(children[0], children[1]);
      case BoolColumn n -> n;
      case CondConst n -> n;
      case NullValue n -> n;
      case BoolCompare n -> new BoolCompare(n.op(), asCond(children[0]), asCond(children[1]));
      case CondIf n -> new CondIf(asCond(children[0]), asCond(children[1]), asCond(children[2]));
      case BoolNullSafeEq n -> new BoolNullSafeEq(asCond(children[0]), asCond(children[1]));
      case And n -> new And(asCond(children[0]), asCond(children[1]));
      case Or n -> new Or(asCond(children[0]), asCond(children[1]));
      case Not n -> new Not(asCond(children[0]));
      case CrossLane n -> new CrossLane(asCond(children[0]), n.lane());
      case IsNotNull n -> new IsNotNull(children[0]);
      case IsNull n -> new IsNull(children[0]);
      case InRanges n -> new InRanges(children[0], n.bounds());
      case IntArith n -> new IntArith(n.op(), n.mode(), children[0], children[1]);
      case WideMul n -> new WideMul(children[0], children[1], n.word(), n.rightOneLimb());
      case ScaleDown n -> new ScaleDown(List.of(children), n.k(), n.bound(), n.round(), n.word());
      case PairMul n -> new PairMul(children[0], children[1], children[2], children[3],
          n.words(), n.word(), n.rightLong(), n.sign());
      case IntNeg n -> new IntNeg(n.mode(), children[0], n.abs());
      case ConstDivide n -> new ConstDivide(children[0], n.divisor(), n.dividendBound());
      case BoundedDivide n -> new BoundedDivide(
          children[0], n.divisor(), n.bound(), n.multiplier(), n.shift());
      case BitOp n -> new BitOp(n.op(), children[0], children[1]);
      case BitCount n -> new BitCount(children[0]);
      case MathUnary n -> new MathUnary(n.fn(), children[0]);
      case Fma n -> new Fma(children[0], children[1], children[2]);
      case TableLookup n -> new TableLookup(children[0], n.table());
      case FloatRemainder n -> new FloatRemainder(children[0], children[1]);
      case MathBinary n -> new MathBinary(n.fn(), children[0], children[1]);
      case MathFinish n ->
          new MathFinish(n.fn(), asCond(children[1]), children[0], children[2], children[3]);
      case RoundToIntegral n -> new RoundToIntegral(n.mode(), children[0], n.result());
      case RoundToScale n ->
          new RoundToScale(n.mode(), n.scale(), children[0], n.out(), n.precision());
      case CanonicalFloat n -> CanonicalFloat.of(children[0]);
      case CanonicalBits n -> new CanonicalBits(children[0]);
      case HashStep n -> new HashStep(n.mix(), children[0], children[1]);
    };
  }

  private static Cond asCond(VarkaVectorIR node) {
    if (node instanceof Cond cond) {
      return cond;
    }
    throw VarkaErrors.illegalArgument(
        "a condition goes here, not a " + node.getClass().getSimpleName());
  }
}
