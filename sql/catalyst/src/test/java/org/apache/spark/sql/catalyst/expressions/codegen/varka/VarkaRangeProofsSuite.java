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

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.IntUnaryOperator;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis.GuardPolicy;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis.Kind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every node of the IR says what the range analysis claims of it, and who proves the claim.
 *
 * <p>{@link #ARMS} lists, per record, sample trees with the queries each is answered for and
 * either the proofs of those answers or the reason there is nothing to prove. The tests hold the
 * list to the sealed IR and to the analysis: a new record with no entry fails, an arm that
 * starts or stops answering a sample fails, and a proof named here that is gone fails. A new
 * claim therefore needs a proof before this suite passes again.
 *
 * <p>An arm is seen only through its samples. An integral node's samples include one over
 * bounded children (literals or guarded columns), so that a rule reading its children's
 * intervals shows. A rule that answers only some shape of child that no sample has would not be
 * seen; {@link VarkaRangeHoles} searches for unsound rules over generated trees.
 */
@VarkaSuite
public final class VarkaRangeProofsSuite {

  /** The analysis's four questions of a node. */
  private enum Q {
    INT(Kind.INT, GuardPolicy.NONE),
    INT_ARMED(Kind.INT, GuardPolicy.ARMED),
    DAY(Kind.DAY, GuardPolicy.NONE),
    DAY_ARMED(Kind.DAY, GuardPolicy.ARMED);

    final Kind kind;
    final GuardPolicy policy;

    Q(Kind kind, GuardPolicy policy) {
      this.kind = kind;
      this.policy = policy;
    }
  }

  private static final Set<Q> NOTHING = Set.of();
  private static final Set<Q> INTS = Set.copyOf(EnumSet.of(Q.INT, Q.INT_ARMED));
  private static final Set<Q> DAYS = Set.copyOf(EnumSet.of(Q.DAY, Q.DAY_ARMED));
  private static final Set<Q> ARMED_DAY = Set.of(Q.DAY_ARMED);
  private static final Set<Q> ALL = Set.copyOf(EnumSet.allOf(Q.class));

  /** A sample tree and the queries the analysis answers for it. */
  private record Sample(VarkaVectorIR tree, Set<Q> claims) { }

  private sealed interface Proof {
    /** A check of {@code sql/varka/proofs/<file>.smt2} whose label starts with {@code label}. */
    record Check(String file, String label) implements Proof { }

    /** A test, in the file at {@code path}, whose name holds {@code name}. */
    record InTest(String path, String name) implements Proof { }
  }

  /** A record's entry: its claims with their proofs, or the reason no claim is made. */
  private sealed interface Arm {
    List<Sample> samples();

    record Claims(List<Proof> proofs, List<Sample> samples) implements Arm { }

    record ClaimsNothing(String reason, List<Sample> samples) implements Arm { }
  }

  private static final String TESTS = "sql/catalyst/src/test/";
  private static final String JAVA_TESTS =
      TESTS + "java/org/apache/spark/sql/catalyst/expressions/codegen/varka/";
  private static final String SCALA_TESTS =
      TESTS + "scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/";

  /** The guards' premise: each declines one past its bound and answers at it. */
  private static final Proof GUARD_EDGES = new Proof.InTest(
      SCALA_TESTS + "VarkaGuardEdgeSuite.scala",
      "every guard declines one past its bound and answers at it");

  /** The column bound's premise: what an answer rests on is reported, so that it gets a guard. */
  private static final Proof CONTRACT_REPORTED = new Proof.InTest(
      SCALA_TESTS + "VarkaRangeAnalysisSuite.scala",
      "VARKA-379: the columns an answer rests on are reported");

  /** The admission premise: the compiler declines a calendar node one day past its range. */
  private static final Proof ADMITTED = new Proof.InTest(
      TESTS + "scala/org/apache/spark/sql/catalyst/expressions/codegen/"
          + "VarkaExpressionCompilerSuite.scala",
      "a literal day shift fuses at the bound and declines one day past it");

  /** The admission premise of the week's Thursday, which is up to three days off the date. */
  private static final Proof WEEK_ADMITTED = new Proof.InTest(
      TESTS + "scala/org/apache/spark/sql/catalyst/expressions/codegen/"
          + "VarkaExpressionCompilerSuite.scala",
      "the range analysis bounds the Thursday shift at three days either way");

  /** The calendar's admitted range, swept over every day. */
  private static Proof swept(String name) {
    return new Proof.InTest(JAVA_TESTS + "VarkaRangeRulesSuite.java", name);
  }

  private static final Proof YEAR_SWEPT = swept("the year of every admitted day");
  private static final Proof FIELDS_SWEPT =
      swept("month, day, quarter, day_of_year and weekofyear of every admitted day");
  private static final Proof WEEKDAYS_SWEPT =
      swept("dayofweek, the ISO weekday and weekday of every admitted day");

  /** A long division's lowering is Java's {@code /} under the bound the node's builder states. */
  private static final Proof LONG_LOWERING = new Proof.InTest(
      JAVA_TESTS + "VarkaDivisorProofSuite.java",
      "every long-lane divisor the coverage rows and the cast matrix compile");

  /** The column bound's guard declines a day past it. */
  private static final Proof COLUMN_GUARD = new Proof.InTest(
      SCALA_TESTS + "VarkaGuardEdgeSuite.scala", "the column bound on a date column");

  /** A NULL guard clears the word of a lane outside its bounds. */
  private static final Proof NULL_GUARD =
      new Proof.Check("narrow_range", "narrow_range: a NULL guard keeps");

  private static Proof analysis(String label) {
    return new Proof.Check("range_analysis", label);
  }

  private static Proof calendar(String label) {
    return new Proof.Check("range_calendar", label);
  }

  private static final Map<Class<?>, Arm> ARMS = new LinkedHashMap<>();

  private static void arm(Class<?> node, List<Proof> proofs, Sample... samples) {
    put(node, new Arm.Claims(proofs, List.of(samples)));
  }

  /** A record the analysis answers nothing about, and why. */
  private static void nothing(Class<?> node, String reason, VarkaVectorIR... trees) {
    var samples = new ArrayList<Sample>();
    for (VarkaVectorIR tree : trees) {
      samples.add(new Sample(tree, NOTHING));
    }
    put(node, new Arm.ClaimsNothing(reason, samples));
  }

  private static void put(Class<?> node, Arm arm) {
    if (ARMS.put(node, arm) != null) {
      throw new IllegalStateException(node.getSimpleName() + " is listed twice");
    }
  }

  private static Sample claims(Set<Q> claims, VarkaVectorIR tree) {
    return new Sample(tree, claims);
  }

  private static final ColumnRef A = new ColumnRef(0);
  private static final ColumnRef B = new ColumnRef(1);
  private static final ColumnRef L = new ColumnRef(2, LaneType.LONG);
  private static final ColumnRef Y = new ColumnRef(3, LaneType.BYTE);
  private static final ColumnRef S = new ColumnRef(4, LaneType.SHORT);
  private static final ColumnRef F = new ColumnRef(5, LaneType.FLOAT);
  private static final ColumnRef X = new ColumnRef(6, LaneType.DOUBLE);

  private static final int[] INT_LITS = {10, -3};
  private static final long[] LONG_LITS = {5, -7};
  private static final LiteralSlot TEN = new LiteralSlot(0);
  private static final LiteralSlot MINUS_THREE = new LiteralSlot(1);
  private static final LiteralSlot FIVE_L = new LiteralSlot(0, LaneType.LONG);
  private static final LiteralSlot SEVEN_L = new LiteralSlot(1, LaneType.LONG);
  private static final Cond LESS = new Compare(CompareOp.LT, A, B);
  private static final Cond LESS_DOUBLE = new Compare(CompareOp.IEEE_LT, X, X);

  private static IntArith arith(IntOp op, VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(op, Overflow.WRAP, left, right);
  }

  static {
    // Leaves. A date column is the column bound, a narrow column its type, both premises.
    arm(ColumnRef.class,
        List.of(CONTRACT_REPORTED, COLUMN_GUARD, analysis("ColumnRef on a 8-bit lane"),
            analysis("ColumnRef on a 16-bit lane")),
        claims(DAYS, A), claims(INTS, Y), claims(INTS, S), claims(NOTHING, L),
        claims(NOTHING, F));
    arm(LiteralSlot.class,
        List.of(analysis("LiteralSlot under INT"), analysis("LiteralSlot under DAY"),
            analysis("LiteralSlot on the long lane")),
        claims(ALL, TEN), claims(INTS, FIVE_L),
        claims(NOTHING, new LiteralSlot(0, LaneType.BYTE)));
    arm(NullValue.class, List.of(analysis("NullValue: the vector under a typed null")),
        claims(ALL, new NullValue(LaneType.INT)), claims(INTS, new NullValue(LaneType.LONG)),
        claims(NOTHING, new NullValue(LaneType.DOUBLE)));
    nothing(WordConst.class, "a mask or a count of a lowering, which no compiled range reads",
        new WordConst(63, LaneType.LONG));
    nothing(DecimalColumn.class, "no table or contract for a decimal's words",
        new DecimalColumn(0, LaneType.INT, 9), new DecimalColumn(0, LaneType.LONG, 18));
    nothing(DecimalWord.class, "no table or contract for a decimal's words",
        new DecimalWord(0, Word.LOW, 38));
    nothing(DecimalPair.class, "a projection key of two words, which no tree holds",
        new DecimalPair(0, 38));
    nothing(WidenDecimal.class, "the decimal's words are not tracked", new WidenDecimal(FIVE_L));
    nothing(InterleaveDecimal.class, "the decimal's words are not tracked",
        new InterleaveDecimal(FIVE_L, SEVEN_L));
    nothing(WideMul.class, "a product word spans its whole lane",
        new WideMul(FIVE_L, SEVEN_L, Word.HIGH, false));
    nothing(ScaleDown.class, "not tracked",
        new ScaleDown(List.of(FIVE_L, SEVEN_L), 6,
            BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), ScaleRound.HALF_UP, 0));
    nothing(PairMul.class, "a product word spans its whole lane",
        new PairMul(FIVE_L, SEVEN_L, SEVEN_L, FIVE_L, 2, 1, false));

    // Days.
    Proof dayShift = analysis("AddDays by a literal v");
    arm(AddDays.class, List.of(dayShift,
        analysis("AddDays by a column under ARMED"), GUARD_EDGES),
        claims(DAYS, new AddDays(A, TEN)), claims(ARMED_DAY, new AddDays(A, B)));
    arm(SubDays.class, List.of(analysis("SubDays by a literal v"),
        analysis("SubDays by a column under ARMED"), GUARD_EDGES),
        claims(DAYS, new SubDays(A, TEN)), claims(ARMED_DAY, new SubDays(A, B)));
    arm(NextDay.class, List.of(analysis("NextDay: the lane's")),
        claims(DAYS, new NextDay(A, TEN)));
    arm(ThursdayOf.class, List.of(analysis("ThursdayOf: the lane's")),
        claims(DAYS, new ThursdayOf(A)));
    arm(GuardedDay.class, List.of(analysis("GuardedDay: a day the guard"), GUARD_EDGES),
        claims(DAYS, new GuardedDay(A)));
    arm(DateDiff.class, List.of(analysis("DateDiff: with both operands' intervals")),
        claims(INTS, new DateDiff(A, B)), claims(INTS, new DateDiff(TEN, MINUS_THREE)),
        claims(NOTHING, new DateDiff(new AddDays(A, B), B)));

    // The calendar: a shift of a day the compiler has admitted, or a field's constant.
    var monthShift = new ArrayList<Proof>(List.of(analysis("AddMonths by a literal k"),
        analysis("AddMonths by a column"), calendar("add_months by a column count"),
        GUARD_EDGES, ADMITTED));
    for (String k : List.of("k >= 0", "k < 0")) {
      for (String y : List.of("y >= 0", "y < 0")) {
        for (String ty : List.of("ty >= 0", "ty < 0")) {
          monthShift.add(calendar("add_months, " + k + ", " + y + ", " + ty + ":"));
        }
      }
    }
    arm(AddMonths.class, List.copyOf(monthShift),
        claims(DAYS, new AddMonths(A, TEN)), claims(DAYS, new AddMonths(A, MINUS_THREE)),
        claims(DAYS, new AddMonths(A, B)),
        claims(DAYS, new AddMonths(new AddDays(A, B), TEN)));
    arm(LastDay.class, List.of(analysis("LastDay over an admitted day"),
        calendar("last_day: the last day of the month"), ADMITTED),
        claims(DAYS, new LastDay(A)), claims(DAYS, new LastDay(new AddDays(A, B))));
    arm(TruncDate.class, List.of(analysis("TruncDate and TruncDateDynamic over an admitted"),
        calendar("trunc to the year"), calendar("trunc to the quarter"),
        calendar("trunc to the month"), ADMITTED),
        claims(DAYS, new TruncDate(A, TruncLevel.YEAR)));
    arm(TruncDateDynamic.class,
        List.of(analysis("TruncDate and TruncDateDynamic over an admitted"),
            calendar("trunc to the year"), calendar("trunc to the quarter"),
            calendar("trunc to the month"), calendar("trunc to the week"), ADMITTED),
        claims(DAYS, new TruncDateDynamic(A, B)));
    arm(MakeDate.class, List.of(calendar("make_date: a valid date"), GUARD_EDGES),
        claims(DAYS, new MakeDate(A, TEN, TEN, true)),
        claims(DAYS, new MakeDate(A, TEN, TEN, false)));
    arm(Year.class, List.of(calendar("year: the year of an admitted day"), YEAR_SWEPT, ADMITTED),
        claims(INTS, new Year(A)));
    arm(Month.class, List.of(calendar("month: the month lies"), FIELDS_SWEPT, ADMITTED),
        claims(INTS, new Month(A)));
    arm(DayOfMonth.class, List.of(calendar("day_of_month:"), FIELDS_SWEPT, ADMITTED),
        claims(INTS, new DayOfMonth(A)));
    arm(Quarter.class, List.of(calendar("quarter:"), FIELDS_SWEPT, ADMITTED),
        claims(INTS, new Quarter(A)));
    arm(DayOfYear.class, List.of(calendar("day_of_year:"), FIELDS_SWEPT, ADMITTED),
        claims(INTS, new DayOfYear(A)));
    arm(WeekOfYear.class, List.of(calendar("weekofyear:"), FIELDS_SWEPT, WEEK_ADMITTED),
        claims(INTS, new WeekOfYear(new ThursdayOf(A))));
    arm(DayOfWeek.class, List.of(calendar("dayofweek:"), WEEKDAYS_SWEPT),
        claims(INTS, new DayOfWeek(A)));
    arm(DayOfWeekIso.class, List.of(calendar("the ISO weekday:"), WEEKDAYS_SWEPT),
        claims(INTS, new DayOfWeekIso(A)));
    arm(WeekDay.class, List.of(calendar("weekday:"), WEEKDAYS_SWEPT), claims(INTS, new WeekDay(A)));

    // Choices: the hull of two days.
    arm(Greatest.class, List.of(analysis("Greatest under DAY, the left lane"),
        analysis("Greatest under DAY, the right lane")),
        claims(DAYS, new Greatest(A, B)), claims(DAYS, new Greatest(TEN, MINUS_THREE)),
        claims(NOTHING, new Greatest(FIVE_L, SEVEN_L)));
    arm(Least.class, List.of(analysis("Least under DAY, the left lane"),
        analysis("Least under DAY, the right lane")),
        claims(DAYS, new Least(A, B)), claims(DAYS, new Least(TEN, MINUS_THREE)),
        claims(NOTHING, new Least(FIVE_L, SEVEN_L)));
    arm(IfElse.class, List.of(analysis("IfElse under DAY, the condition true"),
        analysis("IfElse under DAY, the condition false")),
        claims(DAYS, new IfElse(LESS, A, B)), claims(DAYS, new IfElse(LESS, TEN, MINUS_THREE)),
        claims(NOTHING,
            new IfElse(new Compare(CompareOp.LT, FIVE_L, SEVEN_L), FIVE_L, SEVEN_L)));
    arm(CondValue.class, List.of(analysis("CondValue: a condition read")),
        claims(INTS, new CondValue(LESS, LaneType.INT)),
        claims(INTS,
            new CondValue(new Compare(CompareOp.LT, FIVE_L, SEVEN_L), LaneType.LONG)));
    nothing(BoolOutput.class, "a boolean column's bits are no lane value", new BoolOutput(LESS));

    // Arithmetic.
    Proof overflowRemoved = analysis("Removed check, IntArith ADD: within int32 over");
    arm(IntArith.class,
        List.of(analysis("IntArith ADD:"), analysis("IntArith SUB: the lane's"),
            analysis("IntArith MUL, the corners over the reals"), overflowRemoved,
            analysis("Removed check, IntArith SUB: within int32 over the lane"),
            analysis("Removed check, IntArith MUL"), analysis("Long IntArith ADD: within"),
            analysis("Long IntArith SUB"), analysis("Long IntArith MUL: an exact"),
            analysis("boundedByIntMax")),
        claims(INTS, arith(IntOp.ADD, TEN, MINUS_THREE)),
        claims(INTS, arith(IntOp.SUB, TEN, MINUS_THREE)),
        claims(INTS, arith(IntOp.MUL, TEN, MINUS_THREE)),
        claims(INTS, arith(IntOp.ADD, FIVE_L, SEVEN_L)),
        claims(NOTHING, arith(IntOp.ADD, A, B)), claims(NOTHING, arith(IntOp.ADD, L, L)));
    arm(IntNeg.class,
        List.of(analysis("IntNeg: the lane's"), analysis("Removed check, IntNeg"),
            analysis("Long IntNeg: with -a within")),
        claims(INTS, new IntNeg(Overflow.WRAP, TEN)),
        claims(INTS, new IntNeg(Overflow.FAIL, FIVE_L)),
        claims(NOTHING, new IntNeg(Overflow.WRAP, TEN, true)),
        claims(NOTHING, new IntNeg(Overflow.WRAP, A)));
    arm(ConstDivide.class,
        List.of(analysis("ConstDivide by 12, over a child interval past int32"),
            analysis("ConstDivide by 12, over an interval within int32"),
            analysis("Any divisor above zero"), analysis("Any divisor below zero"),
            analysis("Any divisor but -1: the quotient of jint"),
            analysis("Any divisor but -1: the quotient of jlong"), LONG_LOWERING),
        claims(INTS, new ConstDivide(TEN, 12)),
        claims(INTS, new ConstDivide(FIVE_L, 60, ConstDivide.EXACT_DIVIDEND_BOUND)),
        claims(NOTHING, new ConstDivide(A, 12)),
        claims(NOTHING, new ConstDivide(L, 60, ConstDivide.EXACT_DIVIDEND_BOUND)));
    arm(BoundedDivide.class, List.of(analysis("Any divisor above zero")),
        claims(INTS, BoundedDivide.of(A, 12, 86400)),
        claims(INTS, BoundedDivide.of(TEN, 12, 86400)));
    nothing(IntDivide.class, "the lattice has no rule for a value divisor",
        new IntDivide(DivKind.QUOT, Overflow.WRAP, A, B),
        new IntDivide(DivKind.REM, Overflow.NULL, A, B),
        new IntDivide(DivKind.QUOT, Overflow.FAIL, L, SEVEN_L),
        new IntDivide(DivKind.PMOD, Overflow.FAIL, TEN, MINUS_THREE));
    nothing(PairRemainder.class, "a remainder's word spans its whole lane",
        new PairRemainder(DivKind.REM, Overflow.NULL, FIVE_L, SEVEN_L, SEVEN_L, FIVE_L,
            Word.LOW));
    nothing(ClockField.class, "a field is read through a narrowing, which has no rule",
        new ClockField(FIVE_L, VarkaClockTurn.HOUR),
        new ClockField(L, VarkaClockTurn.SECOND_OF_TIME));
    nothing(BitOp.class, "a mask or a shift moves a value anywhere in the lane",
        new BitOp(BitOpKind.AND, TEN, MINUS_THREE), new BitOp(BitOpKind.USHR, A, B),
        new BitOp(BitOpKind.AND, FIVE_L, SEVEN_L));
    arm(BitCount.class, List.of(analysis("BitCount: a count")),
        claims(INTS, new BitCount(A)), claims(INTS, new BitCount(TEN)),
        claims(NOTHING, new BitCount(FIVE_L)));

    // Lane changes and guards.
    arm(WidenLane.class,
        List.of(analysis("WidenLane to the long lane: a widened int lane value"),
            analysis("WidenLane over a 8-bit lane"), analysis("WidenLane over a 16-bit lane")),
        claims(INTS, new WidenLane(A)), claims(INTS, new WidenLane(TEN)),
        claims(INTS, new WidenLane(Y, LaneType.INT)),
        claims(INTS, new WidenLane(S, LaneType.LONG)),
        claims(NOTHING, new WidenLane(arith(IntOp.ADD, Y, Y), LaneType.INT)));
    arm(NarrowLane.class, List.of(analysis("NarrowLane over BitCount")),
        claims(INTS, new NarrowLane(new BitCount(L))), claims(NOTHING, new NarrowLane(L)),
        claims(NOTHING, new NarrowLane(FIVE_L)));
    arm(GuardedRange.class, List.of(analysis("GuardedRange: a lane"), GUARD_EDGES, NULL_GUARD),
        claims(ALL, new GuardedRange(A, -12, 7)),
        claims(ALL, new GuardedRange(A, -12, 7, Overflow.NULL)),
        claims(INTS, new GuardedRange(L, -12, 7)),
        claims(NOTHING, GuardedRange.floating(F, -1.0, 1.0, Overflow.FAIL)));
    nothing(ConvertLane.class, "the lattice tracks no floating value",
        new ConvertLane(A, LaneType.FLOAT), new ConvertLane(X, LaneType.LONG),
        new ConvertLane(F, LaneType.INT));
    nothing(ReinterpretLane.class, "the lattice tracks no floating value",
        new ReinterpretLane(F, LaneType.INT), new ReinterpretLane(X, LaneType.LONG),
        new ReinterpretLane(TEN, LaneType.FLOAT));

    // A local time: the instant moved by its zone's offset, which the batch's arguments hold.
    arm(ToLocal.class, List.of(analysis("ToLocal: the lane's x + o"),
        new Proof.InTest(JAVA_TESTS + "VarkaChronoZoneSuite.java",
            "changes and toLocalArgs are the java.time reference's, long for long")),
        claims(INTS, new ToLocal(FIVE_L, 0)), claims(NOTHING, new ToLocal(L, 0)));
    // An instant: the local time less an offset, its zone's too. A kept offset is only taken where
    // it is one of the zone's.
    Proof instant = analysis("ToInstant: the lane's x - o");
    Proof localArgs = new Proof.InTest(JAVA_TESTS + "VarkaChronoZoneLocalSuite.java",
        "20000 random local times a set under the three rules are java.time's");
    arm(ToInstant.class,
        List.of(instant, analysis("ToInstant under GAP_END: the lane's max"), localArgs),
        claims(INTS, new ToInstant(FIVE_L, 0, Resolve.EARLIER)),
        claims(INTS, new ToInstant(FIVE_L, 0, Resolve.GAP_END)),
        claims(NOTHING, new ToInstant(L, 0, Resolve.EARLIER)));
    arm(ToInstantKept.class, List.of(instant, localArgs),
        claims(INTS, new ToInstantKept(FIVE_L, L, 0)),
        claims(NOTHING, new ToInstantKept(L, FIVE_L, 0)));

    // Floating values, and hashes.
    nothing(MathUnary.class, "a floating value has no integer range",
        new MathUnary(MathFn.SQRT, X));
    nothing(Fma.class, "a floating value has no integer range", new Fma(X, X, X));
    nothing(FloatRemainder.class, "a floating value has no integer range",
        new FloatRemainder(X, X));
    nothing(TableLookup.class, "the entries are a lowering's own",
        new TableLookup(new NarrowLane(new BitOp(BitOpKind.AND, L,
            new WordConst(1, LaneType.LONG))), List.of(0L, 1L)));
    nothing(MathBinary.class, "a floating value has no integer range",
        new MathBinary(MathFn.POW, X, X));
    nothing(MathFinish.class, "a floating value has no integer range",
        new MathFinish(MathFn.POW, LESS_DOUBLE, X, X, X));
    nothing(RoundToIntegral.class, "the rounded value of a floating operand is not tracked",
        new RoundToIntegral(RoundMode.RINT, X),
        new RoundToIntegral(RoundMode.FLOOR, X, LaneType.LONG));
    nothing(RoundToScale.class, "the rounded value of a floating operand is not tracked",
        new RoundToScale(ScaleMode.HALF_UP, 2, X, ScaleOut.DOUBLE),
        new RoundToScale(ScaleMode.HALF_UP, 2, X, ScaleOut.UNSCALED, 18));
    nothing(CanonicalFloat.class, "a floating value has no integer range", CanonicalFloat.of(X));
    nothing(CanonicalBits.class, "a float's bits span their lane",
        new CanonicalBits(CanonicalFloat.of(F)), new CanonicalBits(CanonicalFloat.of(X)));
    nothing(HashStep.class, "a hash step spans its lane",
        new HashStep(HashMix.MURMUR3_INT, TEN, MINUS_THREE),
        new HashStep(HashMix.XXH64_LONG, FIVE_L, SEVEN_L));

    // Conditions have no value of their own.
    String cond = "a condition has no value of its own";
    var bool = new BoolColumn(0, LaneType.INT);
    nothing(Compare.class, cond, LESS, new Compare(CompareOp.LT, FIVE_L, SEVEN_L));
    nothing(NullSafeEqual.class, cond, new NullSafeEqual(TEN, MINUS_THREE));
    nothing(BoolColumn.class, cond, bool);
    nothing(CondConst.class, cond, new CondConst(Truth.TRUE, LaneType.INT));
    nothing(BoolCompare.class, cond, new BoolCompare(CompareOp.EQ, bool, bool));
    nothing(CondIf.class, cond, new CondIf(bool, bool, bool));
    nothing(BoolNullSafeEq.class, cond, new BoolNullSafeEq(bool, bool));
    nothing(And.class, cond, new And(LESS, LESS));
    nothing(Or.class, cond, new Or(LESS, LESS));
    nothing(Not.class, cond, new Not(LESS));
    nothing(CrossLane.class, cond, new CrossLane(new IsNotNull(A), LaneType.DOUBLE));
    nothing(IsNotNull.class, cond, new IsNotNull(TEN));
    nothing(IsNull.class, cond, new IsNull(TEN));
    nothing(InRanges.class, cond, new InRanges(TEN, List.of(-10, 10)));
  }

  /** The proofs of each public method; {@code range} and {@code dayRange} are the table above. */
  private static final Map<String, List<Proof>> HELPERS = Map.of(
      "range", List.of(), "dayRange", List.of(), "guardColumns", List.of(),
      "magnitude", List.of(analysis("Lane range: an operand's lane value")),
      "operationMagnitude",
      List.of(analysis("Removed check, IntArith ADD"), analysis("Removed check, IntNeg")),
      "cannotOverflow",
      List.of(analysis("Removed check, IntArith SUB"), analysis("Removed check, IntArith MUL")),
      "boundedByIntMax", List.of(analysis("boundedByIntMax: an interval")),
      "shiftNeedsNoCheck", List.of(analysis("shiftNeedsNoCheck, literal add"),
          analysis("shiftNeedsNoCheck, literal sub"), analysis("shiftNeedsNoCheck, runtime add"),
          analysis("shiftNeedsNoCheck, runtime sub"), GUARD_EDGES),
      "clearOfDateEnds", List.of(analysis("clearOfDateEnds: next_day's shift is exact"),
          analysis("clearOfDateEnds: trunc to a week is exact"), COLUMN_GUARD));

  @Test
  @DisplayName("every public helper of the range analysis names its proofs")
  void everyHelperIsListed() {
    var helpers = new HashSet<String>();
    for (Method m : VarkaRangeAnalysis.class.getDeclaredMethods()) {
      if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic()) {
        helpers.add(m.getName());
      }
    }
    assertEquals(helpers, HELPERS.keySet(), "VarkaRangeAnalysis's public methods, and those "
        + "listed with their proofs in VarkaRangeProofsSuite.HELPERS");
  }

  @Test
  @DisplayName("the day shifts' tests answer yes exactly up to the bounds the proofs state")
  void theDayShiftTestsAnswerAsProved() {
    int reach = 1 << 30;
    int[] ints = {reach, -reach, reach + 1, -reach - 1, Integer.MAX_VALUE, 0, 1};
    IntUnaryOperator literals = slot -> ints[slot];
    var none = VarkaRangeAnalysis.NO_COLUMNS;
    for (int day = 0; day < 4; day++) {
      var shift = new AddDays(new LiteralSlot(day), B);
      assertEquals(day < 2,
          VarkaRangeAnalysis.shiftNeedsNoCheck(shift, true, true, literals, none));
      assertFalse(VarkaRangeAnalysis.shiftNeedsNoCheck(shift, true, false, literals, none));
    }
    for (int offset = 5; offset < 7; offset++) {
      var shift = new AddDays(new LiteralSlot(4), new LiteralSlot(offset));
      assertEquals(offset == 5,
          VarkaRangeAnalysis.shiftNeedsNoCheck(shift, false, false, literals, none));
    }
    long lo = Integer.MIN_VALUE + 11L;
    long hi = Integer.MAX_VALUE - 7L;
    assertTrue(VarkaRangeAnalysis.clearOfDateEnds(new VarkaValueRange.Bounded(lo, hi)));
    assertFalse(VarkaRangeAnalysis.clearOfDateEnds(new VarkaValueRange.Bounded(lo - 1, hi)));
    assertFalse(VarkaRangeAnalysis.clearOfDateEnds(new VarkaValueRange.Bounded(lo, hi + 1)));
  }

  private static Set<Q> answered(VarkaVectorIR tree) {
    var literals = new VarkaRangeAnalysis.Literals(
        slot -> INT_LITS[slot], slot -> OptionalLong.of(LONG_LITS[slot]));
    var answered = EnumSet.noneOf(Q.class);
    for (Q q : Q.values()) {
      var range = VarkaRangeAnalysis.range(
          tree, q.kind, q.policy, literals, VarkaRangeAnalysis.NO_COLUMNS);
      if (range instanceof VarkaValueRange.Bounded) {
        answered.add(q);
      }
    }
    return answered;
  }

  @Test
  @DisplayName("every IR record says what the range analysis claims of it")
  void everyRecordIsListed() {
    var missing = new ArrayList<String>();
    var records = VarkaLaneFuzz.recordNodeTypes();
    for (Class<?> record : records) {
      if (!ARMS.containsKey(record)) {
        missing.add(record.getSimpleName());
      }
    }
    assertTrue(missing.isEmpty(), () -> "no entry in VarkaRangeProofsSuite.ARMS, so nothing "
        + "says what VarkaRangeAnalysis claims of these records or proves it: " + missing);
    var stale = new ArrayList<>(ARMS.keySet());
    stale.removeAll(records);
    assertTrue(stale.isEmpty(), () -> "listed, and no record of the IR: " + stale);
    ARMS.forEach((record, arm) -> {
      assertTrue(!arm.samples().isEmpty(), () -> record.getSimpleName() + " has no sample");
      for (Sample s : arm.samples()) {
        assertTrue(record.isInstance(s.tree()),
            () -> s.tree() + " is no sample of " + record.getSimpleName());
      }
    });
  }

  @Test
  @DisplayName("the analysis answers each sample for exactly the listed queries")
  void theAnalysisClaimsWhatIsListed() {
    var moved = new ArrayList<String>();
    ARMS.forEach((record, arm) -> {
      for (Sample s : arm.samples()) {
        Set<Q> answered = answered(s.tree());
        if (!answered.equals(s.claims())) {
          moved.add(s.tree() + " is answered for " + answered + ", listed for " + s.claims());
        }
      }
    });
    assertTrue(moved.isEmpty(), () -> "VarkaRangeAnalysis's claims moved. A new claim needs a "
        + "proof listed beside the record in VarkaRangeProofsSuite:\n" + String.join("\n", moved));
  }

  @Test
  @DisplayName("the operand range's own rules have their proofs")
  void theOperandRangesRulesAreProven() throws IOException {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
    var gone = new ArrayList<String>();
    missing(home, "VarkaOperandRange", List.of(
        analysis("VarkaOperandRange's shift right: "),
        analysis("VarkaOperandRange's sign mask: "),
        // The floor remainder by a day, over every long; next_day's rule is the analysis's.
        new Proof.Check("long_divide", "and it lies in [0, 86400000000)"),
        analysis("NextDay: the lane's"),
        // The truncating remainder's, against Java's % at the ends of intervals and inside them.
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "what is left of an interval past its whole days has its sign and is under a day"),
        // TruncDate's, over every day of the calendar's cycle.
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "the first days of a period keep the order of the days"),
        // AddMonths's, over the same cycle and by the sums of whole ranges.
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "months added to a day keep the order of the days"),
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "the ends of a range of days moved by a range of months"),
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "the days by which months move a day are within five"),
        // MakeDate's, from the years alone, and a guard's to a part of a day.
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "the dates of a range of years are from the first day of the first to the last of "),
        new Proof.InTest(JAVA_TESTS + "VarkaOperandRangeSuite.java",
            "a guard to a part of a day holds its child's range to its ends")), gone);
    assertEquals(List.of(), gone);
  }

  @Test
  @DisplayName("a claim names its proofs, the others say why there is none, and the proofs exist")
  void theProofsExist() throws IOException {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
    var gone = new ArrayList<String>();
    for (Map.Entry<Class<?>, Arm> e : ARMS.entrySet()) {
      Arm arm = e.getValue();
      boolean answers = arm.samples().stream().anyMatch(sample -> !sample.claims().isEmpty());
      List<Proof> proofs = switch (arm) {
        case Arm.Claims c -> c.proofs();
        case Arm.ClaimsNothing _ -> List.of();
      };
      assertTrue(answers == !proofs.isEmpty(), () -> e.getKey().getSimpleName()
          + (answers ? " is answered for a sample and names no proof"
              : " names proofs and no sample is answered"));
      missing(home, e.getKey().getSimpleName(), proofs, gone);
    }
    for (Map.Entry<String, List<Proof>> e : HELPERS.entrySet()) {
      missing(home, e.getKey(), e.getValue(), gone);
    }
    assertTrue(gone.isEmpty(), () -> "a named proof is not there: " + gone);
  }

  private static void missing(String home, String of, List<Proof> proofs, List<String> gone)
      throws IOException {
    for (Proof proof : proofs) {
      boolean there = switch (proof) {
        case Proof.Check c -> Files.readString(
                Path.of(home, "sql", "varka", "proofs", c.file() + ".smt2"))
            .lines().anyMatch(line -> line.startsWith("(echo \"" + c.label())
                && line.endsWith(": expect unsat\")"));
        case Proof.InTest t -> Files.readString(Path.of(home, t.path())).contains(t.name());
      };
      if (!there) {
        gone.add(of + ": " + proof);
      }
    }
  }
}
