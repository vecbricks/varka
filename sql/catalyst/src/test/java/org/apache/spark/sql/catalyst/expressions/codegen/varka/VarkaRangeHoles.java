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

import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.IntConsumer;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis.GuardPolicy;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis.Kind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.Bounded;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.Range;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.*;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.*;

/**
 * A search for unsound rules in {@link VarkaRangeAnalysis}: it enumerates IR trees from the
 * smallest up and evaluates each on edge rows with {@link VarkaReference}.
 *
 * <p><b>The main oracle</b> is what the compiler acts on: no removed overflow check ever
 * overflows. For each wrapping ADD, SUB, MUL or negation, and each datediff, whose check the
 * compiler's test takes off, the exact result on the children's lane values must fit the lane
 * (level 2 if not).
 * <b>Level 1</b> finds the rule at fault sooner: a live lane value outside the node's interval. An
 * int interval past int32 is a statement modulo 2^32 (see the {@code WidenLane} arm), so there a
 * congruent value in it is enough. {@link #derive} builds a level 2 tree from a level 1 one.
 *
 * <p>A level 2 hit over operands that hold at level 1 is a fault of the test itself,
 * {@code DroppedCheck}. A tree with a range guard that excludes zero, which the compiler never
 * builds, is marked IR only.
 *
 * <p><b>Live rows</b> are those the kernel would answer: the conditions the property test of
 * {@code VarkaRangeAnalysisSuite} calls admissible, restated here, plus the FAIL checks and the
 * date columns the analysis reports it rests on.
 *
 * <p><b>Pruning.</b> One tree is kept of those with the same ranges, lane values, nulls and live
 * rows. A tree that fails level 1 is marked, so that its parents are not blamed at level 1; their
 * removed checks are still tested, under its rule's name. Sharing a child ({@code x * x}) counts
 * as one step, which reaches large intervals in few steps.
 */
public final class VarkaRangeHoles {

  private static final int ROWS = 64;
  private static final int COLUMNS = 6;
  private static final LaneType INT = LaneType.INT;
  private static final LaneType LONG = LaneType.LONG;

  // Columns a, b (int), d (date), l (bigint), y (tinyint), s (smallint), by ordinal.
  private static final ColumnRef A = new ColumnRef(0);
  private static final ColumnRef B = new ColumnRef(1);
  private static final ColumnRef D = new ColumnRef(2);
  private static final ColumnRef L = new ColumnRef(3, LONG);
  private static final ColumnRef Y = new ColumnRef(4, LaneType.BYTE);
  private static final ColumnRef S = new ColumnRef(5, LaneType.SHORT);
  private static final String[] NAMES = {"a", "b", "d", "l", "y", "s"};

  private static final int MIN = Integer.MIN_VALUE;
  private static final int MAX = Integer.MAX_VALUE;
  /** The int literals a tree may hold; a slot is an index here. */
  private static final int[] INT_LITS =
      {0, 1, -1, 2, 12, 7, MIN, MIN + 1, MAX, MAX - 1, 8, 31, 2147483600};
  private static final long[] LONG_LITS =
      {0, 1, -1, 2, 12, 7, Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE,
        Long.MAX_VALUE - 1, 1L << 31};

  private static final Kind[] KINDS = {Kind.INT, Kind.INT, Kind.DAY, Kind.DAY};
  private static final GuardPolicy[] POLICIES =
      {GuardPolicy.NONE, GuardPolicy.ARMED, GuardPolicy.NONE, GuardPolicy.ARMED};

  /** A level 1 violation: {@code tree}'s own rule, on {@code row}, lane value outside. */
  public record Violation(String rule, VarkaVectorIR tree, Kind kind, GuardPolicy policy,
      Range range, long value, int row) { }

  /** A level 2 violation: a dropped check, the kernel's lane value and the reference's null. */
  public record Wrong(VarkaVectorIR tree, int[] ints, long[] longs, int row, long kernel) {
    @Override public String toString() {
      return VarkaVectorIR.canonical(tree) + " on " + describeRow(row) + ": kernel " + kernel
          + ", Spark null (overflow)" + (irOnly(tree) ? " [IR only]" : "") + "; ints "
          + tail(ints, INT_LITS.length) + " longs "
          + tail(longs, LONG_LITS.length) + (sql(tree, ints, longs) == null ? " [no SQL form]"
              : "; SQL: " + asChecked(tree, ints, longs));
    }
  }

  /** The query of a wrong tree: its root in the checked form whose check the compiler drops. */
  static String asChecked(VarkaVectorIR tree, int[] ints, long[] longs) {
    var checked = tree instanceof IntArith a
        ? new IntArith(a.op(), Overflow.NULL, a.left(), a.right()) : tree;
    return sql(checked, ints, longs);
  }

  /** What a search saw. Keys of the maps are rule names, the values the smallest instance. */
  public static final class Report {
    public final Map<String, Violation> violations = new LinkedHashMap<>();
    public final Map<String, Violation> violationsWithSql = new LinkedHashMap<>();
    public final Map<String, Wrong> wrong = new LinkedHashMap<>();
    public final Map<String, Long> counts = new LinkedHashMap<>();
    public long candidates;
    /** The wrapping checked operations whose check the analysis takes off. */
    public long removed;
    /** Of those, the ones that overflow on a live row, by rule. */
    public final Map<String, Long> overflowing = new java.util.TreeMap<>();
    public int kept;
    public long millisToFirst = -1;

