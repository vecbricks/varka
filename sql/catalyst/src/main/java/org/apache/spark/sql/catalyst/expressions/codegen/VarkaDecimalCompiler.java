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
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.BinaryOperator;
import java.util.regex.Pattern;

import scala.Tuple2;
import scala.jdk.javaapi.CollectionConverters;
import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.Abs;
import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.CaseWhen;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.ExactDecimalBound;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalSeconds;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.Least;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.SecondWithFraction;
import org.apache.spark.sql.catalyst.expressions.SecondWithFractionNanos;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.UnixNanos;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.DecimalWords;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.InterleaveDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.PairMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleRound;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Truth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;

/**
 * The decimal values a kernel computes on the long lane (VARKA-347 to VARKA-349): each is a
 * {@link Scaled}, an unscaled long node and the {@code DECIMAL(p, s)} it is a value of, built by
 * {@link #value}, which every decimal consumer calls.
 *
 * <p>Why a long compare is Spark's answer. Two values of one scale {@code s} are {@code u1 / 10^s}
 * and {@code u2 / 10^s}, so they order and compare equal exactly as their unscaled values do, and
 * {@code Decimal.compare} compares by value (the long fields where both are compact,
 * {@code BigDecimal.compareTo} otherwise, which ignores the representation). Two operands of two
 * scales never meet in a comparison Spark analysed: type coercion
 * ({@code DecimalPrecisionTypeCoercion.decimalAndDecimal}) casts both to the wider type
 * {@code (P, S)}, {@code S = max(s1, s2)}, keeping every integral digit, so the operand of the
 * smaller scale arrives under a cast that multiplies its unscaled value by {@code 10^(S - s)}.
 * {@link #rescale} is that multiply, exact because {@code |u| <= 10^p - 1} and
 * {@code p + k <= P <= 18} keep the product below {@code 10^18 < 2^63}
 * ({@code sql/varka/proofs/decimal64.smt2}).
 *
 * <p>The invariant every rule here reads is that a {@link Scaled}'s unscaled value is within its
 * type's precision on every valid lane: a column's by its leaf's slot check, which declines a
 * batch holding a valid slot outside it, a literal's by the test made when its slot is taken,
 * a rescale's by the bound above, and a choice's or a pick's by every branch being of the node's
 * type, which Spark itself holds: each of those nodes is a {@code ComplexTypeMergingExpression},
 * whose {@code dataType} throws unless its branches' types are equal.
 *
 * <p>Why {@code +}, {@code -} and {@code *} need no overflow check. Spark types a decimal sum or
 * difference {@code (P, S)} with {@code S = max(s1, s2)} and
 * {@code P = max(p1 - s1, p2 - s2) + S + 1}, a product {@code (p1 + p2 + 1, s1 + s2)}
 * ({@code DecimalType}'s {@code resultDecimalType} in each node), and never casts the operands.
 * Where {@code P <= 18} the exact result always fits the type: each operand rescaled to
 * {@code S} has at most {@code P - 1} digits, so their sum has at most {@code P}; a product of
 * values below {@code 10^p1} and {@code 10^p2} is below {@code 10^(P - 1)}. So Spark's precision
 * check never fires, LEGACY's null, ANSI's raise and TRY's null are dead, and one wrapping long
 * operation, which cannot wrap below {@code 10^18}, is Spark's answer in every mode
 * ({@code decimal64.smt2}). A wider result is never a check either: within 38 digits it is a
 * {@link Pair}'s sum, each operand rescaled to its scale by a constant {@code WideMul} where a
 * long does not hold the rescale. One Spark caps at 38 digits with its scale kept (class K,
 * {@link #cappedKeepingScale}), its operands at that scale or rescaled to it behind a batch
 * guard where the rescale can leave 38 digits ({@link #rescaleGuard}), is the one decimal check:
 * its words against {@code 10^38 - 1}, null under LEGACY and TRY and a declined batch under ANSI
 * ({@link #decimalOverflow}).
 *
 * <p>A comparison or a null test of a type wider than 18 digits, up to 38, reads each value as a
 * {@link Pair} of words instead (VARKA-359): a column's two {@code DecimalWord} leaves, a
 * literal's two slots, a value within 18 digits and its sign extension, a {@code BIGINT} under
 * coercion's cast and its sign extension, a sum or difference of such values whose exact type
 * is within 38 digits (VARKA-360, {@link #widePair}), a product of two 64-bit values whose
 * scale Spark keeps (VARKA-361, {@link #wideningProduct}), a product whose operands' digits
 * sum to 38 or fewer (VARKA-362, {@link #pairProduct}), or one past that with its scale kept,
 * whose 256-bit product is checked (VARKA-362, {@link #checkedProduct}), or a remainder over an
 * operand no long holds (VARKA-577, {@link #remainder}), and compares the words
 * ({@code DecimalWords.compare}). An output of such a type is its {@link Pair}, a sum or
 * difference or a product included, stored by an {@code InterleaveDecimal} root.
 *
 * <p>What declines, each naming its row: any other form of a type wider than 18 digits (row 359);
 * a sum or difference Spark caps at 38 digits with its scale cut (row 363) or, class K's, over a
 * pair rescaled by more than 18 digits (no row's in this milestone); a
 * product past 18 digits whose scale Spark cuts (row 363); a
 * negative scale (the milestone plan's 2.8); and every operator no arm here claims yet. One
 * decline names no row, as no row of this milestone owns it: a wide value rescaled by more than
 * 18 digits in class U ({@link #atPairScale}), which a cast keeping every digit can ask for.
 * A cast into a decimal within 18 digits that rounds or can overflow, or one from an integral
 * type or {@code BOOLEAN}, is {@link VarkaDecimalCastCompiler}'s, under its family's switch
 * (VARKA-350), but one that keeps every digit into a type wider than 18 digits, which
 * {@link #pair} rescales; one from an integral type or {@code BOOLEAN} into such a wide type
 * declines naming row 350, but a {@code BIGINT}'s into a wide type of 19 integral digits
 * ({@link #bigintPair}).
 *
 * <p>A decimal-valued output root is compiled by {@link #output}, which the projection's root
 * binding calls: within 18 digits any {@link #value}, admitted by {@link #outputRoot}, which
 * throws for a wider type; above 18 digits the value's {@link Pair} under an
 * {@code InterleaveDecimal} root.
 */
final class VarkaDecimalCompiler {

  /** The widest precision on the long lane, 18. */
  private static final int MAX_PRECISION = DecimalColumn.MAX_LONG_PRECISION;

  private VarkaDecimalCompiler() {
  }

