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

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.function.ToLongBiFunction;
import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Chrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TruncLevel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;

/**
 * The range of one operand in one batch: interval arithmetic over the ranges of the batch's
 * columns, one rule a node, built once and evaluated with no allocation, but for the dates of a
 * {@code TruncDate}, of an {@code AddMonths}, of a {@code MakeDate} and of a day's month. {@link
 * #range} is sound: {@code LIVE} has an interval that holds every value of the operand that is not
 * null, {@code EMPTY} means it is null at every row, and {@code UNKNOWN} that a value on the way
 * could leave its lane or a rule cannot answer. So a {@code LIVE} answer was reached by lanes that
 * never wrapped, save inside a remainder or a month's count ({@link #isFloorRest}, {@link
 * #isTruncRest}). A wider interval than the values costs speed, never an answer. A rule is the
 * operation of the same name of {@link VarkaValueRange}; the shift right, the sign mask, the floor
 * remainder, the truncating remainder, {@code TruncDate}, {@code AddMonths}, the days one moves by,
 * the month of a day, {@code NextDay}, {@code MakeDate} and a guard to a part of a day ({@link
 * #holdsPartOfDay}) have their own. Where no column that can make an operand null has a null in the
 * batch, {@code greatest} and {@code least} are of their operands' greater and lesser ends, and a
 * choice on a null test is its taken arm: a literal fallback then adds nothing. An instance owns
 * its stacks, so it belongs to one task.
 */
public final class VarkaOperandRange {

  /** What {@link #range} answers. */
  public enum State {
    LIVE, EMPTY, UNKNOWN
  }

  /** The most operations of a program; a shared subtree counts once for each path to it. */
  public static final int MAX_OPS = 256;

  private static final long MAX_OFFSET = VarkaBatchArgs.MAX_OFFSET_MICROS;
  private static final TruncLevel[] LEVELS = TruncLevel.values();

  private enum Op {
    COLUMN, CONST, NONE, ADD, SUB, MUL, NEG, DIV, SHR, SIGN_AND, HULL, SHIFT, FIT_INT, NEXT_DAY,
    /** The first day of a day's period; the operation's number is the {@link TruncLevel}'s. */
    TRUNC,
    /** A day moved by a count of months, the day first. */
    ADD_MONTHS,
    /** The days by which a count of months moves a day, the day first. */
    DAYS_MOVED,
    /** The month of a day, counted from a literal month ({@link #isMonthCount}). */
    MONTH_COUNT,
    /** A floor remainder by a constant, whatever the dividend. */
    REST,
    /** The remainder of a division that truncates, by a constant. */
    TRUNC_REST,
    /** The days of the years whose dates {@code MakeDate} makes, from the range of its years. */
    YEARS_DAYS,
    /** Two constants, the least value and the greatest. */
    SPAN,
    /** The part of the range between two constants, or all between them where there is none. */
    HOLD,
    /** A field of the clock, whatever the count: from 0 to one less than the number. */
    CLOCK,
    /** The hull of two operands, or their greater ends where neither is null. */
    GREATEST,
    /** As {@link #GREATEST}, the lesser ends. */
    LEAST,
    /** The hull of a null test's arms, or the first where the tested value is never null. */
    PICK_FIRST,
    /** As {@link #PICK_FIRST}, the second. */
    PICK_SECOND
  }

  /** The operand's tree in postfix order. */
  private final Op[] ops;
  /**
   * For each operation its column's slot, its count or number, its first index in {@link #consts},
   * or its index in {@link #tests}.
   */
  private final int[] arg;
  private final long[] consts;
  /** The kernel input slots the program reads, ascending, and each one's lane. */
  private final int[] slots;
  private final LaneType[] lanes;
  /** For each operation that reads the batch's nulls, the slots that must have none. */
  private final int[][] tests;
  /** The two stacks of the evaluation; an entry with {@code lo > hi} is empty. */
  private final long[] lo;
  private final long[] hi;
  private boolean unknown;

  private VarkaOperandRange(Walk walk) {
    this.ops = walk.ops.toArray(Op[]::new);
    this.arg = walk.args.stream().mapToInt(Integer::intValue).toArray();
    this.consts = walk.consts.stream().mapToLong(Long::longValue).toArray();
    this.slots = walk.slots.keySet().stream().mapToInt(Integer::intValue).toArray();
    this.lanes = walk.slots.values().toArray(LaneType[]::new);
    this.tests = walk.tests.toArray(int[][]::new);
    this.lo = new long[walk.deepest];
    this.hi = new long[walk.deepest];
  }

  /**
   * The name of the first node of {@code operand} that has no rule, as {@code Year/INT}, or what
   * else keeps a program from being built; null where {@link #compile} can build one. It reads
   * the shape alone and no literal's value, so every caller of a shape gets one answer.
   */
  public static @Nullable String unsupported(VarkaVectorIR operand) {
    return walk(operand, new Walk(null));
  }

  public static boolean supports(VarkaVectorIR operand) {
    return unsupported(operand) == null;
  }

