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

import java.util.List;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;

/**
 * The IR's division nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaDivisionNodes {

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
   * <p>The bound is deliberately absent from {@link VarkaVectorIR#canonical}. It changes no emitted
   * byte -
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
     * <p>It is the tightest of the lowerings' own bounds, because which one emits is a
     * property of the machine and not of the tree. The conversion form is exact to
     * {@code 2^53}, where a true divide's relative error of {@code 2^-53} cannot carry
     * truncation across an integer. The magic-number form that a host without the conversion
     * instructions takes is exact to {@code 2^52}, which is where its
     * {@code v | 0x4330000000000000} identity stops holding; the form with no mask
     * ({@link VarkaEmitOptions.LongDivide#HALF_FIRST}) rests on the same identity. A tree is
     * built before any is chosen, so the contract is the bound that holds under each.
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
      // Each lane has several forms, and which one emits cannot be asked while the groups are
      // formed, before an Analysis exists, so the largest is used: over-weighing costs an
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
   * The hour, the minute or the second of a count of microseconds or of a {@code TIME}'s
   * nanoseconds, by {@link VarkaClockTurn}'s arithmetic: a long from 0 to 23 or 59, equal to what
   * {@code java.time} reads off a clock at UTC. The turn says which field of which count, and it is
   * exact over every {@code long} of microseconds, {@code Long.MIN_VALUE} included. A field of a
   * {@code TIME} is exact for a count within a day, which the type keeps it to. Nothing overflows
   * and nothing is guarded.
   */
  record ClockField(VarkaVectorIR child, VarkaClockTurn turn, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }

    public ClockField {
      if (child.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a field of the clock takes a LONG child, not "
            + child.laneType() + ", from a " + child.getClass().getSimpleName());
      }
      hash = hashOf(child, turn);
    }

    public ClockField(VarkaVectorIR child, VarkaClockTurn turn) {
      this(child, turn, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaClockLowering.laneCalls(turn),
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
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
   * An integral division by a divisor that is a value rather than a constant: Spark's
   * {@code %} ({@code Remainder}, and {@code try_mod}) and {@code pmod} over two {@code INT}
   * operands, and the int quotient Spark's {@code div} widens, {@link DivKind} saying which; or
   * the three over two {@code BIGINT} operands (VARKA-30). The int lane has no integer divide
   * ({@code VARKA-30.md} 0 item 12), so the quotient is the double route's: each half of the two
   * operands converted to doubles, divided, and truncated back by {@code D2I}, which is exact for
   * every pair but {@code Integer.MIN_VALUE / -1}, whose quotient {@code 2^31} saturates. For a
   * remainder a divisor of {@code -1} is divided as {@code 1}, since {@code a % -1} and
   * {@code a % 1} are both 0, so the saturated quotient never reaches {@code a - q * b}, which
   * wraps as Java's does; a quotient keeps its {@code -1} ({@link DivKind}).
   *
   * <p>At the long lane the quotient is {@link VarkaLongDivideLowering}'s, Java's {@code /} for
   * every pair with a divisor other than 0, {@code Long.MIN_VALUE / -1} wrapping. It needs the
   * long and double conversions as instructions, and {@code VarkaKernelPlan} refuses it at an
   * emit level without them. Under {@code FAIL} a quotient condemns that pair too, on which the
   * row engine raises {@code ARITHMETIC_OVERFLOW}.
   *
   * <p>{@code mode} is the zero divisor's disposal, as a floating {@code IntArith} {@code DIV}'s
   * is: {@code NULL} nulls a lane whose divisor is 0, the legacy mode's and {@code try_mod}'s
   * answer; {@code FAIL} condemns the batch on a live lane whose divisor is 0, so the row engine
   * raises Spark's {@code REMAINDER_BY_ZERO}, or {@code DIVIDE_BY_ZERO} for {@code div};
   * {@code WRAP} tests nothing, for a divisor known not
   * to be zero (a literal one takes the constant forms wherever their bound holds). A null
   * dividend over a zero divisor is null in every mode, as Spark's {@code DivModLike} answers
   * it, so it does not condemn. The test is the node's own correctness and is never behind
   * {@code checkIntOverflow}.
   *
   * <p>Where both operands are narrow values widened to the int lane ({@link #floatRoute}), the
   * quotient takes the float route instead: one {@code I2F} of each operand at the int lane's
   * own count, a float divide and {@code F2I}, with no halves. A narrow dividend is at most
   * {@code 2^15} in magnitude, far inside the {@code 2^24} below which binary32's quotient of two
   * exact integers truncates to the true one, and {@code -32768 / -1} is an int.
   */
  record IntDivide(DivKind kind, Overflow mode, VarkaVectorIR dividend, VarkaVectorIR divisor,
      int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IntDivide {
      requireSameLane("an integral division", dividend, divisor);
      if (dividend.laneType() != LaneType.INT && dividend.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("an integral division by a value is at the int or the "
            + "long lane, not " + dividend.laneType());
      }
      hash = hashOf(kind, mode, dividend, divisor);
    }

    public IntDivide(DivKind kind, Overflow mode, VarkaVectorIR dividend, VarkaVectorIR divisor) {
      this(kind, mode, dividend, divisor, 0);
    }
    @Override public int hashCode() { return hash; }

    /**
     * Whether both operands are {@code TINYINT} or {@code SMALLINT} values widened to the int
     * lane, so that the quotient takes the float route. It is read from the operands rather than
     * stated, so a node rebuilt over other children can never claim a route their range does
     * not admit; the double route is exact for every pair and is the answer otherwise.
     */
    public boolean floatRoute() {
      return laneType() == LaneType.INT && isWidenedNarrow(dividend) && isWidenedNarrow(divisor);
    }

    /** Whether a live {@code Long.MIN_VALUE / -1} condemns the batch, as a zero divisor does. */
    public boolean checksOverflow() {
      return laneType() == LaneType.LONG && kind == DivKind.QUOT && mode == Overflow.FAIL;
    }

    private static boolean isWidenedNarrow(VarkaVectorIR v) {
      return v instanceof VarkaConversionNodes.WidenLane w && w.child().laneType().isNarrow();
    }

    @Override
    public VarkaNodeProps props() {
      // The quotient: two halves of two I2D, a divide and a D2I and the join (9), or the float
      // route's two I2F, divide and F2I (4), or the long lane's sequence. A remainder adds the
      // product and the difference, and at the int lane the -1 move (2); pmod's correction is 9
      // more; then the zero test where the mode has one, and the overflow's two compares.
      // Under NULL the word is the operands' AND narrowed by that test, its own. A kernel driven
      // at a 64-bit lane divides one half only on the double route; the weight, which cannot see
      // the drive, counts both and so is an upper bound there.
      boolean isLong = laneType() == LaneType.LONG;
      int weight = (isLong ? VarkaLongDivideLowering.WEIGHT : floatRoute() ? 4 : 9)
          + switch (kind) {
        case QUOT -> 0;
        case REM -> isLong ? 2 : 4;
        case PMOD -> isLong ? 11 : 13;
      } + (mode == Overflow.WRAP ? 0 : 1) + (checksOverflow() ? 2 : 0);
      return new VarkaNodeProps(NEVER, false, mode == Overflow.NULL ? OWN : STRICT, weight,
          getClass().getSimpleName() + '/' + kind + '/' + mode + (isLong ? "/paper/"
              : floatRoute() ? "/float/" : "/double/") + laneType(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * One word of the remainder of two 128-bit lane pairs: Spark's decimal {@code %}
   * ({@code Remainder}, and {@code try_mod}) or {@code pmod} over the unscaled values of two
   * operands at one scale, {@link DivKind} saying which (VARKA-577). The remainder is truncated,
   * with the dividend's sign; {@code PMOD} adds the divisor to a negative one where the divisor is
   * positive, which is Spark's {@code (r + n) % n}, and leaves it as it is where the divisor is
   * negative. A quotient has no answer here and is refused.
   *
   * <p>The two words of one remainder are two nodes over the same four operands. They share one
   * computation a body, as the two {@link VarkaLeafNodes.DecimalWord}s of a column share one
   * load: both key it by {@link #low()}, the first one a body visits emits it and parks both
   * words, and the other reads its own ({@code Slots.remainderComputed}). The lowering and the
   * argument that it is exact are {@link VarkaPairRemainderLowering}'s; it asks that both operands
   * lie within {@code +-(2^127 - 1)}, which every 38-digit decimal does.
   *
   * <p>{@code mode} disposes of a zero divisor as an {@link IntDivide}'s does: {@code NULL} nulls
   * the lane in both words, {@code FAIL} condemns the batch on a live lane, so that the row
   * engine raises {@code REMAINDER_BY_ZERO}, and {@code WRAP} tests nothing, its answer there 0.
   */
  record PairRemainder(DivKind kind, Overflow mode, VarkaVectorIR xLo, VarkaVectorIR xHi,
      VarkaVectorIR yLo, VarkaVectorIR yHi, Word word, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public PairRemainder {
      if (kind == DivKind.QUOT) {
        throw VarkaErrors.illegalArgument("a pair remainder answers a remainder or a pmod, not a "
            + "quotient");
      }
      for (VarkaVectorIR operand : List.of(xLo, xHi, yLo, yHi)) {
        if (operand instanceof Cond || operand.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a pair remainder's operands are long-lane words, not "
              + VarkaVectorIR.canonicalBrief(operand));
        }
      }
      hash = hashOf(kind, mode, xLo, xHi, yLo, yHi, word);
    }

    public PairRemainder(DivKind kind, Overflow mode, VarkaVectorIR xLo, VarkaVectorIR xHi,
        VarkaVectorIR yLo, VarkaVectorIR yHi, Word word) {
      this(kind, mode, xLo, xHi, yLo, yHi, word, 0);
    }
    @Override public int hashCode() { return hash; }

    /** The node of the low word, which both words key their shared computation by. */
    public PairRemainder low() {
      return word == Word.LOW ? this : sibling();
    }

    /** The node of the remainder's other word. */
    public PairRemainder sibling() {
      return new PairRemainder(kind, mode, xLo, xHi, yLo, yHi,
          word == Word.LOW ? Word.HIGH : Word.LOW);
    }

    @Override
    public VarkaNodeProps props() {
      // Each word weighs the whole computation, so that a body holding one word is never
      // under-charged, and GroupOps takes it back from the second. Under NULL the word is the
      // four operands' AND narrowed by the zero divisors, its own.
      return new VarkaNodeProps(NEVER, false, mode == Overflow.NULL ? OWN : STRICT,
          VarkaEmitBudget.pairRemainderWeight(kind), getClass().getSimpleName() + '/' + kind
              + '/' + mode, FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }
}
