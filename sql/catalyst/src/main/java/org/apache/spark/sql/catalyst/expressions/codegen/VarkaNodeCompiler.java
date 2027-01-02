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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.Abs;
import org.apache.spark.sql.catalyst.expressions.AbsOrNull;
import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.BinaryArithmetic;
import org.apache.spark.sql.catalyst.expressions.BitmapExpressionUtils;
import org.apache.spark.sql.catalyst.expressions.BitwiseAnd;
import org.apache.spark.sql.catalyst.expressions.BitwiseCount;
import org.apache.spark.sql.catalyst.expressions.BitwiseGet;
import org.apache.spark.sql.catalyst.expressions.BitwiseNot;
import org.apache.spark.sql.catalyst.expressions.BitwiseOr;
import org.apache.spark.sql.catalyst.expressions.BitwiseXor;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.BRound;
import org.apache.spark.sql.catalyst.expressions.CaseWhen;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Ceil;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.Divide;
import org.apache.spark.sql.catalyst.expressions.DivideDTInterval;
import org.apache.spark.sql.catalyst.expressions.DivideYMInterval;
import org.apache.spark.sql.catalyst.expressions.EqualNullSafe;
import org.apache.spark.sql.catalyst.expressions.EqualTo;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Floor;
import org.apache.spark.sql.catalyst.expressions.GreaterThan;
import org.apache.spark.sql.catalyst.expressions.GreaterThanOrEqual;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.In;
import org.apache.spark.sql.catalyst.expressions.InSet;
import org.apache.spark.sql.catalyst.expressions.IntegralDivide;
import org.apache.spark.sql.catalyst.expressions.IsNaN;
import org.apache.spark.sql.catalyst.expressions.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.IsNull;
import org.apache.spark.sql.catalyst.expressions.KnownFloatingPointNormalized;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.LessThan;
import org.apache.spark.sql.catalyst.expressions.LessThanOrEqual;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MonthsBetween;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.MultiplyDTInterval;
import org.apache.spark.sql.catalyst.expressions.MultiplyYMInterval;
import org.apache.spark.sql.catalyst.expressions.NegateOrNull;
import org.apache.spark.sql.catalyst.expressions.Murmur3Hash;
import org.apache.spark.sql.catalyst.expressions.NaNvl;
import org.apache.spark.sql.catalyst.expressions.NullOnErrorBinaryExpression;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.Rint;
import org.apache.spark.sql.catalyst.expressions.Round;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.SecondsToTimestamp;
import org.apache.spark.sql.catalyst.expressions.ShiftLeft;
import org.apache.spark.sql.catalyst.expressions.ShiftRight;
import org.apache.spark.sql.catalyst.expressions.ShiftRightUnsigned;
import org.apache.spark.sql.catalyst.expressions.Signum;
import org.apache.spark.sql.catalyst.expressions.Sqrt;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.ToDegrees;
import org.apache.spark.sql.catalyst.expressions.ToRadians;
import org.apache.spark.sql.catalyst.expressions.Truncate;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.XxHash64;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.CheckedIntMultiply;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.IntervalFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaOperandPosition;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.optimizer.NormalizeNaNAndZero;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.IntegralType;

/**
 * The recursive node compiler of the Varka expression compiler: the chain of families that
 * lowers one Catalyst expression to the vector IR, and the operand helpers the families share.
 * The classifier in {@code VarkaExpressionCompiler} decides which projection entries to compile
 * and under what budgets; this class compiles one tree.
 *
 * <p>{@link #compileNode} asks each family of {@link #FAMILIES}, in order, whether it claims the
 * node, and runs the first claimant's lowering. A claim has no side effect (a family's
 * {@code arm} tests and returns a deferred call), so the order is not what decides a node's
 * compiler: no expression is claimed by two families, every arm being gated by the expression
 * class or its data type, and {@code VarkaFamilyChainSuite} holds that as a fact over the
 * coverage table, so a family added here or a widened guard that broke it fails there rather than
 * winning silently by coming first. An empty result anywhere fails the enclosing entry, whose
 * caller rolls the tables back to their pre-entry state.
 *
 * <p>The input and literal tables are the classifier's {@link VarkaSlotTable}s: the key is a
 * child ordinal (or a literal value), the slot its dense index.
 */
final class VarkaNodeCompiler {

  /**
   * The most literals an {@code IN} list may hold and still fuse, counted after dedup. The basis,
   * recorded in {@code VARKA-20.md}: 16 is depth-safe under any fold shape
   * ({@code MAX_CHAIN_DEPTH} = 16, the lowest cap a tree's lanes give it, while the
   * balanced chain here is {@code ceil(log2 16) + 1} = 5 levels), and its 31 op nodes left half
   * the emitter's {@code MAX_FUSED_NODES} = 64 budget to the rest of the projection when that cap
   * bounded every kernel; under the byte budget it
   * bounds only the reference form, and the choice of 16 stands on the depth argument. (The
   * emitter's broadcast hoist is NOT part of the basis: its gate counts the kernel's total
   * literal slots, so a capped IN plus any other literal already re-broadcasts inline - the
   * review pass corrected an earlier claim here.) Above the cap the entry declines with a reason
   * instead of silently losing the whole kernel at emission.
   */
  static final int MAX_IN_LITERALS = 16;

  /**
   * The bits per bitmap of Spark's bitmap functions, {@code BitmapExpressionUtils.NUM_BITS}, as
   * the bitmap lowering's shift and mask divide by it: 2^15.
   */
  static final int BITMAP_SHIFT = Integer.numberOfTrailingZeros(BitmapExpressionUtils.NUM_BITS);

  static {
    if (1 << BITMAP_SHIFT != BitmapExpressionUtils.NUM_BITS) {
      throw VarkaErrors.illegalState("BitmapExpressionUtils.NUM_BITS is no longer a power of "
          + "two: " + BitmapExpressionUtils.NUM_BITS);
    }
  }

  /** Tests whether a family claims a node; the claim returns its lowering, deferred. */
  @FunctionalInterface
  interface Claim {
    VarkaFamilyArm of(
        Expression e,
        VarkaSlotTable inputs,
        VarkaSlotTable literals,
        DeclineSink sink);
  }

  /**
   * A named link of the chain, with the session switch that turns it off ({@code family}), or
   * none for the date leaves, which fuse nothing of their own (VARKA-318).
   */
  record Family(String name, @Nullable VarkaFamily family, Claim claim) {
    /** A link with no switch: the date leaves, or a suite's copy of a link. */
    Family(String name, Claim claim) {
      this(name, null, claim);
    }

    Family(VarkaFamily family, Claim claim) {
      this(family.label(), family, claim);
    }
  }

  /**
   * A throw out of a family's lowering, carried from the innermost {@link #compileNode} that ran
   * the arm to the compiler's planning catch, which unwraps it: the family goes on the internal
   * error's record and its retry sentence names the switch (VARKA-318). Never seen outside the
   * compiler, so the exception a caller catches is the site's own, as VARKA-314 left it.
   */
  static final class FamilyFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient VarkaFamily family;

    FamilyFailure(VarkaFamily family, RuntimeException cause) {
      super(null, cause, false, false);
      this.family = family;
    }

    VarkaFamily family() {
      return family;
    }