  /**
   * Whether {@code operand}, which has a range program, joins a branch that reads no column to
   * another one by a hull that no batch narrows: under a condition that is no null test of the
   * other branch, or beside a branch that can be null where no column is, such as a {@code CASE}
   * with no {@code ELSE}. No batch can leave such a literal out, so the range spans from it to the
   * column's values for good. What a condition holds is in no range and counts for nothing.
   */
  public static boolean holdsFixedDefault(VarkaVectorIR operand) {
    var walk = new Walk(null);
    return walk(operand, walk) == null && walk.fixedDefault;
  }

  private static boolean isConstant(VarkaVectorIR node) {
    if (node instanceof NullValue || node instanceof ColumnRef) {
      return false;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (!isConstant(child)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The branch of {@code c} taken where the value its condition tests for null is present, where
   * that branch is the value itself; otherwise null.
   */
  private static @Nullable VarkaVectorIR testedBranch(IfElse c) {
    var cond = c.cond();
    boolean negated = cond instanceof Not;
    if (cond instanceof Not n) {
      cond = n.child();
    }
    VarkaVectorIR tested;
    boolean presentTakesThen;
    if (cond instanceof IsNotNull n) {
      tested = n.child();
      presentTakesThen = !negated;
    } else if (cond instanceof IsNull n) {
      tested = n.child();
      presentTakesThen = negated;
    } else {
      return null;
    }
    VarkaVectorIR branch = presentTakesThen ? c.thenNode() : c.elseNode();
    VarkaVectorIR value = branch;
    while (value instanceof GuardedRange g) {
      value = g.child();
    }
    return value.equals(tested) ? branch : null;
  }

  /** The program of {@code operand}, with the values of its literals. */
  public static VarkaOperandRange compile(VarkaVectorIR operand,
      VarkaRangeAnalysis.Literals literals) {
    var walk = new Walk(Objects.requireNonNull(literals));
    String name = walk(operand, walk);
    if (name != null) {
      throw VarkaErrors.illegalArgument("no range program for the operand: " + name);
    }
    return new VarkaOperandRange(walk);
  }

  /** How many columns the operand reads; column {@code k} is a kernel input slot and a lane. */
  public int columns() {
    return slots.length;
  }

  public int column(int k) {
    return slots[k];
  }

  public LaneType lane(int k) {
    return lanes[k];
  }

  /**
   * The interval of the operand in a batch: for each slot {@link #column} names, {@code live[s]}
   * says whether the column has a value, {@code nulls[s]} whether it has a null, and {@code
   * least[s]} and {@code greatest[s]} hold its range. On {@code LIVE} the two ends go to {@code
   * out}; otherwise it is left as it was.
   */
  public State range(
      boolean[] live, boolean[] nulls, long[] least, long[] greatest, long[] out) {
    unknown = false;
    int top = 0;
    for (int i = 0; i < ops.length; i++) {
      int a = arg[i];
      switch (ops[i]) {
        case COLUMN -> {
          lo[top] = live[a] ? least[a] : Long.MAX_VALUE;
          hi[top++] = live[a] ? greatest[a] : Long.MIN_VALUE;
        }
        case CONST -> {
          lo[top] = consts[a];
          hi[top++] = consts[a];
        }
        case SPAN -> {
          lo[top] = consts[a];
          hi[top++] = consts[a + 1];
        }
        case HOLD -> hold(top - 1, consts[a], consts[a + 1]);
        case NONE -> empty(top++);
        case ADD -> add(--top);
        case SUB -> subtract(--top);
        case MUL -> multiply(--top);
        case SIGN_AND -> signAnd(--top);
        case HULL -> hull(--top);
        case GREATEST -> {
          top--;
          if (noNulls(nulls, a) && !isEmpty(top - 1) && !isEmpty(top)) {
            lo[top - 1] = Math.max(lo[top - 1], lo[top]);
            hi[top - 1] = Math.max(hi[top - 1], hi[top]);
          } else {
            hull(top);
          }
        }
        case LEAST -> {
          top--;
          if (noNulls(nulls, a) && !isEmpty(top - 1) && !isEmpty(top)) {
            lo[top - 1] = Math.min(lo[top - 1], lo[top]);
            hi[top - 1] = Math.min(hi[top - 1], hi[top]);
          } else {
            hull(top);
          }
        }
        case PICK_FIRST -> {
          top--;
          if (!noNulls(nulls, a)) {
            hull(top);
          }
        }
        case PICK_SECOND -> {
          top--;
          if (noNulls(nulls, a)) {
            lo[top - 1] = lo[top];
            hi[top - 1] = hi[top];
          } else {
            hull(top);
          }
        }
        case NEG -> negate(top - 1);
        case DIV -> divide(top - 1, consts[a], consts[a + 1]);
        case SHR -> shiftRight(top - 1, a);
        case SHIFT -> widen(top - 1);
        case FIT_INT -> fitInt(top - 1);
        case NEXT_DAY -> nextDay(top - 1);
        case TRUNC -> firstDays(top - 1, LEVELS[a]);
        case ADD_MONTHS -> addMonths(--top);
        case DAYS_MOVED -> daysMoved(--top);
        case YEARS_DAYS -> yearsDays(top - 1);
        case MONTH_COUNT -> monthCount(top - 1, consts[a], consts[a + 1]);
        case REST -> rest(top - 1, consts[a]);
        case TRUNC_REST -> truncRest(top - 1, consts[a]);
        case CLOCK -> {
          if (!isEmpty(top - 1)) {
            lo[top - 1] = 0;
            hi[top - 1] = a - 1L;
          }
        }
      }
    }
    if (unknown) {
      return State.UNKNOWN;
    }
    if (lo[0] > hi[0]) {
      return State.EMPTY;
    }
    out[0] = lo[0];
    out[1] = hi[0];
    return State.LIVE;
  }

  /** The entries {@code r - 1} and {@code r} as one; an empty one is the identity of both. */
  private void hull(int r) {
    lo[r - 1] = Math.min(lo[r - 1], lo[r]);
    hi[r - 1] = Math.max(hi[r - 1], hi[r]);
  }

  private boolean noNulls(boolean[] nulls, int test) {
    for (int slot : tests[test]) {
      if (nulls[slot]) {
        return false;
      }
    }
    return true;
  }

  private boolean isEmpty(int at) {
    return lo[at] > hi[at];
  }
  private void empty(int at) {
    lo[at] = Long.MAX_VALUE;
    hi[at] = Long.MIN_VALUE;
  }

  /** Whether the operation over {@code r - 1} and {@code r} is over an empty one, and so empty. */
  private boolean strict(int r) {
    boolean none = isEmpty(r - 1) || isEmpty(r);
    if (none) {
      empty(r - 1);
    }
    return none;
  }

  /** A sum overflows where both operands' signs differ from the wrapped sum's. */
  private void add(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long low = lo[l] + lo[r];
    long high = hi[l] + hi[r];
    unknown |= (((lo[l] ^ low) & (lo[r] ^ low)) | ((hi[l] ^ high) & (hi[r] ^ high))) < 0;
    lo[l] = low;
    hi[l] = high;
  }

  private void subtract(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long low = lo[l] - hi[r];
    long high = hi[l] - lo[r];
    // A difference overflows where the operands' signs differ and the result's is not the first's.
    unknown |= (((lo[l] ^ hi[r]) & (lo[l] ^ low)) | ((hi[l] ^ lo[r]) & (hi[l] ^ high))) < 0;
    lo[l] = low;
    hi[l] = high;
  }

  /** The least and the greatest of the four corner products. */
  private void multiply(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long p1 = product(lo[l], lo[r]);
    long p2 = product(lo[l], hi[r]);
    long p3 = product(hi[l], lo[r]);
    long p4 = product(hi[l], hi[r]);
    lo[l] = Math.min(Math.min(p1, p2), Math.min(p3, p4));
    hi[l] = Math.max(Math.max(p1, p2), Math.max(p3, p4));
  }

  private long product(long a, long b) {
    long wrapped = a * b;
    // The full product is a long exactly where its high word is the low word's sign.
    unknown |= Math.multiplyHigh(a, b) != (wrapped >> 63);
    return wrapped;
  }

  private void negate(int at) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= lo[at] == Long.MIN_VALUE;
    long low = -hi[at];
    hi[at] = -lo[at];
    lo[at] = low;
  }

  /**
   * The quotient truncates toward zero, which keeps the order of the dividends, reversed by a
   * negative divisor. It is exact only for a dividend whose magnitude is under {@code bound}.
   */
  private void divide(int at, long divisor, long bound) {
    if (isEmpty(at)) {
      return;
    }
    if (lo[at] <= -bound || hi[at] >= bound) {
      unknown = true;
      return;
    }
    long a = lo[at] / divisor;
    long b = hi[at] / divisor;
    lo[at] = Math.min(a, b);
    hi[at] = Math.max(a, b);
  }

  private void shiftRight(int at, int count) {
    if (isEmpty(at)) {
      return;
    }
    lo[at] >>= count;
    hi[at] >>= count;
  }

  /**
   * {@code s & v} where {@code s} is a shift's result and {@code v} any value: {@code -1 & v} is
   * {@code v} and {@code 0 & v} is 0, so where {@code s} is one of the two the answer is 0 or
   * {@code v}. For any other {@code s} there is no rule.
   */
  private void signAnd(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long x = lo[l];
    long y = hi[l];
    if (x == 0 && y == 0) {
      lo[l] = 0;
      hi[l] = 0;
    } else if (x == -1 && y == -1) {
      lo[l] = lo[r];
      hi[l] = hi[r];
    } else if (x >= -1 && y <= 0) {
      lo[l] = Math.min(0, lo[r]);
      hi[l] = Math.max(0, hi[r]);
    } else {
      unknown = true;
    }
  }

  /** A zone node's answer is its operand moved by an offset of at most 18 hours either way. */
  private void widen(int at) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= lo[at] < Long.MIN_VALUE + MAX_OFFSET || hi[at] > Long.MAX_VALUE - MAX_OFFSET;
    lo[at] -= MAX_OFFSET;
    hi[at] += MAX_OFFSET;
  }

  /** A lane of 32 bits past int32 has wrapped, and a later node could bring it back inside. */
  private void fitInt(int at) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= lo[at] < Integer.MIN_VALUE || hi[at] > Integer.MAX_VALUE;
  }

