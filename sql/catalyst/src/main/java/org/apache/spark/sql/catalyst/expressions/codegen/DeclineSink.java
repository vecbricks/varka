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
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

import scala.collection.immutable.Seq;
import scala.runtime.AbstractPartialFunction;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.IntervalFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * Collects why a projection entry declined, and the side tables a compile appends to, for the
 * classifier that owns one per query.
 *
 * <p>Only the first note of an entry is kept: the recursion compiles children before the node
 * that contains them, so the first reason is the innermost one, which names the construct that
 * actually cannot be lowered. {@link #take} returns it and clears the sink for the next entry.
 *
 * <p>The input bounds are the range facts the compile relied on: child ordinal {@code ordinal}
 * must lie in {@code [lo, hi]} for the entry being compiled. They follow the tables' rollback
 * discipline - {@link #boundsMark} before an entry, {@link #truncateBounds} when the entry
 * declines - and {@link #inputBounds} reports the survivors in kernel-input terms. A date
 * column's bound is the exception: the entry's compile ends by turning it into a guard in the
 * kernel ({@link #guardDayColumns}), and it never reaches {@link #inputBounds}.
 *
 * <p>The long literal table lives here rather than beside the int one in every signature because
 * every compile arm already carries the sink, and because it is the second half of one table
 * rather than a second table: a kernel driven at the int lane reads only the int slots, and one
 * driven at the long lane the long slots and, where it converts between lanes, the int ones too
 * (VARKA-28), each lane's slots indexing its own table. It follows the bounds' rollback
 * discipline - a mark before an entry, a truncate when the entry declines. The time zones the
 * entries name are a table here too, under the same discipline.
 *
 * <p>The recursion works on bound expressions, whose {@code BoundReference}s render as
 * {@code input[1, int, true]}; the child's attributes go back in before the text is kept, so a
 * reason reads in the query's own column names.
 *
 * <p>It also carries the compile options the arms read - {@code rangeSets}, the two fault
 * injectors, {@link #floatingFault} and {@link #intervalFault}, and the options a math port is
 * chosen and budgeted under, {@link #options} - for the same reason as the long
 * table: every arm already has the sink in hand. A fault travels this way rather than as a
 * JVM-wide static, so a compile under one keys apart from a clean compile and no other compile
 * in the process sees it (VARKA-548); and, for the same reason, the families the session has
 * switched off and the families the accepted entries used (VARKA-318), the latter under the
 * bounds' rollback discipline so that a declining entry's families are not reported for the
 * kernel.
 */
final class DeclineSink {

  /** The longest rendering of an expression a decline keeps. */
  private static final int SHOWN_MAX = 80;

  /**
   * A noted range fact: the input {@code key} names lies in {@code [lo, hi]}. The key is a child
   * ordinal, or, where {@code slot} is set, the input's slot in the compile's input table - what
   * an IR {@code ColumnRef} carries, so a fact the range analysis reports needs no table to note.
   */
  private record Bound(int key, boolean slot, int lo, int hi) {
  }

  private final Seq<Attribute> childOutput;
  private final VarkaEmitOptions options;
  private final boolean rangeSets;
  private final FloatingFault floatingFault;
  private final IntervalFault intervalFault;
  private final Set<VarkaFamily> familiesOff;
  private final boolean declinesTwoLaneChecks;
  private final boolean decimalRemainderTwoLane;
  private final List<VarkaFamily> used = new ArrayList<>();
  private final List<Bound> bounds = new ArrayList<>();
  private final LinkedHashMap<Long, Integer> longLiterals = new LinkedHashMap<>();
  /** The ids of the time zones the entries name, each at the index its nodes hold. */
  private final List<String> zones = new ArrayList<>();
  /** The conditions of the choices that the open decimal call compiled; see below. */
  private final IdentityHashMap<Expression, VarkaVectorIR.Cond> decimalConditions =
      new IdentityHashMap<>();
  private int decimalDepth;
  private boolean decimalProbe;
  private VarkaDecline first;

  /**
   * How many calendar consumers (a field, {@code last_day}, the week of the year) are compiling
   * the child they sit above. Such a consumer re-arms the guards below it, so a node that asks
   * the range analysis a question under it is answered with the guards armed.
   */
  private int calendarDepth;

  DeclineSink(Seq<Attribute> childOutput, VarkaEmitOptions options) {
    this(childOutput, options, Set.of());
  }

  DeclineSink(Seq<Attribute> childOutput, VarkaEmitOptions options,
      Set<VarkaFamily> familiesOff) {
    this(childOutput, options, new VarkaAdmission(familiesOff, false));
  }

  /**
   * A projection's sink under the session's admission settings: its families off, and whether a
   * checked {@code BIGINT} operation, the measured day-time interval arithmetic, the forms of
   * VARKA-710 (a day-time interval divided by a literal whose reciprocal's denominator is not a
   * power of two, {@code make_timestamp_ntz} over a date that is not a literal), a timestamp of
   * any type cast to a {@code TIME} below microsecond precision (VARKA-709) and a day-time
   * interval cast to {@code BIGINT} at a sub-day end field (VARKA-729), and the forms
   * of VARKA-798 ({@code signum} of a {@code DOUBLE}, a range guard on a {@code DOUBLE} lane: the
   * ANSI cast of a {@code DOUBLE} to {@code INT}, a year-month interval multiplied by a
   * {@code DOUBLE}, and at emit level 3 a day-time interval divided by one) decline on a host
   * whose 64-bit species have two lanes ({@link #declinesTwoLaneChecks}).
   */
  DeclineSink(Seq<Attribute> childOutput, VarkaEmitOptions options, VarkaAdmission admission) {
    this.childOutput = childOutput;
    this.options = options;
    this.rangeSets = options.rangeSets();
    this.floatingFault = options.floatingFault();
    this.intervalFault = options.intervalFault();
    this.familiesOff = Set.copyOf(admission.familiesOff());
    this.declinesTwoLaneChecks = admission.declineTwoLaneConditions();
    this.decimalRemainderTwoLane = options.decimalRemainderTwoLane();
  }

  boolean rangeSets() {
    return rangeSets;
  }

  /**
   * The options the compile runs under: the math compiler reads a ported function's,
   * {@code pow}'s or {@code atan2}'s {@code mathPort*} flag and checks the port's tree against
   * the budgets they set.
   */
  VarkaEmitOptions options() {
    return options;
  }

  /** The floating arithmetic's fault injector the compile runs under (VARKA-548). */
  FloatingFault floatingFault() {
    return floatingFault;
  }

  /** The day-time interval lowerings' fault injector the compile runs under (VARKA-548). */
  IntervalFault intervalFault() {
    return intervalFault;
  }

  /**
   * Whether a checked {@code BIGINT} operation - one that raises or nulls on overflow - and the
   * checked day-time interval arithmetic measured slower there (VARKA-612) decline, with the forms
   * of VARKA-710 (a day-time interval divided by a literal whose reciprocal's denominator is not a
   * power of two, {@code make_timestamp_ntz} over a date that is not a literal), a timestamp
   * of any type cast to a {@code TIME} below microsecond precision (VARKA-709) and a day-time
   * interval cast to {@code BIGINT} at a sub-day end field (VARKA-729), and the forms of VARKA-798
   * ({@code signum} of a {@code DOUBLE}, the ANSI cast of a {@code DOUBLE} to {@code INT}, {@code
   * ym * x}, and {@code dt / x} and {@code dt * x} at emit level 3) and of VARKA-796 ({@code
   * floor} and {@code ceil} of a floating value to {@code BIGINT}, the ANSI cast of a {@code
   * DOUBLE} to {@code BIGINT}, {@code time_from_seconds} of a floating value) and of row 30 (a
   * {@code BIGINT} division by a value, and by a literal whose form guards its dividend or
   * converts it without AVX512DQ) and of row 667
   * ({@code timestamp_seconds} of a {@code BIGINT} or a floating value, {@code timestamp_millis}
   * of a {@code BIGINT}, {@code unix_seconds} and {@code unix_millis}) and of row 669 (a {@code
   * TIMESTAMP} cast to an integral type, a {@code BIGINT}, {@code DOUBLE} or {@code FLOAT} cast to
   * {@code TIMESTAMP}) and, without AVX512DQ, {@code extract(SECOND)} of a microsecond timestamp
   * and, with {@code clockTurns} off, {@code minute} and {@code second} in a zone of one offset
   * other than zero, or in any where the long division keeps its mask (VARKA-699), and the date,
   * time and interval forms of {@link VarkaTwoLaneForms}, {@code factorial}, {@code asinh},
   * {@code acosh}, the logarithms, {@code rint}, a rounding of a {@code DOUBLE} or a
   * {@code BIGINT}, the casts of {@code VarkaTwoLaneMathSuite} and a remainder of two floating
   * values (VARKA-689), on an x86 host whose
   * 64-bit species have two lanes or fewer (VARKA-104, the setting row 503 keys its filter refusal
   * on).
   * A check's overflow test is a long-lane mask, which C2 does not lower there, so the kernel
   * would run the Vector API's Java fallback; a wrapping operation, a check the range lattice took
   * off and the bit operations make no such mask and stay fused.
   */
  boolean declinesTwoLaneChecks() {
    return declinesTwoLaneChecks;
  }

  /**
   * Whether the session resolved that its host runs every 64-bit mask as the Vector API's Java
   * fallback, x86 at two 64-bit lanes or fewer ({@code VarkaKernelPlan.twoLaneMasksFallBack}),
   * the reading {@link #declinesTwoLaneChecks} keys on. The session's setting, whose default is
   * the host's fact, may override it. A math port's blends are such masks, so the compiler
   * keeps a function's per-lane call there (VARKA-636). The same admission travels with the plan
   * to every compile of it, so each builds the same form.
   */
  boolean twoLaneMasksFallBack() {
    return declinesTwoLaneChecks;
  }

  /**
   * Whether the remainder of two 128-bit decimal columns as an output root is admitted where
   * {@link #declinesTwoLaneChecks} holds: the emitter then writes it outside the lane-group loop
   * ({@code VarkaEmitOptions.decimalRemainderTwoLane}, VARKA-604).
   */
  boolean decimalRemainderTwoLane() {
    return decimalRemainderTwoLane;
  }

  /** Whether the session has switched {@code family} off. */
  boolean off(VarkaFamily family) {
    return familiesOff.contains(family);
  }

  /** Notes that the entry being compiled lowered a node of {@code family}. */
  void used(VarkaFamily family) {
    used.add(family);
  }

  int usedMark() {
    return used.size();
  }

  /** Whether the entry compiled since {@code mark} lowered a node of {@code family}. */
  boolean usedSince(int mark, VarkaFamily family) {
    return used.subList(mark, used.size()).contains(family);
  }

  /** Drops the families noted since {@code mark} - a declining entry's. */
  void truncateUsed(int mark) {
    used.subList(mark, used.size()).clear();
  }

  /** The families the surviving entries lowered nodes of, in declaration order. */
  List<VarkaFamily> familiesUsed() {
    var distinct = EnumSet.noneOf(VarkaFamily.class);
    distinct.addAll(used);
    return List.copyOf(distinct);
  }

  /** Notes that child ordinal {@code ordinal} must lie in {@code [lo, hi]}. */
  void bound(int ordinal, int lo, int hi) {
    bounds.add(new Bound(ordinal, false, lo, hi));
  }

  /**
   * Notes that the input in slot {@code slot} of the compile's input table must lie in
   * {@code [lo, hi]}. Slots are stable for as long as the bound is kept: the table only appends,
   * and a declining entry truncates the table and these bounds back to the same marks.
   */
  void boundSlot(int slot, int lo, int hi) {
    bounds.add(new Bound(slot, true, lo, hi));
  }

  /** A calendar consumer starts compiling its child. */
  void enterCalendar() {
    calendarDepth++;
  }

  /** The child is compiled. */
  void exitCalendar() {
    calendarDepth--;
  }

  /**
   * Whether a calendar consumer is compiling the node being compiled. Then the guards below the
   * node are armed: {@code Analysis.collectRefusals} walks every node reachable below a
   * {@code Chrono} node and guards its day producers, which is what lets a node ask the range
   * analysis with the guards armed. If that walk changes, this answer must change with it.
   */
  boolean underCalendar() {
    return calendarDepth > 0;
  }

  /**
   * Notes the column bound, {@code VarkaRangeAnalysis.CONTRACT}, on the date column in input slot
   * {@code slot}: the callback a compile hands the range analysis when it acts on the answer. The
   * entry's compile ends with {@link #guardDayColumns}, which moves the check into the kernel.
   */
  void dayColumnBound(int slot) {
    boundSlot(slot, VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS);
  }

  /**
   * {@code compiled}, an entry's tree whose compile noted bounds from {@code mark} on, with every
   * use of each column {@link #dayColumnBound} noted read through a guard over the column bound
   * ({@code VarkaRangeAnalysis.guardColumns}), and those bounds dropped: the kernel checks them
   * on the vectors it loads, so the evaluator does not pass over the columns before it
   * (VARKA-379). Called once per entry at its root, before the budgets are asked, rather than
   * where a bound is noted: the overflow check's site answers a question about operands its
   * callers then build the node from, and a guard placed there would not reach that node. A bound
   * the tree could not take as a guard - a column in a restricted operand position - stays for the
   * evaluator's check. The child-ordinal bounds stay too; they are not date columns.
   */
  VarkaVectorIR guardDayColumns(VarkaVectorIR compiled, int mark) {
    return guardDayColumns(List.of(compiled), mark).getFirst();
  }

  /**
   * {@link #guardDayColumns(VarkaVectorIR, int)} over the roots of one entry. Each takes the same
   * guards, so what the roots share stays equal and is computed once.
   */
  List<VarkaVectorIR> guardDayColumns(List<VarkaVectorIR> roots, int mark) {
    var slots = new LinkedHashSet<Integer>();
    for (Bound b : bounds.subList(mark, bounds.size())) {
      if (b.slot()) {
        slots.add(b.key());
      }
    }
    if (slots.isEmpty()) {
      return roots;
    }
    var unguarded = new LinkedHashSet<Integer>();
    var guarded = new ArrayList<VarkaVectorIR>(roots.size());
    for (VarkaVectorIR root : roots) {
      guarded.add(VarkaRangeAnalysis.guardColumns(root, slots, unguarded));
    }
    bounds.subList(mark, bounds.size())
        .removeIf(b -> b.slot() && !unguarded.contains(b.key()));
    return guarded;
  }

  int boundsMark() {
    return bounds.size();
  }

  /** Drops the bounds noted since {@code mark} - a declining entry's. */
  void truncateBounds(int mark) {
    bounds.subList(mark, bounds.size()).clear();
  }

  /** Interns {@code value} in the long lane's per-distinct-value table and wraps it as its slot. */
  LiteralSlot longSlot(long value) {
    return longSlot(value, LaneType.LONG);
  }

  /**
   * {@link #longSlot(long)} on another 64-bit lane: a {@code DOUBLE} literal is its bits in the
   * same table (VARKA-341 2.3), so a bigint and a double with one bit pattern share a slot.
   */
  LiteralSlot longSlot(long bits, LaneType lane) {
    Integer slot = longLiterals.get(bits);
    if (slot == null) {
      slot = longLiterals.size();
      longLiterals.put(bits, slot);
    }
    return new LiteralSlot(slot, lane);
  }

  /**
   * The value in the long lane's table at {@code slot}, or empty past its end: the long half of
   * the literal tables the range analysis reads ({@code VarkaRangeAnalysis.Literals}). A walk of
   * the table, which holds a compile's few distinct long literals in slot order.
   */
  OptionalLong longLiteralAt(int slot) {
    for (var e : longLiterals.entrySet()) {
      if (e.getValue() == slot) {
        return OptionalLong.of(e.getKey());
      }
    }
    return OptionalLong.empty();
  }

  int longMark() {
    return longLiterals.size();
  }

  /** Drops the long literals interned since {@code mark} - a declining entry's. */
  void truncateLong(int mark) {
    // Entries are in slot order, so the ones past the mark are the tail.
    while (longLiterals.size() > mark) {
      longLiterals.pollLastEntry();
    }
  }

  /**
   * The index of the time zone {@code id} in the kernel's zone list, which gains it at its first
   * use. Ids are compared as text: two names of one zone are two entries.
   */
  int zone(String id) {
    int index = zones.indexOf(id);
    if (index < 0) {
      index = zones.size();
      zones.add(id);
    }
    return index;
  }

  int zoneMark() {
    return zones.size();
  }

  /** Drops the time zones added since {@code mark} - a declining entry's. */
  void truncateZones(int mark) {
    zones.subList(mark, zones.size()).clear();
  }

  /** The zone list in index order, for the compiled plan. */
  List<String> zoneIds() {
    return List.copyOf(zones);
  }

  /**
   * Enters a call of the decimal compiler from outside it ({@code VarkaDecimalCompiler}'s
   * comparison operands or null test), or a read of a nanosecond timestamp's two words
   * ({@code VarkaNanosCompiler.parts}); each is left by {@link #exitDecimal}. While one is open
   * the compiler keeps each choice condition it compiles ({@link #decimalCondition}), so that a
   * condition read for a value and again for its validity is compiled once; the conditions are
   * dropped when the outermost call is left, before any table is rolled back to an entry's marks.
   */
  void enterDecimal() {
    decimalDepth++;
  }

  /** Leaves the call {@link #enterDecimal} entered. */
  void exitDecimal() {
    if (--decimalDepth == 0) {
      decimalConditions.clear();
      decimalProbe = false;
    }
  }

  /** The condition the open decimal call compiled for {@code predicate}, or null. */
  VarkaVectorIR.Cond decimalCondition(Expression predicate) {
    return decimalConditions.get(predicate);
  }

  /**
   * Keeps {@code cond}, compiled from {@code predicate}, for the open decimal call. Nothing is kept
   * where none is open, as nothing would drop it, nor under a probe, whose slots are rolled back.
   */
  void decimalCondition(Expression predicate, VarkaVectorIR.Cond cond) {
    if (decimalDepth > 0 && !decimalProbe) {
      decimalConditions.put(predicate, cond);
    }
  }

  /** Whether the decimal compiler is compiling a value only for its declines. */
  boolean decimalProbe() {
    return decimalProbe;
  }

  /** Sets {@link #decimalProbe}, returning the value it had. */
  boolean decimalProbe(boolean probe) {
    boolean was = decimalProbe;
    decimalProbe = probe;
    return was;
  }

  /** The long literal table in slot order, for the compiled plan. */
  List<Long> longLiteralValues() {
    return List.copyOf(longLiterals.keySet());
  }

  /** The noted bounds in kernel-input terms, given the accepted entries' input table. */
  List<VarkaInputBound> inputBounds(VarkaSlotTable inputs) {
    var distinct = new LinkedHashSet<VarkaInputBound>();
    for (Bound b : bounds) {
      OptionalInt index = b.slot()
          ? (b.key() < inputs.size() ? OptionalInt.of(b.key()) : OptionalInt.empty())
          : inputs.slot(b.key());
      if (index.isPresent()) {
        distinct.add(new VarkaInputBound(index.getAsInt(), b.lo(), b.hi()));
      }
    }
    return List.copyOf(distinct);
  }

  /** Notes {@code reason} against {@code expr} if nothing has been noted since the last take. */
  void note(String reason, Expression expr) {
    if (first == null) {
      Expression named = expr.transformUp(new AbstractPartialFunction<Expression, Expression>() {
        @Override
        public boolean isDefinedAt(Expression e) {
          return e instanceof BoundReference br
              && br.ordinal() >= 0 && br.ordinal() < childOutput.length();
        }

        @Override
        public Expression apply(Expression e) {
          return childOutput.apply(((BoundReference) e).ordinal());
        }
      });
      String text = named.sql();
      String shown = text.length() > SHOWN_MAX ? text.substring(0, SHOWN_MAX - 3) + "..." : text;
      first = new VarkaDecline(reason, shown);
    }
  }

  /** Notes {@code reason} against {@code e} and declines it. */
  <T> Optional<T> decline(String reason, Expression e) {
    note(reason, e);
    return Optional.empty();
  }

  /** The first note, cleared. */
  Optional<VarkaDecline> take() {
    Optional<VarkaDecline> taken = Optional.ofNullable(first);
    first = null;
    return taken;
  }
}
