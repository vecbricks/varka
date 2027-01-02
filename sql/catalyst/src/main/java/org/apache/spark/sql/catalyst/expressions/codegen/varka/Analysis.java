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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.childrenOf;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoLowering.chronoChild;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoLowering.tailReadsMarchMonth;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitBudget.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.LastDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Quarter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDateDynamic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.WeekOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolCompare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolNullSafeEq;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondIf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DateDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeek;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeekIso;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.GuardedDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.ThursdayOf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.WeekDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.InterleaveDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionLowering.Divider;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.CanonicalBits;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.HashStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalPair;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * What the emitter knows about a shape before it emits a byte: the validation of every node
 * against the emission's lane and the limits, the DAG walk that orders and counts the nodes,
 * the validity-word algebra (which word each node's validity is, and which are pure functions
 * of input bitmaps), the bitmap pass that serves whole bitmaps once per batch, the arm chains
 * a guard is qualified by, and the guarded producers. The passes run in the order
 * {@code VarkaLoopEmitter.emit} calls them; the fields are what the body emitters read.
 */
final class Analysis {

  // ---------------------------------------------------------------------------------------------
  // The validity-word algebra.
  // ---------------------------------------------------------------------------------------------

  /**
   * Which word a value node's validity <i>is</i>, stated before any slot exists: one input's bitmap
   * word, the all-true constant a literal-only subtree has, or a word the node computes into a slot
   * of its own. This is {@code Slots.planWordRef} in symbolic form - the same aliasing rules over
   * names instead of slot numbers - and {@link Slots#plan} asserts the two agree on every node it
   * plans, so the algebra {@link WordExpr} states cannot drift from the emission it describes.
   * The bitmap pass and the word-liveness rule both read this map rather than the slot numbers,
   * because they have to decide things before the slots are assigned.
   */
  sealed interface WordOwner {
    record Input(int ordinal) implements WordOwner {}
    record Own(VarkaVectorIR node) implements WordOwner {}
    enum Const implements WordOwner { ALL_TRUE }
  }

  /**
   * The bitmap expression a value node's validity word denotes, where that word is a pure function
   * of the inputs' bitmaps: an input's bitmap, the all-true constant, the AND of two (the
   * null-intolerant rule) or the OR of two ({@code greatest}/{@code least}'s null-skipping rule). A
   * node whose word is computed from something other than input bitmaps - {@code IfElse}'s blend by
   * the known-true mask, {@code make_date}'s validity test, a {@code Cond} - has no expression
   * here. Folded as it is built: all-true is the identity of AND and the annihilator of OR, and
   * equal operands collapse, which is exactly the folding {@code Slots.andRef} does on slots, so
   * the two views name the same thing.
   */
  sealed interface WordExpr {
    record Input(int ordinal) implements WordExpr {}
    enum Const implements WordExpr { ALL_TRUE }
    record And(WordExpr a, WordExpr b) implements WordExpr {}
    record Or(WordExpr a, WordExpr b) implements WordExpr {}
  }

  /**
   * A served root's word expression flattened for the driver: the operator and the distinct
   * input ordinals it ranges over, in first-appearance order. An empty list is the constant
   * (the root is valid on every row, {@code setValid}); one ordinal is a copy; more is a chain
   * of the operator. {@code op} is meaningless below two ordinals.
   */
  // An array on purpose: no pass is ever compared or used as a key, so the identity equality an
  // array component gives the record is never observed.
  @SuppressWarnings("ArrayRecordComponent")
  record BitmapPass(boolean and, int[] ordinals) {
    /** Null where the expression mixes AND and OR - see {@link Analysis#planBitmapPass}. */
    static BitmapPass of(WordExpr pure) {
      java.util.LinkedHashSet<Integer> ordinals = new java.util.LinkedHashSet<>();
      Boolean and = flatten(pure, null, ordinals);
      if (and == null && !(pure instanceof WordExpr.Input || pure == WordExpr.Const.ALL_TRUE)) {
        return null;
      }
      return new BitmapPass(and != null && and,
          ordinals.stream().mapToInt(Integer::intValue).toArray());
    }

    /** Collects leaves under one operator; returns that operator, or null for a leaf alone
     *  or a mixed tree (told apart by the caller from the expression's shape). */
    private static Boolean flatten(WordExpr e, Boolean op, java.util.LinkedHashSet<Integer> out) {
      switch (e) {
        case WordExpr.Input in -> {
          out.add(in.ordinal());
          return op;
        }
        case WordExpr.Const c -> {
          return op;
        }
        case WordExpr.And a -> {
          if (op != null && !op) {
            return mixed(out);
          }
          Boolean l = flatten(a.a(), Boolean.TRUE, out);
          return l == null ? null : flatten(a.b(), Boolean.TRUE, out);
        }
        case WordExpr.Or o -> {
          if (op != null && op) {
            return mixed(out);
          }
          Boolean l = flatten(o.a(), Boolean.FALSE, out);
          return l == null ? null : flatten(o.b(), Boolean.FALSE, out);
        }
      }
    }