  /** The day of a given name that comes next is 1 to 7 days on. */
  private void nextDay(int at) {
    if (isEmpty(at)) {
      return;
    }
    lo[at] += VarkaRangeAnalysis.NEXT_DAY_SHIFT.lo();
    hi[at] += VarkaRangeAnalysis.NEXT_DAY_SHIFT.hi();
  }

  /** An earlier day has no later first day, so the ends' first days are the ends. */
  private void firstDays(int at, TruncLevel level) {
    if (isEmpty(at)) {
      return;
    }
    lo[at] = firstDay(lo[at], level);
    hi[at] = firstDay(hi[at], level);
  }

  /** The first day of the period that holds {@code day}, both int32 days since the epoch. */
  private static long firstDay(long day, TruncLevel level) {
    // An end past int32 is unknown already, and could be past a LocalDate too.
    LocalDate date = LocalDate.ofEpochDay(toInt(day));
    LocalDate first = switch (level) {
      case YEAR -> date.withDayOfYear(1);
      case MONTH -> date.withDayOfMonth(1);
      case QUARTER -> date.withDayOfMonth(1).minusMonths((date.getMonthValue() - 1) % 3);
    };
    return first.toEpochDay();
  }

  /**
   * An earlier day moved by as many months is no later, and neither is a day moved by fewer, so
   * the ends are those of the two operands. A day past the end of the month it lands in is held to
   * that end, which makes days equal and never exchanges two.
   */
  private void addMonths(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    lo[l] = plusMonths(lo[l], lo[r]);
    hi[l] = plusMonths(hi[l], hi[r]);
  }