    /** The rules found broken: a level 1 one by its node's name, a fault of the drop test by
     * the names the class comment gives. */
    public java.util.Set<String> rules() {
      var rules = new java.util.TreeSet<>(violations.keySet());
      rules.addAll(wrong.keySet());
      return rules;
    }

    @Override public String toString() {
      var out = new StringBuilder(candidates + " trees, " + kept + " kept, " + removed
          + " removed checks, overflowing " + overflowing + ", first finding after "
          + millisToFirst + " ms");
      violations.forEach((rule, v) -> out.append("\nlevel 1 ").append(rule).append(" (")
          .append(counts.get(rule)).append(" trees): ").append(describe(v)));
      violationsWithSql.forEach((rule, v) -> out.append("\nlevel 1 ").append(rule)
          .append(", smallest with a SQL form: ").append(describe(v)));
      wrong.forEach((rule, w) -> out.append("\nlevel 2 ").append(rule).append(": ").append(w));
      return out.toString();
    }

    private static String describe(Violation v) {
      return VarkaVectorIR.canonical(v.tree) + " asked " + v.kind + "/" + v.policy + " says "
          + v.range + ", lane holds " + v.value + " on " + describeRow(v.row) + "; literals "
          + java.util.Arrays.toString(INT_LITS);
    }
  }

  /** A kept tree with what it computes on the rows; {@code broken} is the rule below it that
   * failed at level 1, or null. */
  private record Entry(VarkaVectorIR ir, long[] values, long nulls, long plain, long armed,
      boolean dayish, String broken) { }

  /** What a parent can tell two trees apart by. */
  private record Key(long flags, String broken, Range intNone, Range intArmed, Range dayNone,
      Range dayArmed, int contract, long values, long nulls, long plain, long armed) { }

  private static final long[][] ROW_VALUES = rows();

  private final Report report = new Report();
  private final HashSet<Key> seen = new HashSet<>();
  private final List<List<Entry>> ints = new ArrayList<>();
  private final List<List<Entry>> longs = new ArrayList<>();
  /**
   * {@code -Dvarka.rangeHoles.core=true}: the arithmetic core only, wrapping ADD, SUB, MUL and
   * negation, the divisions, the widening and popcount, and few leaves, so that a search can go
   * one step deeper in the same memory.
   */
  private final boolean core = Boolean.getBoolean("varka.rangeHoles.core");
  private final boolean stopAtFirst;
  private final long start = System.nanoTime();
  private int weight;
  private boolean keeping;

  private VarkaRangeHoles(boolean stopAtFirst) {
    this.stopAtFirst = stopAtFirst;
  }

  private static final class Stop extends RuntimeException { }

  /**
   * Searches trees of up to {@code maxWeight} steps (a leaf is one step), stopping if asked at the
   * first finding.
   */
  public static Report search(int maxWeight, boolean stopAtFirst) {
    return search(maxWeight, stopAtFirst, 0, 1);
  }

  /** As {@link #search(int, boolean)}, the trees of the last weight split into {@code chunks}. */
  public static Report search(int maxWeight, boolean stopAtFirst, int chunk, int chunks) {
    var search = new VarkaRangeHoles(stopAtFirst);
    try {
      search.run(maxWeight, chunk, chunks);
    } catch (Stop found) {
      // The first finding is all the caller asked for.
    }
    search.report.kept = search.seen.size();
    return search.report;
  }

  private void run(int maxWeight, int chunk, int chunks) {
    ints.add(List.of());
    longs.add(List.of());
    for (weight = 1; weight <= maxWeight; weight++) {
      ints.add(new ArrayList<>());
      longs.add(new ArrayList<>());
      keeping = weight < maxWeight;
      if (weight == 1) {
        leaves();
      } else {
        boolean last = weight == maxWeight;
        grow(last ? chunk : 0, last ? chunks : 1);
      }
    }
  }

  private void leaves() {
    var leaves = new ArrayList<VarkaVectorIR>();
    // Narrow and guarded leaves first, so that the first tree found tends to have a SQL form.
    leaves.add(new WidenLane(S, INT));
    leaves.add(new WidenLane(Y, INT));
    leaves.add(new BitCount(A));
    leaves.add(new BitCount(B));
    leaves.add(new CondValue(new Compare(CompareOp.LT, A, B), INT));
    leaves.add(A);
    leaves.add(B);
    leaves.add(D);
    for (int i = 0; i < INT_LITS.length; i++) {
      leaves.add(new LiteralSlot(i));
    }
    leaves.add(new NullValue(INT));
    leaves.add(new NullValue(LONG));
    for (long[] r : new long[][] {{1, 65535}, {0, MAX}, {MIN, -1}, {-12, 7}}) {
      leaves.add(new GuardedRange(A, r[0], r[1]));
    }
    leaves.add(L);
    leaves.add(new BitCount(L));
    leaves.add(new WidenLane(A, LONG));
    for (int i = 0; i < LONG_LITS.length; i++) {
      leaves.add(new LiteralSlot(i, LONG));
    }
    leaves.add(new GuardedRange(L, 1, 65535));
    leaves.add(new GuardedRange(L, 0, Long.MAX_VALUE));
    if (core) {
      leaves.removeIf(ir -> ir == D || ir == B || ir instanceof LiteralSlot s
          && s.index() > 2 && s.index() != 4 && s.index() != 6 && s.index() != 8);
    }
    leaves.forEach(ir -> offer(ir, List.of()));
  }