    RuntimeException original() {
      return (RuntimeException) getCause();
    }
  }

  // Test-only: the family whose claimed nodes throw an injected internal error, as a bug in
  // its lowering would, so a suite can see the planning error name the family's switch.
  private static volatile @Nullable VarkaFamily failInFamilyForTesting = null;

  static void setFailInFamilyForTesting(@Nullable VarkaFamily family) {
    failInFamilyForTesting = family;
  }

  /**
   * The chain, in order: the date leaves, the calendar, the intervals, the TIME functions, what
   * reads a TIMESTAMP in the session time zone, the casts, the epoch counts and {@code
   * extract(SECOND)} of a nanosecond timestamp, the conditionals, then the int arithmetic and the
   * picks, then the floating arithmetic, which claims only floating-valued nodes, then the
   * floating casts, the integral casts row 28's arms do not hold, the decimal casts, the rounding
   * functions, the math functions and last the two hashes. The int arithmetic comes after the
   * calendar family so that the {@code Add(WeekDay, 1)} shape keeps its dedicated node, and its
   * guard says so as well.
   */
  private static final List<Family> FAMILIES = List.of(
      new Family("date leaves", VarkaNodeCompiler::leafArm),
      new Family(VarkaFamily.CALENDAR, VarkaChronoCompiler::arm),
      new Family(VarkaFamily.INTERVAL, VarkaIntervalCompiler::arm),
      new Family(VarkaFamily.TIME, VarkaTimeCompiler::arm),
      new Family(VarkaFamily.ZONE, VarkaZoneCompiler::arm),
      new Family(VarkaFamily.NANOS, VarkaNanosCompiler::arm),
      new Family(VarkaFamily.CONDITION, VarkaConditionCompiler::arm),
      new Family(VarkaFamily.INT_ARITHMETIC, VarkaNodeCompiler::arithmeticArm),
      new Family(VarkaFamily.FLOATING_ARITHMETIC, VarkaFloatingCompiler::arm),
      new Family(VarkaFamily.FLOATING_CAST, VarkaFloatingCastCompiler::arm),
      new Family(VarkaFamily.INTEGRAL_CAST, VarkaIntegralCastCompiler::arm),
      new Family(VarkaFamily.DECIMAL_CAST, VarkaDecimalCastCompiler::arm),
      new Family(VarkaFamily.ROUNDING, VarkaRoundingCompiler::arm),
      new Family(VarkaFamily.MATH, VarkaMathCompiler::arm),
      new Family(VarkaFamily.HASH, VarkaHashCompiler::arm));

  /**
   * The predicate family, which is not a link of the chain: {@code compileNode} never claims a
   * comparison or a connective, whose value is a mask and not a lane, and they are reached only
   * through {@code VarkaConditionCompiler.compileCond}, from a filter's conjunct or a
   * conditional's condition (VARKA-318). It is here so that the suites read its claim beside the
   * chain's: no node is claimed by two of them, so each node is under one switch.
   */
  private static final Family PREDICATES = new Family(VarkaFamily.PREDICATE,
      (e, inputs, literals, sink) -> {
        var arm = VarkaConditionCompiler.condArm(e, inputs, literals, sink);
        return arm == null ? null : () -> arm.get().map(cond -> cond);
      });

  /**
   * The integral cast family's condition claim, which is not a link of the chain either: a cast of
   * a number to {@code BOOLEAN} is a condition, reached through
   * {@code VarkaConditionCompiler.compileCond} as a comparison is, under the cast family's switch
   * (VARKA-332). It is here beside {@link #PREDICATES} for the same suites.
   */
  private static final Family CAST_CONDITIONS = new Family("integral cast conditions",
      VarkaFamily.INTEGRAL_CAST, (e, inputs, literals, sink) -> {
        var arm = VarkaIntegralCastCompiler.condArm(e, inputs, literals, sink);
        return arm == null ? null : () -> arm.get().map(cond -> cond);
      });

  /**
   * The decimal cast family's condition claim, a decimal cast to {@code BOOLEAN}, beside
   * {@link #CAST_CONDITIONS} for the same suites (VARKA-350).
   */
  private static final Family DECIMAL_CAST_CONDITIONS = new Family("decimal cast conditions",
      VarkaFamily.DECIMAL_CAST, (e, inputs, literals, sink) -> {
        var arm = VarkaDecimalCastCompiler.condArm(e, inputs, literals, sink);
        return arm == null ? null : () -> arm.get().map(cond -> cond);
      });

  private VarkaNodeCompiler() {
  }

  /**
   * Compiles {@code expr}. Shapes that cannot be served stay unclaimed by construction: a
   * {@code date_add} over a {@code datediff} result only type-checks through a {@code Cast},
   * which compiles to nothing here. Integer arithmetic over a {@code datediff} result is
   * admitted by the int32 lowering; a SIMD lane still cannot throw row-accurately, so an ANSI
   * overflow condemns the batch and the row engine raises it instead.
   */
  static Optional<VarkaVectorIR> compileNode(
      Expression expr,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // A tag the optimizer puts over a normalised floating key: its value, type, nullability and
    // code are its child's, so it is compiled as its child and is no family's. The tag never
    // stands for a canonicalisation of its own; only CanonicalFloat.of removes a second one.
    if (expr instanceof KnownFloatingPointNormalized k) {
      return compileNode(k.child(), inputs, literals, sink);
    }
    Optional<String> floating = floatingDecline(expr);
    if (floating.isPresent()) {
      return sink.decline(floating.get(), expr);
    }
    if (nullsOnError(expr)) {
      return sink.decline(VarkaZonedDeclines.nullOnErrorReason(expr)
          .orElse("datetime or interval arithmetic that is NULL on an error"), expr);
    }
    for (Family family : FAMILIES) {
      VarkaFamilyArm arm;
      try {
        arm = family.claim().of(expr, inputs, literals, sink);
      } catch (RuntimeException e) {
        // A claim's guards are the family's code too: a throw there names the family as well.
        throw family.family() == null || e instanceof FamilyFailure
            ? e
            : new FamilyFailure(family.family(), e);
      }
      if (arm != null) {
        return family.family() == null
            ? arm.compile()
            : inFamily(family.family(), arm::compile, expr, sink);
      }
    }
    return fallback(expr, inputs, literals, sink);
  }

  /**
   * Whether {@code expr} is datetime arithmetic in its {@code try_} form, which is NULL on a row
   * where the plain form raises, and which is not fused, so the row engine answers it. The
   * interval forms are not named here: a product or a quotient of an interval carries its own
   * {@code NULL} mode into {@code VarkaIntervalCompiler}, and two intervals of one kind add as
   * {@code Add} or {@code Subtract} in the TRY mode, whose {@code IntArith} holds the NULL, as
   * it does over numbers. Only the node's own error is NULL: an operand's still raises, so an
   * operand keeps its own mode and a batch with its error declines to the row engine (VARKA-665).
   */
  private static boolean nullsOnError(Expression expr) {
    return expr instanceof NullOnErrorBinaryExpression n && n.nullOnError()
        && !(expr instanceof MultiplyYMInterval || expr instanceof MultiplyDTInterval
            || expr instanceof DivideYMInterval || expr instanceof DivideDTInterval);
  }

  /** Whether {@code ir} is a narrow read widened to the int lane, which its load does. */
  private static boolean isNarrowLoadWidening(Object ir) {
    return ir instanceof WidenLane w && w.target() == LaneType.INT
        && (w.child() instanceof ColumnRef || w.child() instanceof LiteralSlot)
        && w.child().laneType().isNarrow();
  }

  /**
   * Runs {@code lowering}, of {@code family} and claimed for {@code expr}, under the family's
   * switch (VARKA-318): a family the session has switched off declines the node with the reason
   * naming the switch, and a family that is on lowers it and is noted as used. A read is never
   * declined by a switch and uses no family, because a switch keeps a family's operations off
   * Varka, not the columns they read: a column or a literal, which the interval and time families
   * claim for their lanes and which the 64-bit arithmetic of other families shares, and a cast of
   * one that lowers to the bare read - the relabels type coercion inserts, such as
   * {@code TIME(3)} to {@code TIME(6)} before a comparison. A throw out of the lowering leaves as
   * a {@link FamilyFailure} naming the innermost family it passed through.
   */
  static <T> Optional<T> inFamily(
      VarkaFamily family, Supplier<Optional<T>> lowering, Expression expr, DeclineSink sink) {
    boolean read = isRead(expr);
    boolean relabel = expr instanceof Cast c && isRead(c.child());
    if (!read && !relabel && sink.off(family)) {
      return sink.decline(family.offReason(), expr);
    }
    try {
      if (!read && failInFamilyForTesting == family) {
        throw VarkaErrors.illegalArgument("injected failure in Varka's " + family.label()
            + " family");
      }
      Optional<T> built = lowering.get();
      if (built.isEmpty() || read) {
        return built;
      }
      if (relabel && (built.get() instanceof ColumnRef || built.get() instanceof LiteralSlot
          || isNarrowLoadWidening(built.get()))) {
        // A relabel: the read itself, no family's operation. A TINYINT or SMALLINT read widened
        // to the int lane is one too: the widening is the column's load (VARKA-329), and no
        // instruction stands for the cast.
        return built;
      }
      if (relabel && sink.off(family)) {
        // A cast of a read that computes: the family's operation, and the family is off.
        return sink.decline(family.offReason(), expr);
      }
      sink.used(family);
      return built;
    } catch (FamilyFailure e) {
      throw e;
    } catch (RuntimeException e) {
      throw new FamilyFailure(family, e);
    }
  }

  private static boolean isRead(Expression e) {
    return e instanceof BoundReference || e instanceof Literal;
  }

  /**
   * Why {@code e} declines because it reads or makes a {@code FLOAT} or {@code DOUBLE} value
   * that no lowering serves yet, or empty. The floating lanes serve two kinds of node. Some move
   * a value's bits - a column, a literal, a null test and the choices, {@code IF},
   * {@code CASE WHEN} and {@code coalesce} - and answer the same bits whatever the value means.
   * The others order values - the comparisons, {@code <=>}, {@code greatest}, {@code least},
   * {@code IN}, {@code isnan} and {@code nanvl} - and are lowered in Spark's order, in which NaN
   * equals NaN and is greater than every other value and {@code -0.0} equals {@code 0.0}, not
   * the vector compare's or {@code max}'s. The arithmetic the floating family lowers is named
   * here too, as are the floating casts family's pairs, a floating value's cast to BOOLEAN and
   * an interval times or over a floating factor and time_from_seconds over a floating value;
   * the other casts and the remainders are not. So the list is of what is served, not of what
   * is refused, and a node no one has thought of declines.
   * Both compile entries ask it before any arm claims, so no arm sees a floating operand it was
   * not written for. A {@link RuntimeReplaceable} passes, to be asked again as its replacement.
   */
  static Optional<String> floatingDecline(Expression e) {
    if (!touchesFloating(e) || e instanceof BoundReference || e instanceof Literal
        || e instanceof If || e instanceof CaseWhen || e instanceof Coalesce
        || e instanceof IsNull || e instanceof IsNotNull || e instanceof RuntimeReplaceable
        // The six comparisons by name rather than as BinaryComparison, so that a comparison
        // class Spark adds later declines until someone has written its lowering.
        || e instanceof EqualTo || e instanceof EqualNullSafe || e instanceof LessThan
        || e instanceof LessThanOrEqual || e instanceof GreaterThan
        || e instanceof GreaterThanOrEqual || e instanceof Greatest || e instanceof Least
        || e instanceof In || e instanceof InSet || e instanceof IsNaN || e instanceof NaNvl
        // The floating arithmetic family's forms (VARKA-342), by name for the same reason;
        // signum over either interval type answers a double too.
        || e instanceof Add || e instanceof Subtract || e instanceof Multiply
        || e instanceof Divide || e instanceof UnaryMinus || e instanceof Abs
        || e instanceof Sqrt || e instanceof ToDegrees || e instanceof ToRadians
        // Its canonicalisation (VARKA-337), which a later key operator builds, and the two
        // hashes, which canonicalise a floating child under that family's switch.
        || e instanceof NormalizeNaNAndZero || e instanceof Murmur3Hash || e instanceof XxHash64
        || (e instanceof Signum s && (isFloating(s.child().dataType())
            || VarkaFloatingCompiler.intervalLane(s.child().dataType()).isPresent()))
        // An interval times or over a floating factor, rounded to the months or microseconds by
        // HALF_UP.
        || e instanceof MultiplyYMInterval || e instanceof MultiplyDTInterval
        || e instanceof DivideYMInterval || e instanceof DivideDTInterval
        // The rounding family's forms (VARKA-344): rint, and floor and ceil, whose arm builds
        // the int operand's widening and declines a double or any other cast by name.
        || e instanceof Rint || e instanceof Floor || e instanceof Ceil
        // round, bround and truncate (VARKA-346), whose arm fuses a DOUBLE operand and declines
        // a FLOAT one by name.
        || e instanceof Round || e instanceof BRound || e instanceof Truncate
        // The floating remainders (VARKA-346), whose arm fuses a DOUBLE or a FLOAT one.
        || e instanceof Remainder || e instanceof Pmod
        // The math family's functions (VARKA-345), each lowered in its arm or declining there by
        // its row.
        || VarkaMathCompiler.ownerOf(e).isPresent()
        // The floating casts family's pairs (VARKA-343), by pair for the same reason.
        || (e instanceof Cast c && (VarkaFloatingCastCompiler.admits(c)
            || DataTypes.BooleanType.equals(c.dataType())))
        // A decimal's cast to a floating type (VARKA-350), served by its family's arm.
        || (e instanceof Cast c && c.child().dataType() instanceof DecimalType
            && isFloating(c.dataType()))
        // A floating value into a decimal of 18 digits or fewer is the decimal cast family's
        // (VARKA-346, part 346c), which declines it as an output by its own reason.
        || (e instanceof Cast fc && isFloating(fc.child().dataType())
            && fc.dataType() instanceof DecimalType fd && fd.precision() <= 18)
        // time_from_seconds over a floating value: one guard on the seconds, the rounding to a
        // microsecond on the double lane, then D2L (row 911).
        || (e instanceof StaticInvoke si && VarkaTimeCompiler.isTimeTarget(si)
            && "timeFromSeconds".equals(si.functionName()))
        // timestamp_seconds, which reads a floating count of seconds and answers a TIMESTAMP.
        || e instanceof SecondsToTimestamp
        // months_between, whose answer alone is a double (VARKA-670).
        || e instanceof MonthsBetween) {
      return Optional.empty();
    }
    // An expression over a TIMESTAMP is named by the row that fuses it, whether or not it
    // has a floating side, as a cast has.
    Optional<String> zoned = VarkaZonedDeclines.reason(e);
    if (zoned.isPresent()) {
      return zoned;
    }
    String what = switch (e) {
      case Cast c when DataTypes.DateType.equals(c.child().dataType()) ->
          "a cast of DATE to a floating type, always null (row 343)";
      case Cast c when c.child().dataType() instanceof DecimalType
          || c.dataType() instanceof DecimalType -> "a cast of a floating value to a decimal "
          + "above 18 digits (row 364)";
      case Cast c when isFloating(c.child().dataType()) -> "a cast from a floating type to "
          + c.dataType().simpleString() + ", which no floating lowering serves";
      case Cast c when DataTypes.LongType.equals(c.child().dataType()) ->
          "a cast of BIGINT to a floating type, not intrinsic without AVX512DQ (row 343, part "
          + "343a4)";
      case Cast _ -> "a cast to or from a floating type that no floating lowering serves";
      case Remainder _, Pmod _ -> "a floating remainder (row 346)";
      case Round _, BRound _, Truncate _ -> "round, bround or truncate over a floating value "
          + "(row 346)";
      // UnaryPositive is RuntimeReplaceable, so it never reaches this switch: it passes above
      // and is asked again as its child.
      // Signum passes above over each type it takes. The arithmetic the family lowers passes too
      // and every other BinaryArithmetic takes no floating operand once types are coerced, so
      // this arm is met only by a tree the analyzer has not coerced.
      case BinaryArithmetic _ -> "floating arithmetic (row 342)";
      default -> "an operation over floating values that no floating lowering serves";
    };
    return Optional.of(what);
  }

  /** Whether {@code e} or one of its operands is of a floating type. */
  private static boolean touchesFloating(Expression e) {
    if (isFloating(e.dataType())) {
      return true;
    }
    var children = e.children().iterator();
    while (children.hasNext()) {
      if (isFloating(children.next().dataType())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isFloating(org.apache.spark.sql.types.DataType t) {
    return DataTypes.FloatType.equals(t) || DataTypes.DoubleType.equals(t);
  }

  /** The chain, for the suite that holds no node is claimed twice. */
  static List<Family> families() {
    return FAMILIES;
  }

  /** The predicate family's claim, which the chain does not dispatch to, for the same suites. */
  static Family predicates() {
    return PREDICATES;
  }

  /** The integral cast family's condition claim, which the chain does not dispatch to either. */
  static Family castConditions() {
    return CAST_CONDITIONS;
  }

  /** The decimal cast family's condition claim, which the chain does not dispatch to either. */
  static Family decimalCastConditions() {
    return DECIMAL_CAST_CONDITIONS;
  }

  /** The names of the families of {@code chain} that claim {@code expr}, in chain order. */
  static List<String> claimants(
      List<Family> chain,
      Expression expr,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    var names = new ArrayList<String>();
    for (Family family : chain) {
      if (family.claim().of(expr, inputs, literals, sink) != null) {
        names.add(family.name());
      }
    }
    return names;
  }

  /**
   * The column leaves: a date column, a date literal, the identity date cast, the narrow ones
   * (a bare {@code tinyint} or {@code smallint} column and its literal, VARKA-329) and the
   * floating ones (a bare {@code float} or {@code double} column and its literal, VARKA-341).
   * First in the chain, ahead of every family.
   */
  private static VarkaFamilyArm leafArm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      case BoundReference br when DataTypes.DateType.equals(br.dataType()) ->
          () -> Optional.of(columnRef(br, inputs));
      // A narrow column is read at its own lane: the input's data segment is one or two bytes a
      // row, and the emitter widens each loaded value to the int lane (VARKA-329). The leaf is
      // the only place a narrow lane enters the IR from a Spark type, so a kernel's lane is
      // decided by which columns it reads.
      case BoundReference br when DataTypes.ByteType.equals(br.dataType()) ->
          () -> Optional.of(columnRef(br, inputs, LaneType.BYTE));
      case BoundReference br when DataTypes.ShortType.equals(br.dataType()) ->
          () -> Optional.of(columnRef(br, inputs, LaneType.SHORT));
      // A floating column is read at its own lane (VARKA-341), and a floating literal is its
      // bits in the table of its width: a float's in the int table, a double's in the long one,
      // which the emitter reinterprets where it broadcasts the literal.
      case BoundReference br when DataTypes.FloatType.equals(br.dataType()) ->
          () -> Optional.of(columnRef(br, inputs, LaneType.FLOAT));
      case BoundReference br when DataTypes.DoubleType.equals(br.dataType()) ->
          () -> Optional.of(columnRef(br, inputs, LaneType.DOUBLE));
      case Literal l when l.value() instanceof Float f
          && DataTypes.FloatType.equals(l.dataType()) ->
          () -> Optional.of(slot(Float.floatToRawIntBits(f), LaneType.FLOAT, literals));
      case Literal l when l.value() instanceof Double d
          && DataTypes.DoubleType.equals(l.dataType()) ->
          () -> Optional.of(sink.longSlot(Double.doubleToRawLongBits(d), LaneType.DOUBLE));
      // A narrow literal's value fits an int exactly, so it takes a slot in the same
      // per-distinct-value table, on the narrow lane the comparison with a column needs.
      case Literal l when l.value() instanceof Byte b && DataTypes.ByteType.equals(l.dataType()) ->
          () -> Optional.of(slot(b.intValue(), LaneType.BYTE, literals));
      case Literal l when l.value() instanceof Short s
          && DataTypes.ShortType.equals(l.dataType()) ->
          () -> Optional.of(slot(s.intValue(), LaneType.SHORT, literals));
      // A date literal's value is already an epoch-day int, so it takes a slot in the shared
      // per-distinct-value table like a folded day offset does - what makes
      // `d < DATE'...'` and `greatest(d, DATE'...')` reachable at all. A null-valued Literal is
      // not claimed; that is a safe blind spot, not a bug, since ConstantFolding removes a null
      // date literal from any real query before it can reach here (unix_date/date_from_unix_date
      // add two more recursive paths into this same match, both equally covered by that
      // guarantee).
      case Literal l when l.value() instanceof Integer days
          && DataTypes.DateType.equals(l.dataType()) ->
          () -> Optional.of(intSlot(days, literals));
      // The identity cast: the corpus wraps date expressions in `CAST(... AS DATE)`
      // 85 times, and after optimization the wrapper is a no-op over an already-date child -
      // unwrap it. A `cast(<string literal> AS DATE)` never reaches here (constant-folded to a
      // date literal by the optimizer); a string *column* cast is a per-row parse with no
      // string lane and stays declined.
      case Cast c when DataTypes.DateType.equals(c.dataType())
          && DataTypes.DateType.equals(c.child().dataType()) ->
          () -> compileNode(c.child(), inputs, literals, sink);
      default -> null;
    };
  }

  /**
   * The int32 arithmetic over int-valued operands and the null-skipping picks, after the
   * families: the {@code Add(WeekDay, 1)} shape keeps its dedicated calendar node because the
   * calendar arms come first in the chain.
   */
  private static VarkaFamilyArm arithmeticArm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      // Spark's greatest/least are n-ary; the null-skipping algebra is associative, so a left
      // fold into the binary IR nodes is exact.
      case Greatest g -> () -> VarkaConditionCompiler.foldPick(
          g, g.children(), inputs, literals, sink, VarkaNodeCompiler::greatest);
      case Least l -> () -> VarkaConditionCompiler.foldPick(
          l, l.children(), inputs, literals, sink, VarkaNodeCompiler::least);
      // extract(DAYOFWEEK_ISO) / date_part('DOW_ISO'): the analyzer spells them Add(WeekDay(d), 1),
      // and so does a hand-written weekday(d) + 1. One narrow arm, either operand order, and
      // nothing else: integer arithmetic over an output is out of scope for this compiler. Int32
      // arithmetic over int-valued operands - a fused field, an IntegerType column, an int
      // literal, or nested arithmetic. Placed after the `Add(WeekDay, 1)` arm of the calendar
      // family so that shape keeps its cheaper dedicated node.
      case Add a when isInt(a) && !VarkaChronoCompiler.isDayOfWeekIso(a) ->
          () -> intArith(IntOp.ADD, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      case Subtract a when isInt(a) ->
          () -> intArith(IntOp.SUB, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      case Multiply a when isInt(a) ->
          () -> intArith(IntOp.MUL, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      // The integral division family's int forms (VARKA-30): `%`, `try_mod` and `pmod` over two
      // INT operands, through the double route. Each node's own failOnError says what a zero
      // divisor does: Remainder raises under ANSI only, so `try_mod` nulls as the legacy mode
      // does; Pmod raises under ANSI and TRY, though no SQL function builds a TRY one.
      case Remainder m when isInt(m) -> () -> intDivide(
          DivKind.REM, m.failOnError(), m.left(), m.right(), m, inputs, literals, sink);
      case Pmod m when isInt(m) -> () -> intDivide(
          DivKind.PMOD, m.failOnError(), m.left(), m.right(), m, inputs, literals, sink);
      // The same two over two TINYINT or SMALLINT operands, whose result is their type: the int
      // node over the operands widened, narrowed back. Every narrow remainder and `pmod` fits
      // the narrow type, and the int `pmod`'s wrap at `r + n` never happens between two widened
      // narrow values, so the int answer is Spark's narrow one (VARKA-30 2.2).
      case Remainder m when isNarrow(m) -> () -> narrowDivide(
          DivKind.REM, m.failOnError(), m.left(), m.right(), m, inputs, literals, sink);
      case Pmod m when isNarrow(m) -> () -> narrowDivide(
          DivKind.PMOD, m.failOnError(), m.left(), m.right(), m, inputs, literals, sink);
      // `div` is a BIGINT over two operands cast to BIGINT (IntegralDivisionTypeCoercion); over
      // two int-valued ones it divides at the int lane and widens (VARKA-30 2.1), and over any
      // other BIGINT operand at the long lane. The guard reads the operands'
      // types, so a DECIMAL `div` stays unclaimed, and an interval one is the interval family's.
      case IntegralDivide d when isLong(d.left()) && isLong(d.right()) -> () ->
          isIntValued(d.left()) && isIntValued(d.right())
              ? intQuotient(d, inputs, literals, sink)
              : longDivide(DivKind.QUOT, d.failOnError(), d.left(), d.right(), d, inputs,
                  literals, sink);
      // `%`, `try_mod` and `pmod` over two BIGINT operands.
      case Remainder m when isLong(m) -> () -> longDivide(
          DivKind.REM, m.failOnError(), m.left(), m.right(), m, inputs, literals, sink);
      case Pmod m when isLong(m) -> () -> longDivide(
          DivKind.PMOD, m.failOnError(), m.left(), m.right(), m, inputs, literals, sink);
      // BIGINT arithmetic (VARKA-104): the int arms' nodes on the long lane, with the overflow
      // test at 64 bits. A checked sum or difference keeps its test unless the long lattice
      // bounds every leaf (`CAST(i AS BIGINT) + 1`); a bare bigint column is unbounded, so
      // `l + 1` keeps it. A checked multiply fuses only where the bound rules out overflow.
      case Add a when isLong(a) ->
          () -> intArith(IntOp.ADD, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      case Subtract a when isLong(a) ->
          () -> intArith(IntOp.SUB, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      case Multiply a when isLong(a) ->
          () -> intArith(IntOp.MUL, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      // The narrow lanes' arithmetic (VARKA-330): a `TINYINT` or `SMALLINT` operation wraps at
      // its own width, and its three modes are Spark's there rather than at 32 bits. The result
      // type is the left operand's, so both operands are of the node's narrow type after
      // analysis; a hand-built tree that pairs two lanes declines in `arithOver` instead of
      // building a node whose constructor would throw.
      case Add a when isNarrow(a) -> () -> narrowArith(
          IntOp.ADD, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      case Subtract a when isNarrow(a) -> () -> narrowArith(
          IntOp.SUB, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      case Multiply a when isNarrow(a) -> () -> narrowArith(
          IntOp.MUL, a.evalMode(), a.left(), a.right(), a, inputs, literals, sink);
      // The two casts between the int and the long lane (VARKA-28), and with them every
      // implicit promotion Catalyst's type coercion inserts where an int meets a bigint:
      // `i < l` arrives as `CAST(i AS BIGINT) < l`. Widening is a sign extension, exact in every
      // mode. Narrowing keeps the low 32 bits under LEGACY; under ANSI a value past the int range
      // raises CAST_OVERFLOW, which the kernel cannot, so a range guard of the int range declines
      // the batch and the row engine raises it on the row; TRY declines (VARKA-332).
      case Cast c when isInt(c) && DataTypes.LongType.equals(c.child().dataType()) ->
          () -> narrowing(c, inputs, literals, sink);
      case Cast c when DataTypes.LongType.equals(c.dataType()) && isInt(c.child()) ->
          () -> intOperand(c.child(), inputs, literals, sink)
              .map(x -> (VarkaVectorIR) new WidenLane(x));
      // The casts between DATE and TIMESTAMP_NTZ (VARKA-338), and with them the coercion that
      // makes `d < ntz` a comparison of `CAST(d AS TIMESTAMP_NTZ)` with the NTZ value. Neither
      // reads the session zone: Spark converts at UTC both ways. The identity cast is its child.
      case Cast c when VarkaTypes.isNtz(c.dataType())
          && DataTypes.DateType.equals(c.child().dataType()) ->
          () -> ntzOfDate(c, inputs, literals, sink);
      case Cast c when DataTypes.DateType.equals(c.dataType())
          && VarkaTypes.isNtz(c.child().dataType()) ->
          () -> dateOfNtz(c, inputs, literals, sink);
      case Cast c when VarkaTypes.isNtz(c.dataType())
          && VarkaTypes.isNtz(c.child().dataType()) ->
          () -> compileNode(c.child(), inputs, literals, sink);
      // The identity cast of a TIMESTAMP is its child, as the TIMESTAMP_NTZ one is, and reads no
      // time zone. The optimizer removes it from every plan, so only a tree built by hand holds
      // one.
      case Cast c when VarkaTypes.isLtz(c.dataType())
          && VarkaTypes.isLtz(c.child().dataType()) ->
          () -> compileNode(c.child(), inputs, literals, sink);
      // A narrow value promoted to the int lane, which is what Catalyst's coercion inserts where
      // a TINYINT or SMALLINT meets an int - `greatest(y1, y2) < i` arrives as
      // `CAST(greatest(y1, y2) AS INT) < i`, and `y1 + i` as an int add of the cast (VARKA-329).
      // The widening is a sign extension, exact in every mode, and the emitter's load already
      // reads the narrow column into the int species, so the conversion costs no instruction.
      case Cast c when isInt(c) && isNarrow(c.child()) ->
          () -> compileNode(c.child(), inputs, literals, sink)
              .map(x -> (VarkaVectorIR) new WidenLane(x, LaneType.INT));
      case UnaryMinus n when isInt(n) ->
          // `try_negative` is a guard under a WRAP node, so the mode is only WRAP or FAIL here.
          // Negation overflows on exactly one value, `Int.MinValue`, so any bound at all rules
          // it out and the check comes off - the same reasoning the binary arms use, on a
          // narrower fact.
          () -> intOperand(n.child(), inputs, literals, sink).map(x -> {
            boolean checked = n.failOnError() && !boundedByIntMax(x, literals, sink);
            return (VarkaVectorIR) new IntNeg(checked ? Overflow.FAIL : Overflow.WRAP, x);
          });
      // `abs` over an int is the negation's node with its `abs` flag, on the same terms: Spark's
      // `x < 0 ? negateExact(x) : x` under ANSI and `Math.abs` otherwise, whose
      // `abs(Int.MinValue)` is `Int.MinValue`. The one overflowing input is the minimum, so any
      // bound on the operand takes the ANSI check off. `try_abs` is a guard
      // under a WRAP node, so the mode is WRAP or FAIL.
      case Abs a when isInt(a) -> () -> intOperand(a.child(), inputs, literals, sink).map(x -> {
        boolean checked = a.failOnError() && !boundedByIntMax(x, literals, sink);
        return (VarkaVectorIR) new IntNeg(checked ? Overflow.FAIL : Overflow.WRAP, x, true);
      });
      // The long negation and `abs` (VARKA-104): the one overflowing input is `Long.MinValue`,
      // checked under ANSI unless the long lattice rules it out. The `try_` forms guard the
      // operand, so the mode is WRAP or FAIL; `abs` is `x < 0 ? negateExact(x) : x` under ANSI
      // and `Math.abs` otherwise, whose `abs(Long.MinValue)` is `Long.MinValue`.
      case UnaryMinus n when isLong(n) -> () -> longOperand(n.child(), inputs, literals, sink)
          .flatMap(x -> twoLaneChecked(new IntNeg(
              longNegationMode(n.failOnError(), x, literals, sink), x), n, sink));
      case Abs a when isLong(a) -> () -> longOperand(a.child(), inputs, literals, sink)
          .flatMap(x -> twoLaneChecked(new IntNeg(
              longNegationMode(a.failOnError(), x, literals, sink), x, true), a, sink));
      // A narrow negation is the same node at its own width (VARKA-330): `-(-128Y)` is the byte
      // that the negation cannot represent, so the check is on the lane's minimum. The `try_` forms
      // guard the operand here too, so the mode is WRAP or FAIL; ANSI always keeps the check,
      // since a narrow column's range contains the minimum that overflows.
      case UnaryMinus n when isNarrow(n) -> () -> narrowOperand(
          n.child(), VarkaTypes.lane(n.dataType()).orElseThrow(), inputs, literals, sink)
          .map(x -> (VarkaVectorIR) new IntNeg(
              n.failOnError() ? Overflow.FAIL : Overflow.WRAP, x));
      // `abs` over a narrow lane is the negation's node with its `abs` flag: Spark's
      // `x < 0 ? negateExact(x) : x`, whose legacy form is `(byte) Math.abs(x)` - `abs(-128Y)`
      // is `-128Y` there. Its one overflowing input is the negation's, the lane's minimum, so
      // under ANSI the check is the negation's too. `try_abs` guards the operand.
      case Abs a when isNarrow(a) -> () -> narrowOperand(
          a.child(), VarkaTypes.lane(a.dataType()).orElseThrow(), inputs, literals, sink)
          .map(x -> (VarkaVectorIR) new IntNeg(
              a.failOnError() ? Overflow.FAIL : Overflow.WRAP, x, true));
      // `try_abs` and `try_negative` over an integral value (VARKA-779): Spark's `AbsOrNull` and
      // `NegateOrNull`, which are NULL on the lane's minimum, the one input whose negation
      // overflows, and the plain operation elsewhere, in every evaluation mode. The operand is
      // guarded to null that one value and the node over it wraps, which it never does then.
      case AbsOrNull a when isInt(a) -> () -> tryNegation(
          a, intOperand(a.child(), inputs, literals, sink), true, literals, sink);
      case NegateOrNull n when isInt(n) -> () -> tryNegation(
          n, intOperand(n.child(), inputs, literals, sink), false, literals, sink);
      case AbsOrNull a when isLong(a) -> () -> tryNegation(
          a, longOperand(a.child(), inputs, literals, sink), true, literals, sink);
      case NegateOrNull n when isLong(n) -> () -> tryNegation(
          n, longOperand(n.child(), inputs, literals, sink), false, literals, sink);
      case AbsOrNull a when isNarrow(a) -> () -> tryNegation(a, narrowOperand(
          a.child(), VarkaTypes.lane(a.dataType()).orElseThrow(), inputs, literals, sink),
          true, literals, sink);
      case NegateOrNull n when isNarrow(n) -> () -> tryNegation(n, narrowOperand(
          n.child(), VarkaTypes.lane(n.dataType()).orElseThrow(), inputs, literals, sink),
          false, literals, sink);
      // The bitwise family (VARKA-335): one lane-wise operation at the operand's width, which
      // neither overflows nor nulls a valid lane, so the evaluation mode does not reach it.
      // The same three operations at a narrow type (VARKA-329, row 335b): `tinyint & tinyint` is a
      // tinyint, and the operation of two sign-extended values is sign-extended, so it is one
      // lanewise operation on the narrow lane (or on the int lane that holds it, widened arm)
      // with no reduction of its own and in no evaluation mode.
      case BitwiseAnd b when isNarrow(b) ->
          () -> narrowBitOp(BitOpKind.AND, b, b.left(), b.right(), inputs, literals, sink);
      case BitwiseOr b when isNarrow(b) ->
          () -> narrowBitOp(BitOpKind.OR, b, b.left(), b.right(), inputs, literals, sink);
      case BitwiseXor b when isNarrow(b) ->
          () -> narrowBitOp(BitOpKind.XOR, b, b.left(), b.right(), inputs, literals, sink);
      // `~x` at a narrow width is `x ^ -1`, the literal on the operand's narrow lane.
      case BitwiseNot b when isNarrow(b) -> () -> {
        LaneType lane = VarkaTypes.lane(b.dataType()).orElseThrow();
        return narrowOperand(b.child(), lane, inputs, literals, sink)
            .map(x -> (VarkaVectorIR) new BitOp(BitOpKind.XOR, x, slot(-1, lane, literals)));
      };
      // `bit_count` of a narrow value is the int `bit_count` of its sign extension: a 64-bit
      // popcount of the sign-extended value, which is what the int node already computes. The
      // widening is the one a `CAST(x AS INT)` is, free after a narrow load.
      case BitwiseCount c when isNarrow(c.child()) -> () -> {
        LaneType lane = VarkaTypes.lane(c.child().dataType()).orElseThrow();
        return narrowOperand(c.child(), lane, inputs, literals, sink)
            .map(x -> (VarkaVectorIR) new BitCount(new WidenLane(x, LaneType.INT)));
      };
      case BitwiseAnd b when onBitLane(b) ->
          () -> bitOp(BitOpKind.AND, b.left(), b.right(), inputs, literals, sink);
      case BitwiseOr b when onBitLane(b) ->
          () -> bitOp(BitOpKind.OR, b.left(), b.right(), inputs, literals, sink);
      case BitwiseXor b when onBitLane(b) ->
          () -> bitOp(BitOpKind.XOR, b.left(), b.right(), inputs, literals, sink);
      // `~x` is `x ^ -1`, the literal on the operand's lane.
      case BitwiseNot b when isInt(b) -> () -> intOperand(b.child(), inputs, literals, sink)
          .map(x -> new BitOp(BitOpKind.XOR, x, intSlot(-1, literals)));
      case BitwiseNot b when isLong(b) -> () -> longOperand(b.child(), inputs, literals, sink)
          .map(x -> new BitOp(BitOpKind.XOR, x, sink.longSlot(-1L)));
      case ShiftLeft s when onBitLane(s) ->
          () -> shift(BitOpKind.SHL, s.left(), s.right(), inputs, literals, sink);
      case ShiftRight s when onBitLane(s) ->
          () -> shift(BitOpKind.SHR, s.left(), s.right(), inputs, literals, sink);
      case ShiftRightUnsigned s when onBitLane(s) ->
          () -> shift(BitOpKind.USHR, s.left(), s.right(), inputs, literals, sink);
      case BitwiseCount c when isInt(c.child()) ->
          () -> intOperand(c.child(), inputs, literals, sink).map(BitCount::new);
      // The long lane's count is an int computed in the long lane, at most 64: a NarrowLane over
      // the popcount, at an output root and under another node alike.
      case BitwiseCount c when isLong(c.child()) -> () -> longOperand(c.child(), inputs, literals,
          sink).map(x -> new VarkaConversionNodes.NarrowLane(new BitCount(x)));
      // `bit_count` of a boolean is 1 or 0, null where the boolean is: the value of the
      // condition, which is what `CAST(b AS INT)` is.
      case BitwiseCount c when DataTypes.BooleanType.equals(c.child().dataType()) ->
          () -> boolCount(c, inputs, literals, sink);
      // `bit_get` and its alias `getbit`, a TINYINT result at every target type.
      case BitwiseGet g -> () -> bitGet(g, inputs, literals, sink);
      case StaticInvoke si when isBitmap(si) -> () -> bitmap(si, inputs, literals, sink);
      default -> null;
    };
  }

  /** Whether a bitwise or shift expression's value is on a lane: an int or a bigint. */
  private static boolean onBitLane(Expression e) {
    return isInt(e) || isLong(e);
  }

  private static boolean isLong(Expression e) {
    return DataTypes.LongType.equals(e.dataType());
  }

  /** The operand on {@code e}'s own lane: the int operand rule, or a long-lane read. */
  private static Optional<VarkaVectorIR> laneOperand(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return isLong(e) ? longOperand(e, inputs, literals, sink)
        : intOperand(e, inputs, literals, sink);
  }

  /**
   * An operand on the long lane: a {@code bigint} column or literal, or a long-valued node. One
   * that compiles onto the int lane is a width conversion, which declines with its reason.
   */
  static Optional<VarkaVectorIR> longOperand(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> compiled = compileNode(e, inputs, literals, sink);
    if (compiled.isPresent() && compiled.get().laneType() != LaneType.LONG) {
      return sink.decline("a bigint operand computed on the int lane", e);
    }
    return compiled;
  }

  /** {@link #bitOp} for the operands of a narrow type: both on {@code whole}'s narrow lane. */
  private static Optional<VarkaVectorIR> narrowBitOp(
      BitOpKind op,
      Expression whole,
      Expression l,
      Expression r,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    LaneType lane = VarkaTypes.lane(whole.dataType()).orElseThrow();
    Optional<VarkaVectorIR> x = narrowOperand(l, lane, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    return narrowOperand(r, lane, inputs, literals, sink)
        .map(y -> (VarkaVectorIR) new BitOp(op, x.get(), y));
  }

  private static Optional<VarkaVectorIR> bitOp(
      BitOpKind op,
      Expression l,
      Expression r,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> x = laneOperand(l, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    return laneOperand(r, inputs, literals, sink).map(y -> new BitOp(op, x.get(), y));
  }

  /**
   * A shift: the value on its lane and the count, an {@code INT}, on the same one. At the int
   * lane the count is any int operand. At the long lane an int literal count is the same count
   * as a long literal, since the shift reads only its low six bits and Java widens the int count
   * by its sign; any other int count is widened to the long lane by sign extension, which keeps
   * the low six bits Java's {@code long << int} reads, so a count of -1 or 64 or
   * {@code Integer.MIN_VALUE} is answered as the row engine answers it.
   */
  private static Optional<VarkaVectorIR> shift(
      BitOpKind op,
      Expression value,
      Expression count,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (isInt(value)) {
      return bitOp(op, value, count, inputs, literals, sink);
    }
    Optional<VarkaVectorIR> x = longOperand(value, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    if (count instanceof Literal l && l.value() instanceof Integer n) {
      return Optional.of(new BitOp(op, x.get(), sink.longSlot(n.longValue())));
    }
    return intOperand(count, inputs, literals, sink)
        .map(c -> new BitOp(op, x.get(), new WidenLane(c)));
  }

  /**
   * {@code bit_count} of a {@code BOOLEAN}: Spark's {@code b ? 1 : 0}, null where {@code b} is,
   * which is {@link CondValue} of the condition at the int lane. A condition of boolean leaves
   * alone reads no value and so is read at the int lane wherever it was compiled; any other is
   * taken as a value on its operands' lane - a narrow one lifted to the int lane first, a long
   * one narrowed after, a 0 or a 1 either way. A floating condition has no value node.
   */
  private static Optional<VarkaVectorIR> boolCount(
      BitwiseCount c, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Cond> compiled = VarkaConditionCompiler.compileCond(c.child(), inputs, literals,
        sink);
    if (compiled.isEmpty()) {
      return Optional.empty();
    }
    Cond cond = compiled.get();
    if (cond.laneType().isFloating()) {
      return sink.decline("bit_count of a condition on the " + cond.laneType() + " lane", c);
    }
    Optional<Cond> relaned = VarkaIntegralCastCompiler.onLane(cond, LaneType.INT);
    if (relaned.isPresent()) {
      return Optional.of(new CondValue(relaned.get(), LaneType.INT));
    }
    Cond lifted = VarkaConditionCompiler.onIntLane(cond);
    VarkaVectorIR value = new CondValue(lifted, lifted.laneType());
    return Optional.of(lifted.laneType() == LaneType.INT ? value : new NarrowLane(value));
  }

  /**
   * {@code bit_get(x, pos)}: Spark's {@code (byte) (((long) x >> pos) & 1)}, after a check that
   * raises {@code BIT_POSITION_RANGE} unless {@code pos} is in {@code [0, w)}, {@code w} the
   * width of {@code x}'s type, in every evaluation mode. The shift and the mask run at the int
   * lane for a {@code TINYINT}, {@code SMALLINT} or {@code INT} target - a narrow one widened by
   * its sign, whose bits below {@code w} are its own - and at the long lane for a
   * {@code BIGINT}, and the 0 or 1 is narrowed to the byte Spark types it as.
   *
   * <p>A literal position outside the range declines, since every valid row raises on it. Any
   * other position is guarded by {@code [0, w - 1]}, which declines a batch holding a live lane
   * outside it so that the row engine raises Spark's error on the row; under the guard the
   * vector shift's count mask (five bits at the int lane, six at the long) is never reached.
   * The guard reads the position's own validity, so a batch whose out-of-range position sits on
   * a row with a null target declines too, where Spark answers null: the row engine then
   * answers that row, at a declined batch's cost.
   */
  private static Optional<VarkaVectorIR> bitGet(
      BitwiseGet g, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Expression target = g.left();
    Optional<LaneType> targetLane = isInt(target) || isLong(target) || isNarrow(target)
        ? VarkaTypes.lane(target.dataType()) : Optional.empty();
    if (targetLane.isEmpty()) {
      return sink.decline("bit_get of a " + target.dataType().simpleString(), g);
    }
    boolean wide = targetLane.get() == LaneType.LONG;
    int width = target.dataType().defaultSize() * Byte.SIZE;
    Integer fixed = g.right() instanceof Literal l && l.value() instanceof Integer p ? p : null;
    if (fixed != null && (fixed < 0 || fixed >= width)) {
      return sink.decline("bit_get position " + fixed + " outside [0, " + width
          + "), which Spark raises on", g);
    }
    Optional<VarkaVectorIR> value = switch (targetLane.get()) {
      case LONG -> longOperand(target, inputs, literals, sink);
      case INT -> intOperand(target, inputs, literals, sink);
      case BYTE, SHORT -> narrowOperand(target, targetLane.get(), inputs, literals, sink)
          .map(x -> (VarkaVectorIR) new WidenLane(x, LaneType.INT));
      case FLOAT, DOUBLE -> throw VarkaErrors.illegalState("a floating bit_get target");
    };
    if (value.isEmpty()) {
      return value;
    }
    Optional<VarkaVectorIR> count;
    if (fixed != null) {
      count = Optional.of(wide ? sink.longSlot(fixed.longValue()) : intSlot(fixed, literals));
    } else {
      count = intOperand(g.right(), inputs, literals, sink).map(c -> {
        VarkaVectorIR guarded = new GuardedRange(c, 0, width - 1);
        return wide ? new WidenLane(guarded) : guarded;
      });
    }
    return count.map(k -> {
      VarkaVectorIR one = wide ? sink.longSlot(1L) : intSlot(1, literals);
      VarkaVectorIR bit = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, value.get(), k), one);
      return new NarrowLane(bit, LaneType.BYTE);
    });
  }

  /** Whether {@code si} is the replacement of {@code bitmap_bucket_number} or its sibling. */
  static boolean isBitmap(StaticInvoke si) {
    return si.staticObject() == BitmapExpressionUtils.class && si.arguments().size() == 1
        && (si.functionName().equals("bitmapBucketNumber")
            || si.functionName().equals("bitmapBitPosition"));
  }

  /**
   * {@code bitmap_bucket_number} and {@code bitmap_bit_position}, from Spark's
   * {@code BitmapExpressionUtils}: for {@code v > 0} the bucket is {@code 1 + (v - 1) / N} and the
   * position {@code (v - 1) % N}, otherwise {@code v / N} and {@code (-v) % N}, with
   * {@code N = 2^15}. Both arms divide a non-negative magnitude {@code w}: {@code v - 1} when
   * {@code v > 0} and {@code -v} otherwise, which wraps only at {@code Long.MIN_VALUE}, where
   * {@code -v} is {@code 2^63} read unsigned. So the position is {@code w & (N - 1)} on both arms,
   * and with {@code q = w >>> 15} the bucket is {@code q + 1} or {@code -q}, Java's truncating
   * quotient of a non-positive {@code v}; {@code sql/varka/proofs/bitmap.smt2} proves both over
   * every long. One blend for {@code w} and one for the bucket, no division.
   */
  private static Optional<VarkaVectorIR> bitmap(
      StaticInvoke si, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Expression arg = si.arguments().apply(0);
    if (!isLong(arg)) {
      return sink.decline("a bitmap function over a " + arg.dataType().simpleString(), si);
    }
    return longOperand(arg, inputs, literals, sink).map(v -> {
      var positive = new Compare(CompareOp.GT, v, sink.longSlot(0L));
      VarkaVectorIR w = new IfElse(positive,
          new IntArith(IntOp.SUB, Overflow.WRAP, v, sink.longSlot(1L)),
          new IntNeg(Overflow.WRAP, v));
      if (si.functionName().equals("bitmapBitPosition")) {
        return new BitOp(BitOpKind.AND, w, sink.longSlot((1L << BITMAP_SHIFT) - 1));
      }
      VarkaVectorIR q = new BitOp(BitOpKind.USHR, w, sink.longSlot(BITMAP_SHIFT));
      return new IfElse(positive, new IntArith(IntOp.ADD, Overflow.WRAP, q, sink.longSlot(1L)),
          new IntNeg(Overflow.WRAP, q));
    });
  }

  /** {@code CAST(bigint AS INT)} in its evaluation mode; see the arm in {@link #arithmeticArm}. */
  private static Optional<VarkaVectorIR> narrowing(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Overflow mode = overflowOf(c.evalMode());
    return compileNode(c.child(), inputs, literals, sink).flatMap(x -> {
      if (x.laneType() != LaneType.LONG) {
        return sink.decline("a bigint operand that is not on the long lane", c);
      }
      VarkaVectorIR guarded = mode == Overflow.WRAP
          ? x : new GuardedRange(x, Integer.MIN_VALUE, Integer.MAX_VALUE, mode);
      return Optional.of((VarkaVectorIR) new NarrowLane(guarded));
    });
  }

  /** Microseconds in a day: a {@code DATE}'s unit in a {@code TIMESTAMP_NTZ}'s. */
  private static final long MICROS_PER_DAY = 86_400_000_000L;

  /**
   * The last day whose midnight is a long count of microseconds, and so the bound of the days
   * {@code CAST(d AS TIMESTAMP_NTZ)} converts without overflow: {@code Long.MAX_VALUE / 86.4e9}.
   */
  private static final long LAST_NTZ_DAY = Long.MAX_VALUE / MICROS_PER_DAY;

  /**
   * {@code CAST(d AS TIMESTAMP_NTZ)}: the day widened to the long lane and multiplied by the
   * microseconds of a day, which is Spark's {@code daysToMicros(d, UTC)}. Spark computes it with
   * {@code Math.multiplyExact} in every evaluation mode, so a day past {@link #LAST_NTZ_DAY}
   * raises under LEGACY and ANSI and is null under TRY ({@code try_cast} catches the throw), and
   * so does one before {@code -LAST_NTZ_DAY}. The long lane has no checked multiply, so the day is
   * guarded instead: a batch holding a live day outside the bound goes to the row engine, which
   * raises or nulls on that row, and inside it the wrapping multiply is exact. Under TRY that is a
   * correct answer computed slower.
   */
  private static Optional<VarkaVectorIR> ntzOfDate(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return compileNode(c.child(), inputs, literals, sink).flatMap(d -> {
      if (d.laneType() != LaneType.INT) {
        return sink.decline("a date operand that is not on the int lane", c);
      }
      return Optional.of(midnightOf(ntzMidnightDay(d), sink));
    });
  }

  /** Whether the midnight of {@code day} is a long count of microseconds, as an NTZ value. */
  static boolean hasNtzMidnight(long day) {
    return -LAST_NTZ_DAY <= day && day <= LAST_NTZ_DAY;
  }

  /**
   * The midnight of a day on the long lane as an NTZ count: {@code day * 86.4e9}, wrapping. It is
   * exact for a day {@link #hasNtzMidnight} admits, which the caller guards or checks.
   */
  static VarkaVectorIR midnightOf(VarkaVectorIR day, DeclineSink sink) {
    return new IntArith(IntOp.MUL, Overflow.WRAP, day, sink.longSlot(MICROS_PER_DAY));
  }

  /** {@code day} widened to the long lane and held to the days {@link #hasNtzMidnight} admits. */
  static VarkaVectorIR ntzMidnightDay(VarkaVectorIR day) {
    return new GuardedRange(new WidenLane(day), -LAST_NTZ_DAY, LAST_NTZ_DAY);
  }

  /**
   * {@code CAST(ntz AS DATE)}: the UTC date of the microsecond count, Spark's
   * {@code microsToDays(t, UTC)}, which is {@code floorDiv(t, 86.4e9)} ({@link #floorDivLong}).
   * Every quotient is a day in {@code [-106,751,992, 106,751,991]}, so the narrowing to the int
   * lane is exact, and the cast cannot fail in any mode.
   */
  private static Optional<VarkaVectorIR> dateOfNtz(
      Cast c,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return compileNode(c.child(), inputs, literals, sink).flatMap(t -> {
      if (t.laneType() != LaneType.LONG) {
        return sink.decline("a timestamp_ntz operand that is not on the long lane", c);
      }
      return Optional.of(dateOfLocal(t, sink));
    });
  }

  /**
   * The date of {@code local}, a local time in microseconds, as {@link #dateOfNtz} has it: a
   * {@code TIMESTAMP_NTZ}'s count, or a {@code TIMESTAMP} in the session time zone
   * ({@link VarkaZoneCompiler#toLocal}).
   */
  static VarkaVectorIR dateOfLocal(VarkaVectorIR local, DeclineSink sink) {
    return new NarrowLane(floorDivLong(local, MICROS_PER_DAY, sink));
  }

  /**
   * {@code Math.floorDiv(x, divisor)} over every long {@code x}, for a positive even divisor: a
   * power of two is the shift alone, and any other needs its odd part to keep the shifted dividend
   * inside {@link ConstDivide}'s exact range (`VARKA-338.md`
   * 2.3, `long_divide.smt2`). The divisor is {@code 2^k * m} with {@code m} odd: an arithmetic
   * shift right by {@code k} is the floor division by {@code 2^k} and leaves a magnitude of at
   * most {@code 2^(63 - k)}; a negative value is then moved down by {@code m - 1}, so that the
   * truncating {@code ConstDivide} by {@code m} floors; and two floor divisions by positive
   * integers are one, by their product. {@code 86,400,000,000 = 2^13 * 10,546,875}, whose shifted
   * magnitude is under {@code 2^50 + 2^24}. An odd divisor is refused: unshifted, the dividend
   * is every long, past that range.
   */
  static VarkaVectorIR floorDivLong(VarkaVectorIR x, long divisor, DeclineSink sink) {
    if (divisor <= 0 || (divisor & 1) == 1) {
      throw VarkaErrors.illegalArgument("no exact floor division of a long by " + divisor
          + ": the divisor must be positive and even");
    }
    int k = Long.numberOfTrailingZeros(divisor);
    long odd = divisor >> k;
    VarkaVectorIR y = new BitOp(BitOpKind.SHR, x, sink.longSlot(k));
    if (odd == 1) {
      return y;
    }
    long bound = (1L << (63 - k)) + odd;
    if (bound > ConstDivide.EXACT_DIVIDEND_BOUND) {
      throw VarkaErrors.illegalArgument("no exact floor division of a long by " + divisor
          + ": its odd part leaves the shifted dividend past the exact range");
    }
    VarkaVectorIR down = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, y, sink.longSlot(63)),
        sink.longSlot(1 - odd));
    return new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, y, down), odd, bound);
  }

  /**
   * {@code Math.floorDiv(x, unit)} over every long {@code x}, for the microseconds of a
   * millisecond or of a second. {@link #floorDivLong} refuses both: their odd parts, 125 and
   * 15,625, leave a shifted dividend past {@link ConstDivide}'s exact range. So the shifted count
   * is cut in two, and only a remainder of 40 bits or fewer is divided.
   *
   * <p>With {@code unit = 2^k * m}, {@code y = x >> k}, {@code h = y >> 32}, {@code l} the low 32
   * bits of {@code y} and {@code 2^32 = A * m + B}:
   *
   * <pre>floorDiv(x, unit) = floorDiv(h * 2^32 + l, m) = h * A + floorDiv(h * B + l, m)</pre>
   *
   * <p>{@code h} is at least {@code -K}, {@code K = 2^(31 - k)}, so adding {@code K * m} makes the
   * last dividend non-negative, where the truncating division floors, and its quotient is
   * {@code K} too great. Nothing here wraps. The split is the one vechrono's {@code EpochUnits}
   * divides by. {@code long_divide.smt2} holds each step for both units.
   */
  static VarkaVectorIR floorDivUnit(VarkaVectorIR x, long unit, DeclineSink sink) {
    if (unit != DateTimeConstants.MICROS_PER_MILLIS
        && unit != DateTimeConstants.MICROS_PER_SECOND) {
      throw VarkaErrors.illegalArgument("no split floor division by " + unit
          + ": the divisor must be the microseconds of a millisecond or of a second");
    }
    int k = Long.numberOfTrailingZeros(unit);
    long odd = unit >> k;
    long low = 1L << 32;
    long bias = 1L << (31 - k);
    VarkaVectorIR high = new BitOp(BitOpKind.SHR, x, sink.longSlot(k + 32));
    VarkaVectorIR rest = new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.ADD, Overflow.WRAP,
            new IntArith(IntOp.MUL, Overflow.WRAP, high, sink.longSlot(low % odd)),
            new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, sink.longSlot(k)),
                sink.longSlot(low - 1))),
        sink.longSlot(bias * odd));
    // Above every dividend: the greatest high half's part, the bias and the low half.
    long bound = bias * (low % odd + odd) + low;
    return new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.MUL, Overflow.WRAP, high, sink.longSlot(low / odd)),
        new IntArith(IntOp.SUB, Overflow.WRAP, new ConstDivide(rest, odd, bound),
            sink.longSlot(bias)));
  }

  /**
   * The microsecond of the day of an NTZ count {@code t}, {@code Math.floorMod(t, D)}: the count
   * less its day times {@code D}. The product wraps only at the lowest day, where the difference
   * wraps back, so the result is exact modulo {@code 2^64} and lies in {@code [0, D)}; that it is
   * the floor remainder for every long is a claim of {@code long_divide.smt2} (VARKA-340).
   */
  static VarkaVectorIR microsOfDay(VarkaVectorIR t, DeclineSink sink) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, t, new IntArith(IntOp.MUL, Overflow.WRAP,
        floorDivLong(t, MICROS_PER_DAY, sink), sink.longSlot(MICROS_PER_DAY)));
  }

  /**
   * The date of a local time as a calendar node's day: {@code day}, the compiled cast to
   * {@code DATE} of a {@code TIMESTAMP_NTZ} or of a {@code TIMESTAMP}, whose narrowed quotient
   * {@link #dateOfLocal} makes, held to
   * {@link VarkaRangeAnalysis#NTZ_MIN_DAYS} to {@code NARROW_MAX_DAYS}, so the calendar lowering,
   * exact over the narrowed range only, sees a day inside it, and a batch holding a live day
   * outside goes to the row engine. The floor leaves a year of room under
   * {@code NARROW_MIN_DAYS} for the week forms' Thursday and a {@code trunc} to a year, which
   * move a day down. The plain cast keeps its unguarded form.
   */
  static VarkaVectorIR ntzDay(VarkaVectorIR day) {
    return new GuardedRange(day, VarkaRangeAnalysis.NTZ_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
  }

  /**
   * The whole {@code unit}s in {@code x} microseconds, truncated toward zero, for a unit of a day
   * or a week: the value of {@link #truncDivLong}, three nodes shallower. With the unit being
   * {@code 2^k * m}, a negative {@code x} is moved up by {@code 2^k - 1}, so that the shift by
   * {@code k} rounds toward zero as {@link ConstDivide} by {@code m} does, and two truncating
   * divisions by positive integers are one, by their product. The bias cannot overflow, and the
   * shifted magnitude is at most {@code 2^50}. {@code long_divide.smt2} proves both.
   */
  static VarkaVectorIR wholeUnitsOf(VarkaVectorIR x, long unit, DeclineSink sink) {
    if (unit != MICROS_PER_DAY && unit != 7 * MICROS_PER_DAY) {
      throw VarkaErrors.illegalArgument("no proof of a short division of a long by " + unit
          + ": the unit must be a day or a week");
    }
    int k = Long.numberOfTrailingZeros(unit);
    VarkaVectorIR bias = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, sink.longSlot(63)),
        sink.longSlot((1L << k) - 1));
    VarkaVectorIR shifted = new BitOp(BitOpKind.SHR,
        new IntArith(IntOp.ADD, Overflow.WRAP, x, bias), sink.longSlot(k));
    return new ConstDivide(shifted, unit >> k, (1L << (63 - k)) + 1);
  }

  /**
   * Java's truncating {@code x / divisor} over every long {@code x}, for a positive even divisor
   * {@link #floorDivLong} accepts: a negative dividend is moved up by {@code divisor - 1}, so
   * that the floor division truncates. {@code x + ((x >> 63) & (divisor - 1))} cannot overflow:
   * only a negative {@code x} gains anything, at most {@code divisor - 1}, and a value of at
   * most {@code -1} plus at most {@code divisor - 1} cannot pass {@code Long.MAX_VALUE}.
   * {@code long_divide.smt2} proves the identity (`VARKA-332.md` 2.4).
   */
  static VarkaVectorIR truncDivLong(VarkaVectorIR x, long divisor, DeclineSink sink) {
    VarkaVectorIR bias = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, sink.longSlot(63)),
        sink.longSlot(divisor - 1));
    return floorDivLong(new IntArith(IntOp.ADD, Overflow.WRAP, x, bias), divisor, sink);
  }

  /**
   * Whether {@code k} divides a day's microseconds, {@code D = 2^13 * 3^3 * 5^8}: the divisors
   * {@link #halfUpDivLong} takes, 504 of each sign. {@code Long.MIN_VALUE} is not one.
   */
  static boolean dividesDay(long k) {
    return k != 0 && MICROS_PER_DAY % k == 0;
  }

  /**
   * Guava's {@code LongMath.divide(x, k, HALF_UP)} over every long {@code x}, for a {@code k}
   * that {@link #dividesDay} with {@code |k| >= 2}: the day split of VARKA-103 2.4, no guard and
   * no bound on {@code x}.
   *
   * <p>With {@code m = |k|} and {@code h = m >> 1}, {@code HALF_UP(x / m)} is
   * {@code floor((x + b) / m)}: {@code b = h} rounds a non-negative {@code x}'s half up, and for a
   * negative {@code x}, whose half rounds down, {@code b = h - 1} when {@code m} is even and
   * {@code h} when it is odd (no half then), so an even {@code m}'s bias is {@code (x >> 63) + h},
   * with no choice on the sign whose condition would carry a guard under {@code x} to every lane.
   * That sum can leave the long, so the bias goes onto the remainder of the floor quotient by a
   * day instead: with {@code qF = floorDivLong(x, D)}
   * and the wrapping {@code rF = x - qF * D}, in {@code [0, D)}, the quotient is
   * {@code qF * (D / m) + (rF + b) / m}, since {@code m} divides {@code D}. {@code rF + b} lies
   * in {@code [0, 2D)}, so its division truncates as a floor, by a {@link ConstDivide} far
   * inside its bound or, for a power of two, a shift; no step leaves the long. A negative
   * {@code k} is the negation of the quotient by {@code m}, since {@code HALF_UP} rounds a half
   * away from zero on both sides; the quotient's magnitude is at most {@code 2^62}, so the
   * negation cannot overflow. The chain is ten nodes deep, eleven with the negation, so a
   * decimal literal's guard and multiply and an enclosing comparison or choice stay inside the
   * emitter's chain depth. {@code dt_arith.smt2} proves the form per divisor of its
   * {@code DT_DIVISORS}, with the second division modelled exactly; {@code long_divide.smt2}
   * states that division's {@link ConstDivide} for the coverage rows' divisors only.
   */
  static VarkaVectorIR halfUpDivLong(VarkaVectorIR x, long k, DeclineSink sink) {
    return halfUpRatioLong(x, 1, k, sink);
  }

  /**
   * {@code HALF_UP(x * n / k)} by {@link #halfUpDivLong}'s split, for a positive {@code n} with
   * {@code n * D + |k|} below 2^52: the product is taken after the split, on the quotient by a day
   * and on the remainder, {@code qF * (D / m) * n + (rF * n + b) / m}, so none is formed that can
   * leave the long. The sum wraps to the answer wherever the answer is a long.
   * {@code decimal_interval.smt2} proves it.
   */
  static VarkaVectorIR halfUpRatioLong(VarkaVectorIR x, long n, long k, DeclineSink sink) {
    if (!dividesDay(k) || k == 1 || k == -1) {
      throw VarkaErrors.illegalArgument("no day split for a division by " + k
          + ": the divisor must divide a day and not be 1 or -1");
    }
    long m = Math.abs(k);
    long h = m >> 1;
    VarkaVectorIR qF = floorDivLong(x, MICROS_PER_DAY, sink);
    VarkaVectorIR rF = new IntArith(IntOp.SUB, Overflow.WRAP, x,
        new IntArith(IntOp.MUL, Overflow.WRAP, qF, sink.longSlot(MICROS_PER_DAY)));
    boolean unsigned =
        sink.intervalFault() == IntervalFault.HALF_UP_BIAS_UNSIGNED;
    // An even m's bias is h less one for a negative x: x >> 63 is -1 there and 0 otherwise.
    // Arithmetic rather than a choice on the sign, since an IfElse's condition is computed on
    // every lane, so a guard under x (a decimal factor's) would condemn the batch from the
    // untaken arm of an enclosing CASE.
    VarkaVectorIR bias = (m & 1) == 1 || unsigned ? sink.longSlot(h)
        : new IntArith(IntOp.ADD, Overflow.WRAP,
            new BitOp(BitOpKind.SHR, x, sink.longSlot(63)), sink.longSlot(h));
    VarkaVectorIR scaled = n == 1 ? rF
        : new IntArith(IntOp.MUL, Overflow.WRAP, rF, sink.longSlot(n));
    VarkaVectorIR biased = new IntArith(IntOp.ADD, Overflow.WRAP, scaled, bias);
    VarkaVectorIR part = Long.bitCount(m) == 1
        ? new BitOp(BitOpKind.SHR, biased, sink.longSlot(Long.numberOfTrailingZeros(m)))
        : new ConstDivide(biased, m, (n + 1) * MICROS_PER_DAY);
    VarkaVectorIR days = n == 1 && m == MICROS_PER_DAY ? qF
        : new IntArith(IntOp.MUL, Overflow.WRAP, qF, sink.longSlot(MICROS_PER_DAY / m * n));
    VarkaVectorIR quotient = new IntArith(IntOp.ADD, Overflow.WRAP, days, part);
    return k > 0 ? quotient : new IntNeg(Overflow.WRAP, quotient);
  }

  private static VarkaVectorIR greatest(VarkaVectorIR left, VarkaVectorIR right) {
    return new VarkaChoiceNodes.Greatest(left, right);
  }

  private static VarkaVectorIR least(VarkaVectorIR left, VarkaVectorIR right) {
    return new VarkaChoiceNodes.Least(left, right);
  }

  private static boolean isInt(Expression e) {
    return DataTypes.IntegerType.equals(e.dataType());
  }

  /**
   * Whether {@code e}'s type is one a narrow lane carries: a {@code TINYINT} or a
   * {@code SMALLINT}. Its values are ints in a narrow lane, so its arithmetic wraps at eight or
   * sixteen bits rather than at the int lane's thirty-two.
   */
  private static boolean isNarrow(Expression e) {
    return VarkaTypes.lane(e.dataType()).filter(LaneType::isNarrow).isPresent();
  }

  /**
   * What no arm claimed: a column of another type declines by its type, a
   * {@code RuntimeReplaceable} compiles what would run, and anything else declines as
   * unsupported. An expression over a TIMESTAMP that no arm claims declines naming the row that
   * fuses it (VarkaZonedDeclines).
   */
  private static Optional<VarkaVectorIR> fallback(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    // A column no arm read: eligible to be forwarded as a whole entry. A type the registry holds
    // and no lane reads names its type and why - the row that builds an owed one, the decision
    // for a declined one (VARKA-494); any other column, an int one in a position that takes no
    // bare int among them, keeps the general reason.
    if (e instanceof BoundReference br) {
      return sink.decline(VarkaTypes.declineReason(br.dataType())
          .orElse("non-date column of type " + br.dataType().simpleString()), br);
    }
    // Defensive: a real query never carries an unreplaced RuntimeReplaceable this far (the
    // optimizer's ReplaceExpressions runs long before physical planning), but hand-built
    // expressions in tests and the plan-side fusion report can - compile what would run.
    if (e instanceof RuntimeReplaceable r) {
      return compileNode(r.replacement(), inputs, literals, sink);
    }
    return sink.decline(unclaimedReason(e, "unsupported expression"), e);
  }

  /** Why {@code e}, which no arm claims, declines: what names it, or {@code otherwise}. */
  static String unclaimedReason(Expression e, String otherwise) {
    // Legal under LEGACY alone. A cast of DATE to a floating type or to a decimal is refused
    // before this, by its own family.
    if (e instanceof Cast c && DataTypes.DateType.equals(c.child().dataType())
        && (c.dataType() instanceof IntegralType
            || DataTypes.BooleanType.equals(c.dataType()))) {
      return "a cast of DATE to " + c.dataType().sql() + ", always null";
    }
    return VarkaZonedDeclines.reason(e).orElse(otherwise);
  }

  /**
   * Spark's evaluation mode ({@code EvalMode.Value}, typed {@code Object} because scaladoc, which
   * Maven runs over the Java sources, cannot resolve a type nested in a Scala object) as the IR
   * spells it.
   */
  static Overflow overflowOf(Object mode) {
    var modes = EvalMode$.MODULE$;
    if (modes.LEGACY().equals(mode)) {
      return Overflow.WRAP;
    }
    if (modes.ANSI().equals(mode)) {
      return Overflow.FAIL;
    }
    if (modes.TRY().equals(mode)) {
      return Overflow.NULL;
    }
    throw VarkaErrors.illegalArgument("unknown evaluation mode " + mode);
  }

  /**
   * An operand of int arithmetic: an {@code IntegerType} column becomes the int column leaf, an
   * int literal a slot, and everything else goes through {@link #compileNode} - which yields the
   * fused int fields ({@code datediff}, the extractions, the ISO weekday) and nested arithmetic.
   * A {@code DateType} operand is refused here rather than silently treated as a day count:
   * {@code date + 1} is {@code DateAdd} and has its own arm.
   */
  static Optional<VarkaVectorIR> intOperand(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return intOperand(e, () -> "int arithmetic operand of type " + e.dataType().simpleString(),
        inputs, literals, sink);
  }

  /**
   * An int operand of a node that is not a day: a foldable int literal as a slot, a bare
   * {@code IntegerType} column as a column ref, and any other {@code IntegerType} expression
   * through {@link #compileNode}, which is where the fused int fields and the arithmetic arms
   * live. So {@code make_date(y + 1, m, d)} fuses, and an operand of the wrong type still
   * declines here with {@code position} in the reason rather than reaching an arm that would read
   * it as an int. The date column leaf of {@link #compileNode} is {@code DateType}-only, which is
   * why the two leaves here cannot be left to it.
   */
  static Optional<VarkaVectorIR> compileIntOperand(
      Expression e,
      String position,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return intOperand(e, () -> position + " is not an int column or literal", inputs, literals,
        sink);
  }

  /**
   * The rule both int operand forms share (VARKA-86): the int leaf, and any other
   * {@code IntegerType} expression through {@link #compileNode}; {@code notInt} is the position's
   * own reason for an operand of another type, built only when it declines.
   */
  private static Optional<VarkaVectorIR> intOperand(
      Expression e,
      Supplier<String> notInt,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> leaf = intLeaf(e, inputs, literals);
    if (leaf.isPresent()) {
      return leaf;
    }
    if (!DataTypes.IntegerType.equals(e.dataType())) {
      return sink.decline(notInt.get(), e);
    }
    return compileNode(e, inputs, literals, sink);
  }

  /**
   * The int leaf, the one rule every int operand position starts from: an int literal as a slot,
   * a bare {@code IntegerType} column as an int column ref; empty for anything else. It is not
   * {@link #compileNode}'s leaf, which is {@code DateType}: a bare int has no meaning as a date
   * operand, and widening that leaf would admit {@code date_add(d, i)}'s offset as a date.
   */
  static Optional<VarkaVectorIR> intLeaf(
      Expression e, VarkaSlotTable inputs, VarkaSlotTable literals) {
    if (e instanceof Literal l && l.value() instanceof Integer v
        && DataTypes.IntegerType.equals(l.dataType())) {
      return Optional.of(intSlot(v, literals));
    }
    if (e instanceof BoundReference br && DataTypes.IntegerType.equals(br.dataType())) {
      return Optional.of(columnRef(br, inputs));
    }
    return Optional.empty();
  }

  /**
   * {@code built} where {@code position} takes it, and otherwise a decline with {@code reason}:
   * the compiler's half of the rule the emitter's {@code Analysis.requireOperand} checks, so an
   * operand the emitter would refuse never leaves the compiler as fused (VARKA-86).
   */
  static Optional<VarkaVectorIR> admitted(
      VarkaOperandPosition position, VarkaVectorIR built, Expression e, String reason,
      DeclineSink sink) {
    return position.admits(built) ? Optional.of(built) : sink.decline(reason, e);
  }

  /**
   * The literal table as {@link VarkaRangeAnalysis} reads it: slot index to value. The table is
   * keyed by value in slot order, so a slot's value is its key's position; and it is read at call
   * time, never snapshotted, because the table grows as compilation proceeds and is truncated on
   * every decline.
   */
  static IntUnaryOperator literalAt(VarkaSlotTable literals) {
    return literals::keyAt;
  }

  /**
   * Whether {@code node}'s magnitude - how large an int-valued result can be in absolute value,
   * {@link VarkaRangeAnalysis}'s {@code INT} query - is known and at most {@code Int.MaxValue},
   * so that its interval, and with it the value its lane holds, lies within int32. It is asked
   * about a value: the operand of a negation or an {@code abs}, which overflows on
   * {@code Int.MinValue} alone, or a {@code datediff}, whose arm of the analysis refuses operands
   * past int32. Whether an int operation built over operands can overflow is
   * {@link #cannotOverflow}'s question, which reads each operand's interval as well. The compiler
   * can do this and the emitter cannot: a {@code LiteralSlot} carries a slot index, and the value
   * behind it only arrives in {@code scalarArgs} at run time. Conservative by construction: a no
   * costs a check or a decline and never a wrong answer. A yes removes a check, so a date column
   * the magnitude rests on - under a {@code datediff} - gets the column bound noted in
   * {@code sink}, which the entry's compile turns into a guard in the kernel (VARKA-379).
   */
  static boolean boundedByIntMax(VarkaVectorIR node, VarkaSlotTable literals, DeclineSink sink) {
    var columns = new ArrayList<Integer>();
    boolean bounded = VarkaRangeAnalysis.boundedByIntMax(
        node, rangeLiterals(literals, sink), columns::add);
    if (bounded) {
      columns.forEach(sink::dayColumnBound);
    }
    return bounded;
  }

  /**
   * Both literal tables as {@link VarkaRangeAnalysis} reads them: the int table through
   * {@link #literalAt}, the long one through {@code sink}, which holds it.
   */
  static VarkaRangeAnalysis.Literals rangeLiterals(VarkaSlotTable literals, DeclineSink sink) {
    return new VarkaRangeAnalysis.Literals(literalAt(literals), sink::longLiteralAt);
  }

  /**
   * Whether {@code candidate}, a checked operation's node built only to ask, cannot overflow its
   * lane. That is what makes {@code year(d) * 100 + month(d)} fuse under ANSI, the shape {@code
   * VARKA-63.md} 6 measures. On the int lane it is whether {@link
   * VarkaRangeAnalysis#operationMagnitude}, which reads an operand that may have wrapped as any
   * int, is at most {@code Int.MaxValue}. On the long lane it is whether the candidate's range is
   * bounded at all: the lattice saturates an interval that would leave the {@code long} to unknown,
   * so a bounded long range is one no lane wraps to reach ({@code VARKA-104.md} 3.2, risk 1). On a
   * narrow lane the range is unknown, so a narrow node keeps its check.
   */
  static boolean cannotOverflow(VarkaVectorIR candidate, VarkaSlotTable literals,
      DeclineSink sink) {
    var columns = new ArrayList<Integer>();
    boolean bounded = VarkaRangeAnalysis.cannotOverflow(
        candidate, rangeLiterals(literals, sink), columns::add);
    if (bounded) {
      columns.forEach(sink::dayColumnBound);
    }
    return bounded;
  }

  /**
   * {@code try_abs} or {@code try_negative} (VARKA-779) of {@code operand}, or empty with the
   * operand's own reason: the lane's one overflowing value, its minimum, is nulled by a range
   * guard over {@code [minimum + 1, maximum]}, and a wrapping {@link IntNeg} over the guarded
   * value never meets it. The guard is the IR's own null-on-range node, the one {@code try_cast}
   * to a narrower range uses, so no node or reference arm is new. The guard's
   * {@code GuardedRange/NULL/<lane>} has no price in the emit cost table yet, so a group
   * holding one is sized by the weights. Where the range lattice rules the minimum out on the
   * int or long lane the guard comes off, as the checked forms' check does; a narrow lane's
   * range is unknown, so it always keeps it. A 64-bit guard
   * declines on a host the session counts as two-lane, as every checked 64-bit form does.
   * Shared with the interval family, whose year-month count is an int and whose day-time count
   * a long.
   */
  static Optional<VarkaVectorIR> tryNegation(Expression whole, Optional<VarkaVectorIR> operand,
      boolean abs, VarkaSlotTable literals, DeclineSink sink) {
    if (operand.isEmpty()) {
      return operand;
    }
    VarkaVectorIR x = operand.get();
    LaneType lane = x.laneType();
    boolean needsGuard = lane.isNarrow()
        || !cannotOverflow(new IntNeg(Overflow.WRAP, x), literals, sink);
    if (needsGuard) {
      if (lane == LaneType.LONG && sink.declinesTwoLaneChecks()) {
        return sink.decline(VarkaKernelPlan.TWO_LANE_CHECK_REASON, whole);
      }
      long minimum = lane.minValue();
      x = new GuardedRange(x, minimum + 1, -(minimum + 1), Overflow.NULL);
    }
    return Optional.of(new IntNeg(Overflow.WRAP, x, abs));
  }

  /**
   * The mode of a long negation or {@code abs} whose Spark expression raises on overflow when
   * {@code failOnError} is set: {@code FAIL} unless the lattice rules out {@code Long.MinValue},
   * which it does exactly where the negation's own range is bounded.
   */
  private static Overflow longNegationMode(boolean failOnError, VarkaVectorIR x,
      VarkaSlotTable literals, DeclineSink sink) {
    return failOnError && !cannotOverflow(new IntNeg(Overflow.WRAP, x), literals, sink)
        ? Overflow.FAIL : Overflow.WRAP;
  }

  /**
   * Whether the operation on operands of these bounds cannot leave the int32 range. Read through
   * the analysis's own {@code IntArith} transfer function rather than re-dispatched here: the
   * candidate node is never emitted, so building one to ask the question is free, and the two
   * answers cannot drift apart the way two copies of "MUL multiplies, else adds" once could. A
   * magnitude is non-negative by construction, so the only thing left to ask is whether it stays
   * at or under {@code Int.MaxValue} - one past it, {@code 2^31}, is the first magnitude that
   * overflows.
   */
  static boolean cannotOverflow(
      IntOp op, VarkaVectorIR l, VarkaVectorIR r, VarkaSlotTable literals, DeclineSink sink) {
    return cannotOverflow(new IntArith(op, Overflow.WRAP, l, r), literals, sink);
  }

  /**
   * The shared body of the three binary arithmetic arms, on the int lane and, for a
   * {@code BIGINT} node, on the long one. A checked bigint multiply declines unless the operands'
   * bounds prove it cannot overflow: its overflow test needs the product at twice the lane's
   * width, which the long lane has not, so an unprovable {@code ANSI} or {@code TRY} one stays on
   * the row engine ({@code VARKA-104.md} 3.3). A checked int multiply keeps its check in the
   * kernel ({@link #arithOver}).
   */
  private static Optional<VarkaVectorIR> intArith(
      IntOp op,
      Object mode,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> x = isLong(whole) ? longOperand(l, inputs, literals, sink)
        : intOperand(l, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    Optional<VarkaVectorIR> y = isLong(whole) ? longOperand(r, inputs, literals, sink)
        : intOperand(r, inputs, literals, sink);
    if (y.isEmpty()) {
      return y;
    }
    Optional<VarkaVectorIR> built =
        arithOver(op, overflowOf(mode), x.get(), y.get(), whole, literals, mark, sink);
    if (built.isPresent() && isLong(whole)) {
      built = twoLaneChecked(built.get(), whole, sink);
    }
    // arithOver rolls back the int table on a decline; a bigint operand's literal is in the
    // sink's long table, so a declined bigint operation leaves no long slot behind either.
    if (built.isEmpty()) {
      literals.truncate(mark);
      sink.truncateLong(longMark);
    }
    return built;
  }

  /**
   * {@code l % r} or {@code pmod(l, r)} over two int operands, as an {@link IntDivide}. A zero
   * divisor is null under {@code failOnError} off and raises with it on, so the node's mode is
   * {@code NULL} or {@code FAIL}. A literal divisor is known at compile time: a zero one
   * declines by name, since every live lane would be null or raise, and any other takes the
   * constant forms of {@link #constRemainder}, which need no zero test.
   */
  private static Optional<VarkaVectorIR> intDivide(
      DivKind kind,
      boolean failOnError,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Integer> literal = integralLiteral(r);
    if (literal.isPresent() && literal.get() == 0) {
      return sink.decline("an integral division by a literal zero", whole);
    }
    int mark = literals.size();
    Optional<VarkaVectorIR> x = intOperand(l, inputs, literals, sink);
    if (x.isEmpty() || literal.isPresent()) {
      return x.map(a -> constRemainder(kind == DivKind.PMOD, a, literal.get(), literals));
    }
    Optional<VarkaVectorIR> y = intOperand(r, inputs, literals, sink);
    if (y.isEmpty()) {
      literals.truncate(mark);
      return y;
    }
    return Optional.of(new IntDivide(kind, zeroDivisorMode(failOnError), x.get(), y.get()));
  }

  /**
   * {@link #intDivide} over two {@code TINYINT} or two {@code SMALLINT} operands: the int node
   * over both widened to the int lane, its answer narrowed back to the operands' type. Both
   * operands are values of a narrow lane under a {@link WidenLane}, which is what sends the node
   * down the float route ({@link IntDivide#floatRoute}). A literal divisor takes the constant
   * forms over the widened dividend instead.
   */
  private static Optional<VarkaVectorIR> narrowDivide(
      DivKind kind,
      boolean failOnError,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Integer> literal = integralLiteral(r);
    if (literal.isPresent() && literal.get() == 0) {
      return sink.decline("an integral division by a literal zero", whole);
    }
    LaneType lane = VarkaTypes.lane(whole.dataType()).orElseThrow();
    int mark = literals.size();
    Optional<VarkaVectorIR> x = narrowOperand(l, lane, inputs, literals, sink);
    if (x.isEmpty() || literal.isPresent()) {
      return x.map(a -> new NarrowLane(constRemainder(kind == DivKind.PMOD,
          new WidenLane(a, LaneType.INT), literal.get(), literals), lane));
    }
    Optional<VarkaVectorIR> y = narrowOperand(r, lane, inputs, literals, sink);
    if (y.isEmpty()) {
      literals.truncate(mark);
      return y;
    }
    var divide = new IntDivide(kind, zeroDivisorMode(failOnError),
        new WidenLane(x.get(), LaneType.INT), new WidenLane(y.get(), LaneType.INT));
    return Optional.of(new NarrowLane(divide, lane));
  }

  /**
   * {@code a % c}, or {@code pmod(a, c)} where {@code pmod} is set, at the int lane by a
   * non-zero literal {@code c}: the constant forms of {@code VARKA-30.md} 2.4, each built of
   * existing nodes and exact over the whole lane, so no zero test and no overflow test.
   *
   * <ul>
   *   <li>{@code c = 1} or {@code -1}: every remainder is 0, as {@code a & 0}, which keeps the
   *       dividend's validity;</li>
   *   <li>{@code c = Integer.MIN_VALUE}, whose magnitude has no int: {@code a % c} is 0 for
   *       {@code a = c} and {@code a} for every other int;</li>
   *   <li>otherwise {@code a - q * c} over {@link ConstDivide}'s truncated {@code q}, wrapping
   *       as Java's {@code %} does.</li>
   * </ul>
   *
   * <p>{@code pmod} is {@code MathUtils.pmod} over that remainder {@code r}: by a positive power
   * of two, {@code a & (c - 1)}, two's complement's own non-negative residue; by any other
   * positive {@code c}, {@code r + (c & (r >> 31))}, the divisor added where {@code r} is
   * negative, which cannot overflow; by a negative {@code c}, the row engine's own sequence,
   * {@code (r + c) % c} where {@code r < 0}, its addition wrapping.
   */
  private static VarkaVectorIR constRemainder(
      boolean pmod, VarkaVectorIR a, int c, VarkaSlotTable literals) {
    if (c == 1 || c == -1) {
      return new BitOp(BitOpKind.AND, a, intSlot(0, literals));
    }
    if (pmod && c > 0 && Integer.bitCount(c) == 1) {
      return new BitOp(BitOpKind.AND, a, intSlot(c - 1, literals));
    }
    VarkaVectorIR rem = remainderOf(a, c, literals);
    if (!pmod) {
      return rem;
    }
    if (c > 0) {
      var sign = new BitOp(BitOpKind.SHR, rem, intSlot(31, literals));
      return new IntArith(IntOp.ADD, Overflow.WRAP, rem,
          new BitOp(BitOpKind.AND, intSlot(c, literals), sign));
    }
    var shifted = new IntArith(IntOp.ADD, Overflow.WRAP, rem, intSlot(c, literals));
    return new IfElse(new Compare(CompareOp.LT, rem, intSlot(0, literals)),
        remainderOf(shifted, c, literals), rem);
  }

  /** Java's {@code a % c} at the int lane for a literal {@code c} other than 0 and +-1. */
  private static VarkaVectorIR remainderOf(VarkaVectorIR a, int c, VarkaSlotTable literals) {
    if (c == Integer.MIN_VALUE) {
      return new IfElse(new Compare(CompareOp.EQ, a, intSlot(c, literals)), intSlot(0, literals),
          a);
    }
    var product = new IntArith(IntOp.MUL, Overflow.WRAP, new ConstDivide(a, c),
        intSlot(c, literals));
    return new IntArith(IntOp.SUB, Overflow.WRAP, a, product);
  }

  /**
   * {@code a div c} at the int lane by a non-zero literal {@code c}, widened to the long lane:
   * {@code a} for {@code c = 1}; its long negation for {@code c = -1}, exact once widened, so
   * {@code Integer.MIN_VALUE div -1} is {@code 2^31}; for {@code c = Integer.MIN_VALUE} 1 where
   * {@code a = c} and 0 elsewhere, as a condition's value, null where {@code a} is; otherwise
   * {@link ConstDivide}'s truncated quotient, which no other divisor takes out of the int range.
   */
  static VarkaVectorIR constQuotient(VarkaVectorIR a, int c, VarkaSlotTable literals) {
    return switch (c) {
      case 1 -> new WidenLane(a);
      case -1 -> new IntNeg(Overflow.WRAP, new WidenLane(a));
      case Integer.MIN_VALUE -> new WidenLane(new CondValue(
          new Compare(CompareOp.EQ, a, intSlot(c, literals)), LaneType.INT));
      default -> new WidenLane(new ConstDivide(a, c));
    };
  }

  /** The value of an {@code INT}, {@code SMALLINT} or {@code TINYINT} literal, as an int. */
  private static Optional<Integer> integralLiteral(Expression e) {
    if (e instanceof Literal lit && (lit.value() instanceof Integer
        || lit.value() instanceof Short || lit.value() instanceof Byte)) {
      return Optional.of(((Number) lit.value()).intValue());
    }
    return Optional.empty();
  }

  /**
   * The zero-divisor mode of an {@link IntDivide}: {@code FAIL} where the operator raises on a
   * zero divisor and {@code NULL} where it nulls the row. A literal divisor never reaches the
   * node.
   */
  static Overflow zeroDivisorMode(boolean failOnError) {
    return failOnError ? Overflow.FAIL : Overflow.NULL;
  }

  /**
   * {@code l div r} over two operands that are int values cast to {@code BIGINT}, or long
   * literals inside the int range: the int quotient of an {@link IntDivide} {@code QUOT},
   * widened. Its one quotient past the int range, {@code Integer.MIN_VALUE div -1}, saturates to
   * {@code Integer.MAX_VALUE} there, so the lanes where the pair holds add one at the long lane,
   * giving Spark's {@code 2^31}. A literal divisor takes {@link #constQuotient} instead.
   * Spark's overflow check for {@code div} tests a {@code Long.MIN_VALUE} dividend, which a
   * widened int never is. A {@code BIGINT} operand takes {@link #longDivide} instead.
   */
  private static Optional<VarkaVectorIR> intQuotient(
      IntegralDivide d,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Integer> literal = intLiteralOfLong(d.right());
    if (literal.isPresent() && literal.get() == 0) {
      return sink.decline("an integral division by a literal zero", d);
    }
    int mark = literals.size();
    Optional<VarkaVectorIR> x = widenedIntOperand(d.left(), d, inputs, literals, sink);
    if (x.isEmpty() || literal.isPresent()) {
      return x.map(a -> constQuotient(a, literal.get(), literals));
    }
    Optional<VarkaVectorIR> y = widenedIntOperand(d.right(), d, inputs, literals, sink);
    if (y.isEmpty()) {
      literals.truncate(mark);
      return y;
    }
    VarkaVectorIR q = new WidenLane(new IntDivide(DivKind.QUOT,
        zeroDivisorMode(d.failOnError()), x.get(), y.get()));
    Cond overflows = new And(
        new Compare(CompareOp.EQ, x.get(), intSlot(Integer.MIN_VALUE, literals)),
        new Compare(CompareOp.EQ, y.get(), intSlot(-1, literals)));
    return Optional.of(new IntArith(IntOp.ADD, Overflow.WRAP, q,
        new WidenLane(new CondValue(overflows, LaneType.INT))));
  }

  /**
   * Whether {@code e}, an operand of {@code div}, is an int value under its cast to
   * {@code BIGINT}: what {@link #widenedIntOperand} reads.
   */
  private static boolean isIntValued(Expression e) {
    return intLiteralOfLong(e).isPresent()
        || (e instanceof Cast c && DataTypes.LongType.equals(c.dataType())
            && (isInt(c.child()) || isNarrow(c.child())));
  }

  /**
   * {@code div}, {@code %} or {@code pmod} over a {@code BIGINT} dividend at the long lane. By a
   * non-zero literal it is built of existing nodes ({@code VARKA-30.md} 2.4), and the one form
   * that can raise is {@code div} by {@code -1}, on {@code Long.MIN_VALUE} under ANSI: it is a
   * negation, which carries the check of any other long one. A literal zero declines by name, as
   * at the int lane, and any other divisor takes {@link #longColumnDivide}.
   */
  private static Optional<VarkaVectorIR> longDivide(
      DivKind kind,
      boolean failOnError,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Long> divisor = foldedLong(r);
    if (divisor.isEmpty()) {
      return longColumnDivide(kind, failOnError, l, r, whole, inputs, literals, sink);
    }
    long c = divisor.get();
    if (c == 0) {
      return sink.decline("an integral division by a literal zero", whole);
    }
    // A decline after the dividend compiled leaves none of its slots behind, as intArith's does.
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> built = longOperand(l, inputs, literals, sink)
        .flatMap(x -> dividendUnderBound(x, c, whole, literals, sink))
        .flatMap(x -> switch (kind) {
          case QUOT -> twoLaneChecked(
              longConstQuotient(x, c, failOnError, literals, sink), whole, sink);
          case REM -> Optional.of(longConstRemainder(x, c, sink));
          case PMOD -> Optional.of(longConstPmod(x, c, sink));
        });
    if (built.isEmpty()) {
      literals.truncate(mark);
      sink.truncateLong(longMark);
    }
    return built;
  }

  /**
   * The remainder or {@code pmod} of the long {@code x} by the non-zero literal {@code c}, as
   * {@link #longDivide} builds it, for a caller that proves {@code |x|} under
   * {@link ConstDivide#EXACT_DIVIDEND_BOUND} where {@link #needsDividendBound} asks it.
   */
  static VarkaVectorIR longRemainderByLiteral(DivKind kind, VarkaVectorIR x, long c,
      DeclineSink sink) {
    return kind == DivKind.PMOD ? longConstPmod(x, c, sink) : longConstRemainder(x, c, sink);
  }

  /**
   * {@link #longDivide} by a divisor that is no literal: an {@link IntDivide} at the long lane,
   * its zero divisor null or the batch's, as at the int lane. Under ANSI {@code div} also gives
   * the row engine a batch with a live {@code Long.MIN_VALUE div -1}, which the node tests. Its
   * masks decline at two long lanes, and the kernel's plan refuses the node at an emit level
   * without the conversions it divides through.
   */
  private static Optional<VarkaVectorIR> longColumnDivide(
      DivKind kind,
      boolean failOnError,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BIGINT_COLUMN_DIVIDE_REASON, whole);
    }
    int mark = literals.size();
    int longMark = sink.longMark();
    Optional<VarkaVectorIR> built = longOperand(l, inputs, literals, sink)
        .flatMap(x -> longOperand(r, inputs, literals, sink)
            .map(y -> new IntDivide(kind, zeroDivisorMode(failOnError), x, y)));
    if (built.isEmpty()) {
      literals.truncate(mark);
      sink.truncateLong(longMark);
    }
    return built;
  }

  /**
   * Whether a {@code BIGINT} division by the literal {@code c} reads its dividend through the
   * quotient {@link ConstDivide} computes, or, for a magnitude of {@code 2^52} and more, takes
   * the quotient as 0: every divisor but {@code +-1} and the powers of two, whose forms are
   * exact over every long, and {@code Long.MIN_VALUE} among those.
   */
  private static boolean needsDividendBound(long c) {
    return Long.bitCount(Math.abs(c)) != 1;
  }

  /**
   * The dividend {@code x} as the division by {@code c} may read it: {@code x} itself where the
   * form is exact over every long ({@link #needsDividendBound}) or the lattice bounds its
   * magnitude below {@link ConstDivide#EXACT_DIVIDEND_BOUND}, as it does a widened int's; and
   * otherwise under a {@link GuardedRange} of that bound, which declines a batch holding a live
   * lane past it, so that the row engine divides that batch. At two long lanes on x86 the guard's
   * mask is the Java fallback, and {@code CAST(dt AS BIGINT)}, a guarded division as well,
   * measured slower than the row path there (VARKA-729), so the guarded forms decline; and so
   * does a division of a bounded dividend where the conversions fall back too, as the other
   * constant divisions of the long lane do ({@link VarkaTimeCompiler#conversionsFallBack}).
   */
  static Optional<VarkaVectorIR> dividendUnderBound(VarkaVectorIR x, long c,
      Expression whole, VarkaSlotTable literals, DeclineSink sink) {
    if (!needsDividendBound(c)) {
      return Optional.of(x);
    }
    long bound = ConstDivide.EXACT_DIVIDEND_BOUND;
    var columns = new ArrayList<Integer>();
    OptionalLong magnitude = VarkaRangeAnalysis.range(x, VarkaRangeAnalysis.Kind.INT,
        VarkaRangeAnalysis.GuardPolicy.NONE, rangeLiterals(literals, sink), columns::add)
        .magnitude();
    boolean inBound = magnitude.isPresent() && magnitude.getAsLong() < bound;
    if (sink.declinesTwoLaneChecks()
        && (!inBound
            || (Math.abs(c) < bound && VarkaTimeCompiler.conversionsFallBack(sink)))) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_BIGINT_DIVIDE_REASON, whole);
    }
    if (inBound) {
      // As boundedByIntMax: a bound resting on a date column's range becomes that column's guard.
      columns.forEach(sink::dayColumnBound);
      return Optional.of(x);
    }
    return Optional.of(new GuardedRange(x, -(bound - 1), bound - 1));
  }

  /**
   * {@code x div c} at the long lane, {@code x} as {@link #dividendUnderBound} leaves it: {@code x}
   * for {@code c = 1}; its negation for {@code -1}, checked under ANSI unless the lattice rules
   * {@code Long.MIN_VALUE} out, and wrapping otherwise as Java's {@code /} does; 1 where
   * {@code x = c} and 0 elsewhere for {@code Long.MIN_VALUE}; for {@code +-2^k} the shift of
   * {@code x} moved up by {@code 2^k - 1} where it is negative, which truncates; 0, null where
   * {@code x} is, for any other divisor of magnitude {@code 2^52} and more, above every dividend;
   * and otherwise {@link ConstDivide}'s truncated quotient.
   */
  static VarkaVectorIR longConstQuotient(VarkaVectorIR x, long c, boolean failOnError,
      VarkaSlotTable literals, DeclineSink sink) {
    if (c == 1) {
      return x;
    }
    if (c == -1) {
      return new IntNeg(longNegationMode(failOnError, x, literals, sink), x);
    }
    if (c == Long.MIN_VALUE) {
      return new CondValue(new Compare(CompareOp.EQ, x, sink.longSlot(c)), LaneType.LONG);
    }
    long magnitude = Math.abs(c);
    if (Long.bitCount(magnitude) == 1) {
      var q = new BitOp(BitOpKind.SHR, towardZero(x, magnitude, sink),
          sink.longSlot(Long.numberOfTrailingZeros(magnitude)));
      return c < 0 ? new IntNeg(Overflow.WRAP, q) : q;
    }
    return magnitude >= ConstDivide.EXACT_DIVIDEND_BOUND
        ? new BitOp(BitOpKind.AND, x, sink.longSlot(0))
        : new ConstDivide(x, c, ConstDivide.EXACT_DIVIDEND_BOUND);
  }

  /**
   * {@code x + (2^k - 1)} where {@code x} is negative and {@code x} elsewhere, for {@code p = 2^k}:
   * the value whose arithmetic shift right by {@code k} is {@code x / p} truncated. It does not
   * wrap.
   */
  private static VarkaVectorIR towardZero(VarkaVectorIR x, long p, DeclineSink sink) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, x, new BitOp(BitOpKind.AND,
        new BitOp(BitOpKind.SHR, x, sink.longSlot(63)), sink.longSlot(p - 1)));
  }

  /**
   * Java's {@code x % c} at the long lane, {@code x} as {@link #dividendUnderBound} leaves it:
   * 0 for {@code c = +-1}, as {@code x & 0}, which keeps the dividend's validity; 0 where
   * {@code x = c} and {@code x} elsewhere for {@code Long.MIN_VALUE}; for {@code +-2^k},
   * {@code x} less its multiple of {@code 2^k} toward zero; {@code x} for any other divisor of
   * magnitude {@code 2^52} and more; and otherwise {@code x - (x / c) * c}.
   */
  private static VarkaVectorIR longConstRemainder(VarkaVectorIR x, long c, DeclineSink sink) {
    if (c == 1 || c == -1) {
      return new BitOp(BitOpKind.AND, x, sink.longSlot(0));
    }
    if (c == Long.MIN_VALUE) {
      return new IfElse(new Compare(CompareOp.EQ, x, sink.longSlot(c)), sink.longSlot(0), x);
    }
    long magnitude = Math.abs(c);
    if (Long.bitCount(magnitude) == 1) {
      return new IntArith(IntOp.SUB, Overflow.WRAP, x, new BitOp(BitOpKind.AND,
          towardZero(x, magnitude, sink), sink.longSlot(-magnitude)));
    }
    if (magnitude >= ConstDivide.EXACT_DIVIDEND_BOUND) {
      return x;
    }
    var product = new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(x, c, ConstDivide.EXACT_DIVIDEND_BOUND), sink.longSlot(c));
    return new IntArith(IntOp.SUB, Overflow.WRAP, x, product);
  }

  /**
   * {@code MathUtils.pmod(x, c)}, {@code r < 0 ? (r + c) % c : r} over {@code r = x % c}, at the
   * long lane. By a positive power of two it is {@code x & (c - 1)}, and by another positive
   * {@code c}, {@code r + (c & (r >> 63))}. By a negative {@code c}, {@code r + c} is between
   * {@code 2c} and {@code c}, so its remainder is {@code r} again unless the sum wrapped, which
   * needs {@code c < -2^62}: down to that the answer is {@code r}, and below it the wrapped sum
   * {@code t >= 0}, less {@code |c|} where that still leaves it non-negative, as
   * {@link DivKind#PMOD}'s two blends have it.
   */
  private static VarkaVectorIR longConstPmod(VarkaVectorIR x, long c, DeclineSink sink) {
    if (c > 0 && Long.bitCount(c) == 1) {
      return new BitOp(BitOpKind.AND, x, sink.longSlot(c - 1));
    }
    VarkaVectorIR r = longConstRemainder(x, c, sink);
    if (c > 0) {
      return new IntArith(IntOp.ADD, Overflow.WRAP, r, new BitOp(BitOpKind.AND,
          sink.longSlot(c), new BitOp(BitOpKind.SHR, r, sink.longSlot(63))));
    }
    if (c >= -(1L << 62)) {
      return r;
    }
    LiteralSlot zero = sink.longSlot(0);
    var t = new IntArith(IntOp.ADD, Overflow.WRAP, r, sink.longSlot(c));
    var u = new IntArith(IntOp.ADD, Overflow.WRAP, t, sink.longSlot(c));
    return new IfElse(
        new And(new Compare(CompareOp.LT, r, zero), new Compare(CompareOp.GE, t, zero)),
        new IfElse(new Compare(CompareOp.GE, u, zero), u, t), r);
  }

  /** A {@code BIGINT} literal inside the int range, as an int. */
  private static Optional<Integer> intLiteralOfLong(Expression e) {
    return foldedLong(e).filter(v -> v == (long) v.intValue()).map(Long::intValue);
  }

  /**
   * The value of a literal a long holds, a {@code BIGINT} or a day-time interval, or of a foldable
   * expression of either type, as an interval literal cast to another unit is: {@code div}'s
   * type coercion casts an int literal to {@code BIGINT}, which the optimizer's
   * {@code ConstantFolding} folds, and an expression compiled before it still holds the cast.
   */
  static Optional<Long> foldedLong(Expression e) {
    if (e instanceof Literal lit) {
      return lit.value() instanceof Long v ? Optional.of(v) : Optional.empty();
    }
    if (e.foldable() && (DataTypes.LongType.equals(e.dataType())
        || e.dataType() instanceof DayTimeIntervalType)) {
      // A fold that raises - `1 div 0` under ANSI, left unfolded in a CASE branch - is no
      // literal: the operand declines, and the row engine raises where Spark evaluates it.
      try {
        if (e.eval(null) instanceof Long v) {
          return Optional.of(v);
        }
      } catch (Throwable t) {
        // As VarkaConditionCompiler.constantValue: a checked throw out of a user's function too.
        if (!NonFatal.apply(t)) {
          throw t;
        }
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  /**
   * An operand of {@code div} as an int value: the int or narrow value under its cast to
   * {@code BIGINT}, a narrow one widened to the int lane, or a long literal inside the int range
   * as an int slot; anything else declines, naming the part that fuses it.
   */
  private static Optional<VarkaVectorIR> widenedIntOperand(
      Expression e,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Integer> literal = intLiteralOfLong(e);
    if (literal.isPresent()) {
      return Optional.of(intSlot(literal.get(), literals));
    }
    if (e instanceof Cast c && DataTypes.LongType.equals(c.dataType())) {
      if (isInt(c.child())) {
        return intOperand(c.child(), inputs, literals, sink);
      }
      if (isNarrow(c.child())) {
        return compileNode(c.child(), inputs, literals, sink)
            .map(x -> (VarkaVectorIR) new WidenLane(x, LaneType.INT));
      }
    }
    return sink.decline("an operand of div that is not an int value under its cast to BIGINT",
        whole);
  }

  /**
   * {@code node}, a {@code BIGINT} operation in its final mode, or empty with
   * {@link VarkaKernelPlan#TWO_LANE_CHECK_REASON} where the mode still raises or nulls on
   * overflow and the session refuses those ({@link DeclineSink#declinesTwoLaneChecks}). A check
   * the lattice took off is {@code WRAP} by now, so it stays fused, as does every LEGACY form.
   * The measured day-time interval forms decline the same way
   * ({@code VarkaIntervalCompiler.twoLaneMeasured}, VARKA-612).
   */
  private static Optional<VarkaVectorIR> twoLaneChecked(VarkaVectorIR node, Expression whole,
      DeclineSink sink) {
    Overflow mode = switch (node) {
      case IntArith a -> a.mode();
      case IntNeg n -> n.mode();
      default -> Overflow.WRAP;
    };
    if (mode != Overflow.WRAP && sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_CHECK_REASON, whole);
    }
    return Optional.of(node);
  }

  /**
   * {@link #intArith} for the narrow lanes (VARKA-330): the operands are the node's own narrow
   * type, so a `TINYINT` add is a byte add. Reads them through {@link #compileNode}, which is
   * where the narrow leaves (a column, a literal) and nested narrow arithmetic live; an operand
   * on another lane declines with its lane in the reason rather than reaching a constructor that
   * would throw, since a hand-built tree can pair them.
   */
  private static Optional<VarkaVectorIR> narrowArith(
      IntOp op,
      Object mode,
      Expression l,
      Expression r,
      Expression whole,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    LaneType lane = VarkaTypes.lane(whole.dataType()).orElseThrow();
    int mark = literals.size();
    Optional<VarkaVectorIR> x = narrowOperand(l, lane, inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    Optional<VarkaVectorIR> y = narrowOperand(r, lane, inputs, literals, sink);
    if (y.isEmpty()) {
      return y;
    }
    return arithOver(op, overflowOf(mode), x.get(), y.get(), whole, literals, mark, sink);
  }

  /**
   * An operand of narrow arithmetic: a value on {@code lane}, or empty with the reason if the
   * expression compiles to another lane's value. A {@code TINYINT} column, its literal and a
   * nested narrow operation all come back through {@link #compileNode}, which owns those arms.
   */
  private static Optional<VarkaVectorIR> narrowOperand(
      Expression e, LaneType lane, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<VarkaVectorIR> ir = compileNode(e, inputs, literals, sink);
    if (ir.isPresent() && ir.get().laneType() != lane) {
      return sink.decline("a narrow arithmetic operand on the " + ir.get().laneType()
          + " lane, not the " + lane + " one", e);
    }
    return ir;
  }

  /**
   * The overflow decision, shared by the int arithmetic arms and the interval ones so that the
   * bound rule and the checked-multiply refusal are stated once rather than in two places that
   * can drift. A checked operation whose operands' bounds rule out overflow needs no check at all
   * and emits as {@code WRAP}, fewer ops. A checked int {@code *} that keeps its check fuses with
   * it when it is Spark's {@code Multiply} or {@code try_multiply}: the emitter tests the product's
   * high word, which it takes from long lanes (VARKA-95), or, as {@link
   * VarkaEmitOptions#checkedIntMultiply} says, the product is computed and guarded on the long
   * lane. An interval product keeps its check and
   * declines, as does a checked bigint {@code *}, whose test would need a 128-bit product
   * (row 104); a declining entry rolls {@code literals} back to {@code mark}, so it leaves no slot
   * behind.
   *
   * <p>A narrow node keeps the mode it was given ({@code VARKA-329.md} 2.1, review 9.1): the
   * proof {@link #cannotOverflow} runs asks the range of the candidate node, which is on the
   * operands' narrow lane, and the range analysis does not range narrow arithmetic, so the proof
   * fails and a checked narrow operation keeps its check. Its bound is the node lane's own, and it
   * is the emitter that applies it: the narrowed arm's range compare, or the native arm's
   * saturating difference ({@code VARKA-329.md} 4.2, 4.3). Were narrow arithmetic ranged, the int32
   * proof would hold for every narrow pair and turn `127Y + 1Y` under ANSI into a silent wrap;
   * {@code VarkaEmitterNarrowArithSuite} pins that it raises. A narrow multiply never declines for
   * overflow either, its product being exact at the int lane.
   */
  static Optional<VarkaVectorIR> arithOver(
      IntOp op,
      Overflow declared,
      VarkaVectorIR x,
      VarkaVectorIR y,
      Expression whole,
      VarkaSlotTable literals,
      int mark,
      DeclineSink sink) {
    if (x.laneType() != y.laneType()) {
      literals.truncate(mark);
      return sink.decline("arithmetic operands on the " + x.laneType() + " and the "
          + y.laneType() + " lanes", whole);
    }
    boolean narrow = x.laneType().isNarrow();
    Overflow overflow = declared != Overflow.WRAP && cannotOverflow(op, x, y, literals, sink)
        ? Overflow.WRAP
        : declared;
    boolean intProduct = x.laneType() == LaneType.INT && whole instanceof Multiply;
    if (op == IntOp.MUL && overflow != Overflow.WRAP && !narrow && !intProduct) {
      literals.truncate(mark);
      return sink.decline(x.laneType() == LaneType.LONG
          ? "checked bigint multiply whose operands do not rule out overflow (row 104's 128-bit "
              + "product, VARKA-104.md 3.3)"
          : "checked year-month interval multiply whose operands do not rule out overflow "
              + "(only an int * has the high-word test, VARKA-95.md decision 5)", whole);
    }
    VarkaEmitOptions options = sink.options();
    if (op == IntOp.MUL && overflow != Overflow.WRAP && intProduct
        && options.checkedIntMultiply() == CheckedIntMultiply.LONG_TREE
        && options.checkIntOverflow()) {
      // The product of two ints is a long, so on the long lane it wraps nowhere and the guard
      // alone is the check: it declines the batch, or nulls the lane, where multiplyExact raises.
      // The guard does not read checkIntOverflow, so with that off the checked node is built.
      VarkaVectorIR product = new IntArith(IntOp.MUL, Overflow.WRAP,
          new WidenLane(x, LaneType.LONG), new WidenLane(y, LaneType.LONG));
      return Optional.of(new NarrowLane(
          new GuardedRange(product, Integer.MIN_VALUE, Integer.MAX_VALUE, overflow)));
    }
    return Optional.of(new IntArith(op, overflow, x, y));
  }

  /**
   * Interns {@code value} into the per-distinct-value literal table and wraps it as a
   * {@code LiteralSlot} on the int lane. Every folded constant the compiler admits is an int - a
   * day count, a month count, a date's epoch day - so this is where a literal's lane is chosen,
   * as {@link #columnRef} is for a column's; {@link #slot} is its lane-taking form.
   */
  static LiteralSlot intSlot(int value, VarkaSlotTable literals) {
    return slot(value, LaneType.INT, literals);
  }

  /**
   * {@link #intSlot} on {@code lane}: a {@code tinyint} or {@code smallint} literal, whose value
   * fits an int and so shares the value table with the int literals of the same number. The slot
   * carries the lane because a comparison's two operands must agree on one, and the narrow
   * column's leaf is on the narrow lane.
   */
  static LiteralSlot slot(int value, LaneType lane, VarkaSlotTable literals) {
    return new LiteralSlot(literals.intern(value), lane);
  }

  /** The quiet NaN as a literal of a floating lane: its bits in the table of the lane's width. */
  static LiteralSlot nanSlot(LaneType lane, VarkaSlotTable literals, DeclineSink sink) {
    return bitsSlot(lane.floatingBits(Double.NaN), lane, literals, sink);
  }

  /** The literal slot of the double {@code v}, its raw bits on the {@code DOUBLE} lane. */
  static LiteralSlot doubleSlot(double v, DeclineSink sink) {
    return sink.longSlot(Double.doubleToRawLongBits(v), LaneType.DOUBLE);
  }

  /**
   * A literal on {@code lane} whose lane bits, sign-extended to a long, are {@code bits}: a slot
   * in the int table on a lane of 32 bits or fewer, where a float is its raw bits as an int, and
   * in the long table on a 64-bit lane, where a double's bits share the table with the bigints'.
   * The two tables are the only places a literal lives, so this is the one dispatch from a lane to
   * its table.
   */
  static LiteralSlot bitsSlot(long bits, LaneType lane, VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (lane) {
      case BYTE, SHORT, INT, FLOAT -> slot((int) bits, lane, literals);
      case LONG, DOUBLE -> sink.longSlot(bits, lane);
    };
  }

  /**
   * Interns {@code br}'s ordinal into {@code inputs} and wraps it as a {@code ColumnRef} on the
   * int lane; shared by the date, interval and long leaves and the offset's {@code IntegerType}
   * one.
   */
  static ColumnRef columnRef(BoundReference br, VarkaSlotTable inputs) {
    return columnRef(br, inputs, LaneType.INT);
  }

  /** {@link #columnRef(BoundReference, VarkaSlotTable)} on {@code lane}. */
  static ColumnRef columnRef(
      BoundReference br, VarkaSlotTable inputs, LaneType lane) {
    return new ColumnRef(inputs.intern(br.ordinal()), lane);
  }

  /**
   * {@code columnRef}'s twin for an input the evaluator derives from {@code br}: interned under
   * {@code VarkaDerivedInput.key} beside the child ordinals, so it takes the next kernel input
   * index and shares the table's rollback. It is on the kind's lane.
   */
  static ColumnRef derivedRef(
      BoundReference br, VarkaDerivedKind kind, VarkaSlotTable inputs) {
    return new ColumnRef(inputs.intern(VarkaDerivedInput.key(br.ordinal(), kind)), kind.lane);
  }
}