  /**
   * The moved day less the day. The two move together, which the difference of their ranges does
   * not see: over a year of days it would be a year either way. A count of months is as many mean
   * months of 146097 days in 4800, less and plus under 4.4 days for any day of the calendar.
   */
  private void daysMoved(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long first = plusMonths(lo[l], lo[r]);
    long last = plusMonths(hi[l], hi[r]);
    unknown |= first < Integer.MIN_VALUE || last > Integer.MAX_VALUE;
    long least = Math.max(first - hi[l], Math.floorDiv(lo[r] * 146_097, 4800) - 4);
    hi[l] = Math.min(last - lo[l], Math.floorDiv(hi[r] * 146_097, 4800) + 5);
    lo[l] = least;
  }

  /** {@code day} moved by {@code months}, both int32; the answer may be past int32. */
  private static long plusMonths(long day, long months) {
    // An end past int32 is unknown already, and could be past a LocalDate too.
    return LocalDate.ofEpochDay(toInt(day)).plusMonths(toInt(months)).toEpochDay();
  }

  /** Live values that are all outside are null or decline the batch, so any range holds them. */
  private void hold(int at, long least, long most) {
    if (isEmpty(at)) {
      return;
    }
    boolean outside = hi[at] < least || lo[at] > most;
    lo[at] = outside ? least : Math.max(lo[at], least);
    hi[at] = outside ? most : Math.min(hi[at], most);
  }

  /**
   * A date of a year is from its first day to its last, whatever the month and the day. {@code
   * MakeDate} declines a batch with a live year outside its limits, so a batch it answers has its
   * years inside them.
   */
  private void yearsDays(int at) {
    if (isEmpty(at)) {
      return;
    }
    long first = Math.max(lo[at], VarkaChrono.MAKE_DATE_MIN_YEAR);
    long last = Math.min(hi[at], VarkaChrono.MAKE_DATE_MAX_YEAR);
    if (first > last) {
      unknown = true;
      return;
    }
    lo[at] = LocalDate.of((int) first, 1, 1).toEpochDay();
    hi[at] = LocalDate.of((int) last, 12, 31).toEpochDay();
  }

  /** {@code value}, or the end of int32 that it is past. */
  private static int toInt(long value) {
    return Math.clamp(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
  }

  /**
   * {@code year * perYear + (month - origin)} of a day: an earlier day is in no later month, so the
   * ends' counts are the ends. That is so of twelve months a year alone; for another {@code
   * perYear} the range is that of the years with any month beside each. A lane that wraps on the
   * way is right where its count is an int32, the wraps being of 2^32 each.
   */
  private void monthCount(int at, long perYear, long origin) {
    if (isEmpty(at)) {
      return;
    }
    // An end past int32 is unknown already, and could be past a LocalDate too.
    LocalDate first = LocalDate.ofEpochDay(toInt(lo[at]));
    LocalDate last = LocalDate.ofEpochDay(toInt(hi[at]));
    long a = first.getYear() * perYear;
    long b = last.getYear() * perYear;
    boolean months = perYear == 12;
    lo[at] = Math.min(a, b) + (months ? first.getMonthValue() : 1) - origin;
    hi[at] = Math.max(a, b) + (months ? last.getMonthValue() : 12) - origin;
  }

  /** {@code divisor} is 0 where the literals are not those of a floor remainder. */
  private void rest(int at, long divisor) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= divisor == 0;
    lo[at] = 0;
    hi[at] = divisor - 1;
  }