  private void grow(int chunk, int chunks) {
    long[] index = {0};
    for (Entry x : ints.get(weight - 1)) {
      if (index[0]++ % chunks == chunk) {
        unaryInt(x);
        if (x.dayish && !core) {
          unaryDay(x);
        }
      }
    }
    for (Entry x : longs.get(weight - 1)) {
      if (index[0]++ % chunks == chunk) {
        unaryLong(x);
      }
    }
    for (int left = 1; left < weight - 1; left++) {
      int right = weight - 1 - left;
      for (var pool : List.of(ints, longs)) {
        var xs = pool.get(left);
        var ys = pool.get(right);
        for (int i = 0; i < xs.size(); i++) {
          for (int j = 0; j < ys.size(); j++) {
            if (index[0]++ % chunks == chunk) {
              binary(xs.get(i), ys.get(j), left < right || left == right && i <= j);
            }
          }
        }
      }
    }
  }

  private void unaryInt(Entry x) {
    VarkaVectorIR c = x.ir;
    var trees = new ArrayList<VarkaVectorIR>(List.of(new ConstDivide(c, 12),
        new ConstDivide(c, 7), new ConstDivide(c, 2), new ConstDivide(c, -1),
        BoundedDivide.of(c, 12, 86400), BoundedDivide.of(c, 2, 65),
        new WidenLane(c, LONG), new BitCount(c),
        new GuardedRange(c, 0, MAX), new GuardedRange(c, -12, 7, Overflow.NULL)));
    for (Overflow mode : Overflow.values()) {
      trees.add(new IntNeg(mode, c));
    }
    trees.add(new IntNeg(Overflow.WRAP, c, true));
    for (IntOp op : new IntOp[] {IntOp.ADD, IntOp.MUL, IntOp.SUB}) {
      for (Overflow mode : Overflow.values()) {
        trees.add(new IntArith(op, mode, c, c));
      }
    }
    offerAll(trees, List.of(x));
  }

  private void unaryDay(Entry x) {
    VarkaVectorIR c = x.ir;
    var trees = new ArrayList<VarkaVectorIR>();
    for (int lit : new int[] {1, 2, 8}) {
      LiteralSlot k = new LiteralSlot(lit);
      trees.add(new AddDays(c, k));
      trees.add(new SubDays(c, k));
      trees.add(new NextDay(c, k));
      trees.add(new AddMonths(c, k));
    }
    trees.add(new SubDays(c, new LiteralSlot(7)));
    for (TruncLevel level : TruncLevel.values()) {
      trees.add(new TruncDate(c, level));
    }
    // Slot 10 holds 8, a date level's code.
    trees.addAll(List.of(new AddDays(c, A), new AddMonths(c, A), new ThursdayOf(c),
        new LastDay(c), new TruncDateDynamic(c, new LiteralSlot(10)), new GuardedDay(c),
        new MakeDate(c, new LiteralSlot(1), new LiteralSlot(1), false), new Year(c),
        new Month(c), new DayOfMonth(c), new Quarter(c), new DayOfYear(c),
        new WeekOfYear(new ThursdayOf(c)), new DayOfWeek(c), new DayOfWeekIso(c), new WeekDay(c),
        new DateDiff(c, D), new DateDiff(D, c)));
    trees.forEach(ir -> offer(ir, List.of(x)));
  }

  private void unaryLong(Entry x) {
    VarkaVectorIR c = x.ir;
    var trees = new ArrayList<VarkaVectorIR>();
    long bound = ConstDivide.EXACT_DIVIDEND_BOUND;
    for (long d : new long[] {12, 7, -1, 86_400_000_000L}) {
      trees.add(new ConstDivide(c, d, bound));
    }
    trees.add(new NarrowLane(c, INT));
    trees.add(new BitCount(c));
    trees.add(new GuardedRange(c, -12, 7, Overflow.NULL));
    for (Overflow mode : Overflow.values()) {
      trees.add(new IntNeg(mode, c));
    }
    for (IntOp op : new IntOp[] {IntOp.ADD, IntOp.MUL, IntOp.SUB}) {
      trees.add(new IntArith(op, Overflow.WRAP, c, c));
    }
    offerAll(trees, List.of(x));
  }

