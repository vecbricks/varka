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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.OWN;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.Objects;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DateDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The IR's int nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaIntNodes {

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
      // test's compare. A checked int multiply is the wrapped product and the high word's
      // test (VARKA-95): per half two widenings, the long multiply, the shift and the
      // narrowing, then the OR that rejoins the halves, the low word's sign shift and the
      // compare. A kernel driven at a 64-bit lane emits one half, so it is overcounted there.
      boolean checkedIntProduct = op == IntOp.MUL && mode != Overflow.WRAP
          && laneType() == LaneType.INT;
      int weight = op == IntOp.DIV ? (mode == Overflow.WRAP ? 1 : 2)
          : checkedIntProduct ? 14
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
}
