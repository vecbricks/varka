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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.OWN;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.GuardedDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The IR's conversion nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaConversionNodes {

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
   * The mode is part of the node's identity, rendered by {@link VarkaVectorIR#canonical}, so a
   * failing and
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

    /**
     * Whether this is {@code checkedIntMultiply=LONG_TREE}'s product: two ints widened and
     * multiplied, under a guard that declines a batch with a product that is no int. A guard that
     * nulls the lane is left out, since a day offset does not carry its null.
     */
    private boolean isCheckedIntProduct() {
      return target == LaneType.INT && child instanceof GuardedRange g
          && g.mode() == Overflow.FAIL && g.lo() == Integer.MIN_VALUE
          && g.hi() == Integer.MAX_VALUE
          && g.child() instanceof VarkaIntNodes.IntArith a && a.op() == IntOp.MUL
          && a.left() instanceof WidenLane x && x.child().laneType() == LaneType.INT
          && a.right() instanceof WidenLane y && y.child().laneType() == LaneType.INT;
    }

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
      // The long-lane form of a checked int product (VARKA-95) is int arithmetic, a count
      // wherever the IntArith it stands for is one.
      if (isCheckedIntProduct()) {
        fills = VarkaOperandPosition.ARITH_FILLS;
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
}