  /** The binary trees over two kept children; a symmetric operator takes a pair once. */
  private void binary(Entry x, Entry y, boolean symmetric) {
    VarkaVectorIR l = x.ir;
    VarkaVectorIR r = y.ir;
    var trees = new ArrayList<VarkaVectorIR>();
    for (Overflow mode : Overflow.values()) {
      trees.add(new IntArith(IntOp.SUB, mode, l, r));
      if (symmetric) {
        trees.add(new IntArith(IntOp.ADD, mode, l, r));
        // A long multiply has no overflow test, so only its wrapping form exists.
        if (mode == Overflow.WRAP || l.laneType() == INT) {
          trees.add(new IntArith(IntOp.MUL, mode, l, r));
        }
      }
    }
    if (symmetric) {
      trees.add(new Greatest(l, r));
      trees.add(new Least(l, r));
    }
    Cond cond = l.laneType() == INT ? new Compare(CompareOp.LT, A, B)
        : new Compare(CompareOp.LT, L, new LiteralSlot(0, LONG));
    trees.add(new IfElse(cond, l, r));
    if (x.dayish && y.dayish) {
      trees.add(new DateDiff(l, r));
    }
    offerAll(trees, List.of(x, y));
  }

  private void offerAll(List<VarkaVectorIR> trees, List<Entry> children) {
    for (VarkaVectorIR ir : trees) {
      if (!core || ir instanceof IntArith a && a.mode() == Overflow.WRAP
          || ir instanceof IntNeg n && n.mode() == Overflow.WRAP || ir instanceof ConstDivide
          || ir instanceof BoundedDivide || ir instanceof WidenLane || ir instanceof BitCount
          || ir instanceof NarrowLane) {
        offer(ir, children);
      }
    }
  }

  // ------------------------------------------------------------------------------------------
  // One candidate: ranges, live rows, values, the two checks, and keeping it.
  // ------------------------------------------------------------------------------------------

  private void offer(VarkaVectorIR ir, List<Entry> children) {
    report.candidates++;
    var ranges = new Range[4];
    var contract = new long[4];
    for (int q = 0; q < 4; q++) {
      int at = q;
      contract[q] = -1L;
      ranges[q] = VarkaRangeAnalysis.range(ir, KINDS[q], POLICIES[q], literals(INT_LITS,
          LONG_LITS), column -> contract[at] &= inContract(column));
    }
    Entry e = evaluate(ir, children);
    String broken = null;
    for (Entry child : children) {
      broken = broken == null ? child.broken : broken;
    }
    droppedCheck(ir, children, broken);
    boolean clean = broken == null;
    for (int q = 0; q < 4; q++) {
      long live = (POLICIES[q] == GuardPolicy.ARMED ? e.armed : e.plain) & contract[q] & ~e.nulls;
      if (clean && ranges[q] instanceof Bounded b) {
        for (long m = live; m != 0; m &= m - 1) {
          int row = Long.numberOfTrailingZeros(m);
          if (!holds(b, ir.laneType(), e.values[row])) {
            broken = name(ir);
            found(new Violation(broken, ir, KINDS[q], POLICIES[q], b, e.values[row], row));
            clean = false;
            break;
          }
        }
      }
    }
    if (!keeping) {
      return;
    }
    long flags = ir.laneType().ordinal() * 8L + (ir instanceof LiteralSlot ? 1 : 0)
        + (ir instanceof BitCount ? 2 : 0) + (irOnly(ir) ? 4 : 0);
    long live = e.plain | e.armed;
    long values = 0;
    for (long m = live & ~e.nulls; m != 0; m &= m - 1) {
      values = (values ^ e.values[Long.numberOfTrailingZeros(m)]) * 0x9E3779B97F4A7C15L
          + (values >>> 29);
    }
    var key = new Key(flags, broken, ranges[0], ranges[1], ranges[2], ranges[3],
        java.util.Arrays.hashCode(contract), values, e.nulls & live, e.plain, e.armed);
    if (seen.add(key)) {
      // Day nodes are built over values the analysis bounds as days without resting on a
      // column that holds other than dates.
      boolean dayish = ranges[3] instanceof Bounded && contract[3] == -1L;
      (ir.laneType() == LONG ? longs : ints).get(weight).add(
          new Entry(ir, e.values, e.nulls, e.plain, e.armed, dayish, broken));
    }
  }

  private static long inContract(int ordinal) {
    long mask = 0;
    for (int row = 0; row < ROWS; row++) {
      long v = ROW_VALUES[ordinal][row];
      if (v >= VarkaChrono.CONTRACT_MIN_DAYS && v <= VarkaChrono.CONTRACT_MAX_DAYS) {
        mask |= 1L << row;
      }
    }
    return mask;
  }

  /** Level 1's reading of an interval, described in the class comment. */
  private static boolean holds(Bounded b, LaneType lane, long v) {
    if (b.lo() <= v && v <= b.hi()) {
      return true;
    }
    if (lane != INT || b.fitsInt()) {
      return false;
    }
    long span = b.hi() - b.lo();
    return span < 0 || span >= 0xFFFFFFFFL || Math.floorMod(v - b.lo(), 1L << 32) <= span;
  }

