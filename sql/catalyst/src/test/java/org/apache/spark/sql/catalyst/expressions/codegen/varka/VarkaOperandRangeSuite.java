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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaOperandRange.State;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.Bounded;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.Range;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TruncLevel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.catalyst.util.DateTimeUtils$;

/**
 * The rules of {@link VarkaOperandRange}, and their soundness: a value the operand takes outside
 * the interval would give a row a wrong offset that no fallback catches.
 */
@VarkaSuite
public final class VarkaOperandRangeSuite {

  private static final long M = VarkaBatchArgs.MAX_OFFSET_MICROS;
  private static final long DAY = 86_400_000_000L;
  private static final long ODD = 10546875L;

  private static final long[] EDGES = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -(1L << 62),
      Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE, 1L << 62, Long.MAX_VALUE - 1,
      Long.MAX_VALUE};

  private static final ColumnRef A = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef B = new ColumnRef(1, LaneType.LONG);
  private static final ColumnRef C = new ColumnRef(2, LaneType.INT);
  /** The last day whose midnight in microseconds is a long. */
  private static final long LAST_DAY = Long.MAX_VALUE / DAY;

  private static LiteralSlot lit(int slot) {
    return new LiteralSlot(slot, LaneType.LONG);
  }

  /** Every ordered pair of {@link #EDGES}. */
  private static List<long[]> intervals() {
    var all = new ArrayList<long[]>();
    for (long a : EDGES) {
      for (long b : EDGES) {
        if (a <= b) {
          all.add(new long[] {a, b});
        }
      }
    }
    return all;
  }

  private static VarkaOperandRange compile(VarkaVectorIR tree, long... longLits) {
    return VarkaOperandRange.compile(tree, new VarkaRangeAnalysis.Literals(
        i -> (int) longLits[i], i -> OptionalLong.of(longLits[i])));
  }

  /** The columns' ranges are given, null for a column with no live row. */
  private record Answer(State state, long[] ends) {}

  /** As {@link #ask(VarkaOperandRange, boolean[], long[][])}, every column with a null. */
  private static Answer ask(VarkaOperandRange program, long[]... columns) {
    var nulls = new boolean[columns.length];
    Arrays.fill(nulls, true);
    return ask(program, nulls, columns);
  }

  private static Answer ask(VarkaOperandRange program, boolean[] nulls, long[][] columns) {
    var live = new boolean[columns.length];
    var least = new long[columns.length];
    var greatest = new long[columns.length];
    for (int c = 0; c < columns.length; c++) {
      if (columns[c] != null) {
        live[c] = true;
        least[c] = columns[c][0];
        greatest[c] = columns[c][1];
      }
    }
    var out = new long[2];
    State state = program.range(live, nulls, least, greatest, out);
    return new Answer(state, out);
  }

  /** The code's answer for {@code tree} with one literal, for the pins of the proof file. */
  static Range rangeOf(VarkaVectorIR tree, long literal, long[]... columns) {
    Answer got = ask(compile(tree, literal), columns);
    assertEquals(State.LIVE, got.state());
    return VarkaValueRange.of(got.ends()[0], got.ends()[1]);
  }

  private static void assertLattice(Range lattice, Answer got, String what) {
    if (lattice instanceof Bounded b) {
      assertEquals(State.LIVE, got.state(), what);
      assertArrayEquals(new long[] {b.lo(), b.hi()}, got.ends(), what);
    } else {
      assertEquals(State.UNKNOWN, got.state(), what);
    }
  }

  private static long[] iv(long lo, long hi) {
    return new long[] {lo, hi};
  }
  private static void assertLive(long lo, long hi, Answer got) {
    assertEquals(State.LIVE, got.state());
    assertArrayEquals(new long[] {lo, hi}, got.ends());
  }

  @Test
  @DisplayName("each arithmetic rule equals the lattice's operation, and is unknown where it is")
  void arithmeticIsTheLattices() {
    var add = compile(new IntArith(IntOp.ADD, Overflow.WRAP, A, B));
    var sub = compile(new IntArith(IntOp.SUB, Overflow.WRAP, A, B));
    var mul = compile(new IntArith(IntOp.MUL, Overflow.WRAP, A, B));
    var neg = compile(new IntNeg(Overflow.WRAP, A, false));
    for (long[] l : intervals()) {
      Range left = VarkaValueRange.of(l[0], l[1]);
      assertLattice(left.neg(), ask(neg, l), "neg");
      for (long[] r : intervals()) {
        Range right = VarkaValueRange.of(r[0], r[1]);
        assertLattice(left.add(right), ask(add, l, r), "add");
        assertLattice(left.sub(right), ask(sub, l, r), "sub");
        assertLattice(left.mul(right), ask(mul, l, r), "mul");
      }
    }
    long bound = 1L << 52;
    for (long divisor : new long[] {3, ODD, -7}) {
      var div = compile(new ConstDivide(A, divisor, bound));
      var values = new ArrayList<>(intervals());
      values.add(iv(-bound + 1, bound - 1));
      values.add(iv(-bound, 0));
      values.add(iv(0, bound));
      for (long[] l : values) {
        Range lattice = l[0] > -bound && l[1] < bound
            ? VarkaValueRange.of(l[0], l[1]).divideBy(divisor) : VarkaValueRange.UNKNOWN;
        assertLattice(lattice, ask(div, l), "div by " + divisor);
      }
    }
  }

  @Test
  @DisplayName("a shift right by each count answers the two ends shifted, the count in six bits")
  void shiftRightKeepsTheOrder() {
    for (int count = 0; count < 128; count++) {
      var shift = compile(new BitOp(BitOpKind.SHR, A, lit(0)), count);
      for (long[] l : intervals()) {
        assertLive(l[0] >> (count & 63), l[1] >> (count & 63), ask(shift, l));
      }
    }
  }

  /** The floor division by a day as the compiler builds it, with its literals. */
  private static VarkaOperandRange floorByDay() {
    var y = new BitOp(BitOpKind.SHR, A, lit(0));
    var down = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, y, lit(1)), lit(2));
    var tree = new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, y, down), ODD,
        (1L << 50) + ODD);
    return compile(tree, 13, 63, 1 - ODD);
  }

  @Test
  @DisplayName("the floor division by a day is exact at both ends, below, across and above zero")
  void floorDivisionIsExact() {
    var program = floorByDay();
    var random = new Random(688);
    var cases = new ArrayList<long[]>(List.of(iv(-5 * DAY - 1, -DAY), iv(-DAY + 1, -1),
        iv(-DAY, DAY), iv(-1, 0), iv(0, DAY - 1), iv(DAY, 7 * DAY + 3),
        iv(Long.MIN_VALUE, Long.MAX_VALUE)));
    for (int i = 0; i < 2000; i++) {
      long a = random.nextLong() >> random.nextInt(50);
      long b = random.nextLong() >> random.nextInt(50);
      cases.add(iv(Math.min(a, b), Math.max(a, b)));
    }
    for (long[] l : cases) {
      assertLive(Math.floorDiv(l[0], DAY), Math.floorDiv(l[1], DAY), ask(program, l));
    }
  }

  private static IntArith wrapping(IntOp op, VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(op, Overflow.WRAP, left, right);
  }

  /**
   * {@code x - floorDiv(x, DAY) * DAY} as the compiler builds it, over the literals 13, 63, one
   * less the odd part of a day, and a day, from slot {@code at}.
   */
  private static IntArith timeOfDay(VarkaVectorIR x, int at) {
    var y = new BitOp(BitOpKind.SHR, x, lit(at));
    var down = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, y, lit(at + 1)), lit(at + 2));
    return wrapping(IntOp.SUB, x, wrapping(IntOp.MUL,
        new ConstDivide(wrapping(IntOp.ADD, y, down), ODD, (1L << 50) + ODD), lit(at + 3)));
  }

  @Test
  @DisplayName("the time of day of any interval is from 0 to a microsecond less than a day, and a "
      + "cut to a day is at most that much under the low end")
  void timeOfDayIsUnderADay() {
    long[] literals = {13, 63, 1 - ODD, DAY};
    var rest = compile(timeOfDay(A, 0), literals);
    var cut = compile(new IntArith(IntOp.SUB, Overflow.FAIL, A, timeOfDay(A, 0)), literals);
    for (long[] l : intervals()) {
      assertLive(0, DAY - 1, ask(rest, l));
      Answer got = ask(cut, l);
      if (l[0] < Long.MIN_VALUE + DAY - 1) {
        assertEquals(State.UNKNOWN, got.state());
      } else {
        assertLive(l[0] - (DAY - 1), l[1], got);
      }
    }
    assertEquals(State.EMPTY, ask(rest, new long[][] {null}).state());
    // An operand that could have wrapped is unknown, whatever its remainder.
    var wrapped = compile(timeOfDay(wrapping(IntOp.ADD, A, A), 0), literals);
    assertEquals(State.UNKNOWN, ask(wrapped, iv(0, Long.MAX_VALUE)).state());
    // The day of another column is no remainder, and has the ends of the parts.
    var other = compile(wrapping(IntOp.SUB, B, timeOfDay(A, 0).right()), literals);
    assertLive(5 * DAY - 3 * DAY, 9 * DAY, ask(other, iv(0, 3 * DAY), iv(5 * DAY, 9 * DAY)));
  }

  @Test
  @DisplayName("a field of the clock over any interval is from 0 to one less than its number, and "
      + "unknown over an operand that could have wrapped")
  void clockFieldIsUnderItsNumber() {
    for (VarkaClockTurn turn : VarkaClockTurn.values()) {
      int parts = turn == VarkaClockTurn.HOUR ? 24 : 60;
      var field = compile(new ClockField(A, turn));
      for (long[] l : intervals()) {
        assertLive(0, parts - 1, ask(field, l));
      }
      assertEquals(State.EMPTY, ask(field, new long[][] {null}).state());
      var wrapped = compile(new ClockField(wrapping(IntOp.ADD, A, A), turn));
      assertEquals(State.UNKNOWN, ask(wrapped, iv(0, Long.MAX_VALUE)).state());
    }
  }

  @Test
  @DisplayName("the shape of a time of day over other literals has a program, which answers "
      + "unknown")
  void otherLiteralsAreNoRemainder() {
    assertTrue(VarkaOperandRange.supports(timeOfDay(A, 0)));
    for (long[] literals : new long[][] {{12, 63, 1 - ODD, DAY}, {13, 62, 1 - ODD, DAY},
        {13, 63, -ODD, DAY}, {13, 63, 1 - ODD, DAY + 1}, {0, 63, 1 - ODD, ODD},
        {77, 63, 1 - ODD, DAY}}) {
      assertEquals(State.UNKNOWN,
          ask(compile(timeOfDay(A, 0), literals), iv(0, 1)).state(), Arrays.toString(literals));
    }
  }

  /** {@code x - x / DAY * DAY}, truncating, over the literals 63, 8191, 13 and a day. */
  private static IntArith restOfDays(VarkaVectorIR x) {
    var bias = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, lit(0)), lit(1));
    var days = new ConstDivide(
        new BitOp(BitOpKind.SHR, wrapping(IntOp.ADD, x, bias), lit(2)), ODD, (1L << 50) + 1);
    return wrapping(IntOp.SUB, x, wrapping(IntOp.MUL, days, lit(3)));
  }

  @Test
  @DisplayName("what is left of an interval past its whole days has its sign and is under a day, "
      + "and other literals answer unknown")
  void restOfDaysIsUnderADay() {
    long[] literals = {63, 8191, 13, DAY};
    var rest = compile(restOfDays(A), literals);
    var random = new Random(671);
    var cases = new ArrayList<>(intervals());
    cases.addAll(List.of(iv(5, 7), iv(-7, -5), iv(-3, 4), iv(DAY, 2 * DAY), iv(-DAY, 0),
        iv(1 - DAY, DAY - 1)));
    for (long[] l : cases) {
      assertLive(Math.max(Math.min(l[0], 0), 1 - DAY), Math.min(Math.max(l[1], 0), DAY - 1),
          ask(rest, l));
      for (int i = 0; i < 100; i++) {
        long x = i == 0 ? l[0] : i == 1 ? l[1]
            : Math.clamp(random.nextLong() >> random.nextInt(60), l[0], l[1]);
        long left = VarkaReference.mixedValue(restOfDays(A), new long[] {x}, new boolean[1],
            new int[0], literals, null, List.of()).getAsLong();
        assertEquals(x % DAY, left, "of " + x);
      }
    }
    assertEquals(State.EMPTY, ask(rest, new long[][] {null}).state());
    for (long[] other : new long[][] {{62, 8191, 13, DAY}, {63, 8190, 13, DAY},
        {63, 8191, 12, DAY}, {63, 8191, 13, DAY + 1}}) {
      assertEquals(State.UNKNOWN,
          ask(compile(restOfDays(A), other), iv(0, 1)).state(), Arrays.toString(other));
    }
  }

  /** {@code DateTimeUtils}' level of each of the node's. */
  private static final Map<TruncLevel, Integer> LEVELS = Map.of(
      TruncLevel.YEAR, DateTimeUtils$.MODULE$.TRUNC_TO_YEAR(),
      TruncLevel.QUARTER, DateTimeUtils$.MODULE$.TRUNC_TO_QUARTER(),
      TruncLevel.MONTH, DateTimeUtils$.MODULE$.TRUNC_TO_MONTH());

  @Test
  @DisplayName("the first days of a period keep the order of the days, over every day of the "
      + "calendar's cycle of 400 years")
  void firstDaysKeepTheOrder() {
    int cycle = 146_097;
    LEVELS.forEach((level, spark) -> {
      var program = compile(new TruncDate(C, level));
      for (int day = -cycle; day < cycle; day++) {
        int first = DateTimeUtils.truncDate(day, spark);
        int next = DateTimeUtils.truncDate(day + 1, spark);
        assertTrue(first <= next, level + " " + day);
        assertLive(first, next, ask(program, null, null, iv(day, day + 1)));
      }
      // The first day of the least day's period is no int, and the greatest's is.
      assertEquals(State.UNKNOWN, ask(program, null, null, iv(Integer.MIN_VALUE, 0)).state());
      assertLive(0, DateTimeUtils.truncDate(Integer.MAX_VALUE, spark),
          ask(program, null, null, iv(0, Integer.MAX_VALUE)));
      assertEquals(State.EMPTY, ask(program, new long[][] {null, null, null}).state());
    });
  }

  @Test
  @DisplayName("months added to a day keep the order of the days and of the counts, over every day "
      + "of the calendar's cycle of 400 years")
  void monthsKeepTheOrder() {
    int cycle = 146_097;
    var program = compile(new AddMonths(C, new ColumnRef(3, LaneType.INT)));
    for (int months : new int[] {-4800, -25, -13, -12, -2, -1, 0, 1, 2, 11, 12, 13, 25, 4800}) {
      for (int day = -cycle; day < cycle; day++) {
        int moved = DateTimeUtils.dateAddMonths(day, months);
        int dayLater = DateTimeUtils.dateAddMonths(day + 1, months);
        int monthLater = DateTimeUtils.dateAddMonths(day, months + 1);
        assertTrue(moved <= dayLater && moved <= monthLater, day + " plus " + months);
        assertLive(moved, DateTimeUtils.dateAddMonths(day + 1, months + 1),
            ask(program, null, null, iv(day, day + 1), iv(months, months + 1)));
      }
    }
  }

  @Test
  @DisplayName("the ends of a range of days moved by a range of months are the least and greatest "
      + "of all its sums, about the ends of months, and past int32 unknown")
  void monthSumsHaveTheirEndsAtTheCorners() {
    var program = compile(new AddMonths(C, new ColumnRef(3, LaneType.INT)));
    // Days on both sides of the ends of January, of a leap February and of April.
    var days = new ArrayList<Integer>();
    for (String first : List.of("2023-02-01", "2024-02-01", "2024-03-01", "2024-05-01")) {
      int day = (int) LocalDate.parse(first).toEpochDay();
      days.addAll(List.of(day - 3, day - 2, day - 1, day));
    }
    int[] counts = {-13, -12, -2, -1, 0, 1, 2, 12};
    for (int a = 0; a < days.size(); a++) {
      for (int b = a; b < days.size(); b++) {
        for (int m = 0; m < counts.length; m++) {
          for (int n = m; n < counts.length; n++) {
            long least = Long.MAX_VALUE;
            long greatest = Long.MIN_VALUE;
            for (int day = a; day <= b; day++) {
              for (int count = m; count <= n; count++) {
                long moved = DateTimeUtils.dateAddMonths(days.get(day), counts[count]);
                least = Math.min(least, moved);
                greatest = Math.max(greatest, moved);
              }
            }
            assertLive(least, greatest, ask(program, null, null,
                iv(days.get(a), days.get(b)), iv(counts[m], counts[n])));
          }
        }
      }
    }
    long[] int32 = iv(Integer.MIN_VALUE, Integer.MAX_VALUE);
    assertEquals(State.UNKNOWN, ask(program, null, null, int32, iv(0, 1)).state());
    assertLive(int32[0], int32[1], ask(program, null, null, int32, iv(0, 0)));
    assertEquals(State.UNKNOWN, ask(program, null, null, iv(0, 0), int32).state());
    assertEquals(State.EMPTY, ask(program, null, null, int32, null).state());
    assertEquals(State.EMPTY, ask(program, null, null, null, int32).state());
    // Operands that are unknown already are past a LocalDate, and the rule does not throw.
    var wide = compile(new AddMonths(new NarrowLane(A, LaneType.INT),
        new NarrowLane(B, LaneType.INT)));
    long[] whole = iv(Long.MIN_VALUE, Long.MAX_VALUE);
    assertEquals(State.UNKNOWN, ask(wide, whole, whole).state());
  }

  @Test
  @DisplayName("the month of a day keeps the order of the days, over every day of the calendar's "
      + "cycle of 400 years, and with other literals its range is of the years and any month")
  void monthsOfDaysKeepTheOrder() {
    int origin = 1970 * 12 + 1;
    var program = VarkaOperandRange.compile(monthCount(C, C), ints(12, origin));
    var other = VarkaOperandRange.compile(monthCount(C, C), ints(-10, origin));
    int cycle = 146_097;
    for (int day = -cycle; day < cycle; day++) {
      LocalDate date = LocalDate.ofEpochDay(day);
      LocalDate next = date.plusDays(1);
      assertLive(monthOf(date) - origin, monthOf(next) - origin,
          ask(program, null, null, iv(day, day + 1)));
      Answer wide = ask(other, null, null, iv(day, day + 1));
      assertEquals(State.LIVE, wide.state());
      for (LocalDate d : List.of(date, next)) {
        long value = d.getYear() * -10L + d.getMonthValue() - origin;
        assertTrue(value >= wide.ends()[0] && value <= wide.ends()[1], d.toString());
      }
    }
    long[] int32 = iv(Integer.MIN_VALUE, Integer.MAX_VALUE);
    assertLive(monthOf(LocalDate.ofEpochDay(int32[0])) - origin,
        monthOf(LocalDate.ofEpochDay(int32[1])) - origin, ask(program, null, null, int32));
    assertEquals(State.EMPTY, ask(program, new long[][] {null, null, null}).state());
    var past = VarkaOperandRange.compile(monthCount(C, C), ints(Integer.MAX_VALUE, origin));
    assertEquals(State.UNKNOWN, ask(past, null, null, iv(0, 0)).state());
    // The year of one day and the month of another have no rule.
    assertEquals("Year/INT",
        VarkaOperandRange.unsupported(monthCount(C, new ColumnRef(3, LaneType.INT))));
  }

  private static long monthOf(LocalDate date) {
    return date.getYear() * 12L + date.getMonthValue();
  }

  /** {@code year(a) * literal 0 + (month(b) - literal 1)}, on the int lane. */
  private static IntArith monthCount(ColumnRef a, ColumnRef b) {
    return new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.MUL, Overflow.WRAP, new Year(a), new LiteralSlot(0, LaneType.INT)),
        new IntArith(IntOp.SUB, Overflow.WRAP, new Month(b), new LiteralSlot(1, LaneType.INT)));
  }

  private static VarkaRangeAnalysis.Literals ints(int... literals) {
    return new VarkaRangeAnalysis.Literals(i -> literals[i], _ -> OptionalLong.empty());
  }

  @Test
  @DisplayName("an int divided by a constant keeps the order or turns it, and the one quotient "
      + "that is no int32 is unknown")
  void intDivisionTruncates() {
    for (int divisor : new int[] {1, 3, 12, 24_564, -1, -7}) {
      var program = compile(new ConstDivide(C, divisor));
      for (int a : new int[] {-600_001, -13, -1, 0, 5, 1_200_000}) {
        for (int b : new int[] {-13, 0, 11, 12, 1_200_000}) {
          if (a <= b) {
            assertLive(Math.min(a / divisor, b / divisor), Math.max(a / divisor, b / divisor),
                ask(program, null, null, iv(a, b)));
          }
        }
      }
      Answer least = ask(program, null, null, iv(Integer.MIN_VALUE, Integer.MIN_VALUE));
      assertEquals(divisor == -1 ? State.UNKNOWN : State.LIVE, least.state(), divisor + "");
    }
  }

  @Test
  @DisplayName("the days by which months move a day are within five of as many mean months, "
      + "whatever the days' range, for every count of the calendar's cycle")
  void daysMovedByMonths() {
    var program = compile(
        wrapping(IntOp.SUB, new AddMonths(C, new ColumnRef(3, LaneType.INT)), C));
    long[] cycle = iv(-200_000, 200_000);
    for (int months = -4800; months <= 4800; months++) {
      Answer got = ask(program, null, null, cycle, iv(months, months));
      assertEquals(State.LIVE, got.state());
      assertTrue(got.ends()[1] - got.ends()[0] <= 9, months + " months");
      // The first and the last day of every 53rd month, others for each count.
      for (int month = Math.floorMod(months, 53); month < 4800; month += 53) {
        LocalDate first = LocalDate.of(1970, 1, 1).plusMonths(month);
        for (LocalDate date : List.of(first, first.plusMonths(1).minusDays(1))) {
          int day = (int) date.toEpochDay();
          int moved = DateTimeUtils.dateAddMonths(day, months) - day;
          assertTrue(moved >= got.ends()[0] && moved <= got.ends()[1], date + " and " + months);
          // One day's own answer is exact.
          assertLive(moved, moved, ask(program, null, null, iv(day, day), iv(months, months)));
        }
      }
    }
    long[] int32 = iv(Integer.MIN_VALUE, Integer.MAX_VALUE);
    assertEquals(State.UNKNOWN, ask(program, null, null, int32, iv(1, 1)).state());
    assertEquals(State.EMPTY, ask(program, null, null, null, int32).state());
    // The sum of a TIMESTAMP_NTZ and a month: a year of values has a year's range.
    IntArith timeOfDay = timeOfDay(A, 0);
    var day = new NarrowLane(((IntArith) timeOfDay.right()).left(), LaneType.INT);
    var days = wrapping(IntOp.SUB, new AddMonths(day, new LiteralSlot(4, LaneType.INT)), day);
    var sum = compile(wrapping(IntOp.ADD, A,
        wrapping(IntOp.MUL, new WidenLane(days, LaneType.LONG), lit(3))), 13, 63, 1 - ODD, DAY, 1);
    assertLive(26 * DAY + 5, 400 * DAY, ask(sum, iv(5, 365 * DAY)));
  }

  @Test
  @DisplayName("the Monday that begins a day's week is within six days, and past int32 unknown")
  void mondaysAreInTheRange() {
    var seven = new LiteralSlot(0, LaneType.INT);
    var monday = new LiteralSlot(1, LaneType.INT);
    var program = compile(new NextDay(new SubDays(C, seven), monday), 7, 3);
    for (int day = -1000; day < 1000; day++) {
      Answer got = ask(program, null, null, iv(day, day + 10));
      assertLive(day - 6, day + 10, got);
      for (int d = day; d <= day + 10; d++) {
        int first = DateTimeUtils.truncDate(d, DateTimeUtils$.MODULE$.TRUNC_TO_WEEK());
        assertTrue(first >= got.ends()[0] && first <= got.ends()[1], first + " of " + d);
      }
    }
    assertEquals(State.UNKNOWN, ask(program, null, null, iv(Integer.MIN_VALUE + 6, 0)).state());
    assertLive(1, Integer.MAX_VALUE, ask(program, null, null, iv(7, Integer.MAX_VALUE)));
    assertEquals(State.UNKNOWN, ask(compile(new NextDay(C, monday), 7, 3), null, null,
        iv(0, Integer.MAX_VALUE - 6)).state());
  }

  @Test
  @DisplayName("greatest, least and IF take both operands, and an empty one adds nothing")
  void hullsTakeBothOperands() {
    var cond = new Compare(CompareOp.LT, A, B);
    List<VarkaVectorIR> trees =
        List.of(new Greatest(A, B), new Least(A, B), new IfElse(cond, A, B));
    for (VarkaVectorIR tree : trees) {
      var program = compile(tree);
      assertLive(10, 400, ask(program, iv(10, 20), iv(300, 400)));
      assertLive(10, 400, ask(program, iv(300, 400), iv(10, 20)));
      assertLive(10, 20, ask(program, iv(10, 20), null));
      assertLive(300, 400, ask(program, null, iv(300, 400)));
      assertEquals(State.EMPTY, ask(program, new long[][] {null, null}).state());
    }
  }

  @Test
  @DisplayName("with no null in the batch greatest and least take their ends, and a null test its "
      + "taken arm, whatever the fallback's literal")
  void noNullsNarrowsTheHulls() {
    var present = new boolean[] {false, false};
    var one = new boolean[] {false, true};
    long[][] columns = {iv(10, 20), iv(15, 400)};
    var greatest = compile(new Greatest(A, B));
    assertLive(15, 400, ask(greatest, present, columns));
    assertLive(10, 400, ask(greatest, one, columns));
    var least = compile(new Least(A, B));
    assertLive(10, 20, ask(least, present, columns));
    assertLive(10, 400, ask(least, one, columns));
    var first = compile(new IfElse(new IsNotNull(A), A, lit(0)), -1000);
    var second = compile(new IfElse(new IsNull(A), lit(0), A), -1000);
    var negated = compile(new IfElse(new Not(new IsNull(A)), A, lit(0)), -1000);
    for (var program : List.of(first, second, negated)) {
      assertLive(10, 20, ask(program, present, columns));
      assertLive(-1000, 20, ask(program, new boolean[] {true, false}, columns));
    }
    // A test of another value, or of a value that can be null otherwise, stays a hull.
    var other = compile(new IfElse(new IsNotNull(B), A, lit(0)), -1000);
    assertLive(-1000, 20, ask(other, present, columns));
    var nulled = new IntArith(IntOp.ADD, Overflow.NULL, A, B);
    var overNull = compile(new IfElse(new IsNotNull(nulled), nulled, lit(0)), -1000);
    assertLive(-1000, 420, ask(overNull, present, columns));
  }

  @Test
  @DisplayName("a strict node over a column with no live row is empty, whatever its other operand")
  void strictNodesStayEmpty() {
    long[] whole = iv(Long.MIN_VALUE, Long.MAX_VALUE);
    List<VarkaVectorIR> trees = List.of(
        new IntArith(IntOp.ADD, Overflow.WRAP, A, B), new IntArith(IntOp.SUB, Overflow.WRAP, B, A),
        new IntArith(IntOp.MUL, Overflow.WRAP, A, B), new IntNeg(Overflow.WRAP, B, false),
        new BitOp(BitOpKind.SHR, B, lit(0)), new ConstDivide(B, 3, 1000), new ToLocal(B, 0),
        new ToInstant(B, 0, Resolve.EARLIER), new ToInstantKept(B, A, 0),
        new ToLocal(new IntArith(IntOp.ADD, Overflow.WRAP, A, B), 0),
        new IntArith(IntOp.ADD, Overflow.WRAP, A, new NullValue(LaneType.LONG)));
    for (VarkaVectorIR tree : trees) {
      assertEquals(State.EMPTY, ask(compile(tree, 63), whole, null).state(),
          VarkaVectorIR.canonical(tree));
    }
    assertEquals(State.EMPTY, ask(compile(new NullValue(LaneType.LONG))).state());
  }

  @Test
  @DisplayName("an interval that leaves its lane on the way is unknown")
  void laneLeftIsUnknown() {
    var sum = new IntArith(IntOp.ADD, Overflow.WRAP, A, lit(0));
    var past = compile(sum, 1);
    assertEquals(State.UNKNOWN, ask(past, iv(0, Long.MAX_VALUE)).state());
    // A later operation brings the ends back inside, and the answer stays unknown.
    var back = compile(new IntArith(IntOp.SUB, Overflow.WRAP, sum, lit(0)), 1);
    assertEquals(State.UNKNOWN, ask(back, iv(0, Long.MAX_VALUE)).state());
    var product = compile(new IntArith(IntOp.MUL, Overflow.WRAP, A, lit(0)), 1000);
    assertEquals(State.UNKNOWN, ask(product, iv(0, Long.MAX_VALUE / 100)).state());
    var negation = compile(new IntNeg(Overflow.WRAP, A, false));
    assertEquals(State.UNKNOWN, ask(negation, iv(Long.MIN_VALUE, 0)).state());
    var one = new LiteralSlot(0, LaneType.INT);
    var two = new LiteralSlot(1, LaneType.INT);
    var intSum = new IntArith(IntOp.SUB, Overflow.WRAP,
        new IntArith(IntOp.ADD, Overflow.WRAP, one, two), two);
    var wrapped = compile(new WidenLane(intSum, LaneType.LONG), Integer.MAX_VALUE, 10);
    assertEquals(State.UNKNOWN, ask(wrapped).state());
    var narrow = compile(new WidenLane(new NarrowLane(A, LaneType.INT), LaneType.LONG));
    assertEquals(State.UNKNOWN, ask(narrow, iv(0, 1L << 40)).state());
    assertLive(-4, 4, ask(narrow, iv(-4, 4)));
  }

  private static final List<String> ZONES = List.of("Pacific/Kiritimati", "Pacific/Apia",
      "America/Los_Angeles", "Asia/Kathmandu", "Etc/GMT+12");

  @Test
  @DisplayName("a zone node widens its operand by 18 hours, and every zone's answer is inside")
  void zoneNodesWidenByTheGreatestOffset() {
    List<VarkaVectorIR> nodes = List.of(new ToLocal(A, 0),
        new ToInstant(A, 0, Resolve.EARLIER), new ToInstant(A, 0, Resolve.GAP_END),
        new ToInstantKept(A, B, 0));
    var random = new Random(688);
    for (VarkaVectorIR node : nodes) {
      var program = compile(node);
      for (String zone : ZONES) {
        var instants = new long[10000];
        long least = Long.MAX_VALUE;
        long greatest = Long.MIN_VALUE;
        for (int i = 0; i < instants.length; i++) {
          instants[i] = random.nextLong(-2_000_000_000_000_000L, 4_000_000_000_000_000L);
          least = Math.min(least, instants[i]);
          greatest = Math.max(greatest, instants[i]);
        }
        Answer range = ask(program, iv(least, greatest), iv(-M, M));
        assertLive(least - M, greatest + M, range);
        for (int i = 0; i < instants.length; i++) {
          long kept = random.nextLong(-18L * 3600, 18L * 3600) * 1_000_000L;
          // The first two rows are the ends of the operand's range.
          long at = i == 0 ? least : i == 1 ? greatest : instants[i];
          long value = VarkaReference.mixedValue(node, new long[] {at, kept},
              new boolean[2], new int[0], new long[0], null, List.of(zone)).getAsLong();
          assertTrue(value >= range.ends()[0] && value <= range.ends()[1],
              zone + " " + VarkaVectorIR.canonical(node) + " at " + at);
        }
      }
    }
  }

  @Test
  @DisplayName("the range of ts plus a day in a zone is the instants' moved by the day, and wider "
      + "by both conversions")
  void rangeOfTsPlusDay() {
    var local = new ToLocal(A, 0);
    var tree = new ToInstantKept(new IntArith(IntOp.ADD, Overflow.FAIL, local, lit(0)),
        new IntArith(IntOp.SUB, Overflow.WRAP, local, A), 0);
    var random = new Random(690);
    for (long days : new long[] {DAY, -7 * DAY}) {
      var program = compile(tree, days);
      for (String zone : ZONES) {
        long least = random.nextLong(-2_000_000_000_000_000L, 4_000_000_000_000_000L);
        long greatest = least + random.nextLong(400 * DAY);
        Answer range = ask(program, iv(least, greatest));
        assertLive(least + days - 2 * M, greatest + days + 2 * M, range);
        for (int i = 0; i < 1000; i++) {
          long at = i == 0 ? least : i == 1 ? greatest : random.nextLong(least, greatest + 1);
          long value = VarkaReference.mixedValue(tree, new long[] {at}, new boolean[1], new int[0],
              new long[] {days}, null, List.of(zone)).getAsLong();
          assertTrue(value >= range.ends()[0] && value <= range.ends()[1], zone + " at " + at);
        }
      }
    }
  }

  @Test
  @DisplayName("a year of local times moved by a month on the clock is a year, from the first "
      + "moved midnight to the end of the last moved day")
  void rangeOfAYearPlusAMonth() {
    var local = new ToLocal(A, 0);
    IntArith timeOfDay = timeOfDay(local, 0);
    var day = new NarrowLane(((IntArith) timeOfDay.right()).left(), LaneType.INT);
    var moved = new AddMonths(day, new LiteralSlot(4, LaneType.INT));
    var program = compile(wrapping(IntOp.ADD,
        wrapping(IntOp.MUL, new WidenLane(moved, LaneType.LONG), lit(3)), timeOfDay),
        13, 63, 1 - ODD, DAY, 1);
    long first = LocalDate.parse("2023-12-31").toEpochDay() * DAY + 5;
    long last = first + 365 * DAY;
    // The ends less and plus 18 hours are on 30 December of either year.
    assertLive(LocalDate.parse("2024-01-30").toEpochDay() * DAY,
        LocalDate.parse("2025-01-31").toEpochDay() * DAY - 1, ask(program, iv(first, last)));
  }

  /** A change of America/Los_Angeles, in microseconds. */
  private static final long CHANGE = 1_730_624_400_000_000L;

  private static long draw(Random random, int regime) {
    return switch (regime) {
      case 0 -> random.nextLong(-2000, 2001);
      case 1 -> CHANGE + random.nextLong(-2 * DAY, 2 * DAY);
      default -> random.nextBoolean()
          ? Long.MIN_VALUE + random.nextLong(3 * M)
          : Long.MAX_VALUE - random.nextLong(3 * M);
    };
  }

  /** A value of the int column: small, a day of a recent year, or near an end of an int. */
  private static long drawDay(Random random, int regime) {
    return switch (regime) {
      case 0 -> random.nextLong(-2000, 2001);
      case 1 -> CHANGE / DAY + random.nextLong(-30, 31);
      default -> random.nextBoolean()
          ? Integer.MIN_VALUE + random.nextLong(3) : Integer.MAX_VALUE - random.nextLong(3);
    };
  }

  /** One random tree over two long columns, an int one and long literals, which it appends to. */
  private static final class Trees {
    private final Random random;
    private final List<Long> literals = new ArrayList<>();

    Trees(Random random) {
      this.random = random;
    }

    private LiteralSlot literal(long value) {
      literals.add(value);
      return lit(literals.size() - 1);
    }

    private VarkaVectorIR leaf() {
      return switch (random.nextInt(10)) {
        case 0, 1, 2 -> A;
        case 3, 4, 5 -> B;
        // A date column, widened, and its midnight.
        case 8 -> new WidenLane(C, LaneType.LONG);
        case 9 -> new IntArith(IntOp.MUL, Overflow.WRAP,
            new GuardedRange(new WidenLane(C, LaneType.LONG), -LAST_DAY, LAST_DAY),
            literal(DAY));
        case 6 -> literal(draw(random, random.nextInt(3)));
        default -> literal(random.nextLong(-5, 6));
      };
    }

    private Overflow mode() {
      return Overflow.values()[random.nextInt(Overflow.values().length)];
    }

    private Overflow checked() {
      return random.nextBoolean() ? Overflow.FAIL : Overflow.NULL;
    }

    VarkaVectorIR tree(int depth) {
      if (depth == 0 || random.nextInt(4) == 0) {
        return leaf();
      }
      int d = depth - 1;
      return switch (random.nextInt(20)) {
        case 0 -> new IntArith(IntOp.ADD, mode(), tree(d), tree(d));
        case 1 -> new IntArith(IntOp.SUB, mode(), tree(d), tree(d));
        // The reference has no checked long multiply.
        case 2 -> new IntArith(IntOp.MUL, Overflow.WRAP, tree(d), tree(d));
        case 3 -> new IntNeg(mode(), tree(d), false);
        case 4 -> new Greatest(tree(d), tree(d));
        case 5 -> new Least(tree(d), tree(d));
        case 6 -> new IfElse(new Compare(CompareOp.LT, leaf(), leaf()), tree(d), tree(d));
        case 7 -> {
          long bound = draw(random, random.nextInt(2));
          yield new GuardedRange(tree(d), bound - DAY, bound + DAY, checked());
        }
        case 8 -> new WidenLane(new NarrowLane(tree(d), LaneType.INT), LaneType.LONG);
        case 9 -> new BitOp(BitOpKind.SHR, tree(d), literal(random.nextInt(70)));
        case 10 -> {
          var shifted = new BitOp(BitOpKind.SHR, tree(d),
              literal(random.nextBoolean() ? 63 : random.nextInt(64)));
          yield new BitOp(BitOpKind.AND, shifted, tree(d));
        }
        case 11 -> new ConstDivide(tree(d), random.nextBoolean() ? ODD : -7, 1L << 52);
        case 12 -> new ToLocal(tree(d), 0);
        case 13 -> new ToInstant(tree(d), 0,
            random.nextBoolean() ? Resolve.EARLIER : Resolve.GAP_END);
        case 14 -> new ToInstantKept(tree(d), leaf(), 0);
        case 15 -> {
          VarkaVectorIR x = random.nextBoolean() ? A : B;
          yield new IfElse(new IsNotNull(x), x, tree(d));
        }
        case 16 -> {
          VarkaVectorIR x = random.nextBoolean() ? A : B;
          yield new IfElse(new IsNull(x), tree(d), x);
        }
        case 17 -> {
          int at = literals.size();
          literals.addAll(List.of(13L, 63L, 1 - ODD, DAY));
          yield timeOfDay(tree(d), at);
        }
        // Held to a part of a day; a FAIL guard would decline what the reference answers. Without
        // the guard a child with no rule leaves the tree with none, and the draw is skipped: the
        // guard would answer for a child whose value the reference may not reach.
        case 18 -> {
          var child = tree(d);
          yield VarkaOperandRange.supports(child)
              ? new GuardedRange(child, 0, random.nextLong(DAY + 1), Overflow.NULL) : child;
        }
        default -> {
          var y = new BitOp(BitOpKind.SHR, tree(d), literal(13));
          var down = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, y, literal(63)),
              literal(1 - ODD));
          yield new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, y, down), ODD,
              (1L << 50) + ODD);
        }
      };
    }
  }

  @Test
  @DisplayName("every value of a random tree over random columns is inside its interval")
  void randomTreesAreSound() {
    long seed = Long.getLong("varka.fuzz.seed", 688L);
    var random = new Random(seed);
    int draws = 2000;
    int rows = 64;
    int live = 0;
    for (int draw = 0; draw < draws; draw++) {
      var trees = new Trees(random);
      VarkaVectorIR tree = trees.tree(4);
      var values = new long[rows][3];
      var nulls = new boolean[rows][3];
      var columns = new long[3][];
      for (int c = 0; c < 3; c++) {
        int regime = random.nextInt(3);
        int nullness = random.nextInt(3);
        long least = Long.MAX_VALUE;
        long greatest = Long.MIN_VALUE;
        for (int r = 0; r < rows; r++) {
          values[r][c] = c < 2 ? draw(random, regime) : drawDay(random, regime);
          nulls[r][c] = nullness == 2 || (nullness == 1 && random.nextInt(3) == 0);
          if (!nulls[r][c]) {
            least = Math.min(least, values[r][c]);
            greatest = Math.max(greatest, values[r][c]);
          }
        }
        columns[c] = least <= greatest ? iv(least, greatest) : null;
      }
      long[] longLits = trees.literals.stream().mapToLong(Long::longValue).toArray();
      var literals = new VarkaRangeAnalysis.Literals(
          i -> 0, i -> OptionalLong.of(longLits[i]));
      if (!VarkaOperandRange.supports(tree)) {
        continue;
      }
      var hasNull = new boolean[nulls[0].length];
      for (int r = 0; r < rows; r++) {
        for (int c = 0; c < hasNull.length; c++) {
          hasNull[c] |= nulls[r][c];
        }
      }
      Answer got = ask(VarkaOperandRange.compile(tree, literals), hasNull, columns);
      if (got.state() == State.UNKNOWN) {
        continue;
      }
      live += got.state() == State.LIVE ? 1 : 0;
      for (int r = 0; r < rows; r++) {
        OptionalLong value = VarkaReference.mixedValue(tree, values[r], nulls[r], new int[0],
            longLits, null, List.of("America/Los_Angeles"));
        if (value.isPresent()) {
          long v = value.getAsLong();
          assertTrue(got.state() == State.LIVE && v >= got.ends()[0] && v <= got.ends()[1],
              "seed " + seed + " draw " + draw + " row " + r + ": " + v + " outside "
                  + got.state() + " [" + got.ends()[0] + ", " + got.ends()[1] + "] of "
                  + VarkaVectorIR.canonical(tree) + " over literals " + trees.literals);
        }
      }
    }
    assertTrue(live >= draws / 10, live + " live of " + draws + ", seed " + seed);
  }

  @Test
  @DisplayName("the midnight of a date column is exact at both ends, and unknown past a long")
  void midnightOfADate() {
    var midnight = compile(new IntArith(IntOp.MUL, Overflow.WRAP,
        new GuardedRange(new WidenLane(C, LaneType.LONG), -LAST_DAY, LAST_DAY), lit(0)), DAY);
    assertLive(-719_162 * DAY, 20_000 * DAY, ask(midnight, null, null, iv(-719_162, 20_000)));
    assertEquals(State.UNKNOWN, ask(midnight, null, null, iv(0, LAST_DAY + 1)).state());
  }

  @Test
  @DisplayName("the dates of a range of years are from the first day of the first to the last of "
      + "the last, whatever the months and the days, and can be null where no year is")
  void datesMadeOfYears() {
    var month = new ColumnRef(3, LaneType.INT);
    var day = new ColumnRef(4, LaneType.INT);
    for (boolean failOnError : new boolean[] {true, false}) {
      var dates = new MakeDate(C, month, day, failOnError);
      var program = compile(dates);
      assertEquals(1, program.columns());
      assertLive(LocalDate.parse("2023-01-01").toEpochDay(),
          LocalDate.parse("2024-12-31").toEpochDay(), ask(program, null, null, iv(2023, 2024)));
      long last = LocalDate.of(VarkaChrono.MAKE_DATE_MAX_YEAR, 12, 31).toEpochDay();
      assertLive(0, last, ask(program, null, null, iv(1970, Integer.MAX_VALUE)));
      assertLive(LocalDate.of(VarkaChrono.MAKE_DATE_MIN_YEAR, 1, 1).toEpochDay(), -1,
          ask(program, null, null, iv(Integer.MIN_VALUE, 1969)));
      assertEquals(State.UNKNOWN, ask(program, null, null,
          iv(VarkaChrono.MAKE_DATE_MAX_YEAR + 1, Integer.MAX_VALUE)).state());
      assertEquals(State.EMPTY, ask(program, null, null, null).state());
      // No year is null and a month may be, so the literal is in the range of the greatest.
      var greatest = compile(new Greatest(dates, new LiteralSlot(0, LaneType.INT)), -5);
      assertLive(-5, LocalDate.parse("2023-12-31").toEpochDay(),
          ask(greatest, new boolean[3], new long[][] {null, null, iv(2023, 2023)}));
    }
  }

  @Test
  @DisplayName("a guard to a part of a day holds its child's range to its ends, and answers with "
      + "them over a decimal column, and a wider one has its child's range")
  void guardsToAPartOfADay() {
    var seconds = new DecimalColumn(0, LaneType.LONG, 16);
    for (Overflow mode : List.of(Overflow.FAIL, Overflow.NULL)) {
      var program = compile(new GuardedRange(seconds, 0, 60_000_000, mode));
      assertEquals(0, program.columns());
      assertLive(0, 60_000_000, ask(program));
      var held = compile(new GuardedRange(A, 0, DAY, mode));
      assertLive(0, 5, ask(held, iv(-5, 5)));
      assertLive(7, DAY, ask(held, iv(7, Long.MAX_VALUE)));
      assertLive(0, DAY, ask(held, iv(-9, -5)));
      assertEquals(State.EMPTY, ask(held, new long[][] {null}).state());
      assertLive(-5, 5, ask(compile(new GuardedRange(A, 0, DAY + 1, mode)), iv(-5, 5)));
      assertLive(-5, 5, ask(compile(new GuardedRange(A, -1, DAY, mode)), iv(-5, 5)));
      assertEquals("DecimalColumn/LONG",
          VarkaOperandRange.unsupported(new GuardedRange(seconds, 0, DAY + 1, mode)));
      // A guard that fails has the nulls of its column alone, so a batch with none drops the
      // literal; one that nulls can make more.
      var greatest = new Greatest(new GuardedRange(A, 0, 20, mode), lit(0));
      assertEquals(mode == Overflow.NULL, VarkaOperandRange.holdsFixedDefault(greatest));
      assertLive(mode == Overflow.NULL ? -15 : 10, 20,
          ask(compile(greatest, -15), new boolean[1], new long[][] {iv(10, 20)}));
    }
  }

  @Test
  @DisplayName("an int column's ends are widened, not wrapped")
  void intColumnEndsAreWidened() {
    var widened = compile(new IntArith(IntOp.ADD, Overflow.WRAP,
        new WidenLane(C, LaneType.LONG), lit(0)), 1);
    assertLive(Integer.MIN_VALUE + 1L, Integer.MAX_VALUE + 1L,
        ask(widened, null, null, iv(Integer.MIN_VALUE, Integer.MAX_VALUE)));
  }

  @Test
  @DisplayName("a node with no rule is named, and a tree past the operation cap is refused")
  void nodesWithNoRuleAreNamed() {
    var xor = new BitOp(BitOpKind.XOR, A, B);
    var cases = Map.<VarkaVectorIR, String>of(
        xor, "BitOp/LONG",
        new IntArith(IntOp.ADD, Overflow.WRAP, A, xor), "BitOp/LONG",
        new Year(new ColumnRef(0, LaneType.INT)), "Year/INT",
        new NextDay(C, new ColumnRef(3, LaneType.INT)), "NextDay/INT",
        new IntNeg(Overflow.WRAP, A, true), "IntNeg/LONG",
        new BitOp(BitOpKind.SHR, A, B), "BitOp/LONG",
        new BitOp(BitOpKind.AND, A, B), "BitOp/LONG");
    cases.forEach((tree, name) -> {
      assertEquals(name, VarkaOperandRange.unsupported(tree));
      assertFalse(VarkaOperandRange.supports(tree));
      var thrown = assertThrows(IllegalArgumentException.class, () -> compile(tree));
      assertTrue(thrown.getMessage().contains(name), thrown.getMessage());
    });
    String past = "more than 256 range operations";
    VarkaVectorIR chain = A;
    for (int i = 0; i < 300; i++) {
      chain = new IntArith(IntOp.ADD, Overflow.WRAP, chain, B);
    }
    assertEquals(past, VarkaOperandRange.unsupported(chain));
    // A shared subtree counts once a path: 2^60 paths, refused at the cap.
    VarkaVectorIR shared = A;
    for (int i = 0; i < 60; i++) {
      shared = new Greatest(shared, shared);
    }
    assertEquals(past, VarkaOperandRange.unsupported(shared));
  }

  @Test
  @DisplayName("an evaluation allocates nothing")
  void evaluationAllocatesNothing() {
    var program = floorByDay();
    var live = new boolean[] {true};
    var nulls = new boolean[] {false};
    var least = new long[] {-3 * DAY};
    var greatest = new long[] {5 * DAY};
    var out = new long[2];
    for (int i = 0; i < 20_000; i++) {
      program.range(live, nulls, least, greatest, out);
    }
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long id = Thread.currentThread().threadId();
    int calls = 100_000;
    long before = threads.getThreadAllocatedBytes(id);
    for (int i = 0; i < calls; i++) {
      program.range(live, nulls, least, greatest, out);
    }
    long allocated = threads.getThreadAllocatedBytes(id) - before;
    assertTrue(allocated < calls, allocated + " bytes over " + calls + " calls");
    assertArrayEquals(new long[] {-3, 5}, out);
  }
}