  /**
   * The remainder has the sign of its dividend, whose magnitude it is not past, and is under {@code
   * divisor}, which is 0 where the literals are not those of a division that truncates.
   */
  private void truncRest(int at, long divisor) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= divisor == 0;
    lo[at] = Math.max(Math.min(lo[at], 0), 1 - divisor);
    hi[at] = Math.min(Math.max(hi[at], 0), divisor - 1);
  }

  /**
   * One walk of a tree, which counts the operations and, where it has the literals' values, builds
   * the program. The same walk answers whether a tree has a program, so the two agree.
   */
  private static final class Walk {
    private final @Nullable VarkaRangeAnalysis.Literals literals;
    private final List<Op> ops = new ArrayList<>();
    private final List<Integer> args = new ArrayList<>();
    private final List<Long> consts = new ArrayList<>();
    private final Map<Integer, LaneType> slots = new TreeMap<>();
    private final List<int[]> tests = new ArrayList<>();
    /**
     * For each entry of the stacks the columns whose nulls alone can make it null, or empty where
     * something else can.
     */
    private final List<Optional<BitSet>> sources = new ArrayList<>();
    /** A literal is in a hull that no batch narrows ({@link #holdsFixedDefault}). */
    private boolean fixedDefault;
    private int count;
    private int depth;
    private int deepest;

    Walk(@Nullable VarkaRangeAnalysis.Literals literals) { this.literals = literals; }

    /** Appends an operation that leaves {@code pushed} entries more on the stacks. */
    @Nullable String emit(Op op, int argument, int pushed) {
      if (++count > MAX_OPS) {
        return "more than " + MAX_OPS + " range operations";
      }
      ops.add(op);
      args.add(argument);
      if (pushed > 0) {
        var from = new BitSet();
        if (op == Op.COLUMN) {
          from.set(argument);
        }
        sources.add(op == Op.NONE ? Optional.empty() : Optional.of(from));
      } else if (pushed < 0) {
        Optional<BitSet> right = sources.removeLast();
        Optional<BitSet> left = sources.removeLast();
        sources.add(left.flatMap(l -> right.map(r -> union(l, r))));
      }
      depth += pushed;
      deepest = Math.max(deepest, depth);
      return null;
    }

    /** The entry on top can be null whatever its columns hold. */
    void maybeNull() {
      sources.set(sources.size() - 1, Optional.empty());
    }

    /** The number of a test over the slots of {@code from}. */
    int test(BitSet from) {
      tests.add(from.stream().toArray());
      return tests.size() - 1;
    }

    long value(LiteralSlot slot) {
      var values = Objects.requireNonNull(literals);
      if (slot.laneType() == LaneType.INT) {
        return values.ints().applyAsInt(slot.index());
      }
      OptionalLong v = values.longs().apply(slot.index());
      if (v.isEmpty()) {
        throw VarkaErrors.illegalArgument("no long literal in slot " + slot.index());
      }
      return v.getAsLong();
    }

    @Nullable String constant(long value) {
      consts.add(value);
      return emit(Op.CONST, consts.size() - 1, 1);
    }
  }

  private static String nameOf(VarkaVectorIR node) {
    return node.getClass().getSimpleName() + "/" + node.laneType();
  }

  // An operation's argument is an int, and this one is read back only as an index of LEVELS.
  @SuppressWarnings("EnumOrdinal")
  private static int indexOf(TruncLevel level) {
    return level.ordinal();
  }

  /** Appends the operations of {@code node}, or names what has no rule. */
  private static @Nullable String walk(VarkaVectorIR node, Walk out) {
    LaneType lane = node.laneType();
    if (lane != LaneType.LONG && lane != LaneType.INT) {
      return nameOf(node);
    }
    return switch (node) {
      case ColumnRef c -> {
        out.slots.put(c.ordinal(), lane);
        yield out.emit(Op.COLUMN, c.ordinal(), 1);
      }
      case LiteralSlot s -> out.literals == null
          ? out.emit(Op.CONST, 0, 1) : out.constant(out.value(s));
      case NullValue _ -> out.emit(Op.NONE, 0, 1);
      // A sign extension keeps every value.
      case WidenLane w -> lane == LaneType.LONG && w.child().laneType() == LaneType.INT
          ? walk(w.child(), out) : nameOf(node);
      case NarrowLane n -> lane == LaneType.INT && n.child().laneType() == LaneType.LONG
          ? then(walk(n.child(), out), out, Op.FIT_INT) : nameOf(node);
      // Inside the guard's own ends, which serve alone for a child with no rule, a DECIMAL column.
      case GuardedRange g when holdsPartOfDay(g) -> {
        boolean ruled = supports(g.child());
        String name = ruled ? walk(g.child(), out) : null;
        int at = out.consts.size();
        out.consts.add(g.lo());
        out.consts.add(g.hi());
        if (name == null) {
          name = ruled ? out.emit(Op.HOLD, at, 0) : out.emit(Op.SPAN, at, 1);
        }
        yield ruled && g.mode() != Overflow.NULL ? name : maybeNull(name, out);
      }
      // The child's interval holds the value whatever the guard does with a value outside.
      case GuardedRange g -> {
        String name = walk(g.child(), out);
        if (name == null && g.mode() == Overflow.NULL) {
          out.maybeNull();
        }
        yield name;
      }
      case IntArith n when isFloorRest(n) ->
          remainder(n, Op.REST, VarkaOperandRange::floorRestDivisor, out);
      case IntArith n when isTruncRest(n) ->
          remainder(n, Op.TRUNC_REST, VarkaOperandRange::truncRestDivisor, out);
      case IntArith n when n.op() == IntOp.SUB && n.mode() == Overflow.WRAP
          && n.left() instanceof AddMonths moved && moved.days().equals(n.right()) ->
          fitted(binary(moved.days(), moved.months(), Op.DAYS_MOVED, out), lane, out);
      case IntArith n when isMonthCount(n) -> monthCount(n, out);
      case IntArith n -> {
        Op op = switch (n.op()) {
          case ADD -> Op.ADD;
          case SUB -> Op.SUB;
          case MUL -> Op.MUL;
          case DIV -> null;
        };
        if (op == null) {
          yield nameOf(node);
        }
        String name = binary(n.left(), n.right(), op, out);
        if (name == null && n.mode() == Overflow.NULL) {
          out.maybeNull();
        }
        yield fitted(name, lane, out);
      }
      case IntNeg n -> {
        if (n.abs()) {
          yield nameOf(node);
        }
        String name = then(walk(n.child(), out), out, Op.NEG);
        if (name == null && n.mode() == Overflow.NULL) {
          out.maybeNull();
        }
        yield fitted(name, lane, out);
      }
      case ConstDivide n -> fitted(divided(n, out), lane, out);
      case ClockField n -> {
        String name = walk(n.child(), out);
        yield name != null ? name : out.emit(Op.CLOCK, n.turn().parts, 0);
      }
      case BitOp n -> {
        if (lane == LaneType.LONG && n.op() == BitOpKind.SHR
            && n.right() instanceof LiteralSlot count) {
          String name = walk(n.left(), out);
          if (name != null) {
            yield name;
          }
          // A long lane's shift count is taken in its low six bits.
          yield out.emit(Op.SHR, out.literals == null ? 0 : (int) (out.value(count) & 63), 0);
        }
        if (lane == LaneType.LONG && n.op() == BitOpKind.AND
            && n.left() instanceof BitOp l && l.op() == BitOpKind.SHR) {
          yield binary(n.left(), n.right(), Op.SIGN_AND, out);
        }
        yield nameOf(node);
      }
      // A hull: each of these answers a value of one of its operands, or a null.
      case Greatest n -> extreme(n.left(), n.right(), Op.GREATEST, out);
      case Least n -> extreme(n.left(), n.right(), Op.LEAST, out);
      case IfElse n -> choice(n, out);
      case ToLocal n -> then(walk(n.instant(), out), out, Op.SHIFT);
      case ToInstant n -> then(walk(n.local(), out), out, Op.SHIFT);
      // The kept offset only chooses between two instants, both within 18 hours of the local time.
      case ToInstantKept n -> {
        String name = then(walk(n.local(), out), out, Op.SHIFT);
        if (name == null) {
          out.maybeNull();
        }
        yield name;
      }
      case SubDays n -> fitted(binary(n.days(), n.offset(), Op.SUB, out), lane, out);
      // A weekday that is a column could be null, or no weekday.
      case NextDay n -> n.offset() instanceof LiteralSlot
          ? fitted(then(walk(n.days(), out), out, Op.NEXT_DAY), lane, out) : nameOf(node);
      case TruncDate n -> {
        String name = walk(n.days(), out);
        if (name == null) {
          name = out.emit(Op.TRUNC, indexOf(n.level()), 0);
        }
        yield fitted(name, lane, out);
      }
      case AddMonths n -> fitted(binary(n.days(), n.months(), Op.ADD_MONTHS, out), lane, out);
      // The month and the day move no end, and a null of either makes the date null.
      case MakeDate n -> maybeNull(then(walk(n.year(), out), out, Op.YEARS_DAYS), out);
      // No rule, by the file that holds the record.
      case VarkaLeafNodes.DecimalColumn _, VarkaLeafNodes.DecimalWord _,
          VarkaLeafNodes.DecimalPair _, VarkaLeafNodes.WordConst _ -> nameOf(node);
      case VarkaDateNodes.AddDays _, VarkaDateNodes.DateDiff _, VarkaDateNodes.DayOfWeek _,
          VarkaDateNodes.WeekDay _, VarkaDateNodes.DayOfWeekIso _, VarkaDateNodes.ThursdayOf _,
          VarkaDateNodes.GuardedDay _ -> nameOf(node);
      case Chrono _, VarkaConversionNodes.ConvertLane _,
          VarkaConversionNodes.ReinterpretLane _ -> nameOf(node);
      case VarkaDecimalNodes.WidenDecimal _, VarkaDecimalNodes.InterleaveDecimal _,
          VarkaDecimalNodes.WideMul _, VarkaDecimalNodes.ScaleDown _,
          VarkaDecimalNodes.PairMul _ -> nameOf(node);
      case VarkaDivisionNodes.BoundedDivide _, VarkaDivisionNodes.FloatRemainder _,
          VarkaDivisionNodes.IntDivide _, VarkaDivisionNodes.PairRemainder _,
          VarkaIntNodes.BitCount _, VarkaHashNodes.HashStep _, VarkaHashNodes.CanonicalBits _ ->
          nameOf(node);
      case VarkaMathNodes.MathUnary _, VarkaMathNodes.Fma _, VarkaMathNodes.TableLookup _,
          VarkaMathNodes.MathBinary _, VarkaMathNodes.MathFinish _ -> nameOf(node);
      case VarkaRoundingNodes.RoundToIntegral _, VarkaRoundingNodes.RoundToScale _,
          VarkaRoundingNodes.CanonicalFloat _ -> nameOf(node);
      case VarkaChoiceNodes.CondValue _, VarkaChoiceNodes.BoolOutput _, Cond _ -> nameOf(node);
    };
  }

  /**
   * Whether {@code g} holds its child to a count from zero to at most the microseconds of a day,
   * as the hour, the minute and the seconds of {@code make_timestamp} are held. Such ends keep one
   * wrong value of a batch from widening its range. Those of a wider guard say too little to be
   * asked for: a date's guard spans a long of microseconds.
   */
  private static boolean holdsPartOfDay(GuardedRange g) {
    return g.lo() == 0 && g.hi() <= DateTimeConstants.MICROS_PER_DAY;
  }

  /**
   * Whether {@code n} has the shape of {@code x - floorDiv(x, m) * m} for a constant {@code m =
   * 2^k * odd}, as {@code VarkaNodeCompiler.microsOfDay} builds it. The two operands of the
   * subtraction move together, which interval arithmetic cannot see: over a year it would give a
   * year either way for the time of day. The product wraps on the lowest day and the difference
   * wraps back, so the remainder is right there too.
   */
  private static boolean isFloorRest(IntArith n) {
    return n.laneType() == LaneType.LONG && n.op() == IntOp.SUB && n.mode() == Overflow.WRAP
        && n.right() instanceof IntArith whole
        && whole.op() == IntOp.MUL && whole.mode() == Overflow.WRAP
        && whole.right() instanceof LiteralSlot
        && whole.left() instanceof ConstDivide quotient
        && quotient.child() instanceof IntArith sum
        && sum.op() == IntOp.ADD && sum.mode() == Overflow.WRAP
        && sum.left() instanceof BitOp shifted && shifted.op() == BitOpKind.SHR
        && shifted.right() instanceof LiteralSlot && shifted.left().equals(n.left())
        && sum.right() instanceof BitOp down && down.op() == BitOpKind.AND
        && down.right() instanceof LiteralSlot
        && down.left() instanceof BitOp sign && sign.op() == BitOpKind.SHR
        && sign.right() instanceof LiteralSlot && sign.left().equals(shifted);
  }

  /**
   * The divisor {@code m} of {@code n}, an {@link #isFloorRest} shape, or 0 where its literals are
   * not those of one floor remainder. The shape alone decides that the operand has a program, so
   * other literals get a program that answers unknown.
   */
  private static long floorRestDivisor(IntArith n, Walk out) {
    var whole = (IntArith) n.right();
    var quotient = (ConstDivide) whole.left();
    var sum = (IntArith) quotient.child();
    var shifted = (BitOp) sum.left();
    var down = (BitOp) sum.right();
    var sign = (BitOp) down.left();
    long divisor = out.value((LiteralSlot) whole.right());
    long k = out.value((LiteralSlot) shifted.right());
    long odd = quotient.divisor();
    boolean floors = k > 0 && k < 63 && odd > 0 && odd <= Long.MAX_VALUE >> k
        && divisor == odd << k
        && out.value((LiteralSlot) sign.right()) == 63
        && out.value((LiteralSlot) down.right()) == 1 - odd
        && quotient.dividendBound() >= (1L << (63 - k)) + odd;
    return floors ? divisor : 0;
  }

  /**
   * Whether {@code n} has the shape of {@code year(d) * 12 + (month(d) - origin)}, as {@code
   * time_bucket} by months builds it. The year and the month move together, which interval
   * arithmetic cannot see: it would give a range of days 11 months more at each end.
   */
  private static boolean isMonthCount(IntArith n) {
    return n.op() == IntOp.ADD && n.mode() == Overflow.WRAP
        && n.left() instanceof IntArith years
        && years.op() == IntOp.MUL && years.mode() == Overflow.WRAP
        && years.left() instanceof Year year && years.right() instanceof LiteralSlot
        && n.right() instanceof IntArith months
        && months.op() == IntOp.SUB && months.mode() == Overflow.WRAP
        && months.left() instanceof Month month && months.right() instanceof LiteralSlot
        && month.days().equals(year.days());
  }

  private static @Nullable String monthCount(IntArith n, Walk out) {
    var years = (IntArith) n.left();
    String name = walk(((Year) years.left()).days(), out);
    if (name != null) {
      return name;
    }
    int at = out.consts.size();
    if (out.literals != null) {
      out.consts.add(out.value((LiteralSlot) years.right()));
      out.consts.add(out.value((LiteralSlot) ((IntArith) n.right()).right()));
    }
    return fitted(out.emit(Op.MONTH_COUNT, at, 0), LaneType.INT, out);
  }

  /** The operation {@code op} over the dividend of {@code n}, a remainder by a constant. */
  private static @Nullable String remainder(
      IntArith n, Op op, ToLongBiFunction<IntArith, Walk> divisor, Walk out) {
    String name = walk(n.left(), out);
    if (name != null) {
      return name;
    }
    int at = out.consts.size();
    if (out.literals != null) {
      out.consts.add(divisor.applyAsLong(n, out));
    }
    return out.emit(op, at, 0);
  }

  /**
   * Whether {@code n} has the shape of {@code x - x / m * m}, the division truncating, for {@code m
   * = 2^k * odd}, as the rest of an interval is built over {@code VarkaNodeCompiler.wholeUnitsOf}.
   * As in {@link #isFloorRest} the operands move together: over a column of a year either way
   * interval arithmetic would give two for what is under a day.
   */
  private static boolean isTruncRest(IntArith n) {
    return n.laneType() == LaneType.LONG && n.op() == IntOp.SUB && n.mode() == Overflow.WRAP
        && n.right() instanceof IntArith whole
        && whole.op() == IntOp.MUL && whole.mode() == Overflow.WRAP
        && whole.right() instanceof LiteralSlot
        && whole.left() instanceof ConstDivide quotient
        && quotient.child() instanceof BitOp shifted && shifted.op() == BitOpKind.SHR
        && shifted.right() instanceof LiteralSlot
        && shifted.left() instanceof IntArith sum
        && sum.op() == IntOp.ADD && sum.mode() == Overflow.WRAP && sum.left().equals(n.left())
        && sum.right() instanceof BitOp bias && bias.op() == BitOpKind.AND
        && bias.right() instanceof LiteralSlot
        && bias.left() instanceof BitOp sign && sign.op() == BitOpKind.SHR
        && sign.right() instanceof LiteralSlot && sign.left().equals(n.left());
  }

  /** As {@link #floorRestDivisor}, for an {@link #isTruncRest} shape. */
  private static long truncRestDivisor(IntArith n, Walk out) {
    var whole = (IntArith) n.right();
    var quotient = (ConstDivide) whole.left();
    var shifted = (BitOp) quotient.child();
    var bias = (BitOp) ((IntArith) shifted.left()).right();
    long divisor = out.value((LiteralSlot) whole.right());
    long k = out.value((LiteralSlot) shifted.right());
    long odd = quotient.divisor();
    boolean truncates = k > 0 && k < 63 && odd > 0 && odd <= Long.MAX_VALUE >> k
        && divisor == odd << k
        && out.value((LiteralSlot) ((BitOp) bias.left()).right()) == 63
        && out.value((LiteralSlot) bias.right()) == (1L << k) - 1
        && quotient.dividendBound() > 1L << (63 - k);
    return truncates ? divisor : 0;
  }

  private static BitSet union(BitSet a, BitSet b) {
    var both = (BitSet) a.clone();
    both.or(b);
    return both;
  }

  /** {@code greatest} or {@code least}: the ends of {@code op} where neither operand is null. */
  private static @Nullable String extreme(VarkaVectorIR left, VarkaVectorIR right, Op op,
      Walk out) {
    String name = walk(left, out);
    if (name == null) {
      name = walk(right, out);
    }
    if (name != null) {
      return name;
    }
    Optional<BitSet> r = out.sources.getLast();
    Optional<BitSet> l = out.sources.get(out.sources.size() - 2);
    if (l.isEmpty() || r.isEmpty()) {
      return fixedHull(left, right, out);
    }
    return out.emit(op, out.test(union(l.get(), r.get())), -1);
  }

  /** The hull of the two arms in every batch. */
  private static @Nullable String fixedHull(VarkaVectorIR left, VarkaVectorIR right, Walk out) {
    out.fixedDefault |= isConstant(left) || isConstant(right);
    return out.emit(Op.HULL, 0, -1);
  }

  /** A choice: its arms' hull, or the taken arm of a null test whose value is never null. */
  private static @Nullable String choice(IfElse c, Walk out) {
    String name = walk(c.thenNode(), out);
    if (name == null) {
      name = walk(c.elseNode(), out);
    }
    if (name != null) {
      return name;
    }
    VarkaVectorIR taken = testedBranch(c);
    boolean first = c.thenNode().equals(taken);
    Optional<BitSet> from = taken == null ? Optional.empty()
        : out.sources.get(out.sources.size() - (first ? 2 : 1));
    return from.isEmpty() ? fixedHull(c.thenNode(), c.elseNode(), out)
        : out.emit(first ? Op.PICK_FIRST : Op.PICK_SECOND, out.test(from.get()), -1);
  }

  /** {@code name}, the entry on top able to be null whatever its columns hold. */
  private static @Nullable String maybeNull(@Nullable String name, Walk out) {
    if (name == null) {
      out.maybeNull();
    }
    return name;
  }

  /** {@code op}, which changes the entry on top, after a walk that answered {@code name}. */
  private static @Nullable String then(@Nullable String name, Walk out, Op op) {
    return name != null ? name : out.emit(op, 0, 0);
  }

  /** The two operands' operations and then {@code op}, which replaces the two by one. */
  private static @Nullable String binary(VarkaVectorIR left, VarkaVectorIR right, Op op,
      Walk out) {
    String name = walk(left, out);
    if (name == null) {
      name = walk(right, out);
    }
    return name != null ? name : out.emit(op, 0, -1);
  }

  private static @Nullable String fitted(@Nullable String name, LaneType lane, Walk out) {
    return lane == LaneType.INT ? then(name, out, Op.FIT_INT) : name;
  }

  private static @Nullable String divided(ConstDivide n, Walk out) {
    String name = walk(n.child(), out);
    if (name != null) {
      return name;
    }
    int at = out.consts.size();
    out.consts.add(n.divisor());
    out.consts.add(n.dividendBound());
    return out.emit(Op.DIV, at, 0);
  }
}