  /** The main oracle on one tree: the compiler takes the check off, and no live row overflows. */
  private void droppedCheck(VarkaVectorIR ir, List<Entry> children, String broken) {
    long[] contract = {-1L};
    if (!drops(ir, INT_LITS, LONG_LITS, column -> contract[0] &= inContract(column))) {
      return;
    }
    report.removed++;
    VarkaVectorIR[] operands = VarkaVectorIR.childrenOf(ir);
    Entry x = entry(operands[0], children);
    Entry y = operands.length > 1 ? entry(operands[1], children) : x;
    long live = x.plain & y.plain & ~x.nulls & ~y.nulls & contract[0];
    for (long m = live; m != 0; m &= m - 1) {
      int row = Long.numberOfTrailingZeros(m);
      if (overflows(ir, x.values[row], y.values[row])) {
        String rule = broken != null ? broken : "DroppedCheck " + name(ir);
        report.overflowing.merge(rule, 1L, Long::sum);
        if (!report.wrong.containsKey(rule)) {
          first();
          long kernel = referenceValue(ir, INT_LITS, LONG_LITS, row).getAsLong();
          report.wrong.put(rule, new Wrong(ir, INT_LITS, LONG_LITS, row, kernel));
          if (stopAtFirst) {
            throw new Stop();
          }
        }
        return;
      }
    }
  }