  /**
   * A decimal value on the long lane: {@code unscaled} holds {@code u} per lane, the value being
   * {@code u / 10^type.scale()}, with {@code |u| <= 10^type.precision() - 1} on every valid lane.
   * A compile-time record, never an IR node: the scale lives here, and the kernel sees only the
   * unscaled longs.
   */
  record Scaled(VarkaVectorIR unscaled, DecimalType type) {
    Scaled {
      Objects.requireNonNull(unscaled, "unscaled");
      Objects.requireNonNull(type, "type");
      if (unscaled.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a decimal value is on the long lane, not "
            + unscaled.laneType());
      }
      if (type.precision() < 1 || type.precision() > MAX_PRECISION || type.scale() < 0) {
        throw VarkaErrors.illegalArgument("a decimal value on the long lane has a precision "
            + "from 1 to " + MAX_PRECISION + " and a scale of at least 0, not " + type);
      }
    }
  }

  /**
   * A decimal value of up to 38 digits as the two words of its unscaled value
   * {@code u = hi * 2^64 + lo} (`m8/VARKA-359.md` 2.2), {@code hi} read signed and {@code lo}
   * unsigned, with {@code |u| <= 10^type.precision() - 1} on every valid lane. A compile-time
   * record, as {@link Scaled} is: the kernel sees two long-lane nodes.
   */
  record Pair(VarkaVectorIR lo, VarkaVectorIR hi, DecimalType type) {
    Pair {
      Objects.requireNonNull(type, "type");
      if (lo.laneType() != LaneType.LONG || hi.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a decimal's words are on the long lane, not "
            + lo.laneType() + " and " + hi.laneType());
      }
      if (type.scale() < 0) {
        throw VarkaErrors.illegalArgument("a decimal of negative scale has no words: " + type);
      }
    }
  }

  /** The largest unscaled value of {@code type}, {@code 10^precision - 1}. */
  private static long bound(DecimalType type) {
    return Decimal.POW_10()[type.precision()] - 1L;
  }

  /** Whether {@code e} is a decimal, which only this class compiles as an operand. */
  static boolean isDecimal(Expression e) {
    return e.dataType() instanceof DecimalType;
  }

  /**
   * Why a decimal operand of a projection entry declines at two long lanes on x86: the readers
   * below make the one test that every decimal value passes (VARKA-597).
   */
  static final String TWO_LANE_READ_REASON = "a DECIMAL operand of a projection entry, on an "
      + "x86 host whose 64-bit species have two lanes or fewer: "
      + "C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, "
      + "and a lane pair's compares, "
      + "would run the Vector API's Java fallback, slower than the row engine (VARKA-597)";

  /**
   * Whether a decimal operand declines here: on an x86 host whose 64-bit species have two
   * lanes or fewer every decimal is loaded by two two-vector rearranges and a check of each
   * slot, none of which C2 lowers there, and each fused decimal value of the 128-bit baseline
   * ran at 0.18 to 0.40 of the row path (VARKA-597.md 11.2). Only a projection's sink carries
   * the setting: a filter's condition is refused at its root (VarkaKernelPlan.hostRefusal).
   */
  static boolean declinesAtTwoLanes(Expression at, DeclineSink sink) {
    if (!sink.declinesTwoLaneChecks()) {
      return false;
    }
    sink.decline(TWO_LANE_READ_REASON, at);
    return true;
  }

  /**
   * The value of the decimal expression {@code e}, or empty with the reason noted. A constant
   * ({@code foldable}: a literal under coercion's cast, or any tree over literals alone) folds
   * first, so it takes one slot already at its type's scale.
   */
  static Optional<Scaled> value(Expression e, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    if (!(e.dataType() instanceof DecimalType type)) {
      return sink.decline("a decimal operator over a " + e.dataType().simpleString()
          + " operand", e);
    }
    if (type.scale() < 0) {
      return sink.decline("a decimal of negative scale is declined everywhere (the milestone "
          + "plan's 2.8)", e);
    }
    // One width check for every form, a new one included, so that no arm builds a Scaled its
    // record refuses. A column keeps the registry's reason, which names its own row.
    if (type.precision() > MAX_PRECISION && !(e instanceof BoundReference)) {
      return sink.decline(wideReason(e, type), e);
    }
    if (e.foldable()) {
      return literal(e, type, sink);
    }
    return switch (e) {
      case BoundReference br -> column(br, type, inputs, sink);
      case Cast c -> cast(c, type, inputs, literals, sink);
      // The two decimal-valued TIME functions (VARKA-157 2.3), under the TIME family's switch,
      // which this path never reaches through compileNode: each is within its precision for
      // every time of day.
      case StaticInvoke si when VarkaTimeCompiler.isDecimalProducer(si) ->
          VarkaNodeCompiler.inFamily(VarkaFamily.TIME,
              () -> VarkaTimeCompiler.decimalProducer(si, inputs, literals, sink), si, sink);
      // `extract(SECOND FROM dt)`: the stored microseconds' remainder by a minute, which is the
      // unscaled value of its DECIMAL(8, 6) and is inside the precision for every long.
      case ExtractANSIIntervalSeconds x -> VarkaNodeCompiler.inFamily(VarkaFamily.INTERVAL,
          () -> VarkaIntervalCompiler.secondsOf(x.child(), inputs, literals, sink)
              .map(n -> new Scaled(n, (DecimalType) x.dataType())), x, sink);
      // `extract(SECOND FROM ts)`: the microseconds of the local minute, the unscaled value of
      // its DECIMAL(8, 6). The minute of a TIMESTAMP_NTZ is on its own clock, so no zone is read.
      case SecondWithFraction s when VarkaTypes.isLtz(s.child().dataType()) ->
          VarkaNodeCompiler.inFamily(VarkaFamily.ZONE,
              () -> VarkaZoneCompiler.fractionalSecond(s, inputs, literals, sink)
                  .map(n -> new Scaled(n, (DecimalType) s.dataType())), s, sink);
      case SecondWithFraction s when VarkaTypes.isNtz(s.child().dataType()) ->
          VarkaNodeCompiler.inFamily(VarkaFamily.TIME,
              () -> VarkaTimeCompiler.fractionalSecond(s, inputs, literals, sink)
                  .map(n -> new Scaled(n, (DecimalType) s.dataType())), s, sink);
      case SecondWithFractionNanos s ->
          VarkaNanosCompiler.secondsWithNanos(s, inputs, literals, sink)
              .map(n -> new Scaled(n, (DecimalType) s.dataType()));
      // Neither can fail or leave the precision, |-u| = |u| (VARKA-348 0.5), so both wrap: the
      // one overflowing long, Long.MIN_VALUE, is outside every decimal's bound.
      case UnaryMinus m -> value(m.child(), inputs, literals, sink)
          .map(x -> new Scaled(new IntNeg(Overflow.WRAP, x.unscaled()), x.type()));
      case Abs a -> value(a.child(), inputs, literals, sink)
          .map(x -> new Scaled(new IntNeg(Overflow.WRAP, x.unscaled(), true), x.type()));
      // The choices and the picks are under the switch of the family that claims them in the
      // chain, the condition family and the int arithmetic, as their int forms are: this path
      // never passes through compileNode, so it asks the switch and notes the family itself.
      case If i -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> choice(i,
          List.of(i.predicate()), List.of(i.trueValue()), i.falseValue(), type, inputs,
          literals, sink), i, sink);
      case CaseWhen c -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION,
          () -> caseWhen(c, type, inputs, literals, sink), c, sink);
      case Coalesce c -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION,
          () -> coalesce(c, type, inputs, literals, sink), c, sink);
      case Greatest g -> VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC,
          () -> pick(g, CollectionConverters.asJava(g.children()), type, inputs, literals, sink,
              VarkaChoiceNodes.Greatest::new), g, sink);
      case Least l -> VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC,
          () -> pick(l, CollectionConverters.asJava(l.children()), type, inputs, literals, sink,
              VarkaChoiceNodes.Least::new), l, sink);
      // try_add, try_subtract and try_multiply over two numerics are Add, Subtract and Multiply
      // in TRY mode, which an analysed tree carries as their replacement.
      case RuntimeReplaceable r -> value(r.replacement(), inputs, literals, sink);
      case Add a -> sum(a, IntOp.ADD, a.left(), a.right(), type, inputs, literals, sink);
      case Subtract a -> sum(a, IntOp.SUB, a.left(), a.right(), type, inputs, literals, sink);
      case Multiply m -> product(m, type, inputs, literals, sink);
      case Remainder r -> narrowRemainder(r, DivKind.REM, r.failOnError(), r.left(), r.right(),
          type, inputs, literals, sink);
      case Pmod m -> narrowRemainder(m, DivKind.PMOD, m.failOnError(), m.left(), m.right(),
          type, inputs, literals, sink);
      default -> sink.decline(VarkaZonedDeclines.reason(e).orElse("a decimal operator no arm "
          + "builds yet: the rounding functions are row 351's, and a quotient is no row's in "
          + "this milestone"), e);
    };
  }

  /**
   * Why a value of {@code type}, wider than the long lane, declines: as a long, which
   * {@link #value} asks, the wide representation is row 359's lane pair, which {@link #pair}
   * builds instead, a cast that rescales into it included, the one coercion puts over the operand
   * of the smaller scale or over a choice's branch of the smaller scale; a cast over that rescale
   * which lowers the scale or the integral digits can round or overflow, rows 350 and 364's. A
   * sum, difference or product names the row of its own wide form instead, which is the more
   * precise answer, and so does a cast, a negation, a choice or a pick over one, which
   * {@link #pair} reads before it builds any of them.
   */
  private static String wideReason(Expression e, DecimalType type) {
    // A cast from a TIMESTAMP is named by its own row, whatever the target's width.
    Optional<String> zoned = VarkaZonedDeclines.reason(e);
    if (zoned.isPresent()) {
      return zoned.get();
    }
    return switch (e) {
      case RuntimeReplaceable r when r.replacement().dataType() instanceof DecimalType ->
          wideReason(r.replacement(), type);
      // A sum widePair builds is two words, so only a consumer that reads one long declines it.
      case Expression a when uncappedSum(a) || cappedKeepingScale(a) -> "a decimal sum or "
          + "difference past " + MAX_PRECISION
          + " digits is two words, which a consumer of one long does not read (row 359's)";
      // A widening, shortcut or checked product is two words too, so only a consumer of one
      // long declines it.
      case Expression a when pairWidening(a) || pairShortcut(a) || pairChecked(a) ->
          "a decimal product past " + MAX_PRECISION + " digits is two words, which a consumer "
              + "of one long does not read (row 359's)";
      case Add a when a.left().dataType() instanceof DecimalType t1
          && a.right().dataType() instanceof DecimalType t2 -> sumReason("sum", a, t1, t2);
      case Subtract a when a.left().dataType() instanceof DecimalType t1
          && a.right().dataType() instanceof DecimalType t2 ->
          sumReason("difference", a, t1, t2);
      case Multiply m when m.left().dataType() instanceof DecimalType t1
          && m.right().dataType() instanceof DecimalType t2 -> productReason(m, t1, t2);
      case Expression a when a instanceof Remainder || a instanceof Pmod -> "a decimal remainder "
          + "past " + MAX_PRECISION + " digits is two words, which a consumer of one long does "
          + "not read (row 359's)";
      case Cast c when c.child().dataType() instanceof DayTimeIntervalType
          && !VarkaDecimalCastCompiler.integralIntoWide(c)
          && !VarkaDecimalCastCompiler.instantIntoWide(c) -> "a cast of a day-time interval to a "
          + "decimal wider than " + MAX_PRECISION
          + " digits that can round or overflow (VARKA-103)";
      default -> {
        boolean rescales = rescalesUp(e, type);
        if (rescales && lowersOverRescale(e)) {
          yield "a decimal cast that lowers the scale or the integral digits of a decimal wider "
              + "than " + MAX_PRECISION + " digits can round or overflow, rows 350 and 364's";
        }
        // A rescale that keeps every digit is a Pair's (atPairScale), so the rows of an
        // arithmetic beside it come first; alone it is two words, which a consumer of one long,
        // such as value(), does not read.
        Optional<String> below = wideArithmeticBelow(e);
        if (below.isPresent() || !rescales) {
          yield below.orElse("a decimal wider than " + MAX_PRECISION + " digits is row 359's");
        }
        yield "a rescale to a decimal wider than " + MAX_PRECISION + " digits is two words, "
            + "which a consumer of one long does not read (row 359's)";
      }
    };
  }

  /**
   * The reason of the sums, differences and products past 18 digits under {@code e}, reached
   * through the casts, negations, choices and picks over them, as {@code -(x + y)} reaches its
   * sum, or empty where none is and no cast lowers. Every wide child's reason is read, with row
   * 350 for a cast that lowers the scale or the integral digits (beside 359 over no arithmetic,
   * and 363 where it lowers a wide value's scale),
   * and two or more name their rows' union in ascending order, so that {@code IF(p, x + y, a * b)}
   * and {@code IF(p, a * b, x + y)} decline alike.
   */
  private static Optional<String> wideArithmeticBelow(Expression e) {
    if (!(e instanceof Cast || e instanceof UnaryMinus || e instanceof Abs || e instanceof If
        || e instanceof CaseWhen || e instanceof Coalesce || e instanceof Greatest
        || e instanceof Least || e instanceof ExactDecimalBound)) {
      return Optional.empty();
    }
    var reasons = new TreeSet<String>();
    boolean named = false; // whether a row besides the wide value's own 359 is named
    for (Expression child : CollectionConverters.asJava(e.children())) {
      Expression at = child instanceof RuntimeReplaceable r ? r.replacement() : child;
      if (at.dataType() instanceof DecimalType t && t.precision() > MAX_PRECISION) {
        // An uncapped sum, one capped with its scale kept, a widening product, a shortcut
        // product, a checked product, a one-digit cut, a product cut from 256 bits and a sum
        // rounded by the split form are a Pair's (widePair, cappedKeepingScale, wideningProduct,
        // pairProduct, checkedProduct, cutPair, wideCutPair, splitSum), so over any only the
        // wide form above is owed.
        Optional<String> below = uncappedSum(at) || cappedKeepingScale(at) || pairWidening(at)
            || pairShortcut(at) || pairChecked(at) || cutPair(at) || wideCutPair(at)
            || splitOf(at).isPresent()
            ? Optional.empty()
            : at instanceof Add || at instanceof Subtract || at instanceof Multiply
            ? Optional.of(wideReason(at, t)) : wideArithmeticBelow(at);
        named |= below.isPresent();
        reasons.add(below.orElse("row 359's"));
      }
    }
    if (e instanceof Cast c && c.child().dataType() instanceof DecimalType from
        && !keepsDigits(from, (DecimalType) c.dataType())
        && !cutsExactly(from, (DecimalType) c.dataType())) {
      reasons.addAll(named ? List.of("row 350's") : List.of("row 350's", "row 359's"));
      // A wide value's rescale down rounds HALF_UP by a 128-bit division, row 363's: the cast
      // coercion puts over the larger scale where the common type is capped at 38 digits.
      if (from.precision() > MAX_PRECISION
          && from.scale() > ((DecimalType) c.dataType()).scale()) {
        reasons.add("row 363's");
      }
      named = true;
    }
    if (!named || reasons.size() == 1) {
      return named ? Optional.of(reasons.first()) : Optional.empty();
    }
    // The rows a reason names are the three digits after "row ", "rows ", ", " or " and ".
    List<String> rows = Pattern.compile("(?<=rows? |, | and )\\d{3}\\b").matcher(String.join(
        " ", reasons)).results().map(m -> m.group()).distinct().sorted().toList();
    int n = rows.size();
    return Optional.of("a cast, a negation, a choice or a pick over decimals wider than "
        + MAX_PRECISION + " digits is " + (n == 1 ? "row " + rows.get(0) : "rows "
        + String.join(", ", rows.subList(0, n - 1)) + " and " + rows.get(n - 1)) + "'s");
  }

  /**
   * Whether {@code e} is a sum or difference whose exact type is within 38 digits, which
   * {@link #widePair} builds over operands it can read, each at its scale or rescaled to it
   * ({@link #atPairScale}): the type rule alone, since every rescale such a sum needs has a form.
   */
  private static boolean uncappedSum(Expression e) {
    return (e instanceof Add || e instanceof Subtract)
        && e.children().apply(0).dataType() instanceof DecimalType t1
        && e.children().apply(1).dataType() instanceof DecimalType t2
        && ResultType.ofSum(t1, t2).precision() <= DecimalType.MAX_PRECISION();
  }

  /** A sum or difference Spark caps at 38 digits with its scale kept (class K), each
   *  operand already at that scale or a constant. */
  private static boolean cappedKeepingScale(Expression e) {
    return (e instanceof Add || e instanceof Subtract)
        && e.children().apply(0).dataType() instanceof DecimalType t1
        && e.children().apply(1).dataType() instanceof DecimalType t2
        && e.dataType() instanceof DecimalType type
        && ResultType.ofSum(t1, t2).precision() > DecimalType.MAX_PRECISION()
        && type.precision() == DecimalType.MAX_PRECISION()
        && type.scale() == Math.max(t1.scale(), t2.scale())
        && atCappedScale(e.children().apply(0), t1, type.scale())
        && atCappedScale(e.children().apply(1), t2, type.scale());
  }

  /**
   * Whether class K reads {@code e} at scale {@code s}: at {@code s}, a constant, or rescaled to
   * it. Any value within 18 digits and a {@code BIGINT} under coercion's cast rescale by any
   * {@code k}; a pair by at most 18 digits, which {@link #atCappedPairScale} guards where the
   * product can leave 38 digits.
   */
  private static boolean atCappedScale(Expression e, DecimalType t, int s) {
    return t.scale() == s || e.foldable() || !isWide(e) || s - t.scale() <= MAX_PRECISION
        || coercedBigint(e, t);
  }

  /**
   * A {@code BIGINT} under coercion's cast into a wide decimal of scale 0, which a long's
   * rescale reads rather than a pair's ({@link #atScale}); every long has at most 19 digits.
   */
  private static boolean coercedBigint(Expression e, DecimalType t) {
    return e instanceof Cast c && DataTypes.LongType.equals(c.child().dataType())
        && t.scale() == 0 && isWide(e);
  }

  /**
   * A 64-bit value: a decimal within 18 digits, or a {@code BIGINT} under coercion's cast to a
   * decimal of scale 0, whose value is the long's whatever the precision says.
   */
  private static boolean longValued(Expression e) {
    // A BIGINT under its cast is a long only where the cast is wide: a target within 18 digits
    // is row 350's cast, which the product's operand compiler does not build.
    return e.dataType() instanceof DecimalType t
        && (t.precision() <= MAX_PRECISION
            || (e instanceof Cast c && DataTypes.LongType.equals(c.child().dataType())
                && t.scale() == 0 && isWide(e)));
  }

  /**
   * Whether {@code e} is a product of two 64-bit values typed past 18 digits with the scale
   * {@code s1 + s2} kept, which {@link #wideningProduct} builds, reached through a TRY form too.
   */
  private static boolean pairWidening(Expression e) {
    Expression at = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    return at instanceof Multiply m && m.left().dataType() instanceof DecimalType t1
        && m.right().dataType() instanceof DecimalType t2
        && m.dataType() instanceof DecimalType type && type.precision() > MAX_PRECISION
        && type.scale() == t1.scale() + t2.scale()
        && longValued(m.left()) && longValued(m.right());
  }

  /**
   * The exact result type Spark's rule gives an arithmetic node over two decimal operands, before
   * any cap at 38 digits: a pair of ints, since {@code DecimalType} refuses a precision past 38.
   */
  private record ResultType(int precision, int scale) {

    /** A sum's or difference's: {@code (max(p1 - s1, p2 - s2) + S + 1, S)}, {@code S} the
     *  larger scale. */
    static ResultType ofSum(DecimalType t1, DecimalType t2) {
      int s = Math.max(t1.scale(), t2.scale());
      return new ResultType(Math.max(t1.precision() - t1.scale(),
          t2.precision() - t2.scale()) + s + 1, s);
    }

    /** A product's: {@code (p1 + p2 + 1, s1 + s2)}. */
    static ResultType ofProduct(DecimalType t1, DecimalType t2) {
      return new ResultType(t1.precision() + t2.precision() + 1, t1.scale() + t2.scale());
    }

    /** A remainder's: {@code (min(p1 - s1, p2 - s2) + S, S)}, {@code S} the larger scale. It is
     *  within 38 digits: at most the precision of the operand whose scale is {@code S}. */
    static ResultType ofRemainder(DecimalType t1, DecimalType t2) {
      int s = Math.max(t1.scale(), t2.scale());
      return new ResultType(Math.min(t1.precision() - t1.scale(),
          t2.precision() - t2.scale()) + s, s);
    }

    /** As {@code DecimalType.simpleString} renders a type, whatever the precision. */
    String simpleString() {
      return "decimal(" + precision + "," + scale + ")";
    }
  }

  /**
   * A scale Spark cuts past 38 digits (row 363), read from the node's resolved type and never
   * from the session's setting, so either rule's cut is one: {@code k} digits dropped from the
   * exact value of at most {@code bound}, rounded {@code HALF_UP}, and whether the rounded value
   * can pass the type's precision, Spark's check being live ({@code checked}), or cannot
   * (`VARKA-363.md` 0 item 7). A sum's bound is that of its operands rescaled to the larger scale.
   */
  record Cut(int k, BigInteger bound, boolean checked) {

    /** {@code t1 * t2} typed {@code result}: the bound {@code (10^p1 - 1)(10^p2 - 1)}. */
    static Optional<Cut> ofProduct(DecimalType t1, DecimalType t2, DecimalType result) {
      return of(digits(t1).multiply(digits(t2)), t1.scale() + t2.scale(), result);
    }

    /** {@code t1 + t2} or {@code t1 - t2} typed {@code result}. */
    static Optional<Cut> ofSum(DecimalType t1, DecimalType t2, DecimalType result) {
      int s = Math.max(t1.scale(), t2.scale());
      return of(digits(t1).multiply(BigInteger.TEN.pow(s - t1.scale()))
          .add(digits(t2).multiply(BigInteger.TEN.pow(s - t2.scale()))), s, result);
    }

    /** t1 + t2 or t1 - t2 typed result, of two scales and cut: its split, else empty. */
    static Optional<Split> ofSplit(DecimalType t1, DecimalType t2, DecimalType result) {
      int big = Math.max(t1.scale(), t2.scale());
      if (t1.scale() == t2.scale() || result.scale() >= big) {
        return Optional.empty();
      }
      boolean leftIsA = t1.scale() < t2.scale();
      DecimalType a = leftIsA ? t1 : t2;
      DecimalType b = leftIsA ? t2 : t1;
      int j = big - a.scale();
      int k = big - result.scale();
      int i = j - k;
      if (k == j + 1) {
        // Every such pair has a coarser operand of 38 digits and a dead check (11.4.7).
        return Optional.of(new Split(Split.Form.DIGIT, k, j, i, leftIsA, false));
      }
      BigInteger ten = BigInteger.TEN.pow(k);
      BigInteger top = digits(a).multiply(BigInteger.TEN.pow(i))
          .add(digits(b).add(ten.shiftRight(1)).divide(ten));
      Split.Form form = a.precision() + i <= DecimalType.MAX_PRECISION()
          ? Split.Form.SPLIT : Split.Form.GUARDED;
      return Optional.of(new Split(form, k, j, i, leftIsA, top.compareTo(digits(result)) > 0));
    }

    private static BigInteger digits(DecimalType t) {
      return BigInteger.TEN.pow(t.precision()).subtract(BigInteger.ONE);
    }

    private static Optional<Cut> of(BigInteger bound, int scale, DecimalType result) {
      int k = scale - result.scale();
      if (k <= 0) {
        return Optional.empty();
      }
      BigInteger ten = BigInteger.TEN.pow(k);
      BigInteger rounded = bound.add(ten.shiftRight(1)).divide(ten);
      return Optional.of(new Cut(k, bound, rounded.compareTo(digits(result)) > 0));
    }
  }

  /**
   * A class C sum or difference of two scales (VARKA-363.md 11.4.6 to 11.4.8): a, the
   * operand of the smaller scale, is rescaled up by j digits, Spark cuts k, and the
   * result's scale is a's plus i = j - k (-1 for the digit form). Part 363c2 reads j, whose
   * digit form has k = j + 1.
   */
  record Split(Form form, int k, int j, int i, boolean leftIsA, boolean checked) {
    enum Form { SPLIT, DIGIT, GUARDED }
  }

  /**
   * Whether {@code e} is a cut {@link #cutProduct} or {@link #cutSum} builds, reached through a
   * TRY form: a product whose operands' digits are at most 38, so that the exact product fits
   * the low 127 bits of {@link #productWords}, or a sum or difference of two operands of one
   * scale, below {@code 2 * 10^38}; in either, the cut's check dead. Spark cuts both by one digit
   * only: each has the exact precision 39, so the type's scale is {@code S - 1} where {@code S}
   * passes 6 and is kept otherwise (`VARKA-363.md` 10). A wider dividend is
   * {@link #wideCutProduct}'s, and two scales are row 363c's.
   */
  private static boolean cutPair(Expression e) {
    Expression at = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    if (!(at.dataType() instanceof DecimalType type)
        || at.children().size() != 2
        || !(at.children().apply(0).dataType() instanceof DecimalType t1)
        || !(at.children().apply(1).dataType() instanceof DecimalType t2)) {
      return false;
    }
    Optional<Cut> cut = switch (at) {
      case Multiply _ when t1.precision() + t2.precision() <= DecimalType.MAX_PRECISION() ->
          Cut.ofProduct(t1, t2, type);
      case Add _ when t1.scale() == t2.scale() -> Cut.ofSum(t1, t2, type);
      case Subtract _ when t1.scale() == t2.scale() -> Cut.ofSum(t1, t2, type);
      default -> Optional.empty();
    };
    return cut.isPresent() && !cut.get().checked()
        && cut.get().bound().bitLength() <= 2 * Long.SIZE;
  }

  /** e's split where e is an Add or a Subtract of two decimals (Cut.ofSplit), else empty. */
  private static Optional<Split> splitOf(Expression e) {
    if ((e instanceof Add || e instanceof Subtract)
        && e.dataType() instanceof DecimalType type
        && e.children().apply(0).dataType() instanceof DecimalType t1
        && e.children().apply(1).dataType() instanceof DecimalType t2) {
      return Cut.ofSplit(t1, t2, type);
    }
    return Optional.empty();
  }

  /**
   * Whether {@code e} is a product {@link #wideCutProduct} builds: its scale cut, its operands'
   * digits past 38 so that the exact product may need 256 bits and the check may be live
   * (`VARKA-363.md` 11.4.5), reached through a TRY form too. The form is read from the types
   * alone, so either setting's cut is one.
   */
  private static boolean wideCutPair(Expression e) {
    Expression at = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    return at instanceof Multiply m && m.left().dataType() instanceof DecimalType t1
        && m.right().dataType() instanceof DecimalType t2
        && m.dataType() instanceof DecimalType type
        && ProductForm.of(t1, t2, type, longValued(m.left()) && longValued(m.right()))
            == ProductForm.CUT
        && t1.precision() + t2.precision() >= DecimalType.MAX_PRECISION() + 1;
  }

  /**
   * Why class K declines a pair operand rescaled by more than 18 digits: a pair's rescale against
   * the sum's scale has a form only to 18 digits, and no row of this milestone owns the rest.
   */
  private static final String CAPPED_RESCALE_PAST_18 = "a decimal sum capped at 38 digits over "
      + "a wide operand rescaled by more than " + MAX_PRECISION + " digits is no row's in this "
      + "milestone";

  /**
   * Why a sum or difference {@code e} past 18 digits that {@link #widePair} does not build
   * declines: past 38 digits, which only an operand past 18 digits reaches, Spark caps it; with
   * the scale cut its rounding is row 363's, and with the scale kept over a pair rescaled by more
   * than 18 digits there is no form ({@link #atCappedPairScale}). A capped sum at one scale or
   * over a rescaled operand ({@link #cappedKeepingScale}) and one within 38 ({@link #uncappedSum})
   * are built.
   */
  private static String sumReason(String what, Expression e, DecimalType t1, DecimalType t2) {
    int p = ResultType.ofSum(t1, t2).precision();
    if (p > DecimalType.MAX_PRECISION() && e.dataType() instanceof DecimalType type
        && type.precision() == DecimalType.MAX_PRECISION()) {
      if (type.scale() < Math.max(t1.scale(), t2.scale())) {
        return "a decimal " + what + " of " + p + " digits, capped at "
            + DecimalType.MAX_PRECISION() + " with its scale cut, is row 363's";
      }
      return "a decimal " + what + " capped at " + DecimalType.MAX_PRECISION() + " digits over "
          + "a wide operand rescaled by more than " + MAX_PRECISION + " digits is no row's in "
          + "this milestone";
    }
    return arithmeticReason(what, p, "360", "360 and 363");
  }

  /**
   * Why a product past 18 digits declines: the row its {@link ProductForm} names. The shortcut
   * and the column sum have no reason of their own, since {@link #pairProduct} and
   * {@link #checkedProduct} build them; their forms are listed with the long and widening
   * products' text for an unreachable case.
   */
  private static String productReason(Multiply m, DecimalType t1, DecimalType t2) {
    int digits = ResultType.ofProduct(t1, t2).precision();
    return switch (ProductForm.of(t1, t2, (DecimalType) m.dataType(),
        longValued(m.left()) && longValued(m.right()))) {
      case LONG, WIDENING, SHORTCUT -> arithmeticReason("product", digits, "361", "362 and 363");
      case COLUMN_SUM -> "a decimal product of " + digits + " digits, capped at "
          + DecimalType.MAX_PRECISION() + " with its scale kept, is row 362's column sum";
      case CUT -> "a decimal product of " + digits + " digits, capped at "
          + DecimalType.MAX_PRECISION() + " with its scale cut, is row 363's";
    };
  }

  /**
   * Which row computes a decimal product of {@code t1} and {@code t2} that Spark types
   * {@code result} (`VARKA-362.md` 11.4.1): a pure function of the types, but for whether both
   * operands are 64-bit values, which a {@code BIGINT} under coercion's cast is whatever its
   * precision says. The order is the plan's: the cut test before the widening test, so that a
   * {@code BIGINT} times a {@code DECIMAL(18, s)} with {@code s > 6} is row 363's.
   */
  enum ProductForm {
    /** A result within 18 digits: one long multiply (row 349). */
    LONG,
    /** The scale cut, by either setting of {@code allowPrecisionLoss} (row 363). */
    CUT,
    /** Two 64-bit values whose product passes 18 digits: the widening multiply (row 361). */
    WIDENING,
    /**
     * The scale kept and the operands' digits {@code p1 + p2 <= 38}: the product is below
     * {@code 10^38 - 1}, so it fits 128 bits and Spark's check is dead in every mode
     * (`VARKA-362.md` 11.4.2), and {@link #pairProduct} builds it.
     */
    SHORTCUT,
    /** The scale kept and {@code p1 + p2 >= 39}: 256 bits and a live check (362b). */
    COLUMN_SUM;

    static ProductForm of(DecimalType t1, DecimalType t2, DecimalType result,
        boolean bothLongValued) {
      if (result.precision() <= MAX_PRECISION) {
        return LONG;
      }
      if (result.scale() != t1.scale() + t2.scale()) {
        return CUT;
      }
      if (bothLongValued) {
        return WIDENING;
      }
      return t1.precision() + t2.precision() <= DecimalType.MAX_PRECISION() ? SHORTCUT
          : COLUMN_SUM;
    }
  }

  /** Whether {@code e} is a product {@link #pairProduct} builds, reached through a TRY form. */
  private static boolean pairShortcut(Expression e) {
    Expression at = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    return at instanceof Multiply m && m.left().dataType() instanceof DecimalType t1
        && m.right().dataType() instanceof DecimalType t2
        && m.dataType() instanceof DecimalType type
        && ProductForm.of(t1, t2, type, longValued(m.left()) && longValued(m.right()))
            == ProductForm.SHORTCUT;
  }

  /**
   * Whether {@code e} is a product {@link #checkedProduct} builds, reached through a TRY form:
   * the scale kept and the operands' digits {@code p1 + p2 >= 39}, past the 128 bits the
   * shortcut's bound gives.
   */
  private static boolean pairChecked(Expression e) {
    Expression at = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    return at instanceof Multiply m && m.left().dataType() instanceof DecimalType t1
        && m.right().dataType() instanceof DecimalType t2
        && m.dataType() instanceof DecimalType type
        && ProductForm.of(t1, t2, type, longValued(m.left()) && longValued(m.right()))
            == ProductForm.COLUMN_SUM;
  }

  /**
   * Why an arithmetic node typed past 18 digits, its exact result of {@code p} digits, has no
   * long form: it is the wider rows' ({@code to38} up to 38 digits, {@code past38} where Spark
   * caps it). A node typed wide whose rule gives 18 digits or fewer, which no analysed tree
   * holds, has only the wide type's reason.
   */
  private static String arithmeticReason(String what, int p, String to38, String past38) {
    if (p <= MAX_PRECISION) {
      return "a decimal wider than " + MAX_PRECISION + " digits is row 359's";
    }
    if (p > DecimalType.MAX_PRECISION()) {
      return "a decimal " + what + " of " + p + " digits, capped at "
          + DecimalType.MAX_PRECISION() + ", is rows " + past38 + "'s";
    }
    return "a decimal " + what + " of " + p + " digits is row " + to38 + "'s";
  }

  /**
   * Whether {@code e}, of {@code type}, rescales up into a type wider than 18 digits: a cast to it
   * from a decimal of a smaller scale, or any other cast, a negation, an {@code abs}, a choice or a
   * pick over a wide value that does - {@code IF(p, d18, d9s4)} at {@code DECIMAL(22, 4)} casts
   * its {@code d18} branch up by two digits of scale, and {@code -IF(p, d18, d9s4)} negates that.
   */
  private static boolean rescalesUp(Expression e, DecimalType type) {
    return switch (e) {
      case Cast c when c.child().dataType() instanceof DecimalType from ->
          from.scale() < type.scale() || rescalesIntoWide(c.child());
      case UnaryMinus m -> rescalesIntoWide(m.child());
      case Abs a -> rescalesIntoWide(a.child());
      case If _, CaseWhen _, Coalesce _, Greatest _, Least _ -> {
        for (Expression child : CollectionConverters.asJava(e.children())) {
          if (rescalesIntoWide(child)) {
            yield true;
          }
        }
        yield false;
      }
      default -> false;
    };
  }

  /**
   * Whether, on the path {@link #rescalesUp} walks in {@code e}, a cast that lowers the scale or
   * the integral digits sits at or over the rescale - {@code CAST(IF(p, d18s2, d9s4) AS
   * DECIMAL(20, 2))} lowers by two digits of scale the choice whose branch was rescaled up - so
   * that the cast is row 350's beside the wide rescale.
   */
  private static boolean lowersOverRescale(Expression e) {
    return switch (e) {
      case Cast c when c.child().dataType() instanceof DecimalType from
          && c.dataType() instanceof DecimalType to ->
          (!keepsDigits(from, to) && rescalesUp(c, to)) || wideLowersOverRescale(c.child());
      case UnaryMinus m -> wideLowersOverRescale(m.child());
      case Abs a -> wideLowersOverRescale(a.child());
      case If _, CaseWhen _, Coalesce _, Greatest _, Least _ -> {
        for (Expression child : CollectionConverters.asJava(e.children())) {
          if (wideLowersOverRescale(child)) {
            yield true;
          }
        }
        yield false;
      }
      default -> false;
    };
  }

  /** {@link #lowersOverRescale} of {@code e} where it is a decimal wider than 18 digits. */
  private static boolean wideLowersOverRescale(Expression e) {
    return e.dataType() instanceof DecimalType t && t.precision() > MAX_PRECISION
        && lowersOverRescale(e);
  }

  /** Whether {@code e} is a decimal wider than 18 digits that {@link #rescalesUp} into. */
  private static boolean rescalesIntoWide(Expression e) {
    return e.dataType() instanceof DecimalType t && t.precision() > MAX_PRECISION
        && rescalesUp(e, t);
  }

  /**
   * {@code x} at {@code k} more digits of scale: the identity at {@code k = 0}, and otherwise a
   * wrapping multiply by the slot {@code 10^k}, which never wraps since
   * {@code |u * 10^k| <= 10^(p + k) - 10^k < 2^63}. The result is of type
   * {@code (p + k, s + k)}. A rescale past 18 digits has no long form and is refused by
   * throwing: the callers check the type rule first.
   */
  static Scaled rescale(Scaled x, int k, DeclineSink sink) {
    int p = x.type().precision();
    if (k < 0 || p + k > MAX_PRECISION) {
      throw VarkaErrors.illegalArgument("a rescale of " + x.type() + " by " + k
          + " digits leaves the long lane");
    }
    if (k == 0) {
      return x;
    }
    var type = new DecimalType(p + k, x.type().scale() + k);
    return new Scaled(new IntArith(IntOp.MUL, Overflow.WRAP, x.unscaled(),
        sink.longSlot(Decimal.POW_10()[k])), type);
  }

  /**
   * {@code left OP right} over two decimals, {@code op} one of the five signed comparisons, or
   * empty with the reason noted. Type coercion gives both operands one type, a rescale sitting
   * inside the operand that was cast. Two values of one scale compare as their unscaled values
   * whatever their precisions, so only the scales are held equal: a hand-built tree of two scales
   * declines rather than comparing unscaled values of two scales. Within 18 digits the unscaled
   * values are longs and one {@link Compare} orders them; wider, each side is a {@link Pair} and
   * the words compare ({@code DecimalWords.compare}).
   */
  static Optional<Cond> comparison(CompareOp op, Expression whole, Expression left,
      Expression right, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return compared(whole, left, right, inputs, literals, sink, (l, r) -> new Compare(op, l, r),
        (l, r) -> DecimalWords.compare(op, l.lo(), l.hi(), r.lo(), r.hi()));
  }

  /** {@code left <=> right} over two decimals, as {@link #comparison} reads its operands. */
  static Optional<Cond> nullSafeEqual(Expression whole, Expression left, Expression right,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return compared(whole, left, right, inputs, literals, sink, NullSafeEqual::new,
        (l, r) -> DecimalWords.nullSafeEqual(l.lo(), l.hi(), r.lo(), r.hi()));
  }

  private static Optional<Cond> compared(Expression whole, Expression left, Expression right,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink,
      BiFunction<VarkaVectorIR, VarkaVectorIR, Cond> longs, BiFunction<Pair, Pair, Cond> words) {
    sink.enterDecimal();
    try {
      if (!isWide(left) && !isWide(right)) {
        return compiledOperands(whole, left, right, inputs, literals, sink)
            .map(both -> longs.apply(both.get(0), both.get(1)));
      }
      // A rescale into the wide common type is pair's rescaling cast (atPairScale).
      Optional<Pair> l = pair(left, inputs, literals, sink);
      if (l.isEmpty()) {
        return Optional.empty();
      }
      Optional<Pair> r = pair(right, inputs, literals, sink);
      if (r.isEmpty()) {
        return Optional.empty();
      }
      if (l.get().type().scale() != r.get().type().scale()) {
        return sink.decline("a comparison of decimals of two scales with no cast to one", whole);
      }
      return Optional.of(words.apply(l.get(), r.get()));
    } finally {
      sink.exitDecimal();
    }
  }

  /** Whether {@code e} is a decimal wider than 18 digits, which a {@link Pair} holds. */
  private static boolean isWide(Expression e) {
    return e.dataType() instanceof DecimalType t && t.precision() > MAX_PRECISION;
  }

  /**
   * The decimal {@code e} as a {@link Pair}, or empty with the reason noted. A value within 18
   * digits is its {@link #value} and the sign extension {@code u >> 63}, which is the high word
   * of a long's value read as 128 bits ({@link #signExtended}). A wider one is a constant's two
   * slots (the null constant's two {@code NullValue}s), a column's two word leaves, a cast that
   * keeps every digit, its child rescaled to the cast's scale ({@link #atPairScale}) - the cast
   * coercion puts over the narrower side of {@code d18 < d38} among them -, a {@code BIGINT}
   * under its cast to a type of 19 integral digits, rescaled to its scale ({@link #bigintPair}),
   * and a {@code TINYINT}, {@code SMALLINT} or {@code INT} under its cast to a type of 3, 5 or
   * 10 integral digits, widened to the long and rescaled the same way ({@link #integralPair}),
   * as the whole units of an interval are,
   * a {@code TIMESTAMP} under its cast, and a day-time interval ending in {@code SECOND} under
   * its cast to a type that keeps its microseconds ({@link #instantPair}),
   * the nanoseconds since the epoch of a nanosecond timestamp ({@link #unixNanosPair}),
   * a cast that cuts the scale and cannot overflow ({@link #cutCast}) and the floor or ceiling
   * that compares such a value exactly ({@link #exactBound}),
   * an uncapped sum or difference and one capped at 38 digits with its scale kept
   * ({@link #widePair}, {@link #cappedKeepingScale}), a product of two 64-bit values
   * ({@link #wideningProduct}), one whose operands' digits sum to 38 or fewer
   * ({@link #pairProduct}) or one past that with its scale kept ({@link #checkedProduct}),
   * a product cut by one digit within 128 bits or a sum or difference of one scale cut by one
   * digit ({@link #cutProduct}, {@link #cutSum}), a product cut wider than that over 256 bits
   * ({@link #wideCutProduct}), a sum or difference of two scales rounded by the split form
   * ({@link #splitSum}), and, over any of these whose validity is its
   * operands', the forms of 2.5 that cannot fail:
   * {@code -x} and {@code abs(x)} by the words' borrow ({@link #negated}), and the choices and
   * picks word by word under one condition ({@link #pairChoice}, {@link #pairPick}). A pick over
   * a sum capped at 38 digits declines, since that sum's validity is its check's and not its
   * operands' ({@link #valid}), and so does one over a checked product.
   * Every other wide form declines naming its row.
   */
  private static Optional<Pair> pair(Expression e, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (!(e.dataType() instanceof DecimalType type)) {
      return sink.decline("a decimal operator over a " + e.dataType().simpleString()
          + " operand", e);
    }
    if (type.scale() < 0) {
      return sink.decline("a decimal of negative scale is declined everywhere (the milestone "
          + "plan's 2.8)", e);
    }
    if (!isWide(e)) {
      return value(e, inputs, literals, sink).map(x -> signExtended(x.unscaled(), x.type(), sink));
    }
    if (e.foldable()) {
      return widePairLiteral(e, type, sink);
    }
    // A wide sum, difference or product anywhere under a cast, a negation, a choice or a pick
    // declines with the union of every such operand's rows (wideArithmeticBelow), read before
    // the arms below descend and stop at the first operand that declines, so that
    // IF(p, x + y, a * b) and IF(p, a * b, x + y) decline alike.
    if (wideArithmeticBelow(e).isPresent()) {
      return sink.decline(wideReason(e, type), e);
    }
    return switch (e) {
      case BoundReference br -> columnPair(br, type, inputs, sink);
      // A cast that keeps every digit, the scale kept or raised, which Spark emits without a
      // check (`VARKA-360.md` 2.6): its child rescaled to the cast's scale as a sum's operand is.
      case Cast c when c.child().dataType() instanceof DecimalType from
          && keepsDigits(from, type) ->
          atPairScale(c, c.child(), from, type.scale(), inputs, literals, sink)
              .map(p -> new Pair(p.lo(), p.hi(), type));
      // A cast that lowers the scale and cannot round up past the type's digits: the cast
      // coercion puts it over the operand of the finer scale when the common type is cut at 38
      // digits (`DecimalPrecisionTypeCoercion.widerDecimalType`), HALF_UP, as Spark's
      // Decimal.changePrecision rounds (`VARKA-359.md` 10.10).
      case Cast c when c.child().dataType() instanceof DecimalType from
          && cutsExactly(from, type) -> VarkaNodeCompiler.inFamily(VarkaFamily.DECIMAL_CAST,
              () -> cutCast(c, from, type, inputs, literals, sink), c, sink);
      // The floor or the ceiling coercion puts beside that cast in a comparison, which it makes
      // exact.
      case ExactDecimalBound b when boundsExactly(b) -> VarkaNodeCompiler.inFamily(
          VarkaFamily.DECIMAL_CAST, () -> exactBound(b, type, inputs, literals, sink), b, sink);
      case Cast c when DataTypes.LongType.equals(c.child().dataType()) ->
          bigintPair(c, type, inputs, literals, sink);
      // An interval's whole units under the cast into a type whose integral digits hold every
      // value of them, which cannot fail: a long, as a BIGINT is.
      case Cast c when VarkaDecimalCastCompiler.holdsUnits(c.child().dataType())
          && VarkaDecimalCastCompiler.integralIntoWide(c) ->
          VarkaNodeCompiler.inFamily(VarkaFamily.DECIMAL_CAST,
              () -> integralPair(c, type, inputs, literals, sink), c, sink);
      // A TINYINT, SMALLINT or INT column under its cast into a type whose integral digits hold
      // every value of it, which Spark emits without a check: the long, as a BIGINT is.
      case Cast c when VarkaDecimalCastCompiler.integralIntoWide(c) ->
          integralPair(c, type, inputs, literals, sink);
      // A TIMESTAMP's microseconds, rounded, or guarded where the type cannot hold them all, and
      // those of a day-time interval of a SECOND end where it keeps them (rows 669 and 103).
      case Cast c when VarkaDecimalCastCompiler.instantIntoWide(c) ->
          VarkaNodeCompiler.inFamily(VarkaFamily.DECIMAL_CAST,
              () -> instantPair(c, type, inputs, literals, sink), c, sink);
      case UnixNanos u -> unixNanosPair(u, type, inputs, literals, sink);
      // A cut by one digit, the product within 128 bits or the sum or difference of one scale
      // (363a3), ahead of the uncapped and kept-scale forms it is exclusive with.
      case Add a when cutPair(a) ->
          cutSum(IntOp.ADD, a.left(), a.right(), type, inputs, literals, sink);
      case Subtract a when cutPair(a) ->
          cutSum(IntOp.SUB, a.left(), a.right(), type, inputs, literals, sink);
      case Add a when splitOf(a).isPresent() ->
          splitSum(a, splitOf(a).get(), type, inputs, literals, sink);
      case Subtract a when splitOf(a).isPresent() ->
          splitSum(a, splitOf(a).get(), type, inputs, literals, sink);
      case Add a -> widePair(a, IntOp.ADD, a.left(), a.right(), type, inputs, literals, sink);
      case Subtract a -> widePair(a, IntOp.SUB, a.left(), a.right(), type, inputs, literals, sink);
      case Multiply m when cutPair(m) -> cutProduct(m, type, inputs, literals, sink);
      case Multiply m when wideCutPair(m) -> wideCutProduct(m, type, inputs, literals, sink);
      case Multiply m when pairShortcut(m) -> pairProduct(m, type, inputs, literals, sink);
      case Multiply m when pairChecked(m) -> checkedProduct(m, type, inputs, literals, sink);
      case Multiply m when pairWidening(m) ->
          wideningProduct(m, type, inputs, literals, sink);
      case Remainder r -> remainder(r, DivKind.REM, r.failOnError(), r.left(), r.right(), type,
          inputs, literals, sink);
      case Pmod m -> remainder(m, DivKind.PMOD, m.failOnError(), m.left(), m.right(), type,
          inputs, literals, sink);
      // Neither can fail or leave the precision: |-v| = |v| <= 10^p - 1, and Spark negates a
      // wide value exactly (Decimal.unary_-, SPARK-45438), so the words' borrow is its answer.
      case UnaryMinus m -> pair(m.child(), inputs, literals, sink)
          .map(p -> negated(p, type, sink));
      case Abs a -> pair(a.child(), inputs, literals, sink).map(p -> abs(p, type, sink));
      // nvl, nvl2, ifnull, nullif, nullifzero and zeroifnull arrive as their replacements.
      case RuntimeReplaceable r -> pair(r.replacement(), inputs, literals, sink)
          .map(p -> new Pair(p.lo(), p.hi(), type));
      // Under the switch of the family that claims each in the chain, as value() asks it.
      case If i -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> pairChoice(i,
          List.of(i.predicate()), List.of(i.trueValue()), i.falseValue(), type, inputs,
          literals, sink), i, sink);
      case CaseWhen c -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION,
          () -> pairCaseWhen(c, type, inputs, literals, sink), c, sink);
      case Coalesce c -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION,
          () -> pairCoalesce(c, type, inputs, literals, sink), c, sink);
      case Greatest g -> VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC,
          () -> pairPick(g, CollectionConverters.asJava(g.children()), CompareOp.GE, type,
              inputs, literals, sink), g, sink);
      case Least l -> VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC,
          () -> pairPick(l, CollectionConverters.asJava(l.children()), CompareOp.LE, type,
              inputs, literals, sink), l, sink);
      default -> sink.decline(wideReason(e, type), e);
    };
  }

  /**
   * {@code a + b'} ({@code x + y}, {@code x - y}) of two scales whose exact sum Spark cuts by
   * {@code k <= j} digits, rounded by the split form (`VARKA-363.md` 11.4.6), a {@link Split}:
   * {@code a} is rescaled up by {@code i = j - k} digits into {@code A}, and {@code b'}'s
   * magnitude is rounded twice, {@code T1 = A + sgn(b') HALF_UP(|b'| / 10^k)} and one less in
   * the magnitude, {@code T0}; the answer is {@code T0} where the sign test {@code w} holds and
   * {@code T1} elsewhere. The answer's magnitude is below {@code (10^38 - 1) + 10^37 < 2^127},
   * so no word wraps (the claim's {@code 2 * 10^38 - 2} is its integer envelope, not a word's);
   * where the check is live the words are guarded against {@code 10^38 - 1} in the eval mode's
   * way. Where {@code p_a + i > 38} ({@link Split.Form#GUARDED}) the operand rescaled into
   * {@code A} is held to at most {@code 10^(38 - i) - 1} by {@link #rescaleGuard}, which
   * declines the batch in every mode (`VARKA-363.md` 11.4.8).
   */
  private static Optional<Pair> splitSum(Expression e, Split s, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(TWO_LANE_WIDE_REASON, e);
    }
    if (s.form() == Split.Form.DIGIT) {
      return digitSum(e, s, type, inputs, literals, sink);
    }
    Expression left = e.children().apply(0);
    Expression right = e.children().apply(1);
    Optional<Pair> a = pair(s.leftIsA() ? left : right, inputs, literals, sink);
    if (a.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> b = pair(s.leftIsA() ? right : left, inputs, literals, sink);
    if (b.isEmpty()) {
      return Optional.empty();
    }
    // E = a * 10^j + b' (11.4.6): a + b keeps both; a - b negates b; b - a, with a on
    // the right of the Subtract, negates a. Each negation is exact: |v| <= 10^38 - 1.
    boolean sub = e instanceof Subtract;
    Pair av = sub && !s.leftIsA() ? negated(a.get(), sink) : a.get();
    Pair bv = sub && s.leftIsA() ? negated(b.get(), sink) : b.get();
    DecimalType aType = (DecimalType) (s.leftIsA() ? left : right).dataType();
    DecimalType bType = (DecimalType) (s.leftIsA() ? right : left).dataType();
    VarkaVectorIR zero = sink.longSlot(0L);
    VarkaVectorIR sb = new BitOp(BitOpKind.SHR, bv.hi(), sink.longSlot(Long.SIZE - 1));
    Pair beta = negatedWhere(bv.lo(), bv.hi(), sb, type, sink);
    Cond betaZero = new And(new Compare(CompareOp.EQ, beta.lo(), zero),
        new Compare(CompareOp.EQ, beta.hi(), zero));
    VarkaVectorIR nz = new CondValue(new Not(betaZero), LaneType.LONG);
    // b1 = beta - [beta != 0], one less in the magnitude; the borrow of a low word of 0.
    VarkaVectorIR b1lo = new IntArith(IntOp.SUB, Overflow.WRAP, beta.lo(), nz);
    VarkaVectorIR b1hi = new IntArith(IntOp.SUB, Overflow.WRAP, beta.hi(),
        borrow(beta.lo(), nz));
    BigInteger bBound = BigInteger.TEN.pow(bType.precision()).subtract(BigInteger.ONE);
    List<VarkaVectorIR> betaWords = List.of(beta.lo(), beta.hi());
    List<VarkaVectorIR> b1Words = List.of(b1lo, b1hi);
    VarkaVectorIR r1lo = new ScaleDown(betaWords, s.k(), bBound, ScaleRound.HALF_UP, 0);
    VarkaVectorIR r1hi = new ScaleDown(betaWords, s.k(), bBound, ScaleRound.HALF_UP, 1);
    VarkaVectorIR r0lo = new ScaleDown(b1Words, s.k(), bBound, ScaleRound.HALF_UP, 0);
    VarkaVectorIR r0hi = new ScaleDown(b1Words, s.k(), bBound, ScaleRound.HALF_UP, 1);
    // A = a * 10^i by one pairTimesWord where i <= 18 and two past it (i <= 36). The guarded
    // form's i is at most 6 and |a * 10^i| may pass 38 digits, so a is first held to at
    // most 10^(38 - i) - 1, which declines the batch (VARKA-363.md 11.4.8).
    Pair scaled;
    if (s.form() == Split.Form.GUARDED) {
      scaled = pairTimesWord(rescaleGuard(av, s.i(), sink), s.i(),
          new DecimalType(DecimalType.MAX_PRECISION(), aType.scale() + s.i()), sink);
    } else if (s.i() == 0) {
      scaled = av;
    } else {
      int first = Math.min(s.i(), 18);
      Pair once = pairTimesWord(av, first, new DecimalType(aType.precision() + first,
          aType.scale() + first), sink);
      scaled = s.i() <= 18 ? once : pairTimesWord(once, s.i() - 18,
          new DecimalType(aType.precision() + s.i(), aType.scale() + s.i()), sink);
    }
    Pair t1 = pairSum(scaled, negatedWhere(r1lo, r1hi, sb, type, sink), type);
    Pair t0 = pairSum(scaled, negatedWhere(r0lo, r0hi, sb, type, sink), type);
    // w = T1 <= 0 where b' >= 0 and T1 >= 0 where b' < 0: sign(T1) ^ sb == -1, or T1 = 0.
    VarkaVectorIR t1Sign = new BitOp(BitOpKind.SHR, t1.hi(), sink.longSlot(Long.SIZE - 1));
    Cond w = new Or(new Compare(CompareOp.EQ, new BitOp(BitOpKind.XOR, t1Sign, sb),
        sink.longSlot(-1)), new And(new Compare(CompareOp.EQ, t1.lo(), zero),
            new Compare(CompareOp.EQ, t1.hi(), zero)));
    VarkaVectorIR lo = new IfElse(w, t0.lo(), t1.lo());
    VarkaVectorIR hi = new IfElse(w, t0.hi(), t1.hi());
    if (!s.checked()) {
      return Optional.of(new Pair(lo, hi, type));
    }
    return Optional.of(guardedPair(new CondValue(outside38(lo, hi, sink), LaneType.LONG),
        lo, hi, decimalOverflow(evalModeOf(e)), type));
  }

  /**
   * {@code a + b'} of two scales whose exact sum Spark cuts by {@code k = j + 1} digits, rounded
   * by the digit form (`VARKA-363.md` 11.4.7): the cut removes every digit of {@code b'} below
   * {@code a}'s scale and one digit of {@code a} too, so the split form does not apply. Four
   * {@code HALF_UP} divisions of a magnitude plus a constant give the last digit of {@code |a|},
   * the digit of {@code |b'|} at {@code 10^j} and whether {@code 10^j} divides {@code |b'|}; the
   * halves and the exact halves of the sum are counted from them and the answer chosen by the
   * sign of {@code Tt}. The type rule admits these pairs only where the answer fits
   * {@code 10^38 - 1}, so the check is dead and one kernel serves the three modes.
   */
  private static Optional<Pair> digitSum(Expression e, Split s, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      // 11.4.7's sheet asks the two-lane test first here; splitSum, digitSum's only caller,
      // already returns this decline, so splitSum's text is authoritative and this arm keeps
      // the sheet's order (a direct caller would rely on it).
      return sink.decline(TWO_LANE_WIDE_REASON, e);
    }
    Expression left = e.children().apply(0);
    Expression right = e.children().apply(1);
    Optional<Pair> a = pair(s.leftIsA() ? left : right, inputs, literals, sink);
    if (a.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> b = pair(s.leftIsA() ? right : left, inputs, literals, sink);
    if (b.isEmpty()) {
      return Optional.empty();
    }
    // E = a * 10^j + b' (11.4.7): a + b keeps both; a - b negates b; b - a, with a on
    // the right of the Subtract, negates a. Each negation is exact: |v| <= 10^38 - 1.
    boolean sub = e instanceof Subtract;
    Pair av = sub && !s.leftIsA() ? negated(a.get(), sink) : a.get();
    Pair bv = sub && s.leftIsA() ? negated(b.get(), sink) : b.get();
    DecimalType bType = (DecimalType) (s.leftIsA() ? right : left).dataType();
    VarkaVectorIR zero = sink.longSlot(0L);
    var sa = new BitOp(BitOpKind.SHR, av.hi(), sink.longSlot(Long.SIZE - 1));
    var sb = new BitOp(BitOpKind.SHR, bv.hi(), sink.longSlot(Long.SIZE - 1));
    Pair ma = negatedWhere(av.lo(), av.hi(), sa, type, sink);
    Pair mb = negatedWhere(bv.lo(), bv.hi(), sb, type, sink);
    BigInteger five = BigInteger.valueOf(5);
    BigInteger hj = five.multiply(BigInteger.TEN.pow(s.j() - 1));
    BigInteger hj1 = five.multiply(BigInteger.TEN.pow(s.j()));
    BigInteger bBound = BigInteger.TEN.pow(bType.precision()).subtract(BigInteger.ONE);
    // The four HALF_UP divisions over a magnitude plus a constant, each normalised to its rung.
    List<VarkaVectorIR> a5 = words(plusConstant(ma, five, type, sink));
    var a1pLo = new ScaleDown(a5, 1,
        BigInteger.TEN.pow(DecimalType.MAX_PRECISION()).add(BigInteger.valueOf(4)),
        ScaleRound.HALF_UP, 0);
    var a1pHi = new ScaleDown(a5, 1,
        BigInteger.TEN.pow(DecimalType.MAX_PRECISION()).add(BigInteger.valueOf(4)),
        ScaleRound.HALF_UP, 1);
    List<VarkaVectorIR> mbh1 = words(plusConstant(mb, hj.subtract(BigInteger.ONE), type, sink));
    var qc = new ScaleDown(mbh1, s.j(), bBound.add(hj), ScaleRound.HALF_UP, 0);
    List<VarkaVectorIR> mbh = words(plusConstant(mb, hj, type, sink));
    var q1 = new ScaleDown(mbh, s.j(), bBound.add(hj), ScaleRound.HALF_UP, 0);
    List<VarkaVectorIR> mbj1 = words(plusConstant(mb, hj1, type, sink));
    var b1pLo = new ScaleDown(mbj1, s.j() + 1, bBound.add(hj1),
        ScaleRound.HALF_UP, 0);
    var b1pHi = new ScaleDown(mbj1, s.j() + 1, bBound.add(hj1),
        ScaleRound.HALF_UP, 1);
    // a0, the last digit of |a|; d1, the digit of |b'| at 10^j; st, 1 where 10^j does not
    // divide |b'|. Their words wrap where the text says so; each lands in 0..9 or 0..1.
    VarkaVectorIR ten = sink.longSlot(10L);
    var a0 = new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.SUB, Overflow.WRAP, ma.lo(),
            new IntArith(IntOp.MUL, Overflow.WRAP, a1pLo, ten)), ten);
    var d1 = new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.SUB, Overflow.WRAP, q1,
            new IntArith(IntOp.MUL, Overflow.WRAP, b1pLo, ten)), sink.longSlot(9L));
    var st = new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.SUB, Overflow.WRAP, qc, q1), sink.longSlot(1L));
    // y = 2 (signed a0 + signed d1) + signed st, in [-37, 37]: the fraction folded to its sign,
    // so x against a half point t / 2 is y against t.
    var signedA0 = new IntArith(IntOp.SUB, Overflow.WRAP,
        new BitOp(BitOpKind.XOR, a0, sa), sa);
    var signedD1 = new IntArith(IntOp.SUB, Overflow.WRAP,
        new BitOp(BitOpKind.XOR, d1, sb), sb);
    var signedSt = new IntArith(IntOp.SUB, Overflow.WRAP,
        new BitOp(BitOpKind.XOR, st, sb), sb);
    var y = new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.MUL, Overflow.WRAP, sink.longSlot(2L),
            new IntArith(IntOp.ADD, Overflow.WRAP, signedA0, signedD1)), signedSt);
    VarkaVectorIR cGt = digitCounts(y, CompareOp.GT, sink);
    VarkaVectorIR cGe = digitCounts(y, CompareOp.GE, sink);
    // Ip, the two rounded digits' wholes; the correction -4 - 2 (sa + sb) takes the +1s out.
    Pair ip = pairSum(negatedWhere(a1pLo, a1pHi, sa, type, sink),
        negatedWhere(b1pLo, b1pHi, sb, type, sink), type);
    var correction = new IntArith(IntOp.SUB, Overflow.WRAP, sink.longSlot(-4L),
        new IntArith(IntOp.MUL, Overflow.WRAP, sink.longSlot(2L),
            new IntArith(IntOp.ADD, Overflow.WRAP, sa, sb)));
    Pair tt = pairSum(ip, signedOffset(cGt, correction, type, sink), type);
    Pair tg = pairSum(ip, signedOffset(cGe, correction, type, sink), type);
    // A tie rounds away from zero: c_ge where the value is not negative and c_gt where it is.
    var neg = new Compare(CompareOp.LT, tt.hi(), zero);
    return Optional.of(new Pair(new IfElse(neg, tt.lo(), tg.lo()),
        new IfElse(neg, tt.hi(), tg.hi()), type));
  }

  /** {@code c + e}, the count and the correction, as the two words of the signed long. */
  private static Pair signedOffset(VarkaVectorIR c, VarkaVectorIR e, DecimalType type,
      DeclineSink sink) {
    var v = new IntArith(IntOp.ADD, Overflow.WRAP, c, e);
    return new Pair(v, new BitOp(BitOpKind.SHR, v, sink.longSlot(Long.SIZE - 1)), type);
  }

  /**
   * The number of {@code ts} strictly below {@code y} ({@code GT}) or at or below it
   * ({@code GE}), 0 to 4.
   */
  private static VarkaVectorIR digitCounts(VarkaVectorIR y, CompareOp op, DeclineSink sink) {
    VarkaVectorIR sum = new CondValue(new Compare(op, y, sink.longSlot(-30L)), LaneType.LONG);
    for (long t : new long[] {-10L, 10L, 30L}) {
      var one = new CondValue(new Compare(op, y, sink.longSlot(t)), LaneType.LONG);
      sum = new IntArith(IntOp.ADD, Overflow.WRAP, sum, one);
    }
    return sum;
  }

  /** {@code m + c} of 11.4.7: a magnitude's words plus a constant's, the low word's carry up. */
  private static Pair plusConstant(Pair m, BigInteger c, DecimalType type, DeclineSink sink) {
    DecimalWords w = DecimalWords.of(c);
    return pairSum(m, new Pair(sink.longSlot(w.lo()), sink.longSlot(w.hi()), type), type);
  }

  /** The two words of {@code p}, least significant first. */
  private static List<VarkaVectorIR> words(Pair p) {
    return List.of(p.lo(), p.hi());
  }

  /**
   * The pair sum {@code x + y} of {@link #splitSum} and {@link #digitSum}, the low words' carry
   * in the high word.
   */
  private static Pair pairSum(Pair x, Pair y, DecimalType type) {
    VarkaVectorIR lo = new IntArith(IntOp.ADD, Overflow.WRAP, x.lo(), y.lo());
    return new Pair(lo, new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.ADD, Overflow.WRAP, x.hi(), y.hi()), carry(x.lo(), lo)), type);
  }

  /** {@code -v} of a pair, exact where {@code |v| <= 10^38 - 1} (`VARKA-363.md` 11.4.6). */
  private static Pair negated(Pair v, DeclineSink sink) {
    return negatedWhere(v.lo(), v.hi(), sink.longSlot(-1), v.type(), sink);
  }

  /**
   * {@code -p} over its words, of {@code type} (`m8/VARKA-359.md` 2.5): {@code lo' = -lo} and
   * {@code hi' = ~hi + (lo == 0)}, the borrow of {@code -v = ~v + 1} ({@code DecimalWords}).
   * Six lane calls a lane group; the two words stay valid where {@code p}'s are.
   */
  private static Pair negated(Pair p, DecimalType type, DeclineSink sink) {
    return new Pair(DecimalWords.negatedLow(p.lo()), DecimalWords.negatedHigh(p.lo(), p.hi(),
        sink.longSlot(0L), sink.longSlot(-1L)), type);
  }

  /**
   * {@code abs(p)} over its words: each word of {@link #negated} where the high word is
   * negative, and its own word elsewhere, both blends under the one sign test.
   */
  private static Pair abs(Pair p, DecimalType type, DeclineSink sink) {
    Pair minus = negated(p, type, sink);
    Cond negative = DecimalWords.isNegative(p.hi(), sink.longSlot(0L));
    return new Pair(DecimalWords.absWord(negative, minus.lo(), p.lo()),
        DecimalWords.absWord(negative, minus.hi(), p.hi()), type);
  }

  /**
   * {@code IF} and {@code CASE WHEN} wider than 18 digits, as {@link #choice} builds them over
   * longs: the right fold of {@code IfElse(cond, value, rest)}, here once per word under the
   * branch's one condition, so a row's two words come from one branch.
   */
  private static Optional<Pair> pairChoice(Expression whole, List<Expression> predicates,
      List<Expression> values, Expression otherwise, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    var conds = new ArrayList<Cond>();
    var branches = new ArrayList<Pair>();
    for (int b = 0; b < predicates.size(); b++) {
      Optional<Cond> k = condition(predicates.get(b), whole, inputs, literals, sink);
      if (k.isEmpty()) {
        return Optional.empty();
      }
      Optional<Pair> v = pairBranch(whole, values.get(b), type, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      conds.add(k.get());
      branches.add(v.get());
    }
    Optional<Pair> acc = pairBranch(whole, otherwise, type, inputs, literals, sink);
    if (acc.isEmpty()) {
      return Optional.empty();
    }
    Pair folded = acc.get();
    for (int b = conds.size() - 1; b >= 0; b--) {
      folded = chosen(conds.get(b), branches.get(b), folded, type);
    }
    return Optional.of(folded);
  }

  /** {@code CASE WHEN} as the {@link #pairChoice} of its branches, a missing ELSE the null. */
  private static Optional<Pair> pairCaseWhen(CaseWhen c, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    List<Tuple2<Expression, Expression>> branches = CollectionConverters.asJava(c.branches());
    var predicates = new ArrayList<Expression>(branches.size());
    var values = new ArrayList<Expression>(branches.size());
    for (Tuple2<Expression, Expression> branch : branches) {
      predicates.add(branch._1());
      values.add(branch._2());
    }
    Expression otherwise = c.elseValue().isDefined() ? c.elseValue().get()
        : Literal.create(null, type);
    return pairChoice(c, predicates, values, otherwise, type, inputs, literals, sink);
  }

  /**
   * {@code coalesce} wider than 18 digits: the right fold of {@code IfElse(valid(head), head,
   * rest)} once per word, the validity {@link #valid}'s, as {@link #coalesce} folds longs.
   */
  private static Optional<Pair> pairCoalesce(Coalesce c, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    List<Expression> children = CollectionConverters.asJava(c.children());
    if (children.isEmpty()) {
      return sink.decline("a coalesce with no operand", c);
    }
    var values = new ArrayList<Pair>();
    var tests = new ArrayList<Cond>();
    for (int i = 0; i < children.size(); i++) {
      Optional<Pair> v = pairBranch(c, children.get(i), type, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      values.add(v.get());
      if (i < children.size() - 1) {
        Optional<Cond> t = valid(children.get(i), inputs, literals, sink);
        if (t.isEmpty()) {
          return Optional.empty();
        }
        tests.add(t.get());
      }
    }
    Pair folded = values.get(values.size() - 1);
    for (int i = tests.size() - 1; i >= 0; i--) {
      folded = chosen(tests.get(i), values.get(i), folded, type);
    }
    return Optional.of(folded);
  }

  /**
   * {@code greatest} ({@code keep} {@code GE}) and {@code least} ({@code LE}) wider than 18
   * digits, folded from the left as Spark skips nulls: the running pick {@code a} is kept over
   * the next operand {@code b} under {@code b IS NULL OR (a IS NOT NULL AND a keep b)}, once per
   * word, and the pick is valid where either is (`m8/VARKA-359.md` 2.5). Where {@code b} is valid
   * and {@code a} is not, the condition is false, so {@code b} is taken; where both are null the
   * pick is {@code a}'s null.
   */
  private static Optional<Pair> pairPick(Expression whole, List<Expression> children,
      CompareOp keep, DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    Pair acc = null;
    Cond accValid = null;
    for (Expression child : children) {
      Optional<Pair> v = pairBranch(whole, child, type, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      Optional<Cond> ok = valid(child, inputs, literals, sink);
      if (ok.isEmpty()) {
        return Optional.empty();
      }
      if (acc == null) {
        acc = v.get();
        accValid = ok.get();
        continue;
      }
      Pair b = v.get();
      // acc and accValid are set together on the first operand, so accValid is set here.
      Cond seen = Objects.requireNonNull(accValid);
      Cond keepAcc = new VarkaCondNodes.Or(new VarkaCondNodes.Not(ok.get()),
          new VarkaCondNodes.And(seen, DecimalWords.compare(keep, acc.lo(), acc.hi(), b.lo(),
              b.hi())));
      acc = chosen(keepAcc, acc, b, type);
      accValid = new VarkaCondNodes.Or(seen, ok.get());
    }
    if (acc == null) {
      return sink.decline("a pick with no operand", whole);
    }
    return Optional.of(acc);
  }

  /** {@code IfElse(cond, then, otherwise)} on each word, of {@code type}. */
  private static Pair chosen(Cond cond, Pair then, Pair otherwise, DecimalType type) {
    return new Pair(new IfElse(cond, then.lo(), otherwise.lo()),
        new IfElse(cond, then.hi(), otherwise.hi()), type);
  }

  /**
   * One operand of a wide choice or pick as a {@link Pair} of the node's scale, or empty with the
   * reason noted; as {@link #branch} holds a long branch, the scale check guards against an arm
   * returning another type, every operand having the node's type after coercion.
   */
  private static Optional<Pair> pairBranch(Expression whole, Expression e, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Pair> v = pair(e, inputs, literals, sink);
    if (v.isEmpty()) {
      return Optional.empty();
    }
    if (v.get().type().scale() != type.scale()
        || v.get().type().precision() > type.precision()) {
      return sink.decline("a choice of decimals of two scales with no cast to one", whole);
    }
    return Optional.of(new Pair(v.get().lo(), v.get().hi(), type));
  }

  /**
   * A wide decimal {@code IN}'s value or a wide output as its {@link Pair}, or empty with the
   * reason noted, as a comparison's side is read ({@link #compared}): a rescale into the wide
   * type, the cast coercion puts over a value of a smaller scale, is {@link #pair}'s.
   */
  static Optional<Pair> wideOperand(Expression value, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    return pair(value, inputs, literals, sink);
  }

  /**
   * {@code x = c} over the words of {@code x} and of the constant {@code unscaled}, two slots of
   * the long table: one leaf of a wide {@code IN}'s chain, three lane calls.
   */
  static Cond equalsConstant(Pair x, BigInteger unscaled, DeclineSink sink) {
    DecimalWords w = DecimalWords.of(unscaled);
    return DecimalWords.compare(CompareOp.EQ, x.lo(), x.hi(), sink.longSlot(w.lo()),
        sink.longSlot(w.hi()));
  }

  /**
   * The unscaled value of {@code d} at {@code type}'s scale, for a type wider than 18 digits, or
   * empty where no value of the type equals it, as {@link #unscaledAt} reads a long: its digits
   * do not end within the scale, or it is past the precision.
   */
  static Optional<BigInteger> wideUnscaledAt(Decimal d, DecimalType type) {
    BigInteger unscaled;
    try {
      unscaled = d.toJavaBigDecimal().setScale(type.scale()).unscaledValue();
    } catch (ArithmeticException notExact) {
      return Optional.empty();
    }
    return unscaled.abs().compareTo(BigInteger.TEN.pow(type.precision())) < 0
        ? Optional.of(unscaled) : Optional.empty();
  }

  /**
   * {@code CAST(l AS DECIMAL(p, 0))} of a {@code BIGINT} {@code l}, {@code p} of 19 or more: the
   * cast coercion puts over a {@code BIGINT} operand of a decimal operator, {@code DECIMAL(20, 0)}
   * (`VARKA-360.md` 0.6), or a comparison's wider common type over it. Every long has at most 19
   * digits, so the cast keeps the value in every mode and Spark emits no check for it; its pair
   * is the long and its sign extension. At a scale {@code s} from 1 to 19 where the type keeps 19
   * integral digits the value is {@code l * 10^s}, which again cannot fail: the long's
   * {@link #wideRescale}, or {@link #longTimesTwoWords} at {@code s = 19}. With fewer than 19
   * integral digits the cast can overflow (LEGACY's null, ANSI's
   * {@code NUMERIC_VALUE_OUT_OF_RANGE}), which takes row 350's guard, and declines.
   */
  private static Optional<Pair> bigintPair(Cast c, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (declinesAtTwoLanes(c, sink)) {
      return Optional.empty();
    }
    // Every long has at most 19 digits (Long.MIN_VALUE's), so 19 integral digits hold them all.
    if (type.precision() - type.scale() < 19) {
      return sink.decline("a BIGINT cast into a decimal with fewer than 19 integral digits can "
          + "overflow, which takes row 350's guard", c);
    }
    Optional<VarkaVectorIR> l = VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
    if (l.isEmpty()) {
      return Optional.empty();
    }
    if (l.get().laneType() != LaneType.LONG) {
      return sink.decline("a BIGINT under its cast to a decimal that is not on the long lane", c);
    }
    return Optional.of(longPair(l.get(), type, sink));
  }

  /**
   * {@code CAST(x AS DECIMAL(p, s))} of a {@code TINYINT}, {@code SMALLINT} or {@code INT} column
   * {@code x} into a type wider than 18 digits whose {@code p - s} integral digits are at least
   * the source's 3, 5 or 10 ({@link VarkaDecimalCastCompiler#integralIntoWide}): the cast
   * coercion puts over an integral branch of a choice or a {@code coalesce} whose common type is
   * that wide. Every value of the source fits, so the cast keeps it in every eval mode (ANSI,
   * LEGACY and TRY give one answer) and Spark emits no check for it. The column is widened to a
   * long, and its pair is that long rescaled to the cast's scale, as {@link #bigintPair} gives
   * a {@code BIGINT}'s. With fewer integral digits the cast can overflow, which takes row 350's
   * guard, and the cast declines as every other wide form that no arm builds. An
   * interval is its whole units ({@link VarkaDecimalCastCompiler#unitsOperand}), of 9 to 12
   * digits by its end field.
   */
  private static Optional<Pair> integralPair(Cast c, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (declinesAtTwoLanes(c, sink)) {
      return Optional.empty();
    }
    return VarkaDecimalCastCompiler.unitsOperand(c, inputs, literals, sink)
        .map(l -> longPair(l, type, sink));
  }

  /**
   * {@code CAST(ts AS DECIMAL(p, s))} of a {@code TIMESTAMP} into a type wider than 18 digits: the
   * microseconds are the unscaled value at scale 6. Below that scale they are rounded {@code
   * HALF_UP} as a decimal within 18 digits is, and sign-extended, since the quotient has 18 digits
   * at most. From scale 6 up the pair is the long times {@code 10^(s - 6)}, behind the bound
   * {@code |t| <= 10^(p - s + 6) - 1} where the type has not the 13 integral digits of every
   * timestamp: a bound past 18 digits is no long's, and such a type holds them all. A day-time
   * interval ending in {@code SECOND} comes here from scale 6 up and with no bound to put
   * ({@link VarkaDecimalCastCompiler#instantIntoWide}).
   */
  private static Optional<Pair> instantPair(Cast c, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (declinesAtTwoLanes(c, sink)) {
      return Optional.empty();
    }
    int k = type.scale() - VarkaDecimalCastCompiler.INSTANT.scale();
    return VarkaDecimalCastCompiler.integralOperand(c, LaneType.LONG, inputs, literals, sink)
        .map(t -> {
          if (k < 0) {
            return signExtended(VarkaDecimalCastCompiler.roundedHalfUp(
                t, VarkaDecimalCastCompiler.INSTANT.precision(), -k, sink), type, sink);
          }
          VarkaVectorIR in = t;
          if (!VarkaDecimalCastCompiler.holdsEveryInstant(type)) {
            long most = Decimal.POW_10()[type.precision() - k] - 1L;
            in = new GuardedRange(t, -most, most, decimalOverflow(c.evalMode()));
          }
          return k == 0 ? signExtended(in, type, sink) : rescaleLong(in, k, type, sink);
        });
  }

  /**
   * {@code unix_nanos(ts)}, a {@code DECIMAL(21, 0)}: the microseconds of the value times a
   * thousand, plus the nanoseconds within the microsecond, over 128 bits. The low words' sum
   * carries one or none, whatever the sign.
   *
   * <p>The type holds the counts of fewer than {@code 10^18} microseconds on each side of the
   * epoch, some 31,688 years, and Spark raises in every mode past it. The bound is on the
   * microseconds, so it also declines {@code -10^18}, where Spark raises on the first nanosecond
   * alone and answers the other 999.
   */
  private static Optional<Pair> unixNanosPair(UnixNanos u, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (declinesAtTwoLanes(u, sink)) {
      return Optional.empty();
    }
    return VarkaNanosCompiler.parts(u.child(), inputs, literals, sink).map(t -> {
      int k = 3;
      long most = Decimal.POW_10()[type.precision() - k] - 1L;
      Pair thousands = wideRescale(
          new GuardedRange(t.micros(), -most, most, Overflow.FAIL), k, type, sink);
      VarkaVectorIR lo = new IntArith(IntOp.ADD, Overflow.WRAP, thousands.lo(), t.nanos());
      return new Pair(lo, new IntArith(
          IntOp.ADD, Overflow.WRAP, thousands.hi(), carry(thousands.lo(), lo)), type);
    });
  }

  /**
   * The low word of {@code trunc(e / 10^k)}, for a decimal {@code e} wider than 18 digits and
   * {@code k >= 1}, or of {@code e * 10^-k} for another {@code k}, which is that of the low word
   * alone: what {@code BigDecimal.longValue} keeps of either.
   */
  static Optional<VarkaVectorIR> lowWord(Expression e, int k, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    int digits = ((DecimalType) e.dataType()).precision();
    return pair(e, inputs, literals, sink).map(x -> {
      if (k <= 0) {
        return k == 0 ? x.lo() : new IntArith(
            IntOp.MUL, Overflow.WRAP, x.lo(), sink.longSlot(Decimal.POW_10()[-k]));
      }
      VarkaVectorIR sign = new BitOp(BitOpKind.SHR, x.hi(), sink.longSlot(Long.SIZE - 1));
      BigInteger bound = BigInteger.TEN.pow(digits).subtract(BigInteger.ONE);
      VarkaVectorIR quotient = new ScaleDown(
          words(negatedWhere(x.lo(), x.hi(), sign, x.type(), sink)), k, bound, ScaleRound.DOWN, 0);
      return new IntArith(IntOp.SUB, Overflow.WRAP,
          new BitOp(BitOpKind.XOR, quotient, sign), sign);
    });
  }

  /**
   * The long {@code l} under a cast that keeps every digit, as the pair of {@code l * 10^s}:
   * the long and its sign extension at scale 0, the {@link #wideRescale} product to 18 digits
   * of scale, and {@link #longTimesTwoWords} past it. The caller has checked that the product
   * fits {@code type}.
   */
  private static Pair longPair(VarkaVectorIR l, DecimalType type, DeclineSink sink) {
    int k = type.scale();
    return k == 0 ? signExtended(l, type, sink) : rescaleLong(l, k, type, sink);
  }

  /** The long {@code x} as the {@link Pair} of its value: itself and its sign {@code x >> 63}. */
  private static Pair signExtended(VarkaVectorIR x, DecimalType type, DeclineSink sink) {
    return new Pair(x, new BitOp(BitOpKind.SHR, x, sink.longSlot(Long.SIZE - 1)), type);
  }

  /**
   * What a decimal result past its type's precision gives: NULL under LEGACY and TRY, a
   * failed batch under ANSI, on which the row engine raises. Not overflowOf alone: that is
   * the integral rule, whose LEGACY wraps, and a GuardedRange refuses WRAP.
   */
  static Overflow decimalOverflow(Object evalMode) {
    return VarkaNodeCompiler.overflowOf(evalMode) == Overflow.FAIL
        ? Overflow.FAIL : Overflow.NULL;
  }

  /** The eval mode of a decimal Add, Subtract or Multiply, a TRY form already unwrapped. */
  static Object evalModeOf(Expression e) {
    return switch (e) {
      case Add a -> a.evalMode();
      case Subtract s -> s.evalMode();
      case Multiply m -> m.evalMode();
      default -> throw VarkaErrors.illegalArgument(
          "no eval mode on " + e.getClass().getSimpleName());
    };
  }

  /** Whether the pair (lo, hi) is outside [-(10^38 - 1), 10^38 - 1], read signed. */
  static Cond outside38(VarkaVectorIR lo, VarkaVectorIR hi, DeclineSink sink) {
    DecimalWords top = DecimalWords.bound(DecimalType.MAX_PRECISION());
    DecimalWords bottom = top.negate();
    return new Or(
        DecimalWords.compare(CompareOp.GT, lo, hi, sink.longSlot(top.lo()),
            sink.longSlot(top.hi())),
        DecimalWords.compare(CompareOp.LT, lo, hi, sink.longSlot(bottom.lo()),
            sink.longSlot(bottom.hi())));
  }

  /**
   * The pair (lo, hi) behind a guard on over, a long that is 0 exactly where the value fits:
   * under NULL a lane where over is not 0 is null in both words, under FAIL the batch
   * declines. The guard is 0 on every lane it leaves, so the adds change no word. A choice
   * builds every branch's pair before it blends them, so under FAIL a guard in a branch the
   * condition never takes still declines the batch; the row engine then answers, so only the
   * fused kernel is lost.
   */
  static Pair guardedPair(VarkaVectorIR over, VarkaVectorIR lo, VarkaVectorIR hi,
      Overflow mode, DecimalType type) {
    var g = new GuardedRange(over, 0, 0, mode);
    return new Pair(new IntArith(IntOp.ADD, Overflow.WRAP, lo, g),
        new IntArith(IntOp.ADD, Overflow.WRAP, hi, g), type);
  }

  /**
   * Why a split sum, whose rescale into a pair can outgrow a word, declines at two long lanes on
   * x86 (`VARKA-360.md` 11.3 decision 4). Two arms use it after row 597's readers took the wide
   * rescales and checked products, {@code splitSum} and {@code digitSum}; part 363c3 owns what
   * remains of the split sum's use.
   */
  static final String TWO_LANE_WIDE_REASON = "a decimal rescale, checked sum or product "
      + "past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a "
      + "pair is loaded and stored by two-vector rearranges, which C2 does not lower "
      + "there (VARKA-597, VARKA-698)";

  /**
   * {@code x * y} of two 64-bit values typed past 18 digits with the scale {@code s1 + s2} kept,
   * the widening multiply (`VARKA-361.md` 2.2), as the {@link Pair} of the exact product: the two
   * words of one {@code WideMul}, which {@code VarkaDecimalLowering} lowers to one limb network.
   * Each operand is a decimal within 18 digits, below {@code 10^18}, or a {@code BIGINT} under
   * coercion's cast, a long, so {@code |x * y| <= 2^126 < 10^38}: the product is exact in 128
   * bits and within the node's type, uncapped {@code (p1 + p2 + 1, s1 + s2)} or, for a
   * {@code BIGINT} beside {@code DECIMAL(18, s)} with {@code s <= 6} or two {@code BIGINT}s,
   * capped to {@code (38, s1 + s2)} with the scale kept. So Spark's check passes in every mode
   * and one kernel answers LEGACY, ANSI and TRY. A non-negative constant below {@code 2^32},
   * {@code 10^k} for {@code k <= 9} among them, goes on the right as one limb, which drops two
   * of the four limb products.
   */
  private static Optional<Pair> wideningProduct(Multiply m, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    DecimalType t1 = (DecimalType) m.left().dataType();
    DecimalType t2 = (DecimalType) m.right().dataType();
    ResultType rule = ResultType.ofProduct(t1, t2);
    // The rule's type, capped at 38 with the scale kept, which pairWidening has checked.
    var capped = new ResultType(Math.min(rule.precision(), DecimalType.MAX_PRECISION()),
        rule.scale());
    Optional<String> mistyped = mistyped(m, "product", capped, type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), m);
    }
    Optional<VarkaVectorIR> x = longOperand(m.left(), inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> y = longOperand(m.right(), inputs, literals, sink);
    if (y.isEmpty()) {
      return Optional.empty();
    }
    // A constant in [0, 2^32) goes on the right as one limb.
    boolean xOneLimb = oneLimb(x.get(), sink);
    VarkaVectorIR a = xOneLimb ? y.get() : x.get();
    VarkaVectorIR b = xOneLimb ? x.get() : y.get();
    boolean rightOneLimb = xOneLimb || oneLimb(b, sink);
    return Optional.of(new Pair(new WideMul(a, b, Word.LOW, rightOneLimb),
        new WideMul(a, b, Word.HIGH, rightOneLimb), type));
  }

  /**
   * The 64-bit value of a widening product's operand: a decimal within 18 digits, its unscaled
   * long ({@link #value}), or a {@code BIGINT} under coercion's cast to scale 0, the long itself.
   */
  private static Optional<VarkaVectorIR> longOperand(Expression e, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (!(e instanceof Cast c && DataTypes.LongType.equals(c.child().dataType()) && isWide(e))) {
      return value(e, inputs, literals, sink).map(Scaled::unscaled);
    }
    // The BIGINT under its cast is compiled here, not by bigintPair, so the readers' two-lane
    // test is made here (VARKA-597).
    if (declinesAtTwoLanes(c, sink)) {
      return Optional.empty();
    }
    Optional<VarkaVectorIR> l = VarkaNodeCompiler.compileNode(c.child(), inputs, literals, sink);
    if (l.isPresent() && l.get().laneType() != LaneType.LONG) {
      return sink.decline("a BIGINT under its cast to a decimal that is not on the long lane", c);
    }
    return l;
  }

  /**
   * Whether {@code v} is a constant in {@code [0, 2^32)}, whose high limb is zero: a slot of the
   * long table, read without interning, so asking adds no slot to the kernel's table.
   */
  private static boolean oneLimb(VarkaVectorIR v, DeclineSink sink) {
    if (!(v instanceof LiteralSlot slot) || slot.lane() != LaneType.LONG) {
      return false;
    }
    OptionalLong c = sink.longLiteralAt(slot.index());
    return c.isPresent() && c.getAsLong() >= 0 && c.getAsLong() < 1L << 32;
  }

  /**
   * {@code x * y} over decimals typed past 18 digits whose product always fits 128 bits, the
   * shortcut of {@link ProductForm} (`VARKA-362.md` 11.4.2, form N), as a {@link Pair}. The
   * operands' digits {@code p1 + p2 <= 38} keep {@code |x * y| <= (10^p1 - 1)(10^p2 - 1)
   * < 10^38 - 1 < 2^127}, within the node's type, uncapped {@code (p1 + p2 + 1, s1 + s2)} or,
   * at {@code p1 + p2 = 38}, capped to {@code (38, s1 + s2)} with the scale kept. So Spark's
   * check passes in every mode and one kernel answers LEGACY, ANSI and TRY, and the low 128 bits
   * of the words' product are the product itself.
   *
   * <p>With each operand written {@code v = H * 2^64 + l}, {@code l} its low word read signed and
   * {@code H = hi + (lo >>> 63)} (the unsigned reading of a negative low word is {@code 2^64}
   * more), {@code x * y = lx * ly + 2^64 (Hx * ly + Hy * lx) + 2^128 Hx Hy}. Modulo
   * {@code 2^128}: the low word is {@code WideMul}'s low word of {@code lx * ly}, and the high
   * word its high word plus the low words of {@code Hx * ly} and {@code Hy * lx}, every operation
   * wrapping: the two words of a {@code PairMul}, which {@code VarkaDecimalLowering} lowers so.
   * An operand that is a long's sign extension has {@code H = 0}, so it goes on the right, where
   * {@code rightLong} drops its term: a 128 by 64 product is one {@code WideMul} and one long
   * multiply.
   */
  private static Optional<Pair> pairProduct(Multiply m, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    DecimalType t1 = (DecimalType) m.left().dataType();
    DecimalType t2 = (DecimalType) m.right().dataType();
    ResultType rule = ResultType.ofProduct(t1, t2);
    // The rule's type, capped at 38 with the scale kept, which pairShortcut has checked.
    var capped = new ResultType(Math.min(rule.precision(), DecimalType.MAX_PRECISION()),
        rule.scale());
    Optional<String> mistyped = mistyped(m, "product", capped, type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), m);
    }
    return productWords(m, type, inputs, literals, sink);
  }

  /**
   * The two words of {@code m}'s product modulo {@code 2^128} as a {@link Pair} of {@code type},
   * {@link #pairProduct}'s network: exact wherever the caller's bound keeps the product within
   * 127 bits.
   */
  private static Optional<Pair> productWords(Multiply m, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Optional<Pair> x = pair(m.left(), inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> y = pair(m.right(), inputs, literals, sink);
    if (y.isEmpty()) {
      return Optional.empty();
    }
    // A 64-bit operand goes on the right, where PairMul drops its high part's term.
    boolean xLong = signExtension(x.get(), sink);
    Pair a = xLong ? y.get() : x.get();
    Pair b = xLong ? x.get() : y.get();
    boolean rightLong = xLong || signExtension(b, sink);
    return Optional.of(new Pair(new PairMul(a.lo(), a.hi(), b.lo(), b.hi(), 2, 0, rightLong),
        new PairMul(a.lo(), a.hi(), b.lo(), b.hi(), 2, 1, rightLong), type));
  }

  /**
   * {@code x * y} with its scale cut by one digit, a {@link #cutPair}: the exact product's two
   * words ({@link #productWords}, below {@code 10^38 < 2^127}), rounded by {@link #rounded}
   * (`VARKA-363.md` 11.4.4). The cut's check is dead, so no word is tested.
   */
  private static Optional<Pair> cutProduct(Multiply m, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Cut cut = Cut.ofProduct((DecimalType) m.left().dataType(), (DecimalType) m.right().dataType(),
        type).orElseThrow();
    return productWords(m, type, inputs, literals, sink).map(p -> rounded(p.lo(), p.hi(),
        new BitOp(BitOpKind.SHR, p.hi(), sink.longSlot(Long.SIZE - 1)), cut, type, sink));
  }

  /**
   * {@code x * y} with its scale cut where the operands' digits pass 38, so the exact product may
   * need 256 bits and the cut's check may be live (`VARKA-363.md` 11.4.5), as the {@link Pair} of
   * {@code type}. The operands' magnitudes are taken first, {@code ax = |x|} and {@code ay = |y|},
   * and multiplied by form C's unsigned {@link PairMul}; the rounded quotient is divided once by
   * {@code ScaleDown} and negated where the operands' signs differ. The magnitude product is
   * below {@code (10^38 - 1)^2 < 2^254}, so it wraps nothing, and one rounding of it is Spark's
   * answer (the lemma of 2.4).
   *
   * <p>Where the check is live ({@link Cut#checked}) the quotient's magnitude is tested at its
   * full width before the sign returns and before a word is dropped: word 0 and word 1 against
   * the type's bound unsigned, and words 2 and 3 against zero. Reading the low pair alone would
   * pass a wrapped quotient, arrow-rs's defect ({@code READING_ARROW_RS.md} 3). The guard is
   * {@link #decimalOverflow}'s, null under LEGACY and TRY and a declined batch under ANSI; a dead
   * check emits nothing and is one kernel in three modes.
   */
  private static Optional<Pair> wideCutProduct(Multiply m, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    DecimalType t1 = (DecimalType) m.left().dataType();
    DecimalType t2 = (DecimalType) m.right().dataType();
    Optional<String> mistyped = mistyped(m, "product",
        cutType(t1, t2, type, m.evalContext().allowDecimalPrecisionLoss()), type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), m);
    }
    Cut cut = Cut.ofProduct(t1, t2, type).orElseThrow();
    Optional<Pair> x = pair(m.left(), inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> y = pair(m.right(), inputs, literals, sink);
    if (y.isEmpty()) {
      return Optional.empty();
    }
    // A 64-bit operand goes on the right, where the unsigned PairMul drops its high part's term.
    boolean xLong = signExtension(x.get(), sink);
    Pair a = xLong ? y.get() : x.get();
    Pair b = xLong ? x.get() : y.get();
    DecimalType aType = xLong ? t2 : t1;
    DecimalType bType = xLong ? t1 : t2;
    boolean rightLong = xLong || signExtension(b, sink);
    // The magnitudes, each sign word all ones or 0, and the product's sign their exclusive or.
    VarkaVectorIR sa = new BitOp(BitOpKind.SHR, a.hi(), sink.longSlot(Long.SIZE - 1));
    VarkaVectorIR sb = new BitOp(BitOpKind.SHR, b.hi(), sink.longSlot(Long.SIZE - 1));
    Pair ax = negatedWhere(a.lo(), a.hi(), sa, aType, sink);
    Pair ay = negatedWhere(b.lo(), b.hi(), sb, bType, sink);
    List<VarkaVectorIR> p = List.of(
        new PairMul(ax.lo(), ax.hi(), ay.lo(), ay.hi(), 4, 0, rightLong, PairMul.Sign.UNSIGNED),
        new PairMul(ax.lo(), ax.hi(), ay.lo(), ay.hi(), 4, 1, rightLong, PairMul.Sign.UNSIGNED),
        new PairMul(ax.lo(), ax.hi(), ay.lo(), ay.hi(), 4, 2, rightLong, PairMul.Sign.UNSIGNED),
        new PairMul(ax.lo(), ax.hi(), ay.lo(), ay.hi(), 4, 3, rightLong, PairMul.Sign.UNSIGNED));
    VarkaVectorIR q0 = new ScaleDown(p, cut.k(), cut.bound(), ScaleRound.HALF_UP, 0);
    VarkaVectorIR q1 = new ScaleDown(p, cut.k(), cut.bound(), ScaleRound.HALF_UP, 1);
    Pair r = negatedWhere(q0, q1,
        new BitOp(BitOpKind.XOR, sa, sb), type, sink);
    if (!cut.checked()) {
      return Optional.of(r);
    }
    VarkaVectorIR q2 = new ScaleDown(p, cut.k(), cut.bound(), ScaleRound.HALF_UP, 2);
    VarkaVectorIR q3 = new ScaleDown(p, cut.k(), cut.bound(), ScaleRound.HALF_UP, 3);
    VarkaVectorIR over = wideCutOver(q0, q1, q2, q3, type, sink);
    return Optional.of(guardedPair(over, r.lo(), r.hi(), decimalOverflow(m.evalMode()), type));
  }

  /**
   * The type Spark gives {@code t1 * t2} where the operands' digits pass 38 and the scale is cut:
   * 38 digits, at the scale {@code max(38 - (p - S), min(S, 6))} of the precision-loss rule for
   * the exact {@code (p, S)}, or {@code min(S, 38)} where the setting is off. The compiler reads
   * the types and never the setting, so either scale is right: the one {@code type}'s scale
   * matches is returned, and the node's own setting names the rule when neither does, for the
   * message alone.
   */
  private static ResultType cutType(DecimalType t1, DecimalType t2, DecimalType type,
      boolean allowPrecisionLoss) {
    ResultType exact = ResultType.ofProduct(t1, t2);
    int max = DecimalType.MAX_PRECISION();
    int lossy = Math.max(max - (exact.precision() - exact.scale()), Math.min(exact.scale(), 6));
    int strict = Math.min(exact.scale(), max);
    int scale = type.scale() == lossy || type.scale() == strict ? type.scale()
        : allowPrecisionLoss ? lossy : strict;
    return new ResultType(max, scale);
  }

  /**
   * The guard of {@link #wideCutProduct}'s check: a long that is 0 exactly where the quotient's
   * four words, read unsigned, are at most {@code type}'s bound {@code 10^p - 1} ({@code 10^38 - 1}
   * for the 38 digits Spark gives every cut product, the only type {@link #wideCutProduct} passes
   * once it has declined a mistyped one), as {@code q3 | (q2 | outside)}.
   * {@code outside} compares word 1 against the bound's high word and, where it is equal, word 0
   * against the bound's low word; words 2 and 3 are nonzero past {@code 2^128}. Reading the low
   * pair alone would pass a wrapped quotient (`VARKA-363.md` 11.4.5, arrow-rs's defect).
   */
  static VarkaVectorIR wideCutOver(VarkaVectorIR q0, VarkaVectorIR q1, VarkaVectorIR q2,
      VarkaVectorIR q3, DecimalType type, DeclineSink sink) {
    DecimalWords top = DecimalWords.bound(type.precision());
    VarkaVectorIR high = sink.longSlot(top.hi());
    VarkaVectorIR low = sink.longSlot(top.lo());
    Cond outside = new Or(new Compare(CompareOp.UGT, q1, high),
        new And(new Compare(CompareOp.EQ, q1, high), new Compare(CompareOp.UGT, q0, low)));
    return new BitOp(BitOpKind.OR, q3,
        new BitOp(BitOpKind.OR, q2, new CondValue(outside, LaneType.LONG)));
  }

  /**
   * {@code x + y} ({@code add}) or {@code x - y} of one scale with the result's scale cut by one
   * digit, a {@link #cutPair}. The exact value has 129 bits, {@code |x +- y| <= 2 * 10^38 - 2}:
   * the wrapping words are its low 128, and its sign is the 129th bit, read from the operands'
   * high words. Two operands of one sign keep it, and for two of opposite signs the sum cannot
   * wrap, so the wrapped high word's sign is the sum's: {@code (xh & yh) | ((xh ^ yh) & sh)} for a
   * sum, and {@code (xh & ~yh) | (~(xh ^ yh) & sh)} for a difference. The magnitude is then the
   * wrapped words negated where that sign is set, exact since it is below {@code 2^128}. The
   * cut's check is dead, so no word is tested (`VARKA-363.md` 11.4.4).
   */
  private static Optional<Pair> cutSum(IntOp op, Expression left, Expression right,
      DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    Cut cut = Cut.ofSum((DecimalType) left.dataType(), (DecimalType) right.dataType(), type)
        .orElseThrow();
    Optional<Pair> a = pair(left, inputs, literals, sink);
    if (a.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> b = pair(right, inputs, literals, sink);
    return b.map(y -> cutSumWords(op, a.get(), y, cut, type, sink));
  }

  /** {@link #cutSum}'s words over the pairs {@code a} and {@code b}. */
  static Pair cutSumWords(IntOp op, Pair a, Pair b, Cut cut, DecimalType type, DeclineSink sink) {
    var lo = new IntArith(op, Overflow.WRAP, a.lo(), b.lo());
    VarkaVectorIR out = op == IntOp.ADD ? carry(a.lo(), lo) : borrow(a.lo(), b.lo());
    var hi = new IntArith(op, Overflow.WRAP, new IntArith(op, Overflow.WRAP, a.hi(), b.hi()), out);
    VarkaVectorIR both = new BitOp(BitOpKind.XOR, a.hi(), b.hi());
    VarkaVectorIR negative = op == IntOp.ADD
        ? new BitOp(BitOpKind.OR, new BitOp(BitOpKind.AND, a.hi(), b.hi()),
            new BitOp(BitOpKind.AND, both, hi))
        : new BitOp(BitOpKind.OR, new BitOp(BitOpKind.AND, a.hi(), not(b.hi(), sink)),
            new BitOp(BitOpKind.AND, not(both, sink), hi));
    return rounded(lo, hi, new BitOp(BitOpKind.SHR, negative, sink.longSlot(Long.SIZE - 1)), cut,
        type, sink);
  }

  /**
   * {@code HALF_UP} of {@code v / 10^k} as a {@link Pair} of {@code type}: {@code v}'s magnitude,
   * its words {@code lo} and {@code hi} negated where the sign word {@code sign} (all ones or 0)
   * is set; the two words of its {@link ScaleDown}; and the quotient negated back.
   */
  static Pair rounded(VarkaVectorIR lo, VarkaVectorIR hi, VarkaVectorIR sign, Cut cut,
      DecimalType type, DeclineSink sink) {
    Pair magnitude = negatedWhere(lo, hi, sign, type, sink);
    List<VarkaVectorIR> words = List.of(magnitude.lo(), magnitude.hi());
    return negatedWhere(new ScaleDown(words, cut.k(), cut.bound(), ScaleRound.HALF_UP, 0),
        new ScaleDown(words, cut.k(), cut.bound(), ScaleRound.HALF_UP, 1), sign, type, sink);
  }

  /**
   * The words {@code lo}, {@code hi} negated modulo {@code 2^128} where {@code sign} is all ones
   * and kept where it is 0: {@code (v ^ sign) + (sign >>> 63)}, the carry out of the low word an
   * unsigned compare ({@link #carry}).
   */
  private static Pair negatedWhere(VarkaVectorIR lo, VarkaVectorIR hi, VarkaVectorIR sign,
      DecimalType type, DeclineSink sink) {
    VarkaVectorIR one = new BitOp(BitOpKind.USHR, sign, sink.longSlot(Long.SIZE - 1));
    VarkaVectorIR flipped = new BitOp(BitOpKind.XOR, lo, sign);
    var low = new IntArith(IntOp.ADD, Overflow.WRAP, flipped, one);
    return new Pair(low, new IntArith(IntOp.ADD, Overflow.WRAP,
        new BitOp(BitOpKind.XOR, hi, sign), carry(flipped, low)), type);
  }

  /** {@code ~v}, as {@code v ^ -1}. */
  private static VarkaVectorIR not(VarkaVectorIR v, DeclineSink sink) {
    return new BitOp(BitOpKind.XOR, v, sink.longSlot(-1));
  }

  /**
   * {@code x * y} over decimals typed past 18 digits whose scale Spark keeps and whose operands'
   * digits sum past 38, {@link ProductForm}'s column sum (`VARKA-362.md` 11.4.3, form C), as the
   * {@link Pair} of the product checked against {@code 10^38 - 1} (11.4.4). The exact product
   * may need 256 bits, so its four words come out of form C's column sum and only then is a
   * value read: a product outside the type is null under LEGACY and TRY and declines the batch
   * under ANSI, the mode {@link #decimalOverflow} gives.
   *
   * <p>The check reads all four words before any is dropped: {@code upper}, {@code w2} and
   * {@code w3} against the sign word {@code w1 >> 63}, is 0 exactly where the product fits 128
   * bits, and {@code outside}, the low pair against {@code +-(10^38 - 1)}, catches a value that
   * fits 128 bits but not the type. Reading the low pair alone would pass a wrapped product
   * whose high words carry the overflow (arrow-rs's defect, {@code READING_ARROW_RS.md} 3).
   */
  private static Optional<Pair> checkedProduct(Multiply m, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    DecimalType t1 = (DecimalType) m.left().dataType();
    DecimalType t2 = (DecimalType) m.right().dataType();
    ResultType rule = ResultType.ofProduct(t1, t2);
    // The rule's type, capped at 38 with the scale kept, which pairChecked has checked.
    var capped = new ResultType(Math.min(rule.precision(), DecimalType.MAX_PRECISION()),
        rule.scale());
    Optional<String> mistyped = mistyped(m, "product", capped, type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), m);
    }
    Optional<Pair> x = pair(m.left(), inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> y = pair(m.right(), inputs, literals, sink);
    if (y.isEmpty()) {
      return Optional.empty();
    }
    // A 64-bit operand goes on the right, as the shortcut's does, where form C drops its high
    // part's terms.
    boolean xLong = signExtension(x.get(), sink);
    Pair a = xLong ? y.get() : x.get();
    Pair b = xLong ? x.get() : y.get();
    boolean rightLong = xLong || signExtension(b, sink);
    VarkaVectorIR w0 = new PairMul(a.lo(), a.hi(), b.lo(), b.hi(), 4, 0, rightLong);
    VarkaVectorIR w1 = new PairMul(a.lo(), a.hi(), b.lo(), b.hi(), 4, 1, rightLong);
    VarkaVectorIR w2 = new PairMul(a.lo(), a.hi(), b.lo(), b.hi(), 4, 2, rightLong);
    VarkaVectorIR w3 = new PairMul(a.lo(), a.hi(), b.lo(), b.hi(), 4, 3, rightLong);
    // upper | outside is 0 exactly where |x * y| <= 10^38 - 1.
    VarkaVectorIR sign = new BitOp(BitOpKind.SHR, w1, sink.longSlot(Long.SIZE - 1));
    VarkaVectorIR upper = new BitOp(BitOpKind.OR, new BitOp(BitOpKind.XOR, w2, sign),
        new BitOp(BitOpKind.XOR, w3, sign));
    VarkaVectorIR over = new BitOp(BitOpKind.OR, upper,
        new CondValue(outside38(w0, w1, sink), LaneType.LONG));
    return Optional.of(guardedPair(over, w0, w1, decimalOverflow(m.evalMode()), type));
  }

  /**
   * Whether {@code v} is a long's sign extension ({@link #signExtended}), whose high part is 0:
   * its high word {@code lo >> 63}, the count a slot of the long table. Read without interning,
   * so asking adds no slot to the kernel's table.
   */
  private static boolean signExtension(Pair v, DeclineSink sink) {
    return v.hi() instanceof BitOp shift && shift.op() == BitOpKind.SHR
        && shift.left().equals(v.lo()) && shift.right() instanceof LiteralSlot slot
        && slot.lane() == LaneType.LONG
        && sink.longLiteralAt(slot.index()).equals(OptionalLong.of(Long.SIZE - 1));
  }

  /**
   * {@code x}, a pair about to be multiplied by {@code 10^k}, {@code 1 <= k <= 18}, behind a
   * guard {@code |x| <= 10^(38 - k) - 1} that declines the batch in every mode: the exact sum may
   * still fit, so the row engine answers. The guard is 0 where the batch survives, so the add
   * changes no word (`VARKA-360.md` 11.4, "The rescale's defence"). The bound is a pair's, so a
   * larger {@code k} would need a precision below 19 and is refused.
   */
  static Pair rescaleGuard(Pair x, int k, DeclineSink sink) {
    if (k < 1 || k > MAX_PRECISION) {
      throw VarkaErrors.illegalArgument("a pair's rescale guard takes 1 <= k <= " + MAX_PRECISION
          + ", not " + k);
    }
    DecimalWords top = DecimalWords.bound(DecimalType.MAX_PRECISION() - k);
    DecimalWords bottom = top.negate();
    Cond past = new Or(
        DecimalWords.compare(CompareOp.GT, x.lo(), x.hi(), sink.longSlot(top.lo()),
            sink.longSlot(top.hi())),
        DecimalWords.compare(CompareOp.LT, x.lo(), x.hi(), sink.longSlot(bottom.lo()),
            sink.longSlot(bottom.hi())));
    var g = new GuardedRange(new CondValue(past, LaneType.LONG), 0, 0, Overflow.FAIL);
    return new Pair(new IntArith(IntOp.ADD, Overflow.WRAP, x.lo(), g), x.hi(), x.type());
  }

  /**
   * The long {@code x} times {@code 10^k} in a pair, {@code k <= 38}: its two words by a constant
   * {@code WideMul} where {@code k <= 18} ({@link #wideRescale}) and by the constant's two words
   * past it ({@link #longTimesTwoWords}).
   */
  private static Pair rescaleLong(VarkaVectorIR x, int k, DecimalType type, DeclineSink sink) {
    return k <= MAX_PRECISION ? wideRescale(x, k, type, sink)
        : longTimesTwoWords(x, k, type, sink);
  }

  /**
   * The long {@code x} of {@code digits} digits times {@code 10^k} into class K: behind a guard
   * {@code |x| <= 10^(38 - k) - 1} where the product can leave 38 digits, which declines the
   * batch in every mode, then the rescale ({@link #rescaleLong}).
   */
  private static Pair cappedRescaleLong(VarkaVectorIR x, int digits, int k, DecimalType type,
      DeclineSink sink) {
    if (digits + k <= DecimalType.MAX_PRECISION()) {
      return rescaleLong(x, k, type, sink);
    }
    BigInteger g = BigInteger.TEN.pow(DecimalType.MAX_PRECISION() - k).subtract(BigInteger.ONE);
    if (PLANTED_RESCALE_THEN_CHECK.get()) {
      Pair rescaled = rescaleLong(x, k, type, sink);
      return guardedPair(new CondValue(outside38(rescaled.lo(), rescaled.hi(), sink),
          LaneType.LONG), rescaled.lo(), rescaled.hi(), Overflow.FAIL, type);
    }
    long bound = g.longValueExact();
    return rescaleLong(new GuardedRange(x, -bound, bound), k, type, sink);
  }

  /**
   * The pair {@code x} of {@code digits} digits times {@code 10^k} into class K: behind
   * {@link #rescaleGuard} where the product can leave 38 digits, then {@link #pairTimesWord}.
   */
  private static Pair cappedRescalePair(Pair x, int digits, int k, DecimalType type,
      DeclineSink sink) {
    if (digits + k <= DecimalType.MAX_PRECISION()) {
      return pairTimesWord(x, k, type, sink);
    }
    if (PLANTED_RESCALE_THEN_CHECK.get()) {
      Pair rescaled = pairTimesWord(x, k, type, sink);
      return guardedPair(new CondValue(outside38(rescaled.lo(), rescaled.hi(), sink),
          LaneType.LONG), rescaled.lo(), rescaled.hi(), Overflow.FAIL, type);
    }
    return pairTimesWord(rescaleGuard(x, k, sink), k, type, sink);
  }

  /**
   * The long {@code x} times {@code 10^k}, {@code 1 <= k <= 18}: both words of one
   * {@code WideMul} by the constant, one limb where it is below {@code 2^32} ({@code k <= 9}).
   * The product of two longs is exact in 128 bits, so it wraps nothing whatever {@code x}; the
   * caller's bound on {@code x} keeps it within {@code type}.
   */
  private static Pair wideRescale(VarkaVectorIR x, int k, DecimalType type, DeclineSink sink) {
    long c = Decimal.POW_10()[k];
    boolean oneLimb = c < 1L << 32;
    VarkaVectorIR slot = sink.longSlot(c);
    return new Pair(new WideMul(x, slot, Word.LOW, oneLimb),
        new WideMul(x, slot, Word.HIGH, oneLimb), type);
  }

  /**
   * The pair {@code x} times {@code 10^k}, {@code 1 <= k <= 18}, modulo {@code 2^128}
   * (`VARKA-360.md` 11.4), exact where the caller's bound keeps the product within 38 digits.
   * With {@code x = hi * 2^64 + lo} and {@code c = 10^k}: the low word is that of the signed
   * product {@code lo * c}, the high word its high word, plus {@code c} where {@code lo} has its
   * top bit set, plus the low word of {@code hi * c}. {@code decimal128.smt2} proves it.
   */
  private static Pair pairTimesWord(Pair x, int k, DecimalType type, DeclineSink sink) {
    long c = Decimal.POW_10()[k];
    boolean oneLimb = c < 1L << 32;
    VarkaVectorIR slot = sink.longSlot(c);
    VarkaVectorIR lo = x.lo();
    // lo is an unsigned word: where its top bit is set it is 2^64 more than the long.
    VarkaVectorIR unsigned = new BitOp(BitOpKind.AND, slot,
        new BitOp(BitOpKind.SHR, lo, sink.longSlot(Long.SIZE - 1)));
    VarkaVectorIR hi = new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.ADD, Overflow.WRAP, new WideMul(lo, slot, Word.HIGH, oneLimb),
            unsigned),
        new IntArith(IntOp.MUL, Overflow.WRAP, x.hi(), slot));
    return new Pair(new WideMul(lo, slot, Word.LOW, oneLimb), hi, type);
  }

  /**
   * The long {@code x} times {@code 10^k}, {@code 19 <= k <= 38}, modulo {@code 2^128}, the
   * constant two words {@code 10^k = ch * 2^64 + cl} (`VARKA-360.md` 11.4): a {@code WideMul} by
   * {@code cl}, plus {@code x} in the high word where {@code cl} has its top bit set, plus the
   * low word of {@code x * ch} where {@code ch} is not 0 (it is 0 for {@code 10^19}). Exact
   * where the caller's bound keeps the product within 38 digits; {@code decimal128.smt2} proves
   * it to {@code 10^37}.
   */
  private static Pair longTimesTwoWords(VarkaVectorIR x, int k, DecimalType type,
      DeclineSink sink) {
    DecimalWords c = DecimalWords.of(BigInteger.TEN.pow(k));
    VarkaVectorIR cl = sink.longSlot(c.lo());
    VarkaVectorIR hi = new WideMul(x, cl, Word.HIGH, false);
    if (c.lo() < 0) {
      // cl is an unsigned word with its top bit set: 2^64 more than the long.
      hi = new IntArith(IntOp.ADD, Overflow.WRAP, hi, x);
    }
    if (c.hi() != 0) {
      // 10^19 is below 2^64, so its high word is 0 and adds nothing.
      hi = new IntArith(IntOp.ADD, Overflow.WRAP, hi,
          new IntArith(IntOp.MUL, Overflow.WRAP, x, sink.longSlot(c.hi())));
    }
    return new Pair(new WideMul(x, cl, Word.LOW, false), hi, type);
  }

  /**
   * The pair {@code x} times {@code 10^k}, {@code 19 <= k <= 38}, modulo {@code 2^128}, the
   * constant two words {@code 10^k = ch * 2^64 + cl}: with {@code x = xh * 2^64 + xl} (the low
   * word unsigned), the low word is that of {@code xl * cl} and the high word is the unsigned high
   * half of {@code xl * cl} plus the low halves of {@code xh * cl} and {@code xl * ch}. The
   * {@code WideMul} reads both words signed, so each word with its top bit set adds the other to
   * the high half ({@code xl} where {@code cl} is negative, {@code cl} where {@code xl} is), as
   * {@link #longTimesTwoWords} and {@link #pairTimesWord} correct one. Exact where the caller's
   * bound keeps the product within 38 digits, which at {@code k >= 19} leaves {@code x} 19
   * digits.
   */
  private static Pair pairTimesTwoWords(Pair x, int k, DecimalType type, DeclineSink sink) {
    DecimalWords c = DecimalWords.of(BigInteger.TEN.pow(k));
    VarkaVectorIR cl = sink.longSlot(c.lo());
    VarkaVectorIR lo = x.lo();
    VarkaVectorIR hi = new WideMul(lo, cl, Word.HIGH, false);
    // lo is unsigned: where its top bit is set it is 2^64 more than the long, and cl's the same.
    hi = new IntArith(IntOp.ADD, Overflow.WRAP, hi, new BitOp(BitOpKind.AND, cl,
        new BitOp(BitOpKind.SHR, lo, sink.longSlot(Long.SIZE - 1))));
    if (c.lo() < 0) {
      hi = new IntArith(IntOp.ADD, Overflow.WRAP, hi, lo);
    }
    hi = new IntArith(IntOp.ADD, Overflow.WRAP, hi,
        new IntArith(IntOp.MUL, Overflow.WRAP, x.hi(), cl));
    if (c.hi() != 0) {
      hi = new IntArith(IntOp.ADD, Overflow.WRAP, hi,
          new IntArith(IntOp.MUL, Overflow.WRAP, lo, sink.longSlot(c.hi())));
    }
    return new Pair(new WideMul(lo, cl, Word.LOW, false), hi, type);
  }

  /**
   * {@code x + y} ({@code add}) or {@code x - y} over decimals, typed past 18 digits, as a
   * {@link Pair} (`VARKA-360.md` 2.2, 2.3): the class the uncapped add serves, where Spark's
   * exact result type {@code (P, S)} has {@code P <= 38}, each operand at scale {@code S} or
   * rescaled to it ({@link #atPairScale}). Each operand is then within {@code 10^(P - 1) - 1},
   * so the exact result is within {@code 10^P - 1 <= 10^38 - 1 < 2^127} and wraps no word:
   * Spark's precision check passes in every mode, LEGACY, ANSI and TRY alike
   * ({@code changePrecision} after an exact {@code BigDecimal} sum, `VARKA-360.md` 0.3), and one
   * kernel answers all three; the capped class below has a check and an ANSI kernel of its own.
   * The low words add or subtract wrapping, and the high words with the carry or the borrow out
   * of the low ones ({@link #carry}, {@link #borrow}); {@code decimal128.smt2} proves both.
   *
   * <p>An operand of a smaller scale is rescaled to {@code S} ({@link #atPairScale}). A result
   * Spark caps at 38 digits with its scale kept, each operand at {@code S}, a constant or
   * rescaled to it ({@link #cappedKeepingScale}, {@link #atCappedPairScale}), is the wrapped
   * words checked against {@code 10^38 - 1}
   * ({@link #outside38}): for operands within {@code 10^38 - 1} the wrapped value is within the
   * bound exactly where the exact one is ({@code decimal128.smt2}'s check layer), so the check
   * stands for Spark's {@code changePrecision}, the lane nulled or the batch declined in the
   * eval mode's way ({@link #guardedPair}). A rescaled operand first meets its own guard
   * {@code |x| <= 10^(38 - k) - 1} where the rescale can leave 38 digits, which declines the
   * batch in every mode. Every other capped result declines ({@link #sumReason}).
   */
  private static Optional<Pair> widePair(Expression whole, IntOp op, Expression left,
      Expression right, DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    String what = op == IntOp.ADD ? "sum" : "difference";
    if (!(left.dataType() instanceof DecimalType t1)
        || !(right.dataType() instanceof DecimalType t2)) {
      return sink.decline("a decimal " + what + " with an operand that is not a decimal", whole);
    }
    ResultType rule = ResultType.ofSum(t1, t2);
    boolean capped = rule.precision() > DecimalType.MAX_PRECISION();
    if (capped && !cappedKeepingScale(whole)) {
      return sink.decline(sumReason(what, whole, t1, t2), whole);
    }
    Optional<String> mistyped = mistyped(whole, what,
        capped ? new ResultType(DecimalType.MAX_PRECISION(), rule.scale()) : rule, type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), whole);
    }
    Optional<Pair> a = capped
        ? atCappedPairScale(whole, left, t1, rule.scale(), inputs, literals, sink)
        : atPairScale(whole, left, t1, rule.scale(), inputs, literals, sink);
    if (a.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> b = capped
        ? atCappedPairScale(whole, right, t2, rule.scale(), inputs, literals, sink)
        : atPairScale(whole, right, t2, rule.scale(), inputs, literals, sink);
    if (b.isEmpty()) {
      return Optional.empty();
    }
    VarkaVectorIR al = a.get().lo();
    VarkaVectorIR bl = b.get().lo();
    var lo = new IntArith(op, Overflow.WRAP, al, bl);
    VarkaVectorIR out = op == IntOp.ADD ? carry(al, lo) : borrow(al, bl);
    var hi = new IntArith(op, Overflow.WRAP, new IntArith(op, Overflow.WRAP, a.get().hi(),
        b.get().hi()), out);
    if (!capped) {
      return Optional.of(new Pair(lo, hi, type));
    }
    // LEGACY's null on overflow is TRY's; ANSI declines the batch and the row engine raises.
    return Optional.of(guardedPair(new CondValue(outside38(lo, hi, sink), LaneType.LONG),
        lo, hi, decimalOverflow(evalModeOf(whole)), type));
  }

  /**
   * {@code left % right} or {@code pmod(left, right)} as the two words of one
   * {@link PairRemainder} (`m8/VARKA-577.md` 577b), or empty with the reason noted. Spark takes
   * the exact remainder of the two values, which at the larger scale {@code S} is the remainder of
   * their unscaled values. Its magnitude is at most the dividend's and below the divisor's, so it
   * fits the type rule's {@code min(p1 - s1, p2 - s2) + S} digits and no precision check can fire.
   * {@code pmod} adds the divisor to a negative remainder, and that sum is within the type where
   * the divisor has no more integral digits than the dividend; with more, Spark nulls or raises on
   * some rows, so that shape declines. A zero divisor fails the batch where the node raises
   * ({@code failOnError}), for the row engine to raise, and nulls the lane elsewhere.
   *
   * <p>Two operands a long holds at {@code S} are {@link #longRemainder}'s, and only a hand-built
   * tree, typed wider than the rule, brings them here.
   */
  private static Optional<Pair> remainder(Expression whole, DivKind kind, boolean failOnError,
      Expression left, Expression right, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    String what = kind == DivKind.PMOD ? "pmod" : "remainder";
    if (!(left.dataType() instanceof DecimalType t1)
        || !(right.dataType() instanceof DecimalType t2)) {
      return sink.decline("a decimal " + what + " with an operand that is not a decimal", whole);
    }
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(TWO_LANE_WIDE_REASON, whole);
    }
    ResultType rule = ResultType.ofRemainder(t1, t2);
    Optional<String> mistyped = mistyped(whole, what, rule, type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), whole);
    }
    int s = rule.scale();
    if (pmodCanOverflow(kind, t1, t2)) {
      return sink.decline(PMOD_OVERFLOW_REASON, whole);
    }
    Optional<Pair> x = atRemainderScale(whole, left, t1, s, inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Optional<Pair> y = atRemainderScale(whole, right, t2, s, inputs, literals, sink);
    if (y.isEmpty()) {
      return Optional.empty();
    }
    // A non-zero constant divisor needs no zero test, as in Spark. The constant folds: its words
    // are built above.
    boolean nonZero = right.foldable() && folded(right, sink)
        .filter(f -> f.value() instanceof Decimal d && d.toJavaBigDecimal().signum() != 0)
        .isPresent();
    Overflow mode = nonZero ? Overflow.WRAP : zeroDivisorMode(failOnError);
    return Optional.of(remainderWords(kind, mode, x.get(), y.get(), type));
  }

  private static final String PMOD_OVERFLOW_REASON = "a decimal pmod whose divisor has more "
      + "integral digits than its dividend can overflow its type, which is left to the row engine "
      + "(row 577)";

  /**
   * A remainder within 18 digits as one long: {@link #longRemainder} where a long holds both
   * operands at the larger scale, and otherwise the low word of {@link #remainder}, which read
   * signed is the value, since {@code |r| < 10^18}.
   */
  private static Optional<Scaled> narrowRemainder(Expression whole, DivKind kind,
      boolean failOnError, Expression left, Expression right, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return left.dataType() instanceof DecimalType t1 && right.dataType() instanceof DecimalType t2
        && Math.max(t1.precision() - t1.scale(), t2.precision() - t2.scale())
            + Math.max(t1.scale(), t2.scale()) <= MAX_PRECISION
        ? longRemainder(whole, kind, failOnError, left, t1, right, t2, type, inputs, literals,
            sink)
        : remainder(whole, kind, failOnError, left, right, type, inputs, literals, sink)
            .map(p -> new Scaled(p.lo(), type));
  }

  /**
   * {@link #remainder} where a long holds both operands at the larger scale {@code S}
   * (`m8/VARKA-577.md` 577a): the {@code BIGINT} remainder of the two unscaled values, whose sign
   * rules are Spark's decimal ones, its {@code pmod}'s {@code (r + n) % n} included. No rescale
   * wraps, and the declines are {@link #remainder}'s.
   *
   * <p>A non-zero literal divisor takes the {@code BIGINT} literal's form, on every host, where
   * that form is exact: over a dividend under {@code 2^52}, which one of 15 digits at {@code S}
   * always is, or by a power of two. Any other divisor is an {@link IntDivide} of the long lane,
   * exact for every long, which the kernel's plan admits at emit level 3 alone (VARKA-30). So a
   * wider dividend by a literal needs no guard, whose batches past {@code 2^52} would be computed
   * twice; it has no zero test, as in Spark.
   */
  private static Optional<Scaled> longRemainder(Expression whole, DivKind kind,
      boolean failOnError, Expression left, DecimalType t1, Expression right, DecimalType t2,
      DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (declinesAtTwoLanes(whole, sink)) {
      return Optional.empty();
    }
    ResultType rule = ResultType.ofRemainder(t1, t2);
    Optional<String> mistyped = mistyped(whole, kind == DivKind.PMOD ? "pmod" : "remainder", rule,
        type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), whole);
    }
    if (pmodCanOverflow(kind, t1, t2)) {
      return sink.decline(PMOD_OVERFLOW_REASON, whole);
    }
    int s = rule.scale();
    Optional<Scaled> x = atLongScale(left, t1, s, inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    OptionalLong divisor = right.foldable() && t2.scale() >= 0 ? folded(right, sink)
        .map(f -> f.value() instanceof Decimal d ? exactUnscaled(d, s) : OptionalLong.empty())
        .orElse(OptionalLong.empty()) : OptionalLong.empty();
    boolean nonZero = divisor.isPresent() && divisor.getAsLong() != 0;
    if (nonZero && (bound(x.get().type()) < ConstDivide.EXACT_DIVIDEND_BOUND
        || Long.bitCount(Math.abs(divisor.getAsLong())) == 1)) {
      return Optional.of(new Scaled(VarkaNodeCompiler.longRemainderByLiteral(kind,
          x.get().unscaled(), divisor.getAsLong(), sink), type));
    }
    Overflow mode = nonZero ? Overflow.WRAP : zeroDivisorMode(failOnError);
    return atLongScale(right, t2, s, inputs, literals, sink).map(y -> new Scaled(
        new IntDivide(kind, mode, x.get().unscaled(), y.unscaled()), type));
  }

  /** The operand {@code e} at scale {@code s}, within 18 digits there, a constant folded at it. */
  private static Optional<Scaled> atLongScale(Expression e, DecimalType t, int s,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    int k = s - t.scale();
    return e.foldable() && t.scale() >= 0
        ? literal(e, new DecimalType(t.precision() + k, s), sink)
        : value(e, inputs, literals, sink).map(x -> rescale(x, k, sink));
  }

  /** What a computed divisor's zero does: it fails the batch where Spark raises, or is null. */
  private static Overflow zeroDivisorMode(boolean failOnError) {
    return failOnError ? Overflow.FAIL : Overflow.NULL;
  }

  /** Whether {@code pmod}'s sum with its divisor can pass the digits of its result type. */
  private static boolean pmodCanOverflow(DivKind kind, DecimalType dividend,
      DecimalType divisor) {
    return kind == DivKind.PMOD && divisor.precision() - divisor.scale()
        > dividend.precision() - dividend.scale();
  }

  /** The two words of the remainder of two pairs at one scale. */
  private static Pair remainderWords(DivKind kind, Overflow mode, Pair a, Pair b,
      DecimalType type) {
    var low = new PairRemainder(kind, mode, a.lo(), a.hi(), b.lo(), b.hi(), Word.LOW);
    return new Pair(low, low.sibling(), type);
  }

  /**
   * The output root {@code e} on a host whose two long lanes decline every other decimal, where
   * {@link DeclineSink#decimalRemainderTwoLane} is on and {@code e} is the remainder of two
   * columns past 18 digits at one scale; otherwise empty, with nothing noted. The emitter writes
   * it by a call outside the lane-group loop ({@code VarkaBatchRemainder}, VARKA-604), so neither
   * the columns' load nor the remainder needs the masks and rearranges C2 does not lower there.
   */
  private static Optional<Pair> batchRemainder(Expression e, DecimalType type,
      VarkaSlotTable inputs, DeclineSink sink) {
    if (!sink.declinesTwoLaneChecks() || !sink.decimalRemainderTwoLane()) {
      return Optional.empty();
    }
    Expression at = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    return switch (at) {
      case Remainder r -> batchRemainder(DivKind.REM, r.failOnError(), r.left(), r.right(), type,
          inputs, sink);
      case Pmod m -> batchRemainder(DivKind.PMOD, m.failOnError(), m.left(), m.right(), type,
          inputs, sink);
      default -> Optional.empty();
    };
  }

  private static Optional<Pair> batchRemainder(DivKind kind, boolean failOnError,
      Expression left, Expression right, DecimalType type, VarkaSlotTable inputs,
      DeclineSink sink) {
    if (!(left instanceof BoundReference x && x.dataType() instanceof DecimalType t1 && isWide(x)
        && right instanceof BoundReference y && y.dataType() instanceof DecimalType t2
        && isWide(y) && t1.scale() == t2.scale() && !pmodCanOverflow(kind, t1, t2))) {
      return Optional.empty();
    }
    return columnWords(x, t1, inputs, sink).flatMap(a -> columnWords(y, t2, inputs, sink)
        .map(b -> remainderWords(kind, zeroDivisorMode(failOnError), a, b, type)));
  }

  /**
   * An operand of a {@link #remainder} at its scale {@code s}: {@link #atPairScale} where the
   * rescaled value keeps within 38 digits, and {@link #atCappedPairScale} where it can leave them,
   * whose guard declines the batch for the row engine in every mode, since the remainder itself
   * always fits. A pair rescaled past 38 digits by more than 18 has no form.
   */
  private static Optional<Pair> atRemainderScale(Expression whole, Expression e, DecimalType t,
      int s, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    int k = s - t.scale();
    if (t.precision() + k <= DecimalType.MAX_PRECISION()) {
      return atPairScale(whole, e, t, s, inputs, literals, sink);
    }
    if (k > MAX_PRECISION && isWide(e) && !e.foldable() && !coercedBigint(e, t)) {
      return sink.decline("a decimal remainder over a wide operand rescaled by more than "
          + MAX_PRECISION + " digits, which can leave " + DecimalType.MAX_PRECISION()
          + " digits (row 577)", whole);
    }
    return atCappedPairScale(whole, e, t, s, inputs, literals, sink);
  }

  /**
   * The operand {@code e} of type {@code t} of a {@link #widePair} at scale {@code s}: its
   * {@link #pair} where its scale is {@code s}; a constant's two slots at {@code s}, folded at
   * compile time; a value within 18 digits whose rescale stays within 18 ({@link #rescale}),
   * sign-extended; and by {@code 10^k} a value within 18 digits or a {@code BIGINT} under its
   * cast to scale 0 ({@link #wideRescale}, {@link #longTimesTwoWords} past 18 digits of scale),
   * and a pair by at most 18 ({@link #pairTimesWord}). Each keeps the operand's bound of
   * {@code P - 1} digits at {@code s}, since Spark's rule gives a sum {@code P} digits, and a
   * cast's keeps every digit, so no rescale wraps: the guard is the operand's own bound
   * (`VARKA-360.md` 2.4, class U). A pair rescaled by more than 18 digits, which has 19 digits at
   * most, is {@link #pairTimesTwoWords}'s where nothing caps it. An operand
   * of negative scale declines first, a constant included, which would fold at {@code s}
   * otherwise: the class declines a negative scale everywhere (the milestone plan's 2.8).
   */
  private static Optional<Pair> atPairScale(Expression whole, Expression e, DecimalType t,
      int s, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return atScale(whole, e, t, s, inputs, literals, sink, false);
  }

  /**
   * {@link #atPairScale} for class K, whose operands may be rescaled to the sum's scale: a
   * rescale that can leave 38 digits is behind a batch guard in every mode
   * ({@link #rescaleGuard} on a pair, a {@link GuardedRange} on a long), since the exact sum may
   * still fit and the row engine answers (`VARKA-360.md` 360c2). A pair rescaled by more than 18
   * digits has no form and declines.
   */
  private static Optional<Pair> atCappedPairScale(Expression whole, Expression e, DecimalType t,
      int s, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return atScale(whole, e, t, s, inputs, literals, sink, true);
  }

  /** {@link #atPairScale} where {@code capped} is class K's (VARKA-360's part 360c2). */
  private static Optional<Pair> atScale(Expression whole, Expression e, DecimalType t,
      int s, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink, boolean capped) {
    if (t.scale() < 0) {
      return sink.decline("a decimal of negative scale is declined everywhere (the milestone "
          + "plan's 2.8)", e);
    }
    int k = s - t.scale();
    if (k == 0) {
      return pair(e, inputs, literals, sink);
    }
    // Capped at 38: class K folds a constant of another scale at the sum's scale, and one whose
    // value has more digits there declines by widePairLiteral's own test.
    var at = new DecimalType(Math.min(DecimalType.MAX_PRECISION(), t.precision() + k), s);
    if (e.foldable()) {
      return at.precision() > MAX_PRECISION ? widePairLiteral(e, at, sink)
          : literal(e, at, sink).map(x -> signExtended(x.unscaled(), at, sink));
    }
    if (!isWide(e) && at.precision() <= MAX_PRECISION) {
      return value(e, inputs, literals, sink).map(x -> signExtended(rescale(x, k, sink).unscaled(),
          at, sink));
    }
    Cast bigintCast = coercedBigint(e, t) ? (Cast) e : null;
    if (isWide(e) && k > MAX_PRECISION) {
      if (capped && bigintCast == null) {
        return sink.decline(CAPPED_RESCALE_PAST_18, whole);
      }
      // Uncapped, the rescaled value keeps every digit within 38 (a pair of 19 digits at most,
      // since the product has p + k of them): the type rule's, which a hand-built tree breaks.
      if (!capped && t.precision() + k > DecimalType.MAX_PRECISION()) {
        return sink.decline("a wide decimal rescaled past " + DecimalType.MAX_PRECISION()
            + " digits", whole);
      }
    }
    if (bigintCast != null) {
      // A BIGINT under coercion's cast into the pair, which keeps every long: the long itself,
      // rescaled, compiled as bigintPair compiles it. Class K reads a rescale past 18 digits.
      // The BIGINT is compiled here, not by bigintPair, so the readers' two-lane test is made
      // here (VARKA-597).
      if (declinesAtTwoLanes(bigintCast, sink)) {
        return Optional.empty();
      }
      Optional<VarkaVectorIR> l = VarkaNodeCompiler.compileNode(bigintCast.child(), inputs,
          literals, sink);
      if (l.isEmpty()) {
        return Optional.empty();
      }
      if (l.get().laneType() != LaneType.LONG) {
        return sink.decline("a BIGINT under its cast to a decimal that is not on the long lane",
            e);
      }
      return Optional.of(capped
          ? cappedRescaleLong(l.get(), 19, k, at, sink) : rescaleLong(l.get(), k, at, sink));
    }
    if (isWide(e)) {
      return pair(e, inputs, literals, sink).map(x -> capped
          ? cappedRescalePair(x, t.precision(), k, at, sink)
          : k <= MAX_PRECISION ? pairTimesWord(x, k, at, sink)
          : pairTimesTwoWords(x, k, at, sink));
    }
    return value(e, inputs, literals, sink).map(x -> capped
        ? cappedRescaleLong(x.unscaled(), t.precision(), k, at, sink)
        : rescaleLong(x.unscaled(), k, at, sink));
  }

  /**
   * The carry out of the low words' wrapping sum {@code s = a + b}, 1 or 0 a lane: the sum wrapped
   * exactly where it is below {@code a} read unsigned, so it is the unsigned compare
   * {@code s < a} as a value. This is the plan's {@code COMPARE} form, picked over the mask-free
   * {@code BITS} form on the laptop's reading of the spike (`VARKA-360.md` 10.1, from
   * `results/VARKA-360-spike-laptop.txt`), where the two tie at 512 and 256 bits and this one is
   * four lane calls to eight. Null where an operand is, as the sum is.
   */
  private static VarkaVectorIR carry(VarkaVectorIR a, VarkaVectorIR s) {
    return new CondValue(new Compare(CompareOp.ULT, s, a), LaneType.LONG);
  }

  /**
   * The borrow out of the low words' wrapping difference {@code a - b}, 1 or 0 a lane: the
   * difference wrapped exactly where {@code a < b} read unsigned, {@link #carry}'s form.
   */
  private static VarkaVectorIR borrow(VarkaVectorIR a, VarkaVectorIR b) {
    return new CondValue(new Compare(CompareOp.ULT, a, b), LaneType.LONG);
  }

  /**
   * A decimal column wider than 18 digits as the two word leaves its {@code DecimalPair}
   * projects, which share one load and one check of its slots in a body, where the registry reads
   * it as two long words; otherwise empty, with the registry's reason.
   */
  private static Optional<Pair> columnPair(BoundReference br, DecimalType type,
      VarkaSlotTable inputs, DeclineSink sink) {
    return declinesAtTwoLanes(br, sink) ? Optional.empty() : columnWords(br, type, inputs, sink);
  }

  /** {@link #columnPair} with no reading of the host, for {@link #batchRemainder}. */
  private static Optional<Pair> columnWords(BoundReference br, DecimalType type,
      VarkaSlotTable inputs, DeclineSink sink) {
    boolean twoLongWords = VarkaTypes.read(type).orElse(null)
        instanceof VarkaTypes.Read.Lanes(LaneType lane, int words, _)
        && lane == LaneType.LONG && words == 2;
    if (!twoLongWords) {
      return sink.decline(VarkaTypes.declineReason(type)
          .orElse("a decimal column the registry does not read as two long words"), br);
    }
    int ordinal = inputs.intern(br.ordinal());
    var pair = new VarkaLeafNodes.DecimalPair(ordinal, type.precision());
    return Optional.of(new Pair(pair.low(), pair.high(), type));
  }

  /**
   * A constant wider than 18 digits as two slots of the long table, the words of its unscaled
   * value at its type's scale, folded as {@link #literal} folds one and declining as it does,
   * but for the null constant, which is two null words.
   */
  private static Optional<Pair> widePairLiteral(Expression e, DecimalType type,
      DeclineSink sink) {
    Optional<Folded> folded = folded(e, sink);
    if (folded.isEmpty()) {
      return Optional.empty();
    }
    Object value = folded.get().value();
    if (value == null) {
      // The null of the long lane in each word, as nullValue() is one long's: the branch a CASE
      // without an ELSE lacks and nullif's NULL. valid() answers false for it.
      var none = new VarkaLeafNodes.NullValue(LaneType.LONG);
      return Optional.of(new Pair(none, none, type));
    }
    if (!(value instanceof Decimal d)) {
      return sink.decline("a decimal constant that is not a Decimal", e);
    }
    BigInteger unscaled;
    try {
      unscaled = d.toJavaBigDecimal().setScale(type.scale()).unscaledValue();
    } catch (ArithmeticException notExact) {
      return sink.decline("a decimal literal with no exact value at the scale", e);
    }
    if (unscaled.abs().compareTo(BigInteger.TEN.pow(type.precision())) >= 0) {
      return sink.decline("a decimal literal outside its type's precision", e);
    }
    DecimalWords w = DecimalWords.of(unscaled);
    return Optional.of(new Pair(sink.longSlot(w.lo()), sink.longSlot(w.hi()), type));
  }

  private static Optional<List<VarkaVectorIR>> compiledOperands(Expression whole,
      Expression left, Expression right, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    Optional<Scaled> l = value(left, inputs, literals, sink);
    if (l.isEmpty()) {
      return Optional.empty();
    }
    Optional<Scaled> r = value(right, inputs, literals, sink);
    if (r.isEmpty()) {
      return Optional.empty();
    }
    if (l.get().type().scale() != r.get().type().scale()) {
      return sink.decline("a comparison of decimals of two scales with no cast to one", whole);
    }
    return Optional.of(List.of(l.get().unscaled(), r.get().unscaled()));
  }

  /**
   * A decimal-valued output root, or empty with the reason noted (`VARKA-157.md` 2.1,
   * `VARKA-348.md` 2.4): the output's type is asked first, so a negative scale declines at plan
   * time, whatever the expression. A type wider than 18 digits is the value's {@link Pair},
   * every form {@link #pair} builds, stored by an {@link InterleaveDecimal} root
   * (`m8/VARKA-359.md` 2.4). Within 18 digits the value is compiled by {@link #value}, as under
   * a comparison, and wrapped by {@link #widened}. Every form either builds is within its type's
   * precision, so the store needs no check.
   */
  static Optional<VarkaVectorIR> output(Expression e, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    DecimalType type = (DecimalType) e.dataType();
    Optional<String> refused = VarkaTypes.decimalOutputDeclineReason(type);
    if (refused.isPresent()) {
      return sink.decline(refused.get(), e);
    }
    // Bracketed as a comparison's operands are, so the choice conditions it keeps are dropped
    // before the entry's tables can be rolled back to its marks.
    sink.enterDecimal();
    try {
      if (isWide(e)) {
        Optional<Pair> batch = batchRemainder(e, type, inputs, sink);
        return (batch.isPresent() ? batch : wideOperand(e, inputs, literals, sink))
            .map(p -> new InterleaveDecimal(p.lo(), p.hi()));
      }
      return value(e, inputs, literals, sink).flatMap(v -> widened(e, v, sink));
    } finally {
      sink.exitDecimal();
    }
  }

  /**
   * The output root of a compiled decimal {@code value} of {@code whole}: at the output type's
   * scale, which every producer builds, and then {@link #outputRoot}. A value at another scale, or
   * of a wider precision, declines with its types named: the store does not rescale.
   */
  private static Optional<VarkaVectorIR> widened(Expression whole, Scaled value,
      DeclineSink sink) {
    DecimalType type = (DecimalType) whole.dataType();
    if (value.type().scale() != type.scale() || value.type().precision() > type.precision()) {
      return sink.decline("a decimal output of " + type.simpleString() + " over a value of "
          + value.type().simpleString() + ", which the store does not rescale", whole);
    }
    return outputRoot(whole, value.unscaled(), sink);
  }

  /**
   * The output root of {@code value}, the unscaled long-lane value of the decimal-valued
   * {@code whole}, or empty with the reason noted: {@code WidenDecimal(value)}, whose store writes
   * each row's word and its sign extension into the output's sixteen-byte slot, where the
   * output's type admits that store ({@code VarkaTypes.decimalOutputDeclineReason}) and is of
   * 18 digits or fewer; a wider type is {@link #output}'s pair, whose store writes its own high
   * words. The binding that knows an output's type calls it, through {@link #output}, and only
   * for an output root (`VARKA-157.md` 2.1).
   */
  static Optional<VarkaVectorIR> outputRoot(Expression whole, VarkaVectorIR value,
      DeclineSink sink) {
    if (!(whole.dataType() instanceof DecimalType type)) {
      throw VarkaErrors.illegalArgument("a decimal output root over a "
          + whole.dataType().simpleString() + ": " + whole);
    }
    Optional<String> refused = VarkaTypes.decimalOutputDeclineReason(type);
    if (refused.isPresent()) {
      return sink.decline(refused.get(), whole);
    }
    if (type.precision() > MAX_PRECISION) {
      throw VarkaErrors.illegalArgument("a " + type.simpleString() + " output is stored from "
          + "its two words, not widened from a long: " + whole);
    }
    return Optional.of(new WidenDecimal(value));
  }

  /**
   * {@code child IS NOT NULL} over a decimal value, or empty with the reason noted: the value is
   * compiled under every cast over it that only widens its precision ({@link #stripWidening}),
   * so a form no arm builds declines, and its validity is then derived from the leaves
   * by {@link #valid}, since an IR null test reads a column's word or a condition's known-ness and
   * never a computed value's word. Every leaf of the value is a leaf of the test, so its slots are
   * still loaded and checked, on every lane: Spark's {@code IS NULL} evaluates its child, which
   * reads a valid row's value through {@code ArrowColumnVector.getDecimal} and raises on a slot
   * outside the precision, and the kernel declines that batch as every other reader of the leaf
   * does. Spark's generated filter reads every leaf too, a {@code coalesce}'s later operands and
   * a {@code CASE}'s untaken branches included: it evaluates every column a predicate references
   * before the predicate ({@code FilterExec.genPredicate}). Only its interpreted path, with
   * whole-stage codegen off, stops at a {@code coalesce}'s first non-null operand and a
   * {@code CASE}'s taken branch, and there a decline hands the batch to the row engine, which
   * answers as Spark does.
   *
   * <p>The value is compiled as a probe, for its declines alone, by {@link #wideProbe} where it is
   * wider than 18 digits, whose validity is its low word's: a choice's condition is not
   * compiled in it, and what it appended to the tables - its leaves, and its own long literals,
   * such as a rescale's factor, which the test does not read - is rolled back, so the test holds
   * {@link #valid}'s leaves and literals in {@link #valid}'s order. Each condition is then
   * compiled once, by {@link #valid}, and a null test nested in a condition costs its own size
   * rather than doubling at every level. The families the probe notes are kept: a family's switch
   * declines every shape that holds one of its nodes, the null test over a pick or a choice
   * included, and the record lists the families so held ({@code VarkaFamilySwitchSuite}).
   */
  static Optional<Cond> nullTested(Expression child, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    // Read before the probe, whose width check would otherwise decline a widening cast to more
    // than 18 digits over a value the long lane holds.
    Expression tested = stripWidening(child);
    sink.enterDecimal();
    try {
      int inputMark = inputs.size();
      int literalMark = literals.size();
      int longMark = sink.longMark();
      boolean wasProbe = sink.decimalProbe(true);
      boolean probed;
      try {
        probed = isWide(tested) ? wideProbe(tested, inputs, literals, sink).isPresent()
            : value(tested, inputs, literals, sink).isPresent();
      } finally {
        sink.decimalProbe(wasProbe);
      }
      inputs.truncate(inputMark);
      literals.truncate(literalMark);
      sink.truncateLong(longMark);
      if (!probed) {
        return Optional.empty();
      }
      return valid(tested, inputs, literals, sink);
    } finally {
      sink.exitDecimal();
    }
  }

  /**
   * {@link #nullTested}'s probe of a value wider than 18 digits: the forms that cannot fail and
   * whose null their leaves' validity and their conditions decide, so their validity is
   * {@link #valid}'s though no {@link Pair} holds them - {@link #pair}'s forms, the null
   * constant, a cast that keeps every digit, a choice (a {@code CASE} without an {@code ELSE}
   * included) and a pick, under its family's switch, and an uncapped sum, which {@link #pair}
   * builds only where it cannot overflow; {@code -x} and {@code abs(x)}, which Spark computes
   * exactly, reach {@link #pair} by the default arm. A capped sum with its scale kept
   * ({@link #cappedKeepingScale}) builds too, its check the pair's; its validity is not its
   * leaves', so {@link #valid} declines the consumers that read it, and so does a product cut
   * from 256 bits with a live check ({@link #wideCutPair}) and a sum rounded by the split form
   * with a live check ({@link #splitSum}). Everything else declines naming its
   * row: a lowering cast can overflow.
   */
  private static Optional<DecimalType> wideProbe(Expression e, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    // Checked before any arm, the null constant's and a choice's included, which read no pair.
    if (e.dataType() instanceof DecimalType t && t.scale() < 0) {
      return sink.decline("a decimal of negative scale is declined everywhere (the milestone "
          + "plan's 2.8)", e);
    }
    if (isWide(e) && e.foldable()) {
      // The null constant needs no words, its validity being valid()'s false; any other is read
      // as its pair, which checks that its digits fit.
      DecimalType wide = (DecimalType) e.dataType();
      return folded(e, sink).flatMap(f -> f.value() == null ? Optional.of(wide)
          : pair(e, inputs, literals, sink).map(Pair::type));
    }
    if (!isWide(e) || e instanceof BoundReference) {
      return pair(e, inputs, literals, sink).map(Pair::type);
    }
    DecimalType type = (DecimalType) e.dataType();
    return switch (e) {
      case Cast c when c.child().dataType() instanceof DecimalType from
          && (keepsDigits(from, type) || cutsExactly(from, type)) ->
          wideProbe(c.child(), inputs, literals, sink).map(_ -> type);
      case ExactDecimalBound b when boundsExactly(b) ->
          wideProbe(b.child(), inputs, literals, sink).map(_ -> type);
      case RuntimeReplaceable r -> wideProbe(r.replacement(), inputs, literals, sink);
      case If i -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> allProbed(
          List.of(i.trueValue(), i.falseValue()), type, inputs, literals, sink), i, sink);
      // A missing ELSE is the null, which needs no words, as a null constant does not.
      case CaseWhen c -> {
        var values = new ArrayList<Expression>();
        for (Tuple2<Expression, Expression> branch : CollectionConverters.asJava(c.branches())) {
          values.add(branch._2());
        }
        if (c.elseValue().isDefined()) {
          values.add(c.elseValue().get());
        }
        yield VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION,
            () -> allProbed(values, type, inputs, literals, sink), c, sink);
      }
      case Coalesce c -> VarkaNodeCompiler.inFamily(VarkaFamily.CONDITION, () -> allProbed(
          CollectionConverters.asJava(c.children()), type, inputs, literals, sink), c, sink);
      case Greatest g -> VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC, () -> allProbed(
          CollectionConverters.asJava(g.children()), type, inputs, literals, sink), g, sink);
      case Least l -> VarkaNodeCompiler.inFamily(VarkaFamily.INT_ARITHMETIC, () -> allProbed(
          CollectionConverters.asJava(l.children()), type, inputs, literals, sink), l, sink);
      default -> pair(e, inputs, literals, sink).map(Pair::type);
    };
  }

  /** {@link #wideProbe} of each of {@code values}: a choice's {@code type} if all pass. */
  private static Optional<DecimalType> allProbed(List<Expression> values, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    for (Expression v : values) {
      if (wideProbe(v, inputs, literals, sink).isEmpty()) {
        return Optional.empty();
      }
    }
    return Optional.of(type);
  }

  /**
   * Where the decimal value {@code e}, which {@link #value} compiles, is not null, as a condition
   * over its leaves: a column's validity word, through every null-intolerant form over it (a
   * rescale, a negation, {@code abs}); always for a constant but the null one, never for that
   * ({@link #nullValue}); the choice's condition picking its branches' validity for {@code If}
   * and {@code CASE}, whose unknown condition takes the ELSE as {@link VarkaCondNodes.CondIf}
   * does, a missing ELSE being the null; and any child's for {@code coalesce}, {@code greatest}
   * and {@code least}, which are null only where every child is. A capped sum with its scale kept
   * ({@link #cappedKeepingScale}) declines: its own overflow nulls or fails rows its leaves do
   * not, so every consumer that reads its validity - a null test, a {@code coalesce} or a pick -
   * is left to the row engine, and so does a sum rounded by the split form with a live check
   * ({@link #splitSum}). Every condition here is total.
   */
  static Optional<Cond> valid(Expression e, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    if (e.foldable()) {
      // Every caller compiles or probes the value first, which folds each constant once; so a
      // constant that cannot be null is valid unevaluated, and any other is folded again,
      // declining rather than throwing where its evaluation fails.
      if (!e.nullable()) {
        return Optional.of(new CondConst(Truth.TRUE, LaneType.LONG));
      }
      return folded(e, sink).map(f ->
          new CondConst(f.value() == null ? Truth.FALSE : Truth.TRUE, LaneType.LONG));
    }
    return switch (e) {
      // A wide column's validity is its low word's, the test visiting the leaf for the check.
      case BoundReference br when isWide(br) -> Optional.of(new VarkaCondNodes.IsNotNull(
          new VarkaLeafNodes.DecimalPair(inputs.intern(br.ordinal()),
              ((DecimalType) br.dataType()).precision()).low()));
      case BoundReference br -> Optional.of(new VarkaCondNodes.IsNotNull(leaf(br, inputs)));
      // A cast with no guard - a widening rescale, or one the types prove cannot overflow - is
      // valid where its operand is. One with a guard is left to the row engine: under LEGACY and
      // TRY the guard nulls lanes this validity would not see, and under ANSI the guard's
      // failure, the error Spark raises, is in the value the null test does not keep (VARKA-350).
      case Cast c when VarkaDecimalCastCompiler.unguardedIntoDecimal(c) ->
          c.child().dataType() instanceof DecimalType
              ? valid(c.child(), inputs, literals, sink)
              : VarkaDecimalCastCompiler.operandValid(c, inputs, literals, sink);
      // An integral, interval or TIMESTAMP column's cast into a wide type that keeps every digit
      // (bigintPair, integralPair, instantPair) cannot null a valid row: valid where the column
      // is, and so is a TIMESTAMP's that rounds. Its operand is no decimal, so the cast compiler
      // reads the column's own validity and leaves a computed operand's null test to the row
      // engine.
      case Cast c when VarkaDecimalCastCompiler.integralIntoWide(c)
          || (VarkaDecimalCastCompiler.instantIntoWide(c)
              && VarkaDecimalCastCompiler.holdsEveryInstant((DecimalType) c.dataType())) ->
          VarkaDecimalCastCompiler.operandValid(c, inputs, literals, sink);
      // A BIGINT's cast that can overflow, or into a type within 18 digits that a guard holds,
      // can null a valid row, which this method's null test does not see, so it declines.
      case Cast c when DataTypes.LongType.equals(c.child().dataType()) ->
          sink.decline("the validity of a cast to a decimal from a BIGINT is left to the row "
              + "engine (VARKA-350)", c);
      case UnixNanos u -> sink.decline("the validity of unix_nanos, which Spark raises on past 21 "
          + "digits: its null test, coalesce or pick is left to the row engine (VARKA-675)", u);
      case Cast c -> sink.decline("the validity of a decimal cast that can overflow: its null "
          + "test is left to the row engine (VARKA-350)", c);
      // It has no overflow to null: null where its operand is.
      case ExactDecimalBound b when boundsExactly(b) ->
          valid(b.child(), inputs, literals, sink);
      case UnaryMinus m -> valid(m.child(), inputs, literals, sink);
      case Abs a -> valid(a.child(), inputs, literals, sink);
      case If i -> condition(i.predicate(), i, inputs, literals, sink).flatMap(k ->
          valid(i.trueValue(), inputs, literals, sink).flatMap(t ->
              valid(i.falseValue(), inputs, literals, sink)
                  .map(f -> (Cond) new VarkaCondNodes.CondIf(k, t, f))));
      case CaseWhen c -> {
        // Compiled in the order value() compiles the choice, branch by branch and the ELSE last,
        // so that the leaves take their slots in one order, and folded from the right.
        var conds = new ArrayList<Cond>();
        var branchesValid = new ArrayList<Cond>();
        for (Tuple2<Expression, Expression> branch
            : CollectionConverters.asJava(c.branches())) {
          Optional<Cond> k = condition(branch._1(), c, inputs, literals, sink);
          if (k.isEmpty()) {
            yield Optional.empty();
          }
          Optional<Cond> t = valid(branch._2(), inputs, literals, sink);
          if (t.isEmpty()) {
            yield Optional.empty();
          }
          conds.add(k.get());
          branchesValid.add(t.get());
        }
        Optional<Cond> otherwise = c.elseValue().isDefined()
            ? valid(c.elseValue().get(), inputs, literals, sink)
            : Optional.of(new CondConst(Truth.FALSE, LaneType.LONG));
        if (otherwise.isEmpty()) {
          yield Optional.empty();
        }
        Cond folded = otherwise.get();
        for (int b = conds.size() - 1; b >= 0; b--) {
          folded = new VarkaCondNodes.CondIf(conds.get(b), branchesValid.get(b), folded);
        }
        yield Optional.of(folded);
      }
      case Coalesce c -> anyValid(CollectionConverters.asJava(c.children()), inputs, literals,
          sink);
      case Greatest g -> anyValid(CollectionConverters.asJava(g.children()), inputs, literals,
          sink);
      case Least l -> anyValid(CollectionConverters.asJava(l.children()), inputs, literals,
          sink);
      // A sum, difference or product within 18 digits never overflows its type, so in every mode
      // it is null exactly where an operand is (VARKA-349), and nor does a sum or difference
      // within 38 digits (widePair); one capped at 38 can, and declines below, and so can a
      // product checked against 38 digits (checkedProduct), a product cut from 256 bits with
      // a live check (wideCutProduct) and a sum rounded by the split form with one (splitSum).
      case RuntimeReplaceable r -> valid(r.replacement(), inputs, literals, sink);
      case Expression a when cappedKeepingScale(a) -> sink.decline("the validity of a decimal "
          + "sum Spark caps at 38 digits: its overflow nulls or fails rows its operands do "
          + "not, so its null test, coalesce or pick is left to the row engine (VARKA-360)", a);
      case Expression a when pairChecked(a) -> sink.decline("the validity of a decimal product "
          + "checked against 38 digits: its overflow nulls or fails rows its operands do not, "
          + "so its null test, coalesce or pick is left to the row engine (VARKA-362)", a);
      case Multiply m when wideCutPair(m) && Cut.ofProduct(
          (DecimalType) m.left().dataType(), (DecimalType) m.right().dataType(),
          (DecimalType) m.dataType()).map(Cut::checked).orElse(false) ->
          sink.decline("the validity of a decimal product cut from 256 bits with a live check: "
              + "its overflow nulls or fails rows its operands do not, so its null test, "
              + "coalesce or pick is left to the row engine (VARKA-363)", m);
      case Expression a when splitOf(a).map(Split::checked).orElse(false) ->
          sink.decline("the validity of a decimal sum cut by its finer operand's rounding with "
              + "a live check: its overflow nulls or fails rows its operands do not, so its "
              + "null test, coalesce or pick is left to the row engine (VARKA-363)", a);
      case Add a -> allValid(List.of(a.left(), a.right()), inputs, literals, sink);
      case Subtract a -> allValid(List.of(a.left(), a.right()), inputs, literals, sink);
      case Multiply m -> allValid(List.of(m.left(), m.right()), inputs, literals, sink);
      case Expression a when a instanceof Remainder || a instanceof Pmod -> sink.decline("the "
          + "validity of a decimal remainder: a zero divisor nulls or fails rows its operands do "
          + "not, so its null test, coalesce or pick is left to the row engine (VARKA-577)", a);
      default -> sink.decline("the validity of a decimal value no arm builds", e);
    };
  }

  /** Where every one of {@code children} is not null, as a balanced AND of their validity. */
  private static Optional<Cond> allValid(List<Expression> children, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    var each = new ArrayList<Cond>();
    for (Expression child : children) {
      Optional<Cond> v = valid(child, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      each.add(v.get());
    }
    return Optional.of(VarkaConditionCompiler.andFold(each));
  }

  /** Where some of {@code children} is not null, as a balanced OR of their validity. */
  private static Optional<Cond> anyValid(List<Expression> children, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    var each = new ArrayList<Cond>();
    for (Expression child : children) {
      Optional<Cond> v = valid(child, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      each.add(v.get());
    }
    return Optional.of(VarkaConditionCompiler.orFold(each));
  }

  /** How many choice conditions this thread compiled, which a suite reads and resets. */
  static final ThreadLocal<int[]> CONDITIONS_COMPILED = ThreadLocal.withInitial(() -> new int[1]);

  /** Test only: build 360c2's guard after the rescale (the planted order). */
  static final ThreadLocal<Boolean> PLANTED_RESCALE_THEN_CHECK =
      ThreadLocal.withInitial(() -> false);

  /**
   * A choice's condition on the long lane, where its values are: a condition over int or narrow
   * values widens there, and one with no long-lane form, a floating null test, declines. A
   * condition is compiled once in a call of this class: a {@code coalesce} reads its operand's
   * conditions for the operand's value and again for its validity, and the second read is the
   * first's node. Under {@link #nullTested}'s probe no condition is compiled, and a constant
   * stands in for it.
   */
  private static Optional<Cond> condition(Expression predicate, Expression whole,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.decimalProbe()) {
      return Optional.of(new CondConst(Truth.TRUE, LaneType.LONG));
    }
    Cond compiled = sink.decimalCondition(predicate);
    if (compiled != null) {
      return Optional.of(compiled);
    }
    CONDITIONS_COMPILED.get()[0]++;
    Optional<Cond> cond = VarkaConditionCompiler.compileCond(predicate, inputs, literals, sink);
    if (cond.isEmpty()) {
      return cond;
    }
    Optional<Cond> lifted = VarkaConditionCompiler.onLongLane(cond.get());
    if (lifted.isEmpty()) {
      return sink.decline("a choice of decimals under a condition with no long-lane form", whole);
    }
    sink.decimalCondition(predicate, lifted.get());
    return lifted;
  }

  /**
   * {@code IF} and {@code CASE WHEN}, a missing {@code ELSE} the null ({@link #caseWhen}): the
   * right fold of {@code IfElse(cond, value, rest)} over the branches. After coercion every
   * branch has the node's type, a branch that was cast carrying its rescale inside, so the
   * branches are of one scale and pick as their unscaled values (see {@link #branch}).
   */
  private static Optional<Scaled> choice(Expression whole, List<Expression> predicates,
      List<Expression> values, Expression otherwise, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    var conds = new ArrayList<Cond>();
    var branches = new ArrayList<VarkaVectorIR>();
    for (int b = 0; b < predicates.size(); b++) {
      Optional<Cond> k = condition(predicates.get(b), whole, inputs, literals, sink);
      if (k.isEmpty()) {
        return Optional.empty();
      }
      Optional<VarkaVectorIR> v = branch(whole, values.get(b), type, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      conds.add(k.get());
      branches.add(v.get());
    }
    Optional<VarkaVectorIR> acc = branch(whole, otherwise, type, inputs, literals, sink);
    if (acc.isEmpty()) {
      return Optional.empty();
    }
    VarkaVectorIR folded = acc.get();
    for (int b = conds.size() - 1; b >= 0; b--) {
      folded = new IfElse(conds.get(b), branches.get(b), folded);
    }
    return Optional.of(new Scaled(folded, type));
  }

  /**
   * {@code CASE WHEN} as the {@link #choice} of its branches, a missing {@code ELSE} being the
   * null of the choice's type ({@code Literal(null, type)}, which {@link #literal} compiles).
   */
  private static Optional<Scaled> caseWhen(CaseWhen c, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    List<Tuple2<Expression, Expression>> branches = CollectionConverters.asJava(c.branches());
    var predicates = new ArrayList<Expression>(branches.size());
    var values = new ArrayList<Expression>(branches.size());
    for (Tuple2<Expression, Expression> branch : branches) {
      predicates.add(branch._1());
      values.add(branch._2());
    }
    Expression otherwise = c.elseValue().isDefined() ? c.elseValue().get()
        : Literal.create(null, type);
    return choice(c, predicates, values, otherwise, type, inputs, literals, sink);
  }

  /**
   * {@code coalesce}: the right fold of {@code IfElse(valid(head), head, rest)}, the last child
   * the end of the fold. {@code nvl} and {@code ifnull} arrive as it.
   */
  private static Optional<Scaled> coalesce(Coalesce c, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    List<Expression> children = CollectionConverters.asJava(c.children());
    if (children.isEmpty()) {
      return sink.decline("a coalesce with no operand", c);
    }
    var values = new ArrayList<VarkaVectorIR>();
    var tests = new ArrayList<Cond>();
    for (int i = 0; i < children.size(); i++) {
      Optional<VarkaVectorIR> v = branch(c, children.get(i), type, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      values.add(v.get());
      if (i < children.size() - 1) {
        Optional<Cond> t = valid(children.get(i), inputs, literals, sink);
        if (t.isEmpty()) {
          return Optional.empty();
        }
        tests.add(t.get());
      }
    }
    VarkaVectorIR folded = values.get(values.size() - 1);
    for (int i = tests.size() - 1; i >= 0; i--) {
      folded = new IfElse(tests.get(i), values.get(i), folded);
    }
    return Optional.of(new Scaled(folded, type));
  }

  /**
   * {@code greatest} and {@code least}: the null-skipping picks folded from the left, which order
   * unscaled values of one scale as Spark's ordering orders the values.
   */
  private static Optional<Scaled> pick(Expression whole, List<Expression> children,
      DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink,
      BinaryOperator<VarkaVectorIR> combine) {
    VarkaVectorIR folded = null;
    for (Expression child : children) {
      Optional<VarkaVectorIR> v = branch(whole, child, type, inputs, literals, sink);
      if (v.isEmpty()) {
        return Optional.empty();
      }
      folded = folded == null ? v.get() : combine.apply(folded, v.get());
    }
    if (folded == null) {
      return sink.decline("a pick with no operand", whole);
    }
    return Optional.of(new Scaled(folded, type));
  }

  /**
   * One branch of a choice, of the choice's scale, or empty with the reason noted. Every branch
   * has the node's type, precision included, in any tree that has a type at all: {@code If},
   * {@code CaseWhen}, {@code Coalesce}, {@code Greatest} and {@code Least} are
   * {@code ComplexTypeMergingExpression}s, whose {@code dataType} throws on branches of two types,
   * and a branch's {@link Scaled} is of its expression's type. So the bound
   * {@code |u| <= 10^P - 1} that a rescale over the choice relies on holds of every branch; the
   * scale check is a guard against a value arm returning another type, not a tree Spark builds.
   */
  private static Optional<VarkaVectorIR> branch(Expression whole, Expression e,
      DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<Scaled> v = value(e, inputs, literals, sink);
    if (v.isEmpty()) {
      return Optional.empty();
    }
    if (v.get().type().scale() != type.scale()) {
      return sink.decline("a choice of decimals of two scales with no cast to one", whole);
    }
    return Optional.of(v.get().unscaled());
  }

  /**
   * A decimal column the registry admits on the long lane, read by its leaf; its type is the
   * column's. A column the registry puts on another lane, or wider than 18 digits, has no
   * {@link Scaled} here and declines with the registry's reason, or else its own.
   */
  private static Optional<Scaled> column(BoundReference br, DecimalType type,
      VarkaSlotTable inputs, DeclineSink sink) {
    if (declinesAtTwoLanes(br, sink)) {
      return Optional.empty();
    }
    boolean oneLongWord = VarkaTypes.read(type).orElse(null)
        instanceof VarkaTypes.Read.Lanes(LaneType lane, int words, _)
        && lane == LaneType.LONG && words == 1;
    if (!oneLongWord) {
      return sink.decline(VarkaTypes.declineReason(type).orElse(type.precision() > MAX_PRECISION
          ? "a decimal column wider than " + MAX_PRECISION + " digits is row 359's"
          : "a decimal column the registry puts off the long lane"), br);
    }
    return Optional.of(new Scaled(leaf(br, inputs), type));
  }

  /**
   * {@code CAST(x AS DECIMAL(P, S))} of a decimal {@code x} of {@code (p, s)}: exact and unable to
   * fail in any mode when it keeps every integral digit ({@code P - S >= p - s}) and does not
   * lower the scale ({@code S >= s}), since {@code changePrecision} then multiplies by
   * {@code 10^(S - s)} and its precision check passes; within 18 digits that is
   * {@link #rescale}. Such a cast is the only one type coercion puts over a decimal operand of a
   * comparison or a choice within 18 digits, and it is no family's. Every other cast from a
   * decimal, and one from an integral or floating type, an interval, {@code BOOLEAN}
   * or a {@code TIMESTAMP}, is the decimal cast family's
   * ({@link VarkaDecimalCastCompiler#intoDecimal}); a cast from any other type declines naming
   * its row.
   */
  private static Optional<Scaled> cast(Cast c, DecimalType to, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (!(c.child().dataType() instanceof DecimalType from)) {
      if (VarkaDecimalCastCompiler.claimsIntoDecimal(c)) {
        return VarkaNodeCompiler.inFamily(VarkaFamily.DECIMAL_CAST,
            () -> VarkaDecimalCastCompiler.intoDecimal(c, to, inputs, literals, sink), c, sink);
      }
      DataType source = c.child().dataType();
      boolean floating = DataTypes.FloatType.equals(source)
          || DataTypes.DoubleType.equals(source);
      return sink.decline("a cast from " + source.simpleString() + " to a decimal is "
          + (floating ? "row 364's above 18 digits" : "not fused; `VARKA-350.md` 7 names "
          + "its row"), c);
    }
    int k = to.scale() - from.scale();
    // A cast down from a wide value to a target within 18 digits names the wide rows, 363 for a
    // lower scale (a cut to a wider target that cutsExactly accepts is fused as a pair).
    if (isWide(c.child())) {
      return sink.decline(wideArithmeticBelow(c).orElseThrow(), c);
    }
    if (!keepsDigits(from, to)) {
      return VarkaNodeCompiler.inFamily(VarkaFamily.DECIMAL_CAST,
          () -> VarkaDecimalCastCompiler.intoDecimal(c, to, inputs, literals, sink), c, sink);
    }
    return value(c.child(), inputs, literals, sink)
        .map(x -> new Scaled(rescale(x, k, sink).unscaled(), to));
  }

  /**
   * Whether a cast from {@code from} to {@code to} keeps the scale or raises it and keeps every
   * integral digit, so that it multiplies by {@code 10^(S - s)} and cannot round or overflow.
   */
  static boolean keepsDigits(DecimalType from, DecimalType to) {
    return to.scale() >= from.scale()
        && to.precision() - to.scale() >= from.precision() - from.scale();
  }

  /**
   * Whether a cast from {@code from} to {@code to}, a type wider than 18 digits, lowers the scale
   * and cannot overflow, so that it rounds {@code HALF_UP} and no check is live: {@code p - k < P}
   * for the {@code k} digits dropped, the rounded value then having fewer than {@code P} digits
   * ({@link VarkaDecimalCastCompiler#canOverflow}), which is the whole guarantee, so a hand-written
   * cast with the bound qualifies as coercion's does. Coercion's cast over the operand of the
   * finer scale, where it cuts the common type's scale to keep its integral digits, always has
   * it: the operand with the most integral digits is never the one cut, and any other has fewer
   * integral digits than the type. A target within 18 digits is the cast family's
   * ({@link #cast}), and declines over a wide value.
   */
  static boolean cutsExactly(DecimalType from, DecimalType to) {
    return to.precision() > MAX_PRECISION && to.scale() >= 0 && to.scale() < from.scale()
        && !VarkaDecimalCastCompiler.canOverflow(from, to);
  }

  /**
   * The {@link #cutsExactly} cast {@code c} of {@code from} to {@code type} as a {@link Pair},
   * the value rounded {@code HALF_UP} by {@code 10^k}: a value within 18 digits by the long
   * division of a cast within 18 digits ({@link VarkaDecimalCastCompiler#roundedHalfUp}) and
   * sign-extended, a wide one by {@link #rounded}, the quotient of its magnitude by the table's
   * constant, negated back (`VARKA-363.md` 11.4.4).
   */
  private static Optional<Pair> cutCast(Cast c, DecimalType from, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    int k = from.scale() - type.scale();
    if (!isWide(c.child())) {
      return value(c.child(), inputs, literals, sink).map(x -> signExtended(
          VarkaDecimalCastCompiler.roundedHalfUp(x.unscaled(), from.precision(), k, sink), type,
          sink));
    }
    return pair(c.child(), inputs, literals, sink).map(x -> {
      VarkaVectorIR sign = new BitOp(BitOpKind.SHR, x.hi(), sink.longSlot(Long.SIZE - 1));
      BigInteger bound = BigInteger.TEN.pow(from.precision()).subtract(BigInteger.ONE);
      return rounded(x.lo(), x.hi(), sign, new Cut(k, bound, false), type, sink);
    });
  }

  /**
   * Whether {@code b} is the floor or the ceiling of a decimal at a constant scale below its own,
   * the shape type coercion builds. Its type is then {@code DECIMAL(38, target)}, which holds
   * every rounded value, so {@code b} is null only where its operand is and raises in no mode.
   */
  private static boolean boundsExactly(ExactDecimalBound b) {
    return b.child().dataType() instanceof DecimalType from
        && b.scale() instanceof Literal at && at.value() instanceof Integer target
        && target >= 0 && target < from.scale();
  }

  /**
   * The floor or the ceiling {@code b} of a {@code DECIMAL(p, s)} value at {@code type}'s scale,
   * {@code k} digits fewer, as a {@link Pair}: a value within 18 digits by
   * {@link VarkaDecimalCastCompiler#flooredQuotient} and sign-extended, a wide one by
   * {@link #flooredPair}.
   */
  private static Optional<Pair> exactBound(ExactDecimalBound b, DecimalType type,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    DecimalType from = (DecimalType) b.child().dataType();
    int p = from.precision();
    int k = from.scale() - type.scale();
    if (!isWide(b.child())) {
      return value(b.child(), inputs, literals, sink).map(x -> signExtended(
          VarkaDecimalCastCompiler.flooredQuotient(x.unscaled(), p, k, b.ceiling(), sink), type,
          sink));
    }
    return pair(b.child(), inputs, literals, sink)
        .map(x -> flooredPair(x, p, k, b.ceiling(), type, sink));
  }

  /**
   * {@code floor(x / 10^k)}, or the ceiling where {@code ceiling}, for {@code |x| <= 10^p - 1}
   * and {@code 1 <= k <= p}: {@code floor((x + 10^p + c) / 10^k) - 10^(p - k)}, {@code c} being 0
   * for the floor and {@code 10^k - 1} for the ceiling. {@code 10^p} is a multiple of
   * {@code 10^k}, so it moves the quotient by {@code 10^(p - k)} exactly, and it leaves a dividend
   * in {@code [1, 3 * 10^38)}, below {@code 2^128}: {@link ScaleDown} reads its words unsigned.
   * {@code decimal_bound.smt2} proves it.
   */
  static Pair flooredPair(Pair x, int p, int k, boolean ceiling, DecimalType type,
      DeclineSink sink) {
    BigInteger c = ceiling ? BigInteger.TEN.pow(k).subtract(BigInteger.ONE) : BigInteger.ZERO;
    BigInteger offset = BigInteger.TEN.pow(p).add(c);
    // The words of an offset past 2^127 are those of the signed value 2^128 below it.
    BigInteger signed = offset.bitLength() < 2 * Long.SIZE ? offset
        : offset.subtract(BigInteger.ONE.shiftLeft(2 * Long.SIZE));
    List<VarkaVectorIR> dividend = words(plusConstant(x, signed, type, sink));
    BigInteger bound = offset.add(BigInteger.TEN.pow(p)).subtract(BigInteger.ONE);
    var quotient = new Pair(new ScaleDown(dividend, k, bound, ScaleRound.DOWN, 0),
        new ScaleDown(dividend, k, bound, ScaleRound.DOWN, 1), type);
    return plusConstant(quotient, BigInteger.TEN.pow(p - k).negate(), type, sink);
  }

  /**
   * {@code e} under every cast over it that keeps the scale and only widens the precision. Such a
   * cast multiplies by nothing and cannot null or fail in any mode, so a null test reads through
   * it: {@code CAST(d18 AS DECIMAL(20, 0)) IS NULL} is {@code d18}'s null test, though the cast's
   * type is past the long lane.
   */
  private static Expression stripWidening(Expression e) {
    Expression at = e;
    while (at instanceof Cast c && c.dataType() instanceof DecimalType to
        && c.child().dataType() instanceof DecimalType from
        && to.scale() == from.scale() && to.precision() >= from.precision()) {
      at = c.child();
    }
    return at;
  }

  /**
   * {@code x + y} or {@code x - y} (VARKA-349 2.2): both operands rescaled to the result's scale
   * {@code S}, then one wrapping long add or subtract, in every mode. Each rescaled operand has
   * at most {@code P - 1 <= 17} digits, so neither rescale leaves the long lane and the result,
   * at most {@code 2 * (10^(P - 1) - 1) < 10^P}, is within the node's type, which is Spark's
   * {@code resultDecimalType}. A constant one has been folded by {@link #value}.
   */
  private static Optional<Scaled> sum(Expression whole, IntOp op, Expression left,
      Expression right, DecimalType type, VarkaSlotTable inputs, VarkaSlotTable literals,
      DeclineSink sink) {
    String what = op == IntOp.ADD ? "sum" : "difference";
    if (!(left.dataType() instanceof DecimalType t1)
        || !(right.dataType() instanceof DecimalType t2)) {
      return sink.decline("a decimal " + what + " with an operand that is not a decimal", whole);
    }
    ResultType rule = ResultType.ofSum(t1, t2);
    Optional<String> mistyped = mistyped(whole, what, rule, type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), whole);
    }
    int s = rule.scale();
    Optional<Scaled> a = atScale(left, t1, s, inputs, literals, sink);
    if (a.isEmpty()) {
      return Optional.empty();
    }
    Optional<Scaled> b = atScale(right, t2, s, inputs, literals, sink);
    if (b.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new Scaled(new IntArith(op, Overflow.WRAP, a.get().unscaled(),
        b.get().unscaled()), type));
  }

  /**
   * The operand {@code e} of type {@code t} rescaled to scale {@code s >= t.scale()}. A constant
   * takes its unscaled value at {@code s} in a slot of its own, folded at compile time, as
   * no coercion cast sits over an arithmetic operand to fold it there; any other operand is its
   * value times the slot {@code 10^(s - t.scale())}.
   */
  private static Optional<Scaled> atScale(Expression e, DecimalType t, int s,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (e.foldable() && t.scale() >= 0) {
      return literal(e, new DecimalType(t.precision() + s - t.scale(), s), sink);
    }
    return value(e, inputs, literals, sink).map(x -> rescale(x, s - x.type().scale(), sink));
  }

  /**
   * {@code x * y} (VARKA-349 2.3): one wrapping long multiply of the unscaled values, in every
   * mode, with no rescale, since the scales add: the product of {@code u1 / 10^s1} and
   * {@code u2 / 10^s2} is {@code u1 * u2 / 10^(s1 + s2)}. Its magnitude is at most
   * {@code (10^p1 - 1)(10^p2 - 1) < 10^(p1 + p2)}, within the node's type
   * {@code (p1 + p2 + 1, s1 + s2)} and below {@code 2^63} wherever that type is within 18 digits.
   * A constant one has been folded by {@link #value}.
   */
  private static Optional<Scaled> product(Multiply m, DecimalType type, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    if (!(m.left().dataType() instanceof DecimalType t1)
        || !(m.right().dataType() instanceof DecimalType t2)) {
      return sink.decline("a decimal product with an operand that is not a decimal", m);
    }
    Optional<String> mistyped = mistyped(m, "product", ResultType.ofProduct(t1, t2), type);
    if (mistyped.isPresent()) {
      return sink.decline(mistyped.get(), m);
    }
    Optional<Scaled> x = value(m.left(), inputs, literals, sink);
    if (x.isEmpty()) {
      return Optional.empty();
    }
    Optional<Scaled> y = value(m.right(), inputs, literals, sink);
    if (y.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new Scaled(new IntArith(IntOp.MUL, Overflow.WRAP, x.get().unscaled(),
        y.get().unscaled()), type));
  }

  /**
   * Why an arithmetic node within 18 digits is typed other than the exact {@code (p, s)} of
   * Spark's rule, or empty where it is not. No analysed tree holds such a node, and one is
   * declined rather than computed at a type it does not have. A node typed past 18 digits gets
   * here only as a {@link Pair}'s sum or difference ({@link #widePair}); {@link #value} declines
   * every other first, naming its row ({@link #wideReason}); one typed narrow whose rule gives
   * more than 18 digits does, and is declined as mistyped, the rule's type rendered from its two
   * ints, since past 38 digits it is no {@code DecimalType}.
   */
  private static Optional<String> mistyped(Expression whole, String what, ResultType rule,
      DecimalType type) {
    if (type.precision() != rule.precision() || type.scale() != rule.scale()) {
      return Optional.of("a decimal " + what + " typed " + type.simpleString() + " where Spark's "
          + "rule gives " + rule.simpleString() + ": " + whole.nodeName());
    }
    return Optional.empty();
  }

  /** The leaf of a decimal column on the long lane, its precision the column's. */
  private static DecimalColumn leaf(BoundReference br, VarkaSlotTable inputs) {
    int precision = ((DecimalType) br.dataType()).precision();
    return new DecimalColumn(inputs.intern(br.ordinal()), LaneType.LONG, precision);
  }

  /**
   * A constant's unscaled value at its type's scale, in a slot of the long table. A literal
   * arrives folded in a real query; in a tree the analyzer alone resolved it is the literal under
   * the casts type coercion put over it, or another tree over literals alone, and is folded here
   * by evaluating it, which Spark's constant folding does the same way. A null constant is the
   * long lane's null value ({@link #nullValue}): a choice keeps one in a real query, as
   * {@code IF(c, NULL, d)}, a {@code CASE} branch of {@code NULL} and {@code nullif} and
   * {@code nullifzero}, which the analyzer rewrites to an {@code IF}, do. An evaluation that
   * fails, or a value that does not fit 18 digits, declines, and leaves the row engine to raise
   * or answer.
   */
  private static Optional<Scaled> literal(Expression e, DecimalType type, DeclineSink sink) {
    Optional<Folded> folded = folded(e, sink);
    if (folded.isEmpty()) {
      return Optional.empty();
    }
    Object value = folded.get().value();
    if (value == null) {
      return Optional.of(nullValue(type));
    }
    if (!(value instanceof Decimal d)) {
      return sink.decline("a decimal constant that is not a Decimal", e);
    }
    OptionalLong unscaled = exactUnscaled(d, type.scale());
    if (unscaled.isEmpty()) {
      return sink.decline("a decimal literal with no exact long at the scale", e);
    }
    if (!withinPrecision(unscaled.getAsLong(), type)) {
      return sink.decline("a decimal literal outside its type's precision", e);
    }
    return Optional.of(new Scaled(sink.longSlot(unscaled.getAsLong()), type));
  }

  /** A constant's value, {@code null} for the null constant. */
  private record Folded(Object value) { }

  /**
   * The constant {@code e} folded: a literal's own value, any other tree over literals evaluated
   * as Spark's constant folding evaluates it, or empty, with the reason noted, where that
   * evaluation fails, which leaves the row engine to raise. Any throw Spark's {@code NonFatal}
   * admits declines, a checked one out of Scala code as well, as an {@code IN} element's
   * ({@code VarkaConditionCompiler.constantValue}); a fatal one propagates.
   */
  private static Optional<Folded> folded(Expression e, DeclineSink sink) {
    if (e instanceof Literal l) {
      return Optional.of(new Folded(l.value()));
    }
    try {
      return Optional.of(new Folded(e.eval(null)));
    } catch (Throwable failed) {
      if (!NonFatal.apply(failed)) {
        throw failed;
      }
      return sink.decline("a decimal constant whose evaluation fails", e);
    }
  }

  /**
   * The null of {@code type} as a value (VARKA-578): the long lane's {@code NullValue}, a zero
   * whose validity is clear on every row, which no consumer reads as a value. Its unscaled zero is
   * within every precision, so the record's invariant holds; {@link #valid} answers false for it.
   */
  private static Scaled nullValue(DecimalType type) {
    return new Scaled(new VarkaLeafNodes.NullValue(LaneType.LONG), type);
  }

  /**
   * The unscaled long of {@code d} at {@code type}'s scale, or empty where no value of the type
   * equals it: its digits do not end within the scale, or it is past the precision. An
   * {@code IN} element's read (VARKA-348 2.3): {@code setScale} exact, as {@link #literal} reads.
   */
  static OptionalLong unscaledAt(Decimal d, DecimalType type) {
    OptionalLong unscaled = exactUnscaled(d, type.scale());
    return unscaled.isPresent() && withinPrecision(unscaled.getAsLong(), type) ? unscaled
        : OptionalLong.empty();
  }

  private static OptionalLong exactUnscaled(Decimal d, int scale) {
    try {
      return OptionalLong.of(
          d.toJavaBigDecimal().setScale(scale).unscaledValue().longValueExact());
    } catch (ArithmeticException notExact) {
      return OptionalLong.empty();
    }
  }

  private static boolean withinPrecision(long unscaled, DecimalType type) {
    long bound = bound(type);
    return unscaled <= bound && unscaled >= -bound;
  }
}
