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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeChecks.requireSameLane;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.List;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The IR's math nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaMathNodes {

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
}