  /** Whether the tree holds an int range guard excluding zero, which the compiler never builds. */
  private static boolean irOnly(VarkaVectorIR ir) {
    if (ir instanceof GuardedRange g && g.laneType() == INT && (g.lo() > 0 || g.hi() < 0)) {
      return true;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(ir)) {
      if (irOnly(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the compiler emits {@code ir} without a check, asked through the tests it calls: an
   * ADD, SUB or MUL, a negation or {@code abs} (by the operation or by its operand), and a
   * {@code datediff}, which is otherwise a checked SUB.
   */
  private static boolean drops(VarkaVectorIR ir, int[] ints, long[] longs,
      IntConsumer columns) {
    var literals = literals(ints, longs);
    if (ir instanceof IntArith a) {
      return a.mode() == Overflow.WRAP
          && VarkaRangeAnalysis.cannotOverflow(ir, literals, columns);
    }
    if (ir instanceof IntNeg n && n.mode() == Overflow.WRAP) {
      var negation = new IntNeg(Overflow.WRAP, n.child());
      return ir.laneType() == INT
          && VarkaRangeAnalysis.boundedByIntMax(n.child(), literals, columns)
          || VarkaRangeAnalysis.cannotOverflow(negation, literals, columns);
    }
    return ir instanceof DateDiff
        && VarkaRangeAnalysis.boundedByIntMax(ir, literals, columns);
  }

  private static boolean overflows(VarkaVectorIR ir, long a, long b) {
    boolean wide = ir.laneType() == LONG;
    try {
      long exact = ir instanceof IntArith n ? switch (n.op()) {
        case ADD -> Math.addExact(a, b);
        case SUB -> Math.subtractExact(a, b);
        case MUL -> Math.multiplyExact(a, b);
        case DIV -> throw new IllegalStateException("no integral division");
      } : ir instanceof DateDiff ? Math.subtractExact(a, b) : Math.negateExact(a);
      return !wide && (exact < MIN || exact > MAX);
    } catch (ArithmeticException e) {
      return true;
    }
  }

  private static VarkaRangeAnalysis.Literals literals(int[] ints, long[] longs) {
    return new VarkaRangeAnalysis.Literals(slot -> ints[slot],
        slot -> OptionalLong.of(longs[slot]));
  }

  /**
   * The tree's lane values and live rows, from its children's: the children are replaced by
   * columns holding their values, so the reference evaluator does one node's work.
   */
  private static Entry evaluate(VarkaVectorIR ir, List<Entry> children) {
    VarkaVectorIR[] below = VarkaVectorIR.childrenOf(ir);
    var vals = new Entry[below.length];
    var placed = new VarkaVectorIR[below.length];
    long plain = -1L;
    long armed = -1L;
    boolean consumer = ir instanceof Chrono || ir instanceof AddMonths;
    for (int i = 0; i < below.length; i++) {
      placed[i] = below[i];
      if (below[i] instanceof Cond) {
        continue;
      }
      vals[i] = entry(below[i], children);
      placed[i] = new ColumnRef(COLUMNS + i, below[i].laneType());
      // Below a calendar node the guards are armed; below a datediff they are not.
      plain &= consumer ? vals[i].armed : vals[i].plain;
      armed &= ir instanceof DateDiff ? vals[i].plain : vals[i].armed;
    }
    VarkaVectorIR shallow = below.length == 0 ? ir : VarkaVectorIR.withChildren(ir, placed);
    var values = new long[ROWS];
    long nulls = 0;
    boolean mixed = ir instanceof WidenLane || ir instanceof NarrowLane;
    var row = new long[COLUMNS + 3];
    var isNull = new boolean[COLUMNS + 3];
    for (int r = 0; r < ROWS; r++) {
      long bit = 1L << r;
      if (((plain | armed) & bit) == 0) {
        continue;
      }
      for (int c = 0; c < COLUMNS; c++) {
        row[c] = ROW_VALUES[c][r];
        isNull[c] = false;
      }
      for (int i = 0; i < below.length; i++) {
        if (vals[i] != null) {
          row[COLUMNS + i] = vals[i].values[r];
          isNull[COLUMNS + i] = (vals[i].nulls & bit) != 0;
        }
      }
      if (!admitted(ir, vals, r, false)) {
        plain &= ~bit;
        armed &= ~bit;
        continue;
      }
      if (!admitted(ir, vals, r, true)) {
        armed &= ~bit;
      }
      OptionalLong v;
      try {
        v = value(shallow, row, isNull, mixed, INT_LITS, LONG_LITS);
      } catch (ArithmeticException | DateTimeException outOfDates) {
        // A month shift past the DATE type, which Spark raises and the kernel never answers.
        plain &= ~bit;
        armed &= ~bit;
        continue;
      }
      // The guard of a column-offset day shift is on its result.
      if ((ir instanceof AddDays ad && !(ad.offset() instanceof LiteralSlot)
          || ir instanceof SubDays sd && !(sd.offset() instanceof LiteralSlot))
          && v.isPresent() && !narrow(v.getAsLong(), VarkaChrono.NARROW_MAX_DAYS)) {
        armed &= ~bit;
      }
      if (v.isPresent()) {
        values[r] = v.getAsLong();
      } else {
        nulls |= bit;
      }
    }
    return new Entry(ir, values, nulls, plain, armed, false, null);
  }

  /** A child is one of the offered entries, or a leaf written into the tree itself. */
  private static Entry entry(VarkaVectorIR child, List<Entry> children) {
    for (Entry c : children) {
      if (c.ir == child) {
        return c;
      }
    }
    return evaluate(child, List.of());
  }

  private static boolean narrow(long v, long max) {
    return v >= VarkaChrono.NARROW_MIN_DAYS && v <= max;
  }

  /** Whether the kernel answers this node on row {@code r} rather than declining the batch. */
  private static boolean admitted(VarkaVectorIR ir, Entry[] in, int r, boolean armed) {
    for (Entry e : in) {
      if (e != null && (e.nulls & 1L << r) != 0) {
        return true;
      }
    }
    long x = in.length > 0 && in[0] != null ? in[0].values[r] : 0;
    return switch (ir) {
      case IntArith n when n.mode() == Overflow.FAIL -> !overflows(ir, x, in[1].values[r]);
      case IntNeg n when n.mode() == Overflow.FAIL -> !overflows(ir, x, x);
      case GuardedRange g -> g.mode() == Overflow.NULL || x >= g.lo() && x <= g.hi();
      case GuardedDay g -> narrow(x, VarkaChrono.NARROW_MAX_DAYS);
      case AddMonths n -> narrow(x, VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS)
          && (n.months() instanceof LiteralSlot
              || in[1].values[r] >= VarkaChrono.MONTH_ARITH_MIN_MONTHS
              && in[1].values[r] <= VarkaChrono.MONTH_ARITH_MAX_MONTHS);
      case Chrono n -> narrow(x, VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS);
      case MakeDate m -> x >= VarkaChrono.MAKE_DATE_MIN_YEAR
          && x <= VarkaChrono.MAKE_DATE_MAX_YEAR;
      case BoundedDivide d -> x >= 0 && x < d.bound();
      case ConstDivide d when d.laneType() == LONG ->
          x > -d.dividendBound() && x < d.dividendBound();
      default -> true;
    };
  }

  private static OptionalLong value(VarkaVectorIR ir, long[] row, boolean[] isNull,
      boolean mixed, int[] intLits, long[] longLits) {
    if (mixed) {
      return VarkaReference.mixedValue(ir, row, isNull, intLits, longLits);
    }
    if (ir.laneType() == LONG) {
      return VarkaReference.longValue(ir, row, isNull, longLits);
    }
    var narrowed = new int[row.length];
    for (int i = 0; i < row.length; i++) {
      narrowed[i] = (int) row[i];
    }
    OptionalInt v = VarkaReference.value(ir, narrowed, isNull, intLits);
    return v.isPresent() ? OptionalLong.of(v.getAsInt()) : OptionalLong.empty();
  }

  /** The reference's value of a whole tree on a row of the table. */
  private static OptionalLong referenceValue(VarkaVectorIR ir, int[] ints, long[] longs,
      int r) {
    var row = new long[COLUMNS];
    for (int c = 0; c < COLUMNS; c++) {
      row[c] = ROW_VALUES[c][r];
    }
    return VarkaReference.mixedValue(ir, row, new boolean[COLUMNS], ints, longs);
  }

  // ------------------------------------------------------------------------------------------
  // Findings, and the derived last step.
  // ------------------------------------------------------------------------------------------

  private void first() {
    if (report.millisToFirst < 0) {
      report.millisToFirst = (System.nanoTime() - start) / 1_000_000;
    }
  }

  /** A rule's name: the node, its lane, and whether an operand's interval left int32. */
  private static String name(VarkaVectorIR ir) {
    String name = ir.getClass().getSimpleName() + "/" + ir.laneType();
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(ir)) {
      if (!(child instanceof Cond) && VarkaRangeAnalysis.range(child, Kind.INT, GuardPolicy.NONE,
          literals(INT_LITS, LONG_LITS), VarkaRangeAnalysis.NO_COLUMNS)
          instanceof Bounded b && !b.fitsInt()) {
        return name + " over a wrapped operand";
      }
    }
    return name;
  }

  private void found(Violation v) {
    first();
    report.counts.merge(v.rule, 1L, Long::sum);
    if (report.violations.putIfAbsent(v.rule, v) == null) {
      derive(v.tree).ifPresent(w -> report.wrong.put(v.rule, w));
    }
    if (!report.violationsWithSql.containsKey(v.rule) && sql(v.tree, INT_LITS, LONG_LITS) != null) {
      report.violationsWithSql.put(v.rule, v);
      derive(v.tree).ifPresent(w -> report.wrong.put(v.rule, w));
    }
    if (stopAtFirst) {
      throw new Stop();
    }
  }

  /**
   * A wrong answer built over {@code q}, a tree with a level 1 violation: one checked ADD or SUB
   * whose literal puts an end of {@code q}'s interval exactly at the lane's limit, so that the
   * compiler drops the check and the value outside the interval overflows. On the int lane the
   * step is taken after a widening to long, and on the int lane itself, where a literal's range
   * is symmetric, after adding a one-sided producer to use the ends unequally.
   */
  static java.util.Optional<Wrong> derive(VarkaVectorIR q) {
    var operands = new ArrayList<VarkaVectorIR>();
    if (q.laneType() == LONG) {
      operands.add(q);
    } else {
      // A day is not an operand of arithmetic; the days between it and a date column are.
      for (VarkaVectorIR days : List.of(new DateDiff(q, D), new DateDiff(D, q))) {
        operands.add(days);
        operands.add(new WidenLane(days, LONG));
      }
      operands.add(new WidenLane(q, LONG));
      operands.add(q);
      for (VarkaVectorIR w : List.of(new BitCount(B), new WidenLane(Y, INT),
          new CondValue(new Compare(CompareOp.LT, A, B), INT))) {
        operands.add(new IntArith(IntOp.SUB, Overflow.WRAP, q, w));
        operands.add(new IntArith(IntOp.ADD, Overflow.WRAP, q, w));
      }
    }
    for (VarkaVectorIR x : operands) {
      Range range = VarkaRangeAnalysis.range(x, Kind.INT, GuardPolicy.NONE,
          literals(INT_LITS, LONG_LITS), VarkaRangeAnalysis.NO_COLUMNS);
      if (!(range instanceof Bounded b)) {
        continue;
      }
      boolean wide = x.laneType() == LONG;
      long max = wide ? Long.MAX_VALUE : MAX;
      long min = wide ? Long.MIN_VALUE : MIN;
      long magnitude = Math.max(Math.abs(b.lo()), Math.abs(b.hi()));
      // Long literals are points, so each end gives its own candidates; an int literal is
      // symmetric, so only the magnitude leaves room.
      long[] picks = wide ? new long[] {max - b.hi(), min - b.lo(), max + b.lo()}
          : new long[] {max - magnitude};
      for (long pick : picks) {
        if (!wide && pick < 0) {
          continue;
        }
        int[] ints = append(INT_LITS, (int) pick);
        long[] longs = append(LONG_LITS, pick);
        VarkaVectorIR k = wide ? new LiteralSlot(LONG_LITS.length, LONG)
            : new LiteralSlot(INT_LITS.length);
        for (VarkaVectorIR[] p : new VarkaVectorIR[][] {{x, k}, {k, x}}) {
          for (IntOp op : new IntOp[] {IntOp.ADD, IntOp.SUB}) {
            var root = new IntArith(op, Overflow.WRAP, p[0], p[1]);
            long[] contract = {-1L};
            if (!drops(root, ints, longs, column -> contract[0] &= inContract(column))) {
              continue;
            }
            var checked = new IntArith(op, Overflow.NULL, p[0], p[1]);
            long live = contract[0] & evaluate(x, List.of()).plain;
            for (int r = 0; r < ROWS; r++) {
              if ((live >> r & 1) != 0 && referenceValue(checked, ints, longs, r).isEmpty()) {
                OptionalLong kernel = referenceValue(root, ints, longs, r);
                if (kernel.isPresent()) {
                  return java.util.Optional.of(
                      new Wrong(root, ints, longs, r, kernel.getAsLong()));
                }
              }
            }
          }
        }
      }
    }
    return java.util.Optional.empty();
  }

  private static int[] append(int[] a, int v) {
    var out = java.util.Arrays.copyOf(a, a.length + 1);
    out[a.length] = v;
    return out;
  }

  private static long[] append(long[] a, long v) {
    var out = java.util.Arrays.copyOf(a, a.length + 1);
    out[a.length] = v;
    return out;
  }

  private static String tail(int[] a, int from) {
    return java.util.Arrays.toString(java.util.Arrays.copyOfRange(a, from, a.length));
  }

  private static String tail(long[] a, int from) {
    return java.util.Arrays.toString(java.util.Arrays.copyOfRange(a, from, a.length));
  }

  // ------------------------------------------------------------------------------------------
  // The rows, and the SQL form of the nodes the findings are made of.
  // ------------------------------------------------------------------------------------------

  /**
   * One array per column, each ROWS long. Rows 0 to 4 hold every column's low end, high end, -1,
   * 0 and 1 together, rows 5 and 6 the ends of a month count beside the far date; the rest pair
   * the edges of different columns by different strides.
   */
  private static long[][] rows() {
    long months = VarkaChrono.MONTH_ARITH_MAX_MONTHS;
    long fewest = VarkaChrono.MONTH_ARITH_MIN_MONTHS;
    long[] a = {0, 1, -1, 2, -2, 12, 7, MIN, MIN + 1, MAX, MAX - 1, 64, -65536, 3, months,
      fewest};
    long[] day = {VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS, -1, 0, 1, 59,
      11016, -25567};
    long[] big = {Long.MIN_VALUE, Long.MAX_VALUE, -1, 0, 1, 12, MIN, MAX, 1L << 32,
      Long.MIN_VALUE + 1, Long.MAX_VALUE - 1};
    long[][] columns = {a, a, day, big, {-128, 127, -1, 0, 1},
      {Short.MIN_VALUE, Short.MAX_VALUE, -1, 0, 1}};
    long first = VarkaChrono.CONTRACT_MIN_DAYS;
    long last = VarkaChrono.CONTRACT_MAX_DAYS;
    long[][] ends = {{MIN, MAX, -1, 0, 1, months, fewest}, {MIN, MAX, -1, 0, 1, 0, 0},
      {first, last, -1, 0, 1, last, first},
      {Long.MIN_VALUE, Long.MAX_VALUE, -1, 0, 1, 0, 0}, {-128, 127, -1, 0, 1, 0, 0},
      {Short.MIN_VALUE, Short.MAX_VALUE, -1, 0, 1, 0, 0}};
    int[] stride = {1, 5, 3, 7, 2, 3};
    var out = new long[COLUMNS][ROWS];
    for (int c = 0; c < COLUMNS; c++) {
      for (int r = 0; r < ROWS; r++) {
        int shift = r / columns[c].length * c;
        out[c][r] = r < 7 ? ends[c][r] : columns[c][(r * stride[c] + shift) % columns[c].length];
      }
    }
    return out;
  }

  private static String describeRow(int r) {
    var out = new StringBuilder("row");
    for (int c = 0; c < COLUMNS; c++) {
      out.append(' ').append(NAMES[c]).append('=').append(ROW_VALUES[c][r]);
    }
    return out.toString();
  }

  /**
   * The Spark SQL, ANSI off, that builds {@code ir}, or null where a node has no form here. The
   * columns are a, b INT, d DATE, l BIGINT, y TINYINT and s SMALLINT.
   */
  static String sql(VarkaVectorIR ir, int[] ints, long[] longs) {
    var c = VarkaVectorIR.childrenOf(ir);
    var in = new String[c.length];
    for (int i = 0; i < c.length; i++) {
      if (!(c[i] instanceof Cond) && (in[i] = sql(c[i], ints, longs)) == null) {
        return null;
      }
    }
    return switch (ir) {
      case ColumnRef col -> NAMES[col.ordinal()];
      case LiteralSlot s -> s.lane() == LONG ? longs[s.index()] + "L" : "" + ints[s.index()];
      case BitCount n -> "bit_count(" + in[0] + ")";
      case WidenLane n -> "CAST(" + in[0] + (n.target() == LONG ? " AS BIGINT)" : " AS INT)");
      case CondValue n -> n.cond().equals(new Compare(CompareOp.LT, A, B))
          ? "CAST(a < b AS INT)" : null;
      case IntArith n -> switch (n.mode()) {
        case WRAP -> "(" + in[0] + " " + "+-*/".charAt(n.op().ordinal()) + " " + in[1] + ")";
        case NULL -> "try_" + List.of("add", "subtract", "multiply", "divide")
            .get(n.op().ordinal()) + "(" + in[0] + ", " + in[1] + ")";
        case FAIL -> null;
      };
      // The one int-lane division a query can ask for: the years of an interval of months.
      case ConstDivide n when n.divisor() == 12 && n.laneType() == INT ->
          "extract(YEAR FROM CAST(CAST(" + in[0]
              + " AS INTERVAL MONTH) AS INTERVAL YEAR TO MONTH))";
      default -> null;
    };
  }

  /** The offline search: {@code <max weight> [chunk chunks]}. */
  public static void main(String[] args) {
    int max = Integer.parseInt(args[0]);
    int chunk = args.length > 1 ? Integer.parseInt(args[1]) : 0;
    int chunks = args.length > 2 ? Integer.parseInt(args[2]) : 1;
    long start = System.nanoTime();
    Report report = search(max, false, chunk, chunks);
    System.out.println("weight " + max + " chunk " + chunk + "/" + chunks + ": "
        + report + "\nseconds " + (System.nanoTime() - start) / 1_000_000_000);
  }
}