    private static Boolean mixed(java.util.LinkedHashSet<Integer> out) {
      out.clear();
      return null;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Validation and DAG analysis.
  // ---------------------------------------------------------------------------------------------

  /**
   * One walk over the output trees, before any bytecode exists: validates every node, counts
   * uses on structural equality (the DAG view of trees the caller may have built
   * independently), computes per node the referenced-column bitset and its height, collects a
   * post-order (children-first) topological order - the line map's numbering, and the
   * schedule planSlots' validity aliasing depends on - and marks the null-skipping subtrees
   * the all-null shortcut must not reason about.
   */

  final int numInputs;
  final int numLiterals;
  /** The emission's options, carried here because Analysis already reaches every body. */
  final VarkaEmitOptions options;
  /**
   * The lane count baked into this emission, or 0 to read {@code SPECIES_PREFERRED} at run
   * time and call the general validity helpers; see {@link Lane#emitLanes}.
   */
  final int lanes;
  /**
   * The lane this emission drives its loop at ({@link VarkaKernelPlan#drive}): the species of
   * its loop bound, its lane count, its validity helpers and its {@code run} descriptor. One per
   * emitted class. Every node of a single-lane emission is on it, which {@link #analyze}'s refusal
   * below keeps true; a kernel that converts between lanes is driven at the long lane, and its
   * int-lane nodes are emitted at the int species of the same width ({@link #laneOf}).
   *
   * <p>It is the plan's drive lane ({@link VarkaKernelPlan#drive}), and {@link #analyze}'s
   * refusal below is what makes a tree safe on it: no node of an int-lane emission may be on the
   * long lane, so a mixed tree is rejected there rather than emitted with one lane's descriptors
   * over the other's data.
   */
  final Lane lane;

  /**
   * The kernel's plan (VARKA-488), which decided {@link #lane} and decides each node's and each
   * input's lane, whether the kernel converts between lanes and the iteration's int groups: the
   * methods below that answer those read it rather than deriving them.
   */
  private final VarkaKernelPlan plan;

  /**
   * The static table each {@link InRanges} node reads its bounds from, by the field name the
   * class declares it under: filled by {@code analyze}, declared and initialised by the class
   * builder, read by the emission.
   */
  final Map<InRanges, String> rangeTables = new LinkedHashMap<>();

  /**
   * The static {@code double[]} each distinct {@link TableLookup} table is held in, by its bits,
   * under the field name the class declares it under; filled by {@code analyze}, declared and
   * initialised by the class builder beside {@link #rangeTables}, read by the emission. Two
   * lookups of one table share a field.
   */
  final Map<List<Long>, String> lookupTables = new LinkedHashMap<>();

  /** Whether some lookup of this kernel gathers, which gives each body the thread's spill. */
  boolean lookupGathers() {
    return !lookupTables.isEmpty() && VarkaTableLookup.gather(options, lanes);
  }

  /** The class being built, which the range tables are fields of; set by the class builder. */
  java.lang.constant.ClassDesc owner;
  /**
   * How this emission divides by the calendar prefix's constants; see {@link Divider}. Derived
   * once here rather than at each of the fifteen division sites, and passed down to the prefix
   * helpers that do not otherwise need an {@code Analysis}.
   */
  final Divider divider;
  /**
   * The distinct nodes {@link #analyze} has visited, its memo. How often a node is used decides
   * nothing kernel-wide: a node's shared slot is decided per body, on what that body visits
   * ({@code Slots.bodyUses}, VARKA-223).
   */
  final Set<VarkaVectorIR> analyzed = new HashSet<>();

  /**
   * The narrow columns a long-lane emission reads for their validity word alone, as
   * {@code IsNotNull(WidenLane(column))} or under a longer chain of widenings: with the narrow
   * widenings of such a chain ({@link #validityOnlyWidenings}), the only narrow nodes such an
   * emission may hold, since the word is a bit per row at every lane and the column's data is
   * never loaded. The plan refuses
   * any narrow value under a long kernel, so a narrow column reached any other way still fails
   * the lane rule.
   */
  private final Set<VarkaVectorIR> validityOnlyNarrow = new HashSet<>();
  /**
   * The narrow widenings of {@link #validityOnlyNarrow}'s chains, by identity: unlike a column,
   * a narrow widening has no lowering as a value under a long kernel, so an equal node read as a
   * value elsewhere is not admitted here. The guard against such a read is the plan's
   * ({@code VarkaKernelPlan.loweredAtLong}); the walk skips a node equal to one it analyzed, so
   * this set is the second line, not the first. Interning (VarkaVectorIR.Interner) makes equal
   * widenings of two entries one object, so a value read of one in another entry would find it
   * here; that read is refused before this walk, per root, by the plan, which gives a narrow
   * widening no role a reader takes (VarkaVectorIRSharingSuite pins it).
   */
  private final Set<VarkaVectorIR> validityOnlyWidenings =
      Collections.newSetFromMap(new IdentityHashMap<>());
  /**
   * {@code Slots.bodyUses} per group body, keyed by the body's outputs and whether it is dense:
   * a group's loop and epilogue methods visit the same nodes, so the count is made once for both.
   * Cleared with each grouping's materialized prefixes, which the count reads.
   */
  final Map<List<Object>, Map<VarkaVectorIR, Integer>> bodyUses = new HashMap<>();
  /**
   * The nodes the lowering builds as one network shared between the words of a composite
   * ({@link VarkaDecimalLowering#lowerAllAndShared}): the bodies share them whatever
   * {@link VarkaEmitOptions#cse}, since they are one computation of the product or quotient
   * rather than independent subtrees.
   */
  Set<VarkaVectorIR> sharedWords = Set.of();
  /**
   * Each referenced input's lane as its leaves read it, so that two leaves reading one column at
   * two lanes are refused; the lane it is mapped at is the plan's ({@link #inputLane}).
   */
  private final Map<Integer, VarkaVectorIR.LaneType> inputLanes = new HashMap<>();
  /** Per distinct node, the bitset of input ordinals its subtree references. */
  final Map<VarkaVectorIR, Long> columns = new HashMap<>();
  /** Distinct nodes, children strictly before parents - the line map's numbering and
   * planSlots' schedule: a word reference planned here always sees concrete child
   * references, which the validity aliasing depends on. */
  final List<VarkaVectorIR> topoOrder = new ArrayList<>();
  /** The kernel's outputs, set by {@link #collectArmContexts}; the strip plan walks from them. */
  private List<VarkaVectorIR> roots = List.of();
  /**
   * Each distinct node's 1-based position in {@link #topoOrder}, which is the line number
   * the emitted {@code LineNumberTable} attributes its instructions to. The
   * mapping from those lines back to nodes is recorded in the class's
   * {@link VarkaDebugInfo}, so a stack frame or profile sample naming
   * {@code Varka_Project_Stage3.java:7} resolves to an IR node without a live session.
   */
  final Map<VarkaVectorIR, Integer> lineNumbers = new HashMap<>();
  /**
   * Whether the subtree holds a node with a known output from a null input: the null-skipping
   * values (IfElse, Greatest, Least) and the conditions that can be known over a null (And, Or,
   * IsNotNull, IsNull, CondIf, BoolNullSafeEq, NullSafeEqual). The all-null shortcut reads it.
   */
  final Map<VarkaVectorIR, Boolean> skipping = new HashMap<>();
  /**
   * Why a node refuses a batch at run time. A refusing node computes a mask of the lanes its
   * lowering cannot answer and folds it into the body's accumulator through
   * {@code VarkaVectorWalk.emitGuardCollect}, and a non-empty accumulator sends the batch to the
   * row engine with the reason's {@link #status} bit in the method's status.
   *
   * <p>A reason carries the two things the slot planner needs from it. {@code parksValue}: whether
   * its guard stores the value it tests in {@link Slots#guardTmp} while the value stays on the
   * operand stack for the parent. A reason that does not park reads its value from locals it
   * already owns, and giving it a scratch local would reserve one nothing loads and shift every
   * later local. And its {@link Family}, which says in which bodies a parking node takes its
   * scratch local.
   */
  enum Refusal {
    /**
     * A column-offset {@link AddDays} / {@link SubDays} some calendar node reads, directly or
     * through further arithmetic: its own result, against the day range the calendar lowering is
     * exact over. Insurance for a consumer, so behind {@link VarkaEmitOptions#guardDayProducers}.
     * The set is hand-picked, not derived: the compiler's {@code dayRange} and
     * {@code compileMonths} bound every other producer at compile time and decline a node they do
     * not know, so a future column-driven producer fails safe until it is taught to both sides.
     */
    DAY_PRODUCER(Family.PRODUCER, true, true, VarkaFusedKernel.STATUS_DAY_PRODUCER),
    /**
     * A column-count {@link AddMonths}: its month count, against the range its magic multiply is
     * exact over, wherever it sits - a bare {@code add_months(d, m)} needs it too. The node's own
     * correctness, so never behind an option (see {@link Analysis#collectRefusals}).
     */
    MONTH_COUNT(Family.SELF, true, true, VarkaFusedKernel.STATUS_MONTH_COUNT),
    /**
     * {@link MakeDate}: a year outside its limits, and in ANSI mode an invalid date. The node's own
     * correctness. It guards out of {@link Slots#makeDateTmp}, so it parks nothing.
     */
    MAKE_DATE(Family.SELF, false, true, VarkaFusedKernel.STATUS_MAKE_DATE),
    /**
     * A FAIL-mode {@link IntArith} (not a long {@code MUL}) or {@link IntNeg}: a lane that
     * overflows, behind {@link VarkaEmitOptions#checkIntOverflow}. The arithmetic parks its
     * operands and result in {@link Slots#intArithTmp}, and {@code emitIntNeg} reads its operand
     * back with {@code dup}, so it parks nothing here. A NULL-mode node checks too, but narrows
     * its own word instead of refusing the batch, so it has no reason.
     */
    INT_OVERFLOW(Family.CHECKED, false, true, VarkaFusedKernel.STATUS_INT_OVERFLOW),
    /**
     * A FAIL-mode floating {@link IntArith} {@code DIV}: a live lane whose divisor is {@code 0.0}
     * or {@code -0.0}, which Spark's ANSI division raises on; and a FAIL-mode {@link IntDivide}
     * or {@link PairRemainder}: a live lane whose divisor is {@code 0}, on which the row engine
     * raises {@code REMAINDER_BY_ZERO} for {@code %} and {@code pmod} and {@code DIVIDE_BY_ZERO}
     * for {@code div}, and for a {@code BIGINT} {@code div} also {@code Long.MIN_VALUE} by
     * {@code -1}, on which it raises {@code ARITHMETIC_OVERFLOW}. The node's own correctness, so
     * never behind an option. The divisor is tested off the operand stack, so it parks nothing.
     */
    DIVIDE_BY_ZERO(Family.SELF, false, true, VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO),
    /**
     * {@link GuardedDay}: the day range, re-armed by the compiler. Unconditional, because the
     * compiler admits the expression on the strength of this check ({@code VARKA-93.md} 3.4).
     */
    DAY_RANGE(Family.REARMED, true, true, VarkaFusedKernel.STATUS_DAY_RANGE),
    /**
     * {@link GuardedRange}: the day guard's twin at either lane, with the bounds it carries - a
     * value the row engine throws on, or a date column outside the column bound (VARKA-379). A
     * {@code NULL}-mode guard is not one: it nulls its lane and declines nothing. And the
     * bounded {@code L2D}'s window and the truncated magic's for {@code D2L} and {@code F2L}, a
     * {@code ConvertLane}'s, checked on its child.
     */
    VALUE_RANGE(Family.REARMED, true, true, VarkaFusedKernel.STATUS_VALUE_RANGE),
    /**
     * {@link DecimalColumn}: a valid slot whose high word is not its low word's sign, or whose
     * value has more digits than the precision (VARKA-347). Spark's answer on such a slot depends
     * on its read path: the Arrow cache's row reader takes the low word unchecked, while
     * {@code ArrowColumnVector}'s accessor raises. The declined batch goes to the fallback, which
     * reads the low word over the cache and through the accessor over any other source
     * (VARKA-365, with one known limit there), so the kernel never computes over a slot that
     * Spark may raise on. Unconditional, as the range guards are. It parks its low words while
     * it compares them.
     */
    DECIMAL_SLOT(Family.REARMED, true, false, VarkaFusedKernel.STATUS_DECIMAL_SLOT),
    /**
     * {@link RoundToScale}: a live lane in its scale's band, a non-integral magnitude between the
     * bound below which the lowering computes the answer and the one from which the answer is
     * the operand (VARKA-346). The node's own correctness, so never behind an option. It reads
     * the magnitude out of its own scratch locals, so it parks nothing.
     */
    ROUNDING_BAND(Family.SELF, false, false, VarkaFusedKernel.STATUS_ROUNDING_BAND),
    /**
     * {@link FloatRemainder}: a live lane whose quotient's magnitude reaches {@code 2^53}, with a
     * finite dividend and a non-zero divisor, past which the lowering's one FMA is not exact
     * (VARKA-346). The node's own correctness, so never behind an option. It reads its operands
     * out of its own scratch locals, so it parks nothing.
     */
    REMAINDER_BAND(Family.SELF, false, false, VarkaFusedKernel.STATUS_REMAINDER_BAND);

    final Family family;
    final boolean parksValue;
    /**
     * Whether Spark itself can raise an error on a row this guard declines. Then the masked
     * driver's all-null shortcut may not skip the batch unless the guarded node reads a column
     * that is null on every row (VarkaBodyEmitter.shortcutColumnSets): Spark evaluates the node
     * on a row whose output another operand makes NULL, and raises. False where the guard only
     * marks what the kernel cannot compute or a slot no well-formed data holds, so that Spark
     * answers the row and a NULL output is already known. A guard that marks a kernel bound and
     * also protects an operation Spark raises on is true.
     */
    final boolean mayBeSparkError;
    /**
     * The status bit a method returns when this reason's guard fires. Stated per reason rather
     * than derived from the ordinal, so reordering the enum moves no emitted constant.
     */
    final int status;

    Refusal(Family family, boolean parksValue, boolean mayBeSparkError, int status) {
      this.family = family;
      this.parksValue = parksValue;
      this.mayBeSparkError = mayBeSparkError;
      this.status = status;
    }

    /**
     * Which bodies give a parking node its scratch local. A {@link #REARMED} node takes one in
     * every body; a node of another family takes one in a body that emits some refusing node of
     * the same family, and in no driver. The rule is per family rather than per node because a
     * body's slot loop can visit nodes it does not emit - the whole kernel's, where frames are
     * not group-local ({@code groupLocalSlots} off, or the byte budget off) - and those arms'
     * bytes are what they are because the planner allocated by family before this enum existed.
     * Allocating per node there moves them; VARKA-83's review measured it.
     */
    enum Family { PRODUCER, SELF, CHECKED, REARMED }
  }

  /**
   * Every node that refuses a batch under these options, with its reason. A node is here exactly
   * when its guard is emitted, so no reader applies an option again: the slot planner allocates
   * the accumulator for a body that emits one of these, a scratch local for one whose reason
   * {@link Refusal#parksValue parks its value}, and keeps the validity word alive of every one,
   * since the collect ANDs the mask with it. Empty on a kernel with nothing to guard, which keeps
   * its slots - and so its bytes - what they would be without the guards. Filled by
   * {@link #collectRefusals()} once every root is analyzed.
   */
  final Map<VarkaVectorIR, Refusal> refusals = new HashMap<>();

  /**
   * Whether a guard sits under a null test over a condition ({@link IsNotNull} or {@link IsNull}).
   * A dense body answers such a test without lowering the condition - true for IS NOT NULL, false
   * for IS NULL - so it would serve a batch whose values the masked body's guard declines; a
   * guard's verdict on a batch must not depend on which body runs, so the kernel is dispatched to
   * the masked methods for every batch, as for {@link #nullsFromValidInputs}. Set by
   * {@link #collectRefusals()}.
   */
  boolean guardUnderNullTest;

  /** The conditions a null test over a condition is over, in topological order. */
  final List<VarkaVectorIR> nullTestedConditions = new ArrayList<>();

  /**
   * Whether the kernel has no dense body: {@link #nullsFromValidInputs}, {@link
   * #guardUnderNullTest}, or a calendar prefix {@link #materialized} for a date some calendar node
   * under a null test over a condition reads, or a local time of {@link #storedLocals} there. A
   * dense body does not lower that condition, so a group that reaches the date or the local time
   * only there would never store what a later group loads. Read at emission, since both are planned
   * per grouping.
   */
  boolean maskedOnly() {
    return nullsFromValidInputs || guardUnderNullTest || storedUnderNullTest();
  }

  private boolean storedUnderNullTest() {
    if ((materialized.isEmpty() && storedLocals.isEmpty()) || nullTestedConditions.isEmpty()) {
      return false;
    }
    Set<VarkaVectorIR> under = new HashSet<>();
    for (VarkaVectorIR condition : nullTestedConditions) {
      collectReached(condition, under);
    }
    for (VarkaVectorIR node : under) {
      if (storedLocals.containsKey(node)
          || (isChrono(node) && materialized.containsKey(chronoChild(node)))) {
        return true;
      }
    }
    return false;
  }

  /**
   * for each node, the chains of {@code IfElse} arms its uses sit under, each innermost last - or
   * the empty list where some use sits under no arm. A use in an {@code IfElse}'s condition sits
   * under the arms the {@code IfElse} is under. A guard on a node with chains condemns the batch
   * only on the lanes some chain selects, the OR of each chain's AND; a guard on a node with no
   * chain condemns as it always has. A chain whose steps include another's selects a subset of its
   * lanes and is not kept, and past {@link #MAX_ARM_CHAINS} chains the node is unqualified.
   *
   * <p>Empty rather than absent is the unqualified answer, and the two are different: absent
   * means the walk has not reached the node. {@link #collectArmContexts} fills it once every
   * root is analyzed, {@link #unqualifyArmCycles} empties a guard's entry where its conditions
   * cannot be emitted before it, and only {@link #armChainsOf} reads it.
   */
  final Map<VarkaVectorIR, List<List<ArmStep>>> armChains = new HashMap<>();

  /**
   * The most arm chains a guard is qualified by: each is a few mask operations more in the body
   * a guard sits in, so a node used under more arms than this is guarded unqualified.
   */
  static final int MAX_ARM_CHAINS = 4;

  /** {@link #condReach} of each condition asked for, kept once walked. */
  private final Map<VarkaVectorIR, Set<VarkaVectorIR>> condReach = new HashMap<>();
  /** {@link #condReachInOrder} of each condition asked for, kept once built. */
  private final Map<VarkaVectorIR, List<VarkaVectorIR>> condReachInOrder = new HashMap<>();

  /**
   * per value node, which word its validity is - see {@link WordOwner}. Filled by
   * {@link #planWordAlgebra()} once every root is analyzed; {@code Cond} nodes have no entry.
   */
  final Map<VarkaVectorIR, WordOwner> wordOwner = new HashMap<>();
  /**
   * per value node whose word is a pure function of the inputs' bitmaps, the expression it
   * denotes - see {@link WordExpr}. A value node absent here has a computed word ({@code IfElse},
   * {@code MakeDate}, or anything over one of those).
   */
  final Map<VarkaVectorIR, WordExpr> pureWord = new HashMap<>();

  /**
   * per output position, the whole-batch bitmap expression the masked driver writes for that
   * root, or null where the root keeps its per-group write - a {@code Cond}, a root whose word
   * is computed, a root whose expression mixes AND and OR, or every root when
   * {@link VarkaEmitOptions#validityByBitmap} is off. Filled by {@link #planBitmapPass}.
   */
  BitmapPass[] served;
  /** The runs of the kernel's batch arguments, in layout order, and each by its node. */
  List<VarkaBatchArgs.Program> batchArgs = List.of();
  Map<VarkaVectorIR, VarkaBatchArgs.Program> programOf = Map.of();
  /** The inputs whose index maps the driver writes ({@link VarkaZoneIndexMap}), in map order. */
  final List<Integer> indexMaps = new ArrayList<>();
  /** How many value roots the pass declined for a mixed AND/OR tree - the safety net in
   *  VARKA-70.md 3.1, which the suite holds at zero over its fixtures. */
  int declinedBitmapRoots;

  /**
   * Whether some node turns valid inputs into a null output (non-ANSI {@code MakeDate}). The
   * dense body assumes valid in, valid out - it writes no per-lane validity - so a kernel with
   * such a node is dispatched to the masked methods for every batch; a null-free input costs the
   * masked body only a constant all-true word.
   */
  boolean nullsFromValidInputs;

  /**
   * The dates whose civil-from-days prefix outputs in two or more loop-method groups decompose,
   * under {@link VarkaEmitOptions#materializeChronoPrefix} (VARKA-198). The first such group
   * computes the prefix once per lane group and stores its vectors into a scratch region the
   * caller passes to {@code run}; the later groups load them in place of the prefix. Keyed by
   * the date, the dense fragment key's child: the values are the same whatever validity word a
   * consumer's output carries, since a masked body computes every lane group and the masks
   * inside the prefix are the carries' own. Set per grouping by {@code VarkaLoopEmitter.emit},
   * because a regroup can move a crossing; empty for every other emission, whose bytes and
   * descriptors are then unchanged.
   */
  Map<VarkaVectorIR, Materialized> materialized = Map.of();

  /**
   * How many consecutive groups each sub-driver ("stage") calls under
   * {@link VarkaEmitOptions#splitDriver}, or 0 where the driver calls every group itself. Set per
   * build by {@code VarkaLoopEmitter.emit}, from the measured driver of a build before, and 0 for
   * every emission whose drivers fit, whose bytes are then unchanged (`VARKA-190.md` 11).
   */
  int stageGroups = 0;

  /**
   * One materialized prefix: the group that computes and stores it, its region in the scratch,
   * whether any group's tail reads the March month (so the producer keeps that step where
   * {@code elideChronoMonth} would drop it), and every group that touches the region.
   */
  record Materialized(int producer, int region, boolean needsMonth, Set<Integer> groups) {}

  /**
   * The local times that outputs in two or more loop-method groups read, under {@link
   * VarkaEmitOptions#materializeZoneLocal} and a zone's table (VARKA-692). The first such group
   * computes one and stores it into the scratch, as a prefix of {@link #materialized} is, and the
   * later groups load it in place of its operand, its two gathers and its add. Planned per
   * grouping with the prefixes, and empty for every other emission.
   */
  Map<VarkaVectorIR, StoredLocal> storedLocals = Map.of();

  /**
   * One stored local time: the group that computes it, its plane of the scratch, counted from the
   * first after the materialized prefixes', and every group that reads it.
   */
  record StoredLocal(int producer, int plane, Set<Integer> groups) {}

  /** The vectors one region holds: the prefix's {@code t[0..5]}, the day count included. */
  static final int SCRATCH_VECTORS = 6;

  private final Map<VarkaVectorIR, Integer> height = new HashMap<>();
  /** The union of every node's columns: unreferenced inputs get no locals and no state. */
  long referencedColumns = 0L;

  /**
   * The inputs read as a {@link BoolColumn}: their data buffer is a bitmap of one bit a row, so it
   * is mapped at {@code (length + 7) / 8} bytes and not at a lane's width a row.
   */
  long boolInputs = 0L;
  /**
   * The inputs read as a {@link DecimalColumn}: their data buffer is Arrow's sixteen-byte decimal
   * slots, so it is mapped at {@code length * 16} bytes and not at the long lane's eight a row.
   */
  long decimalInputs = 0L;
  /**
   * The inputs read as a {@link ColumnRef}, kept beside {@link #decimalInputs} so that one
   * column read both as a decimal and as a plain long, two strides over one buffer, is refused.
   */
  private long valueInputs = 0L;
  /**
   * The inputs of {@link #decimalInputs} read as a 64-bit {@link DecimalColumn} and as a 128-bit
   * column's {@link DecimalWord}s, kept apart so that a column read both ways is refused, and
   * each word column's precision, which both its words must carry: the pair's load and check
   * are one a column, and two precisions would plan two of them over one buffer.
   */
  private long longDecimalInputs = 0L;
  private long wordInputs = 0L;
  private final Map<Integer, Integer> wordPrecision = new HashMap<>();
  private int opNodes = 0;

  Analysis(int numInputs, int numLiterals, VarkaEmitOptions options, VarkaKernelPlan plan) {
    this.numInputs = numInputs;
    this.numLiterals = numLiterals;
    this.options = options;
    this.plan = plan;
    this.lane = plan.lane();
    this.lanes = plan.lanes();
    this.divider = Divider.of(this);
  }

  /** Takes the layout {@code VarkaLoopEmitter.emit} made over the outputs its caller passed. */
  void setBatchArgs(List<VarkaBatchArgs.Program> programs) {
    batchArgs = programs;
    programOf = new HashMap<>();
    for (VarkaBatchArgs.Program program : programs) {
      programOf.put(program.node(), program);
      if (VarkaZoneLowering.readsIndexMap(program.node(), options)) {
        int column = VarkaBatchArgs.operandColumn(program.node());
        if (!indexMaps.contains(column)) {
          indexMaps.add(column);
        }
      }
    }
  }

  void analyzeRoot(VarkaVectorIR root) {
    // A Cond root is legal: it emits this output's selection bitmap into dstValidity, with the
    // dstData slot unused (see the class doc). Value positions below a root still reject
    // conditions via requireValue.
    analyze(root);
    // The message keeps the constant's name whatever the option's value, since the fuzzer's
    // steering and its budget skip match on "MAX_CHAIN_DEPTH=", and names the option beside it.
    int cap = VarkaEmitBudget.chainDepthExcess(options, root, height::get);
    if (cap != 0) {
      throw VarkaErrors.illegalArgument("chain deeper than MAX_CHAIN_DEPTH="
          + cap + " (the maxChainDepth emit option)");
    }
  }

  /**
   * The context walk: assigns every node the arm chains its uses sit under, by the rule in
   * {@code VARKA-79.md} 3.3 widened to several chains: a guard condemns only where some arm that
   * uses its node is live, and stays unqualified where a use sits under no arm.
   *
   * <p>It is its own walk rather than a stack in {@link #analyze}, because that one memoises
   * on {@code analyzed} and returns on a repeated node without descending: a node used twice
   * would have its subtree's context recorded from the first use only. Here a node reached by a
   * chain it does not yet cover takes the chain and pushes it down its subtree; one reached with
   * no chain, or past {@link #MAX_ARM_CHAINS}, is demoted to the empty list and the demotion is
   * pushed down. That terminates because a node's covered lanes only grow, from unvisited through
   * its chains to empty, and the chains are drawn from the finitely many arm paths of the DAG.
   *
   * <p>A two-output shape that shares a division under arms of different conditions, as in
   * {@code IF(y = 0, 0, x / y)} beside {@code CASE WHEN y <> 0 THEN x / y ELSE x END}, keeps
   * both arms: with the one chain the walk once kept, the node fell to the empty list and its
   * guard condemned every live zero divisor, every batch of such data declining.
   *
   * <p>A condition's subtree is entered with the chain its {@code IfElse} is reached by: an
   * {@code IfElse} computes its condition on every lane it is itself computed on, and its value
   * reaches a consumer only on the lanes that chain selects, which are the lanes Spark evaluates
   * the condition on. So a guard inside a condition condemns under the enclosing arms only, and is
   * unqualified where the {@code IfElse} sits under none. A pass after the walk then unqualifies a
   * node that sits inside the condition of an arm one of its chains runs through.
   */
  void collectArmContexts(List<VarkaVectorIR> outputs) {
    roots = List.copyOf(outputs);
    for (VarkaVectorIR root : outputs) {
      assignArmChain(root, List.of());
    }
    // A node inside the condition of an arm it is qualified by is computed while that condition
    // is, before the condition's word exists, so its guard cannot read it: such a node is
    // unqualified. A node inside the IfElse's condition that is also used under its arm keeps the
    // one chain the condition has, which the arm's longer chain contains, and is not one of these.
    for (Map.Entry<VarkaVectorIR, List<List<ArmStep>>> e : armChains.entrySet()) {
      VarkaVectorIR node = e.getKey();
      boolean inOwnCondition = false;
      for (List<ArmStep> chain : e.getValue()) {
        for (ArmStep step : chain) {
          inOwnCondition |= condReach(step.node().cond()).contains(node);
        }
      }
      if (inOwnCondition) {
        e.setValue(List.of());
      }
    }
  }

  /**
   * Unqualifies the guards whose arm conditions cannot all be emitted before them. A guard of
   * several chains reads, where its node is computed, the condition of every step of its chains,
   * so the body emits those conditions ahead of its outputs ({@code
   * VarkaBodyEmitter.emitArmConditionsFirst}); a condition computes every node inside it, so a
   * guard of several chains inside one needs its own conditions emitted before it. Where guards
   * need each other so in a cycle, no order emits each condition before the guards inside it: g's
   * chain condition holds h and h's holds g, each sitting under an arm nested in the other's
   * condition, which a DAG admits. The body once read a mask local never stored there, and the
   * class failed to verify. Every guard on such a cycle is unqualified, as a guard inside its own
   * chain's condition is ({@link #collectArmContexts}): it condemns wherever its node is
   * computed, which declines more batches and never answers one wrongly.
   *
   * <p>Runs after {@link #collectRefusals}, since only a guard's chains are emitted first. A
   * body's chains are a subset of these ({@link #armChainsIn}), so no body has a cycle once the
   * kernel has none.
   */
  void unqualifyArmCycles() {
    var guards = new ArrayList<VarkaVectorIR>();
    for (VarkaVectorIR node : topoOrder) {
      if (refusals.containsKey(node) && armChainsOf(node).size() > 1) {
        guards.add(node);
      }
    }
    if (guards.size() < 2) {
      return;
    }
    // needs.get(g): the guards of several chains computed inside g's chain conditions.
    Map<VarkaVectorIR, List<VarkaVectorIR>> needs = new HashMap<>();
    for (VarkaVectorIR g : guards) {
      Set<VarkaVectorIR> inside = new HashSet<>();
      for (List<ArmStep> chain : armChainsOf(g)) {
        for (ArmStep step : chain) {
          inside.addAll(condReach(step.node().cond()));
        }
      }
      var needed = new ArrayList<VarkaVectorIR>();
      for (VarkaVectorIR h : guards) {
        if (!h.equals(g) && inside.contains(h)) {
          needed.add(h);
        }
      }
      needs.put(g, needed);
    }
    // A guard is on a cycle where it needs itself through the others. Decided for every guard
    // before any is unqualified, so the answer does not depend on the order they are visited in.
    var onCycle = new ArrayList<VarkaVectorIR>();
    for (VarkaVectorIR g : guards) {
      Set<VarkaVectorIR> seen = new HashSet<>();
      var pending = new ArrayList<>(needs.get(g));
      while (!pending.isEmpty() && !seen.contains(g)) {
        VarkaVectorIR h = pending.remove(pending.size() - 1);
        if (seen.add(h)) {
          pending.addAll(needs.get(h));
        }
      }
      if (seen.contains(g)) {
        onCycle.add(g);
      }
    }
    for (VarkaVectorIR g : onCycle) {
      armChains.put(g, List.of());
    }
  }

  /**
   * The nodes inside {@code cond}, {@code cond} included: what computing the condition computes.
   * The same in every body, so walked once per condition.
   */
  Set<VarkaVectorIR> condReach(VarkaVectorIR cond) {
    return condReach.computeIfAbsent(cond, c -> {
      Set<VarkaVectorIR> under = new HashSet<>();
      collectReached(c, under);
      return under;
    });
  }

  /** {@link #condReach} in {@link #topoOrder}'s order, children before parents. */
  List<VarkaVectorIR> condReachInOrder(VarkaVectorIR cond) {
    return condReachInOrder.computeIfAbsent(cond, c -> {
      Set<VarkaVectorIR> under = condReach(c);
      var ordered = new ArrayList<VarkaVectorIR>(under.size());
      for (VarkaVectorIR node : topoOrder) {
        if (under.contains(node)) {
          ordered.add(node);
        }
      }
      return List.copyOf(ordered);
    });
  }

  private void assignArmChain(VarkaVectorIR node, List<ArmStep> chain) {
    List<List<ArmStep>> existing = armChains.get(node);
    if (existing != null && existing.isEmpty()) {
      return;
    }
    List<List<ArmStep>> next;
    if (chain.isEmpty()) {
      next = List.of();
    } else if (existing == null) {
      next = List.of(chain);
    } else {
      for (List<ArmStep> had : existing) {
        if (chain.containsAll(had)) {
          return;
        }
      }
      var grown = new ArrayList<List<ArmStep>>();
      for (List<ArmStep> had : existing) {
        if (!had.containsAll(chain)) {
          grown.add(had);
        }
      }
      grown.add(chain);
      next = grown.size() > MAX_ARM_CHAINS ? List.of() : List.copyOf(grown);
    }
    armChains.put(node, next);
    List<ArmStep> pushed = next.isEmpty() ? List.of() : chain;
    if (node instanceof IfElse n) {
      assignArmChain(n.cond(), pushed);
      assignArmChain(n.thenNode(), extend(pushed, n, true));
      assignArmChain(n.elseNode(), extend(pushed, n, false));
    } else {
      for (VarkaVectorIR child : childrenOf(node)) {
        assignArmChain(child, pushed);
      }
    }
  }

  private static List<ArmStep> extend(List<ArmStep> chain, IfElse node, boolean thenBranch) {
    if (chain.isEmpty()) {
      return List.of(new ArmStep(node, thenBranch));
    }
    List<ArmStep> longer = new ArrayList<>(chain);
    longer.add(new ArmStep(node, thenBranch));
    return List.copyOf(longer);
  }

  /**
   * The arm chains to qualify {@code node}'s guard by, ORed: empty where the guard stays
   * unqualified. Behind {@link VarkaEmitOptions#guardUnderArm} so the change is measurable
   * against its own absence, the way every other guard decision here is. A guard over a column's
   * stored values keeps a single chain only: with several it stays unqualified, so that a loop
   * keeps it as the lane-wise min and max of {@link #accumulatesRange}.
   *
   * <p>A {@link DecimalColumn}'s slot check is never qualified (VARKA-347). Its failure is a read
   * of the column, not of a value an arm computes, and Spark reads a column where it first
   * references it: a filter's generated code evaluates every column its predicate references
   * before the predicate ({@code FilterExec.genPredicate}), so a bad slot in an arm Spark does not
   * take still raises there. Declining whatever the arm is never computes where Spark raises, and
   * it costs only batches holding a slot Spark's own writer never writes.
   */
  List<List<ArmStep>> armChainsOf(VarkaVectorIR node) {
    if (!options.guardUnderArm() || node instanceof DecimalColumn
        || node instanceof DecimalWord) {
      return List.of();
    }
    List<List<ArmStep>> chains = armChains.get(node);
    if (chains == null || (chains.size() > 1 && guardsStoredValues(node))) {
      return List.of();
    }
    return chains;
  }

  /**
   * {@link #armChainsOf} in one body: the chains whose arms the body emits, {@code reach} being
   * the body's planned emitted set ({@code Slots.emittedBody}), not its outputs' full subtrees.
   * A node shared by outputs of two groups is computed and guarded in each, and a chain through
   * the other group's arms has no condition in this body; that group's own guard condemns there,
   * so the kernel's status still ORs every chain.
   *
   * <p>Not inside a date whose prefix is materialized ({@link #materialized}), nor inside a local
   * time of {@link #storedLocals}: a group that loads either computes neither its operand nor the
   * guards under it, which the producing group ran for it. A chain this body would drop is then
   * guarded nowhere, and a lane only that chain's arm takes would read an unchecked value, so such
   * a guard stays unqualified in the body that computes it: it declines more batches and never
   * answers one wrongly.
   */
  List<List<ArmStep>> armChainsIn(VarkaVectorIR node, Set<VarkaVectorIR> reach) {
    List<List<ArmStep>> chains = armChainsOf(node);
    if (chains.size() < 2 || reach == null) {
      return chains;
    }
    var kept = new ArrayList<List<ArmStep>>();
    for (List<ArmStep> chain : chains) {
      boolean emitted = true;
      for (ArmStep step : chain) {
        emitted &= reach.contains(step.node());
      }
      if (emitted) {
        kept.add(chain);
      }
    }
    if (kept.size() < chains.size()
        && (computedUnder(materialized.keySet(), node)
            || computedUnder(storedLocals.keySet(), node))) {
      return List.of();
    }
    return List.copyOf(kept);
  }

  /** Whether {@code node} is one of {@code stored} or is computed inside one. */
  private static boolean computedUnder(Set<VarkaVectorIR> stored, VarkaVectorIR node) {
    for (VarkaVectorIR root : stored) {
      Set<VarkaVectorIR> under = new HashSet<>();
      collectReached(root, under);
      if (under.contains(node)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code node}'s guard checks a column's stored values, null rows included: the column
   * bound, the int-lane {@code FAIL} {@link GuardedRange} over a bare {@link ColumnRef} with the
   * bounds {@link VarkaChrono#CONTRACT_MIN_DAYS} and {@link VarkaChrono#CONTRACT_MAX_DAYS} that
   * {@code VarkaRangeAnalysis.guardColumns} wraps a date column in (VARKA-379). Every other guard
   * ANDs its condemning mask with the lanes' validity, so that a null lane's undefined value cannot
   * condemn the batch; this one does not, because turning the validity word into a lane mask costs
   * a cheap kernel more than its own work on AVX2, and a null row a Spark writer filled holds day
   * 0, inside the bound. A far day stored under a null declines the batch to the row engine, which
   * answers it: slower, never wrong ({@code VARKA-379.md} 11.3). Told by its bounds as well as its
   * shape, so that a range guard over a column with any other bounds - the IR grammar draws them,
   * over null lanes the harness poisons - keeps the qualified form, as does the long lane, where
   * the {@code TIME} family's guards sit and AVX2 has no 64-bit min or max for
   * {@link Slots#rangeAcc}.
   */
  static boolean guardsStoredValues(VarkaVectorIR node) {
    return node instanceof GuardedRange g && g.mode() == Overflow.FAIL
        && g.child() instanceof ColumnRef c
        && c.lane() == VarkaVectorIR.LaneType.INT
        && g.lo() == VarkaChrono.CONTRACT_MIN_DAYS && g.hi() == VarkaChrono.CONTRACT_MAX_DAYS;
  }

  /**
   * Whether {@code node}'s guard is kept as a lane-wise min and max in a loop body
   * ({@link Slots#rangeAcc}) rather than as two compares a lane group: a stored-value guard
   * ({@link #guardsStoredValues}) in a loop method, where no arm qualifies it. The epilogue, one
   * pass, keeps the compares and the bounds mask's AND; a guard under arms keeps them so its mask
   * can be ANDed with the arm's condition, which a min cannot be without a blend; and so does an
   * int-lane guard of a kernel driven at the long lane.
   */
  boolean accumulatesRange(VarkaVectorIR node, boolean loop) {
    // Not at the int lane of a kernel driven at the long one: the accumulators are the driving
    // lane's vectors, and an int vector's upper lanes, which are not the group's rows, would
    // reach the min.
    return loop && guardsStoredValues(node) && armChainsOf(node).isEmpty()
        && laneOf(node) == lane;
  }

  /**
   * Fills {@link #refusals} over the topological order, one exhaustive switch deciding every kind,
   * so that a new node type has to say whether it refuses. A column-count {@link AddMonths} is a
   * {@link Refusal#MONTH_COUNT}, not a {@link Refusal#DAY_PRODUCER}: its check is on its own month
   * count, which its own magic multiply is exact only over, so it is the node's correctness rather
   * than a consumer's insurance - the {@link MakeDate} criterion exactly. It also has to be
   * unconditional because the compiler reads the guard as established fact: {@code dayRange}
   * answers {@code Bounded} for a column count, and composes that interval with whatever shifts
   * it, without being able to see {@link VarkaEmitOptions#guardDayProducers}. Behind the option
   * the guard would vanish while the compile-time bound stayed, which is a wrong answer rather
   * than a slower one.
   */
  void collectRefusals() {
    // The nodes some calendar node reads, directly or through further arithmetic: where a
    // column-offset day producer is one a consumer relies on. Each node is walked once.
    Set<VarkaVectorIR> underChrono = new HashSet<>();
    if (options.guardDayProducers()) {
      for (VarkaVectorIR node : topoOrder) {
        if (isChrono(node)) {
          collectReached(chronoChild(node), underChrono);
        }
      }
    }
    for (VarkaVectorIR node : topoOrder) {
      switch (node) {
        case AddDays n -> {
          if (underChrono.contains(node) && !(n.offset() instanceof LiteralSlot)) {
            refuse(node, Refusal.DAY_PRODUCER);
          }
        }
        case SubDays n -> {
          if (underChrono.contains(node) && !(n.offset() instanceof LiteralSlot)) {
            refuse(node, Refusal.DAY_PRODUCER);
          }
        }
        case AddMonths n -> {
          if (!(n.months() instanceof LiteralSlot)) {
            refuse(node, Refusal.MONTH_COUNT);
          }
        }
        case MakeDate n -> refuse(node, Refusal.MAKE_DATE);
        // A checked MUL at the long lane never reaches here: the emitter has no 64-bit test for
        // it, so the compiler declines it and emitIntArith throws if one ever did - the guard is
        // defensive rather than load-bearing there, and the reason this condition reads the
        // lane. At the int lane the product's high word is the test (VARKA-95), and a narrow
        // MUL's product of two narrow operands is exact in the int lane, so the widened arm
        // checks it with the lane's own range compare, and the native arm would widen it - each
        // needs its refusal like any other checked node.
        // A floating division's zero test under FAIL is its own correctness, so it is never
        // behind checkIntOverflow; no other floating node has a check.
        case IntArith n when n.laneType().isFloating() -> {
          if (n.op() == IntOp.DIV && n.mode() == Overflow.FAIL) {
            refuse(node, Refusal.DIVIDE_BY_ZERO);
          }
        }
        // An integral division's zero test under FAIL is the same reason; on the declined batch
        // the row engine raises REMAINDER_BY_ZERO for REM and PMOD, DIVIDE_BY_ZERO for QUOT.
        case IntDivide n -> {
          if (n.mode() == Overflow.FAIL) {
            refuse(node, Refusal.DIVIDE_BY_ZERO);
          }
        }
        case PairRemainder n -> {
          if (n.mode() == Overflow.FAIL) {
            refuse(node, Refusal.DIVIDE_BY_ZERO);
          }
        }
        case IntArith n -> {
          if (checksIntOverflow(n) && n.mode() == Overflow.FAIL
              && (n.op() != IntOp.MUL || n.laneType() != VarkaVectorIR.LaneType.LONG)) {
            refuse(node, Refusal.INT_OVERFLOW);
          }
        }
        case IntNeg n -> {
          if (checksIntOverflow(n) && n.mode() == Overflow.FAIL) {
            refuse(node, Refusal.INT_OVERFLOW);
          }
        }
        case GuardedDay n -> refuse(node, Refusal.DAY_RANGE);
        // A NULL guard nulls the lanes outside its bounds, as a NULL IntArith does, and like it
        // declines nothing.
        case GuardedRange n -> {
          if (n.mode() == Overflow.FAIL) {
            refuse(node, Refusal.VALUE_RANGE);
          }
        }
        case DecimalColumn n -> refuse(node, Refusal.DECIMAL_SLOT);
        // Both words carry the check, since whichever a body visits first emits it; the pair
        // says which refusal that is, and is never walked itself.
        case DecimalWord n -> refuse(node, n.pair().refusal());
        case DecimalPair n -> throw pairNotWalked(n);
        // Everything else computes every lane it is given. Written out rather than defaulted.
        case ColumnRef n -> { }
        case LiteralSlot n -> { }
        case WidenLane n -> { }
        // The bounded L2D is exact over |v| <= 2^51 alone, so a lane past it declines the batch,
        // as a FAIL range guard's does (VarkaConversionLowering); every other form is whole-range.
        case ConvertLane n -> {
          if (VarkaConversionLowering.takesMagic(this, n)) {
            refuse(node, Refusal.VALUE_RANGE);
          }
        }
        // A floor or a ceiling to the long lane takes the bounded MAGIC arm under
        // wideConversionForm, exact over |x| < 2^51 alone, so a lane outside it declines the
        // batch as the bounded L2D's does (VarkaRoundingLowering, VARKA-344 2.4). The default
        // and the ANSI guard are the node's own, and neither is an emission-level refusal.
        case RoundToIntegral n -> {
          if (VarkaRoundingLowering.takesMagic(this, n)) {
            refuse(node, Refusal.VALUE_RANGE);
          }
        }
        case ReinterpretLane n -> { }
        case NarrowLane n -> { }
        case WidenDecimal n -> { }
        case InterleaveDecimal n -> { }
        case NextDay n -> { }
        case TruncDateDynamic n -> { }
        case DateDiff n -> { }
        case Greatest n -> { }
        case Least n -> { }
        case IfElse n -> { }
        case CondValue n -> { }
        case NullValue n -> { }
        case BoolOutput n -> { }
        case DayOfWeek n -> { }
        case WeekDay n -> { }
        case DayOfWeekIso n -> { }
        case ThursdayOf n -> { }
        case Year n -> { }
        case Month n -> { }
        case DayOfMonth n -> { }
        case Quarter n -> { }
        case DayOfYear n -> { }
        case LastDay n -> { }
        case TruncDate n -> { }
        case WeekOfYear n -> { }
        case ConstDivide n -> { }
        case BoundedDivide n -> { }
        case ClockField n -> { }
        case BitOp n -> { }
        case BitCount n -> { }
        case MathUnary n -> { }
        case Fma n -> { }
        case FloatRemainder n -> refuse(node, Refusal.REMAINDER_BAND);
        case TableLookup n -> { }
        case MathBinary n -> { }
        case MathFinish n -> { }
        case RoundToScale n -> {
          if (VarkaScaleRoundingLowering.hasBand(n)) {
            refuse(node, Refusal.ROUNDING_BAND);
          }
        }
        case CanonicalFloat n -> { }
        case CanonicalBits n -> { }
        case HashStep n -> { }
        case ToLocal n -> { }
        case ToInstant n -> { }
        case ToInstantKept n -> { }
        // A product never reaches here, lowered first (analyzeRoot throws); a constant checks
        // nothing.
        case VarkaDecimalNodes.WideMul n -> { }
        case VarkaDecimalNodes.ScaleDown n -> { }
        case VarkaDecimalNodes.PairMul n -> { }
        case VarkaLeafNodes.WordConst n -> { }
        case Compare n -> { }
        case NullSafeEqual n -> { }
        case BoolColumn n -> { }
        case BoolCompare n -> { }
        case CondIf n -> { }
        case BoolNullSafeEq n -> { }
        case CondConst n -> { }
        case And n -> { }
        case Or n -> { }
        case Not n -> { }
        case CrossLane n -> { }
        case IsNotNull n -> { }
        case IsNull n -> { }
        case InRanges n -> { }
      }
    }
    if (!refusals.isEmpty() && !nullTestedConditions.isEmpty()) {
      Set<VarkaVectorIR> under = new HashSet<>();
      for (VarkaVectorIR condition : nullTestedConditions) {
        collectReached(condition, under);
      }
      for (VarkaVectorIR node : under) {
        if (refusals.containsKey(node)) {
          guardUnderNullTest = true;
        }
      }
    }
  }

  /**
   * The narrow ring nodes whose value this emission reduces where it is computed, rather than
   * leaving the unreduced int to a consumer that can take it: an add, subtract, multiply or
   * negate over {@code TINYINT} or {@code SMALLINT} operands whose check this emission does not
   * emit, or a narrow pick, whose result some node that is not another ring node reads.
   * Reduction modulo the narrow width is a ring homomorphism, and a blend only picks lanes, so
   * an int operation chain over sign-extended narrow values needs one reduction only at its
   * first non-ring reader - a compare, an {@code abs}, a range guard, a widening, a store - and
   * a chain {@code (a + b) * c - d} over bytes is therefore int adds and multiplies and no
   * interior narrowing at all ({@code VARKA-329.md} 4.2). A store reduces by its own conversion,
   * so a root needs none; a checked node is not a ring node ({@link #isNarrowRing}). A wrapping
   * {@code abs} is in this set wherever it is: its result is not a ring value.
   *
   * <p>Only the widened arm's emission needs these reductions; on the narrow lane the lane
   * operation is the reduction and {@code emitWrapToNarrow} emits nothing.
   */
  final Set<VarkaVectorIR> wrapAt = new HashSet<>();

  /** Fills {@link #wrapAt}; called with {@link #collectRefusals()} once every root is analyzed. */
  void collectWraps() {
    for (VarkaVectorIR parent : topoOrder) {
      // A wrapping narrow `abs` at the int lane leaves 128 for -128, which no reader may take:
      // it is not congruent-safe as an operand, so it reduces its own result wherever it is.
      if (parent instanceof IntNeg n && n.abs() && loweredUnchecked(n, n.laneType())) {
        wrapAt.add(parent);
      }
      boolean ring = isNarrowRing(parent);
      if (ring) {
        continue;
      }
      for (VarkaVectorIR child : childrenOf(parent)) {
        if (isNarrowRing(child)) {
          wrapAt.add(child);
        }
      }
    }
  }

  /**
   * Whether {@code node} is one of the operations reduction modulo a narrow width commutes with:
   * a narrow pick ({@code IfElse}), or a narrow add, subtract, multiply or negate whose check is
   * not emitted, which is a
   * {@code LEGACY} one and also a {@code FAIL} or {@code NULL} one under an emission that turned
   * {@code checkIntOverflow} off - that arm promises the same node cheaper, so the checked node
   * reduces at its lane's width exactly as a wrapping one does, where the plain int operation
   * alone would leave the exact value of, say, {@code 127Y + 1Y}. A checked node is not a ring
   * node, because its range compare reads the exact narrow value, which is what keeps an
   * overflowing intermediate from hiding behind a later wrap. No node of the int or long lanes
   * is one either: their reductions are the lane's own. The node states which kind it is in its
   * {@link VarkaNodeProps#ring()}; whether its check is emitted is this analysis's to decide.
   */
  private boolean isNarrowRing(VarkaVectorIR node) {
    return switch (node.props().ring()) {
      case VarkaNodeProps.Ring.Never _ -> false;
      case VarkaNodeProps.Ring.Pick _ -> node.laneType().isNarrow();
      // A narrow node left unchecked wraps: a WRAP one, or one whose check the options drop.
      case VarkaNodeProps.Ring.Arith _ -> node.laneType().isNarrow() && !checksIntOverflow(node);
    };
  }

  /** Whether {@code node}, of {@code lane}, wraps in the emitted kernel. */
  private boolean loweredUnchecked(VarkaVectorIR node, VarkaVectorIR.LaneType lane) {
    return lane.isNarrow() && !checksIntOverflow(node);
  }

  /**
   * Whether {@code node} is emitted with its overflow check: it is one whose emission reads
   * {@link VarkaEmitOptions#checkIntOverflow} ({@link #readsCheckIntOverflow}), and the option is
   * on. Every read of the option asks it: the {@code FAIL} refusals, the check's scratch in
   * {@link Slots}, {@link #loweredUnchecked} and {@link #isNarrowRing}.
   */
  boolean checksIntOverflow(VarkaVectorIR node) {
    return options.checkIntOverflow() && readsCheckIntOverflow(node);
  }

  /**
   * Whether {@code node}'s emission depends on {@link VarkaEmitOptions#checkIntOverflow}, as the
   * node states in {@link VarkaNodeProps#intOverflowCheck()}: an int add, subtract, multiply,
   * negation or abs in Spark's ANSI evaluation ({@code FAIL}), or an add, subtract or multiply
   * in its TRY evaluation ({@code NULL}), whose overflow check the option emits or leaves out.
   * The option's reads go through it - the check's scratch in {@link Slots}, and whether a narrow
   * node reduces as a ring node ({@link #loweredUnchecked}, {@link #isNarrowRing}) - and
   * {@link Refusal#INT_OVERFLOW} is its {@code FAIL} half. A {@code WRAP} node has no check to
   * skip, and neither has a floating division: its {@code FAIL} or {@code NULL} mode is the zero
   * test, which the option does not read.
   */
  static boolean readsCheckIntOverflow(VarkaVectorIR node) {
    return node.props().intOverflowCheck();
  }

  /** Whether a node under {@code roots} is one {@link #readsCheckIntOverflow} names. */
  static boolean anyReadsCheckIntOverflow(List<VarkaVectorIR> roots) {
    var reached = new HashSet<VarkaVectorIR>();
    for (VarkaVectorIR root : roots) {
      collectReached(root, reached);
    }
    return reached.stream().anyMatch(Analysis::readsCheckIntOverflow);
  }

  /** Adds {@code node} and everything under it to {@code into}, each node once. */
  static void collectReached(VarkaVectorIR node, Set<VarkaVectorIR> into) {
    if (into.add(node)) {
      for (VarkaVectorIR child : childrenOf(node)) {
        collectReached(child, into);
      }
    }
  }

  /**
   * A {@link DecimalPair} reached a walk: it is the projection key of a column's two words, held
   * by no tree, so one in an operand position is a construction error.
   */
  static RuntimeException pairNotWalked(DecimalPair pair) {
    return VarkaErrors.illegalArgument("a decimal pair is read through its words, never as an "
        + "operand: " + VarkaVectorIR.canonical(pair));
  }

  /** Records {@code node}'s reason, refusing a node that two rules would give two reasons. */
  private void refuse(VarkaVectorIR node, Refusal reason) {
    Refusal had = refusals.put(node, reason);
    if (had != null && had != reason) {
      throw VarkaErrors.illegalState(node + " refuses for both " + had + " and " + reason);
    }
  }

  private static void requireValue(VarkaVectorIR node, String position) {
    if (node instanceof Cond) {
      throw VarkaErrors.illegalArgument(
          "condition node " + node + " in a value position (" + position + ")");
    }
  }

  /**
   * Fills {@link #wordOwner} and {@link #pureWord} over the topological order, children
   * first, so every node sees its children's entries. Both fold the node's
   * {@link VarkaNodeProps#validity()}, the rule {@code Slots.planWordRef} folds too, so the three
   * agree by construction: AND for the null-intolerant nodes, OR for the null-skipping pick, an
   * alias for every unary node, and nothing for a node that computes its word.
   */
  void planWordAlgebra() {
    for (VarkaVectorIR node : topoOrder) {
      if (node instanceof Cond && !(node instanceof BoolColumn)) {
        continue;
      }
      wordOwner.put(node, ownerOf(node));
      WordExpr pure = pureOf(node);
      if (pure != null) {
        pureWord.put(node, pure);
      }
    }
  }

  /**
   * Decides which prefixes {@code groups} materialize: those that two or more groups decompose,
   * under the option, the fragment sharing it builds on and the byte budget whose per-group
   * methods it needs. The producer is the first group in order, since the driver runs the loop
   * methods in group order and the epilogues after them in the same order, so a later group's
   * loads always follow the producer's stores over the same rows. A date only one group
   * decomposes is left as it is: within a group the fragment sharing already computes it once.
   * The local times of {@link #storedLocals} are decided here too, by the same rule.
   */
  void planMaterialized(List<VarkaVectorIR> outputs, List<List<Integer>> groups) {
    bodyUses.clear();
    materialized = Map.of();
    storedLocals = planStoredLocals(outputs, groups);
    // Not in a kernel that converts between lanes: the scratch is laid out by the driving lane's
    // stride, and the prefix's vectors are the int species' (`VARKA-28.md` 9).
    if (!options.materializeChronoPrefix() || !options.shareChronoPrefix()
        || options.methodByteBudget() <= 0 || groups.size() < 2 || mixed()) {
      return;
    }
    Map<VarkaVectorIR, Set<Integer>> touching = new LinkedHashMap<>();
    Map<VarkaVectorIR, Boolean> month = new HashMap<>();
    for (int g = 0; g < groups.size(); g++) {
      Set<VarkaVectorIR> seen = new HashSet<>();
      for (int o : groups.get(g)) {
        collectPrefixes(outputs.get(o), g, seen, touching, month);
      }
    }
    Map<VarkaVectorIR, Materialized> planned = new LinkedHashMap<>();
    int region = 0;
    for (Map.Entry<VarkaVectorIR, Set<Integer>> e : touching.entrySet()) {
      if (e.getValue().size() < 2) {
        continue;
      }
      int producer = java.util.Collections.min(e.getValue());
      planned.put(e.getKey(), new Materialized(producer, region++, month.get(e.getKey()),
          Set.copyOf(e.getValue())));
    }
    if (!planned.isEmpty()) {
      materialized = planned;
    }
  }

  /**
   * {@link #storedLocals} for {@code groups}, its planes in topological order. A vector of a local
   * time is stored at the driving lane's stride, so unlike a prefix it needs no kernel of one
   * lane, only a drive of 64 bits. The group that stores one is the first that reaches it, and it
   * does compute it: a group that only loads what the local time is under is later than the one
   * that computed that, which reached it too.
   */
  private Map<VarkaVectorIR, StoredLocal> planStoredLocals(List<VarkaVectorIR> outputs,
      List<List<Integer>> groups) {
    if (!VarkaZoneLowering.storesLocals(options) || groups.size() < 2 || !sameCount(Lane.LONG)) {
      return Map.of();
    }
    List<Set<VarkaVectorIR>> reached = new ArrayList<>();
    for (List<Integer> group : groups) {
      Set<VarkaVectorIR> nodes = new HashSet<>();
      for (int o : group) {
        collectReached(outputs.get(o), nodes);
      }
      reached.add(nodes);
    }
    Map<VarkaVectorIR, StoredLocal> planned = new LinkedHashMap<>();
    for (VarkaVectorIR node : topoOrder) {
      if (!(node instanceof ToLocal)) {
        continue;
      }
      Set<Integer> reading = new java.util.TreeSet<>();
      for (int g = 0; g < reached.size(); g++) {
        if (reached.get(g).contains(node)) {
          reading.add(g);
        }
      }
      if (reading.size() > 1) {
        planned.put(node, new StoredLocal(Collections.min(reading), planned.size(),
            Set.copyOf(reading)));
      }
    }
    return planned;
  }

  private void collectPrefixes(VarkaVectorIR node, int group, Set<VarkaVectorIR> seen,
      Map<VarkaVectorIR, Set<Integer>> touching, Map<VarkaVectorIR, Boolean> month) {
    if (!seen.add(node)) {
      return;
    }
    if (isChrono(node)) {
      VarkaVectorIR date = chronoChild(node);
      touching.computeIfAbsent(date, k -> new java.util.TreeSet<>()).add(group);
      month.merge(date, !options.elideChronoMonth() || tailReadsMarchMonth(node),
          Boolean::logicalOr);
    }
    for (VarkaVectorIR child : childrenOf(node)) {
      collectPrefixes(child, group, seen, touching, month);
    }
  }

  boolean hasScratch() {
    return !materialized.isEmpty() || !storedLocals.isEmpty() || !stripPlan().isEmpty();
  }

  /** What {@code VarkaFusedKernel.scratchBytesPerRow()} returns for this emission. */
  int scratchBytesPerRow() {
    return scratchPlanes() * (int) lane.byteStride;
  }

  /**
   * The planes of the scratch, each a vector of the driving lane a lane group: the materialized
   * prefixes', then the stored local times', then the strip's.
   */
  int scratchPlanes() {
    return stripBasePlane() + stripPlanes();
  }

  /** The plane of the scratch that holds {@code stored}. */
  int planeOf(StoredLocal stored) {
    return materialized.size() * SCRATCH_VECTORS + stored.plane();
  }

  /**
   * A per-lane call run as a scalar strip (VARKA-784): its {@code level}, one more than the
   * highest level of a strip call below it, and its first {@code plane} of the strip's scratch,
   * counted from {@link #stripBasePlane}. A two-operand call has two planes, the second its right
   * operand's, and its result is written over the first.
   */
  record StripCall(VarkaVectorIR node, int level, int plane, boolean binary) {}

  private Map<VarkaVectorIR, StripCall> stripCache = Map.of();
  private int stripCacheNodes = -1;
  private int stripCacheChains = -1;
  private final Map<StripCall, List<VarkaVectorIR>> stripGuards = new HashMap<>();

  /**
   * The kernel's strip calls, in topological order, or none: the option is off, or the kernel is
   * not one whose dense loop the strip rewrites (a baked lane count of a 64-bit lane, one lane,
   * one int group an iteration), or a guard's arm condition holds a call of the level of the
   * stage that walks the guard or above ({@link #stripConditionsAvailable}, VARKA-784.md 3.6).
   * Which bodies run them is {@link Slots#strip}'s question.
   */
  Map<VarkaVectorIR, StripCall> stripPlan() {
    // The arm chains are filled once every root is analyzed; a plan made before is not kept.
    if (stripCacheNodes == topoOrder.size() && stripCacheChains == armChains.size()) {
      return stripCache;
    }
    Map<VarkaVectorIR, StripCall> calls = new java.util.LinkedHashMap<>();
    stripGuards.clear();
    if (options.stripCalls() && lanes != 0 && lane.bits == Long.SIZE && !mixed()
        && narrowGroups() == 1) {
      Map<VarkaVectorIR, Integer> deepest = new HashMap<>();
      int plane = 0;
      for (VarkaVectorIR node : topoOrder) {
        int below = 0;
        for (VarkaVectorIR child : childrenOf(node)) {
          below = Math.max(below, deepest.getOrDefault(child, 0));
        }
        boolean binary = node instanceof VarkaMathNodes.MathBinary;
        boolean call = binary || (node instanceof VarkaMathNodes.MathUnary m && m.fn().laneCall());
        if (call) {
          calls.put(node, new StripCall(node, below + 1, plane, binary));
          plane += binary ? 2 : 1;
          below++;
        }
        deepest.put(node, below);
      }
      if (!stripConditionsAvailable(calls) || !callsReachedDense(calls)) {
        calls.clear();
        stripGuards.clear();
      }
    }
    stripCache = calls;
    stripCacheNodes = topoOrder.size();
    stripCacheChains = armChains.size();
    return calls;
  }

  /**
   * The guards a stage of {@code call} walks: the nodes with a refusal under the call's operands,
   * not past a call of an earlier stage (that one's operands are walked by its own stage), in
   * topological order. The stage walks the call's operand alone, so the arm conditions each of
   * these is qualified by (VARKA-784.md 3.6) are emitted at the start of the stage
   * ({@code VarkaBodyEmitter.emitStageConditions}).
   */
  List<VarkaVectorIR> stripGuardsOf(StripCall call) {
    return stripGuardsOf(call, stripPlan());
  }

  private List<VarkaVectorIR> stripGuardsOf(StripCall call, Map<VarkaVectorIR, StripCall> calls) {
    return stripGuards.computeIfAbsent(call, c -> {
      Set<VarkaVectorIR> seen = new HashSet<>();
      var stack = new ArrayDeque<VarkaVectorIR>(List.of(childrenOf(c.node())));
      while (!stack.isEmpty()) {
        VarkaVectorIR n = stack.pop();
        if (!seen.add(n) || calls.containsKey(n)) {
          continue;
        }
        stack.addAll(List.of(childrenOf(n)));
      }
      var guards = new ArrayList<VarkaVectorIR>();
      for (VarkaVectorIR n : topoOrder) {
        if (seen.contains(n) && refusals.containsKey(n)) {
          guards.add(n);
        }
      }
      return List.copyOf(guards);
    });
  }

  /**
   * Whether every stage can have the arm conditions its guards need: a stage runs before the
   * scalar loops of its own level and above, so a condition that holds a call of its level or
   * above would read a plane not filled yet. A kernel with one declines the strip, whole, as it
   * does for a shape the strip does not rewrite; the lane form answers it.
   */
  private boolean stripConditionsAvailable(Map<VarkaVectorIR, StripCall> calls) {
    for (StripCall call : calls.values()) {
      Set<VarkaVectorIR> visited = new HashSet<>();
      for (VarkaVectorIR guard : stripGuardsOf(call, calls)) {
        if (!stripChainsAvailable(guard, call.level(), calls, visited)) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Whether the dense body emits every call of {@code calls}. A dense body does not enter the
   * condition under a null test over a condition, which it answers constant
   * ({@code Slots.emittedNodes}), so a call only such a condition holds is emitted by no dense
   * body, and its stage would read the call's operand columns, which that body does not map
   * (VARKA-784c). A kernel with one declines the strip, whole, and the lane form answers it.
   */
  private boolean callsReachedDense(Map<VarkaVectorIR, StripCall> calls) {
    if (roots.isEmpty()) {
      return true; // the roots are not set yet: no plan is final before them
    }
    Set<VarkaVectorIR> reached = new HashSet<>();
    var walk = new ArrayDeque<VarkaVectorIR>(roots);
    while (!walk.isEmpty()) {
      VarkaVectorIR n = walk.pop();
      if (!reached.add(n)
          || (n instanceof VarkaCondNodes.IsNotNull t && t.overCondition())
          || (n instanceof VarkaCondNodes.IsNull t && t.overCondition())) {
        continue;
      }
      walk.addAll(List.of(childrenOf(n)));
    }
    return reached.containsAll(calls.keySet());
  }

  private boolean stripChainsAvailable(VarkaVectorIR guard, int level,
      Map<VarkaVectorIR, StripCall> calls, Set<VarkaVectorIR> visited) {
    if (!visited.add(guard)) {
      return true;
    }
    for (List<ArmStep> chain : armChainsOf(guard)) {
      for (ArmStep step : chain) {
        for (VarkaVectorIR inner : condReach(step.node().cond())) {
          StripCall call = calls.get(inner);
          if (call != null && call.level() >= level) {
            return false;
          }
          if (refusals.containsKey(inner) && !stripChainsAvailable(inner, level, calls, visited)) {
            return false;
          }
        }
      }
    }
    return true;
  }

  /** The planes of scratch the strip calls take, per row of the lane's stride. */
  int stripPlanes() {
    int planes = 0;
    for (StripCall call : stripPlan().values()) {
      planes += call.binary() ? 2 : 1;
    }
    return planes;
  }

  /**
   * The rows of one chunk of the strip loop: the largest power of two whose planes, eight bytes a
   * row each, fill at most {@link #STRIP_L1_BYTES}, and at least 64 rows (or the lane count, if
   * larger). Baked into the loop, so a kernel's chunk is a fact of its shape.
   */
  int stripChunk() {
    int perRow = 8 * Math.max(1, stripPlanes());
    int rows = Integer.highestOneBit(Math.max(1, STRIP_L1_BYTES / perRow));
    return Math.max(Math.max(rows, 64), Integer.highestOneBit(lanes));
  }

  /** Half of a 32 KiB L1 data cache, which a strip's planes may fill (VARKA-784.md 3.3). */
  static final int STRIP_L1_BYTES = 16 * 1024;

  /**
   * The first plane of the strip's scratch: the planes of the materialized prefixes and of the
   * stored local times precede it.
   */
  int stripBasePlane() {
    return materialized.size() * SCRATCH_VECTORS + storedLocals.size();
  }

  int scratchParam() {
    return lane.pScratch;
  }

  /** The first local after the parameters: two further along when the scratch address is one. */
  int firstLocal() {
    return hasScratch() ? lane.firstLocalScratch : lane.firstLocal;
  }

  /** The descriptor every body method of this emission shares; see {@link Lane#runDesc}. */
  java.lang.constant.MethodTypeDesc bodyDesc() {
    return hasScratch() ? lane.runDescScratch : lane.runDesc;
  }

  // ---------------------------------------------------------------------------------------------
  // The lanes of a kernel that converts between them (VARKA-28).
  // ---------------------------------------------------------------------------------------------

  /**
   * Whether this kernel holds values of both lanes: driven at the long lane, with an int-lane
   * node that is emitted as an int vector - every int-lane node but a narrowing root that nothing
   * else reads, whose value stays in the long lane until its store, and every narrow value. A
   * narrowing to a narrow type at its store makes the kernel one too where that lets its loop
   * body store the narrow species whole ({@link #wholeNarrowStoreAtLong}). False for every
   * single-lane kernel and for a kernel whose only int-lane nodes are narrowing roots, such as
   * the {@code TIME} extracts'. The plan's answer.
   */
  boolean mixed() {
    return plan.mixed();
  }

  /**
   * Whether a narrow-typed store of {@code stored} in this kernel at the long lane may be whole in
   * its loop body. The plan's answer ({@link VarkaKernelPlan#wholeNarrowStoreAtLong}).
   */
  boolean wholeNarrowStoreAtLong(Lane stored) {
    return plan.wholeNarrowStoreAtLong(stored);
  }

  /**
   * Whether {@code node} is a narrowing that stays in the long lane until its root's store: an
   * output root that no other node reads. Anywhere else a narrowing converts where it is, since
   * its consumer computes in the int lane.
   */
  boolean narrowsAtStore(VarkaVectorIR node) {
    return plan.narrowsAtStore(node);
  }

  /**
   * The lane {@code node}'s value is emitted in, and so the descriptors and the species its
   * instructions name: the emission's own lane for every node of a single-lane kernel, and in a
   * kernel that converts between lanes the node's own, a narrowing at its store excepted.
   */
  Lane laneOf(VarkaVectorIR node) {
    return plan.laneOf(node);
  }

  /** The lane input {@code ordinal} is read at, which sizes its data segment. */
  Lane inputLane(int ordinal) {
    return plan.inputLane(ordinal);
  }

  /**
   * The lanes other than the drive's that some node is emitted at, each with a species and a
   * literal table of its own beside the drive's; empty for a kernel of one lane. The plan's.
   */
  Set<VarkaVectorIR.LaneType> otherLanes() {
    return plan.otherLanes();
  }

  /**
   * Whether a vector of {@code of} has the drive's lane count: the drive itself, or the other
   * lane of its width (a double value of a long kernel, a float one of an int kernel). Such a
   * value is loaded and stored whole at its own species, where a 32-bit value of a 64-bit kernel
   * fills the low half of its.
   */
  boolean sameCount(Lane of) {
    return of == lane || of.bits == lane.bits;
  }

  /**
   * The lane count baked for {@code of}'s species, or 0 where none is: {@link #lanes} for the
   * driving lane and for the other lane of its width (the double lane of a long kernel, the float
   * lane of an int one), and for a 32-bit lane of a 64-bit kernel the species of the same width,
   * twice the drive's lanes. The plan's.
   */
  int lanesOf(Lane of) {
    return plan.lanesOf(of);
  }

  /**
   * The lane count of the narrow species a widening load of {@code narrow} reads at this
   * emission's int species, or 0 where no whole-group form exists; see
   * {@link Lane#widenLanes}.
   */
  int widenLanes(Lane narrow) {
    return Lane.widenLanes(lanesOf(Lane.INT), narrow);
  }

  /**
   * How many int lane groups one loop iteration of this emission computes: the widest part count
   * any narrow value the roots read loads at ({@link VarkaKernelPlan}), so that a kernel driven at
   * four int lanes reads a byte column as an eight-lane 64-bit species and converts it in two
   * parts. The count is the kernel's, not a body's, because every body's loop has to agree on the
   * iteration it covers.
   */
  int narrowGroups() {
    return plan.narrowGroups();
  }

  /** The int groups one run of {@code root}'s store covers; see
   * {@link VarkaKernelPlan#narrowStoreParts(Lane, int, VarkaVectorIR)}. */
  int narrowStoreParts(VarkaVectorIR root) {
    return VarkaKernelPlan.narrowStoreParts(lane, lanesOf(Lane.INT), root);
  }

  /**
   * How far {@code of}'s literal slots reach: {@link #numLiterals} in a single-lane kernel, whose
   * one table is its lane's, and in a kernel of several lanes one past the highest slot that
   * {@code of}'s nodes read. A lane indexes the table of its width, the int table at 32 bits and
   * the long table at 64, which it shares with the other lane of that width, so a slot below the
   * count may be the other lane's; {@code Slots} plans locals for the slots the lane reads.
   */
  int literalsOf(Lane of) {
    if (otherLanes().isEmpty()) {
      return of == lane ? numLiterals : 0;
    }
    int count = 0;
    for (VarkaVectorIR node : topoOrder) {
      if (node instanceof LiteralSlot l && laneOf(l) == of) {
        count = Math.max(count, l.index() + 1);
      }
    }
    return count;
  }

  /**
   * Decides, per output, whether the masked driver writes that root's validity bitmap in
   * one pass over whole input bitmaps (VARKA-70.md 3.1). A root qualifies when its word
   * is a pure expression over input bitmaps that flattens to one operator: AND and OR are
   * each associative and commutative over bitmaps, so a tree of either collapses to a
   * left-leaning chain the engine's two-then-{@code Into} entry points evaluate into the
   * destination with no scratch. A tree that mixes the two - {@code datediff(greatest(d, d2),
   * greatest(d3, d4))} - needs a second live intermediate, and is declined rather than
   * served: it keeps its per-group write and its word, which is today's path and always
   * right. A root that writes bitmaps ({@link VarkaVectorIR#writesBitmaps}) is never served: a
   * {@code Cond} root is not a value, and a {@code BoolOutput} root's validity is its condition's
   * known word {@code kt | kf}, a function of the operands' values, so no boolean root has a pure
   * word (`VARKA-27.md` 2.1).
   */
  void planBitmapPass(List<VarkaVectorIR> outputs) {
    served = new BitmapPass[outputs.size()];
    if (!options.validityByBitmap()) {
      return;
    }
    for (int o = 0; o < outputs.size(); o++) {
      VarkaVectorIR root = outputs.get(o);
      if (VarkaVectorIR.writesBitmaps(root)) {
        continue;
      }
      WordExpr pure = pureWord.get(root);
      if (pure == null) {
        continue;
      }
      BitmapPass pass = BitmapPass.of(pure);
      if (pass == null) {
        declinedBitmapRoots++;
      }
      served[o] = pass;
    }
  }

  /**
   * The owner of {@code node}'s validity word, from its {@link VarkaNodeProps#validity()}: an
   * input leaf's column, the all-true constant, the operands' owners folded by {@link #andOwner}
   * for a null-intolerant node (a unary node's is its operand's), or the node's own word.
   */
  private WordOwner ownerOf(VarkaVectorIR node) {
    return switch (node.props().validity()) {
      case Validity.Input in -> new WordOwner.Input(in.ordinal());
      case Validity.AllTrue _ -> WordOwner.Const.ALL_TRUE;
      case Validity.Strict _ -> andOwner(node);
      case Validity.SkipsNull _, Validity.Own _, Validity.NoWord _ -> new WordOwner.Own(node);
      case Validity.Operand op -> wordOwner.get(childrenOf(node)[op.index()]);
    };
  }

  /** {@code Slots.andRef}'s folding over owners: all-true drops out, equal operands collapse. */
  private WordOwner andOwner(VarkaVectorIR node) {
    WordOwner owner = WordOwner.Const.ALL_TRUE;
    for (VarkaVectorIR operand : childrenOf(node)) {
      WordOwner w = wordOwner.get(operand);
      if (owner == WordOwner.Const.ALL_TRUE) {
        owner = w;
      } else if (w != WordOwner.Const.ALL_TRUE && !owner.equals(w)) {
        return new WordOwner.Own(node);
      }
    }
    return owner;
  }

  /**
   * The bitmap expression {@code node}'s validity word denotes, or null where the word is not a
   * function of the input bitmaps: from its {@link VarkaNodeProps#validity()}, the AND of the
   * operands' expressions for a null-intolerant node, their OR for a null-skipping one, and null
   * for a word the node computes from values (a {@code NULL} guard's or arithmetic's overflow
   * mask, a blend by the known-true mask, {@code make_date}'s validity test) or for a condition.
   */
  private WordExpr pureOf(VarkaVectorIR node) {
    return switch (node.props().validity()) {
      case Validity.Input in -> new WordExpr.Input(in.ordinal());
      case Validity.AllTrue _ -> WordExpr.Const.ALL_TRUE;
      case Validity.Strict _ -> pureFold(node, false);
      case Validity.SkipsNull _ -> pureFold(node, true);
      case Validity.Own _, Validity.NoWord _ -> null;
      case Validity.Operand op -> pureWord.get(childrenOf(node)[op.index()]);
    };
  }

  /** The operands' pure words ANDed, or ORed when {@code or}; null if any operand has none. */
  private WordExpr pureFold(VarkaVectorIR node, boolean or) {
    WordExpr word = null;
    for (VarkaVectorIR operand : childrenOf(node)) {
      WordExpr w = pureWord.get(operand);
      if (w == null) {
        return null;
      }
      word = word == null ? w : or ? orExpr(word, w) : andExpr(word, w);
    }
    return word;
  }

  private static WordExpr andExpr(WordExpr a, WordExpr b) {
    if (a == null || b == null) {
      return null;
    }
    if (a == WordExpr.Const.ALL_TRUE) {
      return b;
    }
    if (b == WordExpr.Const.ALL_TRUE || a.equals(b)) {
      return a;
    }
    return new WordExpr.And(a, b);
  }

  private static WordExpr orExpr(WordExpr a, WordExpr b) {
    if (a == null || b == null) {
      return null;
    }
    if (a == WordExpr.Const.ALL_TRUE || b == WordExpr.Const.ALL_TRUE) {
      return WordExpr.Const.ALL_TRUE;
    }
    if (a.equals(b)) {
      return a;
    }
    return new WordExpr.Or(a, b);
  }

  /**
   * Records a leaf that reads input {@code ordinal}: the ordinal must be one of the kernel's
   * inputs, and every leaf of a column agrees on the {@code leafLane} that sizes its data segment.
   * The leaf covers its own column and nothing else, and has height 0 and no skip. A boolean
   * column passes null: its data is a bitmap of the same size at either lane, so two leaves of one
   * column may sit at different lanes ({@code IF(b, l, l2)} beside {@code IF(b, d, d2)}).
   */
  private void registerInput(
      VarkaVectorIR node, int ordinal, VarkaVectorIR.LaneType leafLane) {
    if (ordinal < 0 || ordinal >= numInputs) {
      throw VarkaErrors.illegalArgument(
          "column ordinal " + ordinal + " outside [0, " + numInputs + ")");
    }
    if (leafLane != null) {
      VarkaVectorIR.LaneType had = inputLanes.putIfAbsent(ordinal, leafLane);
      if (had != null && had != leafLane) {
        throw VarkaErrors.illegalArgument("column " + ordinal + " is read at both the "
            + had + " and the " + leafLane + " lane");
      }
    }
    long set = 1L << ordinal;
    columns.put(node, set);
    height.put(node, 0);
    skipping.put(node, false);
    referencedColumns |= set;
  }

  /**
   * Refuses a column read both as a {@link DecimalColumn} and as a {@link ColumnRef}: both are on
   * the long lane, so {@link #registerInput}'s lane rule admits them, but one maps the buffer at
   * sixteen bytes a row and the other at eight. So too one read both as a 64-bit decimal and as
   * a 128-bit one's words, whose loads and checks differ. Run once, after every root is
   * analyzed, since the two reads can sit in different roots; it names the lowest such column.
   */
  void requireOneStride() {
    long both = decimalInputs & valueInputs;
    if (both != 0) {
      throw VarkaErrors.illegalArgument("column " + Long.numberOfTrailingZeros(both)
          + " is read both as a decimal and as a long column");
    }
    long mixed = wordInputs & longDecimalInputs;
    if (mixed != 0) {
      throw VarkaErrors.illegalArgument("column " + Long.numberOfTrailingZeros(mixed)
          + " is read both as a 64-bit decimal and as a 128-bit decimal's words");
    }
  }

  private void analyze(VarkaVectorIR node) {
    // The lane rule, enforced per node, against a node disagreeing with the drive lane - which
    // would emit one lane's descriptors over the other's data. The plan refuses a narrow value
    // under a long kernel before this runs; the rest is caught here. A narrow-lane emission -
    // the NATIVE arm, whose every value is narrow - holds nothing else. An int-lane emission
    // holds int nodes and the narrow ones, which it widens once at their loads; it holds no
    // long-lane node. A long-lane emission may hold int-lane nodes, which the IR's constructors
    // admit only below a conversion, and which `laneOf` emits at the int species; a narrow column
    // there is loaded into the int species too and widened, and a long value narrowed to a narrow
    // type at a root is converted at its store (VARKA-332). A narrow column read for its validity
    // word alone needs neither (`validityOnlyNarrow`): the word is a bit per row at every lane.
    // The IR's own constructors make any other mix unbuildable; this is what catches one built
    // another way.
    // The two kinds meet through a ConvertLane, by width (`VARKA-343.md` 2.2): a 32-bit
    // emission holds the int and float lanes, the narrow ones only at the int drive; a long one
    // holds every other lane, and a double one every lane but the long one, since a tree holding
    // a long node drives at the long lane, and of the narrow nodes only a column, loaded as the
    // long lane loads it, and an int value narrowed at its store (narrowsAnIntAtRoot). A float
    // emission holds its own lane alone: a tree with an int node drives at the int lane. The plan
    // declines every other narrow node under a floating drive
    // (`VarkaKernelPlan.narrowRefusal`), so the two agree.
    VarkaVectorIR.LaneType type = node.laneType();
    boolean fits = switch (lane) {
      case BYTE, SHORT, FLOAT -> type == lane.laneType;
      case INT -> type.bits() <= Integer.SIZE;
      // The plan admits narrow columns, narrowings and comparisons there and nothing else
      // narrow, by the classification it refuses with (VarkaKernelPlan.longNarrowRole,
      // VARKA-332); a validity-only narrow column, which the plan does not see, beside them.
      case LONG -> !type.isNarrow() || validityOnlyNarrow.contains(node)
          || validityOnlyWidenings.contains(node)
          || VarkaKernelPlan.longNarrowRole(node) != VarkaKernelPlan.LongNarrowRole.NONE;
      // A narrow column, loaded as the long lane loads it, and an int value narrowed at its
      // store, of the narrow nodes (the plan's narrowRefusal admits no other there).
      case DOUBLE -> (!type.isNarrow() || node instanceof ColumnRef
          || VarkaKernelPlan.narrowsAnIntAtRoot(node))
          && type != VarkaVectorIR.LaneType.LONG;
    };
    if (!fits) {
      throw VarkaErrors.illegalArgument("a " + node.laneType() + " node in a "
          + lane.laneType + " emission: " + node.getClass().getSimpleName());
    }
    if (!analyzed.add(node)) {
      // A repeated node: its subtree is already analyzed.
      return;
    }
    for (VarkaOperandPosition.Restricted r : VarkaOperandPosition.restrictedOperands(node)) {
      requireOperand(r.position(), r.operand(), r.name());
    }
    switch (node) {
      case ColumnRef c -> {
        registerInput(node, c.ordinal(), c.lane());
        valueInputs |= 1L << c.ordinal();
      }
      case DecimalColumn c -> {
        // The int arm loads the slots as long vectors of the int species' width and narrows them
        // into one int vector (VARKA-347 2.3): a kernel driven at the int lane. In a kernel
        // driven at the long lane its rows would sit in the low half of the int species, a load
        // not built.
        if (c.lane() == VarkaVectorIR.LaneType.INT && lane != Lane.INT) {
          throw VarkaErrors.illegalArgument("a decimal column on the int lane in a kernel "
              + "driven at the " + lane + " lane: " + VarkaVectorIR.canonical(c));
        }
        registerInput(node, c.ordinal(), c.lane());
        decimalInputs |= 1L << c.ordinal();
        longDecimalInputs |= 1L << c.ordinal();
      }
      case DecimalWord c -> {
        registerInput(node, c.ordinal(), VarkaVectorIR.LaneType.LONG);
        Integer had = wordPrecision.putIfAbsent(c.ordinal(), c.precision());
        if (had != null && had != c.precision()) {
          throw VarkaErrors.illegalArgument("column " + c.ordinal() + " is read as decimal "
              + "words of precision " + had + " and of " + c.precision());
        }
        decimalInputs |= 1L << c.ordinal();
        wordInputs |= 1L << c.ordinal();
      }
      case DecimalPair c -> throw pairNotWalked(c);
      case LiteralSlot l -> {
        if (l.index() < 0 || l.index() >= numLiterals) {
          throw VarkaErrors.illegalArgument(
              "literal slot " + l.index() + " outside [0, " + numLiterals + ")");
        }
        columns.put(node, 0L);
        height.put(node, 0);
        skipping.put(node, false);
      }
      // A constant in the code, a lowering's mask or count: a literal without a slot.
      case VarkaLeafNodes.WordConst w -> {
        columns.put(node, 0L);
        height.put(node, 0);
        skipping.put(node, false);
      }
      case AddDays n -> {
        analyzeOp(node, false, n.days(), n.offset());
      }
      case SubDays n -> {
        analyzeOp(node, false, n.days(), n.offset());
      }
      case DateDiff n -> analyzeOp(node, false, n.end(), n.start());
      case DayOfWeek n -> analyzeOp(node, false, n.days());
      case WeekDay n -> analyzeOp(node, false, n.days());
      case DayOfWeekIso n -> analyzeOp(node, false, n.days());
      case NextDay n -> {
        // A literal slot or a column (the derived weekday leaf).
        analyzeOp(node, false, n.days(), n.offset());
      }
      case ThursdayOf n -> analyzeOp(node, false, n.days());
      // A pass-through of its child's value with a range check beside it, so it analyses
      // exactly as any other one-date operation: same validity, own word, one child.
      case GuardedDay n -> analyzeOp(node, false, n.days());
      // The conversions: the child's value in the other lane, and the child's validity.
      case WidenLane n -> analyzeOp(node, false, n.child());
      case ConvertLane n -> analyzeOp(node, false, n.child());
      case ReinterpretLane n -> analyzeOp(node, false, n.child());
      case NarrowLane n -> analyzeOp(node, false, n.child());
      // The decimal store interleaves long lanes into sixteen-byte slots: the root's value is its
      // child's, its validity the child's, and the kernel must be driven at the long lane, as a
      // decimal column's load must (VarkaVectorWalk.emitDecimalLoad).
      case WidenDecimal n -> {
        if (lane != Lane.LONG) {
          throw VarkaErrors.illegalArgument("a decimal output in a " + lane.laneType
              + " emission: the store interleaves long lanes");
        }
        analyzeOp(node, false, n.child());
      }
      // The pair's store, the same interleave over a high word of its own.
      case InterleaveDecimal n -> {
        if (lane != Lane.LONG) {
          throw VarkaErrors.illegalArgument("a decimal output in a " + lane.laneType
              + " emission: the store interleaves long lanes");
        }
        analyzeOp(node, false, n.lo(), n.hi());
      }
      case GuardedRange n -> {
        // At a narrow or the int lane the bounds have to be what the lane can compare against;
        // the long lane holds any bound. Refused here, where the tree is, rather than at the
        // push, which would narrow a bound silently. A floating lane's bounds are its own
        // values, which the node's constructor checks.
        if (n.laneType() != VarkaVectorIR.LaneType.LONG && !n.laneType().isFloating()) {
          Lane of = Lane.of(n.laneType());
          if (n.lo() < of.mostNegative() || n.hi() > of.mostPositive()) {
            String name = n.laneType().name().toLowerCase(Locale.ROOT);
            throw VarkaErrors.illegalArgument("a range guard at the " + name + " lane needs "
                + name + " bounds: " + node);
          }
        }
        // A NULL guard nulls a lane whose child is valid, which a dense body cannot hold: the
        // reason nullsFromValidInputs exists, set here as a NULL IntArith sets it.
        analyzeOp(node, false, n.child());
        if (n.mode() == Overflow.NULL) {
          nullsFromValidInputs = true;
        }
      }
      case Year n -> analyzeOp(node, false, n.days());
      case Month n -> analyzeOp(node, false, n.days());
      case DayOfMonth n -> analyzeOp(node, false, n.days());
      case Quarter n -> analyzeOp(node, false, n.days());
      case DayOfYear n -> analyzeOp(node, false, n.days());
      case LastDay n -> analyzeOp(node, false, n.days());
      case TruncDate n -> analyzeOp(node, false, n.days());
      case TruncDateDynamic n -> {
        analyzeOp(node, false, n.days(), n.level());
      }
      case WeekOfYear n -> {
        requireThursdayChild(n.days());
        analyzeOp(node, false, n.days());
      }
      case AddMonths n -> {
        analyzeOp(node, false, n.days(), n.months());
      }
      case MakeDate n -> {
        // skips = false: a null input still nulls the output; the reverse direction (a null
        // from valid inputs) is nullsFromValidInputs, which the dispatch reads.
        analyzeOp(node, false, n.year(), n.month(), n.day());
        if (!n.failOnError()) {
          nullsFromValidInputs = true;
        }
      }
      case IntArith n -> {
        // skips = false: a null operand nulls the result, the null-intolerant rule. Under
        // NULL mode the node can also null a lane whose operands are both valid, which is
        // the other direction and is what nullsFromValidInputs states - MakeDate's arm
        // above sets it for the same reason, and the dispatcher reads it to refuse a dense
        // batch, since a dense body has no validity to clear.
        analyzeOp(node, false, n.left(), n.right());
        if (n.mode() == Overflow.NULL) {
          nullsFromValidInputs = true;
        }
        // A checked int multiply takes its high word through long lanes of the kernel's width,
        // so a width with no long species to convert into cannot emit it; refused here, as a
        // constant division's conversion is below, rather than emitted as a wrapping multiply.
        if (n.op() == IntOp.MUL && n.laneType() == VarkaVectorIR.LaneType.INT
            && checksIntOverflow(n) && !divider.canConvert()) {
          throw VarkaErrors.illegalArgument("a checked int multiply needs a long species to "
              + "widen into, which " + lane.laneType + " at " + lanes + " lanes has not: " + node);
        }
      }
      case IntNeg n -> {
        // try_negative guards its operand instead, so NULL never reaches here; refused rather
        // than emitted as a form nothing can produce (VarkaIntNodes.IntNeg).
        if (n.mode() == Overflow.NULL) {
          throw VarkaErrors.illegalArgument("IntNeg has no NULL mode: " + node);
        }
        analyzeOp(node, false, n.child());
      }
      // The bounded division: exact by its constructor over the bound the caller proved,
      // and like the constant division it neither overflows nor nulls a lane.
      case BoundedDivide n -> analyzeOp(node, false, n.child());
      // A field of the clock is exact over its whole domain, which its child is in.
      case ClockField n -> analyzeOp(node, false, n.child());
      // The bitwise operations and the popcount neither overflow nor null a lane: a null
      // operand nulls the result and nothing else does.
      case BitOp n -> analyzeOp(node, false, n.left(), n.right());
      case BitCount n -> analyzeOp(node, false, n.child());
      // A floating math function computes every lane and nulls none.
      case MathUnary n -> analyzeOp(node, false, n.child());
      // So does the fused multiply-add, over its three operands.
      case Fma n -> analyzeOp(node, false, n.a(), n.b(), n.c());
      case FloatRemainder n -> analyzeOp(node, false, n.dividend(), n.divisor());
      case IntDivide n -> {
        // A null operand nulls the result; under NULL a zero divisor nulls a lane whose operands
        // are both valid, as a NULL IntArith's overflow does. Every route needs a double species
        // of its lane's width, which an int width of fewer than two lanes has not (Divider.of).
        analyzeOp(node, false, n.dividend(), n.divisor());
        if (n.mode() == Overflow.NULL) {
          nullsFromValidInputs = true;
        }
        if (!divider.canConvert()) {
          throw VarkaErrors.illegalArgument("an integral division by a value needs a double "
              + "species to convert through, which " + lane.laneType + " at "
              + lanes + " lanes has not: " + node);
        }
      }
      case PairRemainder n -> {
        // As an IntDivide: null where an operand is, and under NULL also at a zero divisor. Its
        // doubles come of the long lanes' bits, so it asks for no conversion.
        analyzeOp(node, false, n.xLo(), n.xHi(), n.yLo(), n.yHi());
        if (n.mode() == Overflow.NULL) {
          nullsFromValidInputs = true;
        }
      }
      case TableLookup n -> {
        // One static table per distinct table, named in the order the tables are met.
        lookupTables.computeIfAbsent(n.table(), k -> "TABLE" + lookupTables.size());
        analyzeOp(node, false, n.index());
      }
      // And the two-operand call, over both.
      case MathBinary n -> analyzeOp(node, false, n.left(), n.right());
      // The finish, over its vector, its condition and its two call operands.
      // The rare condition is the second child: FINISH_RARE_CHILD.
      case MathFinish n -> analyzeOp(node, false, n.vector(), n.rare(), n.left(), n.right());
      case RoundToIntegral n -> analyzeOp(node, false, n.child());
      case RoundToScale n -> analyzeOp(node, false, n.child());
      case CanonicalFloat n -> analyzeOp(node, false, n.child());
      case CanonicalBits n -> analyzeOp(node, false, n.child());
      // Known over a null word, the seed passing through: a null-skipping node.
      case HashStep n -> analyzeOp(node, true, n.seed(), n.word());
      case ToLocal n -> analyzeOp(node, false, n.instant());
      case ToInstant n -> analyzeOp(node, false, n.local());
      case ToInstantKept n -> analyzeOp(node, false, n.local(), n.kept());
      case VarkaDecimalNodes.WideMul n -> throw VarkaErrors.illegalArgument(
          "a wide product reaches "
          + "the analysis unlowered (VarkaDecimalLowering.lowerAll): " + node);
      case VarkaDecimalNodes.ScaleDown n -> throw VarkaErrors.illegalArgument(
          "a scale-down reaches "
          + "the analysis unlowered (VarkaDecimalLowering.lowerAll): " + node);
      case VarkaDecimalNodes.PairMul n -> throw VarkaErrors.illegalArgument(
          "a pair product reaches "
          + "the analysis unlowered (VarkaDecimalLowering.lowerAll): " + node);
      case ConstDivide n -> {
        // A division by a non-zero constant cannot overflow or null a lane, so it carries no
        // overflow mode and joins no validity: it is its child's word exactly, the way
        // IntNeg above is. The one input the int lane cannot divide is Integer.MIN_VALUE by
        // -1, which the compiler refuses rather than emitting; see its own arm there.
        if (n.divisor() == -1) {
          throw VarkaErrors.illegalArgument("a constant division by -1 overflows at "
              + (n.laneType() == VarkaVectorIR.LaneType.LONG ? "Long.MIN_VALUE"
                  : "Integer.MIN_VALUE") + ": " + node);
        }
        // Where this node takes the conversion form it has no magic range-narrowed form to
        // fall back on, so a width with no double species to convert through cannot emit
        // it. Refused here rather than in the emitter, where the absence would surface as
        // a class that computes nothing.
        if (!divider.canConvert()) {
          throw VarkaErrors.illegalArgument(
              "a constant division needs a double species to convert through, which "
              + lane.laneType + " at " + lanes + " lanes has not: " + node);
        }
        // A caller with no structural bound discharges the dividend obligation by guarding,
        // and this is the one part of that discharge a static check can verify: the guard it
        // wrapped has to deliver the bound it then stated. The node's own constructor refuses
        // a bound a lowering cannot honour, and nothing static can know a column's values, so
        // a guard that lets through more than the claim covers is the remaining way to state a
        // bound and not get it.
        if (n.child() instanceof GuardedRange g) {
          // abs(Long.MIN_VALUE) is negative: a bound there is the widest a bound can be.
          long widest = Math.max(
              g.lo() == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(g.lo()),
              g.hi() == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(g.hi()));
          if (widest >= n.dividendBound()) {
            throw VarkaErrors.illegalArgument("a constant division claims its dividend is "
                + "under " + n.dividendBound() + " and the guard below it admits " + widest
                + ": " + VarkaVectorIR.canonicalBrief(node));
          }
        }
        analyzeOp(node, false, n.child());
      }
      case Greatest n -> analyzeOp(node, true, n.left(), n.right());
      case Least n -> analyzeOp(node, true, n.left(), n.right());
      case IfElse n -> analyzeOp(node, true, n.cond(), n.thenNode(), n.elseNode());
      // Null exactly where its condition is unknown: a known answer from a null input is the
      // condition's own flag (And, Or, the null-safe equality, the null test, CondIf), and so is
      // a null from valid inputs (CondConst(NULL)).
      case CondValue n -> analyzeOp(node, false, n.cond());
      // A leaf that reads nothing and is null on every lane: a null from valid inputs, the one
      // thing a dense body cannot hold, so the kernel is masked-only (`VARKA-333.md` 3.2).
      case NullValue n -> {
        columns.put(node, 0L);
        height.put(node, 0);
        skipping.put(node, false);
        nullsFromValidInputs = true;
      }
      // Analyzed as CondValue: null where the condition is unknown, its flags the condition's,
      // so a CondConst(NULL) under it keeps the kernel masked-only. The all-null shortcut
      // excludes it outright (VarkaBodyEmitter.shortcutApplies), not through the flag.
      case BoolOutput n -> analyzeOp(node, false, n.cond());
      case Compare n -> analyzeOp(node, false, n.left(), n.right());
      // A known answer from a null input (two nulls are equal), the flag IfElse and the picks
      // set; shortcutApplies excludes a condition root, so no shortcut changes.
      case NullSafeEqual n -> analyzeOp(node, true, n.left(), n.right());
      case BoolColumn c -> {
        registerInput(node, c.ordinal(), null);
        boolInputs |= 1L << c.ordinal();
      }
      case CondConst c -> {
        columns.put(node, 0L);
        height.put(node, 0);
        skipping.put(node, false);
        // An unknown from valid inputs: the one thing a dense body cannot hold.
        if (c.value() == VarkaVectorIR.Truth.NULL) {
          nullsFromValidInputs = true;
        }
      }
      case BoolCompare n -> analyzeOp(node, false, n.left(), n.right());
      case CondIf n -> analyzeOp(node, true, n.cond(), n.thenCond(), n.elseCond());
      case BoolNullSafeEq n -> analyzeOp(node, true, n.left(), n.right());
      // Known over a null input where the other side decides: NULL AND FALSE is false, NULL OR
      // TRUE is true. A condition root never takes the all-null shortcut, which is the one
      // reader of the flag; a value over a condition (IfElse, CondValue) inherits it here.
      case And n -> analyzeOp(node, true, n.left(), n.right());
      case Or n -> analyzeOp(node, true, n.left(), n.right());
      case Not n -> analyzeOp(node, false, n.child());
      case CrossLane n -> analyzeOp(node, false, n.child());
      case InRanges n -> {
        // One static table per distinct range set, named in the order the sets are met.
        rangeTables.computeIfAbsent(n, k -> "RANGES" + rangeTables.size());
        analyzeOp(node, false, n.child());
      }
      case IsNotNull n -> analyzeNullTest(node, n.child(), n.overCondition());
      case IsNull n -> analyzeNullTest(node, n.child(), n.overCondition());
    }
    topoOrder.add(node);
    lineNumbers.put(node, topoOrder.size());
  }

  /**
   * The checks and the bookkeeping shared by the two null tests, {@link IsNotNull} and
   * {@link IsNull}. Both read a column child's per-input validity word or a condition child's
   * masks, and both are total; only the masks they build differ.
   */
  private void analyzeNullTest(VarkaVectorIR node, VarkaVectorIR child, boolean overCondition) {
    // The compiler enforces this too; re-checked here because emitCond reads a column
    // child's per-input validity word, which only a column has before any value walk, and
    // a condition child's masks, which the condition lowering computes first. A column read
    // through a widening is the same word: an int column's IS NOT NULL in a long-lane
    // condition (VARKA-28).
    // A decimal column's word is a column's too; its leaf is emitted under the test all the
    // same, for the slot check Spark's IS NULL makes by reading the value (VARKA-347).
    // The compiler lifts a narrow test to the int lane and then to the long lane, so the
    // column may sit under a chain of widenings, every one of which reads its word
    // (VARKA-619).
    VarkaVectorIR column = VarkaVectorIR.unwidened(child);
    if (!(column instanceof ColumnRef) && !(child instanceof DecimalColumn)
        && !(child instanceof DecimalWord) && !(child instanceof Cond)) {
      String message = node instanceof IsNull
          ? "IsNull child must be a "
          : "IsNotNull child must be a ";
      throw VarkaErrors.illegalArgument(message
          + "ColumnRef, a widened one, a DecimalColumn, a DecimalWord or a Cond, got " + child);
    }
    if (lane == Lane.LONG) {
      // Every narrow node of the chain is read for the word alone: the column, and a
      // narrow widening above it, a byte widened to the short lane first.
      for (VarkaVectorIR v = child; v instanceof WidenLane w; v = w.child()) {
        if (w.child() instanceof WidenLane narrow && narrow.laneType().isNarrow()) {
          validityOnlyWidenings.add(narrow);
        } else if (w.child().laneType().isNarrow()) {
          validityOnlyNarrow.add(w.child());
        }
      }
    }
    // skips = true states the semantics - known output from a null input for IS NOT NULL,
    // known output from a known input for IS NULL - for the value over a condition that
    // reaches a root: IfElse, which marks skipping itself, and CondValue, which inherits it.
    analyzeOp(node, true, child);
    if (overCondition) {
      nullTestedConditions.add(child);
    }
  }

  /** The position of a {@code MathFinish}'s rare condition among the children analyzeOp gets. */
  private static final int FINISH_RARE_CHILD = 1;

  /**
   * Whether the child at {@code index} is {@code node}'s finish condition, the one child of a
   * {@code MathFinish} that is a condition by design. The test is the child's position, not its
   * value or its identity: a vector or an operand equal to the condition must still be checked,
   * and the interner (VarkaVectorIR.Interner) makes equal nodes one object, so identity would
   * exempt an operand equal to the condition too.
   */
  private static boolean isFinishCondition(VarkaVectorIR node, int index) {
    return node instanceof MathFinish && index == FINISH_RARE_CHILD;
  }

  /**
   * Common op bookkeeping. Value-typed children are checked against condition nodes here;
   * condition-typed children ({@code IfElse.cond}, the connectives') are enforced by the
   * record types themselves.
   */
  private void analyzeOp(VarkaVectorIR node, boolean skips, VarkaVectorIR... children) {
    opNodes++;
    // Only the form without a byte budget is capped by op count; see MAX_FUSED_NODES.
    if (opNodes > MAX_FUSED_NODES && options.methodByteBudget() == 0) {
      throw VarkaErrors.illegalArgument(
          "more than MAX_FUSED_NODES=" + MAX_FUSED_NODES + " distinct ops");
    }
    long set = 0L;
    int maxChildHeight = 0;
    boolean childSkips = false;
    for (int index = 0; index < children.length; index++) {
      VarkaVectorIR child = children[index];
      // Value children of value ops and of Compare must not be conditions; the ops whose
      // condition children are legal carry them in Cond-typed record fields already, except
      // IsNotNull and IsNull, whose one child is a column or a condition (their arm in analyze
      // checks which).
      if (child instanceof Cond && !(node instanceof IfElse) && !(node instanceof And)
          && !(node instanceof Or) && !(node instanceof Not) && !(node instanceof IsNotNull)
          && !(node instanceof IsNull)
          && !(node instanceof CrossLane)
          && !(node instanceof BoolCompare) && !(node instanceof CondIf)
          && !(node instanceof BoolNullSafeEq) && !(node instanceof CondValue)
          && !(node instanceof BoolOutput)
          && !isFinishCondition(node, index)) {
        requireValue(child, "child of " + node.getClass().getSimpleName());
      }
      // A boolean output writes the output's two bitmaps itself, so it is a root or nothing.
      if (child instanceof BoolOutput) {
        throw VarkaErrors.illegalArgument("a boolean output below a root, under "
            + node.getClass().getSimpleName() + ": " + child);
      }
      // Nor is a decimal output anything but a root: no operator over a decimal value consumes
      // it yet, and its store is the root's (VARKA-157 2.1).
      if (child instanceof WidenDecimal || child instanceof InterleaveDecimal) {
        throw VarkaErrors.illegalArgument("a decimal output below a root, under "
            + node.getClass().getSimpleName() + ": " + child);
      }
      analyze(child);
      set |= columns.get(child);
      maxChildHeight = Math.max(maxChildHeight, height.get(child));
      childSkips |= skipping.get(child);
    }
    columns.put(node, set);
    height.put(node, 1 + maxChildHeight);
    skipping.put(node, skips || childSkips);
  }

  /**
   * Refuses {@code operand} where {@code position} does not take it: the emitter's statement of
   * the rule the compiler builds by ({@link VarkaOperandPosition}), kept because a tree from any
   * other producer - a test, a future arm - would otherwise be emitted as a plausible wrong
   * value. {@code name} says which operand failed, because one message shared across operands
   * once sent the IR fuzzer's first failure (#110) hunting for a {@code next_day} the shape did
   * not contain.
   */
  private static void requireOperand(VarkaOperandPosition position, VarkaVectorIR operand,
      String name) {
    if (operand == null || !position.admits(operand)) {
      throw VarkaErrors.illegalArgument(
          name + " must be " + position.takes() + ", got " + operand);
    }
  }

  /**
   * {@link WeekOfYear}'s lowering, {@code (dayOfYear - 1) / 7 + 1}, is the ISO week only of
   * a Thursday, so the node is defined over {@link ThursdayOf} and nothing else:
   * the compiler builds the pair, and any other tree is a bug, refused here rather than
   * emitted as a plausible wrong week.
   */
  private static void requireThursdayChild(VarkaVectorIR days) {
    if (!(days instanceof ThursdayOf)) {
      throw VarkaErrors.illegalArgument(
          "WeekOfYear's child must be a ThursdayOf, got " + days);
    }
  }

  /**
   * one step of an arm chain - an {@code IfElse} and which of its two arms. The condition it names
   * is what the guard is qualified by, taken as-is for the then arm and complemented for the else
   * arm; see {@code emitArmContext} for why the complement and not the known-false word.
   */
  record ArmStep(IfElse node, boolean thenBranch) { }

  /** Whether the kernel reads input column {@code ordinal}, from the analysis's bitset. */

  static boolean referenced(Analysis analysis, int ordinal) {
    return (analysis.referencedColumns >>> ordinal & 1L) != 0;
  }

  // ---------------------------------------------------------------------------------------------
  // What the emission reached (VARKA-280).
  // ---------------------------------------------------------------------------------------------

  /**
   * The mechanisms this emission has reached so far: those of the size loop's current pass - its
   * grouping and the bodies it builds, cleared as each pass starts - and the loop's reactions and
   * declines over every pass. Carried here for the reason {@link #options} is, since the analysis
   * already reaches every body that does one. Noted at compile time only, and read by
   * {@code VarkaLoopEmitter}'s size loop, which hands the set to the trace when the emission
   * ends; no emitted byte reads it.
   */
  final java.util.EnumSet<VarkaEmitMechanism> reached =
      java.util.EnumSet.noneOf(VarkaEmitMechanism.class);

  /** Notes that this emission reached {@code mechanism}. */
  void reach(VarkaEmitMechanism mechanism) {
    reached.add(mechanism);
  }
}
